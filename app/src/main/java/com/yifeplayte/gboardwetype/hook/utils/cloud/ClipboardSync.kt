package com.yifeplayte.gboardwetype.hook.utils.cloud

import android.content.ClipData
import android.content.ContentUris
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import com.yifeplayte.gboardwetype.engine.WeTypeProtocol
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.Volatile

/**
 * Cross-device clipboard sync for the linked WeType device group.
 *
 * Mirrors the official `:hld` behavior: remote clipboard updates arrive as
 * wetap `PushClipboardMsg` notifications (eventType 4) and are applied
 * immediately; eventType 7 and WS reconnects / keyboard window shown trigger
 * `GetGroupInfo` (4814/34) with the same ~60 second clipboard throttle. There
 * is no periodic polling. The server group's `func_switch` bit 0 controls
 * whether sync is active; local text changes upload via 4814/36.
 */
object ClipboardSync {
    private const val TAG = "GboardWeType"
    private const val PREF_NAME = "gboard_wetype_clipboard"
    private const val KEY_GROUP_ID = "group_id"
    private const val KEY_VERSION = "version"
    private const val KEY_LAST_FETCH_AT = "last_fetch_at"
    private const val KEY_LAST_IMAGE_URI = "last_image_uri"
    private const val CLIPBOARD_SWITCH = 1L
    private const val REFRESH_THROTTLE_MS = 60_000L
    private const val SUPPRESS_WINDOW_MS = 5_000L
    private const val SEND_DEDUP_WINDOW_MS = 2_000L
    private const val MAX_SEND_TEXT_BYTES = ClipboardMedia.MAX_TEXT_BYTES
    private const val MAX_RECEIVE_TEXT_BYTES = ClipboardMedia.MAX_TEXT_BYTES
    private const val MAX_CONTROL_PAYLOAD_BYTES = 32 * 1024
    private const val MEDIA_RETRY_ATTEMPTS = 2
    private const val MEDIA_RETRY_DELAY_MS = 500L

    private val mainHandler = Handler(Looper.getMainLooper())
    private fun createExecutor(name: String): ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }
    @Volatile
    private var executor: ExecutorService? = null
    @Volatile
    private var mediaExecutor: ExecutorService? = null
    private val lock = Any()
    private var mediaGeneration = 0L

    @Volatile
    private var started = false
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var identityJson = ""
    @Volatile
    private var deviceName = ""
    @Volatile
    private var groupId = 0L
    @Volatile
    private var funcSwitch = 0L
    @Volatile
    private var selfUin = 0L
    @Volatile
    private var knownVersion = 0L
    @Volatile
    private var lastFetchAt = 0L
    @Volatile
    private var members: Set<Long> = emptySet()
    @Volatile
    private var lastSentText = ""
    @Volatile
    private var lastSentAt = 0L
    @Volatile
    private var lastSentImageDigest = ""
    @Volatile
    private var lastSentImageAt = 0L
    @Volatile
    private var suppressText = ""
    @Volatile
    private var suppressImageUri = ""
    @Volatile
    private var suppressImageDigest = ""
    @Volatile
    private var suppressUntil = 0L
    @Volatile
    private var lastRefreshErrorAt = 0L

    @Volatile
    private var prefs: SharedPreferences? = null
    private var listener: ClipboardManager.OnPrimaryClipChangedListener? = null
    @Volatile
    private var issueSink: ((String, String?) -> Unit)? = null

    private fun reportIssue(message: String) {
        issueSink?.let { sink ->
            runCatching { sink("clipboard", message) }
        }
    }

    private fun clearIssue() {
        issueSink?.let { sink ->
            runCatching { sink("clipboard", null) }
        }
    }

    private fun ensureExecutorsLocked() {
        if (executor == null || executor!!.isShutdown) {
            executor = createExecutor("GboardWeTypeClipboard")
        }
        if (mediaExecutor == null || mediaExecutor!!.isShutdown) {
            mediaExecutor = createExecutor("GboardWeTypeClipboardMedia")
        }
    }

    private fun submitControl(task: () -> Unit) {
        val ex = synchronized(lock) { executor } ?: return
        runCatching { ex.execute(task) }.onFailure {
            if (it !is RejectedExecutionException) {
                Log.w(TAG, "clipboard sync task rejected", it)
            }
        }
    }

    private fun submitMedia(epoch: Long, task: () -> Unit) {
        val ex = synchronized(lock) {
            if (mediaGeneration == epoch && started) mediaExecutor else null
        } ?: return
        runCatching {
            ex.execute {
                if (isMediaCurrent(epoch)) task()
            }
        }.onFailure {
            if (it !is RejectedExecutionException) {
                Log.w(TAG, "clipboard sync media task rejected", it)
            }
        }
    }

    private fun currentMediaEpoch(): Long = synchronized(lock) { mediaGeneration }

    private fun isMediaCurrent(epoch: Long): Boolean = synchronized(lock) {
        started && mediaGeneration == epoch
    }

    private fun checkMediaCurrent(epoch: Long) {
        if (!isMediaCurrent(epoch) || Thread.currentThread().isInterrupted) {
            throw CancellationException("clipboard media task cancelled")
        }
    }

    private fun <T> withMediaRetry(epoch: Long, block: () -> T): T {
        var last: Throwable? = null
        for (attempt in 0 until MEDIA_RETRY_ATTEMPTS) {
            checkMediaCurrent(epoch)
            try {
                return block()
            } catch (t: Throwable) {
                if (t is CancellationException || t is InterruptedException) {
                    throw CancellationException("clipboard media task cancelled")
                }
                if (t is IllegalArgumentException ||
                    t is WeChatPairing.ApiException ||
                    t !is IOException
                ) {
                    throw t
                }
                last = t
                if (attempt + 1 >= MEDIA_RETRY_ATTEMPTS || !isMediaCurrent(epoch)) break
                Log.w(
                    TAG,
                    "clipboard sync media retry ${attempt + 1}/$MEDIA_RETRY_ATTEMPTS: ${t.message}",
                )
                try {
                    Thread.sleep(MEDIA_RETRY_DELAY_MS)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException("clipboard media task cancelled")
                }
                checkMediaCurrent(epoch)
            }
        }
        throw last ?: IOException("clipboard media task failed")
    }

    private fun logMediaFailure(what: String, error: Throwable, epoch: Long) {
        if (error is CancellationException || !isMediaCurrent(epoch)) {
            Log.i(TAG, "clipboard sync $what cancelled")
        } else {
            Log.w(TAG, "clipboard sync $what failed: ${error.message}", error)
            reportIssue("$what failed: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    /** Stops runtime work without deleting persisted clipboard state. */
    fun stop() {
        val oldListener: ClipboardManager.OnPrimaryClipChangedListener?
        val oldContext: Context?
        val oldExecutor: ExecutorService?
        val oldMediaExecutor: ExecutorService?
        synchronized(lock) {
            mediaGeneration++
            oldListener = listener
            oldContext = appContext
            oldExecutor = executor
            oldMediaExecutor = mediaExecutor
            executor = null
            mediaExecutor = null
            listener = null
            started = false
            appContext = null
            identityJson = ""
            deviceName = ""
            groupId = 0L
            funcSwitch = 0L
            selfUin = 0L
            knownVersion = 0L
            lastFetchAt = 0L
            lastRefreshErrorAt = 0L
            members = emptySet()
            lastSentText = ""
            lastSentAt = 0L
            lastSentImageDigest = ""
            lastSentImageAt = 0L
            suppressText = ""
            suppressImageUri = ""
            suppressImageDigest = ""
            suppressUntil = 0L
            prefs = null
            issueSink = null
        }
        runCatching { oldExecutor?.shutdownNow() }
        runCatching { oldMediaExecutor?.shutdownNow() }
        if (oldListener != null && oldContext != null) {
            runCatching {
                oldContext.getSystemService(ClipboardManager::class.java)
                    ?.removePrimaryClipChangedListener(oldListener)
            }.onFailure { Log.w(TAG, "clipboard sync listener remove failed", it) }
        }
    }

    /** Removes persisted clipboard sync state when the imported APK is cleared. */
    fun clear(context: Context) {
        val oldImageUri = runCatching {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_IMAGE_URI, "")
                .orEmpty()
        }.getOrDefault("")
        stop()
        runCatching { context.deleteSharedPreferences(PREF_NAME) }
        if (oldImageUri.isNotBlank()) {
            runCatching { context.contentResolver.delete(Uri.parse(oldImageUri), null, null) }
        }
        Thread({ cleanupSavedImages(context, keep = null) }, "GboardWeTypeClipboardCleanup")
            .apply { isDaemon = true }
            .start()
    }

    /**
     * Configures the sync from the device group fetched at startup or from
     * the module UI. [members] is null when the caller has no member list;
     * then the cached list is kept for the same group and cleared on change.
     */
    fun configure(
        context: Context,
        identity: String,
        deviceName: String,
        groupId: Long,
        funcSwitch: Long,
        members: Set<Long>? = null,
        onIssue: ((String, String?) -> Unit)? = null,
    ) {
        val ctx = context.applicationContext
        val uin = runCatching {
            if (identity.isBlank()) 0L else org.json.JSONObject(identity).optLong("uin")
        }.getOrDefault(0L)
        var schedule = false
        synchronized(lock) {
            val previousUin = selfUin
            val previousGroup = this.groupId
            val previousIdentity = identityJson
            if (previousGroup != groupId || previousIdentity != identity || previousUin != uin) {
                mediaGeneration++
            }
            appContext = ctx
            if (onIssue != null) issueSink = onIssue
            identityJson = identity
            this.deviceName = deviceName
            this.groupId = groupId
            this.funcSwitch = funcSwitch
            selfUin = uin
            if (members != null) {
                this.members = members
            } else if (previousGroup != groupId) {
                this.members = emptySet()
            }
            val p = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            prefs = p
            if (groupId > 0L) {
                val storedGroup = p.getLong(KEY_GROUP_ID, 0L)
                if (storedGroup != groupId) {
                    knownVersion = 0L
                    lastFetchAt = 0L
                    p.edit()
                        .putLong(KEY_GROUP_ID, groupId)
                        .putLong(KEY_VERSION, 0L)
                        .putLong(KEY_LAST_FETCH_AT, 0L)
                        .apply()
                } else {
                    knownVersion = p.getLong(KEY_VERSION, knownVersion)
                    lastFetchAt = p.getLong(KEY_LAST_FETCH_AT, lastFetchAt)
                }
            } else {
                knownVersion = 0L
                lastFetchAt = 0L
                p.edit()
                    .putLong(KEY_GROUP_ID, 0L)
                    .putLong(KEY_VERSION, 0L)
                    .putLong(KEY_LAST_FETCH_AT, 0L)
                    .apply()
            }
            if (previousUin != uin) {
                lastSentText = ""
                lastSentAt = 0L
                lastSentImageDigest = ""
                lastSentImageAt = 0L
                suppressImageUri = ""
                suppressImageDigest = ""
            }
            schedule = groupId > 0L
            if (!started) {
                started = true
                ensureExecutorsLocked()
                registerListenerLocked(ctx)
            }
        }
        Log.i(
            TAG,
            "clipboard sync configured group=$groupId funcSwitch=$funcSwitch uin=$uin",
        )
        if (schedule) requestRefresh(force = false)
    }

    /** Immediate update for push eventType 9 (`PushGroupFuncSwitch`). */
    fun updateFuncSwitch(groupId: Long, funcSwitch: Long) {
        synchronized(lock) {
            if (this.groupId == 0L) return
            if (groupId != 0L && groupId != this.groupId) return
            this.funcSwitch = funcSwitch
        }
        Log.i(TAG, "clipboard sync funcSwitch=$funcSwitch group=$groupId")
    }

    /** Official `onWindowShown`: throttled clipboard refresh, never forced. */
    fun onWindowShown() {
        requestRefresh(force = false)
    }

    /** Official `WsConnectionResume`: throttled clipboard refresh. */
    fun onWsConnected() {
        requestRefresh(force = false)
    }

    /**
     * Handles wetap notify events relevant to clipboard:
     * - 4 `PushClipboardMsg`: apply the pushed message directly.
     * - 7: force `GetGroupInfo` clipboard refresh (original uses forceReq=true).
     */
    fun onPushNotify(eventType: Int, data: ByteArray?) {
        when (eventType) {
            4 -> {
                if (data == null) return
                val payload = data.copyOf()
                submitControl { applyPushClipboard(payload) }
            }
            7 -> requestRefresh(force = true)
        }
    }

    fun requestRefresh(force: Boolean) {
        submitControl { refreshOnce(force) }
    }

    private fun registerListenerLocked(context: Context) {
        mainHandler.post {
            if (listener != null || !started || appContext !== context) return@post
            val manager = context.getSystemService(ClipboardManager::class.java) ?: return@post
            val callback = ClipboardManager.OnPrimaryClipChangedListener {
                onLocalClipboardChanged()
            }
            runCatching {
                manager.addPrimaryClipChangedListener(callback)
                listener = callback
                Log.i(TAG, "clipboard sync listener registered")
            }.onFailure { Log.w(TAG, "clipboard sync listener register failed", it) }
        }
    }

    private fun onLocalClipboardChanged() {
        val ctx = appContext ?: return
        val manager = ctx.getSystemService(ClipboardManager::class.java) ?: return
        val clip = runCatching { manager.primaryClip }.getOrNull() ?: return
        if (clip.itemCount <= 0) return
        val item = clip.getItemAt(0)
        val now = System.currentTimeMillis()
        val uri = item.uri
        val mime = clip.description?.let { description ->
            (0 until description.mimeTypeCount)
                .mapNotNull { description.getMimeType(it) }
                .firstOrNull { it.startsWith("image/") }
        } ?: uri?.let { runCatching { ctx.contentResolver.getType(it) }.getOrNull() }
        if (uri != null && (mime?.startsWith("image/") == true ||
                runCatching { ctx.contentResolver.getType(uri) }.getOrNull()?.startsWith("image/") == true)
        ) {
            if (uri.toString() == suppressImageUri && now < suppressUntil) return
            val currentGroup = groupId
            val currentSwitch = funcSwitch
            if (currentGroup == 0L || currentSwitch and CLIPBOARD_SWITCH == 0L) return
            val epoch = currentMediaEpoch()
            submitMedia(epoch) { sendImage(ctx, uri, mime, epoch) }
            return
        }
        val text = runCatching { item.text?.toString() }.getOrNull() ?: return
        if (text.isBlank()) return
        if (text == suppressText && now < suppressUntil) return
        if (text == lastSentText && now - lastSentAt in 0..SEND_DEDUP_WINDOW_MS) return
        val currentGroup = groupId
        val currentSwitch = funcSwitch
        if (currentGroup == 0L || currentSwitch and CLIPBOARD_SWITCH == 0L) return
        lastSentText = text
        lastSentAt = now
        submitControl { sendText(text) }
    }

    private fun readAll(context: Context, uri: Uri, maxBytes: Int): ByteArray {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("open clipboard image failed")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                if (total > maxBytes - n) throw IOException("clipboard image too large")
                out.write(buffer, 0, n)
                total += n
            }
            return out.toByteArray()
        }
    }

    private fun sendImage(context: Context, uri: Uri, mime: String?, epoch: Long) {
        if (!isMediaCurrent(epoch)) return
        val bytes = runCatching { readAll(context, uri, ClipboardMedia.MAX_IMAGE_BYTES) }
            .onFailure { Log.w(TAG, "clipboard sync read image failed", it) }
            .getOrNull() ?: return
        if (bytes.isEmpty() || !isMediaCurrent(epoch)) return
        val digest = ClipboardMedia.md5Hex(bytes)
        val now = System.currentTimeMillis()
        val identity: String
        val name: String
        val gid: Long
        synchronized(lock) {
            if (!isMediaCurrent(epoch) || identityJson.isBlank() || groupId == 0L ||
                funcSwitch and CLIPBOARD_SWITCH == 0L
            ) return
            if (digest == suppressImageDigest && now < suppressUntil) return
            if (digest == lastSentImageDigest && now - lastSentImageAt in 0..SEND_DEDUP_WINDOW_MS) return
            lastSentImageDigest = digest
            lastSentImageAt = now
            identity = identityJson
            name = deviceName
            gid = groupId
        }
        val kind = ClipboardMedia.sniffImage(bytes)
        val extension = ClipboardMedia.mimeToExtension(mime) ?: kind?.extension ?: "bin"
        val result = runCatching {
            val encrypted = ClipboardMedia.encryptImage(bytes)
            val upload = withMediaRetry(epoch) {
                val upload = WeChatPairing.requestClipboardUpload(identity, name, extension)
                if (upload.fileSizeLimitKB > 0L &&
                    bytes.size.toLong() > upload.fileSizeLimitKB * 1024L
                ) {
                    throw IllegalArgumentException(
                        "clipboard image exceeds ${upload.fileSizeLimitKB}KB"
                    )
                }
                ClipboardMedia.put(upload.uploadUrl, encrypted.data) {
                    !isMediaCurrent(epoch)
                }
                upload
            }
            checkMediaCurrent(epoch)
            val payload = JSONObject()
                .put("version", 1)
                .put("path", upload.downloadUrl)
                .put("md5", encrypted.md5)
                .put("key", encrypted.keyBase64)
                .toString()
                .toByteArray(Charsets.UTF_8)
            WeChatPairing.sendClipboardMessage(
                identityJson = identity,
                deviceName = name,
                groupId = gid,
                type = WeChatPairing.CLIPBOARD_TYPE_IMAGE_COS,
                binaryData = payload,
            )
        }
        result.onSuccess { version ->
            if (!isMediaCurrent(epoch)) {
                Log.i(TAG, "clipboard sync image send cancelled")
                return@onSuccess
            }
            if (version > 0L) saveVersion(version, gid)
            clearIssue()
            Log.i(
                TAG,
                "clipboard sync sent image bytes=${bytes.size} mime=${kind?.mime ?: mime} version=$version",
            )
        }.onFailure { error ->
            logMediaFailure("image send", error, epoch)
        }
    }

    private fun sendText(text: String) {
        val identity: String
        val name: String
        val gid: Long
        val fs: Long
        val epoch: Long
        synchronized(lock) {
            identity = identityJson
            name = deviceName
            gid = groupId
            fs = funcSwitch
            epoch = mediaGeneration
        }
        if (identity.isBlank() || gid == 0L || fs and CLIPBOARD_SWITCH == 0L) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_SEND_TEXT_BYTES || text.contains('\u0000')) {
            Log.i(TAG, "clipboard sync skip local text bytes=${bytes.size}")
            return
        }
        val useCos = bytes.size > WeTypeProtocol.CLIPBOARD_TEXT_COS_THRESHOLD_BYTES
        if (useCos) {
            submitMedia(epoch) { sendTextCos(text, bytes, epoch) }
            return
        }
        val result = runCatching {
            WeChatPairing.sendClipboardText(identity, name, gid, text)
        }
        result.onSuccess { version ->
            if (version > 0L) saveVersion(version, gid)
            clearIssue()
            Log.i(
                TAG,
                "clipboard sync sent chars=${text.length} cos=$useCos version=$version",
            )
        }.onFailure { error ->
            Log.w(TAG, "clipboard sync send failed: ${error.message}", error)
            reportIssue("send failed: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun sendTextCos(text: String, bytes: ByteArray, epoch: Long) {
        val identity: String
        val name: String
        val gid: Long
        synchronized(lock) {
            if (!isMediaCurrent(epoch) || identityJson.isBlank() || groupId == 0L ||
                funcSwitch and CLIPBOARD_SWITCH == 0L
            ) return
            identity = identityJson
            name = deviceName
            gid = groupId
        }
        val result = runCatching {
            val upload = withMediaRetry(epoch) {
                val upload = WeChatPairing.requestClipboardUpload(identity, name, "txt")
                if (upload.fileSizeLimitKB > 0L &&
                    bytes.size.toLong() > upload.fileSizeLimitKB * 1024L
                ) {
                    throw IllegalArgumentException(
                        "clipboard text exceeds ${upload.fileSizeLimitKB}KB"
                    )
                }
                ClipboardMedia.put(upload.uploadUrl, bytes) { !isMediaCurrent(epoch) }
                upload
            }
            checkMediaCurrent(epoch)
            WeChatPairing.sendClipboardMessage(
                identityJson = identity,
                deviceName = name,
                groupId = gid,
                type = WeChatPairing.CLIPBOARD_TYPE_TEXT_COS,
                binaryData = upload.downloadUrl.toByteArray(Charsets.UTF_8),
            )
        }
        result.onSuccess { version ->
            if (!isMediaCurrent(epoch)) {
                Log.i(TAG, "clipboard sync send cancelled")
                return@onSuccess
            }
            if (version > 0L) saveVersion(version, gid)
            clearIssue()
            Log.i(
                TAG,
                "clipboard sync sent chars=${text.length} cos=true version=$version",
            )
        }.onFailure { error ->
            logMediaFailure("send", error, epoch)
        }
    }

    private fun refreshOnce(force: Boolean) {
        val identity: String
        val name: String
        val gid: Long
        val version: Long
        val now = System.currentTimeMillis()
        synchronized(lock) {
            identity = identityJson
            name = deviceName
            gid = groupId
            version = knownVersion
            if (identity.isBlank() || gid == 0L) return
            if (!force && now - lastFetchAt in 0 until REFRESH_THROTTLE_MS) return
        }
        val result = runCatching {
            WeChatPairing.fetchClipboardState(identity, name, version)
        }
        result.onSuccess { state ->
            clearIssue()
            if (state.groupId <= 0L) {
                Log.i(TAG, "clipboard sync no longer in group")
                synchronized(lock) {
                    if (this.groupId == gid) {
                        this.groupId = 0L
                        funcSwitch = 0L
                        members = emptySet()
                        knownVersion = 0L
                        lastFetchAt = now
                        prefs?.edit()
                            ?.putLong(KEY_GROUP_ID, 0L)
                            ?.putLong(KEY_VERSION, 0L)
                            ?.putLong(KEY_LAST_FETCH_AT, now)
                            ?.apply()
                    }
                }
                return@onSuccess
            }
            val selfMissing = state.members.isNotEmpty() && selfUin !in state.members
            var staleConfig = false
            synchronized(lock) {
                if (this.groupId != gid || identityJson != identity) {
                    staleConfig = true
                } else {
                    this.groupId = state.groupId
                    funcSwitch = state.funcSwitch
                    members = state.members
                    lastFetchAt = now
                    if (selfMissing) {
                        this.groupId = 0L
                        funcSwitch = 0L
                    }
                    prefs?.edit()
                        ?.putLong(KEY_GROUP_ID, this.groupId)
                        ?.putLong(KEY_VERSION, knownVersion)
                        ?.putLong(KEY_LAST_FETCH_AT, now)
                        ?.apply()
                }
            }
            if (staleConfig) return@onSuccess
            if (selfMissing) {
                Log.w(TAG, "clipboard sync self not in group members")
                return@onSuccess
            }
            val message = state.message ?: return@onSuccess
            handleMessage(message, source = "fetched")
        }.onFailure { error ->
            val failedAt = System.currentTimeMillis()
            if (failedAt - lastRefreshErrorAt > 30_000L) {
                lastRefreshErrorAt = failedAt
                Log.w(TAG, "clipboard sync refresh failed: ${error.message}")
                reportIssue("refresh failed: ${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    private fun applyPushClipboard(payload: ByteArray) {
        val push = WeChatPairing.parsePushClipboard(payload)
        if (push == null) {
            Log.w(TAG, "clipboard sync push parse failed")
            return
        }
        val current = groupId
        if (current == 0L || (push.groupId != 0L && push.groupId != current)) {
            Log.i(TAG, "clipboard sync ignore push group=${push.groupId} current=$current")
            return
        }
        handleMessage(push.message, source = "push")
    }

    private fun handleMessage(message: WeChatPairing.ClipboardMessage, source: String) {
        var ignore = ""
        synchronized(lock) {
            if (groupId == 0L) {
                ignore = "noGroup"
            } else if (message.version <= 0L) {
                ignore = "invalidVersion"
            } else if (message.version <= knownVersion) {
                ignore = "staleVersion"
            } else {
                // Advance the version before content filters, the same as the
                // official push path (`h1.j4(...)` before `X(msg)`).
                knownVersion = message.version
                prefs?.edit()
                    ?.putLong(KEY_GROUP_ID, groupId)
                    ?.putLong(KEY_VERSION, knownVersion)
                    ?.apply()
                when {
                    message.fromUin == selfUin -> ignore = "self"
                    members.isNotEmpty() && message.fromUin !in members ->
                        ignore = "senderNotMember"
                    funcSwitch and CLIPBOARD_SWITCH == 0L -> ignore = "switchOff"
                    message.type == WeChatPairing.CLIPBOARD_TYPE_IMAGE_ORI ->
                        ignore = "legacyImageUnsupported"
                    message.type !in setOf(
                        WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI,
                        WeChatPairing.CLIPBOARD_TYPE_TEXT_COS,
                        WeChatPairing.CLIPBOARD_TYPE_IMAGE_COS,
                    ) -> ignore = "type=${message.type}"
                    message.binaryData.isEmpty() -> ignore = "empty"
                    message.type == WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI &&
                        message.binaryData.size > MAX_RECEIVE_TEXT_BYTES -> {
                        ignore = "invalidText bytes=${message.binaryData.size}"
                    }
                    message.type != WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI &&
                        message.binaryData.size > MAX_CONTROL_PAYLOAD_BYTES -> {
                        ignore = "payloadTooLarge bytes=${message.binaryData.size}"
                    }
                }
            }
        }
        if (ignore.isNotEmpty()) {
            if (ignore != "staleVersion") {
                Log.i(
                    TAG,
                    "clipboard sync ignore $source version=${message.version} reason=$ignore",
                )
            }
            return
        }
        Log.i(
            TAG,
            "clipboard sync $source version=${message.version} " +
                "type=${message.type} from=${message.fromUin}",
        )
        val epoch = currentMediaEpoch()
        when (message.type) {
            WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI -> {
                val text = String(message.binaryData, Charsets.UTF_8)
                val bytes = text.toByteArray(Charsets.UTF_8)
                if (text.isEmpty() || bytes.size > MAX_RECEIVE_TEXT_BYTES || text.contains('\u0000')) {
                    Log.i(TAG, "clipboard sync ignore $source invalid text bytes=${bytes.size}")
                    return
                }
                applyRemoteText(text, message, epoch)
            }
            WeChatPairing.CLIPBOARD_TYPE_TEXT_COS ->
                submitMedia(epoch) { receiveTextCos(message, epoch) }
            WeChatPairing.CLIPBOARD_TYPE_IMAGE_COS ->
                submitMedia(epoch) { receiveImageCos(message, epoch) }
        }
    }

    private fun isExpired(message: WeChatPairing.ClipboardMessage): Boolean {
        val expireAt = message.expireAt
        return expireAt > 0L && expireAt * 1000L <= System.currentTimeMillis()
    }

    private fun receiveTextCos(message: WeChatPairing.ClipboardMessage, epoch: Long) {
        if (!isMediaCurrent(epoch)) return
        if (isExpired(message)) {
            Log.i(TAG, "clipboard sync ignore expired textCos version=${message.version}")
            return
        }
        val url = String(message.binaryData, Charsets.UTF_8).trim()
        val result = runCatching {
            val bytes = withMediaRetry(epoch) {
                ClipboardMedia.get(url, MAX_RECEIVE_TEXT_BYTES) { !isMediaCurrent(epoch) }
            }
            val text = String(bytes, Charsets.UTF_8)
            if (text.isEmpty() || text.contains('\u0000')) {
                throw IllegalArgumentException("invalid text")
            }
            text
        }
        result.onSuccess {
            clearIssue()
            applyRemoteText(it, message, epoch)
        }.onFailure { error ->
            logMediaFailure("textCos", error, epoch)
        }
    }

    private data class ImagePayload(val path: String, val md5: String, val key: String)

    private fun parseImagePayload(payload: String): ImagePayload? {
        if (payload.startsWith("{")) {
            val json = JSONObject(payload)
            val path = json.optString("path", "").trim()
            if (path.isEmpty()) return null
            return ImagePayload(
                path = path,
                md5 = json.optString("md5", ""),
                key = json.optString("key", ""),
            )
        }
        if (payload.startsWith("http://") || payload.startsWith("https://")) {
            return ImagePayload(payload, "", "")
        }
        return null
    }

    private data class SavedImage(
        val uri: Uri,
        val kind: ClipboardMedia.ImageKind,
        val size: Int,
        val md5: String,
    )

    private fun receiveImageCos(message: WeChatPairing.ClipboardMessage, epoch: Long) {
        if (!isMediaCurrent(epoch)) return
        if (isExpired(message)) {
            Log.i(TAG, "clipboard sync ignore expired imageCos version=${message.version}")
            return
        }
        val result = runCatching {
            val payload = parseImagePayload(String(message.binaryData, Charsets.UTF_8).trim())
                ?: throw IllegalArgumentException("invalid image payload")
            val downloaded = withMediaRetry(epoch) {
                ClipboardMedia.get(payload.path, ClipboardMedia.MAX_IMAGE_BYTES) {
                    !isMediaCurrent(epoch)
                }
            }
            val decoded = ClipboardMedia.decryptImage(downloaded, payload.key)
            val md5 = ClipboardMedia.md5Hex(decoded)
            if (payload.md5.isNotBlank() && !payload.md5.equals(md5, ignoreCase = true)) {
                throw IOException("image md5 mismatch")
            }
            val kind = ClipboardMedia.sniffImage(decoded)
                ?: throw IllegalArgumentException("unsupported image type")
            val ctx = synchronized(lock) {
                if (isMediaCurrent(epoch)) appContext else null
            } ?: throw CancellationException("clipboard media task cancelled")
            val uri = saveImageToMediaStore(ctx, decoded, kind)
                ?: throw IOException("save image failed")
            if (!isMediaCurrent(epoch)) {
                runCatching { ctx.contentResolver.delete(uri, null, null) }
                throw CancellationException("clipboard media task cancelled")
            }
            SavedImage(uri, kind, decoded.size, md5)
        }
        result.onSuccess { saved ->
            if (!isMediaCurrent(epoch)) {
                runCatching {
                    appContext?.contentResolver?.delete(saved.uri, null, null)
                }
                Log.i(TAG, "clipboard sync imageCos cancelled")
                return@onSuccess
            }
            clearIssue()
            Log.i(
                TAG,
                "clipboard sync image received bytes=${saved.size} mime=${saved.kind.mime} " +
                    "version=${message.version} from=${message.fromUin}",
            )
            val previousUri = prefs?.getString(KEY_LAST_IMAGE_URI, "").orEmpty()
            prefs?.edit()?.putString(KEY_LAST_IMAGE_URI, saved.uri.toString())?.apply()
            applyRemoteImage(saved.uri, saved.kind, message, previousUri, saved.md5, epoch)
        }.onFailure { error ->
            logMediaFailure("imageCos", error, epoch)
        }
    }

    private fun cleanupSavedImages(context: Context, keep: Uri?) {
        runCatching {
            val resolver = context.contentResolver
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("${Environment.DIRECTORY_PICTURES}/WeType%")
            val saved = ArrayList<Uri>()
            resolver.query(
                collection,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                args,
                null,
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                while (cursor.moveToNext()) {
                    saved.add(ContentUris.withAppendedId(collection, cursor.getLong(idIndex)))
                }
            }
            for (uri in saved) {
                if (keep != null && uri == keep) continue
                runCatching { resolver.delete(uri, null, null) }
            }
        }.onFailure { Log.w(TAG, "clipboard sync cleanup images failed", it) }
    }

    private fun saveImageToMediaStore(
        context: Context,
        bytes: ByteArray,
        kind: ClipboardMedia.ImageKind,
    ): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(
                MediaStore.Images.Media.DISPLAY_NAME,
                "wetype_${System.currentTimeMillis()}.${kind.extension}",
            )
            put(MediaStore.Images.Media.MIME_TYPE, kind.mime)
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/WeType",
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return null
        val written = runCatching {
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("openOutput failed")
        }.onFailure {
            Log.w(TAG, "clipboard sync save image failed", it)
        }.isSuccess
        if (!written) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        runCatching { resolver.update(uri, done, null, null) }
        return uri
    }

    private fun applyRemoteImage(
        uri: Uri,
        kind: ClipboardMedia.ImageKind,
        message: WeChatPairing.ClipboardMessage,
        previousUri: String = "",
        md5: String = "",
        epoch: Long,
    ) {
        val now = System.currentTimeMillis()
        if (isExpired(message)) {
            Log.i(TAG, "clipboard sync ignore expired version=${message.version}")
            return
        }
        val ctx = synchronized(lock) {
            if (!isMediaCurrent(epoch) || funcSwitch and CLIPBOARD_SWITCH == 0L) return
            suppressImageUri = uri.toString()
            suppressImageDigest = md5
            suppressUntil = now + SUPPRESS_WINDOW_MS
            appContext
        } ?: return
        mainHandler.post {
            if (!isMediaCurrent(epoch)) {
                runCatching { ctx.contentResolver.delete(uri, null, null) }
                Log.i(TAG, "clipboard sync imageCos cancelled")
                return@post
            }
            val manager = ctx.getSystemService(ClipboardManager::class.java) ?: return@post
            val current = runCatching {
                manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri?.toString()
            }.getOrNull()
            if (current == uri.toString()) {
                Log.i(TAG, "clipboard sync remote image already current version=${message.version}")
                return@post
            }
            runCatching {
                manager.setPrimaryClip(ClipData.newUri(ctx.contentResolver, "WeType", uri))
                Log.i(
                    TAG,
                    "clipboard sync applied remote image mime=${kind.mime} " +
                        "version=${message.version} from=${message.fromUin}",
                )
                if (previousUri.isNotBlank() && previousUri != uri.toString()) {
                    runCatching {
                        ctx.contentResolver.delete(Uri.parse(previousUri), null, null)
                    }
                }
            }.onFailure {
                Log.w(TAG, "clipboard sync apply image failed", it)
                reportIssue("apply image failed: ${it.message ?: it.javaClass.simpleName}")
            }
            submitMedia(epoch) { cleanupSavedImages(ctx, keep = uri) }
        }
    }

    private fun applyRemoteText(
        text: String,
        message: WeChatPairing.ClipboardMessage,
        epoch: Long,
    ) {
        val now = System.currentTimeMillis()
        if (message.expireAt > 0L && message.expireAt * 1000L <= now) {
            Log.i(TAG, "clipboard sync ignore expired version=${message.version}")
            return
        }
        val ctx = synchronized(lock) {
            if (!isMediaCurrent(epoch) || funcSwitch and CLIPBOARD_SWITCH == 0L) return
            suppressText = text
            suppressUntil = now + SUPPRESS_WINDOW_MS
            appContext
        } ?: return
        mainHandler.post {
            if (!isMediaCurrent(epoch)) return@post
            val manager = ctx.getSystemService(ClipboardManager::class.java) ?: return@post
            val current = runCatching {
                manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            }.getOrNull()
            if (current == text) {
                Log.i(TAG, "clipboard sync remote already current version=${message.version}")
                return@post
            }
            runCatching {
                manager.setPrimaryClip(ClipData.newPlainText("WeType", text))
                Log.i(
                    TAG,
                    "clipboard sync applied remote chars=${text.length} " +
                        "version=${message.version} from=${message.fromUin}",
                )
            }.onFailure {
                Log.w(TAG, "clipboard sync apply failed", it)
                reportIssue("apply text failed: ${it.message ?: it.javaClass.simpleName}")
            }
        }
    }

    private fun saveVersion(version: Long, gid: Long) {
        synchronized(lock) {
            if (gid <= 0L || groupId != gid) return
            if (version <= knownVersion) return
            knownVersion = version
            prefs?.edit()
                ?.putLong(KEY_GROUP_ID, groupId)
                ?.putLong(KEY_VERSION, version)
                ?.apply()
        }
    }
}

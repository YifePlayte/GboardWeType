package com.yifeplayte.gboardwetype.hook.utils.cloud

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
    private const val CLIPBOARD_SWITCH = 1L
    private const val REFRESH_THROTTLE_MS = 60_000L
    private const val SUPPRESS_WINDOW_MS = 5_000L
    private const val SEND_DEDUP_WINDOW_MS = 2_000L
    private const val MAX_SEND_TEXT_BYTES = 256 * 1024
    private const val MAX_RECEIVE_TEXT_BYTES = 1024 * 1024

    private val mainHandler = Handler(Looper.getMainLooper())
    private fun createExecutor(): ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "GboardWeTypeClipboard").apply { isDaemon = true }
        }
    @Volatile
    private var executor: ExecutorService = createExecutor()
    private val lock = Any()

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
    private var suppressText = ""
    @Volatile
    private var suppressUntil = 0L
    @Volatile
    private var lastRefreshErrorAt = 0L

    private var prefs: SharedPreferences? = null
    private var listener: ClipboardManager.OnPrimaryClipChangedListener? = null

    /** Removes persisted clipboard sync state when the imported APK is cleared. */
    fun clear(context: Context) {
        runCatching { context.deleteSharedPreferences(PREF_NAME) }
        val oldListener: ClipboardManager.OnPrimaryClipChangedListener?
        val oldContext: Context?
        val oldExecutor: ExecutorService
        synchronized(lock) {
            oldListener = listener
            oldContext = appContext
            oldExecutor = executor
            executor = createExecutor()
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
            suppressText = ""
            suppressUntil = 0L
            prefs = null
        }
        runCatching { oldExecutor.shutdownNow() }
        if (oldListener != null && oldContext != null) {
            mainHandler.post {
                runCatching {
                    oldContext.getSystemService(ClipboardManager::class.java)
                        ?.removePrimaryClipChangedListener(oldListener)
                }
            }
        }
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
    ) {
        val ctx = context.applicationContext
        val uin = runCatching {
            if (identity.isBlank()) 0L else org.json.JSONObject(identity).optLong("uin")
        }.getOrDefault(0L)
        var schedule = false
        synchronized(lock) {
            val previousUin = selfUin
            val previousGroup = this.groupId
            appContext = ctx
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
            }
            schedule = groupId > 0L
            if (!started) {
                started = true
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
                executor.execute { applyPushClipboard(payload) }
            }
            7 -> requestRefresh(force = true)
        }
    }

    fun requestRefresh(force: Boolean) {
        executor.execute { refreshOnce(force) }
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
        val text = runCatching {
            val clip = manager.primaryClip ?: return@runCatching null
            if (clip.itemCount <= 0) return@runCatching null
            clip.getItemAt(0).text?.toString()
        }.getOrNull() ?: return
        if (text.isBlank()) return
        val now = System.currentTimeMillis()
        if (text == suppressText && now < suppressUntil) return
        if (text == lastSentText && now - lastSentAt in 0..SEND_DEDUP_WINDOW_MS) return
        val currentGroup = groupId
        val currentSwitch = funcSwitch
        if (currentGroup == 0L || currentSwitch and CLIPBOARD_SWITCH == 0L) return
        lastSentText = text
        lastSentAt = now
        executor.execute { sendText(text) }
    }

    private fun sendText(text: String) {
        val identity: String
        val name: String
        val gid: Long
        val fs: Long
        synchronized(lock) {
            identity = identityJson
            name = deviceName
            gid = groupId
            fs = funcSwitch
        }
        if (identity.isBlank() || gid == 0L || fs and CLIPBOARD_SWITCH == 0L) return
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_SEND_TEXT_BYTES || text.contains('\u0000')) {
            Log.i(TAG, "clipboard sync skip local text bytes=${bytes.size}")
            return
        }
        val result = runCatching {
            WeChatPairing.sendClipboardText(identity, name, gid, text)
        }
        result.onSuccess { version ->
            if (version > 0L) saveVersion(version, gid)
            Log.i(TAG, "clipboard sync sent chars=${text.length} version=$version")
        }.onFailure { error ->
            Log.w(TAG, "clipboard sync send failed: ${error.message}", error)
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
        var text: String? = null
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
                    message.binaryData.isEmpty() -> ignore = "empty"
                    message.type != 1 -> ignore = "type=${message.type}"
                    else -> {
                        val decoded = String(message.binaryData, Charsets.UTF_8)
                        val bytes = decoded.toByteArray(Charsets.UTF_8)
                        if (decoded.isEmpty() || bytes.size > MAX_RECEIVE_TEXT_BYTES ||
                            decoded.contains('\u0000')
                        ) {
                            ignore = "invalidText bytes=${bytes.size}"
                        } else {
                            text = decoded
                        }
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
        applyRemoteText(text ?: return, message)
    }

    private fun applyRemoteText(text: String, message: WeChatPairing.ClipboardMessage) {
        val now = System.currentTimeMillis()
        if (message.expireAt > 0L && message.expireAt * 1000L <= now) {
            Log.i(TAG, "clipboard sync ignore expired version=${message.version}")
            return
        }
        suppressText = text
        suppressUntil = now + SUPPRESS_WINDOW_MS
        mainHandler.post {
            val ctx = appContext ?: return@post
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
            }.onFailure { Log.w(TAG, "clipboard sync apply failed", it) }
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

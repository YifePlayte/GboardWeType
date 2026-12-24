package com.yifeplayte.gboardwetype.hook.hooks.singlepackage.gboard

import android.annotation.SuppressLint
import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.InputConnection
import com.yifeplayte.gboardwetype.hook.hooks.BaseHook
import com.yifeplayte.gboardwetype.hook.utils.DexKitCache
import com.yifeplayte.gboardwetype.hook.utils.GboardRefs
import com.yifeplayte.gboardwetype.hook.utils.Log
import com.yifeplayte.gboardwetype.hook.utils.ModuleApk
import com.yifeplayte.gboardwetype.hook.utils.XSharedPreferences
import com.yifeplayte.gboardwetype.engine.EngineBatch
import com.yifeplayte.gboardwetype.engine.EngineDaemon
import com.yifeplayte.gboardwetype.engine.EngineGuest
import com.yifeplayte.gboardwetype.engine.EngineInputContext
import com.yifeplayte.gboardwetype.engine.EngineSelectResult
import com.yifeplayte.gboardwetype.engine.FuzzyPinyinConfig
import com.yifeplayte.gboardwetype.engine.EngineSessionProfile
import com.yifeplayte.gboardwetype.engine.PinyinEngine
import com.yifeplayte.gboardwetype.engine.RuntimeDiagnostics
import com.yifeplayte.gboardwetype.engine.WeTypeCos
import com.yifeplayte.gboardwetype.engine.WeTypePush
import com.yifeplayte.gboardwetype.hook.utils.cloud.ClipboardSync
import com.yifeplayte.gboardwetype.hook.utils.cloud.WeChatPairing
import com.yifeplayte.gboardwetype.utils.DeviceName
import com.yifeplayte.gboardwetype.utils.EngineProtocol
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import org.json.JSONArray
import org.json.JSONObject
import io.github.lingqiqi5211.ezhooktool.xposed.EzXposed
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.createHook
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile

/**
 * Replaces Gboard's Chinese candidates with WeType engine candidates.
 *
 * Gboard keeps handling the keyboard, composing region and key events; the
 * candidate list comes entirely from the WeType engine, including cloud
 * candidates: the engine performs the cloud search itself and delivers the
 * merged result through its normal candidate list. When the cloud switch is
 * off the engine is configured not to search at all, so no request is made.
 */
@SuppressLint("StaticFieldLeak")
@Suppress("unused")
object WeTypeKernel : BaseHook() {
    override val key = "enable_wetype_kernel"

    // Installed even when the switch is off so it can be toggled live.
    override val isEnabled get() = true

    private const val KERNEL_MARKER = "gboard_wetype_kernel"
    private const val SEQ_MARKER = "gboard_wetype_seq"
    private const val READING_MARKER = "gboard_wetype_reading"
    private const val CLOUD_SWITCH = "enable_cloud_association"
    private const val ENGINE_LOG_SWITCH = "enable_engine_log"
    private const val PLUS_SMART_SPELLING = "plus_smart_spelling"
    private const val PLUS_SPELLING_CORRECT = "plus_spelling_correct"
    private const val PLUS_EMOJI = "plus_emoji"
    private const val PLUS_KAOMOJI = "plus_kaomoji"
    private const val ASSOCIATION_SWITCH = "enable_association"
    private const val DOUBLE_SPACE_PERIOD_SWITCH = "enable_double_tap_space"
    private const val FUZZY_PINYIN_SWITCH = "enable_fuzzy_pinyin"
    private const val ENGLISH_AUTOCORRECT_SWITCH = "enable_english_autocorrect"
    private const val DOUBLE_SPACE_PERIOD_MILLIS = 400L
    /** WeChat `i0.l1()` only fetches more candidates while fewer than 25 remain. */
    private const val MORE_MIN_LOADED = 25
    /** Coalesces WeChat-style background prefetch while the user is typing fast. */
    private const val PREFETCH_DEBOUNCE_MILLIS = 120L
    /** Safety bound shared with jinterop.c `MAX_CAND`. */
    private const val MAX_LOADED_CANDIDATES = 10000
    private const val IDENTITY_KEY = "wechat_identity"
    private const val SNAPSHOT_TOKEN_KEY = EngineProtocol.TOKEN_KEY
    private const val MODULE_PACKAGE = "com.yifeplayte.gboardwetype"
    private val PUSH_RETRY_DELAYS = longArrayOf(5_000L, 15_000L, 30_000L)
    private const val PUSH_RETRY_MAX_DELAY_MS = 60_000L
    private const val MIN_INPUT_LENGTH = 1
    private const val MAX_CONTEXT_CHARS = 2000
    private const val ENGINE_RETRY_MILLIS = 30_000L
    @Volatile
    private var lastSpaceTapAt = 0L

    private val installed = AtomicBoolean(false)
    private val hookFailures = LinkedHashSet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GboardWeTypeCloud").apply { isDaemon = true }
    }
    /** Ordered engine feed queue (keeps the IME main thread free). */
    private val feedExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GboardWeTypeFeed").apply { isDaemon = true }
    }
    private val shellGeneration = java.util.concurrent.atomic.AtomicInteger()
    private val pushExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GboardWeTypePush").apply { isDaemon = true }
    }
    private val pushRefreshPending = AtomicBoolean(false)
    /** Commits queued on [feedExecutor] but not yet applied on the main thread. */
    private val pendingCommits = java.util.concurrent.atomic.AtomicInteger()

    /** Commit handed from the main thread to the feed thread for select/association. */
    @Volatile
    private var pendingCommit: PendingCommit? = null

    /** Input context captured right after a full commit, applied before association. */
    @Volatile
    private var pendingCommitContext: EngineInputContext? = null

    private class PendingCommit(val word: String, val index: Int)
    private val engineLock = Object()

    @Volatile
    private var engine: PinyinEngine? = null

    /** WeType-specific host operations (sync status/hot words); composition uses [engine]. */
    @Volatile
    private var weTypeEngine: EngineDaemon? = null

    @Volatile
    private var refs: GboardRefs? = null

    @Volatile
    private var imeService: InputMethodService? = null

    @Volatile
    private var lastReading: String? = null

    @Volatile
    private var t9Mode = false

    /** Mirrors WeType hardware.i.b(): true after a physical hardware key event. */
    @Volatile
    private var hardwareKeyboardMode = false

    @Volatile
    private var engineReading: String = ""

    @Volatile
    private var engineBatch: EngineBatch? = null

    @Volatile
    private var selectIndices: Map<String, Int> = emptyMap()

    /** Input letters each candidate covers; a short pick keeps the rest composing. */
    @Volatile
    private var selectCovers: Map<String, Int> = emptyMap()

    @Volatile
    private var associationIndices: Map<String, Int> = emptyMap()

    /** True while the next-word association strip is visible. */
    @Volatile
    private var associationVisible = false

    /** Bumped on every association render/hide so stale cloud results are dropped. */
    @Volatile
    private var associationEpoch = 0

    /** Generation currently waiting for a native MORE response. */
    @Volatile
    private var moreLoadingGen = -1

    /** Generation for which the native candidate iterator reported end. */
    @Volatile
    private var moreEndedGen = -1

    /** Pending prefetch target while a MORE request is in flight (rapid swipes). */
    @Volatile
    private var morePendingPageable = 0

    @Volatile
    private var morePendingTotal = 0

    @Volatile
    private var morePendingPrefetch = false

    /** Last page for which this generation already issued a page-turn prefetch. */
    @Volatile
    private var lastPagePrefetch = 0

    /** Page index before `eve.dl`, used to ignore no-op re-applies after append. */
    private val dlOldPage = ThreadLocal<Int>()

    /** Gboard pageable "more candidates" holder; more candidates are appended here. */
    @Volatile
    private var pageableHolder: Any? = null

    /** Gboard's fixed top candidate strip holder, used to check association visibility. */
    @Volatile
    private var candidateTopHolder: android.view.View? = null

    @Volatile
    private var lastOutput: Any? = null

    @Volatile
    private var consumerField: Field? = null

    @Volatile
    private var consumerMethod: java.lang.reflect.Method? = null

    /** `aehu.d(CharSequence,int)`: Gboard's own composing-text sink. */
    @Volatile
    private var composingMethod: java.lang.reflect.Method? = null

    /** `aehu.N(List)`: Gboard's reading-text (syllable) column consumer. */
    @Volatile
    private var readingMethod: java.lang.reflect.Method? = null

    @Volatile
    private var asyncList: List<Any>? = null

    // Own composition state: raw input buffer, layout mode and last engine batch.
    private val shellBuffer = StringBuilder()

    /**
     * Words already chosen while the rest of the input is still pending.
     * Gboard's native decoder keeps converted segments inside the composition
     * (composing text shows "测试 yi'xia..." and nothing is committed to the
     * editor until the whole composition finishes), so keep them until commit.
     */
    private val shellSegments = ArrayList<ShellSegment>()

    private data class ShellSegment(val word: String, val raw: String, val fed: String)

    /** Letters actually fed to the engine (T9 expands digits to key groups). */
    private val shellFed = StringBuilder()


    @Volatile
    private var shellT9 = false

    @Volatile
    private var shellBatch: EngineBatch? = null

    @Volatile
    private var shellPending = 0

    @Volatile
    private var subtypeLanguage: String = ""

    @Volatile
    private var engineRetryAt = 0L

    @Volatile
    private var engineReceiver: BroadcastReceiver? = null

    @Volatile
    private var runtimeActive = false

    @Volatile
    private var runtimeStatusDir: File? = null

    /** True while committing a candidate we selected ourselves (skip substitution). */
    @Volatile
    private var committingOurSelection = false

    override fun hook() {
        if (!installed.compareAndSet(false, true)) return
        val context = EzXposed.appContextOrNull
        if (context != null) {
            setup(context)
        } else {
            EzXposed.runOnApplicationAttach { attached -> setup(attached) }
        }
    }

    private fun handlePushNotify(context: Context, type: Int, data: ByteArray?) {
        when (type) {
            4, 7 -> ClipboardSync.onPushNotify(type, data)
            2, 5, 6, 8, 9, 10 -> {
                if (type == 9 && data != null) {
                    WeChatPairing.parsePushGroupFuncSwitch(data)?.let {
                        ClipboardSync.updateFuncSwitch(it.groupId, it.funcSwitch)
                        broadcastGroupChanged(context, it.groupId, it.funcSwitch)
                    }
                }
                refreshGroupFromPush(context)
            }
        }
    }

    private fun broadcastGroupChanged(
        context: Context,
        groupId: Long,
        funcSwitch: Long,
        hotWordVersion: Long? = null,
    ) {
        if (groupId <= 0L) return
        val token = XSharedPreferences.getString(SNAPSHOT_TOKEN_KEY, "")
        if (token.isBlank()) return
        runCatching {
            val payload = JSONObject()
                .put("groupId", groupId)
                .put("funcSwitch", funcSwitch)
            if (hotWordVersion != null) payload.put("hotWordVersion", hotWordVersion)
            val intent = Intent(EngineProtocol.ACTION_GROUP_CHANGED)
                .setPackage(MODULE_PACKAGE)
                .putExtra(EngineProtocol.EXTRA_TOKEN, token)
                .putExtra(EngineProtocol.EXTRA_DATA, payload.toString())
            context.sendBroadcast(intent)
            Log.i("WeType group change broadcast id=$groupId fs=$funcSwitch")
        }.onFailure { Log.w("WeType group change broadcast failed", it) }
    }

    private fun refreshGroupFromPush(context: Context) {
        if (!pushRefreshPending.compareAndSet(false, true)) return
        pushExecutor.execute {
            if (!runtimeActive) return@execute
            try {
                val daemon = weTypeEngine ?: return@execute
                val liveIdentity = daemon.currentIdentityJson()
                    .ifBlank { XSharedPreferences.getString(IDENTITY_KEY, "") }
                if (liveIdentity.isBlank()) return@execute
                val pairingName = DeviceName.forPairing()
                val group = runCatching {
                    WeChatPairing.fetchGroupInfo(liveIdentity, pairingName)
                }.onFailure {
                    Log.w("WeType group refresh from push failed", it)
                    reportRuntimeIssue("group", "group refresh failed", it)
                }.getOrNull() ?: return@execute
                if (!runtimeActive) return@execute
                Log.i(
                    "WeType group refresh from push id=${group.groupId} " +
                        "fs=${group.funcSwitch} hv=${group.hotWordVersion}",
                )
                daemon.setGroupSync(group.groupId, group.funcSwitch, group.hotWordVersion)
                ClipboardSync.configure(
                    context.applicationContext,
                    liveIdentity,
                    pairingName,
                    group.groupId,
                    group.funcSwitch,
                    group.devices.map { it.uin }.toSet(),
                    onIssue = ::onClipboardIssue,
                )
                clearRuntimeIssue("group")
                broadcastGroupChanged(
                    context,
                    group.groupId,
                    group.funcSwitch,
                    group.hotWordVersion,
                )
            } finally {
                pushRefreshPending.set(false)
            }
        }
    }

    private fun hookFailure(name: String, t: Throwable) {
        hookFailures.add(name)
        Log.w("WeType hook failed: $name", t)
    }

    private fun initPushWithRetry(
        context: Context,
        baseDir: File,
        identityJson: String,
        attempt: Int = 0,
    ) {
        if (!runtimeActive || !XSharedPreferences.getBoolean(EngineGuest.PREF_IMPORTED, true)) return
        val started = runCatching {
            WeTypePush.initialize(
                File(baseDir, "lib"),
                File(baseDir, "work"),
                identityJson,
                onNotify = { type, data ->
                    if (runtimeActive) handlePushNotify(context, type, data)
                },
                onConnection = { connected ->
                    if (runtimeActive && connected) ClipboardSync.onWsConnected()
                },
                onResult = { ready ->
                    if (runtimeActive) {
                        Log.i("WeType push -> $ready")
                        if (ready) {
                            clearRuntimeIssue("push")
                        } else {
                            reportRuntimeIssue("push", "wetap init failed")
                            schedulePushRetry(context, baseDir, identityJson, attempt)
                        }
                    }
                },
            )
        }.onFailure {
            Log.w("WeType push init failed", it)
            reportRuntimeIssue("push", "push init failed", it)
        }.isSuccess
        if (!started && runtimeActive) {
            schedulePushRetry(context, baseDir, identityJson, attempt)
        }
    }

    private fun schedulePushRetry(
        context: Context,
        baseDir: File,
        identityJson: String,
        attempt: Int,
    ) {
        if (!runtimeActive || !XSharedPreferences.getBoolean(EngineGuest.PREF_IMPORTED, true)) return
        val delay = PUSH_RETRY_DELAYS.getOrElse(attempt) { PUSH_RETRY_MAX_DELAY_MS }
        Log.i("WeType push retry in ${delay}ms attempt=${attempt + 1}")
        mainHandler.postDelayed({
            if (!runtimeActive ||
                !XSharedPreferences.getBoolean(EngineGuest.PREF_IMPORTED, true)
            ) return@postDelayed
            pushExecutor.execute {
                if (runtimeActive) {
                    initPushWithRetry(context, baseDir, identityJson, attempt + 1)
                }
            }
        }, delay)
    }

    private fun hostVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }.getOrDefault("unknown")

    private fun writeRuntimeStatus(baseDir: File, failures: List<String>, error: String) {
        RuntimeDiagnostics.update(
            baseDir,
            hookFailures = failures,
            engineReady = false,
            lastError = error,
        )
    }

    private fun reportRuntimeIssue(source: String, message: String, error: Throwable? = null) {
        runtimeStatusDir?.let { RuntimeDiagnostics.reportIssue(it, source, message, error) }
    }

    private fun clearRuntimeIssue(source: String) {
        runtimeStatusDir?.let { RuntimeDiagnostics.clearIssue(it, source) }
    }

    private fun onClipboardIssue(source: String, message: String?) {
        if (message == null) clearRuntimeIssue(source) else reportRuntimeIssue(source, message)
    }

    private fun releaseRuntime(context: Context, reason: String, clearClipboard: Boolean) {
        runtimeActive = false
        val receiver = engineReceiver
        engineReceiver = null
        if (receiver != null) {
            runCatching { context.unregisterReceiver(receiver) }
                .onFailure { Log.w("WeType receiver unregister failed", it) }
        }
        mainHandler.removeCallbacksAndMessages(null)
        pushRefreshPending.set(false)
        WeTypePush.stop()
        if (clearClipboard) ClipboardSync.clear(context) else ClipboardSync.stop()
        WeTypeCos.unbind()
        val activeEngine = weTypeEngine
        engine = null
        weTypeEngine = null
        refs = null
        imeService = null
        executor.shutdownNow()
        feedExecutor.shutdownNow()
        pushExecutor.shutdownNow()
        runCatching { activeEngine?.stop() }
            .onFailure { Log.w("WeType engine stop failed", it) }
        runtimeStatusDir = null
        Log.i("WeType kernel released: $reason")
    }

    private fun setup(context: Context) {
        if (!XSharedPreferences.getBoolean(EngineGuest.PREF_IMPORTED, true)) {
            // The module cleared the import. Clean everything this module
            // persisted in Gboard's own data dir with Gboard's uid: the whole
            // guest engine directory and the DexKit lookup cache. Keep all
            // hooks uninstalled.
            val guestDir = File(context.dataDir, "app_${EngineGuest.DIR_NAME}")
            runCatching { guestDir.deleteRecursively() }
            DexKitCache.clearCache(context)
            releaseRuntime(context, "engine not imported", clearClipboard = true)
            Log.lsposed("WeType kernel skipped: engine not imported (guest + cache cleaned)")
            return
        }
        val baseDir = context.getDir(EngineGuest.DIR_NAME, Context.MODE_PRIVATE)
        val meta = File(baseDir, EngineGuest.META_NAME)
        if (!EngineGuest.isImported(meta)) {
            releaseRuntime(context, "engine metadata invalid", clearClipboard = true)
            Log.lsposed("WeType kernel skipped: engine not imported")
            return
        }
        runtimeActive = true
        runtimeStatusDir = baseDir
        Log.i("WeType kernel init Gboard version=${hostVersion(context)}")
        val refsResult = runCatching {
            DexKitCache.open(context, context.applicationInfo.sourceDir)
        }
        refsResult.onFailure { Log.lsposedError("WeType kernel init failed", it) }
        val refs = refsResult.getOrNull()
        if (refs == null) {
            writeRuntimeStatus(
                baseDir,
                listOf("DexKitCache"),
                refsResult.exceptionOrNull()?.message ?: "Gboard structure resolution failed",
            )
            releaseRuntime(context, "DexKitCache unavailable", clearClipboard = false)
            return
        }
        this.refs = refs
        val moduleApk = ModuleApk.locate()
        if (moduleApk == null) {
            Log.lsposedError("Cannot locate the module APK in Gboard")
            writeRuntimeStatus(baseDir, listOf("ModuleApk"), "Module APK not found")
            releaseRuntime(context, "module APK missing", clearClipboard = false)
            return
        } else {
            // Dedicated app-private dir: does not overlap Gboard's own files.
            val baseDir = context.getDir("wetype_engine_guest", Context.MODE_PRIVATE)
            val identityJson = XSharedPreferences.getString(IDENTITY_KEY, "")
            val uin = runCatching {
                if (identityJson.isBlank()) "" else
                    JSONObject(identityJson).optLong("uin").toString()
            }.getOrDefault("")
            val daemon = EngineDaemon(
                moduleApk = moduleApk,
                baseDir = baseDir,
                uin = uin,
                identityJson = identityJson,
                logEnabled = XSharedPreferences.getBoolean(ENGINE_LOG_SWITCH, false),
            )
            engine = daemon
            weTypeEngine = daemon
            applyEngineSwitches(daemon)
            daemon.candidateEventSink = { input, known ->
                mainHandler.post { onEngineCandidateEvent(input, known) }
            }
            daemon.cloudEventSink = {
                mainHandler.post { onEngineCloudEvent() }
            }
            WeTypeCos.bind(daemon)
            engineReceiver ?: run {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(receiverContext: Context, intent: Intent) {
                        val expected = XSharedPreferences.getString(SNAPSHOT_TOKEN_KEY, "")
                        val token = intent.getStringExtra(EngineProtocol.EXTRA_TOKEN).orEmpty()
                        if (expected.isBlank() || token != expected) return
                        val requestId = intent.getStringExtra(EngineProtocol.EXTRA_REQUEST_ID).orEmpty()
                        val action = intent.getStringExtra(EngineProtocol.EXTRA_ACTION).orEmpty()
                        val payloadRaw = intent.getStringExtra(EngineProtocol.EXTRA_PAYLOAD).orEmpty()
                        executor.execute {
                            var ok = true
                            var error = ""
                            var data: JSONObject? = null
                            try {
                                val current = weTypeEngine ?: error("engine_offline")
                                val payload = if (payloadRaw.isBlank()) {
                                    JSONObject()
                                } else {
                                    runCatching { JSONObject(payloadRaw) }.getOrDefault(JSONObject())
                                }
                                when (action) {
                                    EngineProtocol.ACTION_SYNC_STATUS -> {
                                        data = current.syncStatus()
                                    }
                                    EngineProtocol.ACTION_HOTWORDS_LIST -> {
                                        val offset = payload.optInt("offset", 0).coerceAtLeast(0)
                                        val limit = payload.optInt("limit", 50).coerceIn(1, 100)
                                        val words = current.hotWordsPage(offset, limit)
                                            ?: error("engine_offline")
                                        data = JSONObject().put(
                                            "words",
                                            JSONArray().apply {
                                                words.forEach { word -> put(hotWordJson(word)) }
                                            }
                                        )
                                    }
                                    EngineProtocol.ACTION_HOTWORDS_SET -> {
                                        val id = payload.optString("id", "")
                                        val key = payload.optString("key", "")
                                        val words = payload.optString("words", "")
                                        val result = current.setHotWord(
                                            id = id,
                                            key = key,
                                            words = words,
                                            kind = payload.optInt("kind", 0),
                                            flag = payload.optInt("flag", 0),
                                        ) ?: error("engine_offline")
                                        if (!result) error("rejected")
                                        data = JSONObject().put("ok", true)
                                    }
                                    EngineProtocol.ACTION_HOTWORDS_DELETE -> {
                                        val id = payload.optString("id", "")
                                        val key = payload.optString("key", "")
                                        val result = current.setHotWord(
                                            id = id,
                                            key = key,
                                            words = null,
                                            kind = payload.optInt("kind", 0),
                                            flag = payload.optInt("flag", 0),
                                        ) ?: error("engine_offline")
                                        if (!result) error("rejected")
                                        data = JSONObject().put("ok", true)
                                    }
                                    EngineProtocol.ACTION_GROUP_SYNC -> {
                                        val groupId = payload.optLong("groupId", 0L)
                                        val funcSwitch = payload.optLong("funcSwitch", 0L)
                                        current.setGroupSync(
                                            groupId,
                                            funcSwitch,
                                            payload.optLong("hotWordVersion", 0L),
                                        )
                                        val identity = current.currentIdentityJson()
                                            .ifBlank { XSharedPreferences.getString(IDENTITY_KEY, "") }
                                        ClipboardSync.configure(
                                            context,
                                            identity,
                                            DeviceName.forPairing(),
                                            groupId,
                                            funcSwitch,
                                            onIssue = ::onClipboardIssue,
                                        )
                                        clearRuntimeIssue("group")
                                        broadcastGroupChanged(
                                            context,
                                            groupId,
                                            funcSwitch,
                                            payload.optLong("hotWordVersion", 0L),
                                        )
                                        data = JSONObject().put("ok", true)
                                    }
                                    else -> error("unknown_action")
                                }
                            } catch (t: Throwable) {
                                ok = false
                                error = t.message?.takeIf { it.isNotBlank() } ?: "engine_error"
                                if (error == "null" || error.contains("engine_offline")) {
                                    error = "engine_offline"
                                }
                                Log.w("WeType engine request $action failed", t)
                            }
                            runCatching {
                                val reply = Intent(EngineProtocol.ACTION_REPLY)
                                    .setPackage(MODULE_PACKAGE)
                                    .putExtra(EngineProtocol.EXTRA_TOKEN, token)
                                    .putExtra(EngineProtocol.EXTRA_REQUEST_ID, requestId)
                                    .putExtra(EngineProtocol.EXTRA_OK, ok)
                                    .putExtra(EngineProtocol.EXTRA_ERROR, error)
                                    .putExtra(EngineProtocol.EXTRA_DATA, data?.toString().orEmpty())
                                receiverContext.sendBroadcast(reply)
                            }
                        }
                    }
                }
                runCatching {
                    context.registerReceiver(
                        receiver,
                        IntentFilter(EngineProtocol.ACTION_REQUEST),
                        Context.RECEIVER_EXPORTED,
                    )
                }.onFailure { Log.w("WeType engine receiver failed", it) }
                engineReceiver = receiver
            }
            executor.execute {
                if (!runtimeActive) return@execute
                runCatching { daemon.ensureStarted() }
                if (!runtimeActive) return@execute
                val liveIdentity = daemon.currentIdentityJson().ifBlank { identityJson }
                if (liveIdentity.isNotBlank()) {
                    // Keep wetap init/retry off the engine startup executor so
                    // engine login and group sync are not blocked by its 5s latch.
                    pushExecutor.execute {
                        if (runtimeActive) {
                            initPushWithRetry(context, baseDir, liveIdentity)
                        }
                    }
                }
                runCatching {
                    Log.i("WeType engine net -> ${daemon.networkLogin()}")
                }
                // Real libime_net login completes asynchronously (handshake +
                // WebSocket); give it time to finish before notifying GROUP.
                runCatching { Thread.sleep(2000) }
                if (!runtimeActive) return@execute
                if (liveIdentity.isNotBlank()) {
                    val pairingName = DeviceName.forPairing()
                    runCatching {
                        val group = WeChatPairing.fetchGroupInfo(liveIdentity, pairingName)
                        if (!runtimeActive) return@execute
                        Log.i("WeType group sync id=${group.groupId} fs=${group.funcSwitch} " +
                            "hv=${group.hotWordVersion}")
                        daemon.setGroupSync(group.groupId, group.funcSwitch, group.hotWordVersion)
                        ClipboardSync.configure(
                            context,
                            liveIdentity,
                            pairingName,
                            group.groupId,
                            group.funcSwitch,
                            group.devices.map { it.uin }.toSet(),
                            onIssue = ::onClipboardIssue,
                        )
                        clearRuntimeIssue("group")
                        broadcastGroupChanged(
                            context,
                            group.groupId,
                            group.funcSwitch,
                            group.hotWordVersion,
                        )
                    }.onFailure {
                        Log.w("WeType group sync failed", it)
                        reportRuntimeIssue("group", "group sync failed", it)
                    }
                }
            }
        }

        runCatching {
            InputMethodService::class.java
                .getDeclaredMethod("onCreate")
                .apply { isAccessible = true }
                .createHook {
                    after { param ->
                        (param.thisObject as? InputMethodService)?.let { imeService = it }
                    }
                }
        }.onFailure { hookFailure("InputMethodService", it) }

        runCatching {
            InputMethodService::class.java
                .getDeclaredMethod(
                    "onCurrentInputMethodSubtypeChanged",
                    android.view.inputmethod.InputMethodSubtype::class.java,
                )
                .apply { isAccessible = true }
                .createHook {
                    after { param ->
                        val subtype = param.args[0] as? android.view.inputmethod.InputMethodSubtype
                        subtypeLanguage = runCatching { subtype?.languageTag }.getOrNull().orEmpty()
                        mainHandler.post { onInputSessionEnded("subtypeChanged") }
                    }
                }
        }.onFailure { hookFailure("subtype", it) }

        runCatching {
            InputMethodService::class.java
                .getDeclaredMethod("onWindowHidden")
                .apply { isAccessible = true }
                .createHook {
                    after { onInputSessionEnded("windowHidden") }
                }
        }.onFailure { hookFailure("window hidden", it) }

        runCatching {
            InputMethodService::class.java
                .getDeclaredMethod(
                    "onStartInputView",
                    android.view.inputmethod.EditorInfo::class.java,
                    Boolean::class.javaPrimitiveType,
                )
                .apply { isAccessible = true }
                .createHook {
                    after { ClipboardSync.onWindowShown() }
                }
        }.onFailure { hookFailure("window shown", it) }

        runCatching {
            InputMethodService::class.java
                .getDeclaredMethod(
                    "onConfigurationChanged",
                    android.content.res.Configuration::class.java,
                )
                .apply { isAccessible = true }
                .createHook {
                    after {
                        hardwareKeyboardMode = false
                        engine?.let { applyEngineSwitches(it) }
                    }
                }
        }.onFailure { hookFailure("configuration change", it) }

        runCatching {
            val readingMethod = refs.methodReadingContent
                ?: error("reading content method not found")
            readingMethod.createHook {
                    after { param ->
                        val reading = ((param.result as? CharSequence)?.toString() ?: "")
                            .let(::normalize)
                        val t9 = param.thisObject.javaClass.name
                            .endsWith("HmmPinyinT9DecodeProcessor")
                        if (t9 != t9Mode) {
                            t9Mode = t9
                            Log.i("WeType T9 mode=$t9")
                        }
                        if (reading != lastReading) {
                            lastReading = reading
                            if (reading.isEmpty()) clearLocalState()
                        }
                    }
                }
        }.onFailure { hookFailure("reading text", it) }

        runCatching {
            val m = refs.classCandidateView.declaredMethods.firstOrNull {
                it.parameterCount == 3 && it.parameterTypes[0] == List::class.java
            } ?: error("candidate view update not found")
            m.isAccessible = true
            m.createHook {
                before { param ->
                    val list = param.args[0] as? List<*> ?: return@before
                    val controller = param.thisObject ?: return@before
                    val info = candidateViewHolderInfo(controller.javaClass)
                    val holder = runCatching { info.first.firstOrNull()?.get(controller) }
                        .getOrNull() as? android.view.View
                    candidateTopHolder = holder
                    // 非空候选需要手动显示 holder（直接走 consumer 绕过了
                    // KeyboardViewController.show）。空列表时 DualCandidatesViewController.f()
                    // 会直接 return，不能只把 holder 设 GONE（那会绕过 managed 视图
                    // 切换，同级 AccessPointsBar 工具栏无法恢复）；调用其 q() 走
                    // KeyboardViewController.hide 隐藏候选并恢复工具栏。
                    if (list.isNotEmpty()) {
                        holder?.visibility = android.view.View.VISIBLE
                    } else {
                        runCatching {
                            controller.javaClass.getMethod("q").invoke(controller)
                        }.onFailure { Log.w("WeType hide candidates failed", it) }
                    }
                    if (list !== asyncList) {
                        if (associationVisible) {
                            // Gboard cleared/replaced the candidate view on its
                            // own (e.g. after committing); the association is no
                            // longer displayed.
                            associationVisible = false
                            associationIndices = emptyMap()
                            associationEpoch++
                        }
                        return@before
                    }
                    // Gboard's DualCandidatesViewController.f() appends a
                    // candidate list: the fixed top strip takes the first
                    // entries and the rest is appended to the pageable
                    // "more candidates" holder. Reset BOTH holders first so a
                    // refresh (new key, syllable hint, cloud update,
                    // association) replaces instead of stacking old pages.
                    val holders = info.first.mapNotNull { f ->
                        runCatching { f.get(controller) }.getOrNull()
                    }
                    pageableHolder = holders.firstOrNull {
                        it.javaClass.name.contains("PageableCandidatesHolderView")
                    } ?: holders.getOrNull(1) ?: holders.firstOrNull()
                    info.second?.let { reset ->
                        for (h in holders) runCatching { reset.invoke(h) }
                    }
                }
            }
        }.onFailure { hookFailure("candidate view", it) }

        hookPageableCandidatesHolder()

        // Own composition path: keys are consumed here, so Gboard's Chinese
        // HMM decoder never sees pinyin input at all. The composing region is
        // maintained through InputConnection and the candidates come from the
        // WeType engine. The dispatch method is located by its -300007 constant
        // (p in 18.8.3, ff in 16.6.3).
        runCatching {
            val p = refs.methodKeyDispatch
            p.createHook {
                intercept { chain ->
                    val event = chain.args.firstOrNull()
                    if (handleKeyEventHook(event)) true else chain.proceed()
                }
            }
        }.onFailure { hookFailure("key input", it) }

        runCatching {
            val b = refs.methodKeyVoid ?: error("key void dispatch not found")
            b.createHook {
                intercept { chain ->
                    val event = chain.args.firstOrNull()
                    val softKey = event?.let {
                        runCatching { readSoftKey(it) }.getOrNull()
                    }
                    if (softKey?.code == refs.actions["READING_TEXT_SELECT"]) {
                        Log.i("WeType shell reading key via b")
                        val consumed = isChineseInput() &&
                            XSharedPreferences.getBoolean(key, true) && dispatchShellKey(softKey)
                        if (consumed) true else chain.proceed()
                    } else {
                        chain.proceed()
                    }
                }
            }
        }.onFailure { hookFailure("b(adao)", it) }

        // Delete key SLIDE_LEFT is the softkey action CLEAR_ALL (-10020). It is
        // handled as a special event by the input service before the IME
        // dispatcher sees it, so observe it at the service's keyboard event
        // entry and mirror the clear into our own composition state.
        runCatching {
            val m = refs.methodServiceKeyEvent ?: error("service key event method not found")
            m.createHook {
                before { param ->
                    val event = param.args.firstOrNull()
                    val clearAll = refs.actions["CLEAR_ALL"]
                    if (eventCodeOf(event) == clearAll && isChineseInput()) {
                        mainHandler.post {
                            if (hasShellComposition()) {
                                Log.i("WeType clear all")
                                clearShellComposition()
                            }
                        }
                    }
                }
            }
        }.onFailure { hookFailure("service clear all", it) }

        // Glide typing: Gboard's native gesture pipeline (PinyinGestureHandler ->
        // GESTURE/GESTURE_FINISH event -> AbstractHmmPinyinDecodeProcessor.o ->
        // HmmGestureDecoder.nativeDecode) decodes the path into scored tokens in
        // its HMM engine. Read the decoded token strings from that engine and
        // feed them to WeType instead of a self-made RDP key-center heuristic.
        runCatching {
            val pinyinBase = EzXposed.safeClassLoader.loadClass(
                "com.google.android.apps.inputmethod.libs.pinyin.AbstractHmmPinyinDecodeProcessor"
            )
            val o = pinyinBase.declaredMethods.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0] == refs.classKeyEvent &&
                    it.returnType == java.lang.Boolean.TYPE
            } ?: error("AbstractHmmPinyinDecodeProcessor gesture method not found")
            o.isAccessible = true
            o.createHook {
                intercept { chain ->
                    val event = chain.args.getOrNull(0)
                    val finish = eventCodeOf(event) == refs.actions["GESTURE_FINISH"]
                    val result = chain.proceed() as? Boolean ?: false
                    if (finish && result) {
                        val letters = extractHmmGestureLetters(chain.thisObject)
                        if (letters.isNotEmpty() && isChineseInput()) {
                            Log.i("WeType native gesture letters=$letters")
                            mainHandler.post { startGlideComposition(letters) }
                        }
                    }
                    result
                }
            }
            Log.i("WeType native gesture hook ready")
        }.onFailure { hookFailure("pinyin gesture", it) }

        runCatching {
            val imeCls = EzXposed.safeClassLoader.loadClass(
                "com.google.android.libraries.inputmethod.ime.processor.ProcessorBasedIme"
            )
            val dL = imeCls.declaredMethods.firstOrNull {
                it.parameterCount == 1 &&
                    it.parameterTypes[0] == refs.classCandidate &&
                    it.returnType == java.lang.Void.TYPE
            }
            dL?.apply { isAccessible = true }?.createHook {
                intercept { chain ->
                    val candidate = chain.args.firstOrNull()
                    val currentRefs = refs
                    if (candidate != null && currentRefs != null &&
                        XSharedPreferences.getBoolean(key, true) && isChineseInput() &&
                        description(currentRefs, candidate) == KERNEL_MARKER
                    ) {
                        val word = text(currentRefs, candidate)
                        if (!word.isNullOrEmpty()) {
                            handleCandidateRemoved(word)
                        }
                        return@intercept true
                    }
                    val consumed = candidate != null && handleReadingCandidate(candidate)
                    if (consumed) true else chain.proceed()
                }
            }
        }.onFailure { hookFailure("reading candidate", it) }

        runCatching {
            val outputClass = EzXposed.safeClassLoader.loadClass(
                "com.google.android.libraries.inputmethod.ime.processor.OutputProcessor"
            )
            val methods = outputClass.declaredMethods.filter {
                it.parameterCount == 1 && it.returnType == java.lang.Boolean.TYPE
            }
            if (methods.isEmpty()) error("OutputProcessor event methods not found")
            val field = outputClass.declaredFields.firstOrNull { candidate ->
                candidate.type.declaredMethods.any {
                    it.parameterCount == 3 &&
                        it.parameterTypes[0] == List::class.java &&
                        it.parameterTypes[2] == java.lang.Boolean.TYPE
                }
            } ?: error("output consumer field not found")
            field.isAccessible = true
            consumerField = field
            consumerMethod = field.type.declaredMethods.first {
                it.parameterCount == 3 &&
                    it.parameterTypes[0] == List::class.java &&
                    it.parameterTypes[2] == java.lang.Boolean.TYPE
            }.apply { isAccessible = true }
            composingMethod = field.type.declaredMethods.firstOrNull {
                it.parameterCount == 3 &&
                    it.parameterTypes[0] == CharSequence::class.java &&
                    it.parameterTypes[1] == java.lang.Integer.TYPE &&
                    it.parameterTypes[2] == Any::class.java
            }?.apply { isAccessible = true }
            readingMethod = field.type.declaredMethods.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0] == List::class.java &&
                    it.returnType == java.lang.Void.TYPE
            }?.apply { isAccessible = true }
            methods.forEach { method ->
                method.isAccessible = true
                method.createHook {
                    before { param -> lastOutput = param.thisObject }
                }
            }
        }.onFailure { hookFailure("OutputProcessor", it) }

        // Gboard's HMM decoder publishes candidate events through this single
        // static factory: `(list, current, hasNext, source)`. Both the visible
        // strip and the text committed by space come from the event it builds,
        // so replacing the arguments here replaces the decoder's result itself
        // instead of patching one consumer afterwards.
        refs.methodBuildCandidateEvent.createHook {
            before { param ->
                if (!XSharedPreferences.getBoolean(key, true)) return@before
                val reading = lastReading
                    ?.takeIf { it.length >= MIN_INPUT_LENGTH }
                    ?: return@before
                val batch = fetch(reading) ?: return@before
                if (batch.isEmpty) return@before
                val built = buildList(refs, batch) ?: return@before
                val first = built.first()
                val hasNext = built.size > 6
                param.args[0] = built
                param.args[1] = first
                param.args[2] = hasNext
            }
        }

        // Space commits the text produced by Gboard's own HMM decoder, not the
        // candidate event (verified with a probe: `af("你好", …, true)` while
        // our strip's first candidate was `你号`). The committed text is decided
        // inside the native decoder, so this commit funnel is the only place to
        // hand it the engine's pick while composing.
        runCatching {
            refs.methodCommit.createHook {
                before { param ->
                    val text = param.args[0] as? CharSequence ?: return@before
                    val reading = lastReading ?: return@before
                    if (reading.isEmpty()) return@before
                    if (committingOurSelection) return@before
                    val batch = engineBatch ?: return@before
                    val first = batch.words.firstOrNull() ?: return@before
                    if (text.toString() == first) return@before
                    param.args[0] = first
                    val index = selectIndices[first] ?: batch.indices.firstOrNull() ?: 0
                    Log.i("WeType space commit replaced \"$text\" -> $first (index=$index)")
                    executor.execute {
                        if (isNewComposition(reading)) return@execute
                        runCatching { engine?.select(index) }
                        val association = runCatching { engine?.association() }.getOrNull()
                        if (association != null && !association.isEmpty) {
                            mainHandler.post {
                                if (!isNewComposition(reading)) showAssociation(association)
                            }
                        }
                    }
                }
            }
        }.onFailure { hookFailure("commit", it) }

        refs.methodSelect.createHook {
            before { param ->
                val candidate = param.args[0] ?: return@before
                val commit = param.args[1] as? Boolean ?: false
                if (!commit) return@before
                val marker = description(refs, candidate) ?: return@before
                if (marker == READING_MARKER) {
                    if (handleReadingCandidate(candidate)) param.result = true
                    return@before
                }
                if (marker != KERNEL_MARKER && marker != SEQ_MARKER) return@before
                val word = text(refs, candidate) ?: return@before
                val reading = lastReading.orEmpty()
                val index = if (marker == SEQ_MARKER) {
                    associationIndices[word]
                } else {
                    selectIndices[word]
                }
                if (isChineseInput() && (shellBuffer.isNotEmpty() || marker == SEQ_MARKER)) {
                    val withComposition = shellBuffer.isNotEmpty()
                    postAfterFeeds {
                        commitShell(withComposition, word, index)
                    }
                    param.result = true
                    return@before
                }
                runCatching {
                    committingOurSelection = true
                    try {
                        refs.methodCommit.invoke(param.thisObject, word, reading, 3, true)
                    } finally {
                        committingOurSelection = false
                    }
                    val afterCommitContext = captureInputContext(0)
                    if ((marker == KERNEL_MARKER || marker == SEQ_MARKER) && index != null) {
                        executor.execute {
                            // The composition is being cleared right after the
                            // commit; only a *new* reading means the suggestion is
                            // already stale.
                            if (isNewComposition(reading)) return@execute
                            afterCommitContext?.let { engine?.setInputContext(it) }
                            val ok = runCatching { engine?.select(index) }.getOrDefault(false)
                            Log.i("WeType association select index=$index ok=$ok")
                            val batch = runCatching { engine?.association() }.getOrNull()
                            if (batch != null && !batch.isEmpty) {
                                Log.i("WeType association -> ${batch.words}")
                                mainHandler.post {
                                    if (!isNewComposition(reading)) showAssociation(batch)
                                }
                            }
                        }
                    }
                    clearLocalState()
                    Log.i("WeType committed $word ($marker, index=$index)")
                }.onFailure { Log.w("WeType commit failed", it) }
                param.result = true
            }
        }

        // Left syllable column: Gboard turns a reading-column click into the
        // native READING_TEXT_SELECT operation (SoftKeyDef action -10003,
        // InputBundle -> ProcessorBasedIme.s -> BaseDecodeProcessor.Z). Hook
        // that handler instead of interpreting raw ScrollView touch events;
        // the ScrollView then keeps its own scrolling/click semantics.
        runCatching {
            val select = refs.methodReadingSelect ?: error("reading select handler not found")
            Log.i("WeType reading select hook=${select.name}")
            select.createHook {
                intercept { chain ->
                    val candidate = chain.args.getOrNull(0)
                    val selected = chain.args.getOrNull(1) as? Boolean ?: false
                    val handled = selected && candidate != null &&
                        runCatching { handleReadingCandidate(candidate) }.getOrDefault(false)
                    if (handled) true else chain.proceed()
                }
            }
        }.onFailure { hookFailure("reading select", it) }

        // Match Gboard's InputBundle abort on input-view end/restart: drop any
        // uncommitted composition instead of letting it survive a keyboard hide.
        runCatching {
            refs.methodFinishInputView?.createHook {
                before { onInputSessionEnded("finishInputView") }
            }
            refs.methodFinishInput?.createHook {
                before { onInputSessionEnded("finishInput") }
            }
            refs.methodStartInputView?.createHook {
                before { param ->
                    onInputSessionStarted(param.args.getOrNull(0) as? android.view.inputmethod.EditorInfo)
                }
            }
        }.onFailure { hookFailure("input lifecycle", it) }

        weTypeEngine?.setHookFailures(hookFailures)
        Log.lsposed("WeType kernel ready")
        if (hookFailures.isNotEmpty()) {
            Log.lsposedWarn("WeType kernel degraded: failed hooks=${hookFailures.joinToString(",")}")
        }
    }

    // ---------- own composition (Gboard's Chinese HMM is bypassed) ----------

    private data class SoftKey(
        val code: Int,
        val text: String?,
        val data: Any?,
        val intention: String? = null,
        /** True when the event carries a physical KeyEvent (hardware keyboard). */
        val physical: Boolean = false,
        /** Key action enum name (PRESS / SLIDE_LEFT / UP...). */
        val action: String? = null,
    )

    private fun eventItems(event: Any): Array<*>? {
        val refs = refs ?: return null
        val arr = runCatching { refs.fieldKeyItems.get(event) as? Array<*> }.getOrNull()
        return arr?.takeIf { it.isNotEmpty() }
    }

    /**
     * Event code: `adao.a()` returns the first key item code; resolved by
     * signature `()I` on the key event class (GboardRefs.methodKeyEventCode).
     */
    private fun eventCodeOf(event: Any?): Int? {
        if (event == null) return null
        val refs = refs ?: return null
        return runCatching { refs.methodKeyEventCode.invoke(event) as? Int }.getOrNull()
    }

    private fun readSoftKey(event: Any): SoftKey? {
        val refs = refs ?: return null
        // Gboard's pinyin decoder ignores key action DOWN/UP
        // (AbstractHmmPinyinDecodeProcessor.o checks adao.a against agkm.h/i);
        // physical DOWN is still action PRESS and is handled below via its
        // KeyEvent action.
        val action = runCatching { refs.fieldKeyAction.get(event)?.toString() }.getOrNull()
        if (action == "DOWN" || action == "UP") return null
        val keyEvent = runCatching {
            refs.fieldKeyKeyEvent?.get(event) as? android.view.KeyEvent
        }.getOrNull()
        val physical = keyEvent != null
        val array = eventItems(event)
        if (array != null) {
            val readingSelect = refs.actions["READING_TEXT_SELECT"]
            val plainText = refs.actions["PLAIN_TEXT"]
            val alphabet = refs.actions["ALPHABET"]
            for (item in array) {
                if (item == null) continue
                val code = runCatching {
                    refs.fieldKeyItemCode.getInt(item)
                }.getOrNull() ?: continue
                val data = runCatching { refs.fieldKeyItemData.get(item) }.getOrNull()
                // Positive codes are Android keycodes. Negative codes are
                // Gboard special actions resolved from its keycode table; the
                // decoder consumes only text keys (PLAIN_TEXT/ALPHABET) and
                // READING_TEXT_SELECT. Other negative codes are internal
                // notices (e.g. SHOW_KEYBOARD_VIEW carrying an agpa enum).
                if (code < 0 &&
                    code != readingSelect &&
                    code != plainText &&
                    code != alphabet
                ) continue
                val intention = runCatching {
                    refs.fieldKeyItemIntention.get(item)?.toString()
                }.getOrNull()
                return SoftKey(code, data as? String, data, intention, physical, action)
            }
        }
        if (keyEvent == null || keyEvent.action != android.view.KeyEvent.ACTION_DOWN) {
            return null
        }
        val chars = keyEvent.unicodeChar.takeIf { it > 0 }
            ?.let { String(Character.toChars(it)) }
        return SoftKey(keyEvent.keyCode, chars, chars, physical = true, action = action)
    }

    /** Handles a key event through the p/b dispatch hooks; true if consumed. */
    private fun handleKeyEventHook(event: Any?): Boolean {
        val softKey = event?.let {
            runCatching { readSoftKey(it) }.getOrNull()
        }
        return softKey != null && isChineseInput() &&
            XSharedPreferences.getBoolean(key, true) && dispatchShellKey(softKey)
    }

    private fun isChineseInput(): Boolean {
        val cached = subtypeLanguage
        if (cached.isNotEmpty()) return cached.startsWith("zh", ignoreCase = true)
        val manager = runCatching {
            imeService?.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        }.getOrNull() ?: return false
        val subtype = runCatching { manager.currentInputMethodSubtype }.getOrNull() ?: return false
        val tag = runCatching { subtype.languageTag }.getOrNull() ?: return false
        return tag.startsWith("zh", ignoreCase = true)
    }

    /**
     * Decides on the processor thread whether the key belongs to our composition
     * and posts the work to the main thread (input connection calls and the
     * candidate strip must run there).
     */
    private fun dispatchShellKey(softKey: SoftKey): Boolean {
        return dispatchShellKeyInner(softKey)
    }

    private fun dispatchShellKeyInner(softKey: SoftKey): Boolean {
        val refs = refs ?: return false
        if (softKey.physical && !hardwareKeyboardMode) {
            hardwareKeyboardMode = true
            engine?.let { applyEngineSwitches(it) }
            Log.i("WeType hardware keyboard mode")
        }
        if (softKey.code != android.view.KeyEvent.KEYCODE_SPACE) lastSpaceTapAt = 0L
        return when {
        softKey.code in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 &&
            (softKey.intention != "DECODE" || softKey.physical) -> {
            // 数字页/符号页的数字键：intention 为空（T9 键为 DECODE）。
            // 有组合时先提交候选再插入字面数字，否则交给 Gboard 原生插入。
            val text = softKey.data as? String ?: return false
            if (text.isEmpty()) return false
            if (!hasShellComposition()) return false
            postAfterFeeds {
                commitShell(true)
                runCatching {
                    imeService?.currentInputConnection?.commitText(text, 1)
                }
            }
            true
        }
        // Uppercase letters (Shift/大写 or Caps Lock) are literal English
        // text, never pinyin: WeType's process_input only accepts lowercase
        // [a-z] (and Gboard's own Chinese decoder rejects uppercase from the
        // HMM input as well, e.g. AbstractHmmPinyinDecodeProcessor.n). Commit
        // the pending composition first, then insert the uppercase character.
        softKey.code in android.view.KeyEvent.KEYCODE_A..android.view.KeyEvent.KEYCODE_Z &&
            softKey.text?.firstOrNull()?.let { it in 'A'..'Z' } == true -> {
            val text = softKey.text
            postAfterFeeds {
                val committed = hasShellComposition()
                if (committed) commitShell(true)
                runCatching {
                    imeService?.currentInputConnection?.commitText(text, 1)
                }
                if (associationVisible) clearAssociations()
                clearLocalState()
                val inputContext = captureInputContext(0)
                if (committed) {
                    // commitShell() captured the context before the uppercase
                    // character; refresh it so association/select sees the A.
                    pendingCommitContext = inputContext
                } else if (inputContext != null) {
                    feedExecutor.execute { engine?.setInputContext(inputContext) }
                }
            }
            true
        }
        softKey.code in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 ||
            softKey.code in android.view.KeyEvent.KEYCODE_A..android.view.KeyEvent.KEYCODE_Z -> {
            shellPending++
            postShellMain {
                try {
                    appendShellKey(softKey)
                } finally {
                    if (shellPending > 0) shellPending--
                }
            }
            true
        }
        softKey.code == android.view.KeyEvent.KEYCODE_SPACE -> {
            if (hasShellComposition()) {
                lastSpaceTapAt = 0L
                postAfterFeeds { commitShell(true) }
                true
            } else if (handleDoubleSpacePeriod()) {
                true
            } else {
                false
            }
        }
        softKey.code == android.view.KeyEvent.KEYCODE_DEL -> {
            if (hasShellComposition()) {
                postShellMain { backspaceShell() }
                true
            } else {
                // 无组合输入且联想条确实可见时，第一次删除只隐藏联想并恢复
                // Gboard 工具栏，不删除编辑器文本；若联想条不可见（状态遗留）
                // 则不拦截这次删除，直接交给 Gboard 删除文本。
                if (associationVisible) {
                    if (isAssociationVisible()) {
                        associationIndices = emptyMap()
                        associationVisible = false
                        mainHandler.post { clearAssociations() }
                        true
                    } else {
                        Log.i("WeType stale association cleared on delete")
                        associationIndices = emptyMap()
                        associationVisible = false
                        associationEpoch++
                        false
                    }
                } else {
                    false
                }
            }
        }
        softKey.code == android.view.KeyEvent.KEYCODE_ENTER ||
            softKey.code == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> {
            // 回车：组合中的拼音未选词时，直接把原始字母串上屏（官方行为），
            // 不提交候选，也不把回车本身再交给编辑器。
            if (hasShellComposition()) {
                postAfterFeeds { commitShellRaw() }
                true
            } else {
                false
            }
        }
        softKey.code == refs.actions["READING_TEXT_SELECT"] -> {
            val candidate = softKey.data ?: return false
            return handleReadingCandidate(candidate)
        }
        softKey.code == refs.actions["PLAIN_TEXT"] || softKey.code == refs.actions["ALPHABET"] -> {
            val text = softKey.data as? String ?: return false
            if (text.isEmpty() || !hasShellComposition()) return false
            val mapped = refs.punctuation.convert(text)
            postAfterFeeds {
                commitShell(true)
                runCatching {
                    imeService?.currentInputConnection?.commitText(mapped, 1)
                }
            }
            true
        }
        softKey.code == android.view.KeyEvent.KEYCODE_APOSTROPHE && hasShellComposition() -> {
            // Gboard 中文在组合中把 Shift 键换成「分词」键（KEYCODE_APOSTROPHE）。
            // 26 键/9 键都向引擎发送官方 process_input "u '"，让引擎按分词边界
            // 重新切分（如 xi'an → 西安，而不是 xian → 先）；组合串保留 ' 显示。
            postShellSeparator()
            true
        }
        else -> false
        }
    }

    private fun appendShellSeparator() {
        val daemon = engine ?: return
        if (shellBuffer.isEmpty() && shellSegments.isEmpty()) return
        shellBuffer.append('\'')
        associationVisible = false
        val gen = shellGeneration.incrementAndGet()
        setShellComposing(shellDisplay())
        feedExecutor.execute {
            val batch = runCatching { daemon.separator() }.getOrNull()
            mainHandler.post {
                if (gen != shellGeneration.get()) return@post
                if (batch != null) {
                    shellBatch = batch
                    setShellComposing(shellDisplay())
                    pushShellSyllables(batch)
                    pushShellCandidates()
                } else {
                    Log.w("WeType separator failed")
                }
            }
        }
    }

    /** Posts phrase separator work after pending commits. */
    private fun postShellSeparator() {
        if (pendingCommits.get() > 0) {
            feedExecutor.execute { mainHandler.post { appendShellSeparator() } }
        } else {
            mainHandler.post { appendShellSeparator() }
        }
    }

    private fun appendShellKey(softKey: SoftKey) {
        val ch = when {
            softKey.code in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> {
                val digit = if (softKey.code == android.view.KeyEvent.KEYCODE_0) '0'
                    else ('1' + (softKey.code - android.view.KeyEvent.KEYCODE_1))
                if (digit !in '2'..'9') return
                if (shellBuffer.isEmpty()) {
                    shellT9 = true
                } else if (!shellT9) {
                    // Layout switched mid-composition; do not append T9 digits
                    // to a 26-key letter buffer.
                    return
                }
                digit
            }
            else -> {
                if (shellBuffer.isEmpty()) {
                    shellT9 = false
                } else if (shellT9) {
                    // Layout switched mid-composition; do not append letters
                    // to a T9 digit buffer.
                    return
                }
                softKey.text?.lowercase()?.firstOrNull()?.takeIf { it in 'a'..'z' }
                    ?: return
            }
        }
        appendShellChar(ch)
    }

    /**
     * Engine-driven edit stack. `drop_last` implements WeType's PinyinV2
     * DropLast: it pops the most recent edit operation — last pending letter,
     * last syllable hint ("replay syllable hint selection") or last converted
     * candidate segment ("try pop confirmed_ / replay history") — matching
     * Gboard's own edit-stack backspace (AbstractHmmChineseDecodeProcessor.ab).
     * The returned candidate event's `input` tells which operation the engine
     * actually popped, so the adapter mirrors it instead of pre-deciding.
     */
    private fun backspaceShell() {
        val daemon = engine ?: return
        if (shellBuffer.isEmpty() && shellSegments.isEmpty()) return
        // Serialize behind pending engine feeds (e.g. a syllable hint whose
        // result updates shell state on the main thread): take the state
        // snapshot on the main thread after earlier feed tasks have posted
        // their updates, then run drop_last on the feed thread.
        feedExecutor.execute {
            val latch = java.util.concurrent.CountDownLatch(1)
            var gen = 0
            var beforeFed = ""
            var lastSegment: ShellSegment? = null
            var trailingSeparator = false
            var empty = false
            mainHandler.post {
                if (shellBuffer.isEmpty() && shellSegments.isEmpty()) {
                    empty = true
                } else {
                    gen = shellGeneration.incrementAndGet()
                    beforeFed = shellFed.toString()
                    lastSegment = shellSegments.lastOrNull()
                    val last = shellBuffer.lastOrNull()
                    trailingSeparator = last != null &&
                        !(if (shellT9) last in '2'..'9' else last in 'a'..'z')
                }
                latch.countDown()
            }
            runCatching { latch.await() }
            if (empty) return@execute
            val dropped = runCatching { daemon.dropLast(1) }.getOrNull()
            mainHandler.post {
                if (gen != shellGeneration.get()) return@post
                if (dropped == null) {
                    Log.w("WeType backspace drop_last failed")
                    return@post
                }
                val input = dropped.input
                val seg = lastSegment
                fun matches(expected: String): Boolean =
                    if (shellT9) input.length == expected.length else input == expected
                when {
                    trailingSeparator -> {
                        // 分词键已送引擎（pending input 中的分隔符）；drop_last
                        // 删除该分隔符后本地也移除末尾的 '，已送字母/数字不变。
                        if (shellBuffer.isNotEmpty()) {
                            val last = shellBuffer.last()
                            val fed = if (shellT9) last in '2'..'9' else last in 'a'..'z'
                            if (!fed) shellBuffer.setLength(shellBuffer.length - 1)
                        }
                        Log.i("WeType separator removed via drop_last")
                    }
                    seg != null && matches(seg.fed + beforeFed) -> {
                        shellSegments.removeAt(shellSegments.lastIndex)
                        shellBuffer.insert(0, seg.raw)
                        shellFed.insert(0, seg.fed)
                        Log.i("WeType segment undone via drop_last word=${seg.word}")
                    }
                    matches(beforeFed) -> {
                        Log.i("WeType hint/op undone via drop_last")
                    }
                    beforeFed.isNotEmpty() && matches(beforeFed.dropLast(1)) -> {
                        var idx = shellBuffer.length - 1
                        while (idx >= 0) {
                            val c = shellBuffer[idx]
                            val fed = if (shellT9) c in '2'..'9' else c in 'a'..'z'
                            if (fed) {
                                shellBuffer.deleteCharAt(idx)
                                break
                            }
                            idx--
                        }
                        if (shellFed.isNotEmpty()) shellFed.setLength(shellFed.length - 1)
                    }
                    else -> {
                        // Syllable hint undo can change the pending input to a
                        // different spelling/length (e.g. cesui -> ceshi); trust
                        // the engine event input and resync the adapter state.
                        val synced = if (shellT9) t9DigitsOf(input) else input.filter { it in 'a'..'z' }
                        if (synced.isNotEmpty()) {
                            if (shellT9) {
                                shellFed.setLength(0)
                                shellFed.append(synced)
                                shellBuffer.setLength(0)
                                shellBuffer.append(synced)
                            } else {
                                replaceShellFedLetters(synced)
                            }
                            Log.i("WeType state resynced via drop_last input=$input")
                        } else {
                            Log.w("WeType backspace state mismatch input=$input fed=$beforeFed")
                            return@post
                        }
                    }
                }
                if (shellBuffer.isEmpty() && shellSegments.isEmpty()) {
                    resetShellEmpty()
                    return@post
                }
                shellBatch = dropped
                setShellComposing(shellDisplay())
                pushShellSyllables(dropped)
                pushShellCandidates()
            }
        }
    }

    /** Applies the 拼写 Plus and 辅助输入 settings before a new engine session is created. */
    private fun applyEngineSwitches(daemon: PinyinEngine) {
        daemon.setCloudEnabled(XSharedPreferences.getBoolean(CLOUD_SWITCH, true))
        daemon.setPlusOptions(
            smart = XSharedPreferences.getBoolean(PLUS_SMART_SPELLING, true),
            correct = XSharedPreferences.getBoolean(PLUS_SPELLING_CORRECT, true),
            emoji = XSharedPreferences.getBoolean(PLUS_EMOJI, true),
            kaomoji = XSharedPreferences.getBoolean(PLUS_KAOMOJI, true),
        )
        var fuzzyMask = 0
        if (XSharedPreferences.getBoolean(FUZZY_PINYIN_SWITCH, false)) {
            for (pair in FuzzyPinyinConfig.PAIRS) {
                if (XSharedPreferences.getBoolean(pair.key, pair.default)) {
                    fuzzyMask = fuzzyMask or pair.bit
                }
            }
        }
        daemon.setAuxOptions(
            fuzzyFlags = fuzzyMask,
            englishAutocorrect = XSharedPreferences.getBoolean(ENGLISH_AUTOCORRECT_SWITCH, true),
            association = XSharedPreferences.getBoolean(ASSOCIATION_SWITCH, true),
        )
        val config = runCatching { imeService?.resources?.configuration }.getOrNull()
        // WeType hardware.i.b() 初始为 false，仅当真实实体键盘按键事件进入
        // （HardwareKeyProcessor.b: "ime is changing to hardware mode"）才置 true，
        // 并在 onConfigurationChanged / onViewClicked 时置回 false。
        val hardwareKeyboard = hardwareKeyboardMode
        val largeScreen = config != null && (
            config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE ||
                config.smallestScreenWidthDp >= 600
            )
        daemon.setHostState(
            // WeType 的自定义短语编辑、请求 AI、自定义表情与替代词键盘界面
            // 在 Gboard 宿主中均未实现，按未激活处理。
            customPhrase = false,
            requestAi = false,
            customEmoji = false,
            alternativeWordsKeyboard = false,
            hardwareKeyboard = hardwareKeyboard,
            largeScreen = largeScreen,
        )
    }

    /** Second space within the window replaces the inserted space with a Chinese period. */
    private fun handleDoubleSpacePeriod(): Boolean {
        if (!XSharedPreferences.getBoolean(DOUBLE_SPACE_PERIOD_SWITCH, false)) {
            lastSpaceTapAt = 0L
            return false
        }
        val now = android.os.SystemClock.uptimeMillis()
        val previous = lastSpaceTapAt
        lastSpaceTapAt = now
        if (previous == 0L || now - previous > DOUBLE_SPACE_PERIOD_MILLIS) return false
        lastSpaceTapAt = 0L
        postShellMain {
            val connection = imeService?.currentInputConnection ?: return@postShellMain
            val before = runCatching {
                connection.getTextBeforeCursor(1, 0)?.toString()
            }.getOrNull()
            runCatching {
                if (before == " ") {
                    connection.deleteSurroundingText(1, 0)
                    connection.commitText("。", 1)
                    Log.i("WeType double space period")
                } else {
                    connection.commitText(" ", 1)
                }
            }.onFailure { Log.w("WeType double space period failed", it) }
            if (associationVisible) clearAssociations()
        }
        return true
    }

    private fun appendShellChar(ch: Char) {
        val daemon = engine ?: return
        if (shellT9 && ch !in '2'..'9') return
        val first = shellBuffer.isEmpty()
        val inputContext = if (first) captureInputContext(0) else null
        shellBuffer.append(ch)
        shellFed.append(ch)
        associationVisible = false
        val gen = shellGeneration.incrementAndGet()
        shellPending++
        setShellComposing(shellDisplay())
        feedExecutor.execute {
            try {
                if (first) {
                    applyEngineSwitches(daemon)
                    daemon.setKeyboardType(shellT9)
                    daemon.reset()
                    inputContext?.let { daemon.setInputContext(it) }
                }
                val batch = feed(daemon, ch.toString())
                mainHandler.post {
                    if (gen == shellGeneration.get()) {
                        shellBatch = batch
                        setShellComposing(shellDisplay())
                        pushShellSyllables(batch)
                        pushShellCandidates()
                    }
                }
            } finally {
                mainHandler.post { if (shellPending > 0) shellPending-- }
            }
        }
    }

    /**
     * Runs a commit/insert on the main thread after all queued feeds, and keeps
     * the feed queue blocked until it finishes so later keystrokes cannot reach
     * the engine before the select.
     */
    private fun postAfterFeeds(block: () -> Unit) {
        pendingCommits.incrementAndGet()
        feedExecutor.execute {
            pendingCommit = null
            val latch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                try {
                    block()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await() }
            val commit = pendingCommit
            pendingCommit = null
            val commitContext = pendingCommitContext
            pendingCommitContext = null
            val commitGen = shellGeneration.get()
            var association: EngineBatch? = null
            var remaining: EngineBatch? = null
            if (commit != null) {
                val daemon = engine
                if (daemon != null) {
                    commitContext?.let { daemon.setInputContext(it) }
                    if (commit.index < 0) {
                        // Composition ended on already-selected segments.
                        association = runCatching { daemon.association() }.getOrNull()
                    } else when (val result = runCatching { daemon.selectDetailed(commit.index) }.getOrNull()) {
                        is EngineSelectResult.Partial -> remaining = result.batch
                        else -> association = runCatching { daemon.association() }.getOrNull()
                    }
                }
            }
            val nextAssociation = association
            val nextRemaining = remaining
            mainHandler.post {
                try {
                    if (nextRemaining != null) {
                        // A short word was taken: keep the rest composing with its
                        // refreshed candidates instead of clearing the input.
                        shellBatch = nextRemaining
                        setShellComposing(shellDisplay())
                        pushShellSyllables(nextRemaining)
                        pushShellCandidates()
                    } else if (nextAssociation != null && !nextAssociation.isEmpty &&
                        commitGen == shellGeneration.get()
                    ) {
                        showAssociation(nextAssociation)
                    }
                    if (commit != null) {
                        Log.i("WeType shell committed ${commit.word} (index=${commit.index})")
                    }
                } finally {
                    pendingCommits.decrementAndGet()
                }
            }
        }
    }

    /** Posts shell work on the main thread after any pending commit. */
    private fun postShellMain(block: () -> Unit) {
        if (pendingCommits.get() > 0) {
            feedExecutor.execute { mainHandler.post(block) }
        } else {
            mainHandler.post(block)
        }
    }

    /** Reads the Gboard HMM gesture decoder's decoded token strings from its engine. */
    private fun extractHmmGestureLetters(processor: Any): String {
        val engineCls = runCatching {
            EzXposed.safeClassLoader.loadClass(
                "com.google.android.apps.inputmethod.libs.hmm.HmmEngineInterfaceImpl"
            )
        }.getOrNull() ?: return ""
        fun hierarchyFields(c: Class<*>): List<java.lang.reflect.Field> {
            val out = ArrayList<java.lang.reflect.Field>()
            var cur: Class<*>? = c
            while (cur != null) {
                out.addAll(cur.declaredFields)
                cur = cur.superclass
            }
            return out
        }
        fun fieldValue(obj: Any, f: java.lang.reflect.Field): Any? =
            runCatching { f.isAccessible = true; f.get(obj) }.getOrNull()

        var ovs: Any? = null
        var cls: Class<*>? = processor.javaClass
        while (cls != null && ovs == null) {
            for (f in cls.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val v = fieldValue(processor, f) ?: continue
                if (hierarchyFields(v.javaClass).any {
                        runCatching { it.type.name.endsWith("HmmGestureDecoder") }.getOrDefault(false)
                    }
                ) { ovs = v; break }
            }
            cls = cls.superclass
        }
        val ovsObj = ovs ?: return ""
        var osu: Any? = null
        for (f in hierarchyFields(ovsObj.javaClass)) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            val v = fieldValue(ovsObj, f) ?: continue
            if (hierarchyFields(v.javaClass).any { it.type == engineCls }) { osu = v; break }
        }
        val osuObj = osu ?: return ""
        var engine: Any? = null
        for (f in hierarchyFields(osuObj.javaClass)) {
            if (f.type == engineCls) { engine = fieldValue(osuObj, f); break }
        }
        val eng = engine ?: return ""
        fun method(name: String, vararg params: Class<*>): java.lang.reflect.Method? =
            runCatching { eng.javaClass.getMethod(name, *params).apply { isAccessible = true } }.getOrNull()
        val tokenCount = runCatching { (method("c", Int::class.java)?.invoke(eng, 0) as? Int) ?: 0 }.getOrDefault(0)
        val tokens = StringBuilder()
        for (j in 0 until tokenCount) {
            val token = runCatching { method("i", Int::class.java, Int::class.java)?.invoke(eng, 0, j) as? Long }.getOrNull() ?: continue
            val s = runCatching { method("u", java.lang.Long.TYPE)?.invoke(eng, token) as? String }.getOrNull()
                ?: runCatching { method("v", java.lang.Long.TYPE)?.invoke(eng, token) as? String }.getOrNull()
                ?: ""
            tokens.append(s)
        }
        return tokens.toString().lowercase().filter { it in 'a'..'z' }
    }

    /** Starts a 26-key composition from a glide key sequence. */
    private fun startGlideComposition(letters: String) {
        val daemon = engine ?: return
        if (!daemon.isReady) {
            scheduleEngineRetry(daemon)
            return
        }
        shellT9 = false
        shellSegments.clear()
        shellBuffer.setLength(0)
        shellBuffer.append(letters)
        shellFed.setLength(0)
        shellFed.append(letters)
        associationVisible = false
        val inputContext = captureInputContext(0)
        val gen = shellGeneration.incrementAndGet()
        setShellComposing(shellDisplay())
        feedExecutor.execute {
            applyEngineSwitches(daemon)
            daemon.setKeyboardType(false)
            daemon.reset()
            inputContext?.let { daemon.setInputContext(it) }
            var batch: EngineBatch? = null
            for (ch in letters) {
                batch = feed(daemon, ch.toString())
            }
            mainHandler.post {
                if (gen == shellGeneration.get()) {
                    shellBatch = batch
                    setShellComposing(shellDisplay())
                    pushShellSyllables(batch)
                    pushShellCandidates()
                }
            }
        }
    }

    /** Composing strip: T9 shows the predicted pinyin; 26-key shows typed letters. */
    /** Pending pinyin (or T9 prediction) of the uncommitted part. */
    private fun pendingDisplay(): String {
        val raw = shellBuffer.toString()
        val pinyin = shellBatch?.pinyin?.takeIf { it.isNotBlank() } ?: return raw
        val display = if (shellT9) {
            pinyin
        } else {
            // 26 键仅当引擎拼音与输入字母一致时采用引擎音节空格；
            // 纠错/提示改写不一致时仍显示原始输入。
            if (pinyin.replace(" ", "") != raw.filter { it in 'a'..'z' }) return raw
            pinyin
        }
        return insertShellSeparators(display)
    }

    /**
     * Inserts shell separators into the displayed pinyin; 9 键与 26 键共用。
     * 按每个 `'` 之前已送按键数映射到拼音字母位置；若该位置引擎已有音节
     * 空格则用 `'` 替换空格（`xi an` → `xi'an`），末尾分隔符直接追加
     * （`ce shi'`）。
     */
    private fun insertShellSeparators(pinyin: String): String {
        if ('\'' !in shellBuffer) return pinyin
        val sepPositions = ArrayList<Int>()
        var fed = 0
        for (ch in shellBuffer) {
            if (ch == '\'') sepPositions.add(fed) else fed++
        }
        if (sepPositions.isEmpty()) return pinyin
        val out = StringBuilder(pinyin.length + sepPositions.size)
        var letters = 0
        var sepIndex = 0
        while (sepIndex < sepPositions.size && sepPositions[sepIndex] == 0) {
            out.append('\'')
            sepIndex++
        }
        var skipSpace = false
        for (ch in pinyin) {
            if (skipSpace && ch == ' ') {
                skipSpace = false
                continue
            }
            skipSpace = false
            out.append(ch)
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                letters++
                var inserted = false
                while (sepIndex < sepPositions.size && sepPositions[sepIndex] == letters) {
                    out.append('\'')
                    sepIndex++
                    inserted = true
                }
                if (inserted) skipSpace = true
            }
        }
        while (sepIndex < sepPositions.size) {
            out.append('\'')
            sepIndex++
        }
        return out.toString()
    }

    private fun shellCommittedText(): String =
        if (shellSegments.isEmpty()) "" else shellSegments.joinToString("") { it.word }

    /** Composing strip: chosen segments + pending pinyin (Gboard's decoded text). */
    private fun shellDisplay(): String {
        val pending = pendingDisplay()
        val committed = shellCommittedText()
        return when {
            committed.isEmpty() -> pending
            pending.isEmpty() -> committed
            // Gboard 原生已转换段与剩余拼音直接相连（如「测试yi xia」），
            // 中间不插入空格，否则中文与拼音之间会多出一段空白。
            else -> committed + pending
        }
    }

    /** Left syllable column (9-key): alternative readings of the current unit. */
    private fun pushShellSyllables(batch: EngineBatch?) {
        val method = readingMethod ?: return
        val output = lastOutput ?: return
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return
        val refs = refs ?: return
        val list = batch?.syllables?.mapNotNull { syllable ->
            runCatching {
                createCandidate(refs, syllable, READING_MARKER, withSecondary = true)
            }.getOrNull()
        } ?: emptyList()
        runCatching { method.invoke(consumer, list) }
            .onFailure { Log.w("WeType shell syllable column failed", it) }
    }

    /** Maps ASCII letters to T9 key digits (abc->2 ... wxyz->9). */
    private fun t9DigitsOf(letters: String): String {
        val groups = arrayOf("abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz")
        val out = StringBuilder(letters.length)
        for (raw in letters) {
            val ch = raw.lowercaseChar()
            for (i in groups.indices) {
                if (ch in groups[i]) {
                    out.append(('2' + i))
                    break
                }
            }
        }
        return out.toString()
    }

    /** Replaces the fed letters inside shellBuffer, preserving separator characters. */
    private fun replaceShellFedLetters(newFed: String) {
        val raw = shellBuffer.toString()
        val out = StringBuilder(raw.length + newFed.length)
        var idx = 0
        for (ch in raw) {
            if (ch in 'a'..'z') {
                if (idx < newFed.length) out.append(newFed[idx++])
            } else {
                out.append(ch)
            }
        }
        while (idx < newFed.length) out.append(newFed[idx++])
        shellBuffer.setLength(0)
        shellBuffer.append(out)
        shellFed.setLength(0)
        shellFed.append(newFed)
    }

    private fun hintSyllableIndex(index: Int) {
        val daemon = engine ?: return
        val batch = shellBatch ?: return
        val syllables = batch.syllables
        if (index !in syllables.indices) return
        if (shellBuffer.isEmpty()) return
        val syllable = syllables[index]
        Log.i("WeType shell syllable hint index=$index syllable=$syllable")
        val letters = if (shellT9) shellBuffer.filter { it in '2'..'9' } else shellBuffer.filter { it in 'a'..'z' }.toString()
        val gen = shellGeneration.incrementAndGet()
        feedExecutor.execute {
            val hinted = runCatching { daemon.hintSyllable(index) }.getOrNull() ?: return@execute
            mainHandler.post {
                if (gen != shellGeneration.get()) return@post
                val hintedInput = hinted.input.filter { it in 'a'..'z' }
                if (!shellT9 && hintedInput.isNotEmpty()) {
                    // Engine's PendingInput is authoritative after a syllable
                    // hint (e.g. ceshi -> cesui); mirror it in both buffers.
                    replaceShellFedLetters(hintedInput)
                } else {
                    shellFed.setLength(0)
                    shellFed.append(letters)
                }
                shellBatch = hinted
                Log.i(
                    "WeType hint applied covers=${hinted.covers.take(6)} " +
                        "words=${hinted.words.take(3)} pending=${shellBuffer.length}"
                )
                setShellComposing(shellDisplay())
                pushShellSyllables(hinted)
                pushShellCandidates()
            }
        }
    }

    /** Handles a left-column reading candidate: applies its syllable hint. */
    private fun handleReadingCandidate(candidate: Any): Boolean {
        val refs = refs ?: return false
        if (shellBuffer.isEmpty()) return false
        if (description(refs, candidate) != READING_MARKER) return false
        val syllable = runCatching {
            refs.fieldCandidateSecondary.get(candidate) as? CharSequence
        }.getOrNull()?.toString() ?: return false
        val index = shellBatch?.syllables?.indexOf(syllable) ?: -1
        if (index < 0) return false
        Log.i("WeType shell syllable select \"$syllable\" index=$index")
        hintSyllableIndex(index)
        return true
    }

    /** Long-press drag removal: blocks the candidate in WeType and refreshes the strip. */
    private fun handleCandidateRemoved(word: String) {
        val index = selectIndices[word]
        if (index == null) {
            Log.w("WeType remove candidate not tracked word=$word")
            return
        }
        val daemon = weTypeEngine ?: return
        val batchRef = shellBatch ?: engineBatch
        if (batchRef == null) {
            Log.w("WeType remove candidate without batch word=$word")
            return
        }
        val shellMode = shellBatch != null
        val gen = shellGeneration.get()
        val reading = lastReading
        Log.i("WeType remove candidate \"$word\" index=$index")
        feedExecutor.execute {
            val ok = runCatching { daemon.blockCandidate(index, word) }.getOrDefault(false)
            if (!ok) {
                Log.w("WeType remove candidate rejected \"$word\" index=$index")
                return@execute
            }
            mainHandler.post {
                val batch = if (shellMode) {
                    if (gen != shellGeneration.get()) return@post
                    shellBatch ?: return@post
                } else {
                    if (lastReading != reading) return@post
                    engineBatch?.takeIf { it === batchRef } ?: return@post
                }
                val pos = batch.words.indexOf(word)
                if (pos < 0) return@post
                val words = ArrayList(batch.words).also { it.removeAt(pos) }
                val indices = ArrayList(batch.indices).also { if (pos < it.size) it.removeAt(pos) }
                val covers = ArrayList(batch.covers).also { if (pos < it.size) it.removeAt(pos) }
                val filtered = batch.copy(words = words, indices = indices, covers = covers)
                if (shellMode) {
                    shellBatch = filtered
                    pushShellCandidates()
                } else {
                    engineBatch = filtered
                    publishCandidates(reading.orEmpty(), filtered)
                }
                Log.i("WeType candidate removed \"$word\" remaining=${words.size}")
            }
        }
    }

    /** Clears an uncommitted composition when Gboard's input session ends. */
    private fun onInputSessionEnded(reason: String) {
        val work = {
            if (hasShellComposition()) {
                Log.i("WeType leftover cleared on $reason")
                clearShellComposition()
            } else {
                clearLocalState()
                clearAssociations()
            }
            feedExecutor.execute { engine?.reset() }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            work()
        } else {
            mainHandler.post(work)
        }
    }

    /**
     * Mirrors Gboard's InputBundle start: abort leftover, push EditorInfo-derived
     * SessionConfig profile (app_name/app_scene/return_key_type/text_place_holder)
     * and input context.
     */
    private fun onInputSessionStarted(editorInfo: android.view.inputmethod.EditorInfo?) {
        val work = {
            if (hasShellComposition()) {
                Log.i("WeType leftover cleared on startInputView")
                clearShellComposition()
            }
            val profile = editorInfo?.let { buildSessionProfile(it) }
            val context = captureInputContext(6)
            feedExecutor.execute {
                profile?.let { engine?.setSessionProfile(it) }
                engine?.reset()
                context?.let { engine?.setInputContext(it) }
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            work()
        } else {
            mainHandler.post(work)
        }
    }

    /**
     * WeType client SessionConfig fields from EditorInfo (i0.N2 / i0.J2):
     * app_name = editor package; app_scene = MAILBOX(2) for email input types
     * (inputType & 0xfff == 33 / 209, l1.N1); return_key_type mapped from the
     * editor action id (2 GO->1, 3 SEARCH->6, 4 SEND->7, 5 NEXT->4, 6 DONE->9,
     * 7 PREVIOUS->-1, default->0); text_place_holder = editor hint text.
     * WeType's l1.t()/WxHldService.n() treats IME_FLAG_NO_ENTER_ACTION as
     * actionType 1 (Go) on the normal keyboard, which i0.J2 maps to 0.
     */
    private fun buildSessionProfile(editorInfo: android.view.inputmethod.EditorInfo): EngineSessionProfile {
        val inputType = editorInfo.inputType and 0xfff
        val appScene = if (inputType == 33 || inputType == 209) 2 else 0
        val action = editorInfo.imeOptions and android.view.inputmethod.EditorInfo.IME_MASK_ACTION
        val noEnterAction = editorInfo.imeOptions and
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        val returnKeyType = if (noEnterAction) {
            0
        } else when (action) {
            android.view.inputmethod.EditorInfo.IME_ACTION_GO -> 1
            android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH -> 6
            android.view.inputmethod.EditorInfo.IME_ACTION_SEND -> 7
            android.view.inputmethod.EditorInfo.IME_ACTION_NEXT -> 4
            android.view.inputmethod.EditorInfo.IME_ACTION_DONE -> 9
            android.view.inputmethod.EditorInfo.IME_ACTION_PREVIOUS -> -1
            else -> 0
        }
        return EngineSessionProfile(
            appName = editorInfo.packageName.orEmpty(),
            appScene = appScene,
            returnKeyType = returnKeyType,
            textPlaceholder = editorInfo.hintText?.toString().orEmpty(),
            inputType = editorInfo.inputType,
        )
    }

    /**
     * Reads the committed text around the cursor like Gboard's
     * `AbstractHmmChineseDecodeProcessor.N` (editable text split at selection)
     * and WeType's `WxHldService.E1` (ExtractedText + selection). Sent through
     * the official `WxhldApi.set_text_around_cursor` (`TextAroundCursor`).
     */
    private fun captureInputContext(reason: Int): EngineInputContext? {
        val connection = imeService?.currentInputConnection ?: return null
        val extracted = runCatching {
            connection.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
        }.getOrNull()
        val text: CharSequence
        var start: Int
        var end: Int
        if (extracted != null) {
            text = extracted.text ?: ""
            start = extracted.selectionStart
            end = extracted.selectionEnd
        } else {
            val before = runCatching { connection.getTextBeforeCursor(MAX_CONTEXT_CHARS, 0) }.getOrNull()?.toString().orEmpty()
            val selected = runCatching { connection.getSelectedText(0) }.getOrNull()?.toString().orEmpty()
            val after = runCatching { connection.getTextAfterCursor(MAX_CONTEXT_CHARS, 0) }.getOrNull()?.toString().orEmpty()
            return EngineInputContext(
                before = before.toString().takeLast(MAX_CONTEXT_CHARS),
                on = selected.toString().take(MAX_CONTEXT_CHARS),
                after = after.toString().take(MAX_CONTEXT_CHARS),
                clipboard = if (reason == 8) clipboardText() else "",
                reason = reason,
            )
        }
        if (start > end) { val t = start; start = end; end = t }
        start = start.coerceIn(0, text.length)
        end = end.coerceIn(start, text.length)
        val before = text.substring(0, start).takeLast(MAX_CONTEXT_CHARS)
        val on = text.substring(start, end).take(MAX_CONTEXT_CHARS)
        val after = text.substring(end).take(MAX_CONTEXT_CHARS)
        val clipboard = if (reason == 8) clipboardText() else ""
        Log.i(
            "WeType input context reason=$reason before=${before.length} on=${on.length} " +
                "after=${after.length}"
        )
        return EngineInputContext(before, on, after, clipboard, reason)
    }

    private fun clipboardText(): String {
        val manager = imeService?.getSystemService(android.content.ClipboardManager::class.java)
            ?: return ""
        return runCatching {
            manager.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        }.getOrDefault("").take(MAX_CONTEXT_CHARS)
    }

    private fun resetShellEmpty() {
        shellBuffer.setLength(0)
        shellFed.setLength(0)
        shellBatch = null
        associationVisible = false
        shellGeneration.incrementAndGet()
        setShellComposing(shellDisplay())
        clearEditorComposing()
        pushShellSyllables(null)
        clearAssociations()
        clearLocalState()
        feedExecutor.execute { engine?.reset() }
    }

    /**
     * Gboard's composing-text consumer does not necessarily touch the
     * InputConnection when the text becomes empty, so clear the editor's
     * composing region explicitly when a pending composition is dropped.
     */
    private fun clearEditorComposing() {
        val connection = imeService?.currentInputConnection ?: return
        runCatching {
            connection.setComposingText("", 1)
            connection.finishComposingText()
        }.onFailure { Log.w("WeType clear editor composing failed", it) }
    }

    /** Routes composing text through the same consumer Gboard's processors use. */
    private fun setShellComposing(text: CharSequence) {
        val method = composingMethod ?: return
        val output = lastOutput ?: return
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return
        runCatching { method.invoke(consumer, text, 1, null) }
            .onFailure { Log.w("WeType shell composing failed", it) }
    }

    private fun feed(engine: PinyinEngine, text: String): EngineBatch? =
        if (shellT9) engine.inputT9(text) else engine.input(text)

    private fun pushShellCandidates() {
        val batch = shellBatch ?: return
        val refs = refs ?: return
        val built = buildList(refs, batch) ?: run {
            selectIndices = emptyMap()
            selectCovers = emptyMap()
            emptyList()
        }
        val output = lastOutput ?: return
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return
        val append = consumerMethod ?: return
        moreEndedGen = -1
        morePendingPageable = 0
        morePendingTotal = 0
        morePendingPrefetch = false
        lastPagePrefetch = 0
        runCatching {
            asyncList = built
            append.invoke(consumer, built, null, built.size > 6)
            Log.i(
                "WeType shell candidates ${built.size} input=${batch.input} " +
                    "words=${batch.words.take(4)} covers=${batch.covers.take(4)}"
            )
        }.onFailure { Log.w("WeType shell render failed", it) }
        // WeChat `i0.OnCandidateListUpdate` calls V1(true) after the first
        // page for normal keyboards, prefetching one T1(true) batch in the
        // background. Debounce by a short pause and check the generation so
        // rapid typing never spends engine time on a stale input.
        if (built.size < MORE_MIN_LOADED) {
            val gen = shellGeneration.get()
            mainHandler.postDelayed({
                if (gen == shellGeneration.get() &&
                    moreLoadingGen != gen &&
                    (shellBatch?.words?.size ?: 0) < MORE_MIN_LOADED
                ) {
                    requestMoreShellCandidates(prefetch = true)
                }
            }, PREFETCH_DEBOUNCE_MILLIS)
        }
    }

    /**
     * Installs hooks on Gboard's pageable more-candidates holder. Like WeChat's
     * `l1()`/`fetchMoreCandidateList`, candidates after the first 10 are only
     * fetched on demand: when the more-candidates area is shown (until at least
     * 25 candidates are loaded) or when the user tries to move past the loaded
     * pages.
     */
    private fun hookPageableCandidatesHolder() {
        val loader = EzXposed.safeClassLoader
        val names = listOf(
            "com.google.android.libraries.inputmethod.keyboard.widget.PageableCandidatesHolderView",
            "com.google.android.apps.inputmethod.latin.keyboard.widget.LatinPageableCandidatesHolderView",
        )
        for (name in names) {
            val cls = runCatching { loader.loadClass(name) }.getOrNull() ?: continue
            runCatching {
                val m = cls.getDeclaredMethod(
                    "onVisibilityChanged",
                    android.view.View::class.java,
                    Int::class.javaPrimitiveType,
                )
                m.isAccessible = true
                m.createHook {
                    after { param ->
                        val visibility = param.args.getOrNull(1) as? Int ?: return@after
                        val view = param.thisObject as? android.view.View ?: return@after
                        if (visibility == android.view.View.VISIBLE && view.isShown) {
                            mainHandler.post {
                                // WeChat `l1()` only pulls one normal batch when
                                // the filtered list has fewer than 25 entries.
                                val loaded = shellBatch?.words?.size ?: 0
                                if (loaded < MORE_MIN_LOADED) {
                                    requestMoreShellCandidates(minTotal = loaded + 1)
                                }
                            }
                        }
                    }
                }
            }.onFailure { hookFailure("pageable visibility", it) }
            // C() is also called by holder.k() right after appending a batch,
            // so hooking it would make every append trigger another fetch.
            // onVisibilityChanged is the user-driven "more candidates shown"
            // signal (WeChat l1()/fetchMoreCandidateList) and is enough.
        }
        // Page changes live in the pageable superclass (eve.dl). Hook that
        // once, filtered to PageableCandidatesHolderView, so swiping to a page
        // prefetches one full page ahead without touching raw touch events.
        runCatching {
            val pageableCls = loader.loadClass(names.first())
            val superCls = pageableCls.superclass ?: return@runCatching
            val m = superCls.getDeclaredMethod(
                "dl",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            m.isAccessible = true
            m.createHook {
                before { param ->
                    val view = param.thisObject as? android.view.View ?: return@before
                    if (!view.javaClass.name.contains("PageableCandidatesHolderView")) return@before
                    dlOldPage.set(pageableCurrentPage())
                }
                after { param ->
                    val oldPage = dlOldPage.get() ?: return@after
                    dlOldPage.remove()
                    val view = param.thisObject as? android.view.View ?: return@after
                    if (!view.javaClass.name.contains("PageableCandidatesHolderView")) return@after
                    val page = pageableCurrentPage()
                    // dl() also runs as a no-op re-apply after holder.k(List) and
                    // during resets; only a real user page change should fetch.
                    if (page <= 0 || page == oldPage || page <= lastPagePrefetch) return@after
                    val pageSize = pageablePageSize()
                    mainHandler.post {
                        val gen = shellGeneration.get()
                        if (moreLoadingGen != gen &&
                            pageableLoadedCount() < (page + 2) * pageSize
                        ) {
                            // One T1(true) batch (26/20/36) per page change keeps
                            // the current page and one page ahead ready; never
                            // cascade to (page+2)*pageSize in a tight loop.
                            lastPagePrefetch = page
                            requestMoreShellCandidates(prefetch = true)
                        }
                    }
                }
            }
        }.onFailure { hookFailure("pageable page change", it) }
    }

    private fun pageableHolderField(name: String): Any? {
        val holder = pageableHolder ?: return null
        return runCatching {
            val f = holder.javaClass.getDeclaredField(name)
            f.isAccessible = true
            f.get(holder)
        }.getOrNull()
    }

    /** Current page index stored in `eve.c`. */
    private fun pageableCurrentPage(): Int {
        val holder = pageableHolder ?: return -1
        var cls: Class<*>? = holder.javaClass
        while (cls != null) {
            val f = runCatching { cls!!.getDeclaredField("c") }.getOrNull()
            if (f != null && f.type == Int::class.javaPrimitiveType) {
                return runCatching {
                    f.isAccessible = true
                    f.getInt(holder)
                }.getOrDefault(-1)
            }
            cls = cls.superclass
        }
        return -1
    }

    /** Number of candidates currently loaded into Gboard's pageable holder. */
    private fun pageableLoadedCount(): Int =
        (pageableHolderField("m") as? List<*>)?.size
            ?: (pageableHolderField("f") as? List<*>)?.size
            ?: 0

    /** Gboard page capacity (rowCount * maxCandidatesPerRow), normally 24. */
    private fun pageablePageSize(): Int =
        (pageableHolderField("y") as? Int)?.takeIf { it > 0 }
            ?: (pageableHolderField("p") as? Int)?.takeIf { it > 0 }
            ?: 24

    /** Fetches the next WeChat-sized batch from the engine iterator and appends it. */
    private fun requestMoreShellCandidates(
        minTotal: Int = 0,
        minPageable: Int = 0,
        prefetch: Boolean = false,
    ) {
        if (!hasShellComposition()) return
        val base = shellBatch ?: return
        val gen = shellGeneration.get()
        if (moreEndedGen == gen) return
        if (minPageable > morePendingPageable) morePendingPageable = minPageable
        if (minTotal > morePendingTotal) morePendingTotal = minTotal
        if (prefetch) morePendingPrefetch = true
        val loaded = base.words.size
        val needTotal = morePendingTotal > 0 && loaded < morePendingTotal
        val needPageable = morePendingPageable > 0 && pageableLoadedCount() < morePendingPageable
        val needPrefetch = morePendingPrefetch
        if (!needTotal && !needPageable && !needPrefetch) {
            morePendingTotal = 0
            morePendingPageable = 0
            morePendingPrefetch = false
            return
        }
        if (loaded >= MAX_LOADED_CANDIDATES) {
            morePendingTotal = 0
            morePendingPageable = 0
            morePendingPrefetch = false
            return
        }
        if (moreLoadingGen == gen) return
        val daemon = weTypeEngine ?: return
        moreLoadingGen = gen
        val prefetchNow = morePendingPrefetch
        morePendingPrefetch = false
        feedExecutor.execute {
            if (gen != shellGeneration.get() || !hasShellComposition()) {
                mainHandler.post { if (moreLoadingGen == gen) moreLoadingGen = -1 }
                return@execute
            }
            val more = runCatching {
                daemon.moreCandidates(0, prefetch = prefetchNow)
            }.getOrNull()
            mainHandler.post {
                if (gen != shellGeneration.get() || !hasShellComposition()) {
                    if (moreLoadingGen == gen) moreLoadingGen = -1
                    return@post
                }
                if (shellBatch !== base) {
                    if (moreLoadingGen == gen) moreLoadingGen = -1
                    return@post
                }
                if (more == null || more.words.isEmpty()) {
                    moreEndedGen = gen
                    morePendingPageable = 0
                    morePendingTotal = 0
                    morePendingPrefetch = false
                    if (moreLoadingGen == gen) moreLoadingGen = -1
                    return@post
                }
                val nextIndex = (base.indices.maxOrNull() ?: -1) + 1
                if (nextIndex >= more.words.size) {
                    moreEndedGen = gen
                    morePendingPageable = 0
                    morePendingTotal = 0
                    morePendingPrefetch = false
                    if (moreLoadingGen == gen) moreLoadingGen = -1
                    return@post
                }
                val end = more.words.size.coerceAtMost(MAX_LOADED_CANDIDATES)
                if (nextIndex >= end) {
                    moreEndedGen = gen
                    morePendingPageable = 0
                    morePendingTotal = 0
                    morePendingPrefetch = false
                    if (moreLoadingGen == gen) moreLoadingGen = -1
                    return@post
                }
                val suffix = EngineBatch(
                    generation = more.generation,
                    indices = more.indices.subList(nextIndex, end),
                    words = more.words.subList(nextIndex, end),
                    pinyin = more.pinyin,
                    syllables = more.syllables,
                    input = more.input,
                    covers = if (more.covers.size >= end) {
                        more.covers.subList(nextIndex, end)
                    } else {
                        List(end - nextIndex) { 0 }
                    },
                )
                shellBatch = if (end == more.words.size) more else more.copy(
                    indices = more.indices.subList(0, end),
                    words = more.words.subList(0, end),
                    covers = if (more.covers.size >= end) more.covers.subList(0, end) else more.covers,
                )
                val currentRefs = refs
                if (currentRefs != null) {
                    val oldIndices = selectIndices
                    val oldCovers = selectCovers
                    val built = runCatching { buildList(currentRefs, suffix) }.getOrNull()
                    if (built != null) {
                        selectIndices = oldIndices + selectIndices
                        selectCovers = oldCovers + selectCovers
                        appendCandidatesToPageableHolder(built)
                        Log.i(
                            "WeType more candidates appended ${built.size} " +
                                "total=${shellBatch?.words?.size ?: 0} input=${more.input}"
                        )
                    } else {
                        selectIndices = oldIndices
                        selectCovers = oldCovers
                    }
                }
                pushShellSyllables(shellBatch)
                if (moreLoadingGen == gen) moreLoadingGen = -1
                val loadedNow = shellBatch?.words?.size ?: 0
                val pendingTotal = morePendingTotal
                val pendingPageable = morePendingPageable
                if (loadedNow < MAX_LOADED_CANDIDATES &&
                    ((pendingTotal > 0 && loadedNow < pendingTotal) ||
                        (pendingPageable > 0 && pageableLoadedCount() < pendingPageable))
                ) {
                    requestMoreShellCandidates(
                        minTotal = pendingTotal,
                        minPageable = pendingPageable,
                    )
                } else {
                    morePendingTotal = 0
                    morePendingPageable = 0
                    morePendingPrefetch = false
                }
            }
        }
    }

    private fun appendCandidatesToPageableHolder(candidates: List<Any>) {
        if (candidates.isEmpty()) return
        val holder = pageableHolder ?: return
        val method = runCatching {
            holder.javaClass.getMethod("k", List::class.java)
        }.getOrNull() ?: runCatching {
            holder.javaClass.methods.firstOrNull {
                it.name == "k" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == List::class.java
            }
        }.getOrNull()
        if (method == null) {
            Log.w("WeType append more candidates: holder k(List) not found")
            return
        }
        runCatching {
            method.isAccessible = true
            method.invoke(holder, candidates)
        }.onFailure { Log.w("WeType append more candidates failed", it) }
    }

    private fun commitShell(
        withComposition: Boolean,
        wordOverride: String? = null,
        indexOverride: Int? = null,
    ) {
        val connection = imeService?.currentInputConnection ?: return
        pendingCommitContext = null
        val fedLen = shellFed.length
        val word: String
        val index: Int
        val cover: Int
        if (wordOverride != null) {
            word = wordOverride
            index = indexOverride ?: selectIndices[word] ?: 0
            cover = selectCovers[word] ?: fedLen
        } else {
            val batch = shellBatch
            if (fedLen == 0 || batch == null) {
                // Nothing pending, only converted segments: finish the composition.
                val text = shellCommittedText()
                if (text.isEmpty()) return
                shellGeneration.incrementAndGet()
                if (withComposition) {
                    connection.setComposingText(text, 1)
                    connection.finishComposingText()
                } else {
                    connection.commitText(text, 1)
                }
                shellSegments.clear()
                setShellComposing("")
                pushShellSyllables(null)
                shellBuffer.setLength(0)
                shellFed.setLength(0)
                shellBatch = null
                clearAssociations()
                clearLocalState()
                pendingCommitContext = captureInputContext(0)
                pendingCommit = PendingCommit("", -1)
                return
            }
            // Space/punctuation commit path: WeType's ImeKeyboardActionListener
            // CommitSelf branch (key/d.java K -> g -> i0.s2 -> C2055y0) takes
            // C3174q.n0(mCandidateList) == list.get(0), i.e. always the top
            // candidate, with the key text as suffix. Candidate.most_likely_type
            // is measured 0 on local candidates (probe: cand#0 mlt=0 kind=128
            // cover=1 .. cand#N) and the client never consults it on this path,
            // so commit index 0.
            val pick = 0
            word = batch.words.getOrNull(pick) ?: return
            index = batch.indices.getOrNull(pick) ?: pick
            cover = batch.covers.getOrNull(pick) ?: fedLen
        }
        shellGeneration.incrementAndGet()
        if (cover in 1 until fedLen) {
            // Gboard's decoded-segment model: the chosen word stays inside the
            // composition (shown before the remaining pinyin) until the whole
            // input is resolved; nothing is committed to the editor yet.
            shellSegments.add(
                ShellSegment(word, coveredShellBuffer(cover), shellFed.substring(0, cover))
            )
            val restFed = shellFed.substring(cover)
            val rest = remainingShellBuffer(cover)
            shellBuffer.setLength(0)
            shellBuffer.append(rest)
            shellFed.setLength(0)
            shellFed.append(restFed)
            shellBatch = null
            associationVisible = false
            selectIndices = emptyMap()
            selectCovers = emptyMap()
            associationIndices = emptyMap()
            clearAssociations()
            synchronized(engineLock) {
                engineReading = restFed
                engineBatch = null
            }
            setShellComposing(shellDisplay())
            pushShellSyllables(null)
        } else {
            val text = shellCommittedText() + word
            if (withComposition) {
                connection.setComposingText(text, 1)
                connection.finishComposingText()
            } else {
                connection.commitText(text, 1)
            }
            shellSegments.clear()
            setShellComposing("")
            pushShellSyllables(null)
            shellBuffer.setLength(0)
            shellFed.setLength(0)
            shellBatch = null
            clearAssociations()
            clearLocalState()
            pendingCommitContext = captureInputContext(0)
        }
        pendingCommit = PendingCommit(word, index)
    }

    /** Drops the whole pending composition (delete key swiped left in Gboard). */
    private fun clearShellComposition() {
        shellGeneration.incrementAndGet()
        shellBuffer.setLength(0)
        shellFed.setLength(0)
        shellSegments.clear()
        shellBatch = null
        pendingCommit = null
        associationVisible = false
        setShellComposing("")
        clearEditorComposing()
        pushShellSyllables(null)
        clearAssociations()
        clearLocalState()
        Log.i("WeType pending composition cleared")
    }

    /** Commits the typed letters as-is (Enter while a pinyin composition pends). */
    private fun commitShellRaw() {
        val connection = imeService?.currentInputConnection ?: return
        val pendingRaw = if (shellT9) {
            pendingDisplay().filter { it in 'a'..'z' || it in 'A'..'Z' }
        } else {
            shellBuffer.filter { it in 'a'..'z' || it in 'A'..'Z' }
        }
        val text = shellCommittedText() + pendingRaw
        if (text.isEmpty()) return
        shellGeneration.incrementAndGet()
        connection.commitText(text, 1)
        shellSegments.clear()
        setShellComposing("")
        pushShellSyllables(null)
        shellBuffer.setLength(0)
        shellFed.setLength(0)
        shellBatch = null
        associationVisible = false
        clearAssociations()
        clearLocalState()
        val inputContext = captureInputContext(0)
        if (inputContext != null) {
            feedExecutor.execute { engine?.setInputContext(inputContext) }
        }
        Log.i("WeType shell raw committed $text")
    }

    /** Drops the first [cover] fed characters (letters or digits) from the buffer. */
    private fun remainingShellBuffer(cover: Int): String {
        val raw = shellBuffer.toString()
        val out = StringBuilder(raw.length)
        var seen = 0
        for (ch in raw) {
            val fed = if (shellT9) ch.isDigit() else ch in 'a'..'z'
            if (fed && seen < cover) {
                seen++
                continue
            }
            out.append(ch)
        }
        return out.toString().trimStart('\'')
    }

    /** Raw keys consumed by the first [cover] fed characters (letters or digits). */
    private fun coveredShellBuffer(cover: Int): String {
        val raw = shellBuffer.toString()
        val out = StringBuilder(raw.length)
        var seen = 0
        for (ch in raw) {
            if (seen >= cover) break
            val fed = if (shellT9) ch.isDigit() else ch in 'a'..'z'
            if (fed) seen++
            out.append(ch)
        }
        return out.toString().trimEnd('\'')
    }

    private fun hasShellComposition(): Boolean =
        shellBuffer.isNotEmpty() || shellPending > 0 || shellSegments.isNotEmpty()

    /** Synchronous local engine lookup; the engine lives in this process. */
    private fun fetch(reading: String): EngineBatch? {
        val daemon = engine ?: return null
        if (!daemon.isReady) {
            scheduleEngineRetry(daemon)
            return null
        }
        synchronized(engineLock) {
            if (engineReading == reading) return engineBatch
            val previous = engineReading
            val append = previous.isNotEmpty() && reading.startsWith(previous)
            val batch = if (append) {
                if (t9Mode) {
                    daemon.inputT9(reading.substring(previous.length))
                } else {
                    daemon.input(reading.substring(previous.length))
                }
            } else {
                daemon.setKeyboardType(t9Mode)
                applyEngineSwitches(daemon)
                daemon.reset()
                if (t9Mode) daemon.inputT9(reading) else daemon.input(reading)
            }
            engineReading = if (batch == null) "" else reading
            engineBatch = batch
            return batch
        }
    }

    /** A failed start used to stick until the process died; retry it lazily. */
    private fun scheduleEngineRetry(engine: PinyinEngine) {
        val now = System.currentTimeMillis()
        if (now < engineRetryAt) return
        engineRetryAt = now + ENGINE_RETRY_MILLIS
        executor.execute { runCatching { engine.ensureStarted() } }
    }

    /**
     * Event push from the native harness: called on the main thread after the
     * engine emits a candidate callback. Late cloud/local updates are pulled
     * from the harness queue via `EV`, replacing fixed-delay polling.
     */
    private fun onEngineCandidateEvent(input: String, known: Boolean) {
        val shellInput = shellFed.toString()
        if (shellInput.isNotEmpty()) {
            if (known && !shellT9 && input != shellInput) return
            val gen = shellGeneration.get()
            val daemon = engine ?: return
            feedExecutor.execute {
                if (gen != shellGeneration.get() || shellFed.toString() != shellInput) return@execute
                val batch = runCatching {
                    if (known) daemon.candidatesForInput(shellInput, shellT9)
                    else daemon.latestQueuedEvent(shellInput)
                }.getOrNull() ?: return@execute
                mainHandler.post {
                    if (gen != shellGeneration.get() || shellFed.toString() != shellInput) return@post
                    if (batch.words == shellBatch?.words && batch.syllables == shellBatch?.syllables) return@post
                    shellBatch = batch
                    setShellComposing(shellDisplay())
                    pushShellSyllables(batch)
                    pushShellCandidates()
                }
            }
            return
        }
        val reading = lastReading?.takeIf { it.length >= MIN_INPUT_LENGTH } ?: return
        if (known && !input.equals(reading, ignoreCase = true)) return
        val daemon = engine ?: return
        executor.execute {
            if (lastReading != reading) return@execute
            val batch = runCatching {
                if (known) daemon.candidatesForInput(reading, false)
                else daemon.latestQueuedEvent(reading)
            }.getOrNull() ?: return@execute
            mainHandler.post { publishCandidates(reading, batch) }
        }
    }

    private fun publishCandidates(reading: String, batch: EngineBatch) {
        if (lastReading != reading) return
        val refs = refs ?: return
        val output = lastOutput ?: return
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return
        val append = consumerMethod ?: return
        val built = buildList(refs, batch) ?: run {
            selectIndices = emptyMap()
            selectCovers = emptyMap()
            emptyList()
        }
        runCatching {
            asyncList = built
            append.invoke(consumer, built, null, built.size > 6)
            Log.i("WeType cloud refresh shown ${built.size}")
        }.onFailure { Log.w("WeType cloud refresh render failed", it) }
    }

    /** Hides the next-word association strip without touching the editor text. */
    private fun clearAssociations() {
        associationEpoch++
        associationIndices = emptyMap()
        associationVisible = false
        val output = lastOutput ?: return
        val consumer = runCatching { consumerField?.get(output) }.getOrNull() ?: return
        val append = consumerMethod ?: return
        val empty = emptyList<Any>()
        asyncList = empty
        runCatching { append.invoke(consumer, empty, null, false) }
            .onFailure { Log.w("WeType clear associations failed", it) }
        Log.i("WeType associations hidden")
    }

    /** Shows the engine's next-word association after a commit. */
    private fun showAssociation(batch: EngineBatch) {
        if (!XSharedPreferences.getBoolean(ASSOCIATION_SWITCH, true)) return
        val refs = refs ?: return
        val output = lastOutput ?: return
        val field = consumerField ?: return
        val consumer = field.get(output) ?: return
        val append = consumerMethod ?: return
        val built = ArrayList<Any>()
        val seen = HashSet<String>()
        val indexMap = LinkedHashMap<String, Int>()
        for (i in batch.words.indices) {
            val word = batch.words[i].trim()
            if (word.isEmpty() || !seen.add(word)) continue
            val candidate = runCatching {
                createCandidate(refs, word, SEQ_MARKER)
            }.getOrNull() ?: continue
            indexMap[word] = batch.indices[i]
            built.add(candidate)
        }
        if (built.isEmpty()) return
        associationEpoch++
        associationIndices = indexMap
        runCatching {
            asyncList = built
            append.invoke(consumer, built, null, false)
            associationVisible = true
            Log.i("WeType association shown ${built.size}")
        }.onFailure { Log.w("WeType association render failed", it) }
        requestCloudAssociation()
    }

    /** True when the association strip is actually displayed to the user. */
    private fun isAssociationVisible(): Boolean {
        val holder = candidateTopHolder ?: return false
        return holder.visibility == android.view.View.VISIBLE && holder.isShown
    }

    /** Late cloud result: refresh input candidates or association strip. */
    private fun onEngineCloudEvent() {
        if (hasShellComposition()) {
            requestCloudInput()
        } else if (associationVisible) {
            requestCloudAssociation()
        }
    }

    /** Pulls a late cloud input result and refreshes the current candidates. */
    private fun requestCloudInput() {
        if (!hasShellComposition()) return
        val daemon = engine ?: return
        val input = shellFed.toString()
        if (input.isEmpty()) return
        val expected = shellBatch?.input?.takeIf { it.isNotBlank() } ?: input
        val gen = shellGeneration.get()
        feedExecutor.execute {
            if (gen != shellGeneration.get() || shellFed.toString() != input) return@execute
            val batch = runCatching { daemon.cloudInput(expected) }.getOrNull() ?: return@execute
            mainHandler.post {
                if (gen != shellGeneration.get() || shellFed.toString() != input) return@post
                if (!hasShellComposition()) return@post
                if (batch.words == shellBatch?.words && batch.covers == shellBatch?.covers) return@post
                Log.i(
                    "WeType cloud input -> ${batch.words.take(4)} " +
                        "covers=${batch.covers.take(4)}"
                )
                shellBatch = batch
                setShellComposing(shellDisplay())
                pushShellSyllables(batch)
                pushShellCandidates()
            }
        }
    }

    private fun requestCloudAssociation() {
        if (!associationVisible || !XSharedPreferences.getBoolean(ASSOCIATION_SWITCH, true)) return
        if (shellBuffer.isNotEmpty() || shellFed.isNotEmpty()) return
        val daemon = engine ?: return
        val epoch = associationEpoch
        val gen = shellGeneration.get()
        feedExecutor.execute {
            if (!associationVisible || epoch != associationEpoch || gen != shellGeneration.get()) return@execute
            val batch = runCatching { daemon.cloudAssociation() }.getOrNull() ?: return@execute
            mainHandler.post {
                if (!associationVisible || epoch != associationEpoch || gen != shellGeneration.get()) return@post
                if (shellBuffer.isNotEmpty() || shellFed.isNotEmpty()) return@post
                Log.i("WeType cloud association -> ${batch.words}")
                showAssociation(batch)
            }
        }
    }

    private fun isNewComposition(commitReading: String): Boolean {
        val current = lastReading
        return !current.isNullOrEmpty() && current != commitReading
    }

    private fun buildList(
        refs: GboardRefs,
        batch: EngineBatch,
    ): List<Any>? {
        if (batch.words.isEmpty()) return null
        val result = ArrayList<Any>()
        val seen = HashSet<String>()
        val indexMap = LinkedHashMap<String, Int>()
        val coverMap = LinkedHashMap<String, Int>()
        for (i in batch.words.indices) {
            val word = batch.words[i].trim()
            if (word.isEmpty() || !seen.add(word)) continue
            val candidate = runCatching {
                createCandidate(refs, word, KERNEL_MARKER)
            }.getOrNull() ?: continue
            indexMap[word] = batch.indices[i]
            coverMap[word] = batch.covers.getOrNull(i) ?: 0
            result.add(candidate)
        }
        if (result.isEmpty()) return null
        selectIndices = indexMap
        selectCovers = coverMap
        return result
    }

    private fun createCandidate(
        refs: GboardRefs,
        word: String,
        marker: String,
        withSecondary: Boolean = false,
    ): Any {
        val builder = refs.classCandidateBuilder.getDeclaredConstructor().newInstance()
        refs.fieldBuilderText.set(builder, word)
        if (withSecondary) refs.fieldBuilderSecondary.set(builder, word)
        refs.fieldBuilderType.set(builder, refs.fieldTypeRecommendation)
        refs.fieldBuilderData.set(builder, -1)
        refs.fieldBuilderDescription.set(builder, marker)
        if (marker == KERNEL_MARKER) {
            refs.fieldBuilderRemovable.setBoolean(builder, true)
        }
        return refs.methodBuildCandidate.invoke(builder)
            ?: error("buildCandidate returned null")
    }

    private fun description(refs: GboardRefs, candidate: Any): String? =
        runCatching {
            refs.fieldCandidateDescription.get(candidate) as? String
        }.getOrNull()

    /** Clears IME-side state only; the engine session is reset lazily by fetch(). */
    private fun clearLocalState() {
        synchronized(engineLock) {
            engineReading = ""
            engineBatch = null
        }
        lastReading = ""
        selectIndices = emptyMap()
        selectCovers = emptyMap()
        associationIndices = emptyMap()
    }

    private fun normalize(value: String): String =
        value.lowercase().filter { it in 'a'..'z' }

    private fun text(refs: GboardRefs, candidate: Any): String? {
        (refs.fieldCandidateText.get(candidate) as? CharSequence)?.toString()?.let { return it }
        return (refs.fieldCandidateSecondary.get(candidate) as? CharSequence)?.toString()
    }

    private val candidateViewHolderCache =
        java.util.concurrent.ConcurrentHashMap<Class<*>, Pair<List<Field>, java.lang.reflect.Method?>>()

    /**
     * Structural replacement for DualCandidatesViewController's candidate
     * holders and `annp.l()` reset method:
     * - holder fields: all non-static interface-typed fields whose interface
     *   exposes `List j(List)` — the fixed top-candidates strip (`anmw`) and
     *   the pageable more-candidates holder (`afjo`);
     * - reset method: unique no-arg void method declared on a superinterface
     *   (annp.l()), not on the holder interface itself (anmw.H()).
     */
    private fun candidateViewHolderInfo(controller: Class<*>): Pair<List<Field>, java.lang.reflect.Method?> =
        candidateViewHolderCache.getOrPut(controller) {
            // The concrete controller is a version-specific subclass (e.g.
            // LatinDualCandidatesViewController extends DualCandidatesViewController),
            // so locate the holder fields across the whole superclass chain.
            val holderFields = ArrayList<Field>()
            var cls: Class<*>? = controller
            while (cls != null) {
                for (f in cls.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers) || !f.type.isInterface) continue
                    if (f.type.methods.any {
                            it.parameterCount == 1 && it.parameterTypes[0] == List::class.java &&
                                it.returnType == List::class.java
                        }
                    ) {
                        f.isAccessible = true
                        holderFields.add(f)
                    }
                }
                cls = cls.superclass
            }
            val reset = holderFields.firstOrNull()?.let { f ->
                val seen = HashSet<Class<*>>()
                val queue = ArrayDeque<Class<*>>()
                queue.addAll(f.type.interfaces)
                var found: java.lang.reflect.Method? = null
                while (queue.isNotEmpty() && found == null) {
                    val iface = queue.removeFirst()
                    if (!seen.add(iface)) continue
                    found = iface.declaredMethods.firstOrNull {
                        it.parameterCount == 0 && it.returnType == Void.TYPE
                    }
                    if (found == null) queue.addAll(iface.interfaces)
                }
                found?.apply { isAccessible = true }
            }
            holderFields to reset
        }


    private fun hotWordJson(word: EngineDaemon.HotWord): JSONObject = JSONObject()
        .put("id", word.id)
        .put("key", word.key)
        .put("words", word.words)
        .put("kind", word.kind)
        .put("flag", word.flag)
        .put("filePath", word.filePath)
        .put("thumb", word.thumb)
}

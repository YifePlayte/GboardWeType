package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import android.annotation.SuppressLint
import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import io.github.yifeplayte.weboard.hook.hooks.BaseHook
import io.github.yifeplayte.weboard.hook.utils.DexKitCache
import io.github.yifeplayte.weboard.hook.utils.GboardRefs
import io.github.yifeplayte.weboard.hook.utils.Log
import io.github.yifeplayte.weboard.hook.utils.ModuleApk
import io.github.yifeplayte.weboard.hook.utils.XSharedPreferences
import io.github.yifeplayte.weboard.engine.EngineDaemon
import io.github.yifeplayte.weboard.engine.DoublePinConfig
import io.github.yifeplayte.weboard.engine.EngineGuest
import io.github.yifeplayte.weboard.engine.EngineGuestSync
import io.github.yifeplayte.weboard.engine.PinyinEngine
import io.github.yifeplayte.weboard.engine.RuntimeDiagnostics
import io.github.yifeplayte.weboard.engine.WeTypeCos
import io.github.yifeplayte.weboard.engine.WeTypePush
import io.github.yifeplayte.weboard.hook.utils.cloud.ClipboardSync
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing
import io.github.yifeplayte.weboard.utils.DeviceName
import io.github.yifeplayte.weboard.utils.EngineProtocol
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import org.json.JSONArray
import org.json.JSONObject
import io.github.lingqiqi5211.ezhooktool.xposed.EzXposed
import io.github.lingqiqi5211.ezhooktool.xposed.dsl.createHook
import java.io.File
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

    private const val KERNEL_MARKER = WeTypeCandidateRenderer.KERNEL_MARKER
    private const val SEQ_MARKER = WeTypeCandidateRenderer.SEQ_MARKER
    private const val READING_MARKER = WeTypeCandidateRenderer.READING_MARKER
    private const val ENGINE_LOG_SWITCH = "enable_engine_log"
    private const val IDENTITY_KEY = "wechat_identity"
    private const val SNAPSHOT_TOKEN_KEY = EngineProtocol.TOKEN_KEY
    private const val MODULE_PACKAGE = "io.github.yifeplayte.weboard"
    private val installed = AtomicBoolean(false)
    private val hookFailures = LinkedHashSet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val editorHost = WeTypeEditorHost { imeService }
    private val candidateHost = WeTypeCandidateHost { refs }
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WeBoardCloud").apply { isDaemon = true }
    }

    @Volatile
    private var controller: WeTypeCompositionController? = null

    @Volatile
    private var engine: PinyinEngine? = null

    /** WeType-specific host operations (sync status/hot words); composition uses [engine]. */
    @Volatile
    private var weTypeEngine: EngineDaemon? = null

    @Volatile
    private var refs: GboardRefs? = null

    @Volatile
    private var imeService: InputMethodService? = null

    /** Page index before `eve.dl`, used to ignore no-op re-applies after append. */
    private val dlOldPage = ThreadLocal<Int>()

    @Volatile
    private var subtypeLanguage: String = ""

    @Volatile
    private var engineReceiver: BroadcastReceiver? = null

    @Volatile
    private var runtimeActive = false

    @Volatile
    private var cloudRuntime: WeTypeCloudRuntime? = null

    override fun hook() {
        if (!installed.compareAndSet(false, true)) return
        val context = EzXposed.appContextOrNull
        if (context != null) {
            setup(context)
        } else {
            EzXposed.runOnApplicationAttach { attached -> setup(attached) }
        }
    }

    private fun hookFailure(name: String, t: Throwable) {
        hookFailures.add(name)
        weTypeEngine?.setHookFailures(hookFailures)
        Log.w("WeType hook failed: $name", t)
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

    private fun releaseRuntime(context: Context, reason: String, clearClipboard: Boolean) {
        runtimeActive = false
        val receiver = engineReceiver
        engineReceiver = null
        if (receiver != null) {
            runCatching { context.unregisterReceiver(receiver) }
                .onFailure { Log.w("WeType receiver unregister failed", it) }
        }
        mainHandler.removeCallbacksAndMessages(null)
        val cloud = cloudRuntime
        cloudRuntime = null
        if (cloud != null) {
            cloud.stop()
        } else {
            WeTypePush.stop()
        }
        if (clearClipboard) ClipboardSync.clear(context) else ClipboardSync.stop()
        WeTypeCos.unbind()
        val activeEngine = weTypeEngine
        engine = null
        weTypeEngine = null
        refs = null
        imeService = null
        controller?.close()
        controller = null
        executor.shutdownNow()
        runCatching { activeEngine?.stop() }
            .onFailure { Log.w("WeType engine stop failed", it) }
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
        EngineGuestSync.syncMetaFromModule(context, baseDir)
        val meta = File(baseDir, EngineGuest.META_NAME)
        if (!EngineGuest.isImported(meta)) {
            releaseRuntime(context, "engine metadata invalid", clearClipboard = true)
            Log.lsposed("WeType kernel skipped: engine not imported")
            return
        }
        val hostVersion = hostVersion(context)
        runtimeActive = true
        cloudRuntime = WeTypeCloudRuntime(context, baseDir) { weTypeEngine }.also { it.start() }
        Log.i("WeType kernel init Gboard version=$hostVersion")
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
        controller = WeTypeCompositionController(
            mainHandler = mainHandler,
            backgroundExecutor = executor,
            editorHost = editorHost,
            candidateHost = candidateHost,
            imeServiceProvider = { imeService },
            engineProvider = { engine },
            weTypeEngineProvider = { weTypeEngine },
        )
        val moduleApk = ModuleApk.locate()
        if (moduleApk == null) {
            Log.lsposedError("Cannot locate the module APK in Gboard")
            writeRuntimeStatus(baseDir, listOf("ModuleApk"), "Module APK not found")
            releaseRuntime(context, "module APK missing", clearClipboard = false)
            return
        } else {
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
                doublePinSolution = DoublePinConfig.normalize(
                    XSharedPreferences.getInt(DoublePinConfig.KEY, 0)
                ),
                prepareImportedApk = {
                    check(EngineGuestSync.copyApkFromModule(context, baseDir)) {
                        "failed to pull imported engine APK from module"
                    }
                },
            )
            engine = daemon
            weTypeEngine = daemon
            controller?.applyEngineSwitches(daemon)
            daemon.candidateEventSink = { input, known ->
                mainHandler.post { controller?.onEngineCandidateEvent(input, known) }
            }
            daemon.cloudEventSink = {
                mainHandler.post { controller?.onEngineCloudEvent() }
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
                        if (action == EngineProtocol.ACTION_CLEAR_ENGINE) {
                            runCatching {
                                val reply = Intent(EngineProtocol.ACTION_REPLY)
                                    .setPackage(MODULE_PACKAGE)
                                    .putExtra(EngineProtocol.EXTRA_TOKEN, token)
                                    .putExtra(EngineProtocol.EXTRA_REQUEST_ID, requestId)
                                    .putExtra(EngineProtocol.EXTRA_OK, true)
                                receiverContext.sendBroadcast(reply)
                            }
                            mainHandler.post {
                                releaseRuntime(context, "engine cleared", clearClipboard = true)
                                runCatching { baseDir.deleteRecursively() }
                                DexKitCache.clearCache(context)
                                Log.lsposed("WeType kernel skipped: engine cleared")
                            }
                            return
                        }
                        if (!runtimeActive) {
                            runCatching {
                                val reply = Intent(EngineProtocol.ACTION_REPLY)
                                    .setPackage(MODULE_PACKAGE)
                                    .putExtra(EngineProtocol.EXTRA_TOKEN, token)
                                    .putExtra(EngineProtocol.EXTRA_REQUEST_ID, requestId)
                                    .putExtra(EngineProtocol.EXTRA_OK, false)
                                    .putExtra(EngineProtocol.EXTRA_ERROR, "engine_offline")
                                receiverContext.sendBroadcast(reply)
                            }
                            return
                        }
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
                                            onIssue = { source, message -> cloudRuntime?.onClipboardIssue(source, message) },
                                        )
                                        cloudRuntime?.clearIssue("group")
                                        cloudRuntime?.broadcastGroupChanged(
                                            groupId,
                                            funcSwitch,
                                            payload.optLong("hotWordVersion", 0L),
                                        )
                                        data = JSONObject().put("ok", true)
                                    }
                                    EngineProtocol.ACTION_GET_IDENTITY -> {
                                        val guest = runCatching {
                                            File(baseDir, EngineGuest.IDENTITY_NAME).readText().trim()
                                        }.getOrDefault("")
                                        val identity = guest.ifBlank { current.currentIdentityJson() }
                                        data = JSONObject().put("identity", identity)
                                    }
                                    EngineProtocol.ACTION_SET_IDENTITY -> {
                                        val identity = payload.optString("identity", "")
                                        val file = File(baseDir, EngineGuest.IDENTITY_NAME)
                                        val part = File(baseDir, EngineGuest.IDENTITY_NAME + ".part")
                                        part.writeText(identity)
                                        if (!part.renameTo(file)) {
                                            file.writeText(identity)
                                            part.delete()
                                        }
                                        data = JSONObject().put("ok", true)
                                    }
                                    EngineProtocol.ACTION_RUNTIME_STATUS -> {
                                        data = runCatching {
                                            JSONObject(File(baseDir, EngineGuest.STATUS_NAME).readText())
                                        }.getOrNull() ?: JSONObject()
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
                val receiverRegistered = runCatching {
                    context.registerReceiver(
                        receiver,
                        IntentFilter(EngineProtocol.ACTION_REQUEST),
                        Context.RECEIVER_EXPORTED,
                    )
                }.onFailure {
                    Log.w("WeType engine receiver failed", it)
                    cloudRuntime?.reportIssue("bridge", "engine receiver register failed", it)
                }.isSuccess
                if (receiverRegistered) engineReceiver = receiver
            }
            executor.execute {
                if (!runtimeActive) return@execute
                runCatching { daemon.ensureStarted() }
                if (!runtimeActive) return@execute
                val liveIdentity = daemon.currentIdentityJson().ifBlank { identityJson }
                if (liveIdentity.isNotBlank()) {
                    // Keep wetap init/retry off the engine startup executor so
                    // engine login and group sync are not blocked by its 5s latch.
                    cloudRuntime?.initPushWithRetry(liveIdentity)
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
                            onIssue = { source, message -> cloudRuntime?.onClipboardIssue(source, message) },
                        )
                        cloudRuntime?.clearIssue("group")
                        cloudRuntime?.broadcastGroupChanged(
                            group.groupId,
                            group.funcSwitch,
                            group.hotWordVersion,
                        )
                    }.onFailure {
                        Log.w("WeType group sync failed", it)
                        cloudRuntime?.reportIssue("group", "group sync failed", it)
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
                        mainHandler.post { controller?.onInputSessionEnded("subtypeChanged") }
                    }
                }
        }.onFailure { hookFailure("subtype", it) }

        runCatching {
            InputMethodService::class.java
                .getDeclaredMethod("onWindowHidden")
                .apply { isAccessible = true }
                .createHook {
                    after { controller?.onInputSessionEnded("windowHidden") }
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
                    after { controller?.onConfigurationChanged() }
                }
        }.onFailure { hookFailure("configuration change", it) }

        runCatching {
            val readingMethod = refs.methodReadingContent
                ?: error("reading content method not found")
            readingMethod.createHook {
                    after { param ->
                        val reading = ((param.result as? CharSequence)?.toString() ?: "")
                            .let(WeTypeShellFormatter::normalize)
                        val t9 = param.thisObject.javaClass.name
                            .endsWith("HmmPinyinT9DecodeProcessor")
                        controller?.onReadingText(reading, t9)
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
                    val viewController = param.thisObject ?: return@before
                    val info = WeTypeCandidateRenderer.candidateViewHolderInfo(viewController.javaClass)
                    val holder = runCatching { info.first.firstOrNull()?.get(viewController) }
                        .getOrNull() as? android.view.View
                    candidateHost.setCandidateTopHolder(holder)
                    // 非空候选需要手动显示 holder（直接走 consumer 绕过了
                    // KeyboardViewController.show）。空列表时 DualCandidatesViewController.f()
                    // 会直接 return，不能只把 holder 设 GONE（那会绕过 managed 视图
                    // 切换，同级 AccessPointsBar 工具栏无法恢复）；调用其 q() 走
                    // KeyboardViewController.hide 隐藏候选并恢复工具栏。
                    if (list.isNotEmpty()) {
                        holder?.visibility = android.view.View.VISIBLE
                    } else {
                        runCatching {
                            viewController.javaClass.getMethod("q").invoke(viewController)
                        }.onFailure { Log.w("WeType hide candidates failed", it) }
                    }
                    val current = controller ?: return@before
                    if (!current.onCandidateViewBefore(list)) return@before
                    // Gboard's DualCandidatesViewController.f() appends a
                    // candidate list: the fixed top strip takes the first
                    // entries and the rest is appended to the pageable
                    // "more candidates" holder. Reset BOTH holders first so a
                    // refresh (new key, syllable hint, cloud update,
                    // association) replaces instead of stacking old pages.
                    val holders = info.first.mapNotNull { f ->
                        runCatching { f.get(viewController) }.getOrNull()
                    }
                    candidateHost.setPageableHolder(
                        holders.firstOrNull {
                            it.javaClass.name.contains("PageableCandidatesHolderView")
                        } ?: holders.getOrNull(1) ?: holders.firstOrNull()
                    )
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
                            XSharedPreferences.getBoolean(key, true) &&
                            controller?.dispatchShellKey(softKey) == true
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
                        mainHandler.post { controller?.onClearAll() }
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
                            mainHandler.post { controller?.startGlideComposition(letters) }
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
                        WeTypeCandidateRenderer.description(currentRefs, candidate) == KERNEL_MARKER
                    ) {
                        val word = WeTypeCandidateRenderer.text(currentRefs, candidate)
                        if (!word.isNullOrEmpty()) {
                            controller?.handleCandidateRemoved(word)
                        }
                        return@intercept true
                    }
                    val consumed = candidate != null && controller?.handleReadingCandidate(candidate) == true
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
            val append = field.type.declaredMethods.first {
                it.parameterCount == 3 &&
                    it.parameterTypes[0] == List::class.java &&
                    it.parameterTypes[2] == java.lang.Boolean.TYPE
            }.apply { isAccessible = true }
            val composing = field.type.declaredMethods.firstOrNull {
                it.parameterCount == 3 &&
                    it.parameterTypes[0] == CharSequence::class.java &&
                    it.parameterTypes[1] == java.lang.Integer.TYPE &&
                    it.parameterTypes[2] == Any::class.java
            }?.apply { isAccessible = true }
            val reading = field.type.declaredMethods.firstOrNull {
                it.parameterCount == 1 && it.parameterTypes[0] == List::class.java &&
                    it.returnType == java.lang.Void.TYPE
            }?.apply { isAccessible = true }
            candidateHost.configureOutput(field, append, composing, reading)
            methods.forEach { method ->
                method.isAccessible = true
                method.createHook {
                    before { param -> candidateHost.onOutput(param.thisObject) }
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
                val args = controller?.buildCandidateEventArgs() ?: return@before
                param.args[0] = args[0]
                param.args[1] = args[1]
                param.args[2] = args[2]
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
                    val replacement = controller?.replaceSpaceCommitText(text) ?: return@before
                    param.args[0] = replacement
                }
            }
        }.onFailure { hookFailure("commit", it) }

        refs.methodSelect.createHook {
            before { param ->
                val candidate = param.args[0] ?: return@before
                val commit = param.args[1] as? Boolean ?: false
                if (!commit) return@before
                val marker = WeTypeCandidateRenderer.description(refs, candidate) ?: return@before
                if (marker == READING_MARKER) {
                    if (controller?.handleReadingCandidate(candidate) == true) param.result = true
                    return@before
                }
                if (marker != KERNEL_MARKER && marker != SEQ_MARKER) return@before
                val word = WeTypeCandidateRenderer.text(refs, candidate) ?: return@before
                val current = controller ?: return@before
                val plan = current.planCandidateSelection(
                    word = word,
                    isAssociation = marker == SEQ_MARKER,
                )
                if (isChineseInput() && plan.inComposition) {
                    current.commitSelectedInComposition(word, plan.index)
                    param.result = true
                    return@before
                }
                runCatching {
                    current.beginExternalCommit()
                    try {
                        refs.methodCommit.invoke(param.thisObject, word, plan.reading, 3, true)
                    } finally {
                        current.endExternalCommit()
                    }
                    val afterCommitContext = current.captureInputContext(0)
                    current.completeExternalCommit(
                        marker = marker,
                        word = word,
                        reading = plan.reading,
                        index = plan.index,
                        afterCommitContext = afterCommitContext,
                    )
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
                        runCatching { controller?.handleReadingCandidate(candidate) == true }.getOrDefault(false)
                    if (handled) true else chain.proceed()
                }
            }
        }.onFailure { hookFailure("reading select", it) }

        // Match Gboard's InputBundle abort on input-view end/restart: drop any
        // uncommitted composition instead of letting it survive a keyboard hide.
        runCatching {
            refs.methodFinishInputView?.createHook {
                before { controller?.onInputSessionEnded("finishInputView") }
            }
            refs.methodFinishInput?.createHook {
                before { controller?.onInputSessionEnded("finishInput") }
            }
            refs.methodStartInputView?.createHook {
                before { param ->
                    controller?.onInputSessionStarted(
                        param.args.getOrNull(0) as? android.view.inputmethod.EditorInfo
                    )
                }
            }
        }.onFailure { hookFailure("input lifecycle", it) }

        weTypeEngine?.setHookFailures(hookFailures)
        Log.lsposed("WeType kernel ready")
        if (hookFailures.isNotEmpty()) {
            Log.lsposedWarn("WeType kernel degraded: failed hooks=${hookFailures.joinToString(",")}")
        }
    }

    // ---------- Gboard adapter helpers (composition lives in WeTypeCompositionController) ----------

    private fun eventCodeOf(event: Any?): Int? =
        refs?.let { WeTypeInputAdapter.eventCodeOf(it, event) }

    private fun readSoftKey(event: Any): SoftKey? =
        refs?.let { WeTypeInputAdapter.readSoftKey(it, event) }

    /** Handles a key event through the p/b dispatch hooks; true if consumed. */
    private fun handleKeyEventHook(event: Any?): Boolean {
        val softKey = event?.let {
            runCatching { readSoftKey(it) }.getOrNull()
        }
        return softKey != null && isChineseInput() &&
            XSharedPreferences.getBoolean(key, true) &&
            controller?.dispatchShellKey(softKey) == true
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
                            controller?.onPageableVisibilityChanged()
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
                    dlOldPage.set(candidateHost.pageableCurrentPage())
                }
                after { param ->
                    val oldPage = dlOldPage.get() ?: return@after
                    dlOldPage.remove()
                    val view = param.thisObject as? android.view.View ?: return@after
                    if (!view.javaClass.name.contains("PageableCandidatesHolderView")) return@after
                    controller?.onPageablePageChanged(oldPage)
                }
            }
        }.onFailure { hookFailure("pageable page change", it) }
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

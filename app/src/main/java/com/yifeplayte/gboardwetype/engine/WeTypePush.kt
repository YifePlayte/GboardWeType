package com.yifeplayte.gboardwetype.engine

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.tencent.wetap.business.BusinessBaseMsg
import com.tencent.wetap.business.BusinessInitInfo
import com.tencent.wetap.business.SocketReadyResult
import com.tencent.wetap.business.WetapBusinessApi
import org.json.JSONObject
import java.io.File

/**
 * Official wetap long connection used for device-group push notifications.
 *
 * Mirrors the official `:hld` process `ImeBusinessMgr`: initialize the wetap
 * business SDK with the unified 4.0.2 identity, then start the receive-notify
 * WebSocket. Notifications are forwarded to [onNotify] (eventType 4/7 are
 * clipboard push / clipboard refresh, 2/5/6/8/9/10 are group changes) and WS
 * connection changes to [onConnection].
 *
 * Initialization is asynchronous: [initialize] returns immediately and
 * [onResult] fires on the wetap callback thread once receive-notify is ready
 * or the 5s init timeout expires.
 *
 * The engine's `libime_net.so` login still runs separately (as in the official
 * `:hld` process); this object only operates the wetap business layer.
 */
object WeTypePush {
    private const val TAG = "GboardWeType"
    private const val INIT_TIMEOUT_MS = 5_000L

    @Volatile
    private var started = false
    @Volatile
    private var initInProgress = false
    @Volatile
    private var initGeneration = 0
    @Volatile
    private var notifyHandler: ((Int, ByteArray?) -> Unit)? = null
    @Volatile
    private var connectionHandler: ((Boolean) -> Unit)? = null
    private var initCallback: ((Boolean) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: WetapBusinessApi.NetworkTaskListener? = null

    @Synchronized
    fun initialize(
        libDir: File,
        workDir: File,
        identityJson: String,
        onNotify: (Int, ByteArray?) -> Unit,
        onConnection: (Boolean) -> Unit,
        onResult: (Boolean) -> Unit,
    ) {
        notifyHandler = onNotify
        connectionHandler = onConnection
        if (started) {
            onResult(true)
            return
        }
        if (initInProgress) {
            initCallback = onResult
            return
        }
        val identity = runCatching { JSONObject(identityJson) }.getOrNull()
        val uin = identity?.optLong("uin") ?: 0L
        val deviceCode = identity?.optString("device_code").orEmpty()
        if (uin == 0L || deviceCode.isBlank()) {
            Log.w(TAG, "wetap init skipped: identity incomplete")
            onResult(false)
            return
        }
        try {
            // Must be set before WetapBusinessApi's static loader touches it.
            WetapLibs.directory = libDir.absolutePath
            val wetapWork = File(workDir, "b").apply { mkdirs() }
            val base = BusinessBaseMsg().apply {
                systemVersion = Build.VERSION.SDK_INT.toString()
                platform = 1
                appVer = WeTypeProtocol.APP_VER
                this.device = deviceInfo()
                channelId = ""
                this.deviceCode = deviceCode
                packageType = WeTypeProtocol.PACKAGE_TYPE
            }
            val info = BusinessInitInfo().apply {
                platformBaseMsg = base
                scene = WeTypeProtocol.SCENE_KEYBOARD
                this.uin = uin.toString()
                uniqueId = ""
                this.workDir = wetapWork.absolutePath
                logLevel = 1
                useDebugNet = false
                needGetUin = false
            }
            val generation = ++initGeneration
            initInProgress = true
            initCallback = onResult
            val callback = createListener(generation)
            listener = callback
            WetapBusinessApi.getInstance().setNetworkTaskListener(callback)
            WetapBusinessApi.initialize(info)
            WetapBusinessApi.net_set_socket_ready_callback(true)
            mainHandler.postDelayed({
                finishInit(generation, false, "timeout")
            }, INIT_TIMEOUT_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "wetap init failed: ${t.javaClass.simpleName}: ${t.message}", t)
            initInProgress = false
            initCallback = null
            resetListener()
            onResult(false)
        }
    }

    private fun finishInit(generation: Int, success: Boolean, reason: String) {
        var callback: ((Boolean) -> Unit)? = null
        var result = false
        synchronized(this) {
            if (generation != initGeneration || !initInProgress) return
            initInProgress = false
            callback = initCallback
            initCallback = null
            if (success) {
                val receive = runCatching { WetapBusinessApi.net_start_receive_notify() }
                    .getOrDefault(false)
                Log.i(TAG, "wetap receive_notify=$receive")
                if (receive) started = true else resetListener()
                result = started
            } else {
                Log.i(TAG, "wetap init failed: $reason")
                resetListener()
            }
        }
        callback?.invoke(result)
    }

    /** Stops the push channel; called when the imported engine is cleared. */
    @Synchronized
    fun stop() {
        val wasStarted = started
        val hadListener = listener != null
        initGeneration++
        initInProgress = false
        initCallback = null
        if (wasStarted) {
            runCatching { WetapBusinessApi.net_stop_receive_notify() }
                .onFailure { Log.w(TAG, "wetap stop failed", it) }
        }
        started = false
        notifyHandler = null
        connectionHandler = null
        // Avoid touching WetapBusinessApi when it was never initialized: its
        // static loader needs the engine libraries from the imported APK.
        if (hadListener) resetListener()
    }

    private fun resetListener() {
        listener = null
        runCatching { WetapBusinessApi.getInstance().setNetworkTaskListener(null) }
    }

    private fun createListener(generation: Int): WetapBusinessApi.NetworkTaskListener =
        object : WetapBusinessApi.NetworkTaskListener {
            override fun onInitEnd(code: Int, changed: Boolean, uin: Long) {
                Log.i(TAG, "wetap init end code=$code changed=$changed uin=$uin")
                // wetap may emit an intermediate non-zero code before the
                // actual init result; only success completes initialization.
                if (code == 0) finishInit(generation, true, "ok")
            }

            override fun onTaskEnd(
                code: Int,
                subCode: Int,
                request: ByteArray?,
                response: ByteArray?,
                host: String?,
                path: String?,
            ) {
                if (code != 0) {
                    Log.i(TAG, "wetap task end code=$code sub=$subCode host=$host path=$path")
                }
            }

            override fun onReceiveNotify(type: Int, data: ByteArray?) {
                runCatching { notifyHandler?.invoke(type, data) }
                    .onFailure { Log.w(TAG, "wetap notify $type failed", it) }
            }

            override fun onGetServerTimeStampEnd(timestamp: Long) = Unit

            override fun onSwitchServerEnd(ok: Boolean) = Unit

            override fun onWsConnectionStatusUpdate(connected: Boolean) {
                Log.i(TAG, "wetap ws connected=$connected")
                runCatching { connectionHandler?.invoke(connected) }
                    .onFailure { Log.w(TAG, "wetap ws callback failed", it) }
            }

            override fun onUploadLogCallBack() = Unit

            override fun onReportDBBrokenCheckTriggered() = Unit

            override fun onSocketReady(scene: Int, url: String?): SocketReadyResult =
                SocketReadyResult("", 0)
        }

    /** `MANUFACTURER;BRAND;DEVICE;MODEL;sdk N;PHONE`, matching the official app. */
    private fun deviceInfo(): String = buildString {
        append(Build.MANUFACTURER).append(';')
        append(Build.BRAND).append(';')
        append(Build.DEVICE).append(';')
        append(Build.MODEL).append(";sdk ")
        append(Build.VERSION.SDK_INT).append(";PHONE")
    }
}

package io.github.yifeplayte.weboard.hook.hooks.singlepackage.gboard

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import io.github.yifeplayte.weboard.engine.EngineDaemon
import io.github.yifeplayte.weboard.engine.EngineGuest
import io.github.yifeplayte.weboard.engine.RuntimeDiagnostics
import io.github.yifeplayte.weboard.engine.WeTypePush
import io.github.yifeplayte.weboard.hook.utils.Log
import io.github.yifeplayte.weboard.hook.utils.XSharedPreferences
import io.github.yifeplayte.weboard.hook.utils.cloud.ClipboardSync
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing
import io.github.yifeplayte.weboard.utils.DeviceName
import io.github.yifeplayte.weboard.utils.EngineProtocol
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile

/**
 * Gboard-process cloud/push/runtime bridge.
 *
 * Owns wetap initialization/retry, device-group refresh, broadcast events and
 * runtime diagnostic reporting, keeping [WeTypeKernel] focused on input and
 * candidate adaptation. [stop] tears down retries, push channel and executor.
 */
class WeTypeCloudRuntime(
    private val context: Context,
    private val baseDir: File,
    private val engineProvider: () -> EngineDaemon?,
) {
    private companion object {
        const val MODULE_PACKAGE = "io.github.yifeplayte.weboard"
        val PUSH_RETRY_DELAYS = longArrayOf(5_000L, 15_000L, 30_000L)
        const val PUSH_RETRY_MAX_DELAY_MS = 60_000L
    }

    @Volatile
    private var active = false

    @Volatile
    private var statusDir: File? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pushExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WeBoardPush").apply { isDaemon = true }
    }
    private val pushRefreshPending = AtomicBoolean(false)

    fun start() {
        active = true
        statusDir = baseDir
    }

    fun stop() {
        active = false
        statusDir = null
        mainHandler.removeCallbacksAndMessages(null)
        pushRefreshPending.set(false)
        WeTypePush.stop()
        pushExecutor.shutdownNow()
    }

    fun reportIssue(source: String, message: String, error: Throwable? = null) {
        statusDir?.let { RuntimeDiagnostics.reportIssue(it, source, message, error) }
    }

    fun clearIssue(source: String) {
        statusDir?.let { RuntimeDiagnostics.clearIssue(it, source) }
    }

    fun onClipboardIssue(source: String, message: String?) {
        if (message == null) clearIssue(source) else reportIssue(source, message)
    }

    fun handlePushNotify(type: Int, data: ByteArray?) {
        if (!active) return
        when (type) {
            4, 7 -> ClipboardSync.onPushNotify(type, data)
            2, 5, 6, 8, 9, 10 -> {
                if (type == 9 && data != null) {
                    WeChatPairing.parsePushGroupFuncSwitch(data)?.let {
                        ClipboardSync.updateFuncSwitch(it.groupId, it.funcSwitch)
                        broadcastGroupChanged(it.groupId, it.funcSwitch)
                    }
                }
                refreshGroupFromPush()
            }
        }
    }

    fun broadcastGroupChanged(
        groupId: Long,
        funcSwitch: Long,
        hotWordVersion: Long? = null,
    ) {
        if (groupId <= 0L) return
        val token = XSharedPreferences.getString(EngineProtocol.TOKEN_KEY, "")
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

    private fun refreshGroupFromPush() {
        if (!active || !pushRefreshPending.compareAndSet(false, true)) return
        pushExecutor.execute {
            if (!active) return@execute
            try {
                val daemon = engineProvider() ?: return@execute
                val liveIdentity = daemon.currentIdentityJson()
                    .ifBlank { XSharedPreferences.getString(WeChatPairing.PREF_KEY, "") }
                if (liveIdentity.isBlank()) return@execute
                val pairingName = DeviceName.forPairing()
                val group = runCatching {
                    WeChatPairing.fetchGroupInfo(liveIdentity, pairingName)
                }.onFailure {
                    Log.w("WeType group refresh from push failed", it)
                    reportIssue("group", "group refresh failed", it)
                }.getOrNull() ?: return@execute
                if (!active) return@execute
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
                clearIssue("group")
                broadcastGroupChanged(
                    group.groupId,
                    group.funcSwitch,
                    group.hotWordVersion,
                )
            } finally {
                pushRefreshPending.set(false)
            }
        }
    }

    fun initPushWithRetry(identityJson: String, attempt: Int = 0) {
        if (!active || !XSharedPreferences.getBoolean(EngineGuest.PREF_IMPORTED, true)) return
        val started = runCatching {
            WeTypePush.initialize(
                File(baseDir, "lib"),
                File(baseDir, "work"),
                identityJson,
                onNotify = { type, data ->
                    if (active) handlePushNotify(type, data)
                },
                onConnection = { connected ->
                    if (active && connected) ClipboardSync.onWsConnected()
                },
                onResult = { ready ->
                    if (active) {
                        Log.i("WeType push -> $ready")
                        if (ready) {
                            clearIssue("push")
                        } else {
                            reportIssue("push", "wetap init failed")
                            schedulePushRetry(identityJson, attempt)
                        }
                    }
                },
            )
        }.onFailure {
            Log.w("WeType push init failed", it)
            reportIssue("push", "push init failed", it)
        }.isSuccess
        if (!started && active) schedulePushRetry(identityJson, attempt)
    }

    private fun schedulePushRetry(identityJson: String, attempt: Int) {
        if (!active || !XSharedPreferences.getBoolean(EngineGuest.PREF_IMPORTED, true)) return
        val delay = PUSH_RETRY_DELAYS.getOrElse(attempt) { PUSH_RETRY_MAX_DELAY_MS }
        Log.i("WeType push retry in ${delay}ms attempt=${attempt + 1}")
        mainHandler.postDelayed({
            if (!active ||
                !XSharedPreferences.getBoolean(EngineGuest.PREF_IMPORTED, true)
            ) return@postDelayed
            runCatching {
                pushExecutor.execute {
                    if (active) initPushWithRetry(identityJson, attempt + 1)
                }
            }
        }, delay)
    }
}

package com.yifeplayte.gboardwetype.utils

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.yifeplayte.gboardwetype.App
import com.yifeplayte.gboardwetype.R
import com.yifeplayte.gboardwetype.hook.utils.cloud.WeChatPairing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps a generated match code alive for the whole app process.
 *
 * The official client does the same from its `BindMatchCodeProvider`: while a code
 * exists it polls `GetMatchCodeStatus` (4814/40) and, **without asking the user**,
 * confirms a joiner with `RealBindMatchCode` (4814/32). A confirmation prompt is
 * only shown when the server sets `showReconfirm`:
 *
 * ```js
 * case 616:                                 // status == Binding, new bindId
 *   status = BindStatus.PushBindConnect     // "connecting"
 *   realBindRemoteMatchCode(bindId)         // auto-accept
 * case 645:                                 // showReconfirm == true
 *   status = BindStatus.PushBindReconfirm   // ask the user instead
 * ```
 *
 * Polling lives here (not in the dialog) so closing the sheet does not drop a
 * pending join request.
 */
object DeviceGroupSync {
    private const val POLL_INTERVAL_MILLIS = 2_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var handledBindId = ""

    /** Bumped whenever the group membership may have changed. */
    var groupVersion by mutableStateOf(0)
        private set

    var matchCode by mutableStateOf<WeChatPairing.MatchCode?>(null)
        private set

    /** Seconds left for [matchCode]; the server sends a duration, not a deadline. */
    var remainingSeconds by mutableStateOf(0L)
        private set

    /** Set only when the server asks for an explicit reconfirmation. */
    var reconfirm by mutableStateOf<WeChatPairing.MatchCodeStatus?>(null)
        private set

    var busy by mutableStateOf(false)
        private set

    var error by mutableStateOf("")
        private set

    /** Last match-code poll failure; cleared after a successful poll or clear. */
    var pollError by mutableStateOf("")
        private set

    /** Identity used for the group commands; set before creating a code. */
    @Volatile
    private var identityJson: String = ""

    @Volatile
    private var deviceName: String = ""

    @Volatile
    private var lastPollError: String = ""

    fun configure(identity: String, name: String) {
        if (identity.isNotBlank()) identityJson = identity
        if (name.isNotBlank()) deviceName = name
    }

    fun create() {
        if (busy) return
        val identity = identityJson
        if (identity.isBlank() || deviceName.isBlank()) {
            error = App.appContext.getString(R.string.device_group_not_linked)
            return
        }
        busy = true
        error = ""
        scope.launch {
            val result = runCatching {
                WeChatPairing.createMatchCode(identity, deviceName)
            }
            busy = false
            result.onSuccess { code ->
                handledBindId = ""
                reconfirm = null
                matchCode = code
                remainingSeconds = code.expiration
                startPolling()
            }.onFailure { error = it.message.orEmpty() }
        }
    }

    fun cancel() {
        val code = matchCode ?: return
        val bindId = reconfirm?.bindId.orEmpty()
        clear()
        scope.launch {
            runCatching { WeChatPairing.releaseMatchCode(identityJson, deviceName, code.code, bindId) }
                .onFailure { Log.w("GboardWeType", "release match code failed", it) }
        }
    }

    /** Accepts a join request that the server marked as needing reconfirmation. */
    fun acceptReconfirm() {
        val status = reconfirm ?: return
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            val result = runCatching {
                WeChatPairing.realBind(identityJson, deviceName, status.bindId)
            }
            busy = false
            result.onSuccess {
                clear()
                groupVersion++
            }.onFailure { error = it.message.orEmpty() }
        }
    }

    fun declineReconfirm() {
        val status = reconfirm ?: return
        val code = matchCode ?: return
        reconfirm = null
        handledBindId = status.bindId
        scope.launch {
            runCatching {
                WeChatPairing.releaseMatchCode(identityJson, deviceName, code.code, status.bindId)
            }.onFailure { Log.w("GboardWeType", "release match code failed", it) }
        }
    }

    private fun clear() {
        job?.cancel()
        job = null
        matchCode = null
        remainingSeconds = 0
        reconfirm = null
        handledBindId = ""
        lastPollError = ""
        pollError = ""
    }

    private fun startPolling() {
        job?.cancel()
        job = scope.launch {
            val code = matchCode ?: return@launch
            var elapsed = 0L
            while (true) {
                remainingSeconds = (code.expiration - elapsed / 1000).coerceAtLeast(0)
                if (remainingSeconds == 0L) {
                    clear()
                    return@launch
                }
                if (elapsed % POLL_INTERVAL_MILLIS == 0L) {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            WeChatPairing.matchCodeStatus(identityJson, deviceName, code.code)
                        }
                    }
                    result.onFailure { error ->
                        val message = error.message.orEmpty().ifBlank {
                            error.javaClass.simpleName
                        }
                        if (message != lastPollError) {
                            lastPollError = message
                            pollError = message
                            Log.w("GboardWeType", "match code poll failed: $message", error)
                        }
                    }.onSuccess {
                        lastPollError = ""
                        pollError = ""
                    }
                    when (val decision = decideMatchCodeStatus(result.getOrNull(), handledBindId)) {
                        MatchCodeDecision.None -> Unit
                        // 2 = the code is gone on the server side.
                        MatchCodeDecision.Expired -> {
                            clear()
                            return@launch
                        }
                        is MatchCodeDecision.Reconfirm -> {
                            val status = decision.status
                            if (reconfirm?.bindId != status.bindId) {
                                reconfirm = status
                            }
                        }
                        is MatchCodeDecision.AutoBind -> {
                            val status = decision.status
                            handledBindId = status.bindId
                            val bindResult = withContext(Dispatchers.IO) {
                                runCatching {
                                    WeChatPairing.realBind(
                                        identityJson,
                                        deviceName,
                                        status.bindId,
                                    )
                                }
                            }
                            bindResult.onFailure {
                                Log.w("GboardWeType", "match code auto-confirm failed", it)
                            }
                            if (bindResult.isSuccess) {
                                clear()
                                groupVersion++
                                return@launch
                            }
                            // Let the next tick retry with the same bindId.
                            handledBindId = ""
                        }
                    }
                }
                delay(500)
                elapsed += 500
            }
        }
    }
}

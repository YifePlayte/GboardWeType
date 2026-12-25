package io.github.yifeplayte.weboard.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import io.github.yifeplayte.weboard.App
import io.github.yifeplayte.weboard.utils.SharedPreferences.mSP
import io.github.yifeplayte.weboard.utils.SharedPreferences.put
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Broadcast protocol between the module UI and the engine in Gboard's process. */
object EngineProtocol {
    const val ACTION_REQUEST = "io.github.yifeplayte.weboard.SNAPSHOT_REQUEST"
    const val ACTION_REPLY = "io.github.yifeplayte.weboard.SNAPSHOT_REPLY"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_REQUEST_ID = "request_id"
    const val EXTRA_ACTION = "action"
    const val EXTRA_PAYLOAD = "payload"
    const val EXTRA_OK = "ok"
    const val EXTRA_ERROR = "error"
    const val EXTRA_DATA = "data"
    const val TOKEN_KEY = "snapshot_token"
    const val HOST_PACKAGE = HostApp.PACKAGE

    const val ACTION_SYNC_STATUS = "sync_status"
    const val ACTION_HOTWORDS_LIST = "hotwords_list"
    const val ACTION_HOTWORDS_SET = "hotwords_set"
    const val ACTION_HOTWORDS_DELETE = "hotwords_delete"
    const val ACTION_GROUP_SYNC = "group_sync"
    const val ACTION_GROUP_CHANGED = "io.github.yifeplayte.weboard.GROUP_CHANGED"
    const val ACTION_GET_IDENTITY = "get_identity"
    const val ACTION_SET_IDENTITY = "set_identity"
    const val ACTION_RUNTIME_STATUS = "runtime_status"
    const val ACTION_CLEAR_ENGINE = "clear_engine"
}

object EngineBridge {
    private const val TIMEOUT_MILLIS = 10_000L
    private val secureRandom = SecureRandom()

    private fun hostPackage(): String =
        App.mService?.runningTargets?.firstOrNull()?.processName?.substringBefore(':')
            ?.takeIf { it.isNotBlank() }
            ?: EngineProtocol.HOST_PACKAGE

    @Synchronized
    fun ensureToken(): String {
        val prefs = mSP ?: return ""
        val existing = prefs.getString(EngineProtocol.TOKEN_KEY, "").orEmpty()
        if (existing.isNotBlank()) return existing
        val bytes = ByteArray(16).also(secureRandom::nextBytes)
        val token = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        prefs.put(EngineProtocol.TOKEN_KEY, token)
        return token
    }

    suspend fun request(
        context: Context,
        action: String,
        payload: JSONObject = JSONObject(),
    ): JSONObject {
        val token = ensureToken()
        if (token.isBlank()) throw IOException("service_not_ready")
        val requestId = UUID.randomUUID().toString()
        val appContext = context.applicationContext
        val result = withTimeoutOrNull(TIMEOUT_MILLIS) {
            suspendCancellableCoroutine { continuation ->
                val done = AtomicBoolean(false)
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(receiverContext: Context, intent: Intent) {
                        if (intent.getStringExtra(EngineProtocol.EXTRA_TOKEN) != token) return
                        if (intent.getStringExtra(EngineProtocol.EXTRA_REQUEST_ID) != requestId) return
                        if (!done.compareAndSet(false, true)) return
                        runCatching { appContext.unregisterReceiver(this) }
                        val ok = intent.getBooleanExtra(EngineProtocol.EXTRA_OK, false)
                        val error = intent.getStringExtra(EngineProtocol.EXTRA_ERROR).orEmpty()
                        val data = intent.getStringExtra(EngineProtocol.EXTRA_DATA).orEmpty()
                        if (ok) {
                            val json = runCatching {
                                if (data.isBlank()) JSONObject() else JSONObject(data)
                            }.getOrElse { JSONObject() }
                            continuation.resume(json)
                        } else {
                            continuation.resumeWithException(IOException(error.ifBlank { "engine_error" }))
                        }
                    }
                }
                runCatching {
                    appContext.registerReceiver(
                        receiver,
                        IntentFilter(EngineProtocol.ACTION_REPLY),
                        Context.RECEIVER_EXPORTED,
                    )
                }.onFailure {
                    if (done.compareAndSet(false, true)) {
                        continuation.resumeWithException(IOException("register_failed"))
                    }
                    return@suspendCancellableCoroutine
                }
                continuation.invokeOnCancellation {
                    if (done.compareAndSet(false, true)) {
                        runCatching { appContext.unregisterReceiver(receiver) }
                    }
                }
                val intent = Intent(EngineProtocol.ACTION_REQUEST)
                    .setPackage(hostPackage())
                    .putExtra(EngineProtocol.EXTRA_TOKEN, token)
                    .putExtra(EngineProtocol.EXTRA_REQUEST_ID, requestId)
                    .putExtra(EngineProtocol.EXTRA_ACTION, action)
                    .putExtra(EngineProtocol.EXTRA_PAYLOAD, payload.toString())
                appContext.sendBroadcast(intent)
            }
        }
        return result ?: throw IOException("engine_timeout")
    }

    /**
     * Blocking variant for background callers that need a best-effort reply
     * from Gboard (identity/runtime status/clear). Returns null if the engine
     * process is not running or does not answer in time.
     *
     * Must be called off the main thread.
     */
    fun requestBlocking(
        context: Context,
        action: String,
        payload: JSONObject = JSONObject(),
        timeoutMillis: Long = 1500L,
    ): JSONObject? {
        val token = ensureToken()
        if (token.isBlank()) return null
        val requestId = UUID.randomUUID().toString()
        val appContext = context.applicationContext
        val latch = CountDownLatch(1)
        val result = AtomicReference<Intent?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                if (intent.getStringExtra(EngineProtocol.EXTRA_TOKEN) != token) return
                if (intent.getStringExtra(EngineProtocol.EXTRA_REQUEST_ID) != requestId) return
                result.set(intent)
                latch.countDown()
            }
        }
        val registered = runCatching {
            appContext.registerReceiver(
                receiver,
                IntentFilter(EngineProtocol.ACTION_REPLY),
                Context.RECEIVER_EXPORTED,
            )
        }.isSuccess
        if (!registered) return null
        return try {
            val intent = Intent(EngineProtocol.ACTION_REQUEST)
                .setPackage(hostPackage())
                .putExtra(EngineProtocol.EXTRA_TOKEN, token)
                .putExtra(EngineProtocol.EXTRA_REQUEST_ID, requestId)
                .putExtra(EngineProtocol.EXTRA_ACTION, action)
                .putExtra(EngineProtocol.EXTRA_PAYLOAD, payload.toString())
            appContext.sendBroadcast(intent)
            if (!latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) return null
            val reply = result.get() ?: return null
            if (!reply.getBooleanExtra(EngineProtocol.EXTRA_OK, false)) return null
            val data = reply.getStringExtra(EngineProtocol.EXTRA_DATA).orEmpty()
            runCatching {
                if (data.isBlank()) JSONObject() else JSONObject(data)
            }.getOrNull()
        } catch (_: InterruptedException) {
            null
        } finally {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }
}

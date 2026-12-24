package com.yifeplayte.gboardwetype.utils

import android.util.Log
import com.topjohnwu.superuser.Shell
import com.yifeplayte.gboardwetype.BuildConfig
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Single root-shell entry point for the module UI.
 *
 * Wraps libsu with bounded waits, timeout exit-code handling and a cached root
 * probe so callers fail fast with a clear reason instead of blocking when root
 * is unavailable.
 */
object RootShell {
    private const val TAG = "GboardWeType"
    const val DEFAULT_TIMEOUT_SECONDS = 30L
    const val ROOT_UNAVAILABLE_CODE = -2
    private const val PROBE_TIMEOUT_SECONDS = 8L
    private const val PROBE_GRACE_SECONDS = 2L
    private const val ROOT_CACHE_MS = 10_000L

    data class Result(
        val out: List<String>,
        val err: List<String>,
        val code: Int,
        val timedOut: Boolean = false,
        val rootUnavailable: Boolean = false,
    ) {
        val isSuccess: Boolean get() = !timedOut && !rootUnavailable && code == 0

        fun errorSummary(): String = when {
            rootUnavailable -> "root unavailable"
            timedOut -> "timeout"
            err.isNotEmpty() -> err.joinToString(" ").take(160)
            else -> "exit code $code"
        }
    }

    @Volatile
    private var lastProbeAt = 0L
    @Volatile
    private var lastProbeRoot = false

    init {
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        Shell.setDefaultBuilder(Shell.Builder.create())
    }

    private fun shellQuote(command: String): String =
        "'" + command.replace("'", "'\\''") + "'"

    fun exec(
        command: String,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
        waitGraceSeconds: Long = 5L,
    ): Result {
        if (!isRootAvailable()) {
            return Result(
                out = emptyList(),
                err = listOf("root unavailable"),
                code = ROOT_UNAVAILABLE_CODE,
                rootUnavailable = true,
            )
        }
        return execRaw(command, timeoutSeconds, waitGraceSeconds)
    }

    private fun execRaw(
        command: String,
        timeoutSeconds: Long,
        waitGraceSeconds: Long,
    ): Result {
        // toybox timeout terminates the child process on expiry; the extra
        // Future wait protects only against a shell-side hang.
        val wrapped = "timeout ${timeoutSeconds}s sh -c ${shellQuote(command)}"
        val future = try {
            Shell.cmd(wrapped).enqueue()
        } catch (t: Throwable) {
            Log.w(TAG, "root command enqueue failed", t)
            return Result(
                out = emptyList(),
                err = listOf("${t.javaClass.simpleName}: ${t.message.orEmpty()}"),
                code = -1,
            )
        }
        return try {
            val result = future.get(timeoutSeconds + waitGraceSeconds, TimeUnit.SECONDS)
            val timedOut = result.code == 124
            if (timedOut) Log.w(TAG, "root command timed out after ${timeoutSeconds}s")
            Result(result.out, result.err, result.code, timedOut = timedOut)
        } catch (e: TimeoutException) {
            future.cancel(true)
            Log.w(TAG, "root command wait timed out after ${timeoutSeconds + waitGraceSeconds}s")
            Result(
                out = emptyList(),
                err = listOf("timeout after ${timeoutSeconds}s"),
                code = -1,
                timedOut = true,
            )
        } catch (t: Throwable) {
            future.cancel(true)
            Log.w(TAG, "root command failed", t)
            Result(
                out = emptyList(),
                err = listOf("${t.javaClass.simpleName}: ${t.message.orEmpty()}"),
                code = -1,
            )
        }
    }

    /** True when a root shell is available; the probe result is cached briefly. */
    fun isRootAvailable(force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (!force && lastProbeAt > 0L && now - lastProbeAt < ROOT_CACHE_MS) {
                return lastProbeRoot
            }
        }
        return probeRoot(force)
    }

    @Synchronized
    private fun probeRoot(force: Boolean): Boolean {
        val now = System.currentTimeMillis()
        if (!force && lastProbeAt > 0L && now - lastProbeAt < ROOT_CACHE_MS) {
            return lastProbeRoot
        }
        // No su binary at all: fail immediately without creating a shell.
        if (runCatching { Shell.isAppGrantedRoot() }.getOrNull() == false) {
            lastProbeAt = now
            lastProbeRoot = false
            return false
        }
        val cached = runCatching { Shell.getCachedShell() }.getOrNull()
        if (cached != null && cached.isAlive) {
            if (cached.isRoot) {
                lastProbeAt = now
                lastProbeRoot = true
                return true
            }
            // Drop a non-root cached shell so a later grant can be picked up.
            runCatching { cached.close() }
        }
        val result = execRaw("id -u", PROBE_TIMEOUT_SECONDS, PROBE_GRACE_SECONDS)
        val ok = result.isSuccess && result.out.any { it.trim() == "0" }
        lastProbeAt = System.currentTimeMillis()
        lastProbeRoot = ok
        return ok
    }
}

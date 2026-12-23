package com.yifeplayte.gboardwetype.utils

import android.util.Log
import com.topjohnwu.superuser.Shell
import com.yifeplayte.gboardwetype.BuildConfig
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Single root-shell entry point for the module UI.
 *
 * Wraps libsu's shell job in a bounded wait so a stuck command cannot block
 * import/restart flows forever; callers get one result type instead of
 * depending on libsu's Shell.Result directly.
 */
object Terminal {
    private const val TAG = "GboardWeType"
    const val DEFAULT_TIMEOUT_SECONDS = 30L

    data class Result(
        val out: List<String>,
        val err: List<String>,
        val code: Int,
        val timedOut: Boolean = false,
    ) {
        val isSuccess: Boolean get() = !timedOut && code == 0
    }

    init {
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        Shell.setDefaultBuilder(Shell.Builder.create())
    }

    private fun shellQuote(command: String): String =
        "'" + command.replace("'", "'\\''") + "'"

    fun exec(
        command: String,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    ): Result {
        // toybox timeout terminates the child process on expiry; the extra
        // Future wait protects only against a shell-side hang.
        val wrapped = "timeout ${timeoutSeconds}s sh -c ${shellQuote(command)}"
        val future = Shell.cmd(wrapped).enqueue()
        return try {
            val result = future.get(timeoutSeconds + 5, TimeUnit.SECONDS)
            val timedOut = result.code == 124
            if (timedOut) Log.w(TAG, "root command timed out after ${timeoutSeconds}s")
            Result(result.out, result.err, result.code, timedOut = timedOut)
        } catch (e: TimeoutException) {
            future.cancel(true)
            Log.w(TAG, "root command wait timed out after ${timeoutSeconds + 5}s")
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
}

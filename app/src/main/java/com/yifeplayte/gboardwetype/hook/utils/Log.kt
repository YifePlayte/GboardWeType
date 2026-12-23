package com.yifeplayte.gboardwetype.hook.utils

import android.util.Log as AndroidLog
import io.github.lingqiqi5211.ezhooktool.core.EzLogger
import io.github.lingqiqi5211.ezhooktool.xposed.EzXposed

/**
 * Hook-process logger.
 *
 * Normal logs go to logcat only. Use the explicit `lsposed*` methods for the
 * few lifecycle lines that should also be persisted by the LSPosed log;
 * mirroring every log to LSPosed writes a large amount of disk I/O.
 */
object Log : EzLogger {
    private const val TAG = "GboardWeType"
    private val base get() = runCatching { EzXposed.base }.getOrNull()

    var androidLogLevel: Int = AndroidLog.VERBOSE

    private fun logcat(priority: Int, msg: String, t: Throwable?) {
        if (androidLogLevel > priority) return
        when (priority) {
            AndroidLog.VERBOSE -> if (t != null) AndroidLog.v(TAG, msg, t) else AndroidLog.v(TAG, msg)
            AndroidLog.DEBUG -> if (t != null) AndroidLog.d(TAG, msg, t) else AndroidLog.d(TAG, msg)
            AndroidLog.INFO -> if (t != null) AndroidLog.i(TAG, msg, t) else AndroidLog.i(TAG, msg)
            AndroidLog.WARN -> if (t != null) AndroidLog.w(TAG, msg, t) else AndroidLog.w(TAG, msg)
            else -> if (t != null) AndroidLog.e(TAG, msg, t) else AndroidLog.e(TAG, msg)
        }
    }

    fun v(msg: String, t: Throwable? = null) = logcat(AndroidLog.VERBOSE, msg, t)
    fun d(msg: String, t: Throwable? = null) = logcat(AndroidLog.DEBUG, msg, t)
    fun i(msg: String, t: Throwable? = null) = logcat(AndroidLog.INFO, msg, t)
    fun w(msg: String, t: Throwable? = null) = logcat(AndroidLog.WARN, msg, t)
    fun e(msg: String, t: Throwable? = null) = logcat(AndroidLog.ERROR, msg, t)

    /** Writes to both logcat and the persistent LSPosed log. Use sparingly. */
    fun lsposed(priority: Int, msg: String, t: Throwable? = null) {
        logcat(priority, msg, t)
        runCatching { base?.log(priority, TAG, msg, t) }
    }

    fun lsposed(msg: String, t: Throwable? = null) =
        lsposed(AndroidLog.INFO, msg, t)

    fun lsposedWarn(msg: String, t: Throwable? = null) =
        lsposed(AndroidLog.WARN, msg, t)

    fun lsposedError(msg: String, t: Throwable? = null) =
        lsposed(AndroidLog.ERROR, msg, t)

    override fun debug(tag: String, msg: String) = d("[$tag] $msg")
    override fun warn(tag: String, msg: String) = w("[$tag] $msg")
    override fun error(tag: String, msg: String, t: Throwable?) = e("[$tag] $msg", t)
}

package com.yifeplayte.gboardwetype.engine

import android.util.Log

/** Plain logcat logger for the module app process (no Xposed API here). */
object EngineLog {
    private const val TAG = "GboardWeType"

    fun i(msg: String, t: Throwable? = null) = if (t != null) Log.i(TAG, msg, t) else Log.i(TAG, msg)
    fun w(msg: String, t: Throwable? = null) = if (t != null) Log.w(TAG, msg, t) else Log.w(TAG, msg)
    fun e(msg: String, t: Throwable? = null) = if (t != null) Log.e(TAG, msg, t) else Log.e(TAG, msg)
}

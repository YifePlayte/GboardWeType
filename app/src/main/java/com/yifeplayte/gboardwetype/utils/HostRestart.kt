package com.yifeplayte.gboardwetype.utils

import android.util.Log

/** Restarts hooked host packages so their hooks reload. */
object HostRestart {
    const val GBOARD_PACKAGE = HostApp.PACKAGE

    fun restart(packageName: String) {
        val result = Terminal.exec("killall $packageName", timeoutSeconds = 10L)
        Log.i(
            "GboardWeType",
            "restart $packageName ok=${result.isSuccess} out=${result.out.joinToString("|")} " +
                "err=${result.err.joinToString("|")}",
        )
    }

    fun restartGboard() = restart(HostApp.PACKAGE)
}

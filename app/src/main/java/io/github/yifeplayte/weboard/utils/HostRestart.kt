package io.github.yifeplayte.weboard.utils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import io.github.yifeplayte.weboard.R

/** Restarts hooked host packages so their hooks reload. Only this uses root. */
object HostRestart {
    const val GBOARD_PACKAGE = HostApp.PACKAGE
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun showRootToast(context: Context) {
        val appContext = context.applicationContext
        mainHandler.post {
            Toast.makeText(appContext, R.string.root_required_restart, Toast.LENGTH_SHORT).show()
        }
    }

    fun restart(context: Context, packageName: String): Boolean {
        if (!RootShell.isRootAvailable(force = true)) {
            showRootToast(context)
            return false
        }
        val result = RootShell.exec("killall $packageName", timeoutSeconds = 10L)
        if (result.rootUnavailable) {
            showRootToast(context)
            return false
        }
        Log.i(
            "WeBoard",
            "restart $packageName ok=${result.isSuccess} out=${result.out.joinToString("|")} " +
                "err=${result.err.joinToString("|")}",
        )
        return result.isSuccess
    }

    fun restartGboard(context: Context): Boolean = restart(context, HostApp.PACKAGE)
}

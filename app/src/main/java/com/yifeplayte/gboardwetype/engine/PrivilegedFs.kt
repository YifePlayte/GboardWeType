package com.yifeplayte.gboardwetype.engine

import com.yifeplayte.gboardwetype.utils.HostApp
import com.yifeplayte.gboardwetype.utils.RootShell
import java.io.File

/**
 * Root-backed access to Gboard's private data through init's mount namespace.
 *
 * All `/proc/1/root/...` paths and ownership fix-ups live here so the UI only
 * deals with guest file names and [RootShell.Result] error codes.
 */
object PrivilegedFs {
    private const val TAG = "GboardWeType"

    private fun ownerExpr(): String = "$(stat -c %u:%g '${HostApp.DATA_DIR}')"

    val guestDir: String = "${HostApp.DATA_DIR}/app_${EngineGuest.DIR_NAME}"

    private fun prefsPath(name: String): String =
        "${HostApp.DATA_DIR}/shared_prefs/$name"

    fun readGuestText(name: String, timeoutSeconds: Long = 15L): String? {
        val result = RootShell.exec(
            "cat '${guestDir}/$name' 2>/dev/null",
            timeoutSeconds = timeoutSeconds,
        )
        if (!result.isSuccess) return null
        return result.out.joinToString("\n").trim().takeIf { it.isNotEmpty() }
    }

    fun writeGuestText(
        name: String,
        content: String,
        timeoutSeconds: Long = 30L,
    ): RootShell.Result {
        val escaped = content.replace("'", "'\\''")
        val path = "$guestDir/$name"
        val cmd = "mkdir -p '$guestDir' && chown ${ownerExpr()} '$guestDir' && chmod 700 '$guestDir' && " +
            "printf '%s' '$escaped' > '$path.part' && chown ${ownerExpr()} '$path.part' && " +
            "chmod 600 '$path.part' && mv '$path.part' '$path'"
        return RootShell.exec(cmd, timeoutSeconds = timeoutSeconds)
    }

    fun pushEngineImport(
        apkPart: File,
        metaJson: String,
        timeoutSeconds: Long = 120L,
    ): RootShell.Result {
        val escapedMeta = metaJson.replace("'", "'\\''")
        val cmd = buildString {
            // Only write the import files; Gboard cleans its own extracted
            // payload from inside its process (it owns the directory).
            append("mkdir -p '$guestDir' && chown ${ownerExpr()} '$guestDir' && chmod 700 '$guestDir' && ")
            append("cp '${apkPart.absolutePath}' '$guestDir/${EngineGuest.APK_NAME}.part' && ")
            append("chown ${ownerExpr()} '$guestDir/${EngineGuest.APK_NAME}.part' && chmod 600 '$guestDir/${EngineGuest.APK_NAME}.part' && ")
            append("mv '$guestDir/${EngineGuest.APK_NAME}.part' '$guestDir/${EngineGuest.APK_NAME}' && ")
            append("printf '%s' '$escapedMeta' > '$guestDir/${EngineGuest.META_NAME}.part' && ")
            append("chown ${ownerExpr()} '$guestDir/${EngineGuest.META_NAME}.part' && chmod 600 '$guestDir/${EngineGuest.META_NAME}.part' && ")
            append("mv '$guestDir/${EngineGuest.META_NAME}.part' '$guestDir/${EngineGuest.META_NAME}' && echo OK")
        }
        return RootShell.exec(cmd, timeoutSeconds = timeoutSeconds)
    }

    fun deleteEngineState(timeoutSeconds: Long = 30L): RootShell.Result {
        val cmd = "rm -rf '$guestDir' && rm -f " +
            "'${prefsPath("gboard_wetype_clipboard.xml")}' " +
            "'${prefsPath("gboard_wetype_dex_cache.xml")}'"
        return RootShell.exec(cmd, timeoutSeconds = timeoutSeconds)
    }
}

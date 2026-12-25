package io.github.yifeplayte.weboard.engine

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import io.github.yifeplayte.weboard.utils.HostApp
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only bridge that lets the hooked Gboard process pull the imported
 * engine APK and metadata from the module app without root.
 *
 * Exported so the provider can be opened from Gboard's process, but access is
 * restricted by caller UID inside every file operation.
 */
class EnginePayloadProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "io.github.yifeplayte.weboard.enginefiles"
        const val PATH_META = "meta"
        const val PATH_APK = "apk"

        fun metaUri(): Uri = Uri.parse("content://$AUTHORITY/$PATH_META")
        fun apkUri(): Uri = Uri.parse("content://$AUTHORITY/$PATH_APK")
    }

    override fun onCreate(): Boolean = true

    private fun ensureAllowedCaller() {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return
        val pm = context?.packageManager
            ?: throw SecurityException("provider context unavailable")
        val packages = runCatching { pm.getPackagesForUid(uid) }.getOrNull().orEmpty()
        if (HostApp.PACKAGE !in packages) {
            throw SecurityException("caller uid $uid is not allowed")
        }
    }

    private fun fileFor(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("provider context unavailable")
        return when (uri.lastPathSegment) {
            PATH_META -> EngineImport.metaFile(ctx)
            PATH_APK -> EngineImport.apkFile(ctx)
            else -> throw FileNotFoundException(uri.toString())
        }
    }

    private fun openReadOnly(uri: Uri, mode: String): ParcelFileDescriptor {
        ensureAllowedCaller()
        if (mode != "r") throw SecurityException("read-only provider")
        val file = fileFor(uri)
        if (!file.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = openReadOnly(uri, mode)

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
        val fd = openReadOnly(uri, mode)
        return AssetFileDescriptor(fd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun getType(uri: Uri): String? = when (uri.lastPathSegment) {
        PATH_META -> "application/json"
        PATH_APK -> "application/vnd.android.package-archive"
        else -> null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

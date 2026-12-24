package com.yifeplayte.gboardwetype.hook.utils.cloud

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log

/**
 * MediaStore persistence for received clipboard images.
 *
 * Images live under `Pictures/WeType`; only the newest one is kept after a
 * successful clipboard apply, and clearing the engine removes all of them.
 */
internal object ClipboardImageStore {
    private const val TAG = "GboardWeType"

    fun save(
        context: Context,
        bytes: ByteArray,
        kind: ClipboardMedia.ImageKind,
    ): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(
                MediaStore.Images.Media.DISPLAY_NAME,
                "wetype_${System.currentTimeMillis()}.${kind.extension}",
            )
            put(MediaStore.Images.Media.MIME_TYPE, kind.mime)
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/WeType",
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return null
        val written = runCatching {
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("openOutput failed")
        }.onFailure {
            Log.w(TAG, "clipboard sync save image failed", it)
        }.isSuccess
        if (!written) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        runCatching { resolver.update(uri, done, null, null) }
        return uri
    }

    fun delete(context: Context, uri: Uri) {
        runCatching { context.contentResolver.delete(uri, null, null) }
    }

    fun cleanup(context: Context, keep: Uri?) {
        runCatching {
            val resolver = context.contentResolver
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("${Environment.DIRECTORY_PICTURES}/WeType%")
            val saved = ArrayList<Uri>()
            resolver.query(
                collection,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                args,
                null,
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                while (cursor.moveToNext()) {
                    saved.add(ContentUris.withAppendedId(collection, cursor.getLong(idIndex)))
                }
            }
            for (uri in saved) {
                if (keep != null && uri == keep) continue
                runCatching { resolver.delete(uri, null, null) }
            }
        }.onFailure { Log.w(TAG, "clipboard sync cleanup images failed", it) }
    }
}

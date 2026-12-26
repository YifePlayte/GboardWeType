package io.github.yifeplayte.weboard.engine

import android.content.Context
import java.io.File

/**
 * Gboard-side helpers for reading the imported engine payload from the module
 * app through [EnginePayloadProvider]. No root access is involved.
 */
object EngineGuestSync {
    fun syncMetaFromModule(context: Context, baseDir: File): Boolean {
        val text = readTextFromProvider(context, EnginePayloadProvider.metaUri()) ?: return false
        if (text.isBlank()) return false
        val sha = runCatching { org.json.JSONObject(text).optString("sha256") }.getOrNull()
        if (sha.isNullOrBlank() || EngineSpecs.bySha256(sha) == null) return false
        return runCatching {
            baseDir.mkdirs()
            val target = File(baseDir, EngineGuest.META_NAME)
            if (!(target.isFile && target.readText() == text)) {
                val part = File(baseDir, EngineGuest.META_NAME + ".part")
                part.writeText(text)
                if (!part.renameTo(target)) {
                    target.writeText(text)
                    part.delete()
                }
            }
            return true
        }.getOrDefault(false)
    }

    fun copyApkFromModule(context: Context, baseDir: File): Boolean = runCatching {
        baseDir.mkdirs()
        val target = File(baseDir, EngineGuest.APK_NAME)
        val part = File(baseDir, EngineGuest.APK_NAME + ".part")
        val input = openProviderInput(context, EnginePayloadProvider.apkUri())
            ?: error("module engine APK unavailable")
        input.use { src ->
            part.outputStream().use { dst ->
                src.copyTo(dst, 1 shl 20)
            }
        }
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
        target.isFile
    }.getOrDefault(false)

    private fun openProviderInput(
        context: Context,
        uri: android.net.Uri,
    ): java.io.InputStream? {
        repeat(8) { attempt ->
            val input = runCatching {
                context.contentResolver.openInputStream(uri)
            }.getOrNull()
            if (input != null) return input
            if (attempt < 7) runCatching { Thread.sleep(100L) }
        }
        return null
    }

    private fun readTextFromProvider(context: Context, uri: android.net.Uri): String? =
        openProviderInput(context, uri)?.use { input ->
            input.bufferedReader().use { it.readText() }
        }
}

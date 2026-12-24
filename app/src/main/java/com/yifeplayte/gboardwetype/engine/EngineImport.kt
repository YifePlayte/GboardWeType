package com.yifeplayte.gboardwetype.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import com.yifeplayte.gboardwetype.R
import com.yifeplayte.gboardwetype.utils.HostRestart
import com.yifeplayte.gboardwetype.utils.RootShell
import com.yifeplayte.gboardwetype.utils.SharedPreferences.mSP
import com.yifeplayte.gboardwetype.utils.SharedPreferences.put
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class EngineApkMeta(
    val version: String,
    val sha256: String,
    val size: Long,
    val importId: String = "",
)

sealed interface GuestPayloadResult {
    data object UpToDate : GuestPayloadResult
    data object Refreshed : GuestPayloadResult
    data class Failed(val message: String) : GuestPayloadResult
}

data class EngineRuntimeStatus(
    val hookFailures: List<String> = emptyList(),
    val engineError: String = "",
    val issues: List<RuntimeIssue> = emptyList(),
)

/**
 * Module-app side of runtime engine import: copies the user-selected official
 * WeType APK into module-private storage and validates it by SHA-256.
 *
 * The module app pushes a copy into Gboard's private guest directory via root
 * (libsu), because Gboard runs under a different UID.
 */
object EngineImport {
    private const val DIR_NAME = "wetype"
    private const val APK_NAME = "wetype.apk"
    private const val META_NAME = "meta.json"

    fun apkFile(context: Context): File = File(context.filesDir, "$DIR_NAME/$APK_NAME")
    fun metaFile(context: Context): File = File(context.filesDir, "$DIR_NAME/$META_NAME")

    fun readMeta(context: Context): EngineApkMeta? = runCatching {
        val metaFile = metaFile(context)
        if (!metaFile.isFile) return null
        val json = JSONObject(metaFile.readText())
        val version = json.getString("version")
        val sha256 = json.getString("sha256")
        val size = json.getLong("size")
        val importId = json.optString("importId")
        val apk = apkFile(context)
        if (size <= 0 || !apk.isFile || apk.length() != size) return null
        if (EngineSpecs.bySha256(sha256) == null) return null
        EngineApkMeta(version, sha256, size, importId)
    }.getOrNull()

    fun importFromUri(context: Context, uri: Uri): Result<EngineApkMeta> = runCatching {
        if (!RootShell.isRootAvailable(force = true)) {
            error(context.getString(R.string.root_required))
        }
        val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
        val apk = File(dir, APK_NAME)
        val part = File(dir, "$APK_NAME.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            part.outputStream().use { output ->
                val buffer = ByteArray(1 shl 20)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    total += n
                }
            }
        } ?: error(context.getString(R.string.engine_import_unreadable))
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val spec = EngineSpecs.bySha256(sha256)
            ?: error(context.getString(R.string.engine_import_unsupported))
        val meta = EngineApkMeta(spec.version, sha256, total, System.currentTimeMillis().toString())
        val metaJson = JSONObject()
            .put("version", meta.version)
            .put("sha256", meta.sha256)
            .put("size", meta.size)
            .put("importId", meta.importId)
            .toString()
        pushToGboardGuest(context, part, metaJson)
        if (!part.renameTo(apk)) {
            part.copyTo(apk, overwrite = true)
            part.delete()
        }
        File(dir, META_NAME).writeText(metaJson)
        mSP.put(EngineGuest.PREF_IMPORTED, true)
        HostRestart.restartGboard()
        meta
    }.onFailure {
        File(File(context.filesDir, DIR_NAME), "$APK_NAME.part").delete()
    }

    private fun pushToGboardGuest(context: Context, apkPart: File, metaJson: String) {
        val result = PrivilegedFs.pushEngineImport(apkPart, metaJson, timeoutSeconds = 120L)
        Log.i(
            "GboardWeType",
            "engine push ok=${result.isSuccess} out=${result.out.joinToString("|")} " +
                "err=${result.err.joinToString("|")}",
        )
        if (result.rootUnavailable) {
            error(context.getString(R.string.root_required))
        }
        if (!result.isSuccess || result.out.none { it.trim() == "OK" }) {
            error(
                context.getString(
                    R.string.engine_import_write_failed,
                    result.errorSummary(),
                )
            )
        }
    }

    fun clear(context: Context) {
        if (!RootShell.isRootAvailable(force = true)) {
            error(context.getString(R.string.root_required))
        }
        val dir = File(context.filesDir, DIR_NAME)
        dir.listFiles()?.forEach { it.delete() }
        // Gboard sees the flag on its next start, removes its own guest files
        // and skips installing hooks.
        mSP.put(EngineGuest.PREF_IMPORTED, false)
        HostRestart.restartGboard()
        // Remove guest state immediately too; do not leave engine payload or
        // clipboard/dex prefs on disk if Gboard is not started again.
        val cleanup = PrivilegedFs.deleteEngineState(timeoutSeconds = 30L)
        if (cleanup.rootUnavailable) {
            error(context.getString(R.string.root_required))
        }
        if (!cleanup.isSuccess) {
            val reason = cleanup.errorSummary()
            Log.w("GboardWeType", "guest cleanup failed: $reason")
            error(reason)
        }
    }

    /**
     * Re-pushes the already imported APK to Gboard when the guest payload
     * was extracted by an older module version. Gboard itself cannot read the
     * module's private APK, so this runs from the module UI process via root.
     */
    fun ensureGuestPayload(context: Context): GuestPayloadResult {
        if (!RootShell.isRootAvailable()) {
            return GuestPayloadResult.Failed(context.getString(R.string.root_required))
        }
        val apk = apkFile(context)
        val localMetaFile = metaFile(context)
        if (!apk.isFile || !localMetaFile.isFile) {
            return GuestPayloadResult.Failed(context.getString(R.string.engine_guest_local_missing))
        }
        val meta = readMeta(context)
            ?: return GuestPayloadResult.Failed(context.getString(R.string.engine_guest_local_missing))
        val rawMeta = runCatching { JSONObject(localMetaFile.readText()) }.getOrNull()
            ?: return GuestPayloadResult.Failed(context.getString(R.string.engine_guest_local_missing))
        var importId = rawMeta.optString("importId")
        if (importId.isBlank()) {
            importId = System.currentTimeMillis().toString()
            rawMeta.put("importId", importId)
            localMetaFile.writeText(rawMeta.toString())
        }
        val metaJson = rawMeta.toString()
        val expected = EngineGuest.importedMarker(meta.version, meta.sha256, importId)
        val guestMarker = PrivilegedFs.readGuestText(EngineGuest.MARKER_NAME)
        val guestMeta = PrivilegedFs.readGuestText(EngineGuest.META_NAME)
        val guestImportId = guestMeta?.let {
            runCatching { JSONObject(it).optString("importId") }.getOrNull()
        }
        if (guestMarker == expected && guestImportId == importId) {
            return GuestPayloadResult.UpToDate
        }
        val actualSha = runCatching { sha256Of(apk) }.getOrNull()
        if (!actualSha.equals(meta.sha256, ignoreCase = true)) {
            Log.w("GboardWeType", "imported engine APK hash mismatch; re-import required")
            return GuestPayloadResult.Failed(context.getString(R.string.engine_guest_hash_mismatch))
        }
        return runCatching {
            pushToGboardGuest(context, apk, metaJson)
            mSP.put(EngineGuest.PREF_IMPORTED, true)
            HostRestart.restartGboard()
            GuestPayloadResult.Refreshed
        }.getOrElse { error ->
            Log.w("GboardWeType", "guest payload refresh failed", error)
            GuestPayloadResult.Failed(
                error.message?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.engine_import_write_failed, error.javaClass.simpleName)
            )
        }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Reads the unified identity persisted by the Gboard process after migration. */
    fun readGuestIdentity(): String? = PrivilegedFs.readGuestText(EngineGuest.IDENTITY_NAME)

    /** Reads hook/engine health written by the Gboard process. */
    fun readRuntimeStatus(): EngineRuntimeStatus? = runCatching {
        val raw = PrivilegedFs.readGuestText(EngineGuest.STATUS_NAME) ?: return null
        val json = JSONObject(raw)
        val failures = ArrayList<String>()
        json.optJSONArray("hookFailures")?.let { array ->
            for (i in 0 until array.length()) {
                array.optString(i, "").takeIf { it.isNotBlank() }?.let(failures::add)
            }
        }
        EngineRuntimeStatus(
            hookFailures = failures,
            engineError = json.optString("lastError", ""),
            issues = RuntimeDiagnostics.parseIssues(json),
        )
    }.getOrNull()

    /** Pushes a unified identity into the Gboard guest dir (used during UI sync). */
    fun writeGuestIdentity(json: String): Result<Unit> {
        val result = PrivilegedFs.writeGuestText(EngineGuest.IDENTITY_NAME, json)
        if (!result.isSuccess) {
            val message = result.errorSummary()
            Log.w("GboardWeType", "identity write failed: $message")
            return Result.failure(java.io.IOException(message))
        }
        return Result.success(Unit)
    }
}

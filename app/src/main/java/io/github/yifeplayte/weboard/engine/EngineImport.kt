package io.github.yifeplayte.weboard.engine

import android.content.Context
import android.net.Uri
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.utils.EngineBridge
import io.github.yifeplayte.weboard.utils.EngineProtocol
import io.github.yifeplayte.weboard.utils.HostRestart
import io.github.yifeplayte.weboard.utils.SharedPreferences.mSP
import io.github.yifeplayte.weboard.utils.SharedPreferences.put
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class EngineApkMeta(
    val version: String,
    val sha256: String,
    val size: Long,
    val importId: String = "",
)

data class EngineRuntimeStatus(
    val hookFailures: List<String> = emptyList(),
    val engineError: String = "",
    val issues: List<RuntimeIssue> = emptyList(),
)

/**
 * Module-app side of runtime engine import: copies the user-selected official
 * WeType APK into module-private storage and validates it by SHA-256.
 *
 * Gboard's hooked process pulls the APK/metadata from [EnginePayloadProvider]
 * itself, so importing and clearing never need root. Only restarting Gboard
 * goes through [HostRestart].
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
        if (!part.renameTo(apk)) {
            part.copyTo(apk, overwrite = true)
            part.delete()
        }
        File(dir, META_NAME).writeText(metaJson)
        mSP.put(EngineGuest.PREF_IMPORTED, true)
        HostRestart.restartGboard(context)
        meta
    }.onFailure {
        File(File(context.filesDir, DIR_NAME), "$APK_NAME.part").delete()
    }

    fun clear(context: Context) {
        val dir = File(context.filesDir, DIR_NAME)
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
        // Gboard sees the flag on its next start, removes its own guest files
        // and skips installing hooks.
        mSP.put(EngineGuest.PREF_IMPORTED, false)
        clearGuestState(context)
        HostRestart.restartGboard(context)
    }

    private fun clearGuestState(context: Context) {
        runCatching {
            EngineBridge.requestBlocking(
                context,
                EngineProtocol.ACTION_CLEAR_ENGINE,
                timeoutMillis = 1500L,
            )
        }
    }

    /** Reads the unified identity persisted by the Gboard process. */
    fun readGuestIdentity(context: Context): String? {
        val data = EngineBridge.requestBlocking(
            context,
            EngineProtocol.ACTION_GET_IDENTITY,
            timeoutMillis = 1500L,
        ) ?: return null
        return data.optString("identity").trim().takeIf { it.isNotEmpty() }
    }

    /** Reads hook/engine health reported by the Gboard process. */
    fun readRuntimeStatus(context: Context): EngineRuntimeStatus? = runCatching {
        val json = EngineBridge.requestBlocking(
            context,
            EngineProtocol.ACTION_RUNTIME_STATUS,
            timeoutMillis = 1500L,
        ) ?: return null
        if (json.length() == 0) return null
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

    /** Pushes a unified identity into the Gboard guest dir when Gboard is running. */
    fun writeGuestIdentity(context: Context, json: String): Boolean {
        val payload = JSONObject().put("identity", json)
        return EngineBridge.requestBlocking(
            context,
            EngineProtocol.ACTION_SET_IDENTITY,
            payload,
            timeoutMillis = 1500L,
        ) != null
    }
}

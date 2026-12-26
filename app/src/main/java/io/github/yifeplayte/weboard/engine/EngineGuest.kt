package io.github.yifeplayte.weboard.engine

import org.json.JSONObject
import java.io.File

/** Shared names and validation for the Gboard-private guest engine directory. */
object EngineGuest {
    const val DIR_NAME = "wetype_engine_guest"
    const val APK_NAME = "engine-import.apk"
    const val META_NAME = "engine-import.meta.json"
    const val MARKER_NAME = "engine.payload"
    const val IDENTITY_NAME = "identity.json"
    const val STATUS_NAME = "runtime-status.json"
    const val PREF_IMPORTED = "engine_imported"
    /** Bumped whenever the extracted payload layout/libraries change. */
    const val PAYLOAD_VERSION = "wetype-${WeTypeProtocol.VERSION_NAME}-v4"

    fun importedMarker(version: String, sha256: String, importId: String): String =
        "runtime:$version:$sha256:$importId:$PAYLOAD_VERSION"

    /** True when [metaFile] describes a supported, imported WeType APK. */
    fun isImported(metaFile: File): Boolean = runCatching {
        if (!metaFile.isFile) return false
        val json = JSONObject(metaFile.readText())
        EngineSpecs.bySha256(json.getString("sha256")) != null
    }.getOrDefault(false)
}

package com.yifeplayte.gboardwetype.engine

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One critical runtime failure shown in the module status pages. */
data class RuntimeIssue(
    val source: String,
    val message: String,
    val time: Long = 0L,
)

/**
 * Single writer for the Gboard guest `runtime-status.json`.
 *
 * Engine state, hook failures and critical runtime issues are merged into one
 * file so the module UI can show failures that would otherwise only appear in
 * logcat. Writers in the Gboard process are serialized; writes are atomic.
 */
object RuntimeDiagnostics {
    private const val TAG = "GboardWeType"
    private const val MAX_ISSUES = 8
    private const val MAX_MESSAGE_CHARS = 240

    private fun statusFile(baseDir: File): File = File(baseDir, EngineGuest.STATUS_NAME)

    private fun readJson(baseDir: File): JSONObject {
        val file = statusFile(baseDir)
        if (!file.isFile) return JSONObject()
        return runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }
    }

    private fun writeJson(baseDir: File, json: JSONObject) {
        runCatching {
            baseDir.mkdirs()
            val file = statusFile(baseDir)
            val tmp = File(baseDir, EngineGuest.STATUS_NAME + ".tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(json.toString())
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "runtime status write failed", it) }
    }

    @Synchronized
    fun update(
        baseDir: File,
        hookFailures: List<String>? = null,
        engineReady: Boolean? = null,
        lastError: String? = null,
    ) {
        val json = readJson(baseDir)
        if (hookFailures != null) json.put("hookFailures", JSONArray(hookFailures))
        if (engineReady != null) json.put("engineReady", engineReady)
        if (lastError != null) json.put("lastError", lastError)
        writeJson(baseDir, json)
    }

    /** Records the latest failure for [source], replacing an older issue from the same source. */
    @Synchronized
    fun reportIssue(baseDir: File, source: String, message: String, error: Throwable? = null) {
        if (source.isBlank()) return
        val detail = buildString {
            append(message)
            if (error != null) {
                append(": ")
                append(error.javaClass.simpleName)
                error.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
            }
        }.trim().take(MAX_MESSAGE_CHARS)
        if (detail.isBlank()) return
        val json = readJson(baseDir)
        val issues = parseIssues(json).filterNot { it.source == source }.toMutableList()
        issues.add(RuntimeIssue(source, detail, System.currentTimeMillis()))
        while (issues.size > MAX_ISSUES) issues.removeAt(0)
        json.put("issues", issuesToJson(issues))
        writeJson(baseDir, json)
    }

    /** Removes a previously reported issue after the path recovers. */
    @Synchronized
    fun clearIssue(baseDir: File, source: String) {
        val json = readJson(baseDir)
        val issues = parseIssues(json)
        if (issues.none { it.source == source }) return
        json.put("issues", issuesToJson(issues.filterNot { it.source == source }))
        writeJson(baseDir, json)
    }

    @Synchronized
    fun readIssues(baseDir: File): List<RuntimeIssue> = parseIssues(readJson(baseDir))

    @Synchronized
    fun issuesJson(baseDir: File): JSONArray = issuesToJson(parseIssues(readJson(baseDir)))

    fun parseIssues(json: JSONObject): List<RuntimeIssue> {
        val array = json.optJSONArray("issues") ?: return emptyList()
        val issues = ArrayList<RuntimeIssue>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val source = item.optString("source", "").trim()
            val message = item.optString("message", "").trim()
            if (source.isNotEmpty() && message.isNotEmpty()) {
                issues.add(RuntimeIssue(source, message, item.optLong("time", 0L)))
            }
        }
        return issues
    }

    private fun issuesToJson(issues: List<RuntimeIssue>): JSONArray =
        JSONArray().apply {
            issues.forEach { issue ->
                put(
                    JSONObject()
                        .put("source", issue.source)
                        .put("message", issue.message)
                        .put("time", issue.time)
                )
            }
        }
}

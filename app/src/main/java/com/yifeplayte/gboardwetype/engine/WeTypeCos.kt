package com.yifeplayte.gboardwetype.engine

import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Performs the engine's COS transfers in-process.
 *
 * WeType's engine hands the host a **pre-signed** URL plus the local file path
 * (`ClientCosAPIParam{url, file_path, key, bucket_name}`); the official client
 * just does an HTTPS PUT/GET with it (`com.tencent.wetype.plugin.hld.cos.b`).
 * On Android there is no external transfer process, so this does the same and
 * reports the result back through `onClientCosAPI`'s completion callback.
 */
object WeTypeCos {
    private const val TAG = "GboardWeType"
    private const val CONNECT_TIMEOUT = 15_000
    private const val READ_TIMEOUT = 60_000
    private const val ISSUE_THROTTLE_MS = 30_000L

    @Volatile
    private var daemon: EngineDaemon? = null
    @Volatile
    private var executor: ExecutorService? = null
    @Volatile
    private var lastFailureReportAt = 0L

    private fun createExecutor(): ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "GboardWeTypeCos").apply { isDaemon = true }
        }

    @Synchronized
    fun bind(engine: EngineDaemon) {
        daemon = engine
        if (executor == null || executor!!.isShutdown) executor = createExecutor()
    }

    @Synchronized
    fun unbind() {
        daemon = null
        executor?.shutdownNow()
        executor = null
    }

    /** Called from native (NativeEngine.cosTransfer) when the engine needs a transfer. */
    @JvmStatic
    fun transfer(url: String, path: String, upload: Boolean, job: Int) {
        val target: EngineDaemon
        val ex: ExecutorService
        synchronized(this) {
            target = daemon ?: return
            ex = executor ?: return
        }
        runCatching {
            ex.execute { run(target, url, path, upload, job) }
        }.onFailure {
            if (it !is RejectedExecutionException) {
                Log.w(TAG, "cos job=$job enqueue failed", it)
                reportFailure(target, "cos job=$job enqueue failed", it)
            }
        }
    }

    private fun reportFailure(daemon: EngineDaemon, message: String, error: Throwable? = null) {
        val now = System.currentTimeMillis()
        if (now - lastFailureReportAt < ISSUE_THROTTLE_MS) return
        lastFailureReportAt = now
        runCatching { daemon.reportRuntimeIssue("cos", message, error) }
    }

    private fun run(
        daemon: EngineDaemon,
        url: String,
        path: String,
        upload: Boolean,
        job: Int,
    ) {
        var code = -1
        try {
            val file = File(path)
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = READ_TIMEOUT
            conn.useCaches = false
            if (upload) {
                conn.requestMethod = "PUT"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.setFixedLengthStreamingMode(file.length())
                file.inputStream().use { input ->
                    conn.outputStream.use { output -> input.copyTo(output, 1 shl 16) }
                }
                code = if (conn.responseCode in 200..299) 0 else -2
            } else {
                conn.requestMethod = "GET"
                val rc = conn.responseCode
                if (rc in 200..299) {
                    file.parentFile?.mkdirs()
                    conn.inputStream.use { input ->
                        file.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
                    }
                    code = 0
                } else {
                    code = -2
                }
            }
            Log.i(TAG, "cos ${if (upload) "upload" else "download"} job=$job code=$code")
        } catch (t: Throwable) {
            Log.w(TAG, "cos ${if (upload) "upload" else "download"} job=$job failed", t)
            code = -1
        }
        val kind = if (upload) "upload" else "download"
        if (code == 0) {
            lastFailureReportAt = 0L
            runCatching { daemon.clearRuntimeIssue("cos") }
        } else {
            reportFailure(daemon, "cos $kind job=$job failed code=$code")
        }
        runCatching { daemon.cosCompleted(job, code) }
    }
}

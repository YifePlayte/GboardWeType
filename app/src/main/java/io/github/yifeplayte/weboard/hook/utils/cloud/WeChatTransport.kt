package io.github.yifeplayte.weboard.hook.utils.cloud

import io.github.yifeplayte.weboard.R
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** HTTP transport for WeType cloud API calls (plain POST, bounded timeouts). */
internal object WeChatTransport {
    private const val HOST = "https://wetype.weixin.qq.com"
    private const val TIMEOUT_MILLIS = 5000

    data class RawResponse(val body: ByteArray, val compression: Int)

    fun post(
        path: String,
        body: ByteArray,
        headers: Map<String, String>,
        errorText: (Int) -> String,
    ): ByteArray = postRaw(path, body, headers, errorText).body

    fun postRaw(
        path: String,
        body: ByteArray,
        headers: Map<String, String>,
        errorText: (Int) -> String,
    ): RawResponse {
        val connection = (URL(HOST + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT_MILLIS
            readTimeout = TIMEOUT_MILLIS
            doOutput = true
            useCaches = false
            headers.forEach { (name, value) -> setRequestProperty(name, value) }
        }
        try {
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            if (code !in 200..299) throw IOException(errorText(code))
            val bytes = connection.inputStream.use { it.readBytes() }
            val compression = connection.getHeaderField("Kb-CompressionType")
                ?.trim()?.toIntOrNull() ?: 0
            return RawResponse(bytes, compression)
        } finally {
            connection.disconnect()
        }
    }
}

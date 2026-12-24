package com.yifeplayte.gboardwetype.hook.utils.cloud

import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * Clipboard media transfer orchestration (network/COS/retry/encryption),
 * independent of ClipboardSync state, MediaStore persistence and UI apply.
 */
internal object ClipboardTransfer {
    private const val TAG = "GboardWeType"
    private const val MEDIA_RETRY_ATTEMPTS = 2
    private const val MEDIA_RETRY_DELAY_MS = 500L

    data class DecodedImage(
        val bytes: ByteArray,
        val kind: ClipboardMedia.ImageKind,
        val md5: String,
    )

    private fun checkActive(isActive: () -> Boolean) {
        if (!isActive() || Thread.currentThread().isInterrupted) {
            throw CancellationException("clipboard media task cancelled")
        }
    }

    private fun <T> retry(isActive: () -> Boolean, block: () -> T): T =
        ClipboardMedia.retryNetwork(
            attempts = MEDIA_RETRY_ATTEMPTS,
            delayMs = MEDIA_RETRY_DELAY_MS,
            isCancelled = { !isActive() || Thread.currentThread().isInterrupted },
            onRetry = { error, attempt ->
                Log.w(
                    TAG,
                    "clipboard sync media retry $attempt/$MEDIA_RETRY_ATTEMPTS: ${error.message}",
                )
            },
            block = block,
        )

    fun sendImage(
        identity: String,
        deviceName: String,
        groupId: Long,
        bytes: ByteArray,
        extension: String,
        isActive: () -> Boolean,
    ): Long {
        val encrypted = ClipboardMedia.encryptImage(bytes)
        val upload = retry(isActive) {
            val upload = WeChatPairing.requestClipboardUpload(identity, deviceName, extension)
            if (upload.fileSizeLimitKB > 0L &&
                bytes.size.toLong() > upload.fileSizeLimitKB * 1024L
            ) {
                throw IllegalArgumentException(
                    "clipboard image exceeds ${upload.fileSizeLimitKB}KB"
                )
            }
            ClipboardMedia.put(upload.uploadUrl, encrypted.data) { !isActive() }
            upload
        }
        checkActive(isActive)
        val payload = JSONObject()
            .put("version", 1)
            .put("path", upload.downloadUrl)
            .put("md5", encrypted.md5)
            .put("key", encrypted.keyBase64)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return WeChatPairing.sendClipboardMessage(
            identityJson = identity,
            deviceName = deviceName,
            groupId = groupId,
            type = WeChatPairing.CLIPBOARD_TYPE_IMAGE_COS,
            binaryData = payload,
        )
    }

    fun sendText(
        identity: String,
        deviceName: String,
        groupId: Long,
        text: String,
    ): Long = WeChatPairing.sendClipboardText(identity, deviceName, groupId, text)

    fun sendTextCos(
        identity: String,
        deviceName: String,
        groupId: Long,
        bytes: ByteArray,
        isActive: () -> Boolean,
    ): Long {
        val upload = retry(isActive) {
            val upload = WeChatPairing.requestClipboardUpload(identity, deviceName, "txt")
            if (upload.fileSizeLimitKB > 0L &&
                bytes.size.toLong() > upload.fileSizeLimitKB * 1024L
            ) {
                throw IllegalArgumentException(
                    "clipboard text exceeds ${upload.fileSizeLimitKB}KB"
                )
            }
            ClipboardMedia.put(upload.uploadUrl, bytes) { !isActive() }
            upload
        }
        checkActive(isActive)
        return WeChatPairing.sendClipboardMessage(
            identityJson = identity,
            deviceName = deviceName,
            groupId = groupId,
            type = WeChatPairing.CLIPBOARD_TYPE_TEXT_COS,
            binaryData = upload.downloadUrl.toByteArray(Charsets.UTF_8),
        )
    }

    fun fetchText(url: String, isActive: () -> Boolean): String {
        val bytes = retry(isActive) {
            ClipboardMedia.get(url, ClipboardMedia.MAX_TEXT_BYTES) { !isActive() }
        }
        val text = String(bytes, Charsets.UTF_8)
        if (text.isEmpty() || text.contains('\u0000')) {
            throw IllegalArgumentException("invalid text")
        }
        return text
    }

    fun fetchImage(payloadText: String, isActive: () -> Boolean): DecodedImage {
        val payload = parseImagePayload(payloadText)
            ?: throw IllegalArgumentException("invalid image payload")
        val downloaded = retry(isActive) {
            ClipboardMedia.get(payload.path, ClipboardMedia.MAX_IMAGE_BYTES) { !isActive() }
        }
        val decoded = ClipboardMedia.decryptImage(downloaded, payload.key)
        val md5 = ClipboardMedia.md5Hex(decoded)
        if (payload.md5.isNotBlank() && !payload.md5.equals(md5, ignoreCase = true)) {
            throw IOException("image md5 mismatch")
        }
        val kind = ClipboardMedia.sniffImage(decoded)
            ?: throw IllegalArgumentException("unsupported image type")
        checkActive(isActive)
        return DecodedImage(decoded, kind, md5)
    }

    private data class ImagePayload(val path: String, val md5: String, val key: String)

    private fun parseImagePayload(payload: String): ImagePayload? {
        if (payload.startsWith("{")) {
            val json = JSONObject(payload)
            val path = json.optString("path", "").trim()
            if (path.isEmpty()) return null
            return ImagePayload(
                path = path,
                md5 = json.optString("md5", ""),
                key = json.optString("key", ""),
            )
        }
        if (payload.startsWith("http://") || payload.startsWith("https://")) {
            return ImagePayload(payload, "", "")
        }
        return null
    }
}

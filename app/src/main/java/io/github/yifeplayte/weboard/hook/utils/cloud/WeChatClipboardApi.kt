package io.github.yifeplayte.weboard.hook.utils.cloud

import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.ApiException
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.ClipUpload
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.ClipboardMessage
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.ClipboardState
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.PushClipboard
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.PushGroupFuncSwitch
import java.io.IOException
import org.json.JSONObject

/** Clipboard 4814 API operations and push payload parsing. */
internal object WeChatClipboardApi {
    /**
     * Polls the group's latest clipboard message with `GetGroupInfo` (4814/34)
     * using filter=clipboard (2) and the local clipboard version. The server
     * returns the newest `GroupInfo.clipboardMsg` (field 3) only when it is
     * newer than [currentVersion].
     */
    fun fetchClipboardState(
        identityJson: String,
        deviceName: String,
        currentVersion: Long,
    ): ClipboardState {
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.encodeClipboardStateRequest(identity.uin, currentVersion)
        val response = WeChatPairing.api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 34,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val responseFields = WeChatCodec.fields(response)
        val groupBytes = WeChatCodec.one(responseFields, 1)
            ?: return ClipboardState(0L, 0L)
        val group = WeChatCodec.fields(groupBytes)
        val members = group[2].orEmpty().mapNotNull { raw ->
            WeChatCodec.longField(WeChatCodec.fields(raw), 1)?.takeIf { it != 0L }
        }.toSet()
        return ClipboardState(
            groupId = WeChatCodec.longField(group, 1) ?: 0L,
            funcSwitch = WeChatCodec.longField(group, 5) ?: 0L,
            message = WeChatCodec.one(group, 3)?.let(::parseClipboardMessage),
            members = members,
        )
    }

    /**
     * Sends a text clipboard message to the device group with `SendClipboardMsg`
     * (4814/36). Returns the new server-side clipboard version.
     */
    fun sendClipboardText(
        identityJson: String,
        deviceName: String,
        groupId: Long,
        text: String,
    ): Long = sendClipboardMessage(
        identityJson = identityJson,
        deviceName = deviceName,
        groupId = groupId,
        type = WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI,
        binaryData = text.toByteArray(Charsets.UTF_8),
    )

    /** Sends a `ClipboardMsg` of any supported type (text/image/COS payload). */
    fun sendClipboardMessage(
        identityJson: String,
        deviceName: String,
        groupId: Long,
        type: Int,
        binaryData: ByteArray,
        traceId: String = WeChatCodec.randomHex(8),
    ): Long {
        require(groupId != 0L) { WeChatPairing.text(R.string.wechat_error_empty_group, "Device group is empty") }
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.encodeSendClipboardMessageRequest(
            uin = identity.uin,
            groupId = groupId,
            type = type,
            binaryData = binaryData,
            traceId = traceId,
        )
        val response = WeChatPairing.api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 36,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        val err = WeChatCodec.intField(fields, 1)
        if (err != 0) throw ApiException(err, WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_clipboard_send, "Failed to send clipboard")))
        return WeChatCodec.longField(fields, 2)
    }

    /**
     * Requests a short-lived COS upload target for clipboard data with
     * `GetImeUploadCosReq` (4814/60). Clipboard uploads use uploadBiz
     * `BizUserClipboardData (6)`, method 3, and a custom path extension.
     */
    fun requestClipboardUpload(
        identityJson: String,
        deviceName: String,
        extension: String,
    ): ClipUpload {
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val ext = extension.trim().trimStart('.').takeIf { it.isNotEmpty() } ?: "bin"
        val extString = JSONObject()
            .put("log_fully_custom_path", "${System.currentTimeMillis()}.$ext")
            .toString()
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, WeChatPairing.CLIPBOARD_UPLOAD_BIZ),
            WeChatCodec.blob(2, extString.toByteArray(Charsets.UTF_8)),
            WeChatCodec.number(3, WeChatPairing.CLIPBOARD_UPLOAD_METHOD),
        )
        val response = WeChatPairing.api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 60,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        val upload = ClipUpload(
            bucket = WeChatCodec.stringField(fields, 1),
            key = WeChatCodec.stringField(fields, 2),
            region = WeChatCodec.stringField(fields, 3),
            downloadUrl = WeChatCodec.stringField(fields, 4),
            uploadUrl = WeChatCodec.stringField(fields, 5),
            fileSizeLimitKB = WeChatCodec.longField(fields, 6),
        )
        if (upload.uploadUrl.isBlank() || upload.downloadUrl.isBlank()) {
            throw IOException(
                WeChatPairing.text(R.string.wechat_error_cos_upload, "Failed to get clipboard upload URL")
            )
        }
        return upload
    }

    private fun parseClipboardMessage(bytes: ByteArray): ClipboardMessage {
        val fields = WeChatCodec.fields(bytes)
        return ClipboardMessage(
            version = WeChatCodec.longField(fields, 1) ?: 0L,
            type = WeChatCodec.intField(fields, 2),
            data = WeChatCodec.stringField(fields, 3),
            binaryData = WeChatCodec.one(fields, 6) ?: ByteArray(0),
            extraInfo = WeChatCodec.one(fields, 8) ?: ByteArray(0),
            fromUin = WeChatCodec.longField(fields, 7) ?: 0L,
            expireAt = WeChatCodec.longField(fields, 4) ?: 0L,
            expiration = WeChatCodec.longField(fields, 5) ?: 0L,
            traceId = WeChatCodec.stringField(fields, 9),
        )
    }

    /** Parses the `PushClipboardMsg` payload (eventType 4): field 1 group, field 2 ClipboardMsg. */
    fun parsePushClipboard(bytes: ByteArray): PushClipboard? = runCatching {
        val fields = WeChatCodec.fields(bytes)
        val message = WeChatCodec.one(fields, 2)?.let(::parseClipboardMessage) ?: return@runCatching null
        PushClipboard(groupId = WeChatCodec.longField(fields, 1) ?: 0L, message = message)
    }.getOrNull()

    /** Parses the `PushGroupFuncSwitch` payload (eventType 9). */
    fun parsePushGroupFuncSwitch(bytes: ByteArray): PushGroupFuncSwitch? = runCatching {
        val fields = WeChatCodec.fields(bytes)
        val groupId = WeChatCodec.longField(fields, 1)
        if (groupId <= 0L) return@runCatching null
        PushGroupFuncSwitch(
            groupId = groupId,
            funcSwitch = WeChatCodec.longField(fields, 2),
        )
    }.getOrNull()

}

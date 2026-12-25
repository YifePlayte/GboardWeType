package io.github.yifeplayte.weboard.hook.utils.cloud

import org.json.JSONObject

/** Parsed WeType identity ready for API requests (shared key + clock offset). */
internal class WeChatIdentity(
    val uin: Long,
    val sharedKey: ByteArray,
    val deviceInfo: String,
    private val offset: Long,
) {
    fun stamp(): Long = System.currentTimeMillis() + offset
}

internal fun buildWeChatDeviceInfo(deviceName: String): String =
    "UniClipboard;research;standalone;$deviceName;sdk 34;PHONE"

internal fun parseWeChatIdentity(
    identityJson: String,
    deviceName: String,
    timestampOffset: Long,
    missingUin: String,
    missingKey: String,
): WeChatIdentity {
    val json = JSONObject(identityJson)
    val uin = json.optLong("uin")
    require(uin != 0L) { missingUin }
    val privatePem = json.optString("private_pem")
    val serverKey = json.optString("server_key")
    require(privatePem.isNotBlank() && serverKey.isNotBlank()) { missingKey }
    return WeChatIdentity(
        uin = uin,
        sharedKey = Secp128r1.deriveSharedKey(privatePem, serverKey),
        deviceInfo = buildWeChatDeviceInfo(deviceName),
        offset = timestampOffset,
    )
}

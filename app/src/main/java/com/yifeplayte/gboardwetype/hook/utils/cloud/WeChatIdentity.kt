package com.yifeplayte.gboardwetype.hook.utils.cloud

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

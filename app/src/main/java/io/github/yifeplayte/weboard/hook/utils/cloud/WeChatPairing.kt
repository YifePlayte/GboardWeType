package io.github.yifeplayte.weboard.hook.utils.cloud

import io.github.yifeplayte.weboard.App
import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.engine.WeTypeProtocol
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Creates a new WeChat IME device identity and joins it to an official client
 * with a six-digit pairing code.
 *
 * The protocol mirrors the open-source wx-ime-sdk (Apache-2.0): `/timestamp`,
 * `/oauth_pubkey_v2`, `/gen_uin_v2`, then `4814/31` (bind) with `4814/38`
 * polling. It never touches an existing identity.
 */
object WeChatPairing {
    const val PREF_KEY = "wechat_identity"
    const val PROTOCOL = WeTypeProtocol.PROTOCOL

    /**
     * UI-process strings come from module resources; the Gboard hook process
     * has no Application context and falls back to the English literals.
     */
    internal fun text(resId: Int, fallback: String, vararg args: Any): String {
        val localized = runCatching {
            val context = App.appContext
            if (args.isEmpty()) context.getString(resId) else context.getString(resId, *args)
        }.getOrNull()
        if (localized != null) return localized
        return if (args.isEmpty()) fallback else String.format(Locale.ROOT, fallback, *args)
    }

    data class Result(val identityJson: String, val uin: Long, val peerName: String)

    /** Device-sync command failed with a server business error code. */
    class ApiException(val code: Int, message: String) : IOException(message)

    /** A device bound to the group. `name` is the name (remark) shown to the user. */
    data class Device(
        val uin: Long,
        val name: String,
        val platform: Int,
        val bindTime: Long,
        val clientVersion: String = "",
        val supportFileTransfer: Boolean = false,
        val originName: String = "",
    )

    /** Server-side device group used for dictionary / hot-word sync. */
    data class GroupInfo(
        val groupId: Long,
        val funcSwitch: Long,
        val hotWordVersion: Long,
        val devices: List<Device> = emptyList(),
        val remarkName: String = "",
    )

    enum class UserWordSource { MANUAL, AUTO }

    /** Six-digit code another device can enter to join this group. */
    data class MatchCode(val code: String, val expireAt: Long, val expiration: Long)

    /** State of a generated code: 0 = free, 1 = a device is binding, 2 = invalid. */
    data class MatchCodeStatus(
        val status: Int,
        val bindId: String,
        val peerName: String,
        val showReconfirm: Boolean,
    )

    /** One entry of the personal dictionary (server side). */
    data class UserWord(
        val word: String,
        val freq: Int,
        val firstAddTs: Long,
        val source: UserWordSource = UserWordSource.MANUAL,
    )

    data class UserWords(val words: List<UserWord>, val capacity: Int)

    /** One cross-device clipboard message (4814/34 clipboardMsg or 4814/36). */
    /**
     * `ClipboardMsg` from field 3 of `GetGroupInfo` / `SendClipboardMsg` or
     * field 2 of `PushClipboardMsg`.
     *
     * [extraInfo] (field 8) is parsed for protocol completeness but currently
     * ignored; official 4.0.2 image messages use [CLIPBOARD_TYPE_IMAGE_COS].
     * Legacy [CLIPBOARD_TYPE_IMAGE_ORI] (type 5) is intentionally ignored by
     * the sync layer because its payload format is not supported.
     */
    data class ClipboardMessage(
        val version: Long,
        val type: Int,
        val data: String,
        val binaryData: ByteArray,
        val extraInfo: ByteArray = ByteArray(0),
        val fromUin: Long,
        val expireAt: Long,
        val expiration: Long,
        val traceId: String,
    )

    /** `GetImeUploadCosReq` (4814/60) result for clipboard text/image uploads. */
    data class ClipUpload(
        val bucket: String,
        val key: String,
        val region: String,
        val downloadUrl: String,
        val uploadUrl: String,
        val fileSizeLimitKB: Long,
    )

    const val CLIPBOARD_TYPE_TEXT_ORI = 1
    const val CLIPBOARD_TYPE_TEXT_COS = 2
    const val CLIPBOARD_TYPE_IMAGE_ORI = 5
    const val CLIPBOARD_TYPE_IMAGE_COS = 6
    internal const val CLIPBOARD_UPLOAD_BIZ = 6L
    internal const val CLIPBOARD_UPLOAD_METHOD = 3L

    data class ClipboardState(
        val groupId: Long,
        val funcSwitch: Long,
        val message: ClipboardMessage? = null,
        val members: Set<Long> = emptySet(),
    )

    /** Server push `PushClipboardMsg`: group id + newest clipboard message. */
    data class PushClipboard(
        val groupId: Long,
        val message: ClipboardMessage,
    )

    /** Server push `PushGroupFuncSwitch`: group id + updated func switch. */
    data class PushGroupFuncSwitch(
        val groupId: Long,
        val funcSwitch: Long,
    )

    /** `GetGroupInfo.FunctionSwitch` bit values (group-level feature switches). */
    const val FUNCTION_SWITCH_CLIPBOARD = 1L
    const val FUNCTION_SWITCH_USER_HOT_WORDS = 2L
    const val FUNCTION_SWITCH_USER_DICT = 4L
    const val FUNCTION_SWITCH_VOICE_RECAP = 8L

    const val DEFAULT_USER_WORD_CAPACITY = 700

    fun fetchGroupInfo(identityJson: String, deviceName: String): GroupInfo =
        WeChatGroupApi.fetchGroupInfo(identityJson, deviceName)

    fun fetchClipboardState(
        identityJson: String,
        deviceName: String,
        currentVersion: Long,
    ): ClipboardState = WeChatClipboardApi.fetchClipboardState(identityJson, deviceName, currentVersion)

    fun sendClipboardText(
        identityJson: String,
        deviceName: String,
        groupId: Long,
        text: String,
    ): Long = WeChatClipboardApi.sendClipboardText(identityJson, deviceName, groupId, text)

    fun sendClipboardMessage(
        identityJson: String,
        deviceName: String,
        groupId: Long,
        type: Int,
        binaryData: ByteArray,
        traceId: String = WeChatCodec.randomHex(8),
    ): Long = WeChatClipboardApi.sendClipboardMessage(
        identityJson, deviceName, groupId, type, binaryData, traceId,
    )

    fun requestClipboardUpload(
        identityJson: String,
        deviceName: String,
        extension: String,
    ): ClipUpload = WeChatClipboardApi.requestClipboardUpload(identityJson, deviceName, extension)

    fun parsePushClipboard(bytes: ByteArray): PushClipboard? =
        WeChatClipboardApi.parsePushClipboard(bytes)

    fun parsePushGroupFuncSwitch(bytes: ByteArray): PushGroupFuncSwitch? =
        WeChatClipboardApi.parsePushGroupFuncSwitch(bytes)

    fun setGroupFuncSwitch(
        identityJson: String,
        deviceName: String,
        groupId: Long,
        funcSwitch: Long,
    ) = WeChatGroupApi.setGroupFuncSwitch(identityJson, deviceName, groupId, funcSwitch)

    fun updateDeviceRemarkName(
        identityJson: String,
        deviceName: String,
        targetUin: Long,
        remarkName: String,
    ) = WeChatGroupApi.updateDeviceRemarkName(identityJson, deviceName, targetUin, remarkName)

    fun unbindDevice(identityJson: String, deviceName: String, targetUin: Long) =
        WeChatGroupApi.unbindDevice(identityJson, deviceName, targetUin)

    fun createMatchCode(identityJson: String, deviceName: String): MatchCode =
        WeChatGroupApi.createMatchCode(identityJson, deviceName)

    fun matchCodeStatus(identityJson: String, deviceName: String, selfCode: String): MatchCodeStatus =
        WeChatGroupApi.matchCodeStatus(identityJson, deviceName, selfCode)

    fun realBind(identityJson: String, deviceName: String, bindId: String): Long =
        WeChatGroupApi.realBind(identityJson, deviceName, bindId)

    fun releaseMatchCode(identityJson: String, deviceName: String, selfCode: String, bindId: String) =
        WeChatGroupApi.releaseMatchCode(identityJson, deviceName, selfCode, bindId)

    fun fetchUserWords(identityJson: String, deviceName: String): UserWords =
        WeChatDictionaryApi.fetchUserWords(identityJson, deviceName)

    fun addUserWord(identityJson: String, deviceName: String, word: String) =
        WeChatDictionaryApi.addUserWord(identityJson, deviceName, word)

    fun deleteUserWord(identityJson: String, deviceName: String, word: String) =
        WeChatDictionaryApi.deleteUserWord(identityJson, deviceName, word)

    fun updateUserWord(identityJson: String, deviceName: String, oldWord: String, newWord: String) =
        WeChatDictionaryApi.updateUserWord(identityJson, deviceName, oldWord, newWord)

    /** Joins a device group using a six-digit code (identity registration/pairing in [WeChatIdentityManager]). */
    fun pair(code: String, deviceName: String, existingIdentity: String? = null): Result =
        WeChatIdentityManager.pair(code, deviceName, existingIdentity)

    /** Upgrades a legacy identity to the unified 4.0.2 identity. */
    fun ensureUnifiedIdentity(identityJson: String, deviceName: String): String =
        WeChatIdentityManager.ensureUnifiedIdentity(identityJson, deviceName)

    internal fun identity(identityJson: String, deviceName: String): WeChatIdentity =
        parseWeChatIdentity(
            identityJson = identityJson,
            deviceName = deviceName,
            timestampOffset = syncTimestamp(),
            missingUin = text(R.string.wechat_error_missing_uin, "Identity is missing UIN"),
            missingKey = text(R.string.wechat_error_missing_key, "Identity is missing keys"),
        )

    /** Human-readable message for the server's device-sync error codes. */
    internal fun mapError(code: Int, prefix: String): String {
        val reason = when (code) {
            10001 -> text(R.string.wechat_error_match_code_expired, "Match code expired")
            10002, 10011 -> text(
                R.string.wechat_error_match_code_in_use,
                "Match code is in use",
            )
            10003 -> text(R.string.wechat_error_match_code_wrong, "Wrong match code")
            10006 -> text(R.string.wechat_error_peer_rejected, "Rejected by the other device")
            10007 -> text(
                R.string.wechat_error_peer_linked,
                "The other device is already linked",
            )
            10008 -> text(R.string.wechat_error_device_limit, "Device limit reached")
            10010 -> text(R.string.wechat_error_confirm_timeout, "Confirmation timed out")
            10012 -> text(R.string.wechat_error_version_conflict, "Version conflict")
            10013, 10020 -> text(R.string.wechat_error_not_in_group, "Not in device group")
            10015 -> text(R.string.wechat_error_function_disabled, "Feature is disabled")
            else -> text(R.string.wechat_error_code, "err %1\$d", code)
        }
        return text(R.string.wechat_error_with_reason, "%1\$s: %2\$s", prefix, reason)
    }

    @Volatile
    private var cachedTimestampOffset: Long = 0L
    @Volatile
    private var cachedTimestampAt: Long = 0L
    @Volatile
    private var cachedTimestampValid: Boolean = false

    internal fun syncTimestamp(): Long {
        val now = System.currentTimeMillis()
        if (cachedTimestampValid && now - cachedTimestampAt in 0..300_000L) {
            return cachedTimestampOffset
        }
        val body = ByteArray(0)
        val response = WeChatTransport.post(
            "/timestamp",
            body,
            WeChatCodec.baseHeaders(body, now, 0),
            errorText = { text(R.string.wechat_error_http, "WeType HTTP %1\$d", it) },
        )
        val server = WeChatCodec.fields(response)[1]?.firstOrNull()?.let(WeChatCodec::varintValue) ?: return 0L
        val offset = server - now
        cachedTimestampOffset = offset
        cachedTimestampAt = now
        cachedTimestampValid = true
        return offset
    }

    internal fun api(
        uin: Long,
        key: ByteArray,
        subCommand: Int,
        body: ByteArray,
        deviceInfo: String,
        stamp: Long,
        task: Int,
        serviceCommand: Int = 4814,
    ): ByteArray {
        val envelope = WeChatCodec.encodeApiEnvelope(uin, subCommand, body, deviceInfo, stamp)
        val encrypted = WeChatCodec.aes(envelope, key, encrypt = true)
        val raw = WeChatTransport.postRaw(
            "/api_v2",
            encrypted,
            WeChatCodec.apiHeaders(encrypted, uin, subCommand, key, stamp, task, serviceCommand),
            errorText = { text(R.string.wechat_error_http, "WeType HTTP %1\$d", it) },
        )
        val base = WeChatCodec.fields(WeChatCodec.decodeResponse(raw, key))
        return WeChatCodec.one(base, 6) ?: run {
            // The envelope carries no business body on failure; surface what the
            // server did send so the cause is visible in the UI.
            val detail = base.entries
                .sortedBy { it.key }
                .joinToString(", ") { (field, values) ->
                    val value = values.firstOrNull()?.let { bytes ->
                        val number = WeChatCodec.varintValue(bytes)
                        if (number != 0L && bytes.size <= 10) number.toString()
                        else bytes.toString(Charsets.UTF_8).takeIf { text ->
                            text.isNotEmpty() && text.all { it.code in 32..126 }
                        } ?: bytes.size.toString() + "B"
                    }.orEmpty()
                    "$field=$value"
                }
            throw IOException(
                text(
                    R.string.wechat_error_response_missing_body,
                    "WeType response has no body (cmd 4814/%1\$d, %2\$s)",
                    subCommand,
                    detail,
                )
            )
        }
    }

}

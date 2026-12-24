package com.yifeplayte.gboardwetype.hook.utils.cloud

import com.yifeplayte.gboardwetype.App
import com.yifeplayte.gboardwetype.R
import com.yifeplayte.gboardwetype.engine.WeTypeProtocol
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
    private const val POLL_INTERVAL_MILLIS = 1500L
    private const val POLL_ATTEMPTS = 40

    /**
     * UI-process strings come from module resources; the Gboard hook process
     * has no Application context and falls back to the English literals.
     */
    private fun text(resId: Int, fallback: String, vararg args: Any): String {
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
    private const val CLIPBOARD_UPLOAD_BIZ = 6L
    private const val CLIPBOARD_UPLOAD_METHOD = 3L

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

    /**
     * `GetGroupInfo` (cmd 4814 sub 34) with the stored identity. The group id,
     * func switch and hot-word version are exactly what the WeType engine's
     * `SessionConfig.GroupSyncInfo` needs, so this is what turns cross-device
     * dictionary/common-phrase sync on.
     */
    fun fetchGroupInfo(identityJson: String, deviceName: String): GroupInfo {
        val json = JSONObject(identityJson)
        val uin = json.optLong("uin")
        require(uin != 0L) { text(R.string.wechat_error_missing_uin, "Identity is missing UIN") }
        val privatePem = json.optString("private_pem")
        val serverKey = json.optString("server_key")
        require(privatePem.isNotBlank() && serverKey.isNotBlank()) {
            text(R.string.wechat_error_missing_key, "Identity is missing keys")
        }
        val sharedKey = Secp128r1.deriveSharedKey(privatePem, serverKey)
        val deviceInfo = buildDeviceInfo(deviceName)
        val offset = syncTimestamp()
        val stamp = System.currentTimeMillis() + offset

        val request = WeChatCodec.encodeGetGroupInfoRequest(uin)
        val response = api(
            uin = uin,
            key = sharedKey,
            subCommand = 34,
            body = request,
            deviceInfo = deviceInfo,
            stamp = stamp,
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        // The official client never checks GetGroupInfoRsp.err_code: it parses
        // `group` and treats a missing group / groupId == 0 as "not in a group"
        // (jadx group/c.java onTaskEnd -> j4(empty GroupInfo)). The server
        // currently returns err_code=10020 with no group after this device is
        // removed from its group, which must take the same not-in-group path
        // instead of surfacing as a load failure.
        val remarkName = WeChatCodec.stringField(fields, 3)
        val groupBytes = WeChatCodec.one(fields, 1)
            ?: return GroupInfo(0, 0, 0, emptyList(), remarkName)
        val group = WeChatCodec.fields(groupBytes)
        val groupId = WeChatCodec.longField(group, 1) ?: 0L
        if (groupId == 0L) return GroupInfo(0, 0, 0, emptyList(), remarkName)
        val hotWords = WeChatCodec.one(group, 4)?.let { WeChatCodec.fields(it) }
        val devices = group[2].orEmpty().mapNotNull { bytes ->
            val bound = WeChatCodec.fields(bytes)
            val deviceUin = WeChatCodec.longField(bound, 1)
            val info = WeChatCodec.one(bound, 2)?.let { WeChatCodec.fields(it) } ?: return@mapNotNull null
            Device(
                uin = deviceUin,
                name = WeChatCodec.stringField(info, 1),
                platform = WeChatCodec.intField(info, 2),
                bindTime = WeChatCodec.longField(info, 3),
                clientVersion = WeChatCodec.stringField(info, 4),
                supportFileTransfer = WeChatCodec.intField(info, 5) != 0,
                originName = WeChatCodec.stringField(info, 6),
            )
        }
        return GroupInfo(
            groupId = groupId,
            funcSwitch = WeChatCodec.longField(group, 5) ?: 0L,
            hotWordVersion = hotWords?.let { WeChatCodec.longField(it, 1) } ?: 0L,
            devices = devices,
            remarkName = remarkName,
        )
    }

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
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.encodeClipboardStateRequest(identity.uin, currentVersion)
        val response = api(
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
        type = CLIPBOARD_TYPE_TEXT_ORI,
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
        require(groupId != 0L) { text(R.string.wechat_error_empty_group, "Device group is empty") }
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.encodeSendClipboardMessageRequest(
            uin = identity.uin,
            groupId = groupId,
            type = type,
            binaryData = binaryData,
            traceId = traceId,
        )
        val response = api(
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
        if (err != 0) throw ApiException(err, mapError(err, text(R.string.wechat_error_clipboard_send, "Failed to send clipboard")))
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
        val identity = identity(identityJson, deviceName)
        val ext = extension.trim().trimStart('.').takeIf { it.isNotEmpty() } ?: "bin"
        val extString = JSONObject()
            .put("log_fully_custom_path", "${System.currentTimeMillis()}.$ext")
            .toString()
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, CLIPBOARD_UPLOAD_BIZ),
            WeChatCodec.blob(2, extString.toByteArray(Charsets.UTF_8)),
            WeChatCodec.number(3, CLIPBOARD_UPLOAD_METHOD),
        )
        val response = api(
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
                text(R.string.wechat_error_cos_upload, "Failed to get clipboard upload URL")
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

    /**
     * `SetGroupFuncSwitch` (4814/39): updates the group-wide feature switch
     * bits shown on the official cross-device paste/sync page.
     */
    fun setGroupFuncSwitch(
        identityJson: String,
        deviceName: String,
        groupId: Long,
        funcSwitch: Long,
    ) {
        require(groupId != 0L) { text(R.string.wechat_error_empty_group, "Device group is empty") }
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.number(3, groupId),
            WeChatCodec.number(4, funcSwitch),
        )
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 39,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val err = WeChatCodec.intField(WeChatCodec.fields(response), 1)
        if (err != 0) throw ApiException(err, mapError(err, text(R.string.wechat_error_update_switch, "Failed to update sync switch")))
    }

    /** `UpdateDeviceInfo` (4814/79): rename this device or another group device. */
    fun updateDeviceRemarkName(
        identityJson: String,
        deviceName: String,
        targetUin: Long,
        remarkName: String,
    ) {
        require(targetUin != 0L) { text(R.string.wechat_error_invalid_device_uin, "Invalid device UIN") }
        val name = remarkName.trim()
        require(name.isNotEmpty()) {
            text(R.string.wechat_error_device_name_empty, "Device name cannot be empty")
        }
        require(name.length <= 100) {
            text(R.string.wechat_error_device_name_too_long, "Device name is too long")
        }
        val identity = identity(identityJson, deviceName)
        val remarkEntry = WeChatCodec.concat(
            WeChatCodec.number(1, targetUin),
            WeChatCodec.blob(2, name.toByteArray(Charsets.UTF_8)),
        )
        val request = WeChatCodec.blob(3, remarkEntry)
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 79,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        val err = WeChatCodec.intField(fields, 1)
        if (err != 0) throw ApiException(err, mapError(err, text(R.string.wechat_error_rename_device, "Failed to rename device")))
    }

    /** `Unbind` (4814/35): remove another device from the group. */
    fun unbindDevice(
        identityJson: String,
        deviceName: String,
        targetUin: Long,
    ) {
        require(targetUin != 0L) { text(R.string.wechat_error_invalid_device_uin, "Invalid device UIN") }
        val identity = identity(identityJson, deviceName)
        require(targetUin != identity.uin) {
            text(R.string.wechat_error_cannot_unbind_self, "Cannot unlink this device")
        }
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.number(3, targetUin),
        )
        api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 35,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
    }

    /** `GetMatchCode` (4814/30): mint a six-digit code other devices can enter. */
    fun createMatchCode(identityJson: String, deviceName: String): MatchCode {
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, WeChatCodec.concat(WeChatCodec.blob(1, deviceName.toByteArray()), WeChatCodec.number(2, 1))),
        )
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 30,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        // 10001/10002 mean "code busy", keep the error code for the caller.
        val err = WeChatCodec.intField(fields, 1)
        require(err == 0) { mapError(err, text(R.string.wechat_error_create_match_code, "Failed to create match code")) }
        val code = WeChatCodec.stringField(fields, 2)
        require(code.isNotBlank()) {
            text(
                R.string.wechat_error_create_match_code_empty,
                "Failed to create match code (empty response)",
            )
        }
        return MatchCode(
            code = code,
            expireAt = WeChatCodec.longField(fields, 3),
            expiration = WeChatCodec.longField(fields, 4),
        )
    }

    /** `GetMatchCodeStatus` (4814/40): whether another device is trying to join. */
    fun matchCodeStatus(identityJson: String, deviceName: String, selfCode: String): MatchCodeStatus {
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, selfCode.toByteArray()),
        )
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 40,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        return MatchCodeStatus(
            status = WeChatCodec.intField(fields, 1),
            bindId = WeChatCodec.stringField(fields, 2),
            peerName = WeChatCodec.one(fields, 4)?.let { WeChatCodec.fields(it) }?.let { WeChatCodec.stringField(it, 1) }.orEmpty(),
            showReconfirm = WeChatCodec.intField(fields, 3) != 0,
        )
    }

    /**
     * `RealBindMatchCode` (4814/32): accept a join request. Returns the group id
     * that the engine needs, or throws with the server error.
     */
    fun realBind(identityJson: String, deviceName: String, bindId: String): Long {
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, bindId.toByteArray()),
        )
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 32,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        val err = WeChatCodec.intField(fields, 1)
        require(err == 0) { mapError(err, text(R.string.wechat_error_confirm_link, "Failed to confirm link")) }
        return WeChatCodec.longField(fields, 2)
    }

    /** `ReleaseMatchCodeOrBind` (4814/33): drop a generated code or pending bind. */
    fun releaseMatchCode(identityJson: String, deviceName: String, selfCode: String, bindId: String) {
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, selfCode.toByteArray()),
            WeChatCodec.blob(4, bindId.toByteArray()),
        )
        runCatching {
            api(
                uin = identity.uin,
                key = identity.sharedKey,
                subCommand = 33,
                body = request,
                deviceInfo = identity.deviceInfo,
                stamp = identity.stamp(),
                task = 1,
            )
        }
    }

    /** `SyncUserWord` (4814/94): the personal dictionary as the official app shows it. */
    fun fetchUserWords(identityJson: String, deviceName: String): UserWords {
        val identity = identity(identityJson, deviceName)
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 94,
            body = ByteArray(0),
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        val err = WeChatCodec.intField(fields, 1)
        if (err != 0) throw ApiException(err, mapError(err, text(R.string.wechat_error_fetch_words, "Failed to fetch personal dictionary")))
        fun parse(list: List<ByteArray>?, source: UserWordSource): List<UserWord> =
            list.orEmpty().mapNotNull { bytes ->
                val entry = WeChatCodec.fields(bytes)
                val word = WeChatCodec.stringField(entry, 1).trim()
                if (word.isEmpty()) return@mapNotNull null
                UserWord(
                    word = word,
                    freq = WeChatCodec.intField(entry, 3),
                    firstAddTs = WeChatCodec.longField(entry, 7),
                    source = source,
                )
            }
        val seen = HashSet<String>()
        val words = (parse(fields[2], UserWordSource.MANUAL) +
            parse(fields[3], UserWordSource.AUTO))
            .filter { seen.add(it.word) }
            .sortedByDescending { wordTime(it.firstAddTs) }
        val capacity = WeChatCodec.intField(fields, 4).takeIf { it > 0 } ?: DEFAULT_USER_WORD_CAPACITY
        return UserWords(words = words, capacity = capacity)
    }

    /** `AddUserWord` (4814/92): add a manually created word. */
    fun addUserWord(identityJson: String, deviceName: String, word: String) {
        val value = word.trim()
        require(value.isNotEmpty()) { text(R.string.wechat_error_word_empty, "Word cannot be empty") }
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.blob(1, value.toByteArray(Charsets.UTF_8))
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 92,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val err = WeChatCodec.intField(WeChatCodec.fields(response), 1)
        if (err != 0) throw ApiException(err, mapError(err, text(R.string.wechat_error_add_word, "Failed to add word")))
    }

    /** `DelUserWord` (4814/93): delete a personal-dictionary entry. */
    fun deleteUserWord(identityJson: String, deviceName: String, word: String) {
        val value = word.trim()
        require(value.isNotEmpty()) { text(R.string.wechat_error_word_empty, "Word cannot be empty") }
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.blob(1, value.toByteArray(Charsets.UTF_8))
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 93,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val err = WeChatCodec.intField(WeChatCodec.fields(response), 1)
        if (err != 0) throw ApiException(err, mapError(err, text(R.string.wechat_error_delete_word, "Failed to delete word")))
    }

    /** `UpdateUserWord` (4814/99): rename an existing entry. */
    fun updateUserWord(
        identityJson: String,
        deviceName: String,
        oldWord: String,
        newWord: String,
    ) {
        val oldValue = oldWord.trim()
        val newValue = newWord.trim()
        require(oldValue.isNotEmpty() && newValue.isNotEmpty()) {
            text(R.string.wechat_error_word_empty, "Word cannot be empty")
        }
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.blob(1, oldValue.toByteArray(Charsets.UTF_8)),
            WeChatCodec.blob(2, newValue.toByteArray(Charsets.UTF_8)),
        )
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 99,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val err = WeChatCodec.intField(WeChatCodec.fields(response), 1)
        if (err != 0) throw ApiException(err, mapError(err, text(R.string.wechat_error_update_word, "Failed to update word")))
    }

    private fun wordTime(ts: Long): Long =
        if (ts in 1 until 100_000_000_000L) ts * 1000L else ts

    /**
     * Join a group with a code shown on another device. When [existingIdentity]
     * is given (this device already has one) the existing uin/keys are reused,
     * which is what the official client does; otherwise a new identity is
     * registered first.
     */
    fun pair(code: String, deviceName: String, existingIdentity: String? = null): Result {
        require(code.length == 6 && code.all(Char::isDigit)) {
            text(R.string.wechat_error_match_code_format, "Match code must be 6 digits")
        }
        require(deviceName.isNotBlank() && deviceName.toByteArray(Charsets.UTF_8).size <= 128) {
            text(R.string.wechat_error_device_name_invalid, "Invalid device name")
        }

        val existing = existingIdentity?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }
            ?.takeIf { it.optInt("protocol", 0) == PROTOCOL }
        val registered = if (existing != null) {
            val uin = existing.optLong("uin")
            val privatePem = existing.optString("private_pem")
            val serverKey = existing.optString("server_key")
            val deviceCode = existing.optString("device_code")
            val uuid = existing.optString("uuid")
            require(
                uin != 0L && privatePem.isNotBlank() && serverKey.isNotBlank() &&
                    deviceCode.isNotBlank() && uuid.isNotBlank()
            ) { text(R.string.wechat_error_existing_identity_incomplete, "Existing linked identity is incomplete") }
            RegisteredIdentity(uin, privatePem, serverKey, deviceCode, uuid, deviceName)
        } else {
            registerIdentity(deviceName)
        }
        val identityJson = registered.toJson().toString()

        val bind = bindMatchCode(identityJson, deviceName, code)
        pollBindResult(identityJson, deviceName, bind.bindId)
        return Result(
            identityJson = identityJson,
            uin = registered.uin,
            peerName = bind.peerName,
        )
    }

    /**
     * Upgrades a pre-4.0.2 pairing identity to the single unified identity
     * used by both this API client and the native `libime_net` login.
     *
     * A legacy identity's uin cannot be reused by the 4.0.2 engine login, so
     * a new identity is registered and, if the old one belongs to a device
     * group, is joined to that same group with the normal match-code flow
     * (old identity mints the code and auto-confirms; new identity binds).
     */
    fun ensureUnifiedIdentity(identityJson: String, deviceName: String): String {
        if (identityJson.isBlank()) return identityJson
        val existing = runCatching { JSONObject(identityJson) }.getOrNull() ?: return identityJson
        if (existing.optInt("protocol", 0) == PROTOCOL) return identityJson
        val oldGroup = fetchGroupInfo(identityJson, deviceName)
        val fresh = registerIdentity(deviceName)
        val freshJson = fresh.toJson().toString()
        if (oldGroup.groupId <= 0L) return freshJson

        val match = createMatchCode(identityJson, deviceName)
        val bind = bindMatchCode(freshJson, deviceName, match.code)
        var accepted = false
        var oldStatus: MatchCodeStatus? = null
        for (attempt in 0 until POLL_ATTEMPTS) {
            oldStatus = matchCodeStatus(identityJson, deviceName, match.code)
            if (oldStatus.status == 2) {
                throw IOException(text(R.string.wechat_error_legacy_match_code_expired, "Old identity match code expired"))
            }
            if (oldStatus.status == 1 && oldStatus.bindId == bind.bindId) {
                realBind(identityJson, deviceName, bind.bindId)
                accepted = true
                break
            }
            Thread.sleep(POLL_INTERVAL_MILLIS)
        }
        if (!accepted) throw IOException(text(R.string.wechat_error_legacy_confirm_timeout, "Old device confirmation timed out"))
        pollBindResult(freshJson, deviceName, bind.bindId)
        runCatching { releaseMatchCode(identityJson, deviceName, match.code, bind.bindId) }
        val newGroup = fetchGroupInfo(freshJson, deviceName)
        if (newGroup.groupId != oldGroup.groupId) {
            throw IOException(text(R.string.wechat_error_migration_group_mismatch, "Device group mismatch after identity migration"))
        }
        return freshJson
    }

    private data class RegisteredIdentity(
        val uin: Long,
        val privatePem: String,
        val serverKey: String,
        val deviceCode: String,
        val uuid: String,
        val deviceName: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("format", 1)
            put("protocol", PROTOCOL)
            put("device_name", deviceName)
            put("private_pem", privatePem)
            put("device_code", deviceCode)
            put("uuid", uuid)
            put("uin", uin)
            put("server_key", serverKey)
        }
    }

    private data class BindResult(
        val bindId: String,
        val peerName: String,
        val showReconfirm: Boolean,
    )

    private fun registerIdentity(deviceName: String): RegisteredIdentity {
        val deviceInfo = buildDeviceInfo(deviceName)
        val keyPair = Secp128r1.generateKeyPair()
        val uuid = UUID.randomUUID().toString()
        val prefix = "AND" + deviceInfo.take(17) + uuid.replace("-", "").take(12)
        val deviceCode = prefix + WeChatCodec.md5Hex(prefix + WeChatCodec.SALT)
        val firstStamp = syncTimestamp()
        val stamp = { System.currentTimeMillis() + firstStamp }

        val ecdhRequest = WeChatCodec.concat(
            WeChatCodec.blob(1, keyPair.publicKeyHex.toByteArray()),
            WeChatCodec.number(3, 1),
            WeChatCodec.blob(4, deviceCode.toByteArray()),
            WeChatCodec.blob(8, deviceInfo.toByteArray()),
            WeChatCodec.blob(9, deviceName.toByteArray()),
        )
        val oauthBody = WeChatCodec.aes(ecdhRequest, WeChatCodec.BOOTSTRAP_KEY.toByteArray(), encrypt = true)
        val oauth = WeChatTransport.post(
            "/oauth_pubkey_v2",
            oauthBody,
            WeChatCodec.oauthHeaders(oauthBody, stamp(), 2147483646),
            errorText = { text(R.string.wechat_error_http, "WeType HTTP %1\$d", it) },
        )
        val oauthFields = WeChatCodec.fields(WeChatCodec.aes(oauth, WeChatCodec.BOOTSTRAP_KEY.toByteArray(), encrypt = false))
        require(WeChatCodec.intField(oauthFields, 1) == 0) {
            text(
                R.string.wechat_error_register_oauth_failed,
                "WeType identity registration failed (oauth %1\$d)",
                WeChatCodec.intField(oauthFields, 1),
            )
        }
        val serverKey = WeChatCodec.stringField(oauthFields, 2)
        val genUinToken = WeChatCodec.stringField(oauthFields, 4)
        require(serverKey.isNotBlank() && genUinToken.isNotBlank()) {
            text(
                R.string.wechat_error_register_response_incomplete,
                "Incomplete WeType identity registration response",
            )
        }

        val sharedKey = Secp128r1.deriveSharedKey(keyPair.privatePem, serverKey)
        val uinRequest = WeChatCodec.concat(
            WeChatCodec.blob(1, deviceCode.toByteArray()),
            WeChatCodec.blob(2, serverKey.toByteArray()),
            WeChatCodec.blob(4, uuid.toByteArray()),
            WeChatCodec.blob(5, ByteArray(0)),
        )
        val uinBody = WeChatCodec.aes(uinRequest, sharedKey, encrypt = true)
        val uinResponse = WeChatTransport.post(
            "/gen_uin_v2",
            uinBody,
            WeChatCodec.genUinHeaders(uinBody, genUinToken, stamp(), 2147483645),
            errorText = { text(R.string.wechat_error_http, "WeType HTTP %1\$d", it) },
        )
        val uinFields = WeChatCodec.fields(WeChatCodec.aes(uinResponse, sharedKey, encrypt = false))
        require(WeChatCodec.intField(uinFields, 1) == 0) {
            text(
                R.string.wechat_error_register_uin_failed,
                "WeType identity registration failed (uin %1\$d)",
                WeChatCodec.intField(uinFields, 1),
            )
        }
        val uin = WeChatCodec.longField(uinFields, 2)
        require(uin != 0L) {
            text(R.string.wechat_error_register_missing_uin, "WeType identity registration returned no UIN")
        }
        return RegisteredIdentity(uin, keyPair.privatePem, serverKey, deviceCode, uuid, deviceName)
    }

    private fun bindMatchCode(identityJson: String, deviceName: String, code: String): BindResult {
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, code.toByteArray()),
            WeChatCodec.blob(5, WeChatCodec.concat(WeChatCodec.blob(1, deviceName.toByteArray()), WeChatCodec.number(2, 1))),
        )
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 31,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        require(WeChatCodec.intField(fields, 1) == 0) {
            text(
                R.string.wechat_error_bind_failed,
                "Pairing failed (bind %1\$d)",
                WeChatCodec.intField(fields, 1),
            )
        }
        val bindId = WeChatCodec.stringField(fields, 2)
        require(bindId.isNotBlank()) {
            text(R.string.wechat_error_bind_missing_id, "Pairing response is missing bind_id")
        }
        val peerName = WeChatCodec.fields(WeChatCodec.one(fields, 4) ?: ByteArray(0)).let { device ->
            WeChatCodec.stringField(device, 1)
        }
        return BindResult(bindId, peerName, WeChatCodec.intField(fields, 3) != 0)
    }

    private fun fetchBindResult(identityJson: String, deviceName: String, bindId: String): Int {
        val identity = identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, bindId.toByteArray()),
        )
        val response = api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 38,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val fields = WeChatCodec.fields(response)
        require(WeChatCodec.intField(fields, 1) == 0) {
            text(
                R.string.wechat_error_bind_fetch_failed,
                "Pairing query failed (fetch %1\$d)",
                WeChatCodec.intField(fields, 1),
            )
        }
        return WeChatCodec.intField(fields, 2)
    }

    private fun pollBindResult(identityJson: String, deviceName: String, bindId: String) {
        repeat(POLL_ATTEMPTS) {
            when (fetchBindResult(identityJson, deviceName, bindId)) {
                1 -> return
                2 -> throw IOException(text(R.string.wechat_error_pairing_cancelled, "Pairing cancelled"))
            }
            Thread.sleep(POLL_INTERVAL_MILLIS)
        }
        throw IOException(
            text(
                R.string.wechat_error_pairing_timeout,
                "Pairing timed out; confirm in the official WeType app",
            )
        )
    }

    private fun buildDeviceInfo(deviceName: String): String = buildWeChatDeviceInfo(deviceName)

    private fun identity(identityJson: String, deviceName: String): WeChatIdentity {
        val json = JSONObject(identityJson)
        val uin = json.optLong("uin")
        require(uin != 0L) { text(R.string.wechat_error_missing_uin, "Identity is missing UIN") }
        val privatePem = json.optString("private_pem")
        val serverKey = json.optString("server_key")
        require(privatePem.isNotBlank() && serverKey.isNotBlank()) {
            text(R.string.wechat_error_missing_key, "Identity is missing keys")
        }
        return WeChatIdentity(
            uin = uin,
            sharedKey = Secp128r1.deriveSharedKey(privatePem, serverKey),
            deviceInfo = buildDeviceInfo(deviceName),
            offset = syncTimestamp(),
        )
    }

    /** Human-readable message for the server's device-sync error codes. */
    private fun mapError(code: Int, prefix: String): String {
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

    private fun syncTimestamp(): Long {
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

    private fun api(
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

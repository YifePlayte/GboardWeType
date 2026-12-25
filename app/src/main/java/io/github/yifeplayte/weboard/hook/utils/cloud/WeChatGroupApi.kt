package io.github.yifeplayte.weboard.hook.utils.cloud

import io.github.yifeplayte.weboard.R
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.ApiException
import org.json.JSONObject
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.Device
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.GroupInfo
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.MatchCode
import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing.MatchCodeStatus

/** Device-group and match-code 4814 API operations. */
internal object WeChatGroupApi {
    /**
     * `GetGroupInfo` (cmd 4814 sub 34) with the stored identity. The group id,
     * func switch and hot-word version are exactly what the WeType engine's
     * `SessionConfig.GroupSyncInfo` needs, so this is what turns cross-device
     * dictionary/common-phrase sync on.
     */
    fun fetchGroupInfo(identityJson: String, deviceName: String): GroupInfo {
        val json = JSONObject(identityJson)
        val uin = json.optLong("uin")
        require(uin != 0L) { WeChatPairing.text(R.string.wechat_error_missing_uin, "Identity is missing UIN") }
        val privatePem = json.optString("private_pem")
        val serverKey = json.optString("server_key")
        require(privatePem.isNotBlank() && serverKey.isNotBlank()) {
            WeChatPairing.text(R.string.wechat_error_missing_key, "Identity is missing keys")
        }
        val sharedKey = Secp128r1.deriveSharedKey(privatePem, serverKey)
        val deviceInfo = buildWeChatDeviceInfo(deviceName)
        val offset = WeChatPairing.syncTimestamp()
        val stamp = System.currentTimeMillis() + offset

        val request = WeChatCodec.encodeGetGroupInfoRequest(uin)
        val response = WeChatPairing.api(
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
     * `SetGroupFuncSwitch` (4814/39): updates the group-wide feature switch
     * bits shown on the official cross-device paste/sync page.
     */
    fun setGroupFuncSwitch(
        identityJson: String,
        deviceName: String,
        groupId: Long,
        funcSwitch: Long,
    ) {
        require(groupId != 0L) { WeChatPairing.text(R.string.wechat_error_empty_group, "Device group is empty") }
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.number(3, groupId),
            WeChatCodec.number(4, funcSwitch),
        )
        val response = WeChatPairing.api(
            uin = identity.uin,
            key = identity.sharedKey,
            subCommand = 39,
            body = request,
            deviceInfo = identity.deviceInfo,
            stamp = identity.stamp(),
            task = 1,
        )
        val err = WeChatCodec.intField(WeChatCodec.fields(response), 1)
        if (err != 0) throw ApiException(err, WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_update_switch, "Failed to update sync switch")))
    }

    /** `UpdateDeviceInfo` (4814/79): rename this device or another group device. */
    fun updateDeviceRemarkName(
        identityJson: String,
        deviceName: String,
        targetUin: Long,
        remarkName: String,
    ) {
        require(targetUin != 0L) { WeChatPairing.text(R.string.wechat_error_invalid_device_uin, "Invalid device UIN") }
        val name = remarkName.trim()
        require(name.isNotEmpty()) {
            WeChatPairing.text(R.string.wechat_error_device_name_empty, "Device name cannot be empty")
        }
        require(name.length <= 100) {
            WeChatPairing.text(R.string.wechat_error_device_name_too_long, "Device name is too long")
        }
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val remarkEntry = WeChatCodec.concat(
            WeChatCodec.number(1, targetUin),
            WeChatCodec.blob(2, name.toByteArray(Charsets.UTF_8)),
        )
        val request = WeChatCodec.blob(3, remarkEntry)
        val response = WeChatPairing.api(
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
        if (err != 0) throw ApiException(err, WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_rename_device, "Failed to rename device")))
    }

    /** `Unbind` (4814/35): remove another device from the group. */
    fun unbindDevice(
        identityJson: String,
        deviceName: String,
        targetUin: Long,
    ) {
        require(targetUin != 0L) { WeChatPairing.text(R.string.wechat_error_invalid_device_uin, "Invalid device UIN") }
        val identity = WeChatPairing.identity(identityJson, deviceName)
        require(targetUin != identity.uin) {
            WeChatPairing.text(R.string.wechat_error_cannot_unbind_self, "Cannot unlink this device")
        }
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.number(3, targetUin),
        )
        WeChatPairing.api(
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
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, WeChatCodec.concat(WeChatCodec.blob(1, deviceName.toByteArray()), WeChatCodec.number(2, 1))),
        )
        val response = WeChatPairing.api(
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
        require(err == 0) { WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_create_match_code, "Failed to create match code")) }
        val code = WeChatCodec.stringField(fields, 2)
        require(code.isNotBlank()) {
            WeChatPairing.text(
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
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, selfCode.toByteArray()),
        )
        val response = WeChatPairing.api(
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
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, bindId.toByteArray()),
        )
        val response = WeChatPairing.api(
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
        require(err == 0) { WeChatPairing.mapError(err, WeChatPairing.text(R.string.wechat_error_confirm_link, "Failed to confirm link")) }
        return WeChatCodec.longField(fields, 2)
    }

    /** `ReleaseMatchCodeOrBind` (4814/33): drop a generated code or pending bind. */
    fun releaseMatchCode(identityJson: String, deviceName: String, selfCode: String, bindId: String) {
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, selfCode.toByteArray()),
            WeChatCodec.blob(4, bindId.toByteArray()),
        )
        runCatching {
            WeChatPairing.api(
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

}

package io.github.yifeplayte.weboard.hook.utils.cloud

import io.github.yifeplayte.weboard.R
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * WeType identity registration and pairing lifecycle.
 *
 * Keeps the new-identity / match-code / legacy-migration flows out of the
 * general 4814 API facade in [WeChatPairing].
 */
internal object WeChatIdentityManager {
    private const val POLL_INTERVAL_MILLIS = 1500L
    private const val POLL_ATTEMPTS = 40

    data class RegisteredIdentity(
        val uin: Long,
        val privatePem: String,
        val serverKey: String,
        val deviceCode: String,
        val uuid: String,
        val deviceName: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("format", 1)
            put("protocol", WeChatPairing.PROTOCOL)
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

    /**
     * Join a group with a code shown on another device. When [existingIdentity]
     * is given (this device already has one) the existing uin/keys are reused,
     * which is what the official client does; otherwise a new identity is
     * registered first.
     */
    fun pair(
        code: String,
        deviceName: String,
        existingIdentity: String? = null,
    ): WeChatPairing.Result {
        require(code.length == 6 && code.all(Char::isDigit)) {
            text(R.string.wechat_error_match_code_format, "Match code must be 6 digits")
        }
        require(deviceName.isNotBlank() && deviceName.toByteArray(Charsets.UTF_8).size <= 128) {
            text(R.string.wechat_error_device_name_invalid, "Invalid device name")
        }

        val existing = existingIdentity?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }
            ?.takeIf { it.optInt("protocol", 0) == WeChatPairing.PROTOCOL }
        val registered = if (existing != null) {
            val uin = existing.optLong("uin")
            val privatePem = existing.optString("private_pem")
            val serverKey = existing.optString("server_key")
            val deviceCode = existing.optString("device_code")
            val uuid = existing.optString("uuid")
            require(
                uin != 0L && privatePem.isNotBlank() && serverKey.isNotBlank() &&
                    deviceCode.isNotBlank() && uuid.isNotBlank()
            ) {
                text(
                    R.string.wechat_error_existing_identity_incomplete,
                    "Existing linked identity is incomplete",
                )
            }
            RegisteredIdentity(uin, privatePem, serverKey, deviceCode, uuid, deviceName)
        } else {
            registerIdentity(deviceName)
        }
        val identityJson = registered.toJson().toString()

        val bind = bindMatchCode(identityJson, deviceName, code)
        pollBindResult(identityJson, deviceName, bind.bindId)
        return WeChatPairing.Result(
            identityJson = identityJson,
            uin = registered.uin,
            peerName = bind.peerName,
        )
    }

    /**
     * Upgrades a pre-4.0.2 pairing identity to the single unified identity
     * used by both this API client and the native `libime_net` login.
     */
    fun ensureUnifiedIdentity(identityJson: String, deviceName: String): String {
        if (identityJson.isBlank()) return identityJson
        val existing = runCatching { JSONObject(identityJson) }.getOrNull() ?: return identityJson
        if (existing.optInt("protocol", 0) == WeChatPairing.PROTOCOL) return identityJson
        val oldGroup = WeChatPairing.fetchGroupInfo(identityJson, deviceName)
        val fresh = registerIdentity(deviceName)
        val freshJson = fresh.toJson().toString()
        if (oldGroup.groupId <= 0L) return freshJson

        val match = WeChatPairing.createMatchCode(identityJson, deviceName)
        val bind = bindMatchCode(freshJson, deviceName, match.code)
        var accepted = false
        var oldStatus: WeChatPairing.MatchCodeStatus? = null
        for (attempt in 0 until POLL_ATTEMPTS) {
            oldStatus = WeChatPairing.matchCodeStatus(identityJson, deviceName, match.code)
            if (oldStatus.status == 2) {
                throw IOException(
                    text(
                        R.string.wechat_error_legacy_match_code_expired,
                        "Old identity match code expired",
                    )
                )
            }
            if (oldStatus.status == 1 && oldStatus.bindId == bind.bindId) {
                WeChatPairing.realBind(identityJson, deviceName, bind.bindId)
                accepted = true
                break
            }
            Thread.sleep(POLL_INTERVAL_MILLIS)
        }
        if (!accepted) {
            throw IOException(
                text(
                    R.string.wechat_error_legacy_confirm_timeout,
                    "Old device confirmation timed out",
                )
            )
        }
        pollBindResult(freshJson, deviceName, bind.bindId)
        runCatching { WeChatPairing.releaseMatchCode(identityJson, deviceName, match.code, bind.bindId) }
        val newGroup = WeChatPairing.fetchGroupInfo(freshJson, deviceName)
        if (newGroup.groupId != oldGroup.groupId) {
            throw IOException(
                text(
                    R.string.wechat_error_migration_group_mismatch,
                    "Device group mismatch after identity migration",
                )
            )
        }
        return freshJson
    }

    private fun registerIdentity(deviceName: String): RegisteredIdentity {
        val deviceInfo = buildWeChatDeviceInfo(deviceName)
        val keyPair = Secp128r1.generateKeyPair()
        val uuid = UUID.randomUUID().toString()
        val prefix = "AND" + deviceInfo.take(17) + uuid.replace("-", "").take(12)
        val deviceCode = prefix + WeChatCodec.md5Hex(prefix + WeChatCodec.SALT)
        val firstStamp = WeChatPairing.syncTimestamp()
        val stamp = { System.currentTimeMillis() + firstStamp }

        val ecdhRequest = WeChatCodec.concat(
            WeChatCodec.blob(1, keyPair.publicKeyHex.toByteArray()),
            WeChatCodec.number(3, 1),
            WeChatCodec.blob(4, deviceCode.toByteArray()),
            WeChatCodec.blob(8, deviceInfo.toByteArray()),
            WeChatCodec.blob(9, deviceName.toByteArray()),
        )
        val oauthBody = WeChatCodec.aes(
            ecdhRequest,
            WeChatCodec.BOOTSTRAP_KEY.toByteArray(),
            encrypt = true,
        )
        val oauth = WeChatTransport.post(
            "/oauth_pubkey_v2",
            oauthBody,
            WeChatCodec.oauthHeaders(oauthBody, stamp(), 2147483646),
            errorText = { text(R.string.wechat_error_http, "WeType HTTP %1\$d", it) },
        )
        val oauthFields = WeChatCodec.fields(
            WeChatCodec.aes(oauth, WeChatCodec.BOOTSTRAP_KEY.toByteArray(), encrypt = false)
        )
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
        val uinFields = WeChatCodec.fields(
            WeChatCodec.aes(uinResponse, sharedKey, encrypt = false)
        )
        require(WeChatCodec.intField(uinFields, 1) == 0) {
            text(
                R.string.wechat_error_register_uin_failed,
                "WeType identity registration failed (uin %1\$d)",
                WeChatCodec.intField(uinFields, 1),
            )
        }
        val uin = WeChatCodec.longField(uinFields, 2)
        require(uin != 0L) {
            text(
                R.string.wechat_error_register_missing_uin,
                "WeType identity registration returned no UIN",
            )
        }
        return RegisteredIdentity(uin, keyPair.privatePem, serverKey, deviceCode, uuid, deviceName)
    }

    private fun bindMatchCode(identityJson: String, deviceName: String, code: String): BindResult {
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, code.toByteArray()),
            WeChatCodec.blob(
                5,
                WeChatCodec.concat(
                    WeChatCodec.blob(1, deviceName.toByteArray()),
                    WeChatCodec.number(2, 1),
                ),
            ),
        )
        val response = WeChatPairing.api(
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
        val identity = WeChatPairing.identity(identityJson, deviceName)
        val request = WeChatCodec.concat(
            WeChatCodec.number(1, identity.uin),
            WeChatCodec.number(2, 1),
            WeChatCodec.blob(3, bindId.toByteArray()),
        )
        val response = WeChatPairing.api(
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
                2 -> throw IOException(
                    text(R.string.wechat_error_pairing_cancelled, "Pairing cancelled")
                )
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

    private fun text(resId: Int, fallback: String, vararg args: Any): String =
        WeChatPairing.text(resId, fallback, *args)
}

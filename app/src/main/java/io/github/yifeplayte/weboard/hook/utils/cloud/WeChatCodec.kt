package io.github.yifeplayte.weboard.hook.utils.cloud

import io.github.yifeplayte.weboard.engine.WeTypeProtocol
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Pure WeType wire codec: protobuf field helpers, AES/ECB envelope,
 * request builders and signed header construction.
 */
internal object WeChatCodec {
    const val SALT = "aI0wC6qT1nB3nN5r"
    const val BOOTSTRAP_KEY = "G7E1C8B0D7D7E4L3J2U9D6W0B2M8Q6O5"

    fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        chunks.forEach(out::write)
        return out.toByteArray()
    }

    fun number(field: Int, value: Long): ByteArray =
        concat(varint(field.toLong() shl 3), varint(value))

    fun blob(field: Int, value: ByteArray): ByteArray {
        val tag = varint((field.toLong() shl 3) or 2)
        val length = varint(value.size.toLong())
        return concat(tag, length, value)
    }

    fun varint(value: Long): ByteArray {
        var current = value
        val out = ByteArrayOutputStream()
        while (current > 0x7F) {
            out.write(((current and 0x7F) or 0x80).toInt())
            current = current ushr 7
        }
        out.write(current.toInt())
        return out.toByteArray()
    }

    fun fields(data: ByteArray): Map<Int, List<ByteArray>> {
        val result = HashMap<Int, MutableList<ByteArray>>()
        var position = 0
        while (position < data.size) {
            val tag = readVarint(data, position) ?: break
            position = tag.second
            val field = (tag.first ushr 3).toInt()
            when (tag.first and 7L) {
                0L -> {
                    val start = position
                    val value = readVarint(data, position) ?: break
                    position = value.second
                    result.getOrPut(field) { ArrayList() }
                        .add(data.copyOfRange(start, value.second))
                }

                2L -> {
                    val length = readVarint(data, position) ?: break
                    position = length.second
                    val end = position + length.first.toInt()
                    if (end < position || end > data.size) break
                    result.getOrPut(field) { ArrayList() }.add(data.copyOfRange(position, end))
                    position = end
                }

                1L -> position += 8
                5L -> position += 4
                else -> break
            }
        }
        return result
    }

    fun one(fields: Map<Int, List<ByteArray>>, field: Int): ByteArray? =
        fields[field]?.firstOrNull()

    fun readVarint(data: ByteArray, start: Int): Pair<Long, Int>? {
        var value = 0L
        var shift = 0
        var position = start
        while (position < data.size) {
            val byte = data[position].toLong() and 0xFF
            position++
            value = value or ((byte and 0x7F) shl shift)
            if (byte and 0x80 == 0L) return value to position
            shift += 7
            if (shift > 63) return null
        }
        return null
    }

    fun varintValue(data: ByteArray): Long = readVarint(data, 0)?.first ?: 0L

    fun intField(fields: Map<Int, List<ByteArray>>, field: Int): Int =
        one(fields, field)?.let { varintValue(it).toInt() } ?: 0

    fun longField(fields: Map<Int, List<ByteArray>>, field: Int): Long =
        one(fields, field)?.let(::varintValue) ?: 0L

    fun stringField(fields: Map<Int, List<ByteArray>>, field: Int): String =
        one(fields, field)?.toString(Charsets.UTF_8) ?: ""

    fun md5Hex(data: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(data)
            .joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    fun md5Hex(text: String): String = md5Hex(text.toByteArray(Charsets.UTF_8))

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    fun randomHex(bytes: Int): String = ByteArray(bytes)
        .also(SecureRandom()::nextBytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun aes(data: ByteArray, key: ByteArray, encrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(
            if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
        )
        return cipher.doFinal(data)
    }

    fun encodeGetGroupInfoRequest(
        uin: Long,
        filter: Long = 1L or 4L or 8L,
        hotWordVersion: Long = 0L,
    ): ByteArray = concat(
        number(1, uin),
        number(2, 1),
        number(3, filter),
        number(5, hotWordVersion),
    )

    fun encodeClipboardStateRequest(uin: Long, currentVersion: Long): ByteArray = concat(
        number(1, uin),
        number(2, 1),
        number(3, 3), // FilterBoundList | FilterClipboard
        number(4, currentVersion),
    )

    fun encodeSendClipboardMessageRequest(
        uin: Long,
        groupId: Long,
        type: Int,
        binaryData: ByteArray,
        traceId: String,
    ): ByteArray {
        val message = concat(
            number(2, type.toLong()),
            blob(6, binaryData),
            blob(9, traceId.toByteArray(Charsets.UTF_8)),
        )
        return concat(
            number(1, uin),
            number(2, 1),
            blob(3, message),
            number(4, groupId),
        )
    }

    fun encodeApiEnvelope(
        uin: Long,
        subCommand: Int,
        body: ByteArray,
        deviceInfo: String,
        stamp: Long,
    ): ByteArray {
        val header = concat(
            *listOf(
                "vid" to uin.toString(),
                "app_ver" to WeTypeProtocol.APP_VER,
                "platform" to "1",
                "device" to deviceInfo,
                "channelid" to "",
                "client_timestamp" to stamp.toString(),
            ).map { (name, value) ->
                blob(1, concat(blob(1, name.toByteArray()), blob(2, value.toByteArray())))
            }.toTypedArray()
        )
        return concat(
            number(2, uin),
            number(3, subCommand.toLong()),
            blob(4, header),
            blob(5, body),
        )
    }

    fun baseHeaders(
        body: ByteArray,
        stamp: Long,
        task: Int,
        traceId: String = randomHex(8),
    ): LinkedHashMap<String, String> =
        linkedMapOf(
            "Kb-OsType" to "1",
            "Kb-Version" to WeTypeProtocol.APP_VER,
            "Kb-SystemVersion" to WeTypeProtocol.SYSTEM_VERSION,
            "Kb-PackageType" to WeTypeProtocol.PACKAGE_TYPE.toString(),
            "Kb-TimeStamp" to stamp.toString(),
            "Kb-BodyMd5" to md5Hex(body).uppercase(),
            "Kb-TraceId" to traceId,
            "Kb-TaskId" to task.toString(),
            "Kb-Scene" to WeTypeProtocol.SCENE_API.toString(),
            "Kb-CompressionType" to "1",
            "Content-Type" to "application/octet-stream",
            "Use_DebugNet" to "0",
        )

    fun oauthHeaders(body: ByteArray, stamp: Long, task: Int): LinkedHashMap<String, String> {
        val headers = baseHeaders(body, stamp, task)
        headers["Kb-Uin"] = "0"
        headers["Kb-DeviceCodeRestrictionV2"] = "1"
        sign(
            headers,
            listOf("Kb-OsType", "Kb-Version", "Kb-Scene", "Kb-TimeStamp", "Kb-BodyMd5", "Kb-TraceId", "Kb-TaskId"),
        )
        return headers
    }

    fun genUinHeaders(
        body: ByteArray,
        token: String,
        stamp: Long,
        task: Int,
    ): LinkedHashMap<String, String> {
        val headers = baseHeaders(body, stamp, task)
        headers["Kb-GenUinToken"] = token
        headers["Kb-DeviceCodeRestrictionV2"] = "1"
        sign(
            headers,
            listOf(
                "Kb-OsType", "Kb-Version", "Kb-Scene", "Kb-TimeStamp", "Kb-BodyMd5",
                "Kb-GenUinToken", "Kb-TraceId", "Kb-TaskId",
            ),
        )
        return headers
    }

    fun apiHeaders(
        body: ByteArray,
        uin: Long,
        subCommand: Int,
        key: ByteArray,
        stamp: Long,
        task: Int,
        serviceCommand: Int = 4814,
        traceId: String = randomHex(8),
    ): LinkedHashMap<String, String> {
        val headers = baseHeaders(body, stamp, task, traceId)
        headers["Kb-Uin"] = uin.toString()
        headers["Kb-CmdId"] = serviceCommand.toString()
        headers["Kb-SubCmdId"] = subCommand.toString()
        headers["Kb-SharedKeySuffix"] = String(key.copyOfRange(key.size - 4, key.size), Charsets.US_ASCII)
        sign(
            headers,
            listOf(
                "Kb-OsType", "Kb-Version", "Kb-Scene", "Kb-CmdId", "Kb-SubCmdId",
                "Kb-TimeStamp", "Kb-BodyMd5", "Kb-Uin", "Kb-TraceId", "Kb-TaskId",
            ),
        )
        return headers
    }

    fun sign(headers: MutableMap<String, String>, order: List<String>) {
        val text = order.joinToString("") { headers[it].orEmpty() } + SALT
        headers["Kb-Sign"] = sha256Hex(text)
    }

    fun decodeResponse(raw: WeChatTransport.RawResponse, key: ByteArray): ByteArray {
        val decrypted = aes(raw.body, key, encrypt = false)
        // Larger responses are Snappy-compressed before encryption and marked
        // with `Kb-CompressionType: 2` (libime_net's snappy::Compress). Small
        // ones stay plain, so keep a structural fallback for a missing header.
        val plain = when {
            raw.compression >= 2 -> Snappy.uncompress(decrypted)
            fields(decrypted).containsKey(6) || fields(decrypted).containsKey(5) -> decrypted
            else -> runCatching { Snappy.uncompress(decrypted) }.getOrNull() ?: decrypted
        }
        return plain
    }
}

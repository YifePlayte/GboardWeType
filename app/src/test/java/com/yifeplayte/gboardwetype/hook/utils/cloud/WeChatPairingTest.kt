package com.yifeplayte.gboardwetype.hook.utils.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WeChatPairingTest {
    @Test
    fun parsesClipboardPush() {
        val message = concat(
            varintField(1, 42),
            varintField(2, 1),
            bytesField(3, "ignored".toByteArray()),
            varintField(4, 1_700_000_000L),
            varintField(5, 60),
            bytesField(6, "你好".toByteArray()),
            varintField(7, 999),
            bytesField(8, byteArrayOf(1, 2, 3)),
            bytesField(9, "trace-1".toByteArray()),
        )
        val payload = concat(
            varintField(1, 1234567),
            bytesField(2, message),
        )
        val push = WeChatPairing.parsePushClipboard(payload)!!
        assertEquals(1234567L, push.groupId)
        with(push.message) {
            assertEquals(42L, version)
            assertEquals(1, type)
            assertEquals("ignored", data)
            assertArrayEquals("你好".toByteArray(), binaryData)
            assertArrayEquals(byteArrayOf(1, 2, 3), extraInfo)
            assertEquals(999L, fromUin)
            assertEquals(1_700_000_000L, expireAt)
            assertEquals(60L, expiration)
            assertEquals("trace-1", traceId)
        }
    }

    @Test
    fun parsesGroupFuncSwitchPush() {
        val payload = concat(varintField(1, 1234567), varintField(2, 47))
        val push = WeChatPairing.parsePushGroupFuncSwitch(payload)!!
        assertEquals(1234567L, push.groupId)
        assertEquals(47L, push.funcSwitch)
    }

    @Test
    fun buildsRequestFixtures() {
        val uin = 1234567890123456L
        assertArrayEquals(
            concat(
                varintField(1, uin),
                varintField(2, 1),
                varintField(3, 13),
                varintField(5, 0),
            ),
            WeChatPairing.encodeGetGroupInfoRequest(uin),
        )
        assertArrayEquals(
            concat(
                varintField(1, uin),
                varintField(2, 1),
                varintField(3, 3),
                varintField(4, 42),
            ),
            WeChatPairing.encodeClipboardStateRequest(uin, 42),
        )
        val payload = "你好".toByteArray()
        val message = concat(
            varintField(2, 6),
            bytesField(6, payload),
            bytesField(9, "trace-1".toByteArray()),
        )
        assertArrayEquals(
            concat(
                varintField(1, uin),
                varintField(2, 1),
                bytesField(3, message),
                varintField(4, 1234567),
            ),
            WeChatPairing.encodeSendClipboardMessageRequest(
                uin = uin,
                groupId = 1234567,
                type = 6,
                binaryData = payload,
                traceId = "trace-1",
            ),
        )
    }

    @Test
    fun buildsApiEnvelopeFixture() {
        val uin = 1234567890123456L
        val body = byteArrayOf(1, 2, 3)
        val deviceInfo = "TestVendor;TEST_MODEL;sdk 35;PHONE"
        val stamp = 1_700_000_000_000L
        val header = listOf(
            "vid" to uin.toString(),
            "app_ver" to "4.0.2.60201",
            "platform" to "1",
            "device" to deviceInfo,
            "channelid" to "",
            "client_timestamp" to stamp.toString(),
        ).map { (name, value) ->
            bytesField(
                1,
                concat(bytesField(1, name.toByteArray()), bytesField(2, value.toByteArray())),
            )
        }
        val expected = concat(
            varintField(2, uin),
            varintField(3, 34),
            bytesField(4, concat(*header.toTypedArray())),
            bytesField(5, body),
        )
        assertArrayEquals(
            expected,
            WeChatPairing.encodeApiEnvelope(uin, 34, body, deviceInfo, stamp),
        )
    }

    @Test
    fun signsApiHeadersFixture() {
        val headers = WeChatPairing.apiHeaders(
            body = byteArrayOf(1, 2, 3),
            uin = 1234567890123456L,
            subCommand = 34,
            key = "0123456789ABCDEF0123456789ABCDEF".toByteArray(),
            stamp = 1_700_000_000_000L,
            task = 1,
            serviceCommand = 4814,
            traceId = "0011223344556677",
        )
        assertEquals("1234567890123456", headers["Kb-Uin"])
        assertEquals("4814", headers["Kb-CmdId"])
        assertEquals("34", headers["Kb-SubCmdId"])
        assertEquals("CDEF", headers["Kb-SharedKeySuffix"])
        assertEquals("5289DF737DF57326FCDD22597AFB1FAC", headers["Kb-BodyMd5"])
        assertEquals("0011223344556677", headers["Kb-TraceId"])
        assertEquals(
            "36FD981AD266666752BA9157A6A5093B03278D5227D3FFFC7150436DB3ECDE95",
            headers["Kb-Sign"],
        )
    }

    @Test
    fun emptyGroupUsesFallbackMessage() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            WeChatPairing.sendClipboardText("{}", "test", 0L, "hi")
        }
        assertEquals("Device group is empty", error.message)
    }

    @Test
    fun malformedPushPayloadReturnsNull() {
        assertNull(WeChatPairing.parsePushClipboard(ByteArray(0)))
        assertNull(WeChatPairing.parsePushClipboard(byteArrayOf(0x08, 0x01)))
        assertNull(WeChatPairing.parsePushGroupFuncSwitch(ByteArray(0)))
        assertEquals(402, WeChatPairing.PROTOCOL)
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArray(chunks.sumOf { it.size })
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    private fun varintField(field: Int, value: Long): ByteArray =
        concat(varint((field shl 3).toLong()), varint(value))

    private fun bytesField(field: Int, value: ByteArray): ByteArray =
        concat(varint(((field shl 3) or 2).toLong()), varint(value.size.toLong()), value)

    private fun varint(value: Long): ByteArray {
        val out = ArrayList<Byte>()
        var current = value
        while (current >= 0x80) {
            out.add(((current and 0x7F) or 0x80).toByte())
            current = current ushr 7
        }
        out.add(current.toByte())
        return out.toByteArray()
    }
}

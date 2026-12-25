package io.github.yifeplayte.weboard.hook.utils.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardPolicyTest {
    private fun message(
        version: Long,
        type: Int = WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI,
        data: ByteArray = "hello".toByteArray(),
        fromUin: Long = 100L,
    ) = WeChatPairing.ClipboardMessage(
        version = version,
        type = type,
        data = "",
        binaryData = data,
        fromUin = fromUin,
        expireAt = 0L,
        expiration = 0L,
        traceId = "trace",
    )

    private fun evaluate(
        message: WeChatPairing.ClipboardMessage,
        groupId: Long = 1234567L,
        knownVersion: Long = 10L,
        selfUin: Long = 200L,
        members: Set<Long> = setOf(100L, 200L),
        funcSwitch: Long = 1L,
        maxTextBytes: Int = 1024,
        maxControlBytes: Int = 32,
    ) = ClipboardPolicy.evaluateIncoming(
        groupId = groupId,
        knownVersion = knownVersion,
        selfUin = selfUin,
        members = members,
        funcSwitch = funcSwitch,
        message = message,
        maxTextBytes = maxTextBytes,
        maxControlPayloadBytes = maxControlBytes,
    )

    @Test
    fun advancesVersionOnlyForNewerMessages() {
        val noGroup = evaluate(message(11), groupId = 0L)
        assertEquals("noGroup", noGroup.ignoreReason)
        assertFalse(noGroup.advanceVersion)

        val invalid = evaluate(message(0))
        assertEquals("invalidVersion", invalid.ignoreReason)
        assertFalse(invalid.advanceVersion)

        val stale = evaluate(message(10))
        assertEquals("staleVersion", stale.ignoreReason)
        assertFalse(stale.advanceVersion)
        assertEquals(10L, stale.nextVersion)

        val accepted = evaluate(message(11))
        assertTrue(accepted.advanceVersion)
        assertEquals(11L, accepted.nextVersion)
        assertEquals("", accepted.ignoreReason)
    }

    @Test
    fun filtersAdvanceVersionBeforeIgnoring() {
        val cases = listOf(
            message(11, fromUin = 200L) to "self",
            message(11, fromUin = 300L) to "senderNotMember",
            message(11, type = WeChatPairing.CLIPBOARD_TYPE_IMAGE_ORI) to "legacyImageUnsupported",
            message(11, type = 99) to "type=99",
            message(11, data = ByteArray(0)) to "empty",
            message(11, data = ByteArray(1025)) to "invalidText bytes=1025",
            message(11, type = WeChatPairing.CLIPBOARD_TYPE_TEXT_COS, data = ByteArray(33)) to
                "payloadTooLarge bytes=33",
        )
        for ((msg, reason) in cases) {
            val decision = evaluate(msg)
            assertTrue(reason, decision.advanceVersion)
            assertEquals(11L, decision.nextVersion)
            assertEquals(reason, decision.ignoreReason)
        }
        val switchOff = evaluate(message(11), funcSwitch = 0L)
        assertTrue(switchOff.advanceVersion)
        assertEquals("switchOff", switchOff.ignoreReason)
    }

    @Test
    fun suppressAndDedupWindows() {
        assertTrue(ClipboardPolicy.shouldSuppress("x", 1000L, "x", 1500L))
        assertFalse(ClipboardPolicy.shouldSuppress("x", 1500L, "x", 1500L))
        assertFalse(ClipboardPolicy.shouldSuppress("y", 1000L, "x", 1500L))
        assertTrue(ClipboardPolicy.shouldDedupSend("x", 1000L, "x", 900L, 200L))
        assertFalse(ClipboardPolicy.shouldDedupSend("x", 1000L, "x", 700L, 200L))
        assertFalse(ClipboardPolicy.shouldDedupSend("x", 1000L, "x", 1200L, 200L))
        assertFalse(ClipboardPolicy.shouldDedupSend("y", 1000L, "x", 900L, 200L))
    }

    @Test
    fun mediaGateInvalidationCancelsQueuedEpochs() {
        val gate = MediaTaskGate()
        val first = gate.current()
        assertTrue(gate.isCurrent(first))
        gate.invalidate()
        assertFalse(gate.isCurrent(first))
        val second = gate.current()
        assertTrue(gate.isCurrent(second))
        assertFalse(gate.isCurrent(first))
    }
}

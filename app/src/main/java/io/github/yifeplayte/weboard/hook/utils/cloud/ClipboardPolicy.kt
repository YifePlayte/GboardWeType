package io.github.yifeplayte.weboard.hook.utils.cloud

/**
 * Pure clipboard message/filter decisions shared by [ClipboardSync] and tests.
 *
 * Keeping version advancement and filter ordering here documents the official
 * push behavior: a newer message advances the local version even when its
 * content is later ignored.
 */
internal object ClipboardPolicy {
    const val CLIPBOARD_SWITCH = 1L
    const val MAX_CONTROL_PAYLOAD_BYTES = 32 * 1024

    data class IncomingDecision(
        val advanceVersion: Boolean,
        val nextVersion: Long,
        val ignoreReason: String,
    )

    fun evaluateIncoming(
        groupId: Long,
        knownVersion: Long,
        selfUin: Long,
        members: Set<Long>,
        funcSwitch: Long,
        message: WeChatPairing.ClipboardMessage,
        maxTextBytes: Int = ClipboardMedia.MAX_TEXT_BYTES,
        maxControlPayloadBytes: Int = MAX_CONTROL_PAYLOAD_BYTES,
        clipboardSwitchBit: Long = CLIPBOARD_SWITCH,
    ): IncomingDecision {
        if (groupId == 0L) return IncomingDecision(false, knownVersion, "noGroup")
        if (message.version <= 0L) return IncomingDecision(false, knownVersion, "invalidVersion")
        if (message.version <= knownVersion) {
            return IncomingDecision(false, knownVersion, "staleVersion")
        }
        val reason = when {
            message.fromUin == selfUin -> "self"
            members.isNotEmpty() && message.fromUin !in members -> "senderNotMember"
            funcSwitch and clipboardSwitchBit == 0L -> "switchOff"
            message.type == WeChatPairing.CLIPBOARD_TYPE_IMAGE_ORI -> "legacyImageUnsupported"
            message.type !in setOf(
                WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI,
                WeChatPairing.CLIPBOARD_TYPE_TEXT_COS,
                WeChatPairing.CLIPBOARD_TYPE_IMAGE_COS,
            ) -> "type=${message.type}"
            message.binaryData.isEmpty() -> "empty"
            message.type == WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI &&
                message.binaryData.size > maxTextBytes -> {
                "invalidText bytes=${message.binaryData.size}"
            }
            message.type != WeChatPairing.CLIPBOARD_TYPE_TEXT_ORI &&
                message.binaryData.size > maxControlPayloadBytes -> {
                "payloadTooLarge bytes=${message.binaryData.size}"
            }
            else -> ""
        }
        return IncomingDecision(true, message.version, reason)
    }

    /** True while a clipboard write is the echo of our own remote apply. */
    fun shouldSuppress(
        value: String,
        now: Long,
        suppressed: String,
        suppressUntil: Long,
    ): Boolean = value == suppressed && now < suppressUntil

    /** True when the same local clipboard value was just sent. */
    fun shouldDedupSend(
        value: String,
        now: Long,
        lastSent: String,
        lastSentAt: Long,
        windowMs: Long,
    ): Boolean = value == lastSent && now - lastSentAt in 0..windowMs
}

/**
 * Generation gate for queued clipboard media work. Invalidating (config
 * change, clear or shutdown) cancels tasks captured for older generations.
 */
internal class MediaTaskGate {
    private var generation = 0L

    @Synchronized
    fun current(): Long = generation

    @Synchronized
    fun invalidate() {
        generation++
    }

    @Synchronized
    fun isCurrent(epoch: Long): Boolean = generation == epoch
}

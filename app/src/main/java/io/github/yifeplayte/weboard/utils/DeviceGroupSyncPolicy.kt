package io.github.yifeplayte.weboard.utils

import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing

/** Pure match-code polling decision, kept separate from coroutine/network work. */
internal sealed interface MatchCodeDecision {
    data object None : MatchCodeDecision
    data object Expired : MatchCodeDecision
    data class Reconfirm(val status: WeChatPairing.MatchCodeStatus) : MatchCodeDecision
    data class AutoBind(val status: WeChatPairing.MatchCodeStatus) : MatchCodeDecision
}

internal fun decideMatchCodeStatus(
    status: WeChatPairing.MatchCodeStatus?,
    handledBindId: String,
): MatchCodeDecision {
    if (status == null) return MatchCodeDecision.None
    if (status.status == 2) return MatchCodeDecision.Expired
    if (status.status == 1 && status.bindId.isNotBlank()) {
        if (status.showReconfirm) return MatchCodeDecision.Reconfirm(status)
        if (handledBindId != status.bindId) return MatchCodeDecision.AutoBind(status)
    }
    return MatchCodeDecision.None
}

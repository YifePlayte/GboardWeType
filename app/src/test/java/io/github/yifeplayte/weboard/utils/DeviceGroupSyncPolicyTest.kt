package io.github.yifeplayte.weboard.utils

import io.github.yifeplayte.weboard.hook.utils.cloud.WeChatPairing
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceGroupSyncPolicyTest {
    private fun status(
        status: Int,
        bindId: String = "bind-1",
        showReconfirm: Boolean = false,
    ) = WeChatPairing.MatchCodeStatus(
        status = status,
        bindId = bindId,
        peerName = "peer",
        showReconfirm = showReconfirm,
    )

    @Test
    fun decidesPollingTransitions() {
        assertEquals(MatchCodeDecision.None, decideMatchCodeStatus(null, ""))
        assertEquals(MatchCodeDecision.Expired, decideMatchCodeStatus(status(2), ""))
        assertEquals(MatchCodeDecision.None, decideMatchCodeStatus(status(0), ""))
        assertEquals(MatchCodeDecision.None, decideMatchCodeStatus(status(1, bindId = ""), ""))

        val auto = decideMatchCodeStatus(status(1), "")
        assertEquals("bind-1", (auto as MatchCodeDecision.AutoBind).status.bindId)
        assertEquals(MatchCodeDecision.None, decideMatchCodeStatus(status(1), "bind-1"))

        val reconfirm = decideMatchCodeStatus(
            status(1, bindId = "bind-2", showReconfirm = true),
            "bind-1",
        )
        assertEquals("bind-2", (reconfirm as MatchCodeDecision.Reconfirm).status.bindId)
        // Reconfirmation is still requested for an already handled bindId.
        val again = decideMatchCodeStatus(
            status(1, bindId = "bind-1", showReconfirm = true),
            "bind-1",
        )
        assertEquals("bind-1", (again as MatchCodeDecision.Reconfirm).status.bindId)
    }
}

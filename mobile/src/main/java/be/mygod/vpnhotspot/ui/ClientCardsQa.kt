package be.mygod.vpnhotspot.ui

import android.net.MacAddress
import androidx.compose.ui.text.AnnotatedString
import be.mygod.vpnhotspot.client.Client
import be.mygod.vpnhotspot.client.ClientAddressInfo
import be.mygod.vpnhotspot.client.ClientViewModel
import be.mygod.vpnhotspot.limits.OverAction
import be.mygod.vpnhotspot.limits.ResetRule
import be.mygod.vpnhotspot.room.ClientRecord
import be.mygod.vpnhotspot.room.ClientStats
import be.mygod.vpnhotspot.room.ClientStatsEntry
import be.mygod.vpnhotspot.room.TrafficStatsSource
import be.mygod.vpnhotspot.root.daemon.NeighbourState
import java.net.InetAddress

/**
 * Throwaway QA helper (lives only on the qa-0352-clients branch, never merged): shows fake
 * connected clients on the Clients tab so emulator screenshots can exercise the new card layout.
 * Enabled via the MainActivity intent extra "clients_qa_fake" = true.
 */
object ClientCardsQa {
    @Volatile
    var enabled: Boolean = false
        set(v) {
            field = v
            if (v) installStatsFakes()
        }

    private const val MAC_NO_QUOTA = "5a:f8:63:3f:8f:d7"
    private const val MAC_40 = "c2:80:d2:bc:55:bd"
    private const val MAC_94 = "e6:60:0c:a7:6e:ee"

    /** Fake traffic stats and quota states so the Stats sheet screenshots cover no quota, 40% and 94%. */
    private fun installStatsFakes() {
        val since = System.currentTimeMillis() - 34L * 3600 * 1000
        statsProvider = {
            ClientStats(listOf(
                ClientStatsEntry(TrafficStatsSource.IPV4, since,
                    sentPackets = 43_000, sentBytes = 25_299_000, receivedPackets = 43_800,
                    receivedBytes = 112_197_632),
                ClientStatsEntry(TrafficStatsSource.NAT66_TCP, since,
                    sentPackets = 520, sentBytes = 317_440, receivedPackets = 594, receivedBytes = 1_258_291),
            ))
        }
        statsQuotaProvider = { mac ->
            when (mac.lowercase()) {
                MAC_40 -> StatsQuota(5120L * 1024 * 1024, 2_147_483_648L, ResetRule.MONTHLY, OverAction.BLOCK, 32)
                MAC_94 -> StatsQuota(5120L * 1024 * 1024, 5_046_586_573L, ResetRule.MONTHLY,
                    OverAction.THROTTLE, 32)
                else -> null
            }
        }
    }

    private fun fakeClient(mac: String, iface: String, vararg ips: String): Client {
        val client = Client(MacAddress.fromString(mac), iface)
        for (ip in ips) {
            client.ip[InetAddress.getByName(ip)] = ClientAddressInfo(NeighbourState.NEIGHBOUR_STATE_VALID)
        }
        client.active = true
        return client
    }

    fun fakeRows(): List<ClientViewModel.ClientRowState> {
        val first = fakeClient("5a:f8:63:3f:8f:d7", "p2p-p2p0-6", "192.168.49.24", "fe80::58f8:63ff:fe3f:8fd7")
        val second = fakeClient("c2:80:d2:bc:55:bd", "p2p-p2p0-6", "192.168.49.21", "fe80::c080:d2ff:febc:55bd")
        val third = fakeClient("e6:60:0c:a7:6e:ee", "p2p-p2p0-6", "192.168.49.212", "fe80::e460:cff:fea7:6eee")
        return listOf(
            ClientViewModel.ClientRowState(
                first,
                ClientRecord(first.mac, macLookupPending = false),
                ClientViewModel.TrafficRate(0, 0),
            ),
            ClientViewModel.ClientRowState(
                second,
                ClientRecord(second.mac, macLookupPending = false),
                ClientViewModel.TrafficRate(0, 0),
            ),
            ClientViewModel.ClientRowState(
                third,
                ClientRecord(third.mac, nickname = AnnotatedString("Living room TV"), macLookupPending = false),
                ClientViewModel.TrafficRate(42, 0),
            ),
        )
    }
}

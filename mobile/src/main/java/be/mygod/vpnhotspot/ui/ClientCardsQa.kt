package be.mygod.vpnhotspot.ui

import android.net.MacAddress
import android.net.wifi.p2p.WifiP2pGroup
import androidx.compose.ui.text.AnnotatedString
import be.mygod.vpnhotspot.client.Client
import be.mygod.vpnhotspot.client.ClientAddressInfo
import be.mygod.vpnhotspot.client.ClientViewModel
import be.mygod.vpnhotspot.room.ClientRecord
import be.mygod.vpnhotspot.room.ClientStats
import be.mygod.vpnhotspot.room.ClientStatsEntry
import be.mygod.vpnhotspot.room.TrafficStatsSource
import be.mygod.vpnhotspot.root.daemon.NeighbourState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

/**
 * Throwaway QA helper (lives only on the qa-0352-clients branch, never merged): shows fake
 * connected clients on the Clients tab so emulator screenshots can exercise the new card layout.
 * Enabled via the MainActivity intent extra "clients_qa_fake" = true.
 */
object ClientCardsQa {
    @Volatile
    var enabled: Boolean = false

    private val statsCalls = AtomicInteger(0)

    fun enable() {
        enabled = true
        // Seed the fake clients' records, so Block/nickname writes have real rows to hit.
GlobalScope.launch(Dispatchers.IO) {
            val dao = be.mygod.vpnhotspot.room.AppDatabase.instance.clientRecordDao
            for (mac in listOf("5a:f8:63:3f:8f:d7", "c2:80:d2:bc:55:bd", "e6:60:0c:a7:6e:ee")) {
                try { dao.upsert(MacAddress.fromString(mac)) { } } catch (t: Throwable) {
                    timber.log.Timber.w(t, "QA fake client seed failed")
                }
            }
        }
        // Fake Status-sheet counters that grow with every query, so the emulator can verify the
        // sheet refreshes while it is open.
        statsProvider = {
            val n = statsCalls.incrementAndGet()
            ClientStats(listOf(
                ClientStatsEntry(
                    TrafficStatsSource.IPV4,
                    timestamp = System.currentTimeMillis(),
                    sentPackets = n * 1_000L,
                    sentBytes = n * 5L * 1024 * 1024,
                    receivedPackets = n * 2_000L,
                    receivedBytes = n * 9L * 1024 * 1024,
                ),
            ))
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

    /** Fake active Wi-Fi Direct group with a long BSSID, for Tethering page layout checks. */
    fun fakeRepeaterGroup(): WifiP2pGroup {
        val group = WifiP2pGroup()
        fun setField(name: String, value: Any?) {
            // hidden-API reflection can be blocked on emulators - never let a QA fake crash the app
            try {
                val field = WifiP2pGroup::class.java.getDeclaredField(name)
                field.isAccessible = true
                field.set(group, value)
            } catch (t: Throwable) {
                timber.log.Timber.w(t, "QA fake group: field %s not settable", name)
            }
        }
        setField("mNetworkName", "DIRECT-qa-LivingRoom")
        setField("mIsGroupOwner", true)
        setField("mInterface", "p2p0")
        setField("mFrequency", 2462)
        setField("interfaceAddress", byteArrayOf(
            0x8e.toByte(), 0x83.toByte(), 0xe1.toByte(), 0x85.toByte(), 0x49.toByte(), 0x7f.toByte()))
        return group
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

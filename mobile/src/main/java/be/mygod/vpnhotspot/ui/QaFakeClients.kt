package be.mygod.vpnhotspot.ui

import android.net.MacAddress
import be.mygod.vpnhotspot.client.Client
import be.mygod.vpnhotspot.client.ClientAddressInfo
import be.mygod.vpnhotspot.client.ClientViewModel
import be.mygod.vpnhotspot.room.ClientRecord
import be.mygod.vpnhotspot.root.daemon.NeighbourState
import java.net.InetAddress

/**
 * Throwaway QA helper (never for release): shows two fake connected clients on the Clients tab so
 * the nickname dialog can be exercised on the emulator. Enabled via MainActivity intent extra
 * "fake_clients".
 */
object QaFakeClients {
    @Volatile
    var enabled: Boolean = false

    private fun fakeClient(mac: String, iface: String, vararg ips: String): Client {
        val client = Client(MacAddress.fromString(mac), iface)
        for (ip in ips) {
            client.ip[InetAddress.getByName(ip)] = ClientAddressInfo(NeighbourState.NEIGHBOUR_STATE_VALID)
        }
        client.active = true
        return client
    }

    fun fakeRows(): List<ClientViewModel.ClientRowState> {
        val first = fakeClient("c2:80:d2:bc:55:bd", "p2p-p2p0-25", "192.168.49.21", "fe80::c080:d2ff:febc:55bd")
        val second = fakeClient("e6:60:0c:a7:6e:ee", "p2p-p2p0-25", "192.168.49.212", "fe80::e460:cff:fea7:6eee")
        return listOf(
            ClientViewModel.ClientRowState(
                first,
                ClientRecord(first.mac, macLookupPending = false),
                ClientViewModel.TrafficRate(0, 0),
            ),
            ClientViewModel.ClientRowState(
                second,
                ClientRecord(second.mac, macLookupPending = false),
                ClientViewModel.TrafficRate(12, 240),
            ),
        )
    }
}

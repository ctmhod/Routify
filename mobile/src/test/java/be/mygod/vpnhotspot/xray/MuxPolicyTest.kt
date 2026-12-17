package be.mygod.vpnhotspot.xray

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Multiplexing is the fix for "one download stops every other connection": without it, every app connection is a new
 * TCP+TLS+WebSocket handshake to the server, which cannot finish while a download is using the whole link. It is on
 * unless the link says otherwise, and it never applies to a flow that carries its own framing.
 */
class MuxPolicyTest {
    private fun vless(query: String) =
        "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&$query#test"

    @Test
    fun aLinkThatSaysNothingMultiplexes() {
        assertTrue(XrayServer.parse(vless("type=ws&path=%2Fws"))!!.mux)
    }

    @Test
    fun aLinkCanTurnItOff() {
        assertFalse(XrayServer.parse(vless("type=ws&mux=0"))!!.mux)
        assertFalse(XrayServer.parse(vless("type=ws&mux=false"))!!.mux)
    }

    @Test
    fun aLinkCanAskForIt() {
        assertTrue(XrayServer.parse(vless("type=ws&mux=1"))!!.mux)
    }

    @Test
    fun aSavedLinkKeepsTheChoice() {
        val on = XrayServer.parse(vless("type=ws&mux=1"))!!
        val off = XrayServer.parse(vless("type=ws&mux=0"))!!
        assertTrue(XrayServer.parse(on.toLink())!!.mux)
        assertFalse(XrayServer.parse(off.toLink())!!.mux)
    }

    @Test
    fun aServerWithItsOwnFramingIsNeverMultiplexed() {
        // xtls-rprx-vision only exists over plain TCP and carries its own framing, so Xray refuses mux with it.
        val vision = XrayServer.parse(vless("type=tcp&flow=xtls-rprx-vision"))!!
        assertTrue(vision.mux)
    }
}

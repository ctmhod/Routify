package be.mygod.vpnhotspot.limits

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A share is shaped with tc, which holds packets back instead of dropping them. These are the exact commands the app
 * runs on the hotspot interface, so a mistake here is a hotspot that stops working.
 */
class ShapingTest {
    private fun client(ip: String, down: Long, up: Long) = Shaping.Client(ip, down, up)

    @Test
    fun aShareBecomesAnHtbClassAndAFilter() {
        val script = Shaping.build("ap0", listOf(client("192.168.49.24", 500, 250)), withUpload = false)
        assertTrue(script.contains("tc qdisc replace dev ap0 root handle 10: htb default 9999"))
        assertTrue("everything without a share stays unlimited",
            script.contains("classid 10:9999 htb rate 10000000kbit"))
        // 500 kB/s is 4000 kbit/s, with two seconds of it as the burst.
        assertTrue(script.contains("classid 10:1 htb rate 4000kbit ceil 4000kbit burst 1000kb cburst 1000kb"))
        assertTrue(script.contains("filter replace dev ap0 parent 10: protocol ip prio 2 handle 1 " +
            "u32 match ip dst 192.168.49.24/32 flowid 10:1"))
        assertFalse("upload is only shaped when an ifb device is available", script.contains("mirred"))
    }

    @Test
    fun uploadIsRedirectedToTheIfbDevice() {
        val script = Shaping.build("ap0", listOf(client("192.168.49.24", 500, 250)), withUpload = true)
        assertTrue(script.contains("qdisc add dev ap0 handle ffff: ingress"))
        assertTrue(script.contains("filter replace dev ap0 parent ffff: protocol ip prio 2 handle 1 " +
            "u32 match ip src 192.168.49.24/32 action mirred egress redirect dev ifbroutify"))
        assertTrue(script.contains("classid 20:1 htb rate 2000kbit"))
    }

    @Test
    fun aDeviceWithNoShareIsNotTouched() {
        val script = Shaping.build("ap0", listOf(client("192.168.49.24", 0, 0)), withUpload = true)
        assertFalse("a device with no limit must not get a class", script.contains("flowid"))
        assertTrue("the unlimited default class is still there", script.contains("classid 10:9999"))
    }

    @Test
    fun aNewShareChangesRatesOnly() {
        // Re-dividing the line every few seconds must not rebuild the classes: that would throw away what is queued.
        val script = Shaping.updateRates("ap0", listOf(client("192.168.49.24", 800, 400)), withUpload = true)
        assertTrue(script.contains("class replace dev ap0 parent 10: classid 10:1 htb rate 6400kbit"))
        assertTrue(script.contains("class replace dev ifbroutify parent 20: classid 20:1 htb rate 3200kbit"))
        assertFalse("the qdisc must not be rebuilt for a new share", script.contains("qdisc replace"))
        assertFalse("the filters must not be rewritten for a new share", script.contains("filter replace"))
    }

    @Test
    fun stoppingGivesTheInterfaceBack() {
        val script = Shaping.clean("ap0")
        assertTrue(script.contains("tc qdisc del dev ap0 root handle 10:"))
        assertTrue(script.contains("tc qdisc del dev ap0 handle ffff: ingress"))
        assertTrue(Shaping.cleanIfb().contains("ip link del ifbroutify"))
    }
}

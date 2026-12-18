package be.mygod.vpnhotspot.limits

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A device's share is a guaranteed rate with the whole line as its ceiling, with fq_codel under it, so a device gets its
 * share when everyone is busy and borrows the rest when they are not. These are the exact commands the app runs on the
 * hotspot interface, so a mistake here is a hotspot that stops working.
 */
class ShapingTest {
    private fun client(ip: String, rate: Long, ceil: Long) = Shaping.Client(ip, rate, ceil, rate, ceil)

    @Test
    fun aShareBecomesAClassWithTheWholeLineAsItsCeiling() {
        // 800 kB/s line over two devices: each is guaranteed 400 and may use all 800.
        val script = Shaping.build("ap0", listOf(client("192.168.49.24", 400, 800)), 800, 800, withUpload = false)
        assertTrue(script.contains("tc qdisc replace dev ap0 root handle 10: htb default 9999"))
        assertTrue("everything outside the split stays unlimited",
            script.contains("classid 10:9999 htb rate 6400kbit ceil 6400kbit"))
        assertTrue("a guaranteed share with the whole line as the ceiling",
            script.contains("classid 10:1 htb rate 3200kbit ceil 6400kbit"))
        assertTrue("the device has its own queue, fq_codel where the kernel has it",
            script.contains("parent 10:1 handle 1: fq_codel") && script.contains("parent 10:1 handle 1: pfifo"))
        assertTrue(script.contains("filter add dev ap0 parent 10: protocol ip prio 2 " +
            "u32 match ip dst 192.168.49.24/32 flowid 10:1"))
        assertFalse("upload is only shaped when an ifb device is available", script.contains("mirred"))
    }

    @Test
    fun aDeviceWithItsOwnLimitIsHeldToIt() {
        val script = Shaping.build("ap0", listOf(client("192.168.49.24", 500, 500)), 5_000, 5_000, withUpload = false)
        assertTrue("its own limit is both the guarantee and the ceiling",
            script.contains("classid 10:1 htb rate 4000kbit ceil 4000kbit"))
    }

    @Test
    fun uploadIsRedirectedToTheIfbDevice() {
        val script = Shaping.build("ap0", listOf(client("192.168.49.24", 400, 800)), 800, 400, withUpload = true)
        assertTrue(script.contains("qdisc add dev ap0 handle ffff: ingress"))
        assertTrue(script.contains("filter del dev ap0 parent ffff:"))
        assertTrue(script.contains("filter add dev ap0 parent ffff: protocol ip prio 2 " +
            "u32 match ip src 192.168.49.24/32 action mirred egress redirect dev ifbroutify"))
        // The upload class mirrors the download one: 400 kB/s guaranteed, the whole 800 kB/s line as its ceiling.
        assertTrue(script.contains("classid 20:1 htb rate 3200kbit ceil 6400kbit"))
    }

    @Test
    fun aDeviceOutsideTheSplitIsNotTouched() {
        val script = Shaping.build("ap0", listOf(client("192.168.49.24", 0, 0)), 800, 800, withUpload = true)
        assertFalse("a device with no share must not get a class", script.contains("flowid"))
        assertTrue("the unlimited default class is still there", script.contains("classid 10:9999"))
    }

    @Test
    fun aNewShareChangesRatesOnly() {
        // The line is measured every few seconds; that must not rebuild the classes, which would throw away the queues.
        val script = Shaping.updateRates("ap0", listOf(client("192.168.49.24", 400, 800)), 800, 800, withUpload = true)
        assertTrue(script.contains("class replace dev ap0 parent 10: classid 10:1 htb rate 3200kbit ceil 6400kbit"))
        assertTrue("the default class follows the line", script.contains("classid 10:9999 htb rate 6400kbit"))
        assertFalse("the qdisc must not be rebuilt for a new share", script.contains("qdisc replace"))
        assertFalse("the filters must not be rewritten for a new share", script.contains("filter add"))
        assertFalse("the queues must survive", script.contains("fq_codel") || script.contains("pfifo"))
    }

    @Test
    fun stoppingGivesTheInterfaceBack() {
        val script = Shaping.clean("ap0")
        assertTrue(script.contains("tc qdisc del dev ap0 root handle 10:"))
        assertTrue(script.contains("tc qdisc del dev ap0 handle ffff: ingress"))
        assertTrue(Shaping.cleanIfb().contains("ip link del ifbroutify"))
    }
}

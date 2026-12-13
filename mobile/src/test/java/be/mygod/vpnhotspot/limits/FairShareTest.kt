package be.mygod.vpnhotspot.limits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FairShareTest {
    private val state = FairShare.State()

    /** Feeds one tick: every device moves [kb] kB/s down and nothing up. */
    private fun down(now: Long, vararg devices: Pair<String, Long>, managed: Set<String> = emptySet()) =
        FairShare.caps(state, now, devices.associate { (mac, kb) -> mac to FairShare.Cap(kb, 0) }, managed)

    @Test
    fun threeDevicesShareTheConnectionEqually() {
        // 30 Mbps is 3750 kB/s, and the three devices together are using all of it.
        val caps = down(0, "a" to 1250, "b" to 1250, "c" to 1250)
        assertEquals("every device is capped", 3, caps.size)
        val shares = caps.values.map { it.down }.distinct()
        assertEquals("every device gets the same cap", 1, shares.size)
        val cap = shares.single()
        assertTrue("a third of 3750 kB/s with headroom: $cap", cap in 1376..1408)
        assertTrue("the caps never add up to more than the connection", cap * 3 <= 3750 + 3 * FairShare.STEP_KB)
    }

    @Test
    fun aDeviceThatStopsUsingTheInternetGivesItsShareAway() {
        down(0, "a" to 1250, "b" to 1250, "c" to 1250)
        // b went quiet 31 seconds ago: it is not counted any more, so a and c split the whole connection.
        val caps = down(31_000, "a" to 1250, "b" to 0, "c" to 1250)
        assertFalse("the idle device gets no cap of its own", "b" in caps)
        assertEquals("two devices are left", 2, caps.size)
        assertTrue("half of the connection each: ${caps["a"]}", caps.getValue("a").down > 1800)
    }

    @Test
    fun aDeviceThatIsOnlyReadingAPageKeepsItsShare() {
        down(0, "a" to 1250, "b" to 1250)
        // 29 seconds without traffic: still counted, so a page that is being read does not lose its share.
        assertEquals("the quiet device is still counted", 2, down(29_000, "a" to 1250, "b" to 0).size)
    }

    @Test
    fun oneDeviceAloneIsNotHeldBack() {
        val caps = down(0, "a" to 2000)
        assertEquals("a single device may use the whole connection", 2000L, caps.getValue("a").down)
    }

    @Test
    fun nothingIsCappedBeforeAnythingIsMeasured() {
        assertTrue(FairShare.caps(state, 0, emptyMap(), emptySet()).isEmpty())
    }

    @Test
    fun aDeviceWithItsOwnLimitIsNotPartOfTheSplit() {
        val caps = down(0, "a" to 1000, "b" to 1000, managed = setOf("b"))
        assertEquals("only the device without a limit is in the split", 1, caps.size)
        assertFalse("b keeps the limit that was set for it", "b" in caps)
        assertEquals("a is alone, so it is not capped", 1000L, caps.getValue("a").down)
    }

    @Test
    fun theConnectionIsRememberedAndSlowlyForgotten() {
        down(0, "a" to 2000, "b" to 2000)
        // Two hours later the connection only delivers 1000 kB/s to each: the remembered 4000 kB/s has decayed.
        val caps = down(120 * 60_000, "a" to 1000, "b" to 1000)
        assertTrue("the old, faster connection is forgotten: ${caps["a"]}", caps.getValue("a").down < 1200)
    }

    @Test
    fun aVerySlowConnectionStillGivesEveryDeviceSomething() {
        val caps = down(0, "a" to 30, "b" to 30, "c" to 30)
        assertEquals(FairShare.MIN_CAP_KB, caps.getValue("a").down)
    }

    @Test
    fun uploadAndDownloadAreDividedSeparately() {
        val rates = mapOf(
            "a" to FairShare.Cap(1000, 100),
            "b" to FairShare.Cap(0, 300),
        )
        val caps = FairShare.caps(state, 0, rates, emptySet())
        // Both devices are downloading, only one of them is uploading.
        assertEquals("download split in two", 560L, caps.getValue("a").down)
        assertEquals("upload split in two", 224L, caps.getValue("a").up)
        assertEquals("the quiet direction is still capped for the other device", 560L, caps.getValue("b").down)
    }
}

package be.mygod.vpnhotspot.limits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The split is done by the queueing discipline; what is worked out here is the one number it cannot guess (how fast the
 * line is) and which devices are using it right now. It must never become a per-device ceiling: with one device using
 * the connection nothing is shaped at all, and the line's speed can always grow.
 */
class FairShareTest {
    private fun rates(vararg pairs: Pair<String, Long>) =
        pairs.associate { (mac, kb) -> mac to FairShare.Cap(kb, kb) }

    @Test
    fun noTrafficMeansNothingToDivide() {
        val state = FairShare.State()
        assertNull(FairShare.split(state, 1_000_000L, emptyMap()))
    }

    @Test
    fun oneDeviceIsReportedButNotDivided() {
        val state = FairShare.State()
        val split = FairShare.split(state, 1_005_000L, rates("aa" to 300))!!
        assertEquals(setOf("aa"), split.hosts)
        assertEquals("the line is what that device moved", 300L, split.lineDown)
        assertTrue("a single device is left alone by the caller", split.hosts.size == 1)
    }

    @Test
    fun theLineIsWhatTheDevicesMovedTogether() {
        val state = FairShare.State()
        val split = FairShare.split(state, 1_005_000L, rates("aa" to 400, "bb" to 400))!!
        assertEquals(setOf("aa", "bb"), split.hosts)
        assertEquals(800L, split.lineDown)
    }

    @Test
    fun aSmallFirstMeasurementNeverBecomesTheCeiling() {
        // A page measured a slow tick first; the download that follows must show the line's real speed.
        val state = FairShare.State()
        var now = 1_000_000L
        now += 5_000
        FairShare.split(state, now, rates("aa" to 20))
        now += 5_000
        assertEquals(6_000L, FairShare.split(state, now, rates("aa" to 6_000))!!.lineDown)
    }

    @Test
    fun theLineSpeedCanGrow() {
        val state = FairShare.State()
        var now = 1_000_000L
        var line = 0L
        repeat(6) {
            now += 5_000
            line = FairShare.split(state, now, rates("aa" to 1_000, "bb" to 1_000))!!.lineDown
        }
        assertTrue("the line's speed followed the traffic up", line >= 2_000)
    }

    @Test
    fun aLineThatGotSlowerIsFollowedDown() {
        val state = FairShare.State()
        var now = 1_000_000L
        now += 5_000
        val fast = FairShare.split(state, now, rates("aa" to 3_000, "bb" to 3_000))!!.lineDown
        repeat(24) {
            now += 5_000
            FairShare.split(state, now, rates("aa" to 100, "bb" to 100))
        }
        val slow = FairShare.split(state, now + 5_000, rates("aa" to 100, "bb" to 100))!!.lineDown
        assertTrue("the line followed the traffic down: $fast -> $slow", slow < fast)
        assertTrue("but not in one step: $slow", slow > fast / 2)
    }

    @Test
    fun aDeviceThatStoppedLeavesTheSplit() {
        val state = FairShare.State()
        var now = 1_000_000L
        now += 5_000
        assertEquals(2, FairShare.split(state, now, rates("aa" to 500, "bb" to 500))!!.hosts.size)
        now += FairShare.HOLD_MS + 5_000
        assertEquals(setOf("aa"), FairShare.split(state, now, rates("aa" to 500))!!.hosts)
    }

    @Test
    fun aVerySlowLineIsNotDivided() {
        // A few kB/s is a page loading, not a line to divide: shaping it would only hurt.
        val state = FairShare.State()
        assertNull(FairShare.split(state, 1_005_000L, rates("aa" to 4, "bb" to 4)))
    }
}

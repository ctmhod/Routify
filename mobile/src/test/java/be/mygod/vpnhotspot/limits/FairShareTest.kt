package be.mygod.vpnhotspot.limits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The split has to divide the line as it is now: one device keeps the whole line, two devices get half each, a device
 * that stops gives its share back, and the remembered speed of the line can always grow. Nothing may be locked to a
 * number that was measured once, which is what held every device at 150 kB/s before.
 */
class FairShareTest {
    private fun rates(vararg pairs: Pair<String, Long>) =
        pairs.associate { (mac, kb) -> mac to FairShare.Cap(kb, kb) }

    private fun step(state: FairShare.State, now: Long, r: Map<String, FairShare.Cap>,
                     managed: Set<String> = emptySet()) = FairShare.caps(state, now, r, managed)

    @Test
    fun aDeviceThatIsAloneIsNeverCapped() {
        val state = FairShare.State()
        var now = 1_000_000L
        repeat(5) {
            now += 5_000
            assertTrue(FairShare.caps(state, now, rates("aa" to 300), emptySet()).isEmpty())
        }
    }

    @Test
    fun aSmallFirstMeasurementNeverBecomesTheCeiling() {
        // A page measured a slow tick first; the download that follows must still get the whole line.
        val state = FairShare.State()
        var now = 1_000_000L
        now += 5_000
        FairShare.caps(state, now, rates("aa" to 20), emptySet())
        now += 5_000
        assertTrue(FairShare.caps(state, now, rates("aa" to 6_000), emptySet()).isEmpty())
    }

    @Test
    fun noTrafficMeansNoCap() {
        val state = FairShare.State()
        assertTrue(FairShare.caps(state, 1_000_000L, emptyMap(), emptySet()).isEmpty())
    }

    @Test
    fun twoDevicesGetHalfEach() {
        val state = FairShare.State()
        val caps = step(state, 1_005_000L, rates("aa" to 400, "bb" to 400))
        assertEquals(setOf("aa", "bb"), caps.keys)
        assertEquals("the split is equal", caps["aa"], caps["bb"])
        // The line did 800 kB/s, so each device is held to half of it (a little above, so the line can be measured).
        val share = caps["aa"]!!.down
        assertTrue("share $share should be half of 800", share in 400..500)
    }

    @Test
    fun aSteadyLineGivesASteadyShare() {
        // A share must not creep down on its own while the line stays the same.
        val state = FairShare.State()
        var now = 1_000_000L
        var first = 0L
        var last = 0L
        repeat(6) {
            now += 5_000
            last = FairShare.caps(state, now, rates("aa" to 300, "bb" to 300), emptySet())["aa"]!!.down
            if (first == 0L) first = last
        }
        assertEquals("the share stayed where it was", first, last)
    }

    @Test
    fun theShareGrowsWhenTheLineIsFaster() {
        // The devices keep filling the line, so the remembered speed has to follow it up instead of staying put.
        val state = FairShare.State()
        var now = 1_000_000L
        var share = 0L
        repeat(6) {
            now += 5_000
            val moved = if (share > 0L) share else 1_000L
            share = FairShare.caps(state, now, rates("aa" to moved, "bb" to moved), emptySet())["aa"]!!.down
        }
        assertTrue("the share grew as the devices kept filling the line: $share", share > 2_000)
    }

    @Test
    fun aLineThatGotSlowerIsFollowedDown() {
        val state = FairShare.State()
        var now = 1_000_000L
        now += 5_000
        val fast = FairShare.caps(state, now, rates("aa" to 3_000, "bb" to 3_000), emptySet())["aa"]!!.down
        // Two minutes of a line that only does 200 kB/s now.
        repeat(24) {
            now += 5_000
            FairShare.caps(state, now, rates("aa" to 100, "bb" to 100), emptySet())
        }
        val slow = FairShare.caps(state, now + 5_000, rates("aa" to 100, "bb" to 100), emptySet())["aa"]!!.down
        assertTrue("the share followed the line down: $fast -> $slow", slow < fast)
        assertTrue("but not in one step: $slow", slow > fast / 2)
    }

    @Test
    fun aDeviceThatStoppedGivesItsShareBack() {
        val state = FairShare.State()
        var now = 1_000_000L
        now += 5_000
        assertEquals(2, step(state, now, rates("aa" to 500, "bb" to 500)).size)
        // bb went quiet: after the hold it no longer takes a share, so aa is alone and keeps the whole line.
        now += FairShare.HOLD_MS + 5_000
        assertTrue(step(state, now, rates("aa" to 500)).isEmpty())
    }

    @Test
    fun aDeviceWithItsOwnLimitIsLeftOutOfTheSplit() {
        val state = FairShare.State()
        // Only "aa" is part of the split, so it is alone on the line and keeps the whole connection.
        assertTrue(step(state, 1_005_000L, rates("aa" to 300, "bb" to 300), setOf("bb")).isEmpty())
    }
}

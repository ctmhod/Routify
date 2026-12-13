package be.mygod.vpnhotspot.xray

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthGateTest {
    /** What a download in progress looks like: hundreds of KB moved since the last sample. */
    private val busy = 512L * 1024L

    @Test
    fun aBusyTunnelIsNeverDeclaredDead() {
        val gate = HealthGate(needed = 3)
        repeat(20) { assertFalse(gate.onSample(busy, failed = true)) }
        assertEquals(0, gate.count)
    }

    @Test
    fun aQuietTunnelNeedsThreeFailuresInARow() {
        val gate = HealthGate(needed = 3)
        assertFalse(gate.onSample(0, failed = true))
        assertFalse(gate.onSample(0, failed = true))
        assertTrue(gate.onSample(0, failed = true))
    }

    @Test
    fun oneAnswerClearsTheRun() {
        val gate = HealthGate(needed = 3)
        gate.onSample(0, failed = true)
        gate.onSample(0, failed = true)
        assertFalse(gate.onSample(0, failed = false))
        assertEquals(0, gate.count)
        assertFalse(gate.onSample(0, failed = true))
    }

    @Test
    fun trafficInTheMiddleOfARunStartsItOver() {
        val gate = HealthGate(needed = 3)
        gate.onSample(0, failed = true)
        gate.onSample(0, failed = true)
        assertFalse(gate.onSample(busy, failed = true))
        assertEquals(0, gate.count)
        assertFalse(gate.onSample(0, failed = true))
        assertFalse(gate.onSample(0, failed = true))
        assertTrue(gate.onSample(0, failed = true))
    }

    @Test
    fun aSlowTrickleStillCountsAsQuiet() {
        val gate = HealthGate(needed = 2)
        assertFalse(gate.onSample(4L * 1024L, failed = true))
        assertTrue(gate.onSample(4L * 1024L, failed = true))
    }

    @Test
    fun unknownTrafficKeepsTheOldBehaviour() {
        val gate = HealthGate(needed = 2)
        assertFalse(gate.onSample(-1, failed = true))
        assertTrue(gate.onSample(-1, failed = true))
    }
}

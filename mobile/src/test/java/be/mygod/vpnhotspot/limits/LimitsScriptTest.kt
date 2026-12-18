package be.mygod.vpnhotspot.limits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The counters and the block rules are all that iptables does now. A speed is never enforced by dropping packets:
 * dropping makes a connection slow down below its share, so speeds are shaped with tc (see [ShapingTest]).
 */
class LimitsScriptTest {
    private fun plan(ip: String, down: Long = 0, downCeil: Long = 0, up: Long = 0, upCeil: Long = 0,
                     drop: Boolean = false, dev: String = "") =
        LimitsEnforcer.Plan(ip, "aa:bb:cc:dd:ee:ff", down, downCeil, up, upCeil, drop, dev)

    @Test
    fun aDeviceWithNoLimitGetsNoDropRule() {
        val script = LimitsEnforcer.buildRebuild(listOf(plan("192.168.49.24")))
        assertFalse("a speed must not be enforced by dropping packets", script.contains("hashlimit"))
        assertFalse("nothing may be dropped for a device that has no limit", script.contains("-j DROP"))
        assertTrue(script.contains("-A routify_acct_in -s 192.168.49.24 -j RETURN"))
    }

    @Test
    fun aShapedDeviceGetsNoDropRuleEither() {
        val script = LimitsEnforcer.buildRebuild(listOf(
            plan("192.168.49.24", down = 512, downCeil = 512, up = 256, upCeil = 256),
        ))
        assertFalse("a speed limit is shaped, not dropped", script.contains("-j DROP"))
    }

    @Test
    fun blockedClientGetsDropRules() {
        val script = LimitsEnforcer.buildRebuild(listOf(plan("192.168.49.25", drop = true)))
        assertTrue(script.contains("-A routify_lim_in -s 192.168.49.25 -j DROP"))
        assertTrue(script.contains("-A routify_lim_out -d 192.168.49.25 -j DROP"))
    }

    @Test
    fun aBlockChangeOnlyRewritesTheBlockRules() {
        // Rebuilding the counting chains for a blocked device would throw away the bytes counted since the last read.
        val script = LimitsEnforcer.buildLimitUpdate(listOf(plan("192.168.49.24", drop = true)))
        assertTrue(script.contains("-F routify_lim_in"))
        assertTrue(script.contains("-F routify_lim_out"))
        assertTrue(script.contains("-A routify_lim_in -s 192.168.49.24 -j DROP"))
        assertFalse("the counting chains must survive a block", script.contains("routify_acct"))
        assertFalse("the chains must not be recreated", script.contains("-N routify_lim"))
    }

    @Test
    fun accountingRulesAlwaysPresent() {
        val script = LimitsEnforcer.buildRebuild(listOf(plan("192.168.49.24")))
        assertTrue(script.contains("-A routify_acct_in -s 192.168.49.24 -j RETURN"))
        assertTrue(script.contains("-A routify_acct_out -d 192.168.49.24 -j RETURN"))
        assertTrue(script.contains("-I PREROUTING 1 -j routify_lim_in"))
    }

    @Test
    fun thePlanCarriesTheInterfaceTheDeviceIsOn() {
        // Shaping has to go on the interface the device is actually on, which is the same one in both VPN and plain mode.
        assertEquals("ap0", plan("192.168.49.24", dev = "ap0").dev)
    }
}

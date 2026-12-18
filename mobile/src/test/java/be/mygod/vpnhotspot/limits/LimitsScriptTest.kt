package be.mygod.vpnhotspot.limits

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The counters and the block rules are all that iptables does now. A speed limit must never be a drop rule: dropping
 * makes a connection slow down below its share, so speeds are shaped with tc (see [ShapingTest]).
 */
class LimitsScriptTest {
    @Test
    fun aDeviceWithNoLimitGetsNoDropRule() {
        // Nothing set for a device means nothing enforced: only the counters.
        val script = LimitsEnforcer.buildRebuild(listOf(
            LimitsEnforcer.Plan("192.168.49.24", "aa:bb:cc:dd:ee:ff", 0, 0, false),
        ))
        assertFalse("a speed must not be enforced by dropping packets", script.contains("hashlimit"))
        assertFalse("nothing may be dropped for a device that has no limit", script.contains("-j DROP"))
        assertTrue(script.contains("-A routify_acct_in -s 192.168.49.24 -j RETURN"))
    }

    @Test
    fun aLimitedDeviceGetsNoDropRuleEither() {
        val script = LimitsEnforcer.buildRebuild(listOf(
            LimitsEnforcer.Plan("192.168.49.24", "aa:bb:cc:dd:ee:ff", 512, 256, false),
        ))
        assertFalse("a speed limit is shaped, not dropped", script.contains("-j DROP"))
    }

    @Test
    fun blockedClientGetsDropRules() {
        val script = LimitsEnforcer.buildRebuild(listOf(
            LimitsEnforcer.Plan("192.168.49.25", "11:22:33:44:55:66", 0, 0, true),
        ))
        assertTrue(script.contains("-A routify_lim_in -s 192.168.49.25 -j DROP"))
        assertTrue(script.contains("-A routify_lim_out -d 192.168.49.25 -j DROP"))
    }

    @Test
    fun aBlockChangeOnlyRewritesTheBlockRules() {
        // Rebuilding the counting chains for a blocked device would throw away the bytes counted since the last read.
        val script = LimitsEnforcer.buildLimitUpdate(listOf(
            LimitsEnforcer.Plan("192.168.49.24", "aa:bb:cc:dd:ee:ff", 0, 0, true),
        ))
        assertTrue(script.contains("-F routify_lim_in"))
        assertTrue(script.contains("-F routify_lim_out"))
        assertTrue(script.contains("-A routify_lim_in -s 192.168.49.24 -j DROP"))
        assertFalse("the counting chains must survive a block", script.contains("routify_acct"))
        assertFalse("the chains must not be recreated", script.contains("-N routify_lim"))
    }

    @Test
    fun accountingRulesAlwaysPresent() {
        val script = LimitsEnforcer.buildRebuild(listOf(
            LimitsEnforcer.Plan("192.168.49.24", "aa:bb:cc:dd:ee:ff", 0, 0, false),
        ))
        assertTrue(script.contains("-A routify_acct_in -s 192.168.49.24 -j RETURN"))
        assertTrue(script.contains("-A routify_acct_out -d 192.168.49.24 -j RETURN"))
        assertTrue(script.contains("-I PREROUTING 1 -j routify_lim_in"))
    }

    @Test
    fun thePlanCarriesTheInterfaceTheDeviceIsOn() {
        val plan = LimitsEnforcer.Plan("192.168.49.24", "aa:bb:cc:dd:ee:ff", 0, 0, false, "ap0")
        assertEquals("ap0", plan.dev)
    }
}

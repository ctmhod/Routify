package be.mygod.vpnhotspot.limits

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LimitsScriptTest {
    @Test
    fun speedLimitRuleCarriesExplicitBurst() {
        // Byte-mode hashlimit without --hashlimit-burst zeroes the kernel credit cap on
        // revisions 1/2 (kernels older than ~5.18), turning a speed limit into a full block.
        val script = LimitsEnforcer.buildRebuild(listOf(
            LimitsEnforcer.Plan("192.168.49.24", "aa:bb:cc:dd:ee:ff", 512, 256, false),
        ))
        assertTrue(script.contains("--hashlimit-above 512kb/s --hashlimit-burst 1024kb " +
                "--hashlimit-mode dstip"))
        assertTrue(script.contains("--hashlimit-above 256kb/s --hashlimit-burst 512kb " +
                "--hashlimit-mode srcip"))
    }

    @Test
    fun blockedClientGetsDropRules() {
        val script = LimitsEnforcer.buildRebuild(listOf(
            LimitsEnforcer.Plan("192.168.49.25", "11:22:33:44:55:66", 0, 0, true),
        ))
        assertTrue(script.contains("-A routify_lim_in -s 192.168.49.25 -j DROP"))
        assertTrue(script.contains("-A routify_lim_out -d 192.168.49.25 -j DROP"))
        assertFalse(script.contains("hashlimit"))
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
}

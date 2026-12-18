package be.mygod.vpnhotspot.limits

/**
 * A device's speed is shaped with tc, which holds packets back instead of dropping them, so a device that reaches its
 * share slows down without the connection seeing loss.
 *
 * What the device downloads is shaped on the way out of the hotspot interface with HTB. What it uploads comes in on the
 * same interface, where tc can only police (which drops), so it is redirected to an ifb device and shaped there.
 *
 * Only devices that have a share are touched: every other packet on the interface goes to an unlimited default class.
 * When tc or ifb is not available nothing is applied at all, so a device is left open rather than capped the wrong way.
 */
object Shaping {
    /** Class ids: 10: for download on the hotspot interface, 20: for upload on the ifb device. */
    internal const val DOWN_HANDLE = "10:"
    internal const val UP_HANDLE = "20:"
    internal const val INGRESS_HANDLE = "ffff:"
    /** Where every packet that has no share of its own goes: a class that never slows anything down. */
    internal const val DEFAULT_CLASS = "9999"
    internal const val IFB = "ifbroutify"
    private const val UNLIMITED_KBIT = 10_000_000L
    private const val TC = "tc"

    /** One device on one interface, with its share in kB/s; zero means that direction is not capped. */
    internal class Client(val ip: String, val down: Long, val up: Long)

    /** Reports what this device can do, and makes the ifb device when it can. */
    internal val PROBE_SCRIPT = """
        command -v $TC >/dev/null 2>&1 && echo TC_OK || echo NO_TC
        /system/bin/ip link add $IFB type ifb 2>/dev/null
        /system/bin/ip link set $IFB up 2>/dev/null
        [ -d /sys/class/net/$IFB ] && echo IFB_OK || echo NO_IFB
    """.trimIndent() + "\n"

    /** The up direction's own qdisc, so an ifb packet that has no share is not slowed down. */
    internal fun ensureScript(): String = buildString {
        append("$TC qdisc replace dev $IFB root handle $UP_HANDLE htb default $DEFAULT_CLASS 2>/dev/null\n")
        append("$TC class replace dev $IFB parent $UP_HANDLE classid $UP_HANDLE$DEFAULT_CLASS " +
            "htb rate ${UNLIMITED_KBIT}kbit ceil ${UNLIMITED_KBIT}kbit 2>/dev/null\n")
    }

    /** Rebuilds the shaping of [dev] for exactly [clients]: classes and filters are re-created, so nothing stale stays. */
    internal fun build(dev: String, clients: List<Client>, withUpload: Boolean): String = buildString {
        append("$TC qdisc replace dev $dev root handle $DOWN_HANDLE htb default $DEFAULT_CLASS 2>/dev/null\n")
        append("$TC class replace dev $dev parent $DOWN_HANDLE classid $DOWN_HANDLE$DEFAULT_CLASS " +
            "htb rate ${UNLIMITED_KBIT}kbit ceil ${UNLIMITED_KBIT}kbit 2>/dev/null\n")
        if (withUpload) append("$TC qdisc add dev $dev handle $INGRESS_HANDLE ingress 2>/dev/null\n")
        clients.forEachIndexed { index, c ->
            val n = index + 1
            if (c.down > 0) {
                append("$TC class replace dev $dev parent $DOWN_HANDLE classid $DOWN_HANDLE$n " +
                    "htb rate ${kbit(c.down)} ceil ${kbit(c.down)} burst ${burst(c.down)} " +
                    "cburst ${burst(c.down)} 2>/dev/null\n")
                append("$TC filter replace dev $dev parent $DOWN_HANDLE protocol ip prio 2 handle $n " +
                    "u32 match ip dst ${c.ip}/32 flowid $DOWN_HANDLE$n 2>/dev/null\n")
            }
            if (withUpload && c.up > 0) {
                append("$TC filter replace dev $dev parent $INGRESS_HANDLE protocol ip prio 2 handle $n " +
                    "u32 match ip src ${c.ip}/32 action mirred egress redirect dev $IFB 2>/dev/null\n")
                append("$TC class replace dev $IFB parent $UP_HANDLE classid $UP_HANDLE$n " +
                    "htb rate ${kbit(c.up)} ceil ${kbit(c.up)} burst ${burst(c.up)} " +
                    "cburst ${burst(c.up)} 2>/dev/null\n")
                append("$TC filter replace dev $IFB parent $UP_HANDLE protocol ip prio 2 handle $n " +
                    "u32 match ip dst ${c.ip}/32 flowid $UP_HANDLE$n 2>/dev/null\n")
            }
        }
    }

    /**
     * Changes only the rates of the devices that are already shaped. A new share every few seconds must not rebuild the
     * classes: that would throw away what is queued and break the filters that are already in place.
     */
    internal fun updateRates(dev: String, clients: List<Client>, withUpload: Boolean): String = buildString {
        clients.forEachIndexed { index, c ->
            val n = index + 1
            if (c.down > 0) {
                append("$TC class replace dev $dev parent $DOWN_HANDLE classid $DOWN_HANDLE$n " +
                    "htb rate ${kbit(c.down)} ceil ${kbit(c.down)} burst ${burst(c.down)} " +
                    "cburst ${burst(c.down)} 2>/dev/null\n")
            }
            if (withUpload && c.up > 0) {
                append("$TC class replace dev $IFB parent $UP_HANDLE classid $UP_HANDLE$n " +
                    "htb rate ${kbit(c.up)} ceil ${kbit(c.up)} burst ${burst(c.up)} " +
                    "cburst ${burst(c.up)} 2>/dev/null\n")
            }
        }
    }

    /** Removes everything Routify put on [dev]: the packets that were held back are released and the interface is back. */
    internal fun clean(dev: String): String = buildString {
        append("$TC qdisc del dev $dev root handle $DOWN_HANDLE 2>/dev/null\n")
        append("$TC qdisc del dev $dev handle $INGRESS_HANDLE ingress 2>/dev/null\n")
    }

    /** Removes the ifb device and its classes; used when the split is turned off. */
    internal fun cleanIfb(): String = buildString {
        append("$TC qdisc del dev $IFB root handle $UP_HANDLE 2>/dev/null\n")
        append("/system/bin/ip link del $IFB 2>/dev/null\n")
    }

    /** kB/s to the kbit/s that tc takes. */
    private fun kbit(kb: Long) = "${kb * 8}kbit"

    /** Two seconds of the rate, in kB, as the burst: enough for a full-speed TCP window without letting a short burst pass. */
    private fun burst(kb: Long) = "${kb * 2}kb"
}

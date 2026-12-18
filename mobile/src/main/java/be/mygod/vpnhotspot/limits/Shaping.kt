package be.mygod.vpnhotspot.limits

/**
 * Devices are shared out with tc on the hotspot interface: a class per device under HTB, with fq_codel under each class.
 *
 * A class has a guaranteed rate (its share of the line) and a ceiling of the whole line, so HTB hands a device its share
 * when everyone is busy and lets it borrow whatever the others are not using, at once, with no counting. fq_codel under
 * every class keeps each device's own queue short, so one device's burst cannot fill the queue the others wait in.
 *
 * Only devices that are part of the split, or that have a limit of their own, get a class: every other packet on the
 * interface goes to an unlimited default class. What a device downloads is shaped on the way out of the hotspot
 * interface; what it uploads comes in on that interface, where tc can only police (which drops), so it is redirected to
 * an ifb device and shaped there. When tc or ifb is not available nothing is applied at all.
 */
object Shaping {
    /** Class ids: 10: for download on the hotspot interface, 20: for upload on the ifb device. */
    internal const val DOWN_HANDLE = "10:"
    internal const val UP_HANDLE = "20:"
    internal const val INGRESS_HANDLE = "ffff:"
    /** Where every packet that is not part of the split goes: a class that never slows anything down. */
    internal const val DEFAULT_CLASS = "9999"
    internal const val IFB = "ifbroutify"
    private const val TC = "tc"
    private const val UNLIMITED_KBIT = 10_000_000L

    /**
     * One device on one interface, in kB/s: [down] is its guaranteed share (or its own limit) and [downCeil] the most it
     * may use when the line is otherwise quiet. Zero means that direction is not shaped.
     */
    internal class Client(val ip: String, val down: Long, val downCeil: Long, val up: Long, val upCeil: Long)

    /** Reports what this device can do, and makes the ifb device when it can. */
    internal val PROBE_SCRIPT = """
        command -v $TC >/dev/null 2>&1 && echo TC_OK || echo NO_TC
        /system/bin/ip link add $IFB type ifb 2>/dev/null
        /system/bin/ip link set $IFB up 2>/dev/null
        [ -d /sys/class/net/$IFB ] && echo IFB_OK || echo NO_IFB
    """.trimIndent() + "\n"

    /** The up direction's own qdisc, so an ifb packet that is not part of the split is not slowed down. */
    internal fun ensureScript(lineUp: Long): String = buildString {
        append("$TC qdisc replace dev $IFB root handle $UP_HANDLE htb default $DEFAULT_CLASS 2>/dev/null\n")
        append(defaultClass(IFB, UP_HANDLE, lineUp))
    }

    /** Rebuilds the shaping of [dev] for exactly [clients]: classes and filters are re-created, so nothing stale stays. */
    internal fun build(dev: String, clients: List<Client>, lineDown: Long, lineUp: Long,
                       withUpload: Boolean): String = buildString {
        append("$TC qdisc replace dev $dev root handle $DOWN_HANDLE htb default $DEFAULT_CLASS 2>/dev/null\n")
        append(defaultClass(dev, DOWN_HANDLE, lineDown))
        if (withUpload) {
            append("$TC qdisc add dev $dev handle $INGRESS_HANDLE ingress 2>/dev/null\n")
            // The ingress qdisc stays across a rebuild, so its filters are cleared first; the other filters go with the
            // qdisc that is re-created above.
            append("$TC filter del dev $dev parent $INGRESS_HANDLE 2>/dev/null\n")
        }
        clients.forEachIndexed { index, c ->
            val n = index + 1
            if (c.down > 0) {
                append(classRule(dev, DOWN_HANDLE, n, c.down, c.downCeil))
                append(leaf(dev, DOWN_HANDLE, n))
                append("$TC filter add dev $dev parent $DOWN_HANDLE protocol ip prio 2 " +
                    "u32 match ip dst ${c.ip}/32 flowid $DOWN_HANDLE$n 2>/dev/null\n")
            }
            if (withUpload && c.up > 0) {
                append("$TC filter add dev $dev parent $INGRESS_HANDLE protocol ip prio 2 " +
                    "u32 match ip src ${c.ip}/32 action mirred egress redirect dev $IFB 2>/dev/null\n")
                append(classRule(IFB, UP_HANDLE, n, c.up, c.upCeil))
                append(leaf(IFB, UP_HANDLE, n))
                append("$TC filter add dev $IFB parent $UP_HANDLE protocol ip prio 2 " +
                    "u32 match ip dst ${c.ip}/32 flowid $UP_HANDLE$n 2>/dev/null\n")
            }
        }
    }

    /**
     * Changes only the rates of the devices that are already shaped. A line that is measured faster, or a device that
     * starts or stops using the connection, must not rebuild the classes: that would throw away what is queued.
     */
    internal fun updateRates(dev: String, clients: List<Client>, lineDown: Long, lineUp: Long,
                             withUpload: Boolean): String = buildString {
        append(classRule(dev, DOWN_HANDLE, DEFAULT_CLASS.toInt(), lineDown, lineDown))
        clients.forEachIndexed { index, c ->
            val n = index + 1
            if (c.down > 0) append(classRule(dev, DOWN_HANDLE, n, c.down, c.downCeil))
            if (withUpload && c.up > 0) append(classRule(IFB, UP_HANDLE, n, c.up, c.upCeil))
        }
    }

    /** Removes everything Routify put on [dev]: what was held back is released and the interface is back. */
    internal fun clean(dev: String): String = buildString {
        append("$TC qdisc del dev $dev root handle $DOWN_HANDLE 2>/dev/null\n")
        append("$TC qdisc del dev $dev handle $INGRESS_HANDLE ingress 2>/dev/null\n")
    }

    /** Removes the ifb device and its classes; used when the split is turned off. */
    internal fun cleanIfb(): String = buildString {
        append("$TC qdisc del dev $IFB root handle $UP_HANDLE 2>/dev/null\n")
        append("/system/bin/ip link del $IFB 2>/dev/null\n")
    }

    /**
     * The device's own queue under its class. fq_codel keeps it short, which is what a busy device needs; a kernel
     * without it gets a plain queue instead, because the class is what shares the line and must always have one.
     */
    private fun leaf(dev: String, handle: String, n: Int): String =
        "$TC qdisc replace dev $dev parent $handle$n handle $n: fq_codel 2>/dev/null || " +
            "$TC qdisc replace dev $dev parent $handle$n handle $n: pfifo limit 200 2>/dev/null\n"

    /** The class that carries everything not in the split: as fast as the line, so it never slows anything down. */
    private fun defaultClass(dev: String, handle: String, line: Long): String =
        "$TC class replace dev $dev parent $handle classid $handle$DEFAULT_CLASS " +
            "htb rate ${kbit(line)} ceil ${kbit(line)} 2>/dev/null\n"

    /** A device's class: [rate] is what it is guaranteed, [ceil] the most it may take when the line is quiet. */
    private fun classRule(dev: String, handle: String, n: Int, rate: Long, ceil: Long): String =
        "$TC class replace dev $dev parent $handle classid $handle$n " +
            "htb rate ${kbit(rate)} ceil ${kbit(ceil)} burst ${burst(rate)} cburst ${burst(ceil)} 2>/dev/null\n"

    /** kB/s to the kbit/s that tc takes. */
    private fun kbit(kb: Long) = "${kb * 8}kbit"

    /** Two seconds of the rate, in kB, as the burst: enough for a full-speed TCP window without letting a burst pass. */
    private fun burst(kb: Long) = "${(if (kb > 0) kb else 1) * 2}kb"
}

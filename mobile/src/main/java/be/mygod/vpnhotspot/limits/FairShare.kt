package be.mygod.vpnhotspot.limits

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.pow

/**
 * Routify shares the connection between the devices that are using it. It is off by default: with nothing turned on, a
 * device gets the whole connection.
 *
 * When it is on, every device that is using the internet gets an equal share of what the line can do right now, and the
 * share is re-divided every few seconds: a device that starts using the connection takes its share at once, a device
 * that stops gives it back at once, and a line that gets faster gives everyone more. One device on its own is never
 * capped, because there is nothing to divide.
 *
 * The speed of the line is measured, not configured. It is what the devices together moved in the last tick, remembered
 * for a minute so that a quiet moment does not take everyone's share away, and it can always rise: the shares sit a
 * little above an exact split ([HEADROOM]), so devices that are filling the line show how much more it can do, and the
 * remembered speed follows them up. Nothing is ever locked to a number measured once.
 */
object FairShare {
    /** A device counts as using the internet while it moves at least this much in one tick (kB/s). */
    const val ACTIVE_KB = 8L
    /** How long a device keeps counting after the last traffic it moved, so a device reading a page keeps its share. */
    const val HOLD_MS = 6_000L
    /** The smallest share a device can get, so a slow line never leaves a device effectively dead. */
    const val MIN_CAP_KB = 64L
    /** The shares sit this much above an exact split, which is what lets the measured speed of the line grow. */
    const val HEADROOM = 1.15
    /** Shares are rounded up to this step (kB/s), so measurement noise does not rewrite the classes on every tick. */
    const val STEP_KB = 16L
    /** The remembered speed of the line loses this fraction per minute, so a line that got slower is followed down. */
    const val DECAY_PER_MINUTE = 0.90

    /** A share for one device, in kB/s; zero means that direction is not capped. */
    data class Cap(val down: Long, val up: Long)

    /** What Routify has learned about the line so far, and which devices were using it a moment ago. */
    class State {
        var capacityDown = 0.0
        var capacityUp = 0.0
        var sampledAt = -1L
        val lastActive = HashMap<String, Long>()

        fun reset() {
            capacityDown = 0.0
            capacityUp = 0.0
            sampledAt = -1L
            lastActive.clear()
        }
    }

    /**
     * The shares for the devices that are using the internet right now, or an empty map when there is nothing to divide
     * (no measurement yet, no device using the connection, or only one).
     *
     * @param rates what each client moved in the last tick, in kB/s, keyed by MAC (lowercase)
     * @param managed clients that already have a limit of their own: they keep it and are not part of the split
     */
    fun caps(state: State, now: Long, rates: Map<String, Cap>, managed: Set<String>): Map<String, Cap> {
        var aggregateDown = 0L
        var aggregateUp = 0L
        for ((mac, r) in rates) {
            if (mac in managed) continue
            aggregateDown += r.down
            aggregateUp += r.up
        }
        val elapsed = if (state.sampledAt < 0L) 0L else (now - state.sampledAt).coerceAtLeast(0L)
        val decay = if (elapsed > 0L) DECAY_PER_MINUTE.pow(elapsed / 60_000.0) else 1.0
        // What the line delivered just now, and never less than it delivered a moment ago (until the minute runs out).
        state.capacityDown = max(aggregateDown.toDouble(), state.capacityDown * decay)
        state.capacityUp = max(aggregateUp.toDouble(), state.capacityUp * decay)
        state.sampledAt = now
        for ((mac, r) in rates) {
            if (mac !in managed && r.down + r.up >= ACTIVE_KB) state.lastActive[mac] = now
        }
        state.lastActive.entries.removeAll { now - it.value > HOLD_MS }
        val count = state.lastActive.size
        // One device is not a split: it gets the whole line, and what it moves is how the line is measured.
        if (count <= 1) return emptyMap()
        // Nothing measured yet: a share would be a guess, so the connection stays open instead.
        if (state.capacityDown <= 0.0 && state.capacityUp <= 0.0) return emptyMap()
        val result = HashMap<String, Cap>(count)
        for (mac in state.lastActive.keys) {
            result[mac] = Cap(share(state.capacityDown, count), share(state.capacityUp, count))
        }
        return result
    }

    /** One device's share of a line that delivered [capacity] kB/s, in kB/s; zero when nothing was measured. */
    private fun share(capacity: Double, count: Int): Long {
        if (capacity <= 0.0) return 0
        val per = capacity / count * HEADROOM
        return max((ceil(per / STEP_KB) * STEP_KB).toLong(), MIN_CAP_KB)
    }
}

package be.mygod.vpnhotspot.limits

import kotlin.math.max
import kotlin.math.pow

/**
 * Routify shares the connection between the devices that are using it. It is off by default: with nothing turned on, a
 * device gets the whole connection.
 *
 * The sharing itself is done by the queueing discipline on the hotspot interface, not by this object: every device gets
 * its own class with a guaranteed share and may use the whole line when the others are quiet, so a share that nobody is
 * using goes to whoever needs it, at once, with no counting. What this object works out is the one number the queueing
 * needs and cannot guess: how fast the line is, and which devices are using it right now.
 *
 * The speed of the line is what the devices together moved in the last tick, remembered for a minute so a quiet moment
 * does not shrink it, and it can always rise, because the classes let a device borrow above its share and show how much
 * more the line can do. It is never a per-device ceiling, and with a single device using the connection nothing is
 * shaped at all.
 */
object FairShare {
    /** A device counts as using the internet while it moves at least this much in one tick (kB/s). */
    const val ACTIVE_KB = 8L
    /** How long a device keeps counting after the last traffic it moved, so a device reading a page keeps its share. */
    const val HOLD_MS = 6_000L
    /** The remembered speed of the line loses this fraction per minute, so a line that got slower is followed down. */
    const val DECAY_PER_MINUTE = 0.90
    /** Below this the line is too slow for a share to mean anything, so nothing is shaped. */
    const val MIN_LINE_KB = 32L

    /** A share for one device, in kB/s, as measured by Routify's own counters. */
    data class Cap(val down: Long, val up: Long)

    /** What the line is doing and who is using it. */
    data class Split(val lineDown: Long, val lineUp: Long, val hosts: Set<String>)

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
     * How fast the line is and which devices are using it, or null when there is nothing to divide: no measurement yet,
     * or no device using the connection.
     *
     * @param rates what each client moved in the last tick, in kB/s, keyed by MAC (lowercase); devices with a limit of
     * their own are not passed in, because they are not part of the split
     */
    fun split(state: State, now: Long, rates: Map<String, Cap>): Split? {
        var movedDown = 0L
        var movedUp = 0L
        for (r in rates.values) {
            movedDown += r.down
            movedUp += r.up
        }
        val elapsed = if (state.sampledAt < 0L) 0L else (now - state.sampledAt).coerceAtLeast(0L)
        val decay = if (elapsed > 0L) DECAY_PER_MINUTE.pow(elapsed / 60_000.0) else 1.0
        // What the line delivered just now, and never less than it delivered a moment ago (until the minute runs out).
        state.capacityDown = max(movedDown.toDouble(), state.capacityDown * decay)
        state.capacityUp = max(movedUp.toDouble(), state.capacityUp * decay)
        state.sampledAt = now
        for ((mac, r) in rates) if (r.down + r.up >= ACTIVE_KB) state.lastActive[mac] = now
        state.lastActive.entries.removeAll { now - it.value > HOLD_MS }
        if (state.lastActive.isEmpty()) return null
        // Nothing measured yet: a share would be a guess, so the connection stays open instead.
        if (state.capacityDown < MIN_LINE_KB && state.capacityUp < MIN_LINE_KB) return null
        return Split(state.capacityDown.toLong(), state.capacityUp.toLong(), state.lastActive.keys.toSet())
    }
}

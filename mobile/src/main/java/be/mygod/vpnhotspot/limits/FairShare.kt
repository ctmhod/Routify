package be.mygod.vpnhotspot.limits

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Routify shares the connection fairly between the devices that are using it.
 *
 * Every device that is using the internet gets an equal share of what the connection can do, so one device
 * downloading cannot stop the others: with three devices using the internet, each is held to a third of the speed the
 * connection has shown. A device that is not using the internet is not counted, so its share goes to the devices that
 * are using it, and nobody gets a fixed limit of their own.
 *
 * The speed of the connection is never configured anywhere: Routify measures what the connection actually delivered
 * and remembers the highest value it saw, losing one percent a minute so that a connection that has become slower is
 * noticed. Until there is something to divide (no traffic measured yet) no cap is set at all.
 *
 * The cap is a ceiling, not a reservation: capping the devices that are using the internet at an equal share is what
 * keeps one of them from filling the whole connection.
 */
object FairShare {
    /** A device counts as using the internet while it moves at least this much in one tick (kB/s). */
    const val ACTIVE_KB = 8L
    /** How long a device keeps counting after the last traffic it moved, so a device that is reading a page is not dropped. */
    const val HOLD_MS = 30_000L
    /** The smallest cap any device can get, so a slow connection never leaves a device effectively dead. */
    const val MIN_CAP_KB = 64L
    /** A drop-based cap delivers a little less than its rate, so the cap sits this much above the equal share. */
    const val HEADROOM = 1.10
    /** Caps are rounded down to this step (kB/s), so measurement noise does not rewrite the rules on every tick. */
    const val STEP_KB = 16L
    /** The remembered speed of the connection loses this fraction per minute without a better measurement. */
    const val DECAY_PER_MINUTE = 0.99

    /** A cap for one device, in kB/s; zero means that direction is not capped. */
    data class Cap(val down: Long, val up: Long)

    /** What Routify has learned about the connection so far, and which devices were using it recently. */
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
     * The caps for the devices that are using the internet right now, or an empty map when there is nothing to
     * divide yet (no traffic measured, or no device using the connection).
     *
     * @param rates what each client moved in the last tick, in kB/s, keyed by MAC (lowercase)
     * @param managed clients that already have a limit of their own: they keep it and are not part of the fair split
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
        state.capacityDown = max(state.capacityDown * decay, aggregateDown.toDouble())
        state.capacityUp = max(state.capacityUp * decay, aggregateUp.toDouble())
        state.sampledAt = now
        for ((mac, r) in rates) {
            if (mac !in managed && r.down + r.up >= ACTIVE_KB) state.lastActive[mac] = now
        }
        state.lastActive.entries.removeAll { now - it.value > HOLD_MS }
        val count = state.lastActive.size
        if (count == 0 || (state.capacityDown <= 0.0 && state.capacityUp <= 0.0)) return emptyMap()
        val result = HashMap<String, Cap>(count)
        for (mac in state.lastActive.keys) {
            result[mac] = Cap(cap(state.capacityDown, count), cap(state.capacityUp, count))
        }
        return result
    }

    /** One device's share of a connection that delivered [capacity] kB/s, rounded and never above the connection. */
    private fun cap(capacity: Double, count: Int): Long {
        if (capacity <= 0.0) return 0
        // Rounded up to the step, never down: a cap below the speed the connection has just delivered would
        // throttle a device that is doing nothing wrong. Never above that speed either, which would be pointless.
        val stepped = ceil(capacity / count * HEADROOM / STEP_KB) * STEP_KB
        return max(min(stepped, capacity).toLong(), MIN_CAP_KB)
    }
}

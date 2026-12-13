package be.mygod.vpnhotspot.xray

/**
 * Decides when a failed tunnel check really means the tunnel is dead.
 *
 * A check only means something while the tunnel is quiet. During a download the link is full, so a small test
 * request can take longer than its own timeout, and that says nothing about the tunnel. So a failure counts only
 * when no real traffic moved since the previous sample, and only [needed] quiet failures in a row are enough to act.
 *
 * [moved] is how many bytes the phone moved since the previous sample, or a negative number when the system does not
 * report it; an unknown amount keeps the old behaviour and counts the failure.
 */
internal class HealthGate(private val needed: Int = 3, private val busyBytes: Long = DEFAULT_BUSY_BYTES) {
    companion object {
        /** More than this much traffic in ten seconds means a download is running, not an idle tunnel. */
        const val DEFAULT_BUSY_BYTES = 256L * 1024L
    }

    private var quietFails = 0

    /** How many quiet failures have happened in a row so far. */
    val count: Int get() = quietFails

    /** One sample. Returns true when the tunnel should be treated as dead. */
    fun onSample(moved: Long, failed: Boolean): Boolean {
        quietFails = if (failed && (moved < 0 || moved < busyBytes)) quietFails + 1 else 0
        return quietFails >= needed
    }

    fun reset() { quietFails = 0 }
}

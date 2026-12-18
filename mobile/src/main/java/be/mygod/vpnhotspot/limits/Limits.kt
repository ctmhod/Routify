package be.mygod.vpnhotspot.limits

import android.os.Parcelable
import be.mygod.librootkotlinx.RootCommand
import be.mygod.librootkotlinx.RootCommandNoResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import be.mygod.vpnhotspot.App.Companion.app
import be.mygod.vpnhotspot.room.AppDatabase
import be.mygod.vpnhotspot.root.RootManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.parcelize.Parcelize
import org.json.JSONObject
import timber.log.Timber
import java.util.Calendar

enum class ResetRule(val label: String) {
    HOURLY("Every hour"),
    DAILY("Every day"),
    WEEKLY("Every week"),
    MONTHLY("Every month"),
}

enum class OverAction(val label: String) {
    BLOCK("Block the device"),
    THROTTLE("Slow to 32 kB/s"),
}

/** Default slow-down speed (kB/s) used when a device override picks "Slow to" without its own value. */
const val DEFAULT_THROTTLE_KB = 32L

/** Values of 0 mean "no limit". Speeds are in kilobytes per second, quota in megabytes. */
data class Defaults(
    val down: Long = 0,
    val up: Long = 0,
    val quota: Long = 0,
    val rule: ResetRule = ResetRule.MONTHLY,
    val action: OverAction = OverAction.BLOCK,
    /** Speed (kB/s) devices are slowed to when "Slow to" is the action and they have no value of their own. */
    val throttle: Long = DEFAULT_THROTTLE_KB,
)

/** Null fields mean "use the default from Settings"; null throttle means the built-in 32 kB/s. */
data class LimitOverride(
    val down: Long? = null,
    val up: Long? = null,
    val quota: Long? = null,
    val rule: ResetRule? = null,
    val action: OverAction? = null,
    val throttle: Long? = null,
) {
    val isEmpty get() = down == null && up == null && quota == null && rule == null && action == null &&
            throttle == null
}

data class Usage(val base: Long, val start: Long)

object LimitsStore {
    private const val KEY_DEFAULTS = "routify.limits.defaults"
    private const val KEY_CLIENTS = "routify.limits.clients"
    private const val KEY_USAGE = "routify.limits.usage"
    private const val KEY_FAIR = "routify.limits.fair"

    private fun JSONObject.longOrNull(key: String): Long? = if (has(key) && !isNull(key)) getLong(key) else null
    private inline fun <reified E : Enum<E>> JSONObject.enumOrNull(key: String): E? =
        if (has(key) && !isNull(key)) enumValues<E>().firstOrNull { it.name == getString(key) } else null

    private fun readObject(key: String): JSONObject = try {
        JSONObject(app.pref.getString(key, null) ?: "{}")
    } catch (e: Exception) {
        Timber.w(e)
        JSONObject()
    }

    @Synchronized
    fun defaults(): Defaults {
        val o = readObject(KEY_DEFAULTS)
        return Defaults(
            down = o.longOrNull("down") ?: 0,
            up = o.longOrNull("up") ?: 0,
            quota = o.longOrNull("quota") ?: 0,
            rule = o.enumOrNull<ResetRule>("rule") ?: ResetRule.MONTHLY,
            action = o.enumOrNull<OverAction>("action") ?: OverAction.BLOCK,
            throttle = o.longOrNull("throttle")?.takeIf { it > 0 } ?: DEFAULT_THROTTLE_KB,
        )
    }

    @Synchronized
    fun setDefaults(d: Defaults) {
        val o = JSONObject().put("down", d.down).put("up", d.up).put("quota", d.quota)
            .put("rule", d.rule.name).put("action", d.action.name).put("throttle", d.throttle)
        app.pref.edit().putString(KEY_DEFAULTS, o.toString()).apply()
    }

    @Synchronized
    fun clientOverride(mac: String): LimitOverride {
        val o = readObject(KEY_CLIENTS).optJSONObject(mac) ?: return LimitOverride()
        return LimitOverride(
            down = o.longOrNull("down"),
            up = o.longOrNull("up"),
            quota = o.longOrNull("quota"),
            rule = o.enumOrNull<ResetRule>("rule"),
            action = o.enumOrNull<OverAction>("action"),
            throttle = o.longOrNull("throttle"),
        )
    }

    @Synchronized
    fun setOverride(mac: String, v: LimitOverride) {
        val all = readObject(KEY_CLIENTS)
        if (v.isEmpty) all.remove(mac) else {
            val o = JSONObject()
            v.down?.let { o.put("down", it) }
            v.up?.let { o.put("up", it) }
            v.quota?.let { o.put("quota", it) }
            v.rule?.let { o.put("rule", it.name) }
            v.action?.let { o.put("action", it.name) }
            v.throttle?.let { o.put("throttle", it) }
            all.put(mac, o)
        }
        app.pref.edit().putString(KEY_CLIENTS, all.toString()).apply()
    }

    @Synchronized
    fun overrideMacs(): Set<String> {
        val all = readObject(KEY_CLIENTS)
        val result = LinkedHashSet<String>()
        val keys = all.keys()
        while (keys.hasNext()) result.add(keys.next())
        return result
    }

    /**
     * Fair sharing is off by default: no device is capped until the user turns it on. When it is on, the devices that
     * are using the internet split the line between them, and a device that is on its own is never capped.
     */
    @Synchronized
    fun fairShare(): Boolean = app.pref.getBoolean(KEY_FAIR, false)

    @Synchronized
    fun setFairShare(enabled: Boolean) {
        app.pref.edit().putBoolean(KEY_FAIR, enabled).apply()
    }

    @Synchronized
    fun usage(mac: String): Usage? {
        val o = readObject(KEY_USAGE).optJSONObject(mac) ?: return null
        return Usage(o.getLong("base"), o.getLong("start"))
    }

    @Synchronized
    fun setUsage(mac: String, u: Usage) {
        val all = readObject(KEY_USAGE)
        all.put(mac, JSONObject().put("base", u.base).put("start", u.start))
        app.pref.edit().putString(KEY_USAGE, all.toString()).apply()
    }

    class Effective(val down: Long, val up: Long, val quota: Long, val rule: ResetRule, val action: OverAction,
                    val throttle: Long)

    fun effective(mac: String): Effective {
        val d = defaults()
        val o = clientOverride(mac)
        return Effective(o.down ?: d.down, o.up ?: d.up, o.quota ?: d.quota, o.rule ?: d.rule, o.action ?: d.action,
            o.throttle ?: d.throttle)
    }
}

@Parcelize
data class RunShell(val script: String) : RootCommandNoResult {
    override suspend fun execute(): Parcelable? = withContext(Dispatchers.IO) {
        val process = ProcessBuilder("/system/bin/sh", "-c", script).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        val code = process.waitFor()
        if (code != 0) Timber.w("Routify limits script exited with $code: $output")
        null
    }
}

@Parcelize
data class ShellText(val text: String) : Parcelable

@Parcelize
data class RunShellText(val script: String) : RootCommand<ShellText> {
    override suspend fun execute(): ShellText = withContext(Dispatchers.IO) {
        val process = ProcessBuilder("/system/bin/sh", "-c", script).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor()
        ShellText(output)
    }
}

/**
 * Routify counts and limits each hotspot client itself, in the iptables mangle table. The mangle hooks see every packet
 * of a client, also the traffic Xray takes over with redirect rules, which never passes the plain forward path that the
 * original traffic counters and the old limit rules used. Upload is counted/limited by source address on the way in,
 * download by destination address on the way out. IPv4 only, needs root.
 */
object LimitsEnforcer {
    class Rate(val send: Long, val receive: Long)

    private const val TICK_MS = 20_000L
    private const val FAST_TICK_MS = 2_000L
    /** Fair sharing re-divides the line as devices start and stop using it, so it needs a shorter tick. */
    private const val FAIR_TICK_MS = 5_000L
    private const val MB = 1024L * 1024L
    private const val KEY_TOTALS = "routify.acct.totals"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val kick = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    private var knownMacs: Set<String> = emptySet()
    /** True while the Clients screen is open: numbers refresh every 2 seconds instead of every 20. */
    @Volatile
    var visible = false
        set(v) { field = v; if (v) kick.trySend(Unit) }

    private val ratesState = MutableStateFlow<Map<String, Rate>>(emptyMap())
    /** Live speed per client MAC (lowercase), measured by Routify's own counters. Empty when root is not available. */
    val rates: StateFlow<Map<String, Rate>> get() = ratesState

    private var lastRead = 0L
    private var failed = false
    private var installedSig: String? = null
    private var installedIps: Map<String, String> = emptyMap()
    /** Which clients are blocked right now, kept apart from the client list so a block does not reset the counters. */
    private var installedDropSig: String? = null
    /** Whether tc was found on this device, and whether it can shape upload too. Asked once. */
    private var shapingChecked = false
    private var tcAvailable = false
    private var ifbAvailable = false
    /** The devices that have shaped clients on them now, and what was installed on each. */
    private var shapedDevs: Set<String> = emptySet()
    private var shapedSig: String? = null
    private var shapedRateSig: String? = null
    private val fair = FairShare.State()
    private var totals: MutableMap<String, LongArray>? = null

    fun updateClients(macs: Collection<String>) {
        val newMacs = macs.map { it.lowercase() }.toSet()
        if (newMacs != knownMacs) {
            knownMacs = newMacs
            requestUpdate()
        }
    }

    fun requestUpdate() {
        kick.trySend(Unit)
    }

    @Synchronized
    fun ensureRunning() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (true) {
                try {
                    tick()
                    failed = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w(e)
                    ratesState.value = emptyMap()
                    failed = true
                }
                // Without root every attempt fails: try again only every 5 minutes (or when something changes).
                val interval = if (failed) 300_000L else if (visible) FAST_TICK_MS
                    else if (LimitsStore.fairShare() && installedIps.isNotEmpty()) FAIR_TICK_MS else TICK_MS
                withTimeoutOrNull(interval) { kick.receive() }
            }
        }
    }

    @Synchronized
    private fun loadTotals(): MutableMap<String, LongArray> = totals ?: run {
        val m = HashMap<String, LongArray>()
        try {
            val o = JSONObject(app.pref.getString(KEY_TOTALS, null) ?: "{}")
            for (k in o.keys()) {
                val a = o.getJSONArray(k)
                // [upload bytes, download bytes, upload packets, download packets, counting since]; older saves have only the first two
                m[k] = LongArray(5) { i -> if (i < a.length()) a.getLong(i) else 0L }
            }
        } catch (e: Exception) { Timber.w(e) }
        totals = m
        m
    }

    @Synchronized
    private fun saveTotals() {
        val o = JSONObject()
        for ((k, v) in loadTotals()) o.put(k, org.json.JSONArray().put(v[0]).put(v[1]).put(v[2]).put(v[3]).put(v[4]))
        app.pref.edit().putString(KEY_TOTALS, o.toString()).apply()
    }

    /** Upload plus download bytes counted for this client since Routify started counting it. */
    @Synchronized
    private fun totalBytes(mac: String): Long = loadTotals()[mac.lowercase()]?.let { it[0] + it[1] } ?: 0L

    /**
     * What Routify itself counted for this client (all IPv4 traffic, also what Xray takes over): upload bytes, download bytes,
     * upload packets, download packets and the time counting started. Null when nothing was counted yet.
     */
    @Synchronized
    fun statsFor(mac: String): LongArray? = loadTotals()[mac.lowercase()]?.takeIf { it[0] + it[1] + it[2] + it[3] > 0 }?.copyOf()

    /** Bytes used in the current period, or null if the period has not started yet. */
    suspend fun usedBytes(mac: String): Long? {
        val usage = LimitsStore.usage(mac) ?: return null
        return (totalBytes(mac) - usage.base).coerceAtLeast(0)
    }

    suspend fun resetUsage(mac: String) {
        LimitsStore.setUsage(mac, Usage(totalBytes(mac), System.currentTimeMillis()))
        requestUpdate()
    }

    private fun nextReset(start: Long, rule: ResetRule): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = start
        if (rule != ResetRule.HOURLY) {
            c.set(Calendar.HOUR_OF_DAY, 0)
            c.set(Calendar.MINUTE, 0)
            c.set(Calendar.SECOND, 0)
            c.set(Calendar.MILLISECOND, 0)
        }
        when (rule) {
            ResetRule.HOURLY -> {
                c.timeInMillis = start
                c.set(Calendar.MINUTE, 0)
                c.set(Calendar.SECOND, 0)
                c.set(Calendar.MILLISECOND, 0)
                c.add(Calendar.HOUR_OF_DAY, 1)
            }
            ResetRule.DAILY -> c.add(Calendar.DAY_OF_YEAR, 1)
            ResetRule.WEEKLY -> {
                c.set(Calendar.DAY_OF_WEEK, c.firstDayOfWeek)
                c.add(Calendar.WEEK_OF_YEAR, 1)
            }
            ResetRule.MONTHLY -> {
                c.set(Calendar.DAY_OF_MONTH, 1)
                c.add(Calendar.MONTH, 1)
            }
        }
        return c.timeInMillis
    }

    private const val IPT = "/system/bin/iptables -w -t mangle"
    private val CHAINS = listOf("routify_lim_in", "routify_lim_out", "routify_acct_in", "routify_acct_out")

    /** Lists the neighbours, then reads and zeroes both counting chains in one step. */
    internal val READ_SCRIPT = """
        /system/bin/ip -4 neigh show
        echo ===
        $IPT -L routify_acct_in -nvx -Z 2>&1 || echo NOCHAIN
        echo ===
        $IPT -L routify_acct_out -nvx -Z 2>&1 || echo NOCHAIN
        echo ===
        /system/bin/ip -4 route get 1.1.1.1 2>&1
    """.trimIndent() + "\n"

    internal val CLEAN_SCRIPT = buildString {
        append("/system/bin/iptables -w -D FORWARD -j routify_limits 2>/dev/null\n")
        append("/system/bin/iptables -w -F routify_limits 2>/dev/null\n")
        append("/system/bin/iptables -w -X routify_limits 2>/dev/null\n")
        for ((chain, hook) in listOf("routify_lim_in" to "PREROUTING", "routify_acct_in" to "PREROUTING",
            "routify_lim_out" to "POSTROUTING", "routify_acct_out" to "POSTROUTING")) {
            append("while $IPT -D $hook -j $chain 2>/dev/null; do :; done\n")
            append("$IPT -F $chain 2>/dev/null\n")
            append("$IPT -X $chain 2>/dev/null\n")
        }
    }

    internal class Plan(val ip: String, val mac: String, val down: Long, val downCeil: Long, val up: Long,
                        val upCeil: Long, val drop: Boolean, val dev: String = "")

    internal fun buildRebuild(plans: List<Plan>): String = buildString {
        append(CLEAN_SCRIPT)
        for (c in CHAINS) append("$IPT -N $c 2>/dev/null; $IPT -F $c\n")
        append("$IPT -I PREROUTING 1 -j routify_acct_in\n")
        append("$IPT -I PREROUTING 1 -j routify_lim_in\n")
        append("$IPT -I POSTROUTING 1 -j routify_acct_out\n")
        append("$IPT -I POSTROUTING 1 -j routify_lim_out\n")
        for (p in plans) {
            append("$IPT -A routify_acct_in -s ${p.ip} -j RETURN\n")
            append("$IPT -A routify_acct_out -d ${p.ip} -j RETURN\n")
            append(limitRules(p))
        }
    }

    /**
     * The block rules for one client. Only these change when a device is blocked or goes over its quota, so they are
     * rebuilt on their own and the counting chains are left alone (rebuilding them would drop what was counted since
     * the last read).
     */
    internal fun buildLimitUpdate(plans: List<Plan>): String = buildString {
        append("$IPT -F routify_lim_in 2>/dev/null\n")
        append("$IPT -F routify_lim_out 2>/dev/null\n")
        for (p in plans) append(limitRules(p))
    }

    /**
     * A blocked device is dropped outright. A speed limit is never enforced here: dropping packets makes a connection
     * slow down below its share, so speeds are shaped with tc instead (see [Shaping]).
     */
    private fun limitRules(p: Plan): String = if (!p.drop) "" else
        "$IPT -A routify_lim_in -s ${p.ip} -j DROP\n" +
        "$IPT -A routify_lim_out -d ${p.ip} -j DROP\n"

    /** ip -> bytes from the lines of `iptables -L -nvx` output; the address is the source (upload chain) or destination column. */
    private fun parseCounters(text: String, source: Boolean, column: Int = 1): Map<String, Long> {
        val r = HashMap<String, Long>()
        for (line in text.lines()) {
            val t = line.trim().split(Regex("\\s+"))
            if (t.size < 9 || t[0].toLongOrNull() == null) continue
            val bytes = t[column].toLongOrNull() ?: continue
            val ip = if (source) t[7] else t[8]
            r[ip] = (r[ip] ?: 0L) + bytes
        }
        return r
    }

    private suspend fun tick() {
        val macs = (knownMacs + LimitsStore.overrideMacs().map { it.lowercase() }).toSortedSet()
        val out = RootManager.use { it.execute(RunShellText(READ_SCRIPT)) }.text
        val readAt = System.currentTimeMillis()
        val parts = out.split(Regex("(?m)^===\\s*$"))
        val neigh = parts.getOrElse(0) { "" }
        val inText = parts.getOrElse(1) { "" }
        val outText = parts.getOrElse(2) { "" }
        val routeText = parts.getOrElse(3) { "" }
        val upstreamDev = Regex("\\bdev\\s+(\\S+)").find(routeText)?.groupValues?.get(1)
        // With the screen closed nobody tells us the client list: every neighbour that is not on the internet-facing interface counts.
        val anyClient = knownMacs.isEmpty()
        val chainsMissing = inText.contains("NOCHAIN") || outText.contains("NOCHAIN") ||
            inText.contains("No chain") || outText.contains("No chain")
        // 1. add what was counted since the last read
        if (!chainsMissing && installedIps.isNotEmpty() && lastRead > 0) {
            val up = parseCounters(inText, true)
            val down = parseCounters(outText, false)
            val elapsed = (readAt - lastRead).coerceAtLeast(1)
            val upPackets = parseCounters(inText, true, 0)
            val downPackets = parseCounters(outText, false, 0)
            val perMac = HashMap<String, LongArray>()
            for ((ip, mac) in installedIps) {
                val a = perMac.getOrPut(mac) { LongArray(4) }
                a[0] += up[ip] ?: 0L
                a[1] += down[ip] ?: 0L
                a[2] += upPackets[ip] ?: 0L
                a[3] += downPackets[ip] ?: 0L
            }
            synchronized(this) {
                val t = loadTotals()
                for ((mac, a) in perMac) {
                    val cur = t.getOrPut(mac) { LongArray(5) }
                    for (i in 0..3) cur[i] += a[i]
                    if (cur[4] == 0L) cur[4] = readAt
                }
            }
            if (perMac.any { it.value.sum() > 0 }) saveTotals()
            ratesState.value = perMac.mapValues { (_, a) -> Rate(a[0] * 1000 / elapsed, a[1] * 1000 / elapsed) }
        } else if (installedIps.isEmpty()) ratesState.value = emptyMap()
        lastRead = readAt
        // 2. which addresses belong to the clients now, and on which interface
        val wanted = LinkedHashMap<String, Pair<String, String>>()
        for (line in neigh.lines()) {
            val t = line.trim().split(Regex("\\s+"))
            val li = t.indexOf("lladdr")
            if (li < 0 || li + 1 >= t.size) continue
            val state = t.last()
            if (state == "FAILED" || state == "INCOMPLETE") continue
            val mac = t[li + 1].lowercase()
            val dev = t.getOrNull(t.indexOf("dev") + 1)
            if (mac in macs || (anyClient && dev != null && dev != upstreamDev && !t[0].startsWith("169.254."))) {
                wanted[t[0]] = mac to (dev ?: "")
            }
        }
        // 3. limits for each client
        val now = readAt
        // The Block chip (ClientRecord.blocked) only edits the daemon's client list, but proxied
        // traffic never passes those per-client rules, so enforce it here too: blocked clients get
        // unconditional DROPs in our chains (which run before Xray's interception).
        val blockedMacs = try {
            AppDatabase.instance.clientRecordDao.observeBlockedMacs().first()
                .map { it.toString().lowercase() }.toSet()
        } catch (e: Exception) {
            Timber.w(e)
            emptySet()
        }
        val allMacs = (macs + wanted.values.map { it.first } + blockedMacs).toSortedSet()
        val plans = ArrayList<Plan>()
        val limitedMacs = HashMap<String, Triple<Long, Long, Boolean>>()
        for (mac in allMacs) {
            val eff = LimitsStore.effective(mac)
            var down = eff.down
            var up = eff.up
            var drop = mac in blockedMacs
            if (eff.quota > 0) {
                val total = totalBytes(mac)
                var usage = LimitsStore.usage(mac)
                if (usage == null || total < usage.base || now >= nextReset(usage.start, eff.rule)) {
                    usage = Usage(total, now)
                    LimitsStore.setUsage(mac, usage)
                }
                if (total - usage.base >= eff.quota * MB) when (eff.action) {
                    OverAction.BLOCK -> drop = true
                    OverAction.THROTTLE -> {
                        down = eff.throttle
                        up = eff.throttle
                    }
                }
            }
            limitedMacs[mac] = Triple(down, up, drop)
        }
        // Fair sharing: every device that is using the internet gets its own class, with a guaranteed share of the line
        // and the whole line as its ceiling, so a share nobody is using goes to whoever needs it. A device with a limit
        // of its own keeps that limit and is not part of the split.
        val fairSplit = if (LimitsStore.fairShare()) {
            val rates = ratesState.value.mapValues { (_, r) -> FairShare.Cap(r.send / 1024, r.receive / 1024) }
            val managed = limitedMacs.filterValues { it.first > 0 || it.second > 0 }.keys
            FairShare.split(fair, now, rates.filterKeys { it !in managed })
        } else {
            if (fair.sampledAt >= 0L) fair.reset()
            null
        }
        // One device on the line is not a split: it is left alone and gets the whole connection.
        val splitHosts = if (fairSplit != null && fairSplit.hosts.size > 1) fairSplit.hosts else emptySet()
        val share = splitHosts.size
        for ((ip, client) in wanted) {
            val (mac, dev) = client
            val (d, u, drop) = limitedMacs[mac] ?: Triple(0L, 0L, false)
            val inSplit = !drop && mac in splitHosts
            plans.add(Plan(ip, mac,
                down = if (d > 0) d else if (inSplit) fairSplit!!.lineDown / share else 0L,
                downCeil = if (d > 0) d else if (inSplit) fairSplit!!.lineDown else 0L,
                up = if (u > 0) u else if (inSplit) fairSplit!!.lineUp / share else 0L,
                upCeil = if (u > 0) u else if (inSplit) fairSplit!!.lineUp else 0L,
                drop = drop, dev = dev))
        }
        // The client list and the limits are tracked apart: a changed limit only rewrites what enforces it, so the
        // bytes counted since the last read are not thrown away.
        val sig = plans.sortedBy { it.ip }.joinToString(";") { "${it.ip}|${it.mac}" }
        val dropSig = plans.sortedBy { it.ip }.filter { it.drop }.joinToString(";") { it.ip }
        if (plans.isEmpty()) {
            if (installedSig != null) {
                RootManager.use { it.execute(RunShell(CLEAN_SCRIPT)) }
                installedSig = null
                installedDropSig = null
                installedIps = emptyMap()
                ratesState.value = emptyMap()
            }
            fair.reset()
            unshapeAll()
            return
        }
        if (sig != installedSig || chainsMissing) {
            RootManager.use { it.execute(RunShell(buildRebuild(plans))) }
            installedSig = sig
            installedDropSig = dropSig
            installedIps = plans.associate { it.ip to it.mac }
        } else if (dropSig != installedDropSig) {
            RootManager.use { it.execute(RunShell(buildLimitUpdate(plans))) }
            installedDropSig = dropSig
        }
        shape(plans)
    }

    /**
     * Applies every device's share with tc. Nothing is installed for a device that has no share: it uses the whole
     * connection. When tc is not available nothing is applied at all, so no device is ever capped by a wrong number.
     */
    private suspend fun shape(plans: List<Plan>) {
        if (!shapingChecked) {
            shapingChecked = true
            val probe = try {
                RootManager.use { it.execute(RunShellText(Shaping.PROBE_SCRIPT)) }.text
            } catch (e: Exception) {
                Timber.w(e)
                ""
            }
            tcAvailable = probe.contains("TC_OK")
            ifbAvailable = probe.contains("IFB_OK")
            Timber.i("Shaping: tc=${tcAvailable}, upload shaping=${ifbAvailable}")
        }
        if (!tcAvailable) return
        val byDev = plans.filter { it.down > 0 || it.up > 0 }.groupBy { it.dev }.filterKeys { it.isNotEmpty() }
        val sig = byDev.entries.sortedBy { it.key }.joinToString(";") { (dev, ps) ->
            dev + "=" + ps.sortedBy { it.ip }.joinToString(",") { it.ip }
        }
        val rateSig = byDev.entries.sortedBy { it.key }.joinToString(";") { (dev, ps) ->
            dev + "=" + ps.sortedBy { it.ip }.joinToString(",") { "${it.ip}:${it.down}/${it.up}" }
        }
        val lineDown = plans.maxOfOrNull { it.downCeil } ?: 0L
        val lineUp = plans.maxOfOrNull { it.upCeil } ?: 0L
        if (sig != shapedSig) {
            val script = StringBuilder()
            if (ifbAvailable) script.append(Shaping.ensureScript(lineUp))
            for ((dev, ps) in byDev) {
                script.append(Shaping.build(dev, ps.map { client(it) }, lineDown, lineUp, ifbAvailable))
            }
            for (dev in shapedDevs - byDev.keys) script.append(Shaping.clean(dev))
            if (script.isNotEmpty()) RootManager.use { it.execute(RunShell(script.toString())) }
            shapedDevs = byDev.keys.toSet()
            shapedSig = sig
            shapedRateSig = rateSig
        } else if (rateSig != shapedRateSig) {
            val script = StringBuilder()
            for ((dev, ps) in byDev) {
                script.append(Shaping.updateRates(dev, ps.map { client(it) }, lineDown, lineUp, ifbAvailable))
            }
            if (script.isNotEmpty()) RootManager.use { it.execute(RunShell(script.toString())) }
            shapedRateSig = rateSig
        }
    }

    private fun client(p: Plan) = Shaping.Client(p.ip, p.down, p.downCeil, p.up, p.upCeil)

    /** Puts every shaped interface back the way it was, and removes the ifb device. */
    private suspend fun unshapeAll() {
        if (!tcAvailable || shapedDevs.isEmpty()) return
        val script = StringBuilder()
        for (dev in shapedDevs) script.append(Shaping.clean(dev))
        script.append(Shaping.cleanIfb())
        RootManager.use { it.execute(RunShell(script.toString())) }
        shapedDevs = emptySet()
        shapedSig = null
        shapedRateSig = null
    }
}

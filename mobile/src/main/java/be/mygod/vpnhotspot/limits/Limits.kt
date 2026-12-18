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

    private const val TICK_MS = 10_000L
    private const val FAST_TICK_MS = 2_000L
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
    /** The caps that are installed now, kept apart from the client list so a new share does not reset the counters. */
    private var installedLimitsSig: String? = null
    /** The interfaces the shaper was put on, so a change cleans the ones that are no longer used. */
    private var installedDevs: Set<String> = emptySet()
    private var warnedNoTc = false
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
                val interval = if (failed) 300_000L else if (visible) FAST_TICK_MS else TICK_MS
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

    /** One client: its address, its MAC, the interface it is on, and the speeds that apply to it. */
    internal class Plan(val ip: String, val mac: String, val dev: String, val down: Long, val up: Long,
                        val drop: Boolean)

    /**
     * A client's speed is kept by queueing, not by throwing packets away: HTB gives each limited client a class that
     * lets its traffic out at exactly the speed the user set, with fq_codel underneath so the queue stays short.
     * Dropped packets only make the sender retransmit, which wastes data and stutters; queueing paces them instead.
     *
     * Download is shaped where the packets leave for the client, so the class is picked by destination address on the
     * interface the client is on. Upload is shaped where the packets leave for the internet, and by then NAT has
     * already replaced the client's address with the phone's, so each client's upload packets are marked first (mangle
     * PREROUTING, the same hook the counters use) and the class is picked by that mark.
     *
     * Nothing is moved to another interface: Xray's interception rules and the daemon's DNS, ACL and NAT rules all
     * match the client's own interface, and an ifb would make every one of them stop matching.
     */
    private const val TC = "/system/bin/tc"

    /** Root qdisc on the interface a client is on: what the client receives. */
    private const val TC_DOWN = "7a01:"

    /** Root qdisc on the interface traffic leaves by: what a client sends. */
    private const val TC_UP = "7a02:"

    /** The class everything without a speed of its own goes to, so it keeps the whole line. */
    private const val TC_UNLIMITED = "2"
    private const val TC_FIRST_CLASS = 16
    private const val TC_LINE = "1000mbit"
    private const val TC_QUEUE = "fq_codel"
    private const val TC_QUEUE_FALLBACK = "pfifo limit 400"

    /**
     * Bits of the packet mark that name a client's upload class. Xray marks its own sockets 0x1000000, TPROXY marks
     * 0x2000000 and the daemon intercepts on 0x10000000, so those three bits stay outside this mask.
     */
    private const val TC_MARK_MASK = "0x0fe00000"

    /** One mark per client that has an upload speed, in a stable order. */
    internal fun uploadMarks(plans: List<Plan>): Map<String, String> {
        val macs = plans.filter { !it.drop && it.up > 0 }.map { it.mac }.distinct().sorted()
        // The bits leave 31 marks. Past that a device gets no upload class rather than taking another device's.
        return macs.take(31).withIndex().associate { (i, mac) -> mac to uploadMark(i) }
    }

    internal fun uploadMark(index: Int): String {
        val v = index + 1
        val bits = ((v and 0x7) shl 21) or (((v shr 3) and 0x3) shl 26)
        return "0x%08x".format(bits)
    }

    /** The interface wants kbit, the user thinks in kB/s. */
    private fun kbit(kb: Long) = "${kb * 8}kbit"

    private fun tcDev(dev: String) = "'" + dev.replace("'", "'\\''") + "'"

    /** Takes the shaper off one interface, and only if that shaper is ours. */
    private fun tcClear(dev: String) = "if $TC qdisc show dev ${tcDev(dev)} 2>/dev/null | grep -qE '7a0[12]:'; " +
            "then $TC qdisc del dev ${tcDev(dev)} root 2>/dev/null; fi\n"

    private fun tcQueue(dev: String, cls: String) = "$TC qdisc replace dev ${tcDev(dev)} parent $cls $TC_QUEUE " +
            "2>/dev/null || $TC qdisc replace dev ${tcDev(dev)} parent $cls $TC_QUEUE_FALLBACK\n"

    /** A root HTB with one class that has no speed of its own, so anything not shaped keeps the whole line. */
    private fun tcRoot(dev: String, handle: String) = buildString {
        append("$TC qdisc replace dev ${tcDev(dev)} root handle $handle htb default $TC_UNLIMITED\n")
        append("$TC class replace dev ${tcDev(dev)} parent $handle classid ${handle}1 htb " +
                "rate $TC_LINE ceil $TC_LINE\n")
        append("$TC class replace dev ${tcDev(dev)} parent ${handle}1 classid $handle$TC_UNLIMITED htb " +
                "rate $TC_LINE ceil $TC_LINE\n")
        append(tcQueue(dev, "$handle$TC_UNLIMITED"))
    }

    private fun tcClass(dev: String, handle: String, cls: String, kb: Long) = buildString {
        // A small quantum keeps the class letting a packet or so out per round instead of a burst.
        append("$TC class replace dev ${tcDev(dev)} parent ${handle}1 classid $cls htb " +
                "rate ${kbit(kb)} ceil ${kbit(kb)} quantum 1500\n")
        append(tcQueue(dev, cls))
    }

    /**
     * The whole shaper, or nothing but the clean-up when no client has a speed of its own. Everything is taken down
     * and put back on each change: a client that lost its speed, moved to another address or left must not keep a
     * class behind.
     */
    internal fun buildShaping(plans: List<Plan>, upstream: String? = null,
                                known: Collection<String> = emptyList(),
                                blockIpv6: Boolean = false): String = buildString {
        val shaped = plans.filter { !it.drop && (it.down > 0 || it.up > 0) }
        val receiving = shaped.filter { it.down > 0 }.groupBy { it.dev }
        val sending = shaped.filter { it.up > 0 }
        val marks = uploadMarks(plans)
        for (dev in (plans.map { it.dev } + listOfNotNull(upstream) + known).distinct().sorted()) append(tcClear(dev))
        append(ip6Clear())
        if (blockIpv6) append(ip6Block(plans.map { it.dev }.distinct()))
        if (shaped.isEmpty()) return@buildString
        for ((dev, clients) in receiving) {
            append(tcRoot(dev, TC_DOWN))
            for ((i, p) in clients.withIndex()) {
                val cls = TC_DOWN + (TC_FIRST_CLASS + i)
                append(tcClass(dev, TC_DOWN, cls, p.down))
                append("$TC filter replace dev ${tcDev(dev)} parent $TC_DOWN protocol ip prio 1 " +
                        "u32 match ip dst ${p.ip}/32 flowid $cls\n")
            }
        }
        if (sending.isEmpty() || upstream == null) return@buildString
        append(tcRoot(upstream, TC_UP))
        for ((i, p) in sending.withIndex()) {
            val mark = marks[p.mac] ?: continue
            val cls = TC_UP + (TC_FIRST_CLASS + i)
            append(tcClass(upstream, TC_UP, cls, p.up))
            // u32 matches the mark with its mask on every iproute2 Android has shipped; the fw classifier changed
            // its syntax between versions and silently matched nothing on the older ones.
            append("$TC filter replace dev ${tcDev(upstream)} parent $TC_UP protocol ip prio 1 " +
                    "u32 match mark $mark $TC_MARK_MASK flowid $cls\n")
        }
    }

    internal fun buildRebuild(plans: List<Plan>, upstream: String? = null,
                                known: Collection<String> = emptyList(),
                                blockIpv6: Boolean = false): String = buildString {
        append(CLEAN_SCRIPT)
        for (c in CHAINS) append("$IPT -N $c 2>/dev/null; $IPT -F $c\n")
        append("$IPT -I PREROUTING 1 -j routify_acct_in\n")
        append("$IPT -I PREROUTING 1 -j routify_lim_in\n")
        append("$IPT -I POSTROUTING 1 -j routify_acct_out\n")
        append("$IPT -I POSTROUTING 1 -j routify_lim_out\n")
        val marks = uploadMarks(plans)
        for (p in plans) {
            append("$IPT -A routify_acct_in -s ${p.ip} -j RETURN\n")
            append("$IPT -A routify_acct_out -d ${p.ip} -j RETURN\n")
            append(limitRules(p, marks[p.mac]))
        }
        append(buildShaping(plans, upstream, known, blockIpv6))
    }

    /**
     * The rules for one client. Only these change when a speed or a block changes, so they are rebuilt on their own
     * and the counting chains are left alone (rebuilding them would drop what was counted since the last read).
     */
    internal fun buildLimitUpdate(plans: List<Plan>, upstream: String? = null,
                                    known: Collection<String> = emptyList(),
                                    blockIpv6: Boolean = false): String = buildString {
        append("$IPT -F routify_lim_in 2>/dev/null\n")
        append("$IPT -F routify_lim_out 2>/dev/null\n")
        val marks = uploadMarks(plans)
        for (p in plans) append(limitRules(p, marks[p.mac]))
        append(buildShaping(plans, upstream, known, blockIpv6))
    }

    /** Everything Routify installed, taken away: the chains, the shaper, and the IPv6 stop. */
    internal fun buildClean(devs: Collection<String>): String = buildString {
        append(CLEAN_SCRIPT)
        for (dev in devs) append(tcClear(dev))
        append(ip6Clear())
    }

    private const val IP6 = "/system/bin/ip6tables -w -t filter"

    /** Routify's own IPv6 chain, so its rules can be taken away without touching anyone else's. */
    private const val IP6_CHAIN = "routify6"

    private fun ip6Clear(): String = buildString {
        append("while $IP6 -D FORWARD -j $IP6_CHAIN 2>/dev/null; do :; done\n")
        append("$IP6 -F $IP6_CHAIN 2>/dev/null\n")
        append("$IP6 -X $IP6_CHAIN 2>/dev/null\n")
    }

    /**
     * The counters are IPv4 only, so a client's IPv6 would use data that no quota sees and no block stops. While a device
     * has a limit or a quota, the clients' IPv6 is stopped on their own interfaces: what the IPv6 setting's Block does,
     * but only while limits are in use.
     */
    private fun ip6Block(devs: Collection<String>): String = buildString {
        append("$IP6 -N $IP6_CHAIN 2>/dev/null\n")
        append("$IP6 -F $IP6_CHAIN 2>/dev/null\n")
        append("$IP6 -C FORWARD -j $IP6_CHAIN 2>/dev/null || $IP6 -I FORWARD 1 -j $IP6_CHAIN\n")
        for (dev in devs) {
            append("$IP6 -A $IP6_CHAIN -i ${tcDev(dev)} -j DROP\n")
            append("$IP6 -A $IP6_CHAIN -o ${tcDev(dev)} -j DROP\n")
        }
    }

    private fun limitRules(p: Plan, mark: String?): String {
        if (p.drop) return "$IPT -A routify_lim_in -s ${p.ip} -j DROP\n" +
                "$IPT -A routify_lim_out -d ${p.ip} -j DROP\n"
        // The upload class is found by this mark: by the time the packet leaves for the internet, NAT has already
        // replaced the client's address with the phone's.
        if (p.up > 0 && mark != null) return "$IPT -A routify_lim_in -s ${p.ip} -j MARK " +
                "--set-xmark $mark/$TC_MARK_MASK\n"
        return ""
    }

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
        // 2. which addresses belong to the clients now
        val wanted = LinkedHashMap<String, Pair<String, String>>()
        for (line in neigh.lines()) {
            val t = line.trim().split(Regex("\\s+"))
            val li = t.indexOf("lladdr")
            if (li < 0 || li + 1 >= t.size) continue
            val state = t.last()
            if (state == "FAILED" || state == "INCOMPLETE") continue
            val mac = t[li + 1].lowercase()
            // The interface the client is on is where its speed is queued, so a neighbour without one is not a client.
            val dev = t.getOrNull(t.indexOf("dev") + 1) ?: continue
            if (mac in macs || (anyClient && dev != upstreamDev && !t[0].startsWith("169.254."))) {
                wanted[t[0]] = mac to dev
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
        // Anything enforced at all means the clients' IPv6 has to stop: the counters are IPv4 only.
        var enforcing = false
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
            if (drop || down > 0 || up > 0 || eff.quota > 0) enforcing = true
            limitedMacs[mac] = Triple(down, up, drop)
        }
        // A device is only held to a speed when the user set one for it: with no limit anywhere, a device gets the whole
        // connection and nothing is dropped.
        for ((ip, client) in wanted) {
            val (mac, dev) = client
            val (down, up, drop) = limitedMacs[mac] ?: Triple(0L, 0L, false)
            plans.add(Plan(ip, mac, dev, down, up, drop))
        }
        // The client list and the caps are tracked apart: a new share only rewrites the limit rules, so the bytes
        // counted since the last read are not thrown away.
        val sig = plans.sortedBy { it.ip }.joinToString(";") { "${it.ip}|${it.mac}|${it.dev}|${it.drop}" }
        val capsSig = plans.sortedBy { it.ip }.joinToString(";") { "${it.ip}|${it.down}|${it.up}" } +
                "|up:${upstreamDev.orEmpty()}|v6:$enforcing"
        val devs = (plans.map { it.dev } + listOfNotNull(upstreamDev)).toSet()
        // A phone without tc cannot queue a speed; say so once instead of leaving the limit silently off.
        if (!warnedNoTc && !java.io.File("/system/bin/tc").exists()) {
            warnedNoTc = true
            Timber.w("No /system/bin/tc on this device: a device's speed cannot be queued")
        }
        if (plans.isEmpty()) {
            if (installedSig != null) {
                RootManager.use { it.execute(RunShell(buildClean(installedDevs))) }
                installedSig = null
                installedLimitsSig = null
                installedIps = emptyMap()
                installedDevs = emptySet()
                ratesState.value = emptyMap()
            }
            return
        }
        if (sig != installedSig || chainsMissing) {
            RootManager.use { it.execute(RunShell(buildRebuild(plans, upstreamDev, installedDevs, enforcing))) }
            installedSig = sig
            installedLimitsSig = capsSig
            installedIps = plans.associate { it.ip to it.mac }
            installedDevs = devs
        } else if (capsSig != installedLimitsSig) {
            RootManager.use { it.execute(RunShell(buildLimitUpdate(plans, upstreamDev, installedDevs, enforcing))) }
            installedLimitsSig = capsSig
            installedDevs = devs
        }
    }
}

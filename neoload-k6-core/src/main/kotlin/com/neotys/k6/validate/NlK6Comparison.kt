package com.neotys.k6.validate

import com.neotys.k6.model.*
import java.net.URI
import java.util.Locale

/**
 * "Compare validation NL vs K6": the same User Path is checked N times with NeoLoad's Check User Path and N times
 * with the Check User Path K6; each request is paired by its NeoLoad uid (fallback: method + path, in order) and the
 * response times are compared on the median of the rounds, per request and per transaction.
 */
object NlK6Comparison {

    /** One request played by NeoLoad's Check User Path (a `CheckEntry` of type ACTION). */
    data class NlSample(
        val uid: String?,
        val method: String,
        val url: String,
        /** HTTP status, 0 when unknown or no response. */
        val status: Int,
        val durationMs: Double,
        val ttfbMs: Double?,
        val error: Boolean,
        val size: Long,
    )

    data class Options(
        /** Add blocked + connecting + TLS to the k6 time (k6's http_req_duration excludes the connection set-up). */
        val includeK6Connect: Boolean = false,
        /** A request is flagged when |k6 - NL| is at least this percentage of the NeoLoad time… */
        val thresholdPercent: Double = 30.0,
        /** …and at least this many milliseconds. */
        val thresholdMs: Double = 100.0,
    )

    /** One request of the User Path with its times in each round (sum of its occurrences in the round). */
    data class Item(
        val index: Int,
        val uid: String?,
        val method: String,
        val path: String,
        val name: String,
        /** "Init", "Actions" or "End". */
        val phase: String,
        /** Top-level transaction (or the phase when the request is not in a transaction). */
        val group: String,
        /** Nested containers below the group (pages), joined by " › ". */
        val location: String,
        val recordedStatus: Int?,
        val nl: List<Double>,
        val k6: List<Double>,
        val nlStatus: List<Int>,
        val k6Status: List<Int>,
        val nlTtfb: List<Double>,
        /** k6 timings of each round (blocked, connecting, TLS, sending, waiting, receiving). */
        val k6Timings: List<List<Double>>,
        /** Not played by k6 (static resource ignored by the options). */
        val k6Skipped: Boolean,
        val nlError: Boolean,
        val k6Error: String?,
    ) {
        val nlMedian: Double? get() = median(nl)
        val k6Median: Double? get() = median(k6)
        val compared: Boolean get() = nl.isNotEmpty() && k6.isNotEmpty()
        val deltaMs: Double? get() = if (compared) k6Median!! - nlMedian!! else null
        val deltaPercent: Double? get() = if (compared && nlMedian!! > 0) deltaMs!! / nlMedian!! * 100 else null
        fun flagged(o: Options): Boolean {
            val d = deltaMs ?: return false
            val p = deltaPercent ?: return kotlin.math.abs(d) >= o.thresholdMs
            return kotlin.math.abs(d) >= o.thresholdMs && kotlin.math.abs(p) >= o.thresholdPercent
        }
        val lastNlStatus: Int? get() = nlStatus.lastOrNull()
        val lastK6Status: Int? get() = k6Status.lastOrNull()
        /** NeoLoad and k6 got different statuses (two statuses < 400 count as the same). */
        val statusDiffers: Boolean get() {
            val a = lastNlStatus ?: return false
            val b = lastK6Status ?: return false
            return a != b && !(a in 1..399 && b in 1..399)
        }
        /** Median of each k6 timing over the rounds. */
        val k6TimingMedians: List<Double> get() =
            if (k6Timings.isEmpty()) emptyList() else (0 until (k6Timings.maxOf { it.size })).map { i -> median(k6Timings.mapNotNull { it.getOrNull(i) }) ?: 0.0 }
        val label: String get() = "$method $path"
    }

    data class Group(val name: String, val phase: String, val items: List<Item>) {
        private val compared get() = items.filter { it.compared }
        val nl: Double get() = compared.sumOf { it.nlMedian!! }
        val k6: Double get() = compared.sumOf { it.k6Median!! }
        val deltaPercent: Double? get() = if (nl > 0) (k6 - nl) / nl * 100 else null
        fun flagged(o: Options): Int = items.count { it.flagged(o) }
    }

    data class Report(
        val userPath: String,
        val rounds: Int,
        val options: Options,
        val items: List<Item>,
        val groups: List<Group>,
        /** NeoLoad requests that could not be paired with a request of the User Path. */
        val unmatchedNl: List<NlSample>,
    ) {
        val compared: List<Item> get() = items.filter { it.compared }
        val nlTotal: Double get() = compared.sumOf { it.nlMedian!! }
        val k6Total: Double get() = compared.sumOf { it.k6Median!! }
        val deltaPercent: Double? get() = if (nlTotal > 0) (k6Total - nlTotal) / nlTotal * 100 else null
        val flagged: List<Item> get() = items.filter { it.flagged(options) }
        val statusDiffs: List<Item> get() = items.filter { it.statusDiffers }
        val k6Ignored: Int get() = items.count { it.k6Skipped }

        /** Semicolon-separated table (French Excel friendly), one line per request. */
        fun csv(): String {
            val sb = StringBuilder("phase;groupe;emplacement;méthode;chemin;NL médiane (ms);k6 médiane (ms);écart (ms);écart (%);statut NL;statut k6;statut enregistré;à regarder;NL par tour;k6 par tour\n")
            for (i in items) {
                sb.append(listOf(i.phase, i.group, i.location, i.method, i.path, fmt(i.nlMedian), fmt(i.k6Median), fmt(i.deltaMs),
                    fmt(i.deltaPercent), i.lastNlStatus ?: "", if (i.k6Skipped) "ignorée" else (i.lastK6Status ?: ""), i.recordedStatus ?: "",
                    if (i.flagged(options)) "oui" else "", i.nl.joinToString(" ") { fmt(it) }, i.k6.joinToString(" ") { fmt(it) })
                    .joinToString(";") { it.toString().replace(';', ',') }).append('\n')
            }
            return sb.toString()
        }
    }

    private class Slot(val index: Int, val request: Request, val phase: String, val group: String, val location: String)

    /** Requests of [userPath] in execution order (same order as [K6Validator.requestsOf]) with their containers. */
    private fun slots(userPath: UserPath): List<Slot> {
        val out = mutableListOf<Slot>()
        fun walk(steps: List<Step>, phase: String, group: String?, path: List<String>) {
            for (step in steps) when (step) {
                is RequestStep -> out += Slot(out.size, step.request, phase, group ?: phase, path.joinToString(" › "))
                is TransactionStep -> if (group == null) walk(step.transaction.steps, phase, step.transaction.name, emptyList())
                    else walk(step.transaction.steps, phase, group, path + step.transaction.name)
                is LoopStep -> walk(step.loop.steps, phase, group, path)
                is WhileStep -> walk(step.whileLoop.steps, phase, group, path)
                is IfStep -> { walk(step.ifThenElse.then.steps, phase, group, path); step.ifThenElse.elseContainer?.let { walk(it.steps, phase, group, path) } }
                is SwitchStep -> { step.switch.cases.forEach { walk(it.steps, phase, group, path) }; step.switch.defaultCase?.let { walk(it.steps, phase, group, path) } }
                is TryStep -> { walk(step.steps, phase, group, path); walk(step.catchSteps, phase, group, path) }
                else -> {}
            }
        }
        userPath.init?.let { walk(it.steps, "Init", null, emptyList()) }
        walk(userPath.actions.steps, "Actions", null, emptyList())
        userPath.end?.let { walk(it.steps, "End", null, emptyList()) }
        return out
    }

    /** Path of a URL or of a NeoLoad request path, without query string ("/api/x"). */
    internal fun pathOf(url: String): String {
        val noQuery = url.substringBefore('?').substringBefore('#')
        val p = if (noQuery.startsWith("http://") || noQuery.startsWith("https://"))
            runCatching { URI(noQuery.replace(" ", "%20")).rawPath }.getOrNull() ?: noQuery.substringAfter("://").let { "/" + it.substringAfter('/', "") }
        else noQuery
        return p.ifEmpty { "/" }
    }

    fun compare(userPath: UserPath, nlRounds: List<List<NlSample>>, k6Rounds: List<List<K6Validator.Trace>>, options: Options = Options()): Report {
        val slots = slots(userPath)
        val byUid = slots.filter { it.request.uid != null }.associateBy { it.request.uid!! }
        val n = slots.size
        val nl = List(n) { mutableListOf<Double>() }
        val nlStatus = List(n) { mutableListOf<Int>() }
        val nlTtfb = List(n) { mutableListOf<Double>() }
        val nlError = BooleanArray(n)
        val unmatched = mutableListOf<NlSample>()

        for (round in nlRounds) {
            val sums = HashMap<Int, Double>()
            var cursor = 0
            for (s in round) {
                var slot = s.uid?.let { byUid[it] }
                if (slot == null) {
                    // no uid (YAML project…) or unknown uid: next request with the same method and path
                    val path = pathOf(s.url)
                    val found = (cursor until n).firstOrNull { slots[it].request.method.name.equals(s.method, true) && pathOf(slots[it].request.url) == path }
                        ?: (0 until n).firstOrNull { slots[it].request.method.name.equals(s.method, true) && pathOf(slots[it].request.url) == path }
                    slot = found?.let { slots[it] }
                }
                if (slot == null) { unmatched += s; continue }
                cursor = slot.index + 1
                sums[slot.index] = (sums[slot.index] ?: 0.0) + s.durationMs
                nlStatus[slot.index] += s.status
                s.ttfbMs?.let { nlTtfb[slot.index] += it }
                if (s.error) nlError[slot.index] = true
            }
            sums.forEach { (i, v) -> nl[i] += v }
        }

        val k6 = List(n) { mutableListOf<Double>() }
        val k6Status = List(n) { mutableListOf<Int>() }
        val k6Timings = List(n) { mutableListOf<List<Double>>() }
        val k6Skipped = BooleanArray(n)
        val k6Played = BooleanArray(n)
        val k6Error = arrayOfNulls<String>(n)
        for (round in k6Rounds) {
            val sums = HashMap<Int, Double>()
            for (t in round) {
                if (t.id !in 0 until n) continue
                if (t.skipped) { k6Skipped[t.id] = true; continue }
                k6Played[t.id] = true
                sums[t.id] = (sums[t.id] ?: 0.0) + if (options.includeK6Connect) t.totalWithConnectMs else t.durationMs
                k6Status[t.id] += t.status
                if (t.timings.isNotEmpty()) k6Timings[t.id] += t.timings
                if (t.error != null) k6Error[t.id] = t.error
            }
            sums.forEach { (i, v) -> k6[i] += v }
        }

        val items = slots.map { s ->
            val r = s.request
            Item(
                index = s.index, uid = r.uid, method = r.method.name, path = pathOf(r.url), name = r.name ?: r.url,
                phase = s.phase, group = s.group, location = s.location, recordedStatus = r.recordedStatus,
                nl = nl[s.index], k6 = k6[s.index], nlStatus = nlStatus[s.index], k6Status = k6Status[s.index],
                nlTtfb = nlTtfb[s.index], k6Timings = k6Timings[s.index],
                k6Skipped = k6Skipped[s.index] && !k6Played[s.index], nlError = nlError[s.index], k6Error = k6Error[s.index],
            )
        }
        val groups = items.groupBy { it.phase to it.group }.map { (k, v) -> Group(k.second, k.first, v) }
        return Report(userPath.name, maxOf(nlRounds.size, k6Rounds.size), options, items, groups, unmatched)
    }

    fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    private fun fmt(v: Double?): String = if (v == null) "" else String.format(Locale.ROOT, "%.0f", v)

    /** "GET https://host/path HTTP/2.0 …" (first line of NeoLoad's requestDataHeader) → method and URL. */
    @JvmStatic
    fun parseRequestLine(header: String?): Pair<String, String> {
        val first = header?.trim()?.lineSequence()?.firstOrNull().orEmpty().split(' ')
        return (first.getOrNull(0) ?: "") to (first.getOrNull(1) ?: "")
    }
}

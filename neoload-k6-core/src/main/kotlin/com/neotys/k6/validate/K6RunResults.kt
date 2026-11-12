package com.neotys.k6.validate

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.ceil

/**
 * Results of the k6 runs started from the Runtime K6 tab ("Lancer"), shown in the Results K6 tab.
 *
 * One directory per run under [root] (`~/.neotys/k6-results/<project>/` by default, outside the
 * NeoLoad project so nothing ends up in its repository): `result.json` (metadata, totals, exact
 * per-transaction percentiles, errors, thresholds, per-second series), `k6.log` and the raw k6
 * JSON output `k6-run.json.gz` (per-transaction series are recomputed from it on demand).
 */
object K6RunResults {

    data class TxStats(
        val name: String, val count: Long, val errors: Long,
        val minMs: Double, val avgMs: Double, val p50Ms: Double, val p90Ms: Double, val p95Ms: Double, val p99Ms: Double, val maxMs: Double,
    )

    data class Result(
        val id: String,
        val name: String,
        val project: String,
        val scenario: String,
        /** Epoch milliseconds of the start. */
        val startedAt: Long,
        val durationSeconds: Long,
        val loadPercent: Int,
        val maxVus: Int,
        val neoloadMaxVus: Int,
        val maxDurationSeconds: Long,
        val thinkTimes: Boolean,
        val applySla: Boolean,
        /** "finished", "stopped" (by the user), "max-duration", "failed". */
        val ending: String,
        val exitCode: Int?,
        val error: String?,
        val requests: Long,
        val rps: Double,
        val avgMs: Double,
        val p95Ms: Double,
        val errorRate: Double,
        val iterations: Long,
        val transactions: List<TxStats>,
        val errors: List<K6ScenarioRunner.ErrorStat>,
        val thresholds: List<K6ScenarioRunner.ThresholdStat>,
        val points: List<K6ScenarioRunner.Point>,
        val populations: List<K6ScenarioRunner.PopulationStat>,
        val targets: List<String>,
        val command: List<String>,
    ) {
        val slaFailed: Boolean get() = thresholds.any { it.failed == true }
        val success: Boolean get() = ending != "failed" && !slaFailed
        val reason: String get() = when {
            ending == "failed" -> error ?: "Échec de k6"
            slaFailed -> "Seuils SLA dépassés"
            ending == "stopped" -> "Arrêté par l'utilisateur"
            ending == "max-duration" -> "Durée maximale atteinte"
            else -> "Terminé"
        }
        /** "12/11 11:59 · TU · 10 % · 1m58s" */
        val label: String get() = name.ifBlank {
            DateTimeFormatter.ofPattern("dd/MM HH:mm").format(LocalDateTime.ofInstant(Instant.ofEpochMilli(startedAt), ZoneId.systemDefault())) +
                " · $scenario · $loadPercent % · ${fmtDuration(durationSeconds)}"
        }
    }

    private val mapper: ObjectMapper = ObjectMapper().registerKotlinModule()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    /** `~/.neotys/k6-results/<project>/`. */
    @JvmStatic
    fun defaultRoot(projectName: String): Path =
        Paths.get(System.getProperty("user.home"), ".neotys", "k6-results", projectName.replace(Regex("[^A-Za-z0-9._-]+"), "_").ifEmpty { "projet" })

    /** Saves a finished run (statistics recomputed from the raw output); returns its directory. */
    @JvmStatic
    fun save(root: Path, project: String, prepared: K6ScenarioRunner.Prepared, options: K6ScenarioRunner.Options,
             snapshot: K6ScenarioRunner.Snapshot, startedAt: Long, rawJson: Path?, log: List<String>, command: List<String>): Path {
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.ofInstant(Instant.ofEpochMilli(startedAt), ZoneId.systemDefault()))
        val id = stamp + "_" + prepared.scenarioName.replace(Regex("[^A-Za-z0-9._-]+"), "_")
        val dir = root.resolve(id)
        Files.createDirectories(dir)
        val transactions = if (rawJson != null && Files.exists(rawJson)) Files.newBufferedReader(rawJson).useLines { transactionStats(it) } else
            snapshot.groups.map { TxStats(it.name, it.count, it.errors, 0.0, it.avgMs, 0.0, 0.0, it.p95Ms, 0.0, it.maxMs) }
        val ending = when {
            snapshot.state == K6ScenarioRunner.State.FAILED -> "failed"
            snapshot.stoppedByUser -> "stopped"
            snapshot.stoppedAtMaxDuration -> "max-duration"
            else -> "finished"
        }
        val result = Result(
            id = id, name = "", project = project, scenario = prepared.scenarioName, startedAt = startedAt,
            durationSeconds = snapshot.elapsedSeconds, loadPercent = options.loadPercent, maxVus = prepared.maxVus,
            neoloadMaxVus = prepared.neoloadMaxVus, maxDurationSeconds = options.maxDurationSeconds,
            thinkTimes = options.thinkTimes, applySla = options.applySla, ending = ending, exitCode = snapshot.exitCode,
            error = snapshot.error, requests = snapshot.requests, rps = snapshot.rps, avgMs = snapshot.avgMs, p95Ms = snapshot.p95Ms,
            errorRate = snapshot.errorRate, iterations = snapshot.iterations, transactions = transactions, errors = snapshot.errors,
            thresholds = snapshot.thresholds, points = snapshot.points, populations = snapshot.populations,
            targets = prepared.targets, command = command,
        )
        mapper.writeValue(dir.resolve("result.json").toFile(), result)
        Files.write(dir.resolve("k6.log"), log)
        if (rawJson != null && Files.exists(rawJson)) {
            GZIPOutputStream(Files.newOutputStream(dir.resolve("k6-run.json.gz"))).use { out -> Files.copy(rawJson, out) }
        }
        return dir
    }

    /** Results under [root], most recent first. */
    @JvmStatic
    fun list(root: Path): List<Result> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { s ->
            s.filter { Files.isRegularFile(it.resolve("result.json")) }
                .map { runCatching { mapper.readValue<Result>(it.resolve("result.json").toFile()) }.getOrNull() }
                .toList().filterNotNull()
        }.sortedByDescending { it.startedAt }
    }

    @JvmStatic
    fun log(root: Path, id: String): String =
        root.resolve(id).resolve("k6.log").let { if (Files.exists(it)) Files.readString(it) else "" }

    @JvmStatic
    fun rename(root: Path, id: String, name: String): Result {
        val f = root.resolve(id).resolve("result.json").toFile()
        val r = mapper.readValue<Result>(f).copy(name = name.trim())
        mapper.writeValue(f, r)
        return r
    }

    @JvmStatic
    fun delete(root: Path, id: String) {
        val dir = root.resolve(id)
        require(dir.normalize().startsWith(root.normalize()) && id.isNotBlank()) { "Résultat invalide : $id" }
        dir.toFile().deleteRecursively()
    }

    /** Per-second series (requests/s, average and p95 in ms, errors) of one transaction, from the raw output. */
    @JvmStatic
    fun transactionSeries(root: Path, id: String, transaction: String): List<K6ScenarioRunner.Point> {
        val gz = root.resolve(id).resolve("k6-run.json.gz")
        if (!Files.exists(gz)) return emptyList()
        val bySecond = sortedMapOf<Long, MutableList<Pair<Double, Boolean>>>()
        var t0 = Long.MAX_VALUE
        GZIPInputStream(Files.newInputStream(gz)).bufferedReader().useLines { lines ->
            for (line in lines) {
                if (!line.contains("\"metric\":\"http_req_duration\"") || !line.contains("\"type\":\"Point\"")) continue
                val n = runCatching { mapper.readTree(line) }.getOrNull() ?: continue
                val data = n.path("data")
                val time = runCatching { java.time.OffsetDateTime.parse(data.path("time").asText()).toInstant().toEpochMilli() }.getOrNull() ?: continue
                if (time < t0) t0 = time
                if (groupName(data.path("tags").path("group").asText("")) != transaction) continue
                bySecond.getOrPut(time / 1000) { mutableListOf() } += data.path("value").asDouble() to (data.path("tags").path("expected_response").asText("true") == "false")
            }
        }
        if (t0 == Long.MAX_VALUE) return emptyList()
        return bySecond.map { (sec, values) ->
            val sorted = values.map { it.first }.sorted()
            K6ScenarioRunner.Point(sec - t0 / 1000, 0, values.size.toDouble(), sorted.average(), percentile(sorted, 95.0), values.count { it.second })
        }
    }

    /** Exact statistics per transaction (k6 `group`) from the raw `--out json` lines. */
    @JvmStatic
    fun transactionStats(lines: Sequence<String>): List<TxStats> {
        val values = linkedMapOf<String, MutableList<Double>>()
        val errors = mutableMapOf<String, Long>()
        for (line in lines) {
            if (!line.contains("\"metric\":\"http_req_duration\"") || !line.contains("\"type\":\"Point\"")) continue
            val n = runCatching { mapper.readTree(line) }.getOrNull() ?: continue
            val data = n.path("data")
            val g = groupName(data.path("tags").path("group").asText(""))
            values.getOrPut(g) { mutableListOf() } += data.path("value").asDouble()
            if (data.path("tags").path("expected_response").asText("true") == "false") errors[g] = (errors[g] ?: 0) + 1
        }
        return values.map { (g, v) ->
            val s = v.sorted()
            TxStats(g, s.size.toLong(), errors[g] ?: 0, s.first(), s.average(),
                percentile(s, 50.0), percentile(s, 90.0), percentile(s, 95.0), percentile(s, 99.0), s.last())
        }
    }

    /** Nearest-rank percentile of sorted values. */
    @JvmStatic
    fun percentile(sorted: List<Double>, p: Double): Double =
        if (sorted.isEmpty()) 0.0 else sorted[(ceil(sorted.size * p / 100.0).toInt() - 1).coerceIn(0, sorted.size - 1)]

    internal fun groupName(tag: String): String = tag.removePrefix("::").replace("::", " › ").ifEmpty { "(hors transaction)" }

    @JvmStatic
    fun fmtDuration(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds / 60) % 60
        val s = seconds % 60
        return buildString {
            if (h > 0) append("${h}h")
            if (m > 0) append("${m}m")
            if (s > 0 || isEmpty()) append("${s}s")
        }
    }

    // ------------------------------------------------------------------ HTML export

    /** Standalone HTML report of a run (summary, chart, values, errors, thresholds). */
    @JvmStatic
    fun html(r: Result): String {
        fun e(s: String?) = (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        fun n(d: Double) = String.format(Locale.ROOT, "%.0f", d)
        val date = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").format(LocalDateTime.ofInstant(Instant.ofEpochMilli(r.startedAt), ZoneId.systemDefault()))
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang='fr'><head><meta charset='utf-8'><title>").append(e("Résultat k6 — " + r.scenario)).append("</title><style>")
        sb.append("body{font-family:-apple-system,Segoe UI,sans-serif;margin:24px;color:#222}h1{font-size:20px}h2{font-size:15px;margin-top:24px}")
        sb.append("table{border-collapse:collapse;width:100%;font-size:13px}td,th{border-bottom:1px solid #e5e5e5;padding:4px 6px;text-align:left}")
        sb.append("th{color:#666;font-weight:500}td.n,th.n{text-align:right}.ok{color:#2e7d32}.ko{color:#c62828}")
        sb.append(".k{display:inline-block;background:#f4f4f2;border-radius:6px;padding:6px 10px;margin:0 6px 6px 0}.k b{display:block;font-size:17px}")
        sb.append("</style></head><body>")
        sb.append("<h1>Résultat k6 — ").append(e(r.scenario)).append("</h1>")
        sb.append("<p class='").append(if (r.success) "ok" else "ko").append("'><b>").append(if (r.success) "✔ Test réussi" else "✖ Test en échec")
            .append("</b> · ").append(e(r.reason)).append("</p>")
        sb.append("<p>Début : ").append(date).append(" · durée : ").append(fmtDuration(r.durationSeconds)).append(" · charge : ")
            .append(r.maxVus).append(" VU max (").append(r.loadPercent).append(" % des ").append(r.neoloadMaxVus).append(" VU NeoLoad)</p>")
        for ((k, v) in listOf("Requêtes" to r.requests.toString(), "Débit moyen" to String.format(Locale.ROOT, "%.1f req/s", r.rps),
                "Temps moyen" to n(r.avgMs) + " ms", "p95" to n(r.p95Ms) + " ms", "Erreurs" to String.format(Locale.ROOT, "%.2f %%", r.errorRate * 100),
                "Itérations" to r.iterations.toString())) sb.append("<span class='k'>").append(k).append("<b>").append(v).append("</b></span>")
        sb.append("<h2>Courbes</h2>").append(svgChart(r.points))
        sb.append("<h2>Valeurs par transaction (ms)</h2><table><tr><th>Transaction</th><th class='n'>Nb</th><th class='n'>Min</th><th class='n'>Moy</th><th class='n'>p50</th><th class='n'>p90</th><th class='n'>p95</th><th class='n'>p99</th><th class='n'>Max</th><th class='n'>Erreurs</th></tr>")
        for (t in r.transactions) sb.append("<tr><td>").append(e(t.name)).append("</td><td class='n'>").append(t.count).append("</td><td class='n'>").append(n(t.minMs))
            .append("</td><td class='n'>").append(n(t.avgMs)).append("</td><td class='n'>").append(n(t.p50Ms)).append("</td><td class='n'>").append(n(t.p90Ms))
            .append("</td><td class='n'>").append(n(t.p95Ms)).append("</td><td class='n'>").append(n(t.p99Ms)).append("</td><td class='n'>").append(n(t.maxMs))
            .append("</td><td class='n").append(if (t.errors > 0) " ko" else "").append("'>").append(t.errors).append("</td></tr>")
        sb.append("</table><h2>Erreurs</h2>")
        if (r.errors.isEmpty()) sb.append("<p class='ok'>Aucune erreur.</p>") else {
            sb.append("<table><tr><th>Requête</th><th>Statut</th><th>Erreur</th><th class='n'>Nombre</th></tr>")
            for (x in r.errors) sb.append("<tr><td>").append(e(x.request)).append("</td><td class='ko'>").append(x.status).append("</td><td>").append(e(x.error)).append("</td><td class='n'>").append(x.count).append("</td></tr>")
            sb.append("</table>")
        }
        sb.append("<h2>Seuils SLA</h2>")
        if (r.thresholds.isEmpty()) sb.append("<p>Aucun seuil.</p>") else {
            sb.append("<table><tr><th>Métrique</th><th>Condition</th><th>État</th></tr>")
            for (t in r.thresholds) sb.append("<tr><td>").append(e(t.metric)).append("</td><td>").append(e(t.conditions)).append("</td><td class='")
                .append(if (t.failed == true) "ko'>dépassé" else if (t.failed == false) "ok'>respecté" else "'>—").append("</td></tr>")
            sb.append("</table>")
        }
        sb.append("<p style='color:#888;font-size:12px'>Cibles : ").append(e(r.targets.joinToString(", "))).append("<br>Commande : <code>")
            .append(e(r.command.joinToString(" "))).append("</code></p></body></html>")
        return sb.toString()
    }

    private fun svgChart(points: List<K6ScenarioRunner.Point>): String {
        if (points.isEmpty()) return "<p>Pas de mesures.</p>"
        val w = 900.0; val h = 220.0; val pad = 40.0
        val maxT = points.maxOf { it.second }.coerceAtLeast(1)
        val maxL = points.maxOf { maxOf(it.vus.toDouble(), it.rps) }.coerceAtLeast(1.0)
        val maxR = points.maxOf { it.p95Ms }.coerceAtLeast(1.0)
        fun path(v: (K6ScenarioRunner.Point) -> Double, max: Double) = points.joinToString(" ") { p ->
            String.format(Locale.ROOT, "%.1f,%.1f", pad + (w - 2 * pad) * p.second / maxT, h - pad - (h - 2 * pad) * (v(p) / max).coerceAtMost(1.0))
        }
        return "<svg viewBox='0 0 $w $h' width='100%' style='max-width:900px;border:1px solid #e5e5e5'>" +
            "<polyline fill='none' stroke='#378ADD' stroke-width='1.6' points='${path({ it.vus.toDouble() }, maxL)}'/>" +
            "<polyline fill='none' stroke='#1D9E75' stroke-width='1.6' points='${path({ it.rps }, maxL)}'/>" +
            "<polyline fill='none' stroke='#D85A30' stroke-width='1.6' points='${path({ it.p95Ms }, maxR)}'/>" +
            "<text x='$pad' y='16' font-size='11' fill='#378ADD'>VU</text><text x='${pad + 30}' y='16' font-size='11' fill='#1D9E75'>req/s (max ${String.format(Locale.ROOT, "%.1f", maxL)})</text>" +
            "<text x='${pad + 160}' y='16' font-size='11' fill='#D85A30'>p95 (max ${String.format(Locale.ROOT, "%.0f", maxR)} ms)</text>" +
            "<text x='$pad' y='${h - 8}' font-size='11' fill='#888'>0s</text><text x='${w - pad - 30}' y='${h - 8}' font-size='11' fill='#888'>${fmtDuration(maxT)}</text></svg>"
    }
}

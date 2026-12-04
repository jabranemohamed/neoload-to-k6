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
import kotlin.math.abs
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
        /** A threshold reported crossed, or k6's exit code 99 (ThresholdsHaveFailed). */
        val slaFailed: Boolean get() = thresholds.any { it.failed == true } || exitCode == K6_THRESHOLDS_FAILED
        val success: Boolean get() = ending != "failed" && !slaFailed
        /**
         * Finished iterations. [iterations] is k6's REST count, read once per second while k6 runs: it misses the last
         * second before exit (End in `teardown()`, one iteration per VU…); the populations are counted from the complete
         * JSON output. Results saved before this fix keep the stale count in [iterations].
         */
        val finishedIterations: Long get() = maxOf(iterations, populations.sumOf { it.iterations })
        /** HTTP requests played: same reason, the per-page counts come from the complete output (`teardown()` included). */
        val playedRequests: Long get() = maxOf(requests, transactions.sumOf { it.count })
        /** Number of failed HTTP requests: counted per page when possible, else estimated from [errorRate]. */
        val failedRequests: Long get() = if (transactions.any { it.count > 0 }) transactions.sumOf { it.errors } else Math.round(errorRate * requests)
        /**
         * Share of failed HTTP requests = [failedRequests] / [playedRequests] when the pages were counted (the same pair is
         * shown as « N sur M »), else k6's own rate.
         */
        val failedRate: Double get() = if (transactions.any { it.count > 0 } && playedRequests > 0) failedRequests.toDouble() / playedRequests else errorRate
        /**
         * Verdict of the summary: "failed" (k6 failure or SLA thresholds exceeded), "partial" (stopped by the user, or
         * no iteration finished: the times only cover the start of the paths), "ok" otherwise.
         */
        val status: String get() = when {
            !success -> "failed"
            ending == "stopped" || finishedIterations == 0L -> "partial"
            else -> "ok"
        }
        val reason: String get() = when {
            ending == "failed" -> error ?: "Échec de k6"
            slaFailed -> "Seuils SLA dépassés"
            ending == "stopped" -> "Arrêté par l'utilisateur"
            ending == "max-duration" -> "Durée maximale atteinte"
            finishedIterations == 0L -> "Scénario terminé sans itération complète"
            else -> "Terminé"
        }
        /** "12/11 11:59 · TU · 10 % · 1m58s" */
        val label: String get() = name.ifBlank {
            DateTimeFormatter.ofPattern("dd/MM HH:mm").format(LocalDateTime.ofInstant(Instant.ofEpochMilli(startedAt), ZoneId.systemDefault())) +
                " · $scenario · $loadPercent % · ${fmtDuration(durationSeconds)}"
        }
    }

    /** Exit code of k6 when thresholds were crossed. */
    const val K6_THRESHOLDS_FAILED = 99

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
        // the REST counters of k6 stop one second before its exit: complete them with the counts of the full JSON output
        val counted = transactions.sumOf { it.count }
        val result = Result(
            id = id, name = "", project = project, scenario = prepared.scenarioName, startedAt = startedAt,
            durationSeconds = snapshot.elapsedSeconds, loadPercent = options.loadPercent, maxVus = prepared.maxVus,
            neoloadMaxVus = prepared.neoloadMaxVus, maxDurationSeconds = options.maxDurationSeconds,
            thinkTimes = options.thinkTimes, applySla = options.applySla, ending = ending, exitCode = snapshot.exitCode,
            error = snapshot.error, requests = maxOf(snapshot.requests, counted), rps = snapshot.rps, avgMs = snapshot.avgMs, p95Ms = snapshot.p95Ms,
            errorRate = if (counted > 0) transactions.sumOf { it.errors }.toDouble() / counted else snapshot.errorRate,
            iterations = maxOf(snapshot.iterations, snapshot.populations.sumOf { it.iterations }), transactions = transactions, errors = snapshot.errors,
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

    /** Below this many measures, the p95 of a page is only indicative (shown with a warning). */
    const val LOW_SAMPLES = 20

    /**
     * An observation of the summary: [level] "ko" (Bloquant), "warn" (À vérifier) or "info"; [tab] the Results K6 sub-tab
     * that shows the evidence; [transaction] the transaction it is about (its curves can be shown); [action] what to do.
     */
    data class Note(val level: String, val text: String, val tab: String? = null, val transaction: String? = null, val action: String? = null)

    /** "Bloquant", "À vérifier", "Info". */
    @JvmStatic
    fun levelLabel(level: String): String = when (level) { "ko" -> "Bloquant"; "warn" -> "À vérifier"; else -> "Info" }

    /** Automatic observations shown in the summary, most serious first. */
    @JvmStatic
    fun notes(r: Result): List<Note> {
        val out = mutableListOf<Note>()
        if (r.ending == "failed") out += Note("ko", "k6 a échoué" + (r.error?.takeIf { it.isNotBlank() }?.let { " : $it" } ?: "") + ".", "Journal k6",
            action = "Lire la fin du journal k6 : erreur du script, binaire k6 sans l'extension requise, réseau.")
        r.thresholds.filter { it.failed == true }.forEach { t ->
            out += Note("ko", "Seuil SLA dépassé : ${t.metric} ${t.conditions}" + (measured(r, t)?.let { " (mesuré : $it)" } ?: "") + ".", "Seuils (SLA)",
                action = "Regarder les pages les plus lentes et leurs courbes pour trouver ce qui dépasse.")
        }
        if (r.exitCode == K6_THRESHOLDS_FAILED && r.thresholds.none { it.failed == true })
            out += Note("ko", "k6 signale des seuils SLA dépassés (code $K6_THRESHOLDS_FAILED).", "Journal k6",
                action = "Lire le résumé de fin de k6 dans le journal : il donne chaque seuil et sa valeur.")
        val iterations = r.finishedIterations
        val requests = r.playedRequests
        val firstIteration = "la première itération (Init + Actions" + (if (r.thinkTimes) ", think times compris" else "") + ")"
        val upTo = "Aucune itération terminée en ${fmtDuration(r.durationSeconds)}"
        val partial = "Les temps ne couvrent que le début du parcours."
        if (requests == 0L && iterations == 0L) {
            if (r.ending != "failed") out += Note("warn", "Aucune requête jouée et aucune itération terminée.", "Journal k6",
                action = "Lire le journal k6 : le script échoue-t-il dès l'Init ?")
        } else if (requests == 0L) {
            out += Note("info", "Aucune requête HTTP : le scénario ne joue que des actions non HTTP (SAP GUI, Kafka, SQL), les temps par page ne s'appliquent pas.")
        } else if (iterations == 0L) when (r.ending) {
            "max-duration" -> out += Note("warn", "$upTo : $firstIteration dure plus longtemps que la durée max (${fmtDuration(r.maxDurationSeconds)}). $partial",
                action = "Relancer avec une durée max plus longue" + (if (r.thinkTimes) " ou sans think times" else "") + " (Runtime → K6 → Options…).")
            "stopped" -> out += Note("warn", "$upTo : le run a été arrêté avant la fin de $firstIteration. $partial",
                action = "Relancer et laisser finir au moins une itération" + (if (r.thinkTimes) ", ou jouer sans think times pour aller plus vite" else "") + ".")
            "finished" -> out += Note("warn", "$upTo : chaque itération a été interrompue (erreur ou exception) ou le scénario a fini avant la fin de $firstIteration.",
                "Journal k6", action = "Chercher dans le journal k6 l'erreur qui interrompt les itérations, ou allonger la durée du scénario.")
            else -> Unit // k6 failure: the "ko" note explains it
        }
        if (r.ending == "max-duration") out += Note("info", "Durée maximale atteinte (${fmtDuration(r.maxDurationSeconds)}) : " +
            "le scénario a été arrêté avant sa fin prévue.", action = "Pour jouer tout le scénario : durée max 0 dans Runtime → K6 → Options….")
        if (r.ending == "stopped" && r.slaFailed) out += Note("info", "Arrêté par l'utilisateur après ${fmtDuration(r.durationSeconds)} : résultats partiels.")
        val total = r.errors.sumOf { it.count }
        val top = r.errors.maxByOrNull { it.count }
        if (top != null && total > 0) {
            val detail = "statut ${top.status}" + (top.error?.takeIf { it.isNotBlank() }?.let { ", $it" } ?: "")
            val action = "Rejouer le parcours avec le Check User Path K6 pour voir la réponse de cette requête."
            if (r.errors.size == 1) out += Note("warn", "Toutes les erreurs (${group(total)}) viennent de ${top.request} ($detail).", "Erreurs", action = action)
            else (top.count * 100 / total).let { share ->
                if (share >= 50) out += Note("warn", "$share % des erreurs viennent de ${top.request} ($detail).", "Erreurs", action = action)
            }
        }
        val measured = r.transactions.filter { it.count > 0 }
        if (measured.size >= 3) {
            val median = percentile(measured.map { it.p95Ms }.sorted(), 50.0)
            val slowest = measured.maxByOrNull { it.p95Ms }!!
            if (isOutlier(slowest.p95Ms, median)) out += Note("info", "« ${pageOf(slowest.name)} » est la page la plus lente : p95 " +
                "${group(Math.round(slowest.p95Ms))} ms, ${Math.round(slowest.p95Ms / median)}× la médiane des pages (${group(Math.round(median))} ms).",
                "Graphiques", slowest.name, action = "Ouvrir sa courbe : un pic isolé ou une lenteur constante ?")
        }
        val few = measured.count { it.count < LOW_SAMPLES }
        if (few > 0) out += Note("info", if (few == measured.size) "Moins de $LOW_SAMPLES mesures par page : les p95 sont indicatifs."
            else "$few page(s) sur ${measured.size} ont moins de $LOW_SAMPLES mesures : leur p95 est indicatif.", "Valeurs",
            action = "Relancer plus longtemps ou avec plus de VU : sous $LOW_SAMPLES mesures, le p95 est la valeur maximale.")
        val order = listOf("ko", "warn", "info")
        return out.sortedBy { order.indexOf(it.level) }
    }

    /** One axis of « Peut-on se fier à ce run ? »: [level] "ok", "warn", "ko" or "none" (does not apply). */
    data class Axis(val name: String, val level: String, val text: String)

    /**
     * Answer to « Peut-on se fier à ce run ? »: [level] "ok" (Oui), "reserve" (Oui, avec réserves), "no" (Pas encore),
     * "problem" (Oui, et il signale un problème) or "ko" (Non: k6 failed); [axes]: Exécution, Fiabilité des mesures, Performance (SLA).
     * Distinct from [Result.status], which says how k6 ended.
     */
    data class Trust(val answer: String, val level: String, val reason: String, val axes: List<Axis>)

    @JvmStatic
    fun trust(r: Result): Trust {
        val iterations = r.finishedIterations
        val requests = r.playedRequests
        val exec = when {
            r.ending == "failed" -> Axis("Exécution", "ko", "k6 s'est arrêté en erreur")
            r.ending == "stopped" -> Axis("Exécution", "warn", "arrêté par l'utilisateur après ${fmtDuration(r.durationSeconds)} · ${iterationsText(iterations)}")
            r.ending == "max-duration" -> Axis("Exécution", "warn", "coupé à la durée max (${fmtDuration(r.maxDurationSeconds)}) · ${iterationsText(iterations)}")
            iterations == 0L -> Axis("Exécution", "warn", "scénario terminé · aucune itération terminée")
            else -> Axis("Exécution", "ok", "scénario joué jusqu'au bout · ${iterationsText(iterations)}")
        }
        val measured = r.transactions.filter { it.count > 0 }
        val few = measured.count { it.count < LOW_SAMPLES }
        val fewText = "$few page(s) sur ${measured.size} avec moins de $LOW_SAMPLES mesures"
        val reliability = when {
            requests == 0L -> Axis("Fiabilité des mesures", "none", "aucune requête HTTP mesurée")
            iterations == 0L -> Axis("Fiabilité des mesures", "warn", "seul le début du parcours est mesuré" + (if (few > 0) " · $fewText" else ""))
            few > 0 && few == measured.size -> Axis("Fiabilité des mesures", "warn", "moins de $LOW_SAMPLES mesures par page : p95 = valeur max")
            few > 0 -> Axis("Fiabilité des mesures", "warn", fewText)
            measured.isEmpty() -> Axis("Fiabilité des mesures", "warn", "statistiques par page indisponibles")
            else -> Axis("Fiabilité des mesures", "ok", "au moins ${group(measured.minOf { it.count })} mesures par page")
        }
        val failedRate = r.failedRate
        val errors = when {
            requests == 0L -> ""
            failedRate == 0.0 -> " · aucune erreur sur ${group(requests)} requêtes"
            else -> " · ${fmtPct(failedRate)} d'erreurs (${group(r.failedRequests)} sur ${group(requests)})"
        }
        val crossed = r.thresholds.count { it.failed == true }
        val sla = when {
            crossed > 0 -> Axis("Performance (SLA)", "ko", "$crossed seuil(s) sur ${r.thresholds.size} dépassé(s)$errors")
            r.exitCode == K6_THRESHOLDS_FAILED -> Axis("Performance (SLA)", "ko", "k6 signale des seuils dépassés (code $K6_THRESHOLDS_FAILED)$errors")
            r.thresholds.isEmpty() -> Axis("Performance (SLA)", if (failedRate > 0) "warn" else "none",
                (if (r.applySla) "aucun seuil SLA dans le scénario" else "seuils SLA ignorés") + errors)
            r.thresholds.any { it.failed == null } -> Axis("Performance (SLA)", "warn", "état des seuils SLA inconnu$errors")
            // errors with respected thresholds that do not look at errors: the SLA says nothing about them
            failedRate > 0 && r.thresholds.none { it.metric.substringBefore('{').trim() in setOf("http_req_failed", "checks") } ->
                Axis("Performance (SLA)", "warn", "${r.thresholds.size} seuil(s) respecté(s), aucun sur les erreurs$errors")
            else -> Axis("Performance (SLA)", "ok", "${r.thresholds.size} seuil(s) respecté(s)$errors")
        }
        val axes = listOf(exec, reliability, sla)
        return when {
            r.ending == "failed" -> Trust("Non", "ko", "k6 s'est arrêté en erreur : les mesures ne sont pas exploitables.", axes)
            r.ending == "stopped" || iterations == 0L -> Trust("Pas encore", "no", when {
                requests == 0L && iterations == 0L -> "rien n'a été mesuré."
                iterations == 0L -> "les mesures ne couvrent que le début du parcours."
                else -> "le run a été arrêté avant la fin du scénario."
            }, axes)
            sla.level == "ko" -> Trust("Oui, et il signale un problème", "problem", "le run est exploitable et des seuils SLA sont dépassés.", axes)
            axes.any { it.level == "warn" } -> Trust("Oui, avec réserves", "reserve",
                axes.filter { it.level == "warn" }.joinToString(" ; ") { it.name.lowercase(Locale.FRENCH) + " : " + it.text } + ".", axes)
            else -> Trust("Oui", "ok", "scénario joué jusqu'au bout" +
                (if (reliability.level == "ok") ", mesures suffisantes" else if (requests == 0L) " (actions non HTTP : pas de temps par page)" else "") +
                (if (sla.level == "ok") ", seuils SLA respectés" else "") + ".", axes)
        }
    }

    /** Title of the verdict banner, from [Result.status] (and why a run is partial). */
    @JvmStatic
    fun statusTitle(r: Result): String = when (r.status) {
        "failed" -> "✖ Test en échec"
        "partial" -> if (r.ending == "finished") "⚠ Aucune itération terminée — résultats partiels" else "⚠ Interrompu — résultats partiels"
        else -> "✔ Test réussi"
    }

    /** Highest number of active VUs of the run (per-second points), 0 if unknown. */
    @JvmStatic
    fun peakVus(r: Result): Int = r.points.maxOfOrNull { it.vus } ?: 0

    /**
     * "1 VU (10 % des 2 VU NeoLoad)"; with fewer active VUs than [Result.maxVus] (the sum of the populations: they may
     * not overlap), "13 VU prévus (…) · pic atteint 3 VU", without concluding that the load was not reached.
     */
    @JvmStatic
    fun loadText(r: Result): String {
        val peak = peakVus(r)
        val planned = " (${r.loadPercent} % des ${r.neoloadMaxVus} VU NeoLoad)"
        return if (peak in 1 until r.maxVus) "${r.maxVus} VU prévus$planned · pic atteint $peak VU" else "${r.maxVus} VU$planned"
    }

    private fun iterationsText(n: Long) = if (n == 0L) "aucune itération terminée" else "${group(n)} itération(s) terminée(s)"

    private val CONDITION = Regex("""^\s*(p\((\d+(?:\.\d+)?)\)|avg|med|min|max|rate|count)\s*(<=|>=|==|!=|<|>)\s*-?[\d.]+\s*$""")
    private val GROUP_TAG = Regex("""group:(::[^,}]*)""")

    /**
     * Value measured for the conditions of a threshold when the saved result has it ("2 100 ms", "1,01 %"), else null:
     * global http_req_duration avg / p(95), http_req_failed rate, http_reqs rate / count, iterations count, and the
     * percentiles of a group sub-metric (`http_req_duration{group:::01 - Home}`) from the statistics of that page.
     */
    @JvmStatic
    fun measured(r: Result, t: K6ScenarioRunner.ThresholdStat): String? {
        val base = t.metric.substringBefore('{').trim()
        val tag = GROUP_TAG.find(t.metric)?.groupValues?.get(1)
        val tx = tag?.let { g -> r.transactions.firstOrNull { it.name == groupName(g) } }
        if (tag != null && tx == null) return null
        val several = t.conditions.contains(',')
        val values = t.conditions.split(',').mapNotNull { c ->
            val m = CONDITION.find(c) ?: return@mapNotNull null
            val agg = m.groupValues[1]
            val p = m.groupValues[2].toDoubleOrNull()
            val v = when (base) {
                "http_req_duration" -> if (tx != null) when {
                    agg == "avg" -> fmtMs(tx.avgMs); agg == "min" -> fmtMs(tx.minMs); agg == "max" -> fmtMs(tx.maxMs)
                    agg == "med" || p == 50.0 -> fmtMs(tx.p50Ms); p == 90.0 -> fmtMs(tx.p90Ms); p == 95.0 -> fmtMs(tx.p95Ms); p == 99.0 -> fmtMs(tx.p99Ms)
                    else -> null
                } else when { agg == "avg" -> fmtMs(r.avgMs); p == 95.0 -> fmtMs(r.p95Ms); else -> null }
                "http_req_failed" -> if (agg != "rate") null else if (tx == null) fmtPct(r.failedRate)
                    else if (tx.count > 0) fmtPct(tx.errors.toDouble() / tx.count) else null
                "http_reqs" -> if (tx != null) (if (agg == "count") group(tx.count) else null)
                    else when (agg) { "rate" -> fmtRate(r.rps); "count" -> group(r.playedRequests); else -> null }
                "iterations" -> if (tx == null && agg == "count") group(r.finishedIterations) else null
                else -> null
            }
            v?.let { if (several) "$agg $it" else it }
        }
        return values.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    /**
     * The run to compare [r] with: the most recent earlier run of the same scenario with the same load (same %, same
     * number of VUs) and the same think-time option, played to its end or to the max duration with at least one finished
     * iteration; null when there is none (a comparison would mislead).
     */
    @JvmStatic
    fun reference(r: Result, all: List<Result>): Result? =
        all.filter { it.id != r.id && it.startedAt < r.startedAt && it.scenario == r.scenario && it.loadPercent == r.loadPercent &&
            it.maxVus == r.maxVus && it.thinkTimes == r.thinkTimes && it.finishedIterations > 0 &&
            it.ending != "failed" && it.ending != "stopped" }.maxByOrNull { it.startedAt }

    /**
     * A key figure compared with the reference run. [significant]: for times, |Δ| ≥ 30 % and ≥ 100 ms (the rule of
     * « Compare validation NL vs K6 »); for errors, ≥ 1 point. [worse]: the change goes the wrong way.
     */
    data class Delta(val label: String, val before: String, val after: String, val change: String, val significant: Boolean, val worse: Boolean)

    @JvmStatic
    fun compare(cur: Result, ref: Result): List<Delta> {
        fun pctChange(a: Double, b: Double) = if (a > 0) (b - a) * 100 / a else 0.0
        fun signed(v: Double, unit: String) = if (abs(v) < 0.5) "=" else (if (v > 0) "+" else "-") + String.format(Locale.ROOT, "%.0f", abs(v)) + unit
        // a figure at 0 on one side only (k6 stopped before its first REST read, run without HTTP): no percentage
        fun oneSided(a: Double, b: Double) = (a <= 0) != (b <= 0)
        fun time(label: String, a: Double, b: Double) = if (oneSided(a, b)) Delta(label, fmtMs(a), fmtMs(b), "n/d", false, false)
            else pctChange(a, b).let { c -> Delta(label, fmtMs(a), fmtMs(b), signed(c, " %"), abs(b - a) >= 100 && abs(c) >= 30, b > a) }
        val e = (cur.failedRate - ref.failedRate) * 100
        return listOf(
            time("p95", ref.p95Ms, cur.p95Ms),
            time("temps moyen", ref.avgMs, cur.avgMs),
            Delta("erreurs", fmtPct(ref.failedRate), fmtPct(cur.failedRate),
                if (abs(e) < 0.005) "=" else (if (e > 0) "+" else "-") + String.format(Locale.ROOT, "%.2f", abs(e)).replace('.', ',') + " pt", abs(e) >= 1.0, e > 0),
            if (oneSided(ref.rps, cur.rps)) Delta("débit", fmtRate(ref.rps), fmtRate(cur.rps), "n/d", false, false)
            else Delta("débit", fmtRate(ref.rps), fmtRate(cur.rps), signed(pctChange(ref.rps, cur.rps), " %"), false, cur.rps < ref.rps),
        )
    }

    /** 1234.4 → "1 234 ms". */
    @JvmStatic
    fun fmtMs(v: Double): String = group(Math.round(v)) + " ms"

    /** 0.0101 → "1,01 %", 0 → "0 %". */
    @JvmStatic
    fun fmtPct(rate: Double): String =
        if (rate == 0.0) "0 %" else String.format(Locale.ROOT, "%.2f", rate * 100).replace('.', ',') + " %"

    /** 0.73 → "0,7 req/s". */
    @JvmStatic
    fun fmtRate(rps: Double): String = String.format(Locale.ROOT, "%.1f", rps).replace('.', ',') + " req/s"

    /** The summary as plain text, to paste in a mail or a report ([ref]: run it is compared with, or null). */
    @JvmStatic
    @JvmOverloads
    fun summaryText(r: Result, ref: Result? = null): String = buildString {
        val zone = ZoneId.systemDefault()
        val start = LocalDateTime.ofInstant(Instant.ofEpochMilli(r.startedAt), zone)
        val iterations = r.finishedIterations
        val requests = r.playedRequests
        appendLine("Résultat k6 — scénario ${r.scenario} — ${DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").format(start)} → " +
            "${DateTimeFormatter.ofPattern("HH:mm:ss").format(start.plusSeconds(r.durationSeconds))} (${fmtDuration(r.durationSeconds)})")
        appendLine("${statusTitle(r)} · ${r.reason}")
        val tr = trust(r)
        appendLine("Peut-on se fier à ce run ? ${tr.answer} — ${tr.reason}")
        for (a in tr.axes) appendLine("  ${mark(a.level)} ${a.name} : ${a.text}")
        appendLine("Charge : ${loadText(r)} · think times ${if (r.thinkTimes) "joués" else "non joués"} · SLA ${if (r.applySla) "appliqués" else "ignorés"} · " +
            "durée max ${if (r.maxDurationSeconds > 0) fmtDuration(r.maxDurationSeconds) else "celle du scénario"}")
        appendLine()
        appendLine("Requêtes ${group(requests)} (${fmtRate(r.rps)}) · Temps moyen ${fmtMs(r.avgMs)} · p95 ${fmtMs(r.p95Ms)} · Erreurs ${fmtPct(r.failedRate)} " +
            "(${group(r.failedRequests)} sur ${group(requests)}) · Itérations terminées ${group(iterations)} · Durée ${fmtDuration(r.durationSeconds)}")
        if (ref != null) appendLine("Par rapport au run du ${DateTimeFormatter.ofPattern("dd/MM HH:mm").format(LocalDateTime.ofInstant(Instant.ofEpochMilli(ref.startedAt), zone))} : " +
            compare(r, ref).joinToString(" · ") { "${it.label} ${it.before} → ${it.after} (${it.change})" })
        val notes = notes(r)
        if (notes.isNotEmpty()) {
            appendLine()
            appendLine("Constats")
            for (n in notes) {
                appendLine("  [${levelLabel(n.level)}] ${n.text}")
                n.action?.let { appendLine("      Que faire : $it") }
            }
        }
        val slow = r.transactions.filter { it.count > 0 }.sortedByDescending { it.p95Ms }.take(5)
        if (slow.isNotEmpty()) {
            appendLine()
            appendLine("Pages les plus lentes (p95 des requêtes de chaque page)")
            appendLine(String.format(Locale.ROOT, "  %10s  %10s  %6s  %s", "p95", "Moy.", "Nb", "Page"))
            for (t in slow) appendLine(String.format(Locale.ROOT, "  %10s  %10s  %6s  %s%s", fmtMs(t.p95Ms), fmtMs(t.avgMs), group(t.count), t.name,
                if (t.count < LOW_SAMPLES) "  (p95 = max, n < $LOW_SAMPLES)" else ""))
        }
        if (r.errors.isNotEmpty()) {
            appendLine()
            appendLine("Erreurs principales")
            for (x in r.errors.sortedByDescending { it.count }.take(3))
                appendLine("  ${group(x.count)} × ${x.request} — statut ${x.status}" + (x.error?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""))
        }
        if (r.thresholds.isNotEmpty()) {
            appendLine()
            appendLine("Seuils SLA")
            for (t in r.thresholds) appendLine("  ${when (t.failed) { true -> "✖"; false -> "✔"; null -> "—" }} ${t.metric} ${t.conditions}" +
                (measured(r, t)?.let { " (mesuré : $it)" } ?: ""))
        }
        if (r.populations.isNotEmpty()) {
            appendLine()
            appendLine("Populations")
            for (p in r.populations) appendLine("  ${p.population} : ${group(p.iterations)} itération(s), ${group(p.requests)} requête(s), ${group(p.errors)} erreur(s)")
        }
        if (r.targets.isNotEmpty()) {
            appendLine()
            appendLine("Cibles : " + r.targets.joinToString(", "))
        }
        if (r.command.isNotEmpty()) appendLine("Commande : " + commandLine(r.command))
    }

    private fun mark(level: String) = when (level) { "ok" -> "✔"; "warn" -> "⚠"; "ko" -> "✖"; else -> "–" }

    /** The k6 command as it could be typed again (arguments with spaces quoted). */
    @JvmStatic
    fun commandLine(command: List<String>): String =
        command.joinToString(" ") { if (it.isEmpty() || it.any { c -> c.isWhitespace() || c == '"' }) "\"" + it.replace("\"", "\\\"") + "\"" else it }

    /** Median p95 of the measured pages of [r] (0 when nothing was measured). */
    @JvmStatic
    fun medianP95(r: Result): Double = percentile(r.transactions.filter { it.count > 0 }.map { it.p95Ms }.sorted(), 50.0)

    /** A page much slower than the others: p95 ≥ 3 × the median of the pages and ≥ 1 s. */
    @JvmStatic
    fun isOutlier(p95Ms: Double, medianMs: Double): Boolean = medianMs > 0 && p95Ms >= 3 * medianMs && p95Ms >= 1000

    /** Last level of a transaction name ("A › B › /page" → "/page"). */
    @JvmStatic
    fun pageOf(name: String): String = name.substringAfterLast(" › ")

    /** Levels above the page ("A › B › /page" → "A › B"; "" for a top-level name). */
    @JvmStatic
    fun parentOf(name: String): String = if (name.contains(" › ")) name.substringBeforeLast(" › ") else ""

    /** 12345 → "12 345" (no-break space, readable in French). */
    @JvmStatic
    fun group(v: Long): String = String.format(Locale.ROOT, "%,d", v).replace(',', ' ')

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
    @JvmOverloads
    fun html(r: Result, ref: Result? = null): String {
        fun e(s: String?) = (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        fun n(d: Double) = String.format(Locale.ROOT, "%.0f", d)
        val date = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").format(LocalDateTime.ofInstant(Instant.ofEpochMilli(r.startedAt), ZoneId.systemDefault()))
        val sb = StringBuilder()
        sb.append("<!doctype html><html lang='fr'><head><meta charset='utf-8'><title>").append(e("Résultat k6 — " + r.scenario)).append("</title><style>")
        sb.append("body{font-family:-apple-system,Segoe UI,sans-serif;margin:24px;color:#222}h1{font-size:20px}h2{font-size:15px;margin-top:24px}")
        sb.append("table{border-collapse:collapse;width:100%;font-size:13px}td,th{border-bottom:1px solid #e5e5e5;padding:4px 6px;text-align:left}")
        sb.append("th{color:#666;font-weight:500}td.n,th.n{text-align:right}.ok{color:#2e7d32}.ko{color:#c62828}.warn{color:#8a5200}")
        sb.append(".k{display:inline-block;background:#f4f4f2;border-radius:6px;padding:6px 10px;margin:0 6px 6px 0}.k b{display:block;font-size:17px}")
        sb.append("</style></head><body>")
        sb.append("<h1>Résultat k6 — ").append(e(r.scenario)).append("</h1>")
        sb.append("<p class='").append(when (r.status) { "failed" -> "ko"; "partial" -> "warn"; else -> "ok" }).append("'><b>")
            .append(statusTitle(r)).append("</b> · ").append(e(r.reason)).append("</p>")
        val tr = trust(r)
        sb.append("<p><b>Peut-on se fier à ce run ? ").append(e(tr.answer)).append("</b> — ").append(e(tr.reason)).append("<br>")
        for (a in tr.axes) sb.append("<span class='").append(when (a.level) { "ok" -> "ok"; "warn" -> "warn"; "ko" -> "ko"; else -> "" }).append("'>")
            .append(mark(a.level)).append(' ').append(e(a.name)).append("</span> : ").append(e(a.text)).append("<br>")
        sb.append("</p>")
        for (note in notes(r)) sb.append("<p class='").append(when (note.level) { "ko" -> "ko"; "warn" -> "warn"; else -> "" }).append("'><b>")
            .append(levelLabel(note.level)).append("</b> · ").append(e(note.text))
            .append(note.action?.let { "<br><span style='color:#555'>Que faire : " + e(it) + "</span>" } ?: "").append("</p>")
        sb.append("<p>Début : ").append(date).append(" · durée : ").append(fmtDuration(r.durationSeconds)).append(" · charge : ")
            .append(e(loadText(r))).append("</p>")
        for ((k, v) in listOf("Requêtes" to group(r.playedRequests), "Débit moyen" to fmtRate(r.rps),
                "Temps moyen" to fmtMs(r.avgMs), "p95" to fmtMs(r.p95Ms),
                "Erreurs" to fmtPct(r.failedRate) + " (" + group(r.failedRequests) + " sur " + group(r.playedRequests) + ")",
                "Itérations terminées" to group(r.finishedIterations))) sb.append("<span class='k'>").append(k).append("<b>").append(e(v)).append("</b></span>")
        if (ref != null) sb.append("<p>Par rapport au run du ")
            .append(DateTimeFormatter.ofPattern("dd/MM HH:mm").format(LocalDateTime.ofInstant(Instant.ofEpochMilli(ref.startedAt), ZoneId.systemDefault())))
            .append(" : ").append(compare(r, ref).joinToString(" · ") { d ->
                "${e(d.label)} ${e(d.before)} → ${e(d.after)} <span class='" + (if (!d.significant) "" else if (d.worse) "ko" else "ok") + "'>(${e(d.change)})</span>"
            }).append("</p>")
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
        if (r.thresholds.isEmpty()) sb.append(if (r.applySla) "<p>Aucun seuil dans le scénario.</p>" else "<p>Seuils SLA ignorés pour ce run.</p>") else {
            sb.append("<table><tr><th>Métrique</th><th>Condition</th><th>État</th></tr>")
            for (t in r.thresholds) sb.append("<tr><td>").append(e(t.metric)).append("</td><td>").append(e(t.conditions))
                .append(measured(r, t)?.let { " <span style='color:#666'>(mesuré : " + e(it) + ")</span>" } ?: "").append("</td><td class='")
                .append(if (t.failed == true) "ko'>dépassé" else if (t.failed == false) "ok'>respecté" else "'>—").append("</td></tr>")
            sb.append("</table>")
        }
        sb.append("<p style='color:#888;font-size:12px'>Cibles : ").append(e(r.targets.joinToString(", "))).append("<br>Commande : <code>")
            .append(e(commandLine(r.command))).append("</code></p></body></html>")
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

package com.neotys.k6.validate

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.neotys.k6.converter.ConversionConfig
import com.neotys.k6.converter.ConversionPipeline
import com.neotys.k6.generator.ScenarioGenerator
import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Runs a NeoLoad scenario with k6 on this machine and exposes live metrics (Runtime K6 tab, "Lancer").
 *
 * [prepare] exports the scenario's User Paths and writes a scenario file whose load is scaled to
 * [Options.loadPercent] % of the NeoLoad users; [start] runs `k6 run` with the REST API on a free
 * port and `--out json`. Live values come from the REST API (VUs, request count and rate, durations,
 * failed rate, thresholds) and from the JSON output read as it grows (per second series, per
 * transaction, per population, errors). The run is stopped through the REST API, by the user or
 * when [Options.maxDurationSeconds] is reached.
 */
class K6ScenarioRunner(private val pipeline: ConversionPipeline = ConversionPipeline()) {

    data class Options(
        val k6Binary: String,
        val env: Map<String, String> = emptyMap(),
        /** Percentage of the NeoLoad virtual users (1-100): 70 VU at 10 % → 7 VU. */
        val loadPercent: Int = 10,
        /** The run is stopped after this many seconds (0 = scenario duration). */
        val maxDurationSeconds: Long = 600,
        val thinkTimes: Boolean = true,
        /** SLA profiles of the scenario become k6 thresholds. */
        val applySla: Boolean = true,
        /** Start k6's built-in web dashboard (http://localhost:5665). */
        val webDashboard: Boolean = false,
        /** Proxy: `config/proxy.env` of the export, applied to k6's environment like the launchers. */
        val proxy: com.neotys.k6.config.ProxyConfig? = null,
    )

    data class Prepared(
        val scenarioName: String,
        val workDir: Path,
        val scenarioFile: Path,
        val scenarioContent: String,
        /** Population name → k6 scenario key (exec function). */
        val populationKeys: Map<String, String>,
        /** Population name → User Paths played (with their distribution). */
        val populationPaths: Map<String, List<String>>,
        /** Planned duration of the run in seconds (scenario duration capped by maxDuration), null if unknown. */
        val plannedSeconds: Long?,
        /** Max number of VUs after scaling. */
        val maxVus: Int,
        /** NeoLoad max number of VUs, before scaling. */
        val neoloadMaxVus: Int,
        /** Base URLs the run sends requests to. */
        val targets: List<String>,
        /** One (metric, condition) pair per k6 threshold: `'http_req_duration': ['p(95)<500', 'avg<200']` gives two. */
        val thresholds: List<Pair<String, String>>,
        val warnings: List<String>,
    )

    data class Point(val second: Long, val vus: Int, val rps: Double, val avgMs: Double, val p95Ms: Double, val errors: Int)
    data class GroupStat(val name: String, val count: Long, val errors: Long, val avgMs: Double, val p95Ms: Double, val maxMs: Double)
    data class PopulationStat(val population: String, val key: String, val iterations: Long, val requests: Long, val errors: Long)
    data class ErrorStat(val request: String, val status: Int, val error: String?, val count: Long)
    /**
     * State of one k6 threshold ([conditions] = its expression, `p(95)<500`; results saved before the fix hold
     * every condition of the metric, comma separated, with the state of the metric). [failed]: true = crossed,
     * null = not known yet. See [thresholdState] for where the state comes from.
     */
    data class ThresholdStat(val metric: String, val conditions: String, val failed: Boolean?)

    enum class State { PREPARING, RUNNING, STOPPING, FINISHED, FAILED }

    data class Snapshot(
        val state: State,
        val elapsedSeconds: Long,
        val plannedSeconds: Long?,
        val vus: Int,
        val maxVus: Int,
        val requests: Long,
        val rps: Double,
        val avgMs: Double,
        val p95Ms: Double,
        val errorRate: Double,
        val iterations: Long,
        val points: List<Point>,
        val groups: List<GroupStat>,
        val populations: List<PopulationStat>,
        val errors: List<ErrorStat>,
        val thresholds: List<ThresholdStat>,
        val exitCode: Int?,
        val stoppedByUser: Boolean,
        val stoppedAtMaxDuration: Boolean,
        val error: String?,
        /** Id of the saved result (Results K6 tab) once the run is over, if it was saved. */
        val resultId: String? = null,
    )

    // ------------------------------------------------------------------ preparation

    /** Exports the scenario and its User Paths to [workDir] and writes the scaled k6 scenario file. */
    fun prepare(projectDir: Path, scenarioName: String, options: Options, workDir: Path): Prepared {
        val project = pipeline.parseProject(projectDir).project
        val scenario = project.scenarios.find { it.name == scenarioName }
            ?: throw IllegalArgumentException("Scénario « $scenarioName » introuvable dans le projet")
        val populationPaths = scenario.populations.associate { pop ->
            pop.name to (project.populations.find { it.name == pop.name }?.userPaths?.map { it.name } ?: emptyList())
        }
        val paths = populationPaths.values.flatten().distinct()
        if (paths.isEmpty()) throw IllegalArgumentException("Aucun parcours à jouer : les populations du scénario sont vides")

        Files.createDirectories(workDir)
        workDir.toFile().listFiles()?.forEach { it.deleteRecursively() }
        val outDir = workDir.resolve("k6-export")
        pipeline.execute(ConversionConfig(
            projectDir = projectDir,
            outputDir = outDir,
            userPathFilter = paths.toSet(),
            scenarioName = scenarioName,
            generateReadme = false,
            generateReport = false,
            proxy = options.proxy,
        ))
        if (!options.thinkTimes) {
            Files.list(outDir.resolve("scripts")).use { s -> s.filter { it.toString().endsWith(".js") }.forEach { K6Validator.withoutThinkTimesIn(it) } }
        }

        val scaled = scale(scenario, options.loadPercent)
        val warnings = mutableListOf<String>()
        val context = ScenarioGenerator.Context()
        val content = ScenarioGenerator.generateScenarioFile(
            scaled, if (options.applySla) project.slaProfiles else emptyList(), project.populations, emptyMap(), context,
        )
        warnings += context.warnings
        val scenarioFile = outDir.resolve("scenarios").resolve("${SanitizeName.toFileName(scenarioName)}-local-run.js")
        Files.createDirectories(scenarioFile.parent)
        Files.writeString(scenarioFile, content)

        val scenarioSeconds = scaled.populations.mapNotNull { plannedSeconds(it) }.maxOrNull()
        val planned = when {
            options.maxDurationSeconds <= 0 -> scenarioSeconds
            scenarioSeconds == null -> options.maxDurationSeconds
            else -> minOf(scenarioSeconds, options.maxDurationSeconds)
        }
        val targets = targetsOf(project, paths)
        return Prepared(
            scenarioName = scenarioName,
            workDir = workDir,
            scenarioFile = scenarioFile,
            scenarioContent = content,
            populationKeys = scenario.populations.associate { it.name to SanitizeName.toJsIdentifier(it.name) },
            populationPaths = populationPaths,
            plannedSeconds = planned,
            maxVus = scaled.populations.sumOf { maxUsers(it.loadPolicy) },
            neoloadMaxVus = scenario.populations.sumOf { maxUsers(it.loadPolicy) },
            targets = targets,
            thresholds = thresholdsOf(content),
            warnings = warnings,
        )
    }

    // ------------------------------------------------------------------ run

    /** A running k6 process: [snapshot] is safe to call from any thread. */
    inner class Run internal constructor(
        val prepared: Prepared,
        private val options: Options,
        private val onLog: (String) -> Unit,
        /** Where the result is saved at the end (null = not saved). */
        private val resultsRoot: Path?,
        private val projectName: String,
    ) {
        private val mapper = ObjectMapper()
        private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        private val port = ServerSocket(0).use { it.localPort }
        private val jsonOut = prepared.workDir.resolve("k6-run.json")
        /** End-of-test summary (`--summary-export`): the only place where k6 gives the result of each threshold. */
        private val summaryOut = prepared.workDir.resolve("k6-summary.json")
        private val lock = Any()
        private lateinit var process: Process
        private val started = System.currentTimeMillis()

        @Volatile private var state = State.PREPARING
        @Volatile private var exitCode: Int? = null
        @Volatile private var endedAt: Long? = null
        @Volatile private var resultId: String? = null
        private val fullLog = ArrayList<String>()
        private var command: List<String> = emptyList()
        @Volatile private var stoppedByUser = false
        @Volatile private var stoppedAtMax = false
        @Volatile private var error: String? = null
        @Volatile private var vus = 0
        @Volatile private var requests = 0L
        @Volatile private var rps = 0.0
        @Volatile private var avg = 0.0
        @Volatile private var p95 = 0.0
        @Volatile private var errorRate = 0.0
        @Volatile private var iterations = 0L
        /** REST API, per metric (sub-metrics `http_req_duration{group:::x}` included): thresholds crossed, last values. */
        @Volatile private var tainted: Map<String, Boolean?> = emptyMap()
        @Volatile private var samples: Map<String, JsonNode> = emptyMap()
        /** Metric → threshold → crossed, read from [summaryOut] once k6 has ended. */
        @Volatile private var finalThresholds: Map<String, Map<String, Boolean>> = emptyMap()

        private val points = mutableListOf<Point>()
        private val groups = linkedMapOf<String, Agg>()
        private val populations = linkedMapOf<String, LongArray>() // key → iterations, requests, errors
        private val errors = linkedMapOf<Triple<String, Int, String?>, Long>()
        private var tickDurations = mutableListOf<Double>()
        private var tickErrors = 0
        private var lastRequests = 0L
        private var lastTick = System.currentTimeMillis()
        private var jsonPos = 0L
        private var partial = StringBuilder()
        private val output = java.util.ArrayDeque<String>()

        internal fun start() {
            val binary = K6Validator.binaryFor(scriptsText(), options.k6Binary)
            if (binary != options.k6Binary) onLog("# Scénario SAP GUI : binaire k6 avec xk6-sapgui utilisé : $binary")
            val cmd = mutableListOf(binary, "run", "--no-color", "--no-usage-report",
                "--address", "localhost:$port", "--out", "json=$jsonOut", "--summary-export", summaryOut.toString())
            Files.deleteIfExists(summaryOut)
            options.env.forEach { (k, v) -> cmd += listOf("--env", "$k=$v") }
            cmd += prepared.scenarioFile.toString()
            command = cmd.toList()
            val shown = "$ " + cmd.joinToString(" ") { if (it.contains(' ')) "'$it'" else it }
            synchronized(output) { fullLog += shown }
            onLog(shown)
            val pb = ProcessBuilder(cmd).directory(prepared.scenarioFile.parent.toFile()).redirectErrorStream(true)
            pb.environment()["K6_NO_USAGE_REPORT"] = "true"
            // the new machine-readable summary has no per-threshold result (k6 2.4): keep the legacy export
            pb.environment().remove("K6_NEW_MACHINE_READABLE_SUMMARY")
            if (options.webDashboard) pb.environment()["K6_WEB_DASHBOARD"] = "true"
            // passwords typed in NeoLoad (password variables): environment of k6 only, never the command line
            pb.environment().putAll(SessionSecrets.environment())
            // proxy: config/proxy.env written by the export, applied like run.sh / run.ps1 (password from the options only)
            val proxyEnv = com.neotys.k6.config.EnvFile.applyTo(pb.environment(),
                prepared.scenarioFile.parent.parent.resolve(com.neotys.k6.config.ProxyConfig.FILE), options.proxy?.password)
            val proxyLine = "# Proxy : " + (options.proxy?.describe() ?: "aucun") + (if (proxyEnv.isEmpty()) "" else " → " +
                com.neotys.k6.config.EnvFile.mask(proxyEnv).filterKeys { it == "HTTPS_PROXY" || it == "NO_PROXY" }.entries.joinToString(" ") { (k, v) -> "$k=$v" })
            synchronized(output) { fullLog += proxyLine }
            onLog(proxyLine)
            process = pb.start()
            state = State.RUNNING
            Thread({
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.addLast(line); if (output.size > 400) output.removeFirst()
                            if (fullLog.size < 200_000) fullLog += line
                        }
                        onLog(line)
                    }
                }
            }, "k6-run-output").apply { isDaemon = true; start() }
            Thread({ monitor() }, "k6-run-monitor").apply { isDaemon = true; start() }
        }

        private fun monitor() {
            while (true) {
                val alive = process.isAlive
                runCatching { pollRest() }
                runCatching { readJson() }
                tick()
                if (!alive) break
                val elapsed = (System.currentTimeMillis() - started) / 1000
                if (options.maxDurationSeconds > 0 && elapsed >= options.maxDurationSeconds && state == State.RUNNING) {
                    stoppedAtMax = true
                    onLog("--- Durée maximale atteinte (${options.maxDurationSeconds} s) : arrêt du test ---")
                    requestStop()
                }
                Thread.sleep(1000)
            }
            process.waitFor(5, TimeUnit.SECONDS)
            runCatching { readJson() }
            finalThresholds = runCatching {
                if (Files.exists(summaryOut)) summaryThresholds(Files.readString(summaryOut)) else emptyMap()
            }.getOrDefault(emptyMap())
            endedAt = System.currentTimeMillis()
            vus = 0
            exitCode = process.exitValue()
            state = if (exitCode == 0 || exitCode == 99 || stoppedByUser || stoppedAtMax) State.FINISHED else State.FAILED
            if (state == State.FAILED) {
                val log = synchronized(output) { output.joinToString("\n") }
                error = K6Validator.missingExtension(log, prepared.scenarioContent + scriptsText())
                    ?: K6Validator.firstError(log)?.let { "k6 : $it" }
                    ?: "k6 s'est arrêté avec le code $exitCode (voir le journal k6)"
            }
            val root = resultsRoot
            if (root != null) {
                Thread.sleep(500) // let the output thread read the k6 summary
                runCatching {
                    val log = synchronized(output) { fullLog.toList() }
                    resultId = K6RunResults.save(root, projectName, prepared, options, snapshot(), started, jsonOut, log, command).fileName.toString()
                }.onFailure { onLog("--- Résultat non enregistré : $it ---") }
                resultId?.let { onLog("--- Résultat enregistré : $root/$it ---") }
            }
            saved = true
        }

        private fun scriptsText(): String = runCatching {
            Files.list(prepared.scenarioFile.parent.parent.resolve("scripts")).use { s ->
                s.filter { it.toString().endsWith(".js") }.map { Files.readString(it) }.toList().joinToString("\n")
            }
        }.getOrDefault("")

        private fun get(path: String): JsonNode? {
            val req = HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).timeout(Duration.ofSeconds(2)).GET().build()
            val res = http.send(req, HttpResponse.BodyHandlers.ofString())
            return if (res.statusCode() == 200) mapper.readTree(res.body()) else null
        }

        private fun pollRest() {
            get("/v1/status")?.path("data")?.path("attributes")?.let { vus = it.path("vus").asInt(vus) }
            val metrics = get("/v1/metrics")?.path("data") ?: return
            val t = mutableMapOf<String, Boolean?>()
            val values = mutableMapOf<String, JsonNode>()
            for (m in metrics) {
                val id = m.path("id").asText()
                val a = m.path("attributes")
                val sample = a.path("sample")
                t[id] = if (a.path("tainted").isNull || a.path("tainted").isMissingNode) null else a.path("tainted").asBoolean()
                values[id] = sample
                when (id) {
                    "http_reqs" -> { requests = sample.path("count").asLong(); rps = sample.path("rate").asDouble() }
                    "http_req_duration" -> { avg = sample.path("avg").asDouble(); p95 = sample.path("p(95)").asDouble() }
                    "http_req_failed" -> errorRate = sample.path("rate").asDouble()
                    "iterations" -> iterations = sample.path("count").asLong()
                    "vus" -> vus = sample.path("value").asInt(vus)
                }
            }
            tainted = t
            samples = values
        }

        /** Reads the lines appended to the JSON output since the last call. */
        private fun readJson() {
            if (!Files.exists(jsonOut)) return
            RandomAccessFile(jsonOut.toFile(), "r").use { f ->
                if (f.length() <= jsonPos) return
                f.seek(jsonPos)
                val buf = ByteArray((f.length() - jsonPos).coerceAtMost(8L * 1024 * 1024).toInt())
                f.readFully(buf)
                jsonPos += buf.size
                partial.append(String(buf, Charsets.UTF_8))
            }
            var nl = partial.indexOf("\n")
            while (nl >= 0) {
                val line = partial.substring(0, nl)
                partial.delete(0, nl + 1)
                if (line.contains("\"type\":\"Point\"")) handlePoint(line)
                nl = partial.indexOf("\n")
            }
        }

        private fun handlePoint(line: String) {
            val metric = when {
                line.contains("\"metric\":\"http_req_duration\"") -> "http_req_duration"
                line.contains("\"metric\":\"http_reqs\"") -> "http_reqs"
                line.contains("\"metric\":\"iterations\"") -> "iterations"
                else -> return
            }
            val n = runCatching { mapper.readTree(line) }.getOrNull() ?: return
            val data = n.path("data")
            val tags = data.path("tags")
            val scenarioKey = tags.path("scenario").asText("")
            synchronized(lock) {
                when (metric) {
                    "http_req_duration" -> {
                        val ms = data.path("value").asDouble()
                        tickDurations += ms
                        val g = tags.path("group").asText("").removePrefix("::").replace("::", " › ").ifEmpty { "(hors transaction)" }
                        val failed = tags.path("expected_response").asText("true") == "false"
                        groups.getOrPut(g) { Agg() }.add(ms, failed)
                    }
                    "http_reqs" -> {
                        val failed = tags.path("expected_response").asText("true") == "false"
                        populations.getOrPut(scenarioKey) { LongArray(3) }.apply { this[1]++; if (failed) this[2]++ }
                        if (failed) {
                            tickErrors++
                            val key = Triple(tags.path("method").asText("") + " " + tags.path("name").asText(tags.path("url").asText("")),
                                tags.path("status").asText("0").toIntOrNull() ?: 0, tags.path("error").asText("").ifEmpty { null })
                            errors[key] = (errors[key] ?: 0) + 1
                        }
                    }
                    "iterations" -> populations.getOrPut(scenarioKey) { LongArray(3) }[0]++
                }
                Unit
            }
        }

        private fun tick() {
            val now = System.currentTimeMillis()
            synchronized(lock) {
                val seconds = ((now - lastTick).coerceAtLeast(1)) / 1000.0
                val reqs = requests
                val delta = (reqs - lastRequests).coerceAtLeast(0)
                val sorted = tickDurations.sorted()
                val p = if (sorted.isEmpty()) 0.0 else sorted[(ceil(sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.size - 1)]
                val a = if (sorted.isEmpty()) 0.0 else sorted.average()
                if (state == State.RUNNING || state == State.STOPPING || points.isEmpty()) {
                    points += Point((now - started) / 1000, vus, (delta / seconds * 10).roundToInt() / 10.0, a, p, tickErrors)
                    if (points.size > 7200) points.removeAt(0)
                }
                lastRequests = reqs
                lastTick = now
                tickDurations = mutableListOf()
                tickErrors = 0
            }
        }

        private fun requestStop() {
            state = State.STOPPING
            val body = """{"data":{"type":"status","id":"default","attributes":{"stopped":true}}}"""
            val ok = runCatching {
                val req = HttpRequest.newBuilder(URI.create("http://localhost:$port/v1/status")).timeout(Duration.ofSeconds(3))
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(body)).build()
                http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode() == 200
            }.getOrDefault(false)
            if (!ok) process.destroy()
            Thread({
                if (!process.waitFor(60, TimeUnit.SECONDS)) { process.descendants().forEach { it.destroyForcibly() }; process.destroyForcibly() }
            }, "k6-run-stop").apply { isDaemon = true; start() }
        }

        /** Stops the test (graceful: k6 ends the iterations then runs teardown). */
        fun stop() {
            if (state != State.RUNNING) return
            stoppedByUser = true
            onLog("--- Arrêt demandé ---")
            requestStop()
        }

        @Volatile private var saved = false

        /** The run is over (and its result saved, when a results directory was given). */
        val finished: Boolean get() = (state == State.FINISHED || state == State.FAILED) && saved

        fun snapshot(): Snapshot = synchronized(lock) {
            val keyToPop = prepared.populationKeys.entries.associate { (k, v) -> v to k }
            Snapshot(
                state = state,
                elapsedSeconds = ((endedAt ?: System.currentTimeMillis()) - started) / 1000,
                plannedSeconds = prepared.plannedSeconds,
                vus = vus,
                maxVus = prepared.maxVus,
                requests = requests,
                rps = rps,
                avgMs = avg,
                p95Ms = p95,
                errorRate = errorRate,
                iterations = iterations,
                points = points.toList(),
                groups = groups.map { (name, g) -> g.stat(name) },
                populations = prepared.populationKeys.map { (pop, key) ->
                    val c = populations[key] ?: LongArray(3)
                    PopulationStat(pop, key, c[0], c[1], c[2])
                } + populations.filterKeys { it !in keyToPop && it.isNotEmpty() }.map { (k, c) -> PopulationStat(k, k, c[0], c[1], c[2]) },
                errors = errors.entries.sortedByDescending { it.value }.map { (k, v) -> ErrorStat(k.first, k.second, k.third, v) },
                thresholds = prepared.thresholds.let { all ->
                    val perMetric = all.groupingBy { it.first }.eachCount()
                    all.map { (m, c) -> ThresholdStat(m, c, thresholdState(m, c, perMetric[m] ?: 1, finalThresholds, tainted, samples)) }
                },
                exitCode = exitCode,
                stoppedByUser = stoppedByUser,
                stoppedAtMaxDuration = stoppedAtMax,
                error = error,
                resultId = resultId,
            )
        }
    }

    /**
     * Starts k6 on a prepared scenario; [onLog] receives every line of the k6 output. With
     * [resultsRoot], the result is saved there at the end (see [K6RunResults]).
     */
    @JvmOverloads
    fun start(prepared: Prepared, options: Options, onLog: (String) -> Unit, resultsRoot: Path? = null, projectName: String = ""): Run =
        Run(prepared, options, onLog, resultsRoot, projectName).also { it.start() }

    // ------------------------------------------------------------------ helpers

    private class Agg {
        var count = 0L
        var errors = 0L
        var sum = 0.0
        var max = 0.0
        val samples = ArrayList<Double>()
        private val random = java.util.Random(7)

        fun add(ms: Double, failed: Boolean) {
            count++
            if (failed) errors++
            sum += ms
            if (ms > max) max = ms
            // reservoir of 5 000 values for the percentile
            if (samples.size < 5000) samples += ms else {
                val i = random.nextLong(count)
                if (i < 5000) samples[i.toInt()] = ms
            }
        }

        fun stat(name: String): GroupStat {
            val sorted = samples.sorted()
            val p95 = if (sorted.isEmpty()) 0.0 else sorted[(ceil(sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.size - 1)]
            return GroupStat(name, count, errors, if (count == 0L) 0.0 else sum / count, p95, max)
        }
    }

    companion object {
        /** Scales every number of users of [scenario] to [percent] % (at least 1 VU when the original is not 0). */
        @JvmStatic
        fun scale(scenario: Scenario, percent: Int): Scenario {
            if (percent == 100) return scenario
            fun s(n: Int): Int = if (n <= 0) 0 else maxOf(1, (n * percent / 100.0).roundToInt())
            return scenario.copy(populations = scenario.populations.map { pop ->
                val lp = when (val p = pop.loadPolicy) {
                    is ConstantLoad -> p.copy(users = s(p.users))
                    is RampupLoad -> p.copy(minUsers = s(p.minUsers), maxUsers = s(p.maxUsers), incrementUsers = s(p.incrementUsers))
                    is PeaksLoad -> p.copy(minimum = p.minimum.copy(users = s(p.minimum.users)), maximum = p.maximum.copy(users = s(p.maximum.users)))
                    is CustomLoad -> p.copy(nodes = p.nodes.map { it.copy(users = s(it.users)) }, maxUsers = s(p.maxUsers))
                    else -> p
                }
                pop.copy(loadPolicy = lp)
            })
        }

        @JvmStatic
        fun maxUsers(lp: LoadPolicy): Int = when (lp) {
            is ConstantLoad -> lp.users
            is RampupLoad -> lp.maxUsers
            is PeaksLoad -> maxOf(lp.minimum.users, lp.maximum.users)
            is CustomLoad -> maxOf(lp.maxUsers, lp.nodes.maxOfOrNull { it.users } ?: 0)
            else -> 0
        }

        /** Seconds a population runs (start delay + duration), null when unknown (by iteration, no limit). */
        @JvmStatic
        fun plannedSeconds(pop: PopulationPolicy): Long? {
            val delay = pop.startDelay?.let { ScenarioGenerator.durationSeconds(it) } ?: 0
            val custom = (pop.loadPolicy as? CustomLoad)?.let { c -> maxOf(c.totalLengthSeconds, c.nodes.maxOfOrNull { it.timeSeconds } ?: 0).toLong() }
            val d = when (val dp = pop.durationPolicy) {
                is ByTime -> ScenarioGenerator.durationSeconds(dp.duration)
                else -> custom
            } ?: return null
            return delay + d
        }

        /**
         * The thresholds of the `thresholds` block of a generated scenario file, one (metric, condition) pair per
         * threshold: `'http_req_duration': ['p(95)<500', 'avg<200']` gives two pairs. Metric names may hold braces
         * and spaces (`'http_req_duration{group:::01 - Home}'`). A metric written twice keeps its last array, as in
         * JavaScript (k6 only sees that one).
         */
        @JvmStatic
        fun thresholdsOf(content: String): List<Pair<String, String>> {
            val start = Regex("""\bthresholds\s*:\s*\{""").find(content) ?: return emptyList()
            val body = content.substring(start.range.last + 1, closing(content, start.range.last, '{', '}'))
            val out = linkedMapOf<String, List<String>>()
            var i = 0
            while (i < body.length) {
                val c = body[i]
                when {
                    c.isWhitespace() || c == ',' -> i++
                    c == '/' && body.startsWith("//", i) -> i = body.indexOf('\n', i).let { if (it < 0) body.length else it }
                    else -> {
                        val (metric, afterKey) = if (c == '\'' || c == '"') {
                            val end = stringEnd(body, i)
                            unquote(body.substring(i, end)) to end
                        } else {
                            val end = (i until body.length).firstOrNull { !(body[it].isLetterOrDigit() || body[it] == '_' || body[it] == '$') } ?: body.length
                            body.substring(i, end) to end
                        }
                        val colon = body.indexOf(':', afterKey).takeIf { it >= 0 } ?: break
                        val open = (colon + 1 until body.length).firstOrNull { !body[it].isWhitespace() } ?: break
                        if (body[open] != '[' || metric.isEmpty()) break // not a generated block: stop rather than guess
                        val close = closing(body, open, '[', ']')
                        out[metric] = conditionsOf(body.substring(open + 1, close)) // JS: last value, first position
                        i = close + 1
                    }
                }
            }
            return out.flatMap { (metric, conditions) -> conditions.map { metric to it } }
        }

        /** Expressions of a threshold array: `'p(95)<500'`, or `{ threshold: 'p(95)<500', abortOnFail: true }`. */
        private fun conditionsOf(array: String): List<String> {
            val out = mutableListOf<String>()
            var i = 0
            while (i < array.length) {
                when (array[i]) {
                    '\'', '"' -> { val end = stringEnd(array, i); out += unquote(array.substring(i, end)); i = end }
                    '{' -> {
                        val end = closing(array, i, '{', '}')
                        Regex("""\bthreshold\s*:\s*(['"])((?:\\.|(?!\1).)*)\1""").find(array.substring(i, end))?.let { out += it.groupValues[2] }
                        i = end + 1
                    }
                    else -> i++
                }
            }
            return out
        }

        /** Index just after the JS string literal starting at [start]. */
        private fun stringEnd(s: String, start: Int): Int {
            var i = start + 1
            while (i < s.length && s[i] != s[start]) i += if (s[i] == '\\') 2 else 1
            return (i + 1).coerceAtMost(s.length)
        }

        private fun unquote(literal: String): String =
            literal.substring(1, (literal.length - 1).coerceAtLeast(1)).replace(Regex("""\\(.)"""), "$1")

        /** Index of the [close] matching the [open] at [from] (strings skipped), or the end of [s]. */
        private fun closing(s: String, from: Int, open: Char, close: Char): Int {
            var depth = 0
            var i = from
            while (i < s.length) {
                when (s[i]) {
                    '\'', '"', '`' -> { i = stringEnd(s, i); continue }
                    open -> depth++
                    close -> if (--depth == 0) return i
                }
                i++
            }
            return s.length
        }

        /**
         * Result of each threshold in a `--summary-export` file: metric → threshold → crossed. k6 writes
         * `"thresholds": { "p(95)<500": false, "avg<200": true }` (true = crossed) under each metric, sub-metrics
         * included (`http_req_duration{group:::01 - Home}`); the `{ "ok": … }` form of `handleSummary` data is read too.
         */
        @JvmStatic
        fun summaryThresholds(json: String): Map<String, Map<String, Boolean>> {
            val metrics = ObjectMapper().readTree(json).path("metrics")
            val out = linkedMapOf<String, Map<String, Boolean>>()
            metrics.fields().forEach { (metric, node) ->
                val t = node.path("thresholds")
                if (!t.isObject) return@forEach
                val states = linkedMapOf<String, Boolean>()
                t.fields().forEach { (condition, v) ->
                    when {
                        v.isBoolean -> states[condition] = v.asBoolean()
                        v.path("ok").isBoolean -> states[condition] = !v.path("ok").asBoolean()
                    }
                }
                if (states.isNotEmpty()) out[metric] = states
            }
            return out
        }

        /**
         * State of the threshold [condition] of [metric] (true = crossed, null = not known), from the most precise
         * source available:
         * 1. the end-of-test result of this very threshold ([summary], `--summary-export`);
         * 2. the `tainted` flag of the exact metric in the REST API ([tainted]; a sub-metric has its own): false means
         *    that every threshold of the metric is respected, true is this threshold's state when it is alone;
         * 3. the condition evaluated on the last values of the metric in the REST API ([samples]), when the metric has
         *    several thresholds and some are crossed (k6 does not say which during the run);
         * 4. that `tainted` flag anyway, then, if the metric is not in the REST API at all, the flag of its base metric.
         */
        @JvmStatic
        fun thresholdState(
            metric: String,
            condition: String,
            thresholdsOfMetric: Int,
            summary: Map<String, Map<String, Boolean>>,
            tainted: Map<String, Boolean?>,
            samples: Map<String, JsonNode>,
        ): Boolean? {
            summary[metric]?.let { states ->
                val key = condition.filterNot { it.isWhitespace() }
                (states[condition] ?: states.entries.firstOrNull { it.key.filterNot(Char::isWhitespace) == key }?.value)?.let { return it }
            }
            val own = tainted[metric]
            if (own == false) return false
            if (own == true && thresholdsOfMetric <= 1) return true
            evaluate(condition, samples[metric])?.let { return it }
            if (own != null || metric in tainted) return own
            return tainted[metric.substringBefore('{')]
        }

        /** [condition] (`p(95)<500`, `rate<0.01`, `count>0`) checked on a REST API sample: true = crossed, null = cannot tell. */
        @JvmStatic
        fun evaluate(condition: String, sample: JsonNode?): Boolean? {
            if (sample == null || !sample.isObject) return null
            val m = Regex("""^\s*(avg|min|max|med|count|rate|value|p\(\s*([\d.]+)\s*\))\s*(<=|>=|===|==|!=|<|>)\s*(-?[\d.]+(?:[eE][-+]?\d+)?)\s*$""")
                .matchEntire(condition) ?: return null
            val key = if (m.groupValues[2].isNotEmpty()) "p(${m.groupValues[2]})" else m.groupValues[1]
            val value = sample.path(key).takeIf { it.isNumber }?.asDouble() ?: return null
            val limit = m.groupValues[4].toDoubleOrNull() ?: return null
            val ok = when (m.groupValues[3]) {
                "<" -> value < limit
                "<=" -> value <= limit
                ">" -> value > limit
                ">=" -> value >= limit
                "!=" -> value != limit
                else -> value == limit
            }
            return !ok
        }

        private fun targetsOf(project: NeoLoadProject, paths: List<String>): List<String> {
            val out = linkedSetOf<String>()
            for (up in project.userPaths.filter { it.name in paths }) {
                for (r in K6Validator.requestsOf(up)) {
                    val server = r.server?.let { uid -> project.servers.find { it.name == uid } }
                    when {
                        server != null -> out += server.toBaseUrl()
                        r.url.startsWith("http://") || r.url.startsWith("https://") ->
                            out += Regex("^(https?://[^/?#]+)").find(r.url)?.value ?: r.url
                    }
                }
            }
            return out.toList()
        }
    }
}

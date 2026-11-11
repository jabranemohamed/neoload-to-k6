package com.neotys.k6.validate

import com.neotys.k6.converter.ConversionConfig
import com.neotys.k6.converter.ConversionPipeline
import com.neotys.k6.transform.SanitizeName
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Validates the k6 script of one User Path the way NeoLoad's "Check User Path" validates a path:
 * the path is exported (script + helpers + data files) to a work directory, `k6 inspect` checks
 * that the script loads, then `k6 run --vus 1 --iterations 1` plays it once and every HTTP request,
 * check and error is read back from k6's JSON output.
 */
class K6Validator(private val pipeline: ConversionPipeline = ConversionPipeline()) {

    data class RequestResult(
        val group: String,
        val name: String,
        val method: String,
        val url: String,
        /** HTTP status, 0 when the request failed before a response (DNS, TLS, timeout...). */
        val status: Int,
        val durationMs: Double,
        val error: String?,
        /** HTTP status recorded by NeoLoad for this request, when known. */
        val recordedStatus: Int? = null,
    ) {
        /** Same status as the NeoLoad recording, or a success status when nothing was recorded. */
        val ok: Boolean get() = error == null && status > 0 &&
            (if (recordedStatus != null) status == recordedStatus || (status < 400 && recordedStatus < 400) else status < 400)
    }

    data class CheckResult(val group: String, val name: String, val passes: Int, val fails: Int)

    enum class Phase { EXPORT, INSPECT, RUN, DONE }

    data class Result(
        val userPath: String,
        val scriptFile: Path?,
        /** k6 could load the script (`k6 inspect` succeeded). */
        val loads: Boolean,
        /** The iteration was played (k6 run exited and produced output). */
        val ran: Boolean,
        val exitCode: Int,
        val timedOut: Boolean,
        val requests: List<RequestResult>,
        val checks: List<CheckResult>,
        val iterations: Int,
        /** Error message of k6 when the script cannot be loaded or run (first error line). */
        val error: String?,
        /** Hint when the script needs a k6 binary built with an extension (xk6-kafka...). */
        val missingExtension: String?,
        val log: String,
        val durationMs: Long,
        val command: List<String>,
    ) {
        val failedRequests: Int get() = requests.count { !it.ok }
        val failedChecks: Int get() = checks.sumOf { it.fails }
        val success: Boolean get() = loads && ran && !timedOut && exitCode == 0 && failedRequests == 0 && failedChecks == 0
    }

    companion object {
        /** Candidate locations of the k6 binary (GUI apps do not inherit the shell PATH on macOS). */
        fun findK6(configured: String? = null): String? {
            val candidates = mutableListOf<String>()
            configured?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            System.getenv("K6_BINARY")?.let { candidates.add(it) }
            val home = System.getProperty("user.home")
            val windows = System.getProperty("os.name").lowercase().contains("win")
            val exe = if (windows) "k6.exe" else "k6"
            System.getenv("PATH")?.split(File.pathSeparator)?.forEach { candidates.add(File(it, exe).path) }
            candidates += listOf(
                "/opt/homebrew/bin/k6", "/usr/local/bin/k6", "/usr/bin/k6", "/snap/bin/k6",
                "$home/go/bin/k6", "$home/.local/bin/k6", "$home/bin/k6",
                "C:\\Program Files\\k6\\k6.exe", "$home\\scoop\\shims\\k6.exe",
            )
            candidates.firstOrNull { File(it).isFile && File(it).canExecute() }?.let { return it }
            if (!windows) {
                // Last resort: ask a login shell (it knows the user's PATH)
                runCatching {
                    val p = ProcessBuilder("/bin/sh", "-lc", "command -v k6").redirectErrorStream(true).start()
                    val out = p.inputStream.bufferedReader().readText().trim()
                    if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0 && out.isNotEmpty() && File(out).canExecute()) return out
                }
            }
            return null
        }

        /** Parses the `--out json=` file of k6 (one JSON object per line). */
        fun parseJsonOutput(lines: Sequence<String>): Triple<List<RequestResult>, List<CheckResult>, Int> {
            val requests = mutableListOf<MutableMap<String, String>>()
            val durations = mutableListOf<Double>()
            val checks = linkedMapOf<Pair<String, String>, IntArray>()
            var iterations = 0
            for (line in lines) {
                if (!line.contains("\"type\":\"Point\"")) continue
                val metric = jsonString(line, "metric") ?: continue
                when (metric) {
                    "http_reqs" -> requests.add(tags(line))
                    "http_req_duration" -> durations.add(jsonNumber(line, "value") ?: 0.0)
                    "iterations" -> iterations++
                    "checks" -> {
                        val t = tags(line)
                        val key = (t["group"] ?: "") to (t["check"] ?: "")
                        val counts = checks.getOrPut(key) { IntArray(2) }
                        if ((jsonNumber(line, "value") ?: 0.0) > 0) counts[0]++ else counts[1]++
                    }
                }
            }
            val reqs = requests.mapIndexed { i, t ->
                RequestResult(
                    group = t["group"] ?: "",
                    name = t["name"] ?: t["url"] ?: "",
                    method = t["method"] ?: "",
                    url = t["url"] ?: "",
                    status = t["status"]?.toIntOrNull() ?: 0,
                    durationMs = durations.getOrElse(i) { 0.0 },
                    // k6 sets error_code 1000 + status on 4xx/5xx responses: only a code without a response is an error
                    error = t["error"]?.ifEmpty { null }
                        ?: t["error_code"]?.ifEmpty { null }?.takeIf { (t["status"]?.toIntOrNull() ?: 0) == 0 }?.let { "error code $it" },
                    recordedStatus = t["nl_recorded"]?.toIntOrNull(),
                )
            }
            val chk = checks.map { (k, v) -> CheckResult(k.first, k.second, v[0], v[1]) }
            return Triple(reqs, chk, iterations)
        }

        private fun tags(line: String): MutableMap<String, String> {
            val start = line.indexOf("\"tags\":{")
            if (start < 0) return mutableMapOf()
            val obj = line.substring(start + 8, matchingBrace(line, start + 7))
            val map = mutableMapOf<String, String>()
            Regex("\"([^\"]+)\":(\"((?:[^\"\\\\]|\\\\.)*)\"|null)").findAll(obj).forEach { m ->
                map[m.groupValues[1]] = unescape(m.groupValues[3])
            }
            return map
        }

        private fun matchingBrace(s: String, open: Int): Int {
            var depth = 0
            var inString = false
            var i = open
            while (i < s.length) {
                val c = s[i]
                if (inString) {
                    if (c == '\\') i++ else if (c == '"') inString = false
                } else when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> { depth--; if (depth == 0) return i }
                }
                i++
            }
            return s.length
        }

        private fun jsonString(line: String, key: String): String? =
            Regex("\"$key\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(line)?.groupValues?.get(1)?.let { unescape(it) }

        private fun jsonNumber(line: String, key: String): Double? =
            Regex("\"$key\":(-?[0-9.eE+]+)").find(line)?.groupValues?.get(1)?.toDoubleOrNull()

        private fun unescape(s: String): String = s
            .replace("\\\"", "\"").replace("\\/", "/").replace("\\n", "\n").replace("\\t", "\t")
            .replace(Regex("\\\\u([0-9a-fA-F]{4})")) { it.groupValues[1].toInt(16).toChar().toString() }
            .replace("\\\\", "\\")

        /** First meaningful error of a k6 log (script errors are logged as level=error msg="..."). */
        fun firstError(log: String): String? {
            Regex("level=error msg=\"((?:[^\"\\\\]|\\\\.)*)\"").find(log)?.let { m ->
                return unescape(m.groupValues[1]).lineSequence().first().take(400)
            }
            return log.lineSequence().firstOrNull { it.contains("SyntaxError") || it.contains("ReferenceError") || it.contains("TypeError") }?.take(400)
        }

        fun missingExtension(log: String, script: String?): String? {
            val unknown = Regex("unknown (?:dependency|module)\\s*:?\\s*(k6/x/[a-z0-9/_-]+)").find(log)?.groupValues?.get(1)
                ?: if (script != null && script.contains("k6/x/kafka") && log.contains("k6/x/kafka")) "k6/x/kafka" else null
            return when {
                unknown == null -> null
                unknown.startsWith("k6/x/kafka") ->
                    "Ce script publie sur Kafka : utilisez un binaire k6 construit avec xk6-kafka (CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0) et choisissez-le comme binaire k6."
                else -> "Extension k6 manquante ($unknown) : construisez un binaire k6 avec xk6 et choisissez-le comme binaire k6."
            }
        }
    }

    /**
     * Exports [userPathName] of [projectDir] to [workDir] and validates it with [k6Binary].
     * [env] is passed with `--env`; [onLog] receives every line of k6 output as it comes.
     */
    fun validate(
        projectDir: Path,
        userPathName: String,
        k6Binary: String,
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 180,
        workDir: Path = Files.createTempDirectory("neoload-k6-validate-"),
        /** Like NeoLoad's Check User Path, do not play think times (sleep() becomes a no-op). */
        skipThinkTimes: Boolean = true,
        onPhase: (Phase) -> Unit = {},
        onLog: (String) -> Unit = {},
    ): Result {
        val started = System.currentTimeMillis()
        val log = StringBuilder()
        fun logLine(s: String) { log.appendLine(s); onLog(s) }

        onPhase(Phase.EXPORT)
        val outDir = workDir.resolve("k6-export")
        pipeline.execute(ConversionConfig(
            projectDir = projectDir,
            outputDir = outDir,
            userPathFilter = setOf(userPathName),
            generateReadme = false,
            generateReport = false,
            validationTags = true,
        ))
        val script = outDir.resolve("scripts").resolve("${SanitizeName.toFileName(userPathName)}.js")
        if (!Files.exists(script)) {
            return Result(userPathName, null, false, false, -1, false, emptyList(), emptyList(), 0,
                "Le parcours « $userPathName » n'a pas pu être exporté", null, log.toString(),
                System.currentTimeMillis() - started, emptyList())
        }
        if (skipThinkTimes) withoutThinkTimes(script)
        val scriptText = runCatching { Files.readString(script) }.getOrNull()
        val envArgs = env.flatMap { (k, v) -> listOf("--env", "$k=$v") }

        // 1. The script loads (syntax, imports, init code)
        onPhase(Phase.INSPECT)
        val inspectCmd = listOf(k6Binary, "inspect") + envArgs + listOf(script.toString())
        logLine("$ " + inspectCmd.joinToString(" ") { if (it.contains(' ')) "'$it'" else it })
        val inspect = exec(inspectCmd, outDir, 120, ::logLine)
        if (inspect.timedOut || inspect.exitCode != 0) {
            val error = firstError(log.toString()) ?: "k6 inspect a échoué (code ${inspect.exitCode})"
            return Result(userPathName, script, false, false, inspect.exitCode, inspect.timedOut, emptyList(), emptyList(), 0,
                error, missingExtension(log.toString(), scriptText), log.toString(), System.currentTimeMillis() - started, inspectCmd)
        }

        // 2. One iteration with one VU
        onPhase(Phase.RUN)
        val jsonOut = workDir.resolve("k6-points.json")
        Files.deleteIfExists(jsonOut)
        val runCmd = listOf(k6Binary, "run", "--vus", "1", "--iterations", "1", "--no-color", "--quiet",
            "--no-usage-report", "--no-thresholds", "--summary-mode", "disabled", "--out", "json=$jsonOut") + envArgs + listOf(script.toString())
        logLine("")
        logLine("$ " + runCmd.joinToString(" ") { if (it.contains(' ')) "'$it'" else it })
        val run = exec(runCmd, outDir, timeoutSeconds, ::logLine)
        val (requests, checks, iterations) = if (Files.exists(jsonOut)) {
            Files.newBufferedReader(jsonOut).use { parseJsonOutput(it.lineSequence()) }
        } else Triple(emptyList(), emptyList(), 0)
        val error = if (run.exitCode != 0 || run.timedOut) firstError(log.toString()) else null
        onPhase(Phase.DONE)
        return Result(userPathName, script, true, true, run.exitCode, run.timedOut, requests, checks, iterations,
            error ?: if (run.timedOut) "Itération interrompue après $timeoutSeconds s" else null,
            missingExtension(log.toString(), scriptText), log.toString(), System.currentTimeMillis() - started, runCmd)
    }

    /**
     * Rewrites the exported script so that think times are not played: the `sleep` imported from
     * 'k6' is renamed and a local no-op `sleep` replaces it (calls and arguments stay untouched).
     */
    internal fun withoutThinkTimes(script: Path) {
        val text = Files.readString(script)
        val importRe = Regex("""import\s*\{([^}]*)\}\s*from\s*'k6';""")
        val m = importRe.find(text) ?: return
        val names = m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if ("sleep" !in names) return
        val kept = names.filter { it != "sleep" }
        val newImport = (if (kept.isEmpty()) "" else "import { ${kept.joinToString(", ")} } from 'k6';\n") +
            "// Validation (neoload-to-k6): think times are not played, like NeoLoad's Check User Path\n" +
            "function sleep() {}"
        Files.writeString(script, text.replaceRange(m.range, newImport))
    }

    private data class Exec(val exitCode: Int, val timedOut: Boolean)

    private fun exec(cmd: List<String>, dir: Path, timeoutSeconds: Long, onLine: (String) -> Unit): Exec {
        val pb = ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true)
        pb.environment()["K6_NO_USAGE_REPORT"] = "true"
        val process = pb.start()
        val reader = Thread {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach(onLine) }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        reader.join(3000)
        return Exec(if (finished) process.exitValue() else -1, !finished)
    }
}

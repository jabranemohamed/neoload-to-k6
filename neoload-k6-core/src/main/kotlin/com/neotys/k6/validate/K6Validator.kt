package com.neotys.k6.validate

import com.neotys.k6.config.EnvFile
import com.neotys.k6.config.ProxyConfig
import com.neotys.k6.converter.ConversionConfig
import com.neotys.k6.converter.ConversionPipeline
import com.neotys.k6.transform.SanitizeName
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Validates the k6 script of one User Path the way NeoLoad's "Check User Path" validates a path:
 * the path is exported in validation mode (script + helpers + data files) to a work directory, `k6 inspect`
 * checks that the script loads, then `k6 run --vus 1 --iterations N` plays it. The script writes one
 * `@@NLTRACE@@` console line per event (element begun / ended, request with its response, assertions and
 * variables, exception: see `generator/ValidationTrace`) into `--console-output`; that file is followed while
 * k6 runs ([onTrace], [onEvent]) and read again at the end. Checks come from k6's JSON output.
 */
class K6Validator(private val pipeline: ConversionPipeline = ConversionPipeline()) {

    /** Live Check User Path K6: called from the reader thread for every request / SAP trace, in execution order. */
    @Volatile var onTrace: ((Trace) -> Unit)? = null

    /** Live Check User Path K6: called from the reader thread for every element event (begin, end, loop, exception…). */
    @Volatile var onEvent: ((NodeEvent) -> Unit)? = null

    /** How often the console output of k6 is read while it runs (ms). */
    @Volatile var liveIntervalMs: Long = 250

    /** [stop] was called: no further phase, k6 is killed, the traces already written are kept. */
    @Volatile var stopRequested: Boolean = false
        private set

    @Volatile private var current: Process? = null

    /**
     * Stops the verification (button « Arrêter »): the next phases are skipped and the running k6 process and its
     * children are killed (forcibly after 2 s). Non-blocking; [validate] then returns a result with `stopped`.
     */
    fun stop() {
        stopRequested = true
        val p = current ?: return
        runCatching { p.descendants().forEach { it.destroy() }; p.destroy() }
        Thread({
            runCatching {
                if (!p.waitFor(2, TimeUnit.SECONDS)) { p.descendants().forEach { it.destroyForcibly() }; p.destroyForcibly() }
            }
        }, "k6-stop").apply { isDaemon = true }.start()
    }

    /** Result of one named NeoLoad assertion of a traced request. */
    data class AssertionResult(val name: String, val ok: Boolean, val error: String? = null)

    /**
     * An element event of the Check User Path K6 (see `generator/ValidationTrace`): [kind] is `start`, `iter`, `b`
     * (begin), `e` (end), `tour` (loop round), `br` (branch), `x` (exception) or `fin` (end of an iteration);
     * [node] is the rank of the step in `UserPath.allSteps()` order (-1 Init, -2 Actions, -3 End).
     */
    data class NodeEvent(
        val kind: String,
        val node: Int?,
        val iteration: Int,
        /** Rounds of the enclosing loops, "loopNode:round,…" ("" outside a loop). */
        val loopKey: String,
        val at: Long,
        /** End: duration of the element (ms). */
        val durationMs: Long = 0,
        /** End: ok, ko, abort, stop, skip. */
        val status: String? = null,
        val message: String? = null,
        /** Branch taken (then, else, catch, case index, -1 = default). */
        val branch: String? = null,
        /** Loop round (tour) or number of rounds played (end of a loop). */
        val round: Int? = null,
        /** Begin of a delay: planned wait (ms). */
        val plannedWaitMs: Long = 0,
        /** End of an element / iteration: waits computed and not played (ms). */
        val waitMs: Long = 0,
        /** Exception: nodes open when it was thrown, node of the Try that catches it (null: the iteration). */
        val path: List<Int> = emptyList(),
        val caughtBy: Int? = null,
        /** start: User Path name and number of steps; fin: message of the exception that stopped the iteration. */
        val userPath: String? = null,
        val nodes: Int? = null,
        val abort: String? = null,
        val stack: String? = null,
    )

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

    /** A variable extracted by a traced request: NeoLoad name, ctx key, value obtained, default value. */
    data class TraceVar(val name: String, val k6Key: String, val value: String?, val defaultValue: String?) {
        /**
         * The extractor matched (the value is neither missing nor the default / NOT FOUND value). The trace writes a JSON
         * null for a variable left null / undefined by a failed extractor without default value.
         */
        val found: Boolean get() = value != null && value != defaultValue && value != "<NOT FOUND>" && value != "undefined"
    }

    /**
     * One HTTP request of a Check User Path K6 run, as traced by the script (`nlTrace`):
     * [id] is the index of the request in the User Path (same order as the source-map "request" nodes).
     */
    data class Trace(
        val id: Int,
        /** Iteration (0-based), -1 for teardown (End container). */
        val iteration: Int,
        val skipped: Boolean,
        val recordedStatus: Int?,
        val method: String,
        val url: String,
        val requestHeaders: Map<String, String>,
        val requestBody: String,
        val status: Int,
        val proto: String,
        val responseUrl: String,
        val responseHeaders: Map<String, String>,
        val responseBody: String,
        val responseSize: Long,
        val durationMs: Double,
        val error: String?,
        val errorCode: Int,
        val vars: List<TraceVar>,
        /** Epoch milliseconds when the request ended. */
        val at: Long,
        /** k6 timings in ms: blocked, connecting, TLS handshaking, sending, waiting (TTFB), receiving; empty if unknown. */
        val timings: List<Double> = emptyList(),
        /** Element of the User Path (rank in `UserPath.allSteps()` order), null for older traces. */
        val node: Int? = null,
        /** Rounds of the enclosing loops ("loopNode:round,…"): tells apart the rounds of a request in a loop. */
        val loopKey: String = "",
        /** Result of each named NeoLoad assertion of the request. */
        val assertions: List<AssertionResult> = emptyList(),
        /** Exception thrown after the request was sent (extractor, decoder…): the iteration stopped there. */
        val exception: String? = null,
    ) {
        /** [durationMs] plus the connection set-up (blocked + connecting + TLS), as a client-side total. */
        val totalWithConnectMs: Double get() = durationMs + (timings.getOrNull(0) ?: 0.0) + (timings.getOrNull(1) ?: 0.0) + (timings.getOrNull(2) ?: 0.0)
        val statusOk: Boolean get() = skipped || (error == null && status > 0 &&
            (if (recordedStatus != null) status == recordedStatus || (status < 400 && recordedStatus < 400) else status < 400))
        val varsOk: Boolean get() = vars.all { it.found }
        val assertionsOk: Boolean get() = assertions.all { it.ok }
        val ok: Boolean get() = statusOk && varsOk && assertionsOk && (skipped || exception == null)

        /** Like [ok], optionally ignoring the status recorded by NeoLoad (any status < 400 is then OK). */
        fun ok(compareRecorded: Boolean): Boolean = if (compareRecorded) ok else
            (skipped || (error == null && status in 1..399 && exception == null)) && varsOk && assertionsOk
        val bodyTruncated: Boolean get() = responseBody.length < responseSize
    }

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
        /** Per-request traces (request, response, extracted variables), in execution order. */
        val traces: List<Trace> = emptyList(),
        /** Element events (begin / end of every element, loops, branches, exceptions), in execution order. */
        val events: List<NodeEvent> = emptyList(),
        /** The verification was stopped by [stop] (« Arrêter »). */
        val stopped: Boolean = false,
        /** [traces] and [events] interleaved in the order of the console output (the same objects). */
        val ordered: List<Any> = emptyList(),
    ) {
        val failedRequests: Int get() = requests.count { !it.ok }
        val failedChecks: Int get() = checks.sumOf { it.fails }
        val success: Boolean get() = loads && ran && !timedOut && exitCode == 0 && failedRequests == 0 && failedChecks == 0
    }

    companion object {
        /**
         * Trace ids of the SAP GUI actions start here (id = SAP_TRACE_BASE + index of the action among the "sap"
         * source-map nodes); HTTP requests keep ids 0, 1, 2…
         */
        const val SAP_TRACE_BASE = 100_000

        private val extensionCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

        /** True if `<binary> version` lists the k6 extension [module] (k6/x/sapgui…). Cached per binary and date. */
        @JvmStatic
        fun hasExtension(binary: String, module: String): Boolean {
            val f = File(binary)
            val key = "${f.absolutePath}|${f.lastModified()}|$module"
            return extensionCache.getOrPut(key) {
                runCatching {
                    val p = ProcessBuilder(binary, "version").redirectErrorStream(true).start()
                    val out = p.inputStream.bufferedReader().readText()
                    p.waitFor(20, TimeUnit.SECONDS)
                    out.contains(module)
                }.getOrDefault(false)
            }
        }

        /**
         * k6 built with xk6-sapgui: [configured] if it has the extension, else K6_SAPGUI, ~/.neotys/k6-sapgui[.exe],
         * k6-sapgui[.exe] next to the plugin JAR (NeoLoad extlib/), then in the PATH.
         */
        @JvmStatic
        fun findSapK6(configured: String? = null): String? {
            val windows = System.getProperty("os.name").lowercase().contains("win")
            // k6-sapgui-x86.exe: 32-bit build for a 32-bit SAP GUI (SapROTWr is an in-process COM component)
            val names = if (windows) listOf("k6-sapgui.exe", "k6-sapgui-x86.exe") else listOf("k6-sapgui")
            val candidates = mutableListOf<String>()
            configured?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            System.getenv("K6_SAPGUI")?.let { candidates.add(it) }
            val dirs = mutableListOf(File(System.getProperty("user.home"), ".neotys"))
            runCatching { File(K6Validator::class.java.protectionDomain.codeSource.location.toURI()).parentFile }
                .getOrNull()?.let { dirs.add(it) }
            System.getenv("PATH")?.split(File.pathSeparator)?.forEach { dirs.add(File(it)) }
            for (d in dirs) for (n in names) candidates.add(File(d, n).path)
            return candidates.firstOrNull { File(it).isFile && File(it).canExecute() && hasExtension(it, "k6/x/sapgui") }
        }

        /** The k6 binary to run [scriptText]: a SAP GUI script needs k6 built with xk6-sapgui. */
        @JvmStatic
        fun binaryFor(scriptText: String?, configured: String): String {
            if (scriptText == null || !scriptText.contains("k6/x/sapgui")) return configured
            if (hasExtension(configured, "k6/x/sapgui")) return configured
            return findSapK6() ?: configured
        }

        /** Where to get k6-sapgui (message shown when no binary with xk6-sapgui is found). */
        const val SAP_BINARY_HINT = "Ce parcours pilote SAP GUI : il faut le binaire k6-sapgui (k6 + extension xk6-sapgui). " +
            "Windows : copiez dans %USERPROFILE%\\.neotys\\ dist/k6-sapgui.exe (SAP GUI 64 bits) ou dist/k6-sapgui-x86.exe (SAP GUI 32 bits), ou indiquez-le dans Options…. " +
            "macOS / Linux (simulation, sans SAP) : xk6 build v2.3.0 --with github.com/jabranemohamed/neoload-to-k6/xk6-sapgui=./xk6-sapgui --output ~/.neotys/k6-sapgui"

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
                "${System.getenv("LOCALAPPDATA") ?: "$home\\AppData\\Local"}\\Microsoft\\WinGet\\Links\\k6.exe",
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
            // Last resort: k6-sapgui (a complete k6 v2.3.0 plus the SAP GUI extension), e.g. a SAP-only Windows workstation
            val sapNames = if (windows) listOf("k6-sapgui.exe", "k6-sapgui-x86.exe") else listOf("k6-sapgui")
            val sapDirs = listOfNotNull(File(home, ".neotys"),
                runCatching { File(K6Validator::class.java.protectionDomain.codeSource.location.toURI()).parentFile }.getOrNull())
            val sapCandidates = sapDirs.flatMap { d -> sapNames.map { File(d, it) } }
            return sapCandidates.firstOrNull { it.isFile && it.canExecute() }?.path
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

        /** Think times of an exported script are not played (see [withoutThinkTimes]). */
        internal fun withoutThinkTimesIn(script: Path) = K6Validator().withoutThinkTimes(script)

        private val mapper = com.fasterxml.jackson.databind.ObjectMapper().apply {
            // decoded Go escapes may leave raw characters in the JSON strings
            configure(com.fasterxml.jackson.core.JsonParser.Feature.ALLOW_UNQUOTED_CONTROL_CHARS, true)
        }

        /**
         * HTTP requests of a User Path in generation order: element i is the request traced with id i
         * and the i-th "request" node of the source map (Init, Actions, End, nested containers in order).
         */
        @JvmStatic
        fun requestsOf(userPath: com.neotys.k6.model.UserPath): List<com.neotys.k6.model.Request> {
            val out = mutableListOf<com.neotys.k6.model.Request>()
            fun walk(steps: List<com.neotys.k6.model.Step>) {
                for (step in steps) when (step) {
                    is com.neotys.k6.model.RequestStep -> out += step.request
                    is com.neotys.k6.model.TransactionStep -> walk(step.transaction.steps)
                    is com.neotys.k6.model.LoopStep -> walk(step.loop.steps)
                    is com.neotys.k6.model.WhileStep -> walk(step.whileLoop.steps)
                    is com.neotys.k6.model.IfStep -> { walk(step.ifThenElse.then.steps); step.ifThenElse.elseContainer?.let { walk(it.steps) } }
                    is com.neotys.k6.model.SwitchStep -> { step.switch.cases.forEach { walk(it.steps) }; step.switch.defaultCase?.let { walk(it.steps) } }
                    is com.neotys.k6.model.TryStep -> { walk(step.steps); walk(step.catchSteps) }
                    else -> {}
                }
            }
            userPath.init?.let { walk(it.steps) }
            walk(userPath.actions.steps)
            userPath.end?.let { walk(it.steps) }
            return out
        }

        /** Default Check User Path K6 status families and their extensions. */
        @JvmField val STATIC_FAMILIES: Map<String, List<String>> = linkedMapOf(
            "css" to listOf(".css"),
            "images" to listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".bmp"),
            "icons" to listOf(".ico"),
            "fonts" to listOf(".woff", ".woff2", ".ttf", ".otf", ".eot"),
            "scripts" to listOf(".js"),
        )

        /** Lower-case extension of the last path segment of a URL (".css"), "" when there is none. */
        @JvmStatic
        fun extensionOf(url: String): String = com.neotys.k6.generator.RequestGenerator.extensionOf(url)

        /** Reads the request / SAP traces of a k6 console output file (logfmt `msg="…"` or raw `@@NLTRACE@@` lines). */
        fun parseTraces(lines: Sequence<String>): List<Trace> = lines.mapNotNull { parseLine(it) as? Trace }.toList()

        /** Reads the element events of a k6 console output file. */
        fun parseEvents(lines: Sequence<String>): List<NodeEvent> = lines.mapNotNull { parseLine(it) as? NodeEvent }.toList()

        /**
         * One console line: a [Trace] (request or SAP action: `ev` absent, `req` or `sap`), a [NodeEvent] (any other
         * `ev`), or null when the line is not a Check User Path K6 event.
         */
        @JvmStatic
        fun parseLine(line: String): Any? {
            val i = line.indexOf("@@NLTRACE@@")
            if (i < 0) return null
            val json = if (line.startsWith("@@NLTRACE@@")) line.removePrefix("@@NLTRACE@@") else {
                val msg = line.indexOf("msg=\"")
                if (msg < 0) return null
                goUnquote(line, msg + 4).removePrefix("@@NLTRACE@@")
            }
            return runCatching {
                val n = mapper.readTree(json)
                when (val ev = n.path("ev").asText("")) {
                    "", "req", "sap" -> traceOf(n)
                    else -> eventOf(ev, n)
                }
            }.getOrNull()
        }

        private fun eventOf(ev: String, n: com.fasterxml.jackson.databind.JsonNode): NodeEvent {
            fun text(f: String) = n.get(f)?.takeUnless { it.isNull || it.isMissingNode }?.asText()
            return NodeEvent(
                kind = ev,
                node = n.get("n")?.takeIf { it.isNumber }?.asInt(),
                iteration = n.path("it").asInt(0),
                loopKey = n.path("k").asText(""),
                at = n.path("at").asLong(0),
                durationMs = n.path("d").asLong(0),
                status = text("st"),
                message = text("msg"),
                branch = text("br"),
                round = (n.get("i") ?: n.get("tours"))?.takeIf { it.isNumber }?.asInt(),
                plannedWaitMs = n.path("pw").asLong(0),
                waitMs = n.path("w").asLong(0),
                path = n.path("path").mapNotNull { it.takeIf { x -> x.isNumber }?.asInt() },
                caughtBy = n.get("by")?.takeIf { it.isNumber }?.asInt(),
                userPath = text("up"),
                nodes = n.get("nodes")?.takeIf { it.isNumber }?.asInt(),
                abort = text("abort"),
                stack = text("stack"),
            )
        }

        private fun traceOf(n: com.fasterxml.jackson.databind.JsonNode): Trace {
            fun headers(h: com.fasterxml.jackson.databind.JsonNode?): Map<String, String> {
                val out = linkedMapOf<String, String>()
                h?.fields()?.forEach { (k, v) -> out[k] = if (v.isArray) v.joinToString(", ") { it.asText() } else v.asText() }
                return out
            }
            val req = n.get("req")
            val res = n.get("res")
            return Trace(
                id = n.path("id").asInt(-1),
                iteration = n.path("it").asInt(0),
                skipped = n.path("skipped").asBoolean(false),
                recordedStatus = n.path("rec").asInt(0).takeIf { it > 0 },
                method = req?.path("method")?.asText("").orEmpty(),
                url = req?.path("url")?.asText("").orEmpty(),
                requestHeaders = headers(req?.get("headers")),
                requestBody = req?.path("body")?.asText("").orEmpty(),
                status = res?.path("status")?.asInt(0) ?: 0,
                proto = res?.path("proto")?.asText("").orEmpty(),
                responseUrl = res?.path("url")?.asText("").orEmpty(),
                responseHeaders = headers(res?.get("headers")),
                responseBody = res?.path("body")?.asText("").orEmpty(),
                responseSize = res?.path("size")?.asLong(0) ?: 0,
                durationMs = res?.path("duration")?.asDouble(0.0) ?: 0.0,
                error = res?.path("error")?.asText("")?.ifEmpty { null },
                errorCode = res?.path("errorCode")?.asInt(0) ?: 0,
                vars = n.path("vars").map { v ->
                    TraceVar(v.path(0).asText(), v.path(1).asText(),
                        v.get(2)?.takeUnless { it.isNull }?.asText(), v.get(3)?.takeUnless { it.isNull }?.asText())
                },
                at = n.path("at").asLong(0),
                timings = res?.get("tm")?.takeIf { it.isArray }?.map { it.asDouble(0.0) } ?: emptyList(),
                node = n.get("n")?.takeIf { it.isNumber }?.asInt(),
                loopKey = n.path("k").asText(""),
                assertions = n.path("asr").map { a ->
                    AssertionResult(a.path(0).asText(), a.path(1).asBoolean(false), a.get(2)?.takeUnless { it.isNull }?.asText())
                },
                exception = n.get("exc")?.takeUnless { it.isNull }?.asText()?.ifEmpty { null },
            )
        }

        /** Decodes the Go-quoted string starting at [quote] (the opening `"`) of a logfmt line. */
        internal fun goUnquote(s: String, quote: Int): String {
            val sb = StringBuilder()
            var i = quote + 1
            while (i < s.length) {
                val c = s[i]
                if (c == '"') break
                if (c == '\\' && i + 1 < s.length) {
                    val e = s[i + 1]
                    when (e) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                        '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                        'u' -> if (i + 5 < s.length) { sb.append(s.substring(i + 2, i + 6).toInt(16).toChar()); i += 4 }
                        'U' -> if (i + 9 < s.length) { sb.appendCodePoint(s.substring(i + 2, i + 10).toInt(16)); i += 8 }
                        'a' -> sb.append('\u0007'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'v' -> sb.append('\u000B')
                        'x' -> if (i + 3 < s.length) { sb.append(s.substring(i + 2, i + 4).toInt(16).toChar()); i += 2 }
                        else -> { sb.append('\\').append(e) }
                    }
                    i += 2
                    continue
                }
                sb.append(c)
                i++
            }
            return sb.toString()
        }

        fun missingExtension(log: String, script: String?): String? {
            val unknown = Regex("unknown (?:dependency|module)\\s*:?\\s*(k6/x/[a-z0-9/_-]+)").find(log)?.groupValues?.get(1)
                ?: if (script != null && script.contains("k6/x/kafka") && log.contains("k6/x/kafka")) "k6/x/kafka" else null
            return when {
                unknown == null -> null
                unknown.startsWith("k6/x/sapgui") -> SAP_BINARY_HINT
                unknown.startsWith("k6/x/kafka") ->
                    "Ce script publie sur Kafka : utilisez un binaire k6 construit avec xk6-kafka (CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0) et choisissez-le comme binaire k6."
                else -> "Extension k6 manquante ($unknown) : construisez un binaire k6 avec xk6 et choisissez-le comme binaire k6."
            }
        }
    }

    /**
     * Exports [userPathName] of [projectDir] to [workDir] and validates it with [k6Binary].
     * [env] is passed with `--env`; [onLog] receives the lines of k6's own output (stdout / stderr) as they come;
     * the traces and events of the script are given live to [onTrace] / [onEvent] when they are set.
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
        /** Iterations of the Actions (Init is played before the first one, End once at the end). */
        iterations: Int = 1,
        /** Static requests not played, by URL extension (".css", ".jpg"…); requests with extractors are always played. */
        ignoreExtensions: Set<String> = emptySet(),
        /** Request and response bodies kept in the traces are cut at this many characters. */
        bodyLimit: Int = 262_144,
        onPhase: (Phase) -> Unit = {},
        onLog: (String) -> Unit = {},
        /** Proxy of the replay: written to `config/proxy.env` of the export and applied to k6's environment like the launchers. */
        proxy: ProxyConfig? = null,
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
            validationIgnoreExtensions = ignoreExtensions,
            proxy = proxy,
        ))
        val script = outDir.resolve("scripts").resolve("${SanitizeName.toFileName(userPathName)}.js")
        if (stopRequested) return stoppedResult(userPathName, null, log, started, emptyList())
        if (!Files.exists(script)) {
            return Result(userPathName, null, false, false, -1, false, emptyList(), emptyList(), 0,
                "Le parcours « $userPathName » n'a pas pu être exporté", null, log.toString(),
                System.currentTimeMillis() - started, emptyList())
        }
        if (skipThinkTimes) withoutThinkTimes(script)
        return runScript(userPathName, script, k6Binary, env, timeoutSeconds, workDir, iterations, bodyLimit, onPhase, onLog, started, log, proxy)
    }

    /**
     * Checks a k6 script that is already written (e.g. a script corrected by Claude): a copy without
     * think times is loaded by `k6 inspect` and played once. The script must carry the validation
     * trace (`nlTrace`) for per-request details; statuses and checks are reported in any case.
     */
    fun checkScript(
        script: Path,
        k6Binary: String,
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 180,
        workDir: Path = Files.createTempDirectory("neoload-k6-check-"),
        bodyLimit: Int = 65_536,
        onLog: (String) -> Unit = {},
        proxy: ProxyConfig? = null,
    ): Result {
        val copy = script.resolveSibling(".check-" + script.fileName.toString())
        Files.copy(script, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        try {
            withoutThinkTimes(copy)
            Files.createDirectories(workDir)
            return runScript(script.fileName.toString(), copy, k6Binary, env, timeoutSeconds, workDir, 1, bodyLimit, {}, onLog,
                System.currentTimeMillis(), StringBuilder(), proxy)
        } finally {
            Files.deleteIfExists(copy)
        }
    }

    private fun runScript(
        userPathName: String, script: Path, k6Binary: String, env: Map<String, String>, timeoutSeconds: Long, workDir: Path,
        iterations: Int, bodyLimit: Int, onPhase: (Phase) -> Unit, onLog: (String) -> Unit, started: Long, log: StringBuilder,
        proxy: ProxyConfig? = null,
    ): Result {
        fun logLine(s: String) { log.appendLine(s); onLog(s) }
        val outDir = script.parent.parent ?: script.parent
        val scriptText = runCatching { Files.readString(script) }.getOrNull()
        // the proxy goes through config/proxy.env of the export, applied to k6's environment like run.sh / run.ps1 would
        val envFile = outDir.resolve(ProxyConfig.FILE)
        runCatching {
            Files.createDirectories(envFile.parent)
            Files.writeString(envFile, ProxyConfig.envFile(proxy))
        }
        val proxyEnv = EnvFile.proxyEnvironment(EnvFile.parse(ProxyConfig.envFile(proxy)), proxy?.password)
        logLine("# Proxy : " + (proxy?.describe() ?: "aucun") + (if (proxyEnv.isEmpty()) "" else " → " +
            EnvFile.mask(proxyEnv).filterKeys { it == "HTTPS_PROXY" || it == "NO_PROXY" || it == "K6_INSECURE_SKIP_TLS_VERIFY" }
                .entries.joinToString(" ") { (k, v) -> "$k=$v" }))
        // passwords typed in NeoLoad go through the environment of k6 (never the command line nor this log)
        val secrets = SessionSecrets.environment()
        if (secrets.isNotEmpty()) logLine("# Mots de passe fournis à k6 par son environnement : " + secrets.keys.sorted().joinToString(", "))
        val processEnv = proxyEnv + secrets
        val envArgs = (env + ("NL_BODY_LIMIT" to bodyLimit.toString())).flatMap { (k, v) -> listOf("--env", "$k=$v") }
        // SAP GUI script: k6 built with xk6-sapgui (simulation outside Windows)
        val k6Binary = binaryFor(scriptText, k6Binary).also { b ->
            if (b != k6Binary) logLine("# Parcours SAP GUI : binaire k6 avec xk6-sapgui utilisé : $b" +
                (if (System.getProperty("os.name").lowercase().contains("win")) "" else " (simulation : SAP GUI n'existe que sous Windows)"))
        }

        // 1. The script loads (syntax, imports, init code)
        if (stopRequested) return stoppedResult(userPathName, script, log, started, emptyList())
        onPhase(Phase.INSPECT)
        // k6 inspect does not read the environment of its process by default (k6 run does): the passwords typed in
        // NeoLoad (SessionSecrets) reach __ENV only with --include-system-env-vars
        val inspectCmd = listOf(k6Binary, "inspect", "--include-system-env-vars") + envArgs + listOf(script.toString())
        logLine("$ " + inspectCmd.joinToString(" ") { if (it.contains(' ')) "'$it'" else it })
        val inspect = exec(inspectCmd, outDir, 120, ::logLine, processEnv)
        if (stopRequested) return stoppedResult(userPathName, script, log, started, inspectCmd)
        if (inspect.timedOut || inspect.exitCode != 0) {
            val error = firstError(log.toString()) ?: "k6 inspect a échoué (code ${inspect.exitCode})"
            return Result(userPathName, script, false, false, inspect.exitCode, inspect.timedOut, emptyList(), emptyList(), 0,
                error, missingExtension(log.toString(), scriptText), log.toString(), System.currentTimeMillis() - started, inspectCmd)
        }

        // 2. N iterations with one VU
        onPhase(Phase.RUN)
        val jsonOut = workDir.resolve("k6-points.json")
        val consoleOut = workDir.resolve("k6-console.log")
        Files.deleteIfExists(jsonOut)
        Files.deleteIfExists(consoleOut)
        val runCmd = listOf(k6Binary, "run", "--vus", "1", "--iterations", iterations.coerceAtLeast(1).toString(), "--no-color", "--quiet",
            "--no-usage-report", "--no-thresholds", "--summary-mode", "disabled", "--out", "json=$jsonOut",
            "--console-output", consoleOut.toString()) + envArgs + listOf(script.toString())
        logLine("")
        logLine("$ " + runCmd.joinToString(" ") { if (it.contains(' ')) "'$it'" else it })
        // live: k6 writes the console output line by line, the file is followed while it runs (read again below)
        val traceCb = onTrace
        val eventCb = onEvent
        val tail = if (traceCb == null && eventCb == null) null else ConsoleTail(consoleOut, liveIntervalMs) { line ->
            when (val x = parseLine(line)) {
                is Trace -> traceCb?.invoke(x)
                is NodeEvent -> eventCb?.invoke(x)
            }
        }.start()
        val run = try {
            exec(runCmd, outDir, timeoutSeconds, ::logLine, processEnv)
        } finally {
            tail?.stopAndDrain()
        }
        // lenient UTF-8 (a file cut in the middle of a character by a kill must not lose the whole result)
        val (requests, checks, iterationsDone) = if (Files.exists(jsonOut)) {
            Files.newInputStream(jsonOut).bufferedReader(Charsets.UTF_8).use { parseJsonOutput(it.lineSequence()) }
        } else Triple(emptyList(), emptyList(), 0)
        val traces = mutableListOf<Trace>()
        val events = mutableListOf<NodeEvent>()
        val ordered = mutableListOf<Any>()
        if (Files.exists(consoleOut)) Files.newInputStream(consoleOut).bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) when (val x = parseLine(line)) {
                is Trace -> { traces += x; ordered += x }
                is NodeEvent -> { events += x; ordered += x }
                // the console file also holds the script's own console.log/warn lines: show them in the log
                else -> if (!line.contains("@@NLTRACE@@")) logLine(line)
            }
        }
        val stopped = stopRequested
        val error = if (stopped) null else if (run.exitCode != 0 || run.timedOut) firstError(log.toString()) else null
        onPhase(Phase.DONE)
        return Result(userPathName, script, true, true, run.exitCode, run.timedOut && !stopped, requests, checks, iterationsDone,
            error ?: if (run.timedOut && !stopped) "Itération interrompue après $timeoutSeconds s" else null,
            missingExtension(log.toString(), scriptText), log.toString(), System.currentTimeMillis() - started, runCmd, traces,
            events, stopped, ordered)
    }

    private fun stoppedResult(userPathName: String, script: Path?, log: StringBuilder, started: Long, command: List<String>) =
        Result(userPathName, script, script != null, false, -1, false, emptyList(), emptyList(), 0, null, null, log.toString(),
            System.currentTimeMillis() - started, command, stopped = true)

    /**
     * Rewrites the exported script so that think times are not played: the `sleep` imported from
     * 'k6' is renamed and a local `sleep` replaces it (calls and arguments stay untouched). It only adds the
     * computed wait to the Check User Path K6 events (`nlWait`: « temps d'attente calculés, non joués »).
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
            "function sleep(s) { if (typeof nlWait === 'function') nlWait(s); }"
        Files.writeString(script, text.replaceRange(m.range, newImport))
    }

    private data class Exec(val exitCode: Int, val timedOut: Boolean)

    private fun exec(cmd: List<String>, dir: Path, timeoutSeconds: Long, onLine: (String) -> Unit, env: Map<String, String> = emptyMap()): Exec {
        val pb = ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true)
        pb.environment()["K6_NO_USAGE_REPORT"] = "true"
        pb.environment().putAll(env)
        val process = pb.start()
        current = process
        // stop() called while the process was starting
        if (stopRequested) stop()
        try {
            val reader = Thread {
                runCatching { process.inputStream.bufferedReader().useLines { lines -> lines.forEach(onLine) } }
            }.apply { isDaemon = true; start() }
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
            reader.join(3000)
            return Exec(if (finished) process.exitValue() else -1, !finished)
        } finally {
            current = null
        }
    }
}

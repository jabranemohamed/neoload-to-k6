package com.neotys.k6.playwright

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * Playwright projects for NeoLoad User Paths: export (package.json, playwright.config.ts, tests/, data/) and the
 * "Check User Path Playwright" ([validate]): the script is played once with `npx playwright test` in a shared runtime
 * (`~/.neotys/playwright-runtime`, `@playwright/test` installed once), the JSON report gives the steps, the network log
 * written by `nl-runtime.ts` (NL_NET_FILE) gives the requests made, compared with the requests recorded by NeoLoad
 * (coverage), and NL_SHOT_DIR receives a screenshot per step (browser mode).
 */
class PlaywrightRunner {

    data class Options(
        val mode: PlaywrightMode,
        val headed: Boolean = false,
        val iterations: Int = 1,
        val thinkTimes: Boolean = false,
        /** Extra environment (BASE_URL_*, NL_PASSWORD, NL_ROW…). */
        val env: Map<String, String> = emptyMap(),
        /** Whole test limit (NL_TIMEOUT_MS): long enough for several waits of [waitSeconds]. */
        val timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
        val runtimeDir: Path = defaultRuntimeDir(),
        val npm: String? = null,
        /** API mode: static resources not replayed, by extension (".css"…), like the Check User Path K6. */
        val skipExtensions: Set<String> = emptySet(),
        /** Browser mode: max wait for an awaited request, an element or a navigation (NL_WAIT_MS). */
        val waitSeconds: Long = DEFAULT_WAIT_SECONDS,
        /** Proxy for the browser and the API requests (HTTPS_PROXY / NO_PROXY read by playwright.config.ts). */
        val proxy: com.neotys.k6.config.ProxyConfig? = null,
    )

    data class PwStep(val title: String, val failed: Boolean, val durationMs: Long, val error: String?, val children: List<PwStep>, var shot: Path? = null)

    data class NetEntry(val method: String, val url: String, val status: Int, val ms: Long, val kind: String, val step: String)

    data class Coverage(
        val index: Int,
        val method: String,
        val path: String,
        /** Transactions containing the request (outermost first). */
        val containers: List<String>,
        val name: String,
        val recordedStatus: Int?,
        val found: NetEntry?,
    ) {
        /** Static resource not replayed (API mode, options). */
        val skipped: Boolean get() = found?.status == -1
        /** The request was made during the replay (or deliberately ignored). */
        val ok: Boolean get() = found != null
        /** Made, with the recorded status (or two statuses < 400); ignored resources count as fine. */
        val statusOk: Boolean get() {
            val s = found?.status ?: return false
            if (s == -1) return true
            val rec = recordedStatus ?: return s in 1..399
            return s == rec || (s in 1..399 && rec < 400)
        }
    }

    data class Result(
        val userPath: String,
        val mode: PlaywrightMode,
        val passed: Boolean,
        val status: String,
        val durationMs: Long,
        val error: String?,
        val steps: List<PwStep>,
        val network: List<NetEntry>,
        val coverage: List<Coverage>,
        val todos: List<String>,
        val log: String,
        val trace: Path?,
        val htmlReport: Path?,
        val script: Path?,
        val scriptContent: String,
        val workDir: Path,
    ) {
        val covered: Int get() = coverage.count { it.ok }
    }

    // ------------------------------------------------------------------ export

    data class Export(val dir: Path, val files: List<Path>, val warnings: List<String>)

    /** Writes a runnable Playwright project for [userPaths] (both modes unless [modes] says otherwise). */
    fun export(projectDir: Path, project: NeoLoadProject, userPaths: List<String>, out: Path,
               modes: Set<PlaywrightMode> = setOf(PlaywrightMode.API, PlaywrightMode.BROWSER),
               proxy: com.neotys.k6.config.ProxyConfig? = null): Export {
        val files = mutableListOf<Path>()
        val warnings = mutableListOf<String>()
        val tests = out.resolve("tests")
        Files.createDirectories(tests)
        // proxy in a separate file + launchers, like the k6 export (playwright.config.ts reads HTTPS_PROXY / NO_PROXY)
        Files.createDirectories(out.resolve("config"))
        files.add(write(out.resolve(com.neotys.k6.config.ProxyConfig.FILE), com.neotys.k6.config.ProxyConfig.envFile(proxy)))
        files.add(write(out.resolve("run.sh"), com.neotys.k6.output.Launchers.sh(com.neotys.k6.output.Launchers.Tool.PLAYWRIGHT)))
        runCatching { out.resolve("run.sh").toFile().setExecutable(true) }
        files.add(write(out.resolve("run.ps1"), com.neotys.k6.output.Launchers.ps1(com.neotys.k6.output.Launchers.Tool.PLAYWRIGHT)))
        val data = mutableSetOf<String>()
        for (name in userPaths) {
            val up = project.userPaths.find { it.name == name } ?: continue
            for (mode in modes) {
                val r = PlaywrightGenerator().generate(up, project, PlaywrightGenerator.Options(mode, sourceMap = false, projectDir = projectDir))
                val f = tests.resolve(r.fileName)
                Files.writeString(f, r.content, StandardCharsets.UTF_8)
                files.add(f)
                warnings += r.warnings.map { "${up.name} (${mode.label}) : $it" }
                data += r.dataFiles
            }
        }
        files.add(write(tests.resolve("nl-runtime.ts"), PlaywrightGenerator.runtime()))
        files.add(write(out.resolve("package.json"), packageJson(project.name)))
        files.add(write(out.resolve("playwright.config.ts"), config()))
        files.add(write(out.resolve("README.md"), readme()))
        val base = projectBase(projectDir)
        for (d in data) {
            val src = base.resolve(d)
            if (Files.isRegularFile(src)) {
                val target = out.resolve("data").resolve(src.fileName.toString())
                Files.createDirectories(target.parent)
                Files.copy(src, target, StandardCopyOption.REPLACE_EXISTING)
                files.add(target)
            } else warnings += "Fichier de données introuvable : $d"
        }
        return Export(out, files, warnings)
    }

    // ------------------------------------------------------------------ validation

    fun validate(projectDir: Path, project: NeoLoadProject, userPathName: String, options: Options, onLog: (String) -> Unit = {}): Result {
        val up = project.userPaths.find { it.name == userPathName } ?: throw IllegalArgumentException("Parcours introuvable : $userPathName")
        val t0 = System.currentTimeMillis()
        val log = StringBuilder()
        val say = { s: String -> log.append(s).append('\n'); onLog(s) }
        val rt = options.runtimeDir
        // npm when there is one; otherwise a bare Node executable with a runtime prepared without npm
        // (workstations where nodejs.org is not reachable: Node and the browsers shipped with NeoLoad are used)
        val npm = options.npm?.takeIf { it.isNotBlank() } ?: findNpm()
        val node = if (npm == null) findNode(rt) else null
        if (npm == null && node == null) throw IllegalStateException(
            "Node.js / npm introuvable : installez Node.js (https://nodejs.org), indiquez le chemin de npm dans les options, " +
                "ou préparez le runtime sans npm à partir de NeoLoad (tools/playwright-runtime/setup-from-neoload.ps1).")
        ensureRuntime(rt, npm, node, say)

        val safe = SanitizeName.toFileName(userPathName)
        val gen = PlaywrightGenerator().generate(up, project, PlaywrightGenerator.Options(options.mode, sourceMap = false, projectDir = projectDir))
        val testDir = rt.resolve("tests").resolve(safe)
        if (Files.isDirectory(testDir)) testDir.toFile().deleteRecursively()
        Files.createDirectories(testDir)
        val script = testDir.resolve(gen.fileName)
        Files.writeString(script, gen.content, StandardCharsets.UTF_8)
        Files.writeString(testDir.resolve("nl-runtime.ts"), PlaywrightGenerator.runtime(), StandardCharsets.UTF_8)

        val work = rt.resolve("runs").resolve(safe).resolve(java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-" + options.mode.name.lowercase())
        Files.createDirectories(work.resolve("shots"))
        val dataDir = work.resolve("data")
        Files.createDirectories(dataDir)
        val base = projectBase(projectDir)
        for (d in gen.dataFiles) base.resolve(d).takeIf { Files.isRegularFile(it) }?.let { Files.copy(it, dataDir.resolve(it.fileName.toString()), StandardCopyOption.REPLACE_EXISTING) }
        val net = work.resolve("network.jsonl")
        val json = work.resolve("report.json")
        val html = work.resolve("html-report")

        val target = listOf("test", rt.relativize(script).toString().replace('\\', '/'), "--config", "playwright.config.ts")
        val cmd = if (npm != null) listOf(npxOf(npm), "playwright") + target
            else listOf(node!!, rt.resolve(PLAYWRIGHT_CLI).toString()) + target
        say("$ " + cmd.joinToString(" "))
        val pb = ProcessBuilder(windowsWrap(cmd)).directory(rt.toFile()).redirectErrorStream(true)
        val env = pb.environment()
        withNodePath(env, npm ?: node!!)
        if (env["PLAYWRIGHT_BROWSERS_PATH"].isNullOrBlank()) installedBrowsers(rt)?.let {
            env["PLAYWRIGHT_BROWSERS_PATH"] = it.toString()
            say("Navigateurs Playwright : $it")
        }
        options.proxy?.let { p ->
            env.putAll(p.environment())
            say("Proxy : " + p.describe())
        }
        env.putAll(options.env)
        env["NL_NET_FILE"] = net.toString()
        env["NL_SHOT_DIR"] = work.resolve("shots").toString()
        env["NL_DATA_DIR"] = dataDir.toString()
        env["NL_JSON_REPORT"] = json.toString()
        env["NL_HTML_REPORT"] = html.toString()
        env["NL_OUTPUT_DIR"] = work.resolve("test-results").toString()
        env["NL_TIMEOUT_MS"] = (options.timeoutSeconds * 1000).toString()
        env["NL_ITERATIONS"] = options.iterations.toString()
        env["NL_WAIT_MS"] = (options.waitSeconds * 1000).toString()
        if (options.skipExtensions.isNotEmpty()) env["NL_SKIP_EXT"] = options.skipExtensions.joinToString(",")
        if (options.thinkTimes) env["NL_THINK"] = "1"
        if (options.headed) env["NL_HEADED"] = "1"
        env["FORCE_COLOR"] = "0"
        val p = pb.start()
        val reader = Thread {
            p.inputStream.bufferedReader().forEachLine { say(it.replace(Regex("\u001b\\[[0-9;]*[A-Za-z]"), "")) }
        }.apply { isDaemon = true; start() }
        val finished = p.waitFor(options.timeoutSeconds + 60, TimeUnit.SECONDS)
        if (!finished) { p.destroyForcibly(); say("Délai dépassé : Playwright arrêté") }
        reader.join(3000)

        val network = readNetwork(net)
        val report = if (Files.isRegularFile(json)) runCatching { ObjectMapper().readTree(json.toFile()) }.getOrNull() else null
        val test = report?.let { firstTest(it) }
        val res = test?.path("results")?.lastOrNull()
        val steps = res?.path("steps")?.map { step(it) }.orEmpty()
        attachShots(steps, network.second)
        val todos = (test?.path("annotations")?.toList().orEmpty() + res?.path("annotations")?.toList().orEmpty())
            .filter { it.path("type").asText() == "à compléter" }.map { it.path("description").asText() }.distinct()
        val errors = res?.path("errors")?.map { clean(it.path("message").asText()) }.orEmpty() +
            report?.path("errors")?.map { clean(it.path("message").asText()) }.orEmpty()
        val status = res?.path("status")?.asText() ?: if (finished) "error" else "timedOut"
        val trace = res?.path("attachments")?.firstOrNull { it.path("name").asText() == "trace" }?.path("path")?.asText()?.let { Paths.get(it) }
        return Result(
            userPath = userPathName, mode = options.mode, passed = status == "passed" && errors.isEmpty(), status = status,
            durationMs = System.currentTimeMillis() - t0, error = errors.firstOrNull(), steps = steps, network = network.first,
            coverage = coverage(up, project, network.first, options.mode), todos = todos, log = log.toString(), trace = trace?.takeIf { Files.isRegularFile(it) },
            htmlReport = html.resolve("index.html").takeIf { Files.isRegularFile(it) }, script = script, scriptContent = gen.content, workDir = work,
        )
    }

    /**
     * Installs `@playwright/test` and Chromium in the shared runtime directory (once), with npm. Without npm
     * ([node] only), the runtime must already hold `@playwright/test` and browsers must be on the machine
     * (those shipped with NeoLoad, see [installedBrowsers]): nothing can be downloaded.
     */
    fun ensureRuntime(rt: Path, npm: String?, node: String?, say: (String) -> Unit) {
        Files.createDirectories(rt.resolve("tests"))
        if (!Files.isRegularFile(rt.resolve("package.json"))) Files.writeString(rt.resolve("package.json"), packageJson("neoload-playwright-runtime"))
        Files.writeString(rt.resolve("playwright.config.ts"), config())
        if (!Files.isRegularFile(rt.resolve(PLAYWRIGHT_CLI))) {
            if (npm == null) throw IllegalStateException(
                "@playwright/test est absent de $rt et npm est introuvable : préparez le runtime sans npm à partir de NeoLoad " +
                    "(tools/playwright-runtime/setup-from-neoload.ps1), ou installez Node.js.")
            say("Installation de @playwright/test dans $rt (une seule fois)…")
            run(listOf(npm, "install", "--no-audit", "--no-fund"), rt, npm, say, 600)
        }
        val marker = rt.resolve(".chromium-installed")
        if (!Files.isRegularFile(marker) && installedBrowsers(rt) == null && System.getenv("PLAYWRIGHT_BROWSERS_PATH").isNullOrBlank()) {
            if (npm == null) throw IllegalStateException(
                "Aucun navigateur pour Playwright : ni Chromium installé par Playwright, ni navigateurs de NeoLoad de la même " +
                    "version que le runtime (${runtimeVersion(rt) ?: "inconnue"}), et npm est introuvable pour l'installer.")
            say("Installation de Chromium pour Playwright (une seule fois)…")
            if (run(listOf(npxOf(npm), "playwright", "install", "chromium"), rt, npm, say, 900) == 0) Files.writeString(marker, "ok")
        }
        if (npm == null) say("Playwright lancé sans npm : Node $node, runtime ${runtimeVersion(rt) ?: "?"}")
    }

    private fun run(cmd: List<String>, dir: Path, npm: String, say: (String) -> Unit, timeout: Long): Int {
        say("$ " + cmd.joinToString(" "))
        val pb = ProcessBuilder(windowsWrap(cmd)).directory(dir.toFile()).redirectErrorStream(true)
        withNodePath(pb.environment(), npm)
        val p = pb.start()
        val t = Thread { p.inputStream.bufferedReader().forEachLine { say(it) } }.apply { isDaemon = true; start() }
        if (!p.waitFor(timeout, TimeUnit.SECONDS)) { p.destroyForcibly(); throw IllegalStateException("Délai dépassé : ${cmd.joinToString(" ")}") }
        t.join(2000)
        if (p.exitValue() != 0) throw IllegalStateException("Échec de « ${cmd.joinToString(" ")} » (code ${p.exitValue()}) : voir le journal")
        return 0
    }

    private fun readNetwork(file: Path): Pair<List<NetEntry>, List<Pair<String, Path>>> {
        if (!Files.isRegularFile(file)) return emptyList<NetEntry>() to emptyList()
        val mapper = ObjectMapper()
        val out = mutableListOf<NetEntry>()
        val shots = mutableListOf<Pair<String, Path>>()
        Files.readAllLines(file).forEach { line ->
            val n = runCatching { mapper.readTree(line) }.getOrNull() ?: return@forEach
            if (n.has("shot")) shots += n.path("step").asText() to Paths.get(n.path("shot").asText())
            else out += NetEntry(n.path("m").asText(), n.path("u").asText(), n.path("s").asInt(0), n.path("t").asLong(0), n.path("k").asText(""), n.path("step").asText(""))
        }
        return out to shots
    }

    /**
     * Screenshots are taken at the end of each step (children before their parent, like the report's post-order):
     * matched in order, so steps with the same title (pages "/", "/login"…) get their own screenshot.
     */
    private fun attachShots(steps: List<PwStep>, shots: List<Pair<String, Path>>) {
        var i = 0
        fun visit(s: PwStep) {
            s.children.forEach { visit(it) }
            val j = (i until shots.size).firstOrNull { shots[it].first == s.title } ?: return
            s.shot = shots[j].second
            i = j + 1
        }
        steps.forEach { visit(it) }
    }

    private fun firstTest(n: JsonNode): JsonNode? {
        for (s in n.path("suites")) firstTest(s)?.let { return it }
        for (spec in n.path("specs")) spec.path("tests").firstOrNull()?.let { return it }
        return null
    }

    private fun step(n: JsonNode): PwStep = PwStep(
        title = n.path("title").asText(),
        failed = n.has("error") && !n.path("error").isNull,
        durationMs = n.path("duration").asLong(0),
        error = n.path("error").takeIf { !it.isMissingNode && !it.isNull }?.path("message")?.asText()?.let { clean(it) },
        children = n.path("steps").map { step(it) },
    ).let { s -> if (!s.failed && s.children.any { it.failed }) s.copy(failed = true, error = s.children.first { it.failed }.error) else s }

    private fun clean(s: String) = s.replace(Regex("\u001b\\[[0-9;]*[A-Za-z]"), "").trim()

    // ------------------------------------------------------------------ coverage

    /**
     * Each recorded request is looked for in the requests made (same method and path, query ignored, in any order).
     * In browser mode the static files (scripts, styles, fonts, images) are loaded by the page itself: a recorded file
     * that the page no longer asks for (renamed by a new build of the application, `main.<hash>.js`) is reported as
     * ignored, not as missing.
     */
    fun coverage(up: UserPath, project: NeoLoadProject, network: List<NetEntry>, mode: PlaywrightMode = PlaywrightMode.API): List<Coverage> {
        val used = BooleanArray(network.size)
        val out = mutableListOf<Coverage>()
        fun visit(steps: List<Step>, containers: List<String>) {
            for (s in steps) when (s) {
                is RequestStep -> {
                    val r = s.request
                    val path = PlaywrightGenerator.pathOf(r.url)
                    val re = pathRegex(path)
                    val i = network.indices.firstOrNull { !used[it] && network[it].method.equals(r.method.name, true) && re.matches(PlaywrightGenerator.pathOf(network[it].url)) }
                    if (i != null) used[i] = true
                    val found = i?.let { network[it] } ?: when {
                        mode == PlaywrightMode.BROWSER && r.method == com.neotys.k6.model.HttpMethod.GET &&
                            com.neotys.k6.generator.RequestGenerator.extensionOf(r.url) in BROWSER_STATIC_EXT ->
                            NetEntry(r.method.name, r.url, -1, 0, "ignorée", containers.lastOrNull() ?: "")
                        // NeoLoad redirect request: replayed at the Location given by the server, which may differ from
                        // the recorded path (`/v3/` → `/`); its status is checked by the script itself
                        r.followsRedirect -> NetEntry(r.method.name, r.url, -1, 0, "redirection", containers.lastOrNull() ?: "")
                        else -> null
                    }
                    out += Coverage(out.size, r.method.name, path, containers, r.name ?: r.url, r.recordedStatus, found)
                }
                is TransactionStep -> visit(s.transaction.steps, containers + s.transaction.name)
                is LoopStep -> visit(s.loop.steps, containers)
                is WhileStep -> visit(s.whileLoop.steps, containers)
                is IfStep -> { visit(s.ifThenElse.then.steps, containers); s.ifThenElse.elseContainer?.let { visit(it.steps, containers) } }
                is SwitchStep -> { s.switch.cases.forEach { visit(it.steps, containers) }; s.switch.defaultCase?.let { visit(it.steps, containers) } }
                is TryStep -> { visit(s.steps, containers); visit(s.catchSteps, containers) }
                else -> {}
            }
        }
        up.init?.let { visit(it.steps, listOf("Init")) }
        visit(up.actions.steps, listOf("Actions"))
        up.end?.let { visit(it.steps, listOf("End")) }
        return out
    }

    private fun pathRegex(path: String): Regex {
        val sb = StringBuilder()
        var last = 0
        for (m in Regex("""\$\{[^}]+}""").findAll(path)) {
            sb.append(Regex.escape(path.substring(last, m.range.first))).append("[^/]*")
            last = m.range.last + 1
        }
        sb.append(Regex.escape(path.substring(last)))
        return Regex(sb.toString())
    }

    // ------------------------------------------------------------------ files

    private fun write(f: Path, content: String): Path {
        Files.createDirectories(f.parent)
        Files.writeString(f, content, StandardCharsets.UTF_8)
        return f
    }

    companion object {
        const val PLAYWRIGHT_VERSION = "^1.56.0"
        /** Default wait of the browser mode (NL_WAIT_MS): 10 minutes. */
        const val DEFAULT_WAIT_SECONDS = 600L
        /** Default limit of a whole test (NL_TIMEOUT_MS): 4 hours, several 10-minute waits fit in it. */
        const val DEFAULT_TIMEOUT_SECONDS = 14_400L

        @JvmStatic
        fun defaultRuntimeDir(): Path = Paths.get(System.getProperty("user.home"), ".neotys", "playwright-runtime")

        fun projectBase(projectDir: Path): Path = if (projectDir.toString().endsWith(".nlp", true)) projectDir.parent else projectDir

        fun packageJson(name: String) = """
            {
              "name": "${SanitizeName.toFileName(name).ifEmpty { "neoload-playwright" }}",
              "private": true,
              "scripts": { "test": "playwright test", "report": "playwright show-report" },
              "devDependencies": { "@playwright/test": "$PLAYWRIGHT_VERSION" }
            }
        """.trimIndent() + "\n"

        fun config() = """
            import { defineConfig, devices } from '@playwright/test';

            // Generated from NeoLoad. Environment: BASE_URL_* (servers), NL_ITERATIONS, NL_THINK=1, NL_PASSWORD, NL_HEADED=1,
            // NL_WAIT_MS (browser mode wait, default 600000 = 10 min), NL_TIMEOUT_MS (whole test, default 4 h).
            // Proxy: NL_PROXY, else HTTPS_PROXY / HTTP_PROXY, with NL_NO_PROXY / NO_PROXY as the bypass list. The
            // browser does not read these variables by itself, and neither does the API request context.
            const nlProxy = process.env.NL_PROXY ?? process.env.HTTPS_PROXY ?? process.env.https_proxy ?? process.env.HTTP_PROXY ?? process.env.http_proxy;
            const nlNoProxy = (process.env.NL_NO_PROXY ?? process.env.NO_PROXY ?? process.env.no_proxy ?? '')
              .split(',').map(s => s.trim()).filter(s => s !== '').map(s => s.replace(/^\*\./, '.')).join(',');

            export default defineConfig({
              testDir: './tests',
              workers: 1,
              timeout: Number(process.env.NL_TIMEOUT_MS ?? 14400000),  // whole test (4 h); NL_WAIT_MS = each wait (10 min)
              outputDir: process.env.NL_OUTPUT_DIR ?? 'test-results',
              reporter: [
                ['list'],
                ['json', { outputFile: process.env.NL_JSON_REPORT ?? 'test-results/report.json' }],
                ['html', { outputFolder: process.env.NL_HTML_REPORT ?? 'playwright-report', open: 'never' }],
              ],
              use: {
                ...devices['Desktop Chrome'],
                ignoreHTTPSErrors: true,
                headless: process.env.NL_HEADED !== '1',
                locale: 'fr-FR',
                trace: 'on',
                screenshot: 'only-on-failure',
                ...(nlProxy ? { proxy: { server: nlProxy, bypass: nlNoProxy || undefined } } : {}),
              },
            });
        """.trimIndent() + "\n"

        fun readme() = """
            # Scripts Playwright générés depuis NeoLoad

            - `tests/*.api.spec.ts` : mode **API**, les requêtes enregistrées par NeoLoad rejouées (APIRequestContext).
            - `tests/*.spec.ts` : mode **navigateur**, pages, liens et formulaires déduits de l'enregistrement ; les lignes
              « ⚠ à confirmer » (clics déduits du nom des transactions) et les `nlTodo(...)` sont à vérifier.
            - `tests/nl-runtime.ts` : variables NeoLoad, extracteurs, actions déduites, journal réseau.

            ```bash
            npm install
            npx playwright install chromium
            NL_PASSWORD=… npx playwright test                # tous les scripts
            npx playwright test tests/mon-parcours.spec.ts --headed
            npx playwright show-report
            ```

            Variables : `BASE_URL_*` (serveurs), `NL_<VARIABLE>` (valeur d'une variable NeoLoad), `NL_ITERATIONS` (tours des Actions), `NL_THINK=1` (think times),
            `NL_PASSWORD` (champs mot de passe, jamais copiés), `NL_ROW` (ligne des variables fichier), `NL_HEADED=1`,
            `NL_WAIT_MS` (mode navigateur : attente maximale d'une requête attendue, d'un élément ou d'une navigation ;
            600000 = 10 min par défaut), `NL_TIMEOUT_MS` (durée maximale du test, 4 h par défaut).
        """.trimIndent() + "\n"

        private val windows = System.getProperty("os.name").lowercase().contains("win")

        /** npm: configured, PATH, usual install locations, login shell (GUI apps do not inherit the terminal PATH). */
        @JvmStatic
        fun findNpm(configured: String? = null): String? {
            val names = if (windows) listOf("npm.cmd", "npm.exe") else listOf("npm")
            val home = System.getProperty("user.home")
            val c = mutableListOf<String>()
            configured?.takeIf { it.isNotBlank() }?.let { c += it }
            System.getenv("PATH")?.split(File.pathSeparator)?.forEach { d -> names.forEach { c += File(d, it).path } }
            c += listOf("/opt/homebrew/bin/npm", "/usr/local/bin/npm", "/usr/bin/npm", "$home/.volta/bin/npm")
            File("$home/.nvm/versions/node").listFiles()?.sortedDescending()?.forEach { c += File(it, "bin/npm").path }
            if (windows) c += listOf("C:\\Program Files\\nodejs\\npm.cmd", (System.getenv("APPDATA") ?: "$home\\AppData\\Roaming") + "\\npm\\npm.cmd")
            c.firstOrNull { File(it).isFile }?.let { return it }
            if (!windows) runCatching {
                val p = ProcessBuilder("/bin/sh", "-lc", "command -v npm").redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText().trim().lines().lastOrNull().orEmpty()
                if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0 && File(out).isFile) return out
            }
            return null
        }

        /** Files that a page loads by itself: in browser mode a recorded one that is not requested is not a gap. */
        val BROWSER_STATIC_EXT = setOf(".js", ".mjs", ".css", ".map", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".bmp", ".ico",
            ".woff", ".woff2", ".ttf", ".otf", ".eot")

        /** Entry point of the test runner inside a runtime directory (used when there is no npx). */
        const val PLAYWRIGHT_CLI = "node_modules/@playwright/test/cli.js"

        /**
         * A Node executable without npm: the one of a runtime prepared from NeoLoad (`<runtime>/node`), `NL_NODE`,
         * the PATH, the usual install directory. NeoLoad ships Node inside its Playwright driver.
         */
        @JvmStatic
        fun findNode(runtime: Path = defaultRuntimeDir()): String? {
            val name = if (windows) "node.exe" else "node"
            val c = mutableListOf<String>()
            c += runtime.resolve("node").resolve(name).toString()
            System.getenv("NL_NODE")?.takeIf { it.isNotBlank() }?.let { c += it }
            System.getenv("PATH")?.split(File.pathSeparator)?.forEach { d -> c += File(d, name).path }
            c += if (windows) listOf("C:\\Program Files\\nodejs\\node.exe") else listOf("/opt/homebrew/bin/node", "/usr/local/bin/node", "/usr/bin/node")
            return c.firstOrNull { File(it).isFile }
        }

        /** Version of `playwright-core` in the runtime ("1.60.0"), null when it is not installed. */
        fun runtimeVersion(runtime: Path): String? = runCatching {
            ObjectMapper().readTree(runtime.resolve("node_modules/playwright-core/package.json").toFile()).path("version").asText().ifEmpty { null }
        }.getOrNull()

        /**
         * Browsers already on the machine that the runtime can use when Playwright has not downloaded its own:
         * the `browsers` directory of a NeoLoad installation, if it holds the Chromium revision that this version
         * of Playwright expects (NeoLoad ships the browsers of its own Playwright driver). Null when Playwright's
         * default directory already has a Chromium, or when nothing fits.
         */
        @JvmStatic
        fun installedBrowsers(runtime: Path = defaultRuntimeDir()): Path? {
            val home = System.getProperty("user.home")
            val default = when {
                windows -> Paths.get(System.getenv("LOCALAPPDATA") ?: "$home\\AppData\\Local", "ms-playwright")
                System.getProperty("os.name").lowercase().contains("mac") -> Paths.get(home, "Library", "Caches", "ms-playwright")
                else -> Paths.get(home, ".cache", "ms-playwright")
            }
            fun chromiumOf(dir: Path): List<String> = dir.toFile().list { _, n -> n.startsWith("chromium-") }?.toList().orEmpty()
            if (chromiumOf(default).isNotEmpty()) return null
            val expected = runCatching { Files.readString(runtime.resolve("node_modules/playwright-core/browsers.json")) }.getOrNull() ?: return null
            return neoLoadHomes().map { it.resolve("browsers") }.firstOrNull { dir ->
                chromiumOf(dir).any { name -> Regex("\"revision\"\\s*:\\s*\"${Regex.escape(name.removePrefix("chromium-"))}\"").containsMatchIn(expected) }
            }
        }

        /** NeoLoad installations: the one this plugin runs in, `NEOLOAD_HOME`, then the usual directories (newest first). */
        private fun neoLoadHomes(): List<Path> {
            val homes = ArrayList<Path>()
            runCatching {
                val jar = Paths.get(PlaywrightRunner::class.java.protectionDomain.codeSource.location.toURI())
                jar.parent?.parent?.let { homes.add(it) } // <NeoLoad>/extlib/neoload-k6-gui.jar
            }
            System.getenv("NEOLOAD_HOME")?.takeIf { it.isNotBlank() }?.let { homes.add(Paths.get(it)) }
            val roots = if (windows) listOf(Paths.get(System.getenv("LOCALAPPDATA") ?: "", "Programs"), Paths.get("C:\\Program Files"))
                else listOf(Paths.get("/Applications"), Paths.get(System.getProperty("user.home"), "Applications"))
            for (root in roots) root.toFile().listFiles { f -> f.isDirectory && f.name.startsWith("NeoLoad") }
                ?.sortedByDescending { it.name }?.forEach { homes.add(it.toPath()) }
            return homes.filter { Files.isDirectory(it.resolve("browsers")) }.distinct()
        }

        fun npxOf(npm: String): String {
            val f = File(npm)
            val name = if (windows) (if (f.name.lowercase().endsWith(".cmd")) "npx.cmd" else "npx.exe") else "npx"
            return File(f.parentFile, name).takeIf { it.isFile }?.path ?: name
        }

        private fun windowsWrap(cmd: List<String>) = if (windows && cmd.first().lowercase().endsWith(".cmd")) listOf("cmd", "/c") + cmd else cmd

        /** Node's directory first in PATH (npx and the Playwright CLI are `#!/usr/bin/env node` scripts). */
        private fun withNodePath(env: MutableMap<String, String>, npm: String) {
            val dir = File(npm).parentFile?.path ?: return
            val key = env.keys.firstOrNull { it.equals("PATH", true) } ?: "PATH"
            env[key] = dir + File.pathSeparator + (env[key] ?: "")
        }
    }
}

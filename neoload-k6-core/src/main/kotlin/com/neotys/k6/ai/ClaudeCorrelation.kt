package com.neotys.k6.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.neotys.k6.converter.ConversionConfig
import com.neotys.k6.converter.ConversionPipeline
import com.neotys.k6.generator.K6Generator
import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName
import com.neotys.k6.validate.K6Validator
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * "Créer le script k6 avec Claude (corrélation)": Claude Code corrects the correlation of a User Path's
 * k6 script, then the plugin checks the result itself.
 *
 * 1. [prepare] builds a workspace: the k6 export of the User Path (validation mode, with `nlTrace`) whose
 *    extractors are removed or kept, the recorded requests/responses of NeoLoad (secrets masked),
 *    `verify.sh` (plays the script once with k6 and prints statuses vs recording and extracted values),
 *    the instructions `CONSIGNES.md` and the initial verification.
 * 2. [run] starts Claude Code headless (`claude -p --output-format stream-json`) in the workspace with
 *    only Read/Write/Edit/Glob/Grep and `sh verify.sh`; its events are reported as they come.
 * 3. The final script is checked again by the plugin (not only trusted from Claude) and Claude's
 *    report (`rapport-correlation.json`) is cross-checked with the variables extracted during that replay.
 */
class ClaudeCorrelation(private val pipeline: ConversionPipeline = ConversionPipeline()) {

    data class Options(
        val claudePath: String,
        val k6Binary: String,
        /** Command that runs [VerifyMain] (java + classpath), the script and k6 path are appended. */
        val verifyCommand: List<String>,
        val env: Map<String, String> = emptyMap(),
        /** Claude Code model (null = the model configured in Claude Code). */
        val model: String? = null,
        /** Keep the NeoLoad extractors and let Claude complete them, instead of starting without correlation. */
        val keepNeoLoadExtractors: Boolean = false,
        val maxIterations: Int = 5,
        val maskSecrets: Boolean = true,
        val timeoutMinutes: Long = 30,
        /** Proxy: `k6/config/proxy.env` of the workspace; its variables are set for Claude Code (inherited by verify.sh → k6). */
        val proxy: com.neotys.k6.config.ProxyConfig? = null,
    )

    data class Workspace(
        val dir: Path,
        val script: Path,
        val initialScript: Path,
        val requestCount: Int,
        val recordedResponses: Int,
        val initial: CheckSummary,
    )

    /** One step of the run, shown in the progress view. */
    data class Event(val kind: String, val text: String, val detail: String? = null)

    data class CheckSummary(val loads: Boolean, val conform: Int, val total: Int, val error: String?, val text: String)

    data class Correlation(
        val variable: String,
        val recordedValue: String,
        val source: String,
        val extractor: String,
        val usedIn: List<String>,
        /** Value seen by Claude when it replayed the script. */
        val claudeReplayValue: String?,
        val claudeVerified: Boolean,
        /** Value extracted during the plugin's own final check (null when the variable was not traced). */
        val checkValue: String?,
        val checkFound: Boolean?,
        val note: String,
    ) {
        val ok: Boolean get() = checkFound ?: claudeVerified
    }

    data class Suspect(val value: String, val usedIn: List<String>, val reason: String)

    data class Report(
        val userPath: String,
        val workspace: Path,
        val script: Path,
        val initialScript: Path,
        val before: CheckSummary?,
        val after: CheckSummary?,
        val verdict: String,
        val summary: String,
        val correlations: List<Correlation>,
        val notCorrelated: List<Suspect>,
        val iterations: Int,
        val claudeTurns: Int,
        val costUsd: Double?,
        val durationMs: Long,
        val claudeText: String,
        val error: String?,
    ) {
        val success: Boolean get() = error == null && after != null && after.loads && after.conform == after.total && correlations.all { it.ok }
    }

    @Volatile private var process: Process? = null
    @Volatile private var stopped = false

    /** Stops Claude Code (the run then ends with the current script). */
    fun stop() {
        stopped = true
        process?.let { p -> p.descendants().forEach { it.destroy() }; p.destroy() }
    }

    // ------------------------------------------------------------------ workspace

    fun prepare(projectDir: Path, userPathName: String, options: Options, workDir: Path, onEvent: (Event) -> Unit = {}): Workspace {
        val project = pipeline.parseProject(projectDir).project
        val userPath = project.userPaths.find { it.name == userPathName }
            ?: throw IllegalArgumentException("Parcours « $userPathName » introuvable")
        Files.createDirectories(workDir)
        workDir.toFile().listFiles()?.forEach { it.deleteRecursively() }

        // k6 export (lib/, data/) in validation mode, then the script of the chosen starting point
        val k6Dir = workDir.resolve("k6")
        pipeline.execute(ConversionConfig(projectDir = projectDir, outputDir = k6Dir, userPathFilter = setOf(userPathName),
            generateReadme = false, generateReport = false, validationTags = true, proxy = options.proxy))
        val script = k6Dir.resolve("scripts").resolve("${SanitizeName.toFileName(userPathName)}.js")
        val start = if (options.keepNeoLoadExtractors) userPath else stripExtractors(userPath)
        val generated = K6Generator().generate(start, project, embedScenario = false, validationTags = true)
        Files.writeString(script, generated.content)
        val initialScript = workDir.resolve("script-initial.js")
        Files.copy(script, initialScript)
        val extractors = K6Validator.requestsOf(userPath).sumOf { it.extractors.size }
        onEvent(Event("Export", "Script k6 généré " + (if (options.keepNeoLoadExtractors) "avec les $extractors extracteurs NeoLoad"
            else "sans corrélation (0 extracteur, $extractors dans NeoLoad)") + " : ${K6Validator.requestsOf(userPath).size} requêtes"))

        // recorded requests and responses
        val requests = K6Validator.requestsOf(userPath)
        val recordedDir = workDir.resolve("enregistrement")
        Files.createDirectories(recordedDir)
        val base = if (projectDir.toString().endsWith(".nlp", ignoreCase = true)) projectDir.parent else projectDir
        val index = StringBuilder("N°\tMéthode\tURL\tStatut enregistré\tTaille réponse\n")
        var responses = 0
        requests.forEachIndexed { i, r ->
            val n = "%03d".format(i)
            val url = absoluteUrl(project, r)
            val body = recordedBody(base, r)
            if (body != null) responses++
            index.append(n).append('\t').append(r.method).append('\t').append(url).append('\t')
                .append(r.recordedStatus ?: "").append('\t').append(body?.length ?: 0).append('\n')
            val sb = StringBuilder()
            sb.append("# Requête ").append(n).append(" · ").append(r.name ?: r.url).append('\n')
            if (r.followsRedirect) sb.append("(requête de redirection NeoLoad : son URL vient de l'en-tête Location de la réponse précédente)\n")
            sb.append("\n## Requête enregistrée\n").append(r.method).append(' ').append(url).append('\n')
            r.headers.forEach { h -> sb.append(h.name).append(": ").append(maskHeader(h.name, h.value ?: "", options.maskSecrets)).append('\n') }
            // a form request replayed from its parameters: the recorded raw form holds the recorded values
            (r.recordedBody ?: r.body)?.let { sb.append('\n').append(if (options.maskSecrets) maskBody(it) else it).append('\n') }
            sb.append("\n## Réponse enregistrée (statut ").append(r.recordedStatus ?: "?").append(")\n")
            r.recordedResponseHeaders?.let { h ->
                h.replace("\r", "").lines().forEach { line ->
                    val c = line.indexOf(':')
                    sb.append(if (c > 0) line.substring(0, c) + ": " + maskHeader(line.substring(0, c), line.substring(c + 1).trim(), options.maskSecrets) else line).append('\n')
                }
            }
            sb.append('\n').append(body ?: "(corps non enregistré dans le projet)").append('\n')
            Files.writeString(recordedDir.resolve("$n.txt"), sb.toString())
        }
        Files.writeString(recordedDir.resolve("index.tsv"), index.toString())
        onEvent(Event("Lecture", "${requests.size} requêtes et $responses réponses enregistrées copiées" +
            (if (options.maskSecrets) " (mots de passe, cookies et en-têtes Authorization masqués)" else "")))

        // verification command
        val verify = workDir.resolve("verify.sh")
        val cmd = (options.verifyCommand + listOf(workDir.relativize(script).toString().replace('\\', '/'), options.k6Binary) +
            options.env.flatMap { (k, v) -> listOf("--env", "$k=$v") }).joinToString(" ") { shellQuote(it) }
        Files.writeString(verify, "#!/bin/sh\n# Joue le script une fois avec k6 et compare chaque requête à l'enregistrement NeoLoad\ncd \"$(dirname \"$0\")\"\nexec $cmd\n")
        verify.toFile().setExecutable(true)

        // initial verification (also given to Claude)
        onEvent(Event("Vérification", "Vérification initiale du script avec k6…"))
        val initial = check(script, options, workDir.resolve(".verif"))
        Files.writeString(workDir.resolve("verification-initiale.txt"), initial.text)
        onEvent(Event("Vérification", "Avant corrélation : ${initial.conform} / ${initial.total} requêtes conformes" +
            (initial.error?.let { " — $it" } ?: "")))

        Files.writeString(workDir.resolve("CONSIGNES.md"), instructions(userPathName, script, workDir, options, requests.size))
        return Workspace(workDir, script, initialScript, requests.size, responses, initial)
    }

    // ------------------------------------------------------------------ run

    /** Runs Claude Code on a prepared workspace, then checks the final script. Blocking. */
    fun run(ws: Workspace, userPathName: String, options: Options, onEvent: (Event) -> Unit): Report {
        val started = System.currentTimeMillis()
        val mapper = ObjectMapper()
        val cmd = mutableListOf<String>()
        val claude = options.claudePath
        if (System.getProperty("os.name").lowercase().contains("win") && claude.lowercase().let { it.endsWith(".cmd") || it.endsWith(".bat") }) cmd += listOf("cmd", "/c")
        cmd += listOf(claude, "-p", "--output-format", "stream-json", "--verbose", "--permission-mode", "acceptEdits",
            "--allowedTools", "Read", "Write", "Edit", "MultiEdit", "Glob", "Grep", "Bash(sh verify.sh:*)", "Bash(sh ./verify.sh:*)",
            "--disallowedTools", "Read(./k6/data/**)", "WebFetch", "WebSearch")
        options.model?.takeIf { it.isNotBlank() }?.let { cmd += listOf("--model", it) }
        onEvent(Event("Claude", "Démarrage de Claude Code" + (options.model?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")))

        val pb = ProcessBuilder(cmd).directory(ws.dir.toFile()).redirectErrorStream(false)
        val env = pb.environment()
        listOf("CLAUDECODE", "CLAUDE_CODE", "CLAUDE_CODE_ENTRYPOINT", "MCP_SESSION_ID").forEach { env.remove(it) }
        val dirs = listOfNotNull(File(claude).parent, File(options.k6Binary).parent)
        // Windows names it "Path": find the key whatever its case, or Claude Code would lose the rest of the PATH
        val pathKey = env.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
        env[pathKey] = (dirs + listOf(env[pathKey] ?: "")).joinToString(File.pathSeparator)
        // proxy of the replays: k6/config/proxy.env, applied here so that `sh verify.sh` → VerifyMain → k6 inherit it
        // (Claude Code itself then reaches its API through this proxy, which an enterprise network requires anyway)
        options.proxy?.let { p ->
            val set = com.neotys.k6.config.EnvFile.applyTo(env, ws.dir.resolve("k6").resolve(com.neotys.k6.config.ProxyConfig.FILE), p.password)
            if (set.isNotEmpty()) onEvent(Event("Proxy", "Rejeux k6 et Claude Code via le proxy " + p.describe()))
        }
        var turns = 0
        var cost: Double? = null
        var finalText = ""
        var error: String? = null
        var iterations = 0
        val stderr = StringBuilder()
        try {
            val p = pb.start()
            process = p
            p.outputStream.use { it.write("Lis le fichier CONSIGNES.md du dossier courant et réalise la tâche décrite, jusqu'au rapport.\n".toByteArray(StandardCharsets.UTF_8)) }
            Thread({ p.errorStream.bufferedReader().useLines { l -> l.forEach { synchronized(stderr) { if (stderr.length < 20_000) stderr.appendLine(it) } } } }, "claude-stderr")
                .apply { isDaemon = true; start() }
            val toolNames = mutableMapOf<String, String>()
            val reader = Thread({
                p.inputStream.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val n = runCatching { mapper.readTree(line) }.getOrNull() ?: continue
                        when (n.path("type").asText()) {
                            "assistant" -> for (c in n.path("message").path("content")) when (c.path("type").asText()) {
                                "text" -> c.path("text").asText().trim().takeIf { it.isNotEmpty() }?.let { onEvent(Event("Claude", it)) }
                                "tool_use" -> {
                                    toolNames[c.path("id").asText()] = c.path("name").asText()
                                    describeTool(c, ws.dir)?.let { onEvent(it) }
                                }
                            }
                            "user" -> for (c in n.path("message").path("content")) if (c.path("type").asText() == "tool_result") {
                                val text = resultText(c)
                                val m = Regex("""REQUÊTES CONFORMES : (\d+) / (\d+)""").find(text)
                                if (m != null) {
                                    iterations++
                                    onEvent(Event("Vérification", "Itération $iterations : ${m.groupValues[1]} / ${m.groupValues[2]} requêtes conformes", text.take(4000)))
                                } else if (c.path("is_error").asBoolean(false)) {
                                    onEvent(Event("Refus", "Action refusée ou en erreur : " + text.lines().firstOrNull().orEmpty().take(200)))
                                }
                            }
                            "result" -> {
                                turns = n.path("num_turns").asInt(0)
                                cost = if (n.has("total_cost_usd")) n.path("total_cost_usd").asDouble() else null
                                finalText = n.path("result").asText("")
                                if (n.path("is_error").asBoolean(false)) error = "Claude Code a terminé en erreur : " + finalText.take(300)
                            }
                        }
                    }
                }
            }, "claude-stdout").apply { isDaemon = true; start() }
            if (!p.waitFor(options.timeoutMinutes, TimeUnit.MINUTES)) {
                stop()
                error = "Claude Code arrêté après ${options.timeoutMinutes} min"
            }
            reader.join(5000)
            if (stopped && error == null) error = "Arrêté par l'utilisateur"
            if (p.exitValue() != 0 && error == null) error = "Claude Code s'est arrêté avec le code ${p.exitValue()}" +
                synchronized(stderr) { stderr.lines().firstOrNull { it.isNotBlank() }?.let { " : $it" } ?: "" }
        } catch (ex: Exception) {
            error = "Claude Code n'a pas pu être lancé : ${ex.message}"
        } finally {
            process = null
        }

        // the plugin's own check of the final script
        onEvent(Event("Vérification", "Vérification finale du script par le plugin…"))
        val after = runCatching { check(ws.script, options, ws.dir.resolve(".verif")) }.getOrNull()
        after?.let {
            Files.writeString(ws.dir.resolve("verification-finale.txt"), it.text)
            onEvent(Event("Vérification", "Après corrélation : ${it.conform} / ${it.total} requêtes conformes" + (it.error?.let { e -> " — $e" } ?: "")))
        }
        val traces = lastTraces
        val reportFile = ws.dir.resolve("rapport-correlation.json")
        val report = if (Files.exists(reportFile)) runCatching { mapper.readTree(reportFile.toFile()) }.getOrNull() else null
        if (report == null && error == null) error = "Claude n'a pas écrit rapport-correlation.json"
        val tracedVars = traces.flatMap { it.vars }
        val correlations = report?.path("correlations")?.map { c ->
            val variable = c.path("variable").asText()
            val key = SanitizeName.toJsIdentifier(variable)
            val traced = tracedVars.filter { it.name == variable || it.k6Key == variable || it.k6Key == key || "ctx.${it.k6Key}" == variable }
            Correlation(
                variable = variable,
                recordedValue = c.path("valeurEnregistree").asText(""),
                source = c.path("source").asText(""),
                extractor = c.path("extracteur").asText(""),
                usedIn = c.path("utiliseeDans").map { it.asText() },
                claudeReplayValue = c.path("valeurRejeu").takeUnless { it.isNull || it.isMissingNode }?.asText(),
                claudeVerified = c.path("verifiee").asBoolean(false),
                checkValue = traced.lastOrNull()?.value,
                checkFound = if (traced.isEmpty()) null else traced.any { it.found },
                note = c.path("remarque").asText(""),
            )
        } ?: emptyList()
        val suspects = report?.path("nonCorrelees")?.map { s ->
            Suspect(s.path("valeur").asText(""), s.path("utiliseeDans").map { it.asText() }, s.path("raison").asText(""))
        } ?: emptyList()
        return Report(
            userPath = userPathName, workspace = ws.dir, script = ws.script, initialScript = ws.initialScript,
            before = ws.initial, after = after,
            verdict = report?.path("verdict")?.asText("") ?: "",
            summary = report?.path("resume")?.asText("") ?: finalText,
            correlations = correlations, notCorrelated = suspects,
            iterations = report?.path("iterations")?.asInt(iterations) ?: iterations,
            claudeTurns = turns, costUsd = cost, durationMs = System.currentTimeMillis() - started,
            claudeText = finalText, error = error,
        )
    }

    @Volatile private var lastTraces: List<K6Validator.Trace> = emptyList()

    private fun check(script: Path, options: Options, workDir: Path): CheckSummary {
        val r = K6Validator().checkScript(script, options.k6Binary, options.env, 300, workDir, 65_536, {}, options.proxy)
        lastTraces = r.traces
        return summarize(r)
    }

    private fun describeTool(c: JsonNode, dir: Path): Event? {
        val input = c.path("input")
        fun rel(p: String): String = runCatching { dir.relativize(Path.of(p)).toString() }.getOrDefault(p)
        return when (c.path("name").asText()) {
            "Read" -> Event("Lecture", rel(input.path("file_path").asText()))
            "Write" -> Event("Écriture", rel(input.path("file_path").asText()))
            "Edit", "MultiEdit" -> Event("Corrélation", "Modification de " + rel(input.path("file_path").asText()),
                input.path("new_string").asText("").take(1500).ifEmpty { null })
            "Grep" -> Event("Recherche", "« " + input.path("pattern").asText() + " »" + (input.path("path").asText("").takeIf { it.isNotEmpty() }?.let { " dans " + rel(it) } ?: ""))
            "Glob" -> Event("Recherche", input.path("pattern").asText())
            "Bash" -> Event("Vérification", "Rejeu du script avec k6 (" + input.path("command").asText().substringAfterLast("&&").trim() + ")")
            else -> Event("Outil", c.path("name").asText())
        }
    }

    private fun resultText(c: JsonNode): String {
        val content = c.path("content")
        return if (content.isTextual) content.asText() else content.joinToString("\n") { it.path("text").asText("") }
    }

    // ------------------------------------------------------------------ helpers

    private fun absoluteUrl(project: NeoLoadProject, r: Request): String {
        if (r.url.startsWith("http://") || r.url.startsWith("https://")) return r.url
        val server = r.server?.let { uid -> project.servers.find { it.name == uid } } ?: return r.url
        return server.toBaseUrl() + (if (r.url.startsWith("/")) r.url else "/" + r.url)
    }

    private fun recordedBody(base: Path, r: Request): String? {
        val f = r.recordedResponseFile?.let { base.resolve(it) } ?: return null
        if (!Files.isRegularFile(f)) return null
        val bytes = Files.newInputStream(f).use { it.readNBytes(MAX_RESPONSE + 1) }
        val type = r.recordedResponseHeaders?.lines()?.firstOrNull { it.lowercase().startsWith("content-type:") }?.lowercase() ?: ""
        val binary = type.contains("image/") || type.contains("font") || type.contains("octet-stream") ||
            bytes.take(2000).count { it == 0.toByte() } > 0
        if (binary) return "(contenu binaire de ${Files.size(f)} octets, non inclus)"
        val text = String(bytes, StandardCharsets.UTF_8)
        return if (bytes.size > MAX_RESPONSE) text.take(MAX_RESPONSE) + "\n… (tronqué : ${Files.size(f)} octets au total)" else text
    }

    private fun instructions(userPath: String, script: Path, dir: Path, o: Options, requests: Int): String {
        val scriptRel = dir.relativize(script).toString().replace('\\', '/')
        return """
            # Corrélation du script k6 du parcours NeoLoad « $userPath »

            Tu es expert en tests de performance (NeoLoad et k6). Le script k6 `$scriptRel` a été converti depuis NeoLoad
            ${if (o.keepNeoLoadExtractors) "avec les extracteurs définis dans NeoLoad, qui peuvent être incomplets"
              else "**sans aucune corrélation** : les valeurs dynamiques enregistrées y sont figées"}.
            Ton travail : corréler ce script pour qu'il rejoue le parcours comme NeoLoad, puis rendre un rapport.

            ## Fichiers
            - `$scriptRel` : le script à corriger (le seul fichier à modifier). `k6/lib/helpers.js` : fonctions utilitaires.
            - `enregistrement/index.tsv` : les $requests requêtes enregistrées (n°, méthode, URL, statut enregistré).
            - `enregistrement/NNN.txt` : pour chaque requête, la requête et la réponse enregistrées par NeoLoad.
              Les mots de passe, cookies et en-têtes Authorization peuvent y être masqués (`‹masqué›`).
            - `verification-initiale.txt` : le résultat du script avant ton travail.
            - Ne lis pas `k6/data/` (jeux de données, potentiellement sensibles).

            ## Méthode
            1. Repère les valeurs dynamiques : une valeur qui apparaît dans une réponse enregistrée puis, figée, dans une
               requête suivante du script (jetons, `state`/`code` OAuth, identifiants, nonces, CSRF, ids de session…).
               Utilise Grep sur `enregistrement/` avec la valeur figée trouvée dans le script.
            2. Pour chacune : extrais-la de la réponse qui la fournit (`res.json(...)`, expression régulière sur
               `String(res.body || '')` ou sur un en-tête comme `res.headers['Location']`), stocke-la dans `ctx.<nom>` et
               remplace la valeur figée par `${'$'}{ctx.<nom>}` dans toutes les requêtes qui l'utilisent. Prévois une valeur par
               défaut si l'extraction échoue. Imite le style d'extraction déjà présent dans le script.
            3. **Garde tous les appels `nlTrace(...)`** et, pour chaque variable extraite par une requête, ajoute-la dans le
               tableau de l'appel `nlTrace` de cette requête : `['NomVariable', 'cleCtx', 'valeur par défaut']`. C'est ce qui
               permet au plugin de vérifier ton travail. Garde le dernier argument `{ n: … }` de `nlTrace`, et ne modifie ni ne
               déplace les lignes qui finissent par `// @nlv` (suivi des éléments par le plugin, retiré à l'enregistrement).
            4. Ne supprime aucune requête, ne change pas l'ordre, ne corrèle pas ce que le navigateur génère lui-même sans
               effet côté serveur (en-têtes `sentry-trace`, `baggage`, horodatages de télémétrie). Les cookies sont gérés par
               le cookie jar de k6 ; les requêtes de redirection NeoLoad suivent déjà le `Location` via `nlRedirectUrl`.
            5. Vérifie avec `sh verify.sh` : il joue le script une fois (1 VU, sans think times) et compare chaque requête
               au statut enregistré, puis liste les variables extraites. Corrige et relance, au plus ${o.maxIterations} fois,
               jusqu'à ce que toutes les requêtes soient conformes ou qu'il ne reste que des écarts que la corrélation
               ne peut pas résoudre (donnée métier qui n'existe plus, droit manquant…).

            ## Rapport
            Écris `rapport-correlation.json` (JSON valide, en français) :
            ```json
            {
              "verdict": "reussi | partiel | echec",
              "resume": "2 à 4 phrases : ce qui a été corrélé, le résultat de la dernière vérification, ce qui reste",
              "iterations": 2,
              "correlations": [
                {
                  "variable": "stateToken",
                  "valeurEnregistree": "valeur figée trouvée dans le script",
                  "source": "GET /oauth2/v1/authorize (corps de la réponse)",
                  "extracteur": "regexp stateToken = '(.*?)';",
                  "utiliseeDans": ["POST /idp/idx/introspect"],
                  "valeurRejeu": "valeur extraite lors de ta dernière vérification, ou null",
                  "verifiee": true,
                  "remarque": ""
                }
              ],
              "nonCorrelees": [
                { "valeur": "...", "utiliseeDans": ["..."], "raison": "pourquoi elle n'a pas été corrélée" }
              ]
            }
            ```
            Termine par un résumé de 3 lignes maximum.
        """.trimIndent() + "\n"
    }

    companion object {
        const val MAX_RESPONSE = 60_000

        /** A copy of the User Path without any extractor (the starting point "sans corrélation"). */
        @JvmStatic
        fun stripExtractors(userPath: UserPath): UserPath {
            fun strip(steps: List<Step>): List<Step> = steps.map { s ->
                when (s) {
                    // without the NeoLoad correlation, a form request starts from its recorded raw form again
                    is RequestStep -> RequestStep(s.request.recordedBody?.let { raw ->
                        s.request.copy(extractors = emptyList(), body = raw, formParams = emptyList())
                    } ?: s.request.copy(extractors = emptyList()))
                    is TransactionStep -> TransactionStep(s.transaction.copy(steps = strip(s.transaction.steps)))
                    is LoopStep -> LoopStep(s.loop.copy(steps = strip(s.loop.steps)))
                    is WhileStep -> WhileStep(s.whileLoop.copy(steps = strip(s.whileLoop.steps)))
                    is IfStep -> IfStep(s.ifThenElse.copy(then = s.ifThenElse.then.copy(steps = strip(s.ifThenElse.then.steps)),
                        elseContainer = s.ifThenElse.elseContainer?.let { it.copy(steps = strip(it.steps)) }))
                    is SwitchStep -> SwitchStep(s.switch.copy(cases = s.switch.cases.map { it.copy(steps = strip(it.steps)) },
                        defaultCase = s.switch.defaultCase?.let { it.copy(steps = strip(it.steps)) }))
                    is TryStep -> s.copy(steps = strip(s.steps), catchSteps = strip(s.catchSteps))
                    else -> s
                }
            }
            return userPath.copy(init = userPath.init?.let { it.copy(steps = strip(it.steps)) },
                actions = userPath.actions.copy(steps = strip(userPath.actions.steps)),
                end = userPath.end?.let { it.copy(steps = strip(it.steps)) })
        }

        private val SECRET_HEADERS = setOf("cookie", "set-cookie", "authorization", "proxy-authorization")

        @JvmStatic
        fun maskHeader(name: String, value: String, mask: Boolean): String =
            if (mask && name.trim().lowercase() in SECRET_HEADERS) {
                // keep the scheme of an Authorization header (Bearer, Basic) so that the need for a token stays visible
                val scheme = value.substringBefore(' ', "").takeIf { name.lowercase().contains("authorization") && it.isNotEmpty() }
                (scheme?.let { "$it " } ?: "") + "‹masqué›"
            } else value

        private val FORM_SECRET = Regex("""(?i)((?:^|&)[^=&]*(?:pass(?:word|wd)?|pwd|secret|credential)[^=&]*=)[^&]*""")
        private val JSON_SECRET = Regex("""(?i)("[^"]*(?:pass(?:word|wd)?|pwd|secret|credential)[^"]*"\s*:\s*)"(?:[^"\\]|\\.)*"""")

        @JvmStatic
        fun maskBody(body: String): String =
            JSON_SECRET.replace(FORM_SECRET.replace(body) { it.groupValues[1] + "‹masqué›" }) { it.groupValues[1] + "\"‹masqué›\"" }

        private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

        /** Plain-text summary of a check (printed by `verify.sh`, read by Claude). */
        @JvmStatic
        fun summarize(r: K6Validator.Result): CheckSummary {
            val sb = StringBuilder()
            if (!r.loads) {
                sb.append("LE SCRIPT NE SE CHARGE PAS : ").append(r.error).append('\n').append(r.log.lines().takeLast(30).joinToString("\n"))
                return CheckSummary(false, 0, 0, r.error, sb.toString())
            }
            val played = r.traces.filter { !it.skipped }
            val conform = played.count { it.statusOk }
            sb.append("REQUÊTES CONFORMES : ").append(conform).append(" / ").append(played.size).append('\n')
            if (r.error != null) sb.append("Erreur k6 : ").append(r.error).append('\n')
            val bad = played.filter { !it.statusOk }
            if (bad.isNotEmpty()) {
                sb.append("\nRequêtes en écart (n° · statut obtenu / enregistré) :\n")
                bad.forEach { t ->
                    sb.append("  #").append("%03d".format(t.id)).append(' ').append(t.method).append(' ').append(t.url.take(160))
                        .append(" → ").append(if (t.status == 0) "erreur" else t.status).append(" / ").append(t.recordedStatus ?: "?")
                    t.error?.let { sb.append(" (").append(it.take(120)).append(')') }
                    if (t.status >= 400 && t.responseBody.isNotBlank()) sb.append("\n      réponse : ").append(t.responseBody.replace(Regex("\\s+"), " ").take(200))
                    sb.append('\n')
                }
            }
            val vars = played.flatMap { t -> t.vars.map { t.id to it } }
            if (vars.isNotEmpty()) {
                sb.append("\nVariables extraites (n° de requête · nom = valeur) :\n")
                vars.forEach { (id, v) ->
                    sb.append("  #").append("%03d".format(id)).append(' ').append(v.name).append(" = ")
                        .append((v.value ?: "(non définie)").take(80)).append(if (v.found) "  ✔" else "  ✖ valeur par défaut").append('\n')
                }
            } else sb.append("\nAucune variable extraite (aucun nlTrace ne déclare de variable).\n")
            return CheckSummary(true, conform, played.size, r.error, sb.toString())
        }

        /** The script without the validation trace, for export (no `nlTrace`, no `nl_recorded` tags). */
        @JvmStatic
        fun cleanForExport(script: String): String {
            var s = script.replace(Regex("""(?s)// @nltrace:begin.*?// @nltrace:end\n?"""), "")
            // trace calls and instrumentation lines of the Check User Path K6 (see ValidationTrace: "// @nlv")
            s = s.lines().filterNot { val t = it.trim(); t.startsWith("nlTrace(") || t.endsWith(com.neotys.k6.generator.ValidationTrace.MARK) }
                .joinToString("\n")
            // SAP actions: nlSapTrace(id, 'SapX', 'objectId', 'params', () => call) → call (its helper was removed above)
            s = s.replace(Regex("""nlSapTrace\(\d+, '(?:[^'\\]|\\.)*', '(?:[^'\\]|\\.)*', '(?:[^'\\]|\\.)*', \(\) => (.+)\)(;?)$""", RegexOption.MULTILINE), "$1$2")
            if (s.contains("nlSapTrace(")) s += "\nfunction nlSapTrace(id, action, objectId, params, fn) { return fn(); }\n"
            return s.replace(Regex(""", nl_recorded: '\d*'"""), "")
        }
    }
}

/** `verify.sh`: plays a k6 script once and prints [ClaudeCorrelation.summarize]. Args: script k6 [--env K=V]... */
object VerifyMain {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 2) { System.err.println("usage: VerifyMain <script.js> <k6> [--env K=V]..."); kotlin.system.exitProcess(2) }
        val env = mutableMapOf<String, String>()
        var i = 2
        while (i + 1 < args.size) { if (args[i] == "--env") args[i + 1].split("=", limit = 2).let { if (it.size == 2) env[it[0]] = it[1] }; i += 2 }
        val r = K6Validator().checkScript(Path.of(args[0]).toAbsolutePath(), args[1], env, 300)
        println(ClaudeCorrelation.summarize(r).text)
    }
}

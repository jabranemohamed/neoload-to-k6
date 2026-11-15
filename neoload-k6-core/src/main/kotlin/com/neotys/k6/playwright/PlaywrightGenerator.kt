package com.neotys.k6.playwright

import com.neotys.k6.generator.K6ScriptBuilder
import com.neotys.k6.generator.SourceMapExtractor
import com.neotys.k6.generator.SourceMapMarkers
import com.neotys.k6.generator.SourceNode
import com.neotys.k6.generator.ThinkTimeGenerator
import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName
import com.neotys.k6.transform.ServerResolver
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/** Kind of Playwright script generated from a NeoLoad User Path. */
enum class PlaywrightMode(val label: String, val suffix: String) {
    /** The recorded HTTP requests replayed with Playwright's APIRequestContext (exact, like the k6 script). */
    API("API", ".api.spec.ts"),
    /** A browser script: navigations, forms and clicks deduced from the recording, API calls awaited. */
    BROWSER("Navigateur", ".spec.ts"),
}

/**
 * NeoLoad User Path → Playwright test (TypeScript). The script imports `./nl-runtime` ([runtime]) and carries the
 * same source-map markers as the k6 script (kinds init/actions/end/transaction/request/delay/loop…), so the K6 panel's
 * tree, highlighting and NeoLoad selection sync work unchanged.
 *
 * Browser mode, per request of the recording: static resources and automatic redirects are left to the browser;
 * a page (`sec-fetch-dest: document`, `sec-fetch-mode: navigate`, or HTML asked and received) becomes `page.goto` (first
 * page), a click on the link found in the previously recorded page, or a form filled and submitted (form of the
 * previous page matching the POST); API calls (XHR/fetch) are awaited with `nlExpectResponses`. A transaction made only
 * of API calls gets an action deduced from its name ("Cliquer sur X" → click on X, "Saisir…" → fields of the posted
 * body): those lines are marked "à confirmer".
 */
class PlaywrightGenerator {

    data class Options(
        val mode: PlaywrightMode,
        val sourceMap: Boolean = true,
        /** Project directory (where `recorded-responses/` lives), needed by the browser mode to read the recorded pages. */
        val projectDir: Path? = null,
    )

    data class Stats(
        var requests: Int = 0,
        var pages: Int = 0,
        var actions: Int = 0,
        var toConfirm: Int = 0,
        var apiCalls: Int = 0,
        var staticSkipped: Int = 0,
        var automatic: Int = 0,
        var extractors: Int = 0,
    )

    data class Result(
        val fileName: String,
        val content: String,
        val sourceMap: List<SourceNode>,
        val warnings: List<String>,
        val stats: Stats,
        /** CSV files of the file variables used (paths relative to the project), to copy into data/. */
        val dataFiles: List<String>,
    )

    fun generate(userPath: UserPath, project: NeoLoadProject, options: Options): Result {
        val g = Gen(userPath, project, options)
        val raw = g.build()
        val ex = SourceMapExtractor.extract(raw)
        return Result(fileName(userPath.name, options.mode), ex.content, ex.nodes, g.warnings, g.stats, g.dataFiles)
    }

    companion object {
        /** `cdt01-connexion.spec.ts` / `cdt01-connexion.api.spec.ts`. */
        @JvmStatic
        fun fileName(userPath: String, mode: PlaywrightMode): String = SanitizeName.toFileName(userPath) + mode.suffix

        /** Content of `nl-runtime.ts`, imported by every generated script. */
        @JvmStatic
        fun runtime(): String = PlaywrightGenerator::class.java.getResourceAsStream("/playwright/nl-runtime.ts")!!
            .use { String(it.readBytes(), StandardCharsets.UTF_8) }

        private val STATIC_EXT = setOf(".css", ".js", ".mjs", ".map", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".bmp", ".ico",
            ".woff", ".woff2", ".ttf", ".otf", ".eot", ".mp4", ".webm", ".mp3")
        private val SKIPPED_HEADERS = setOf("cookie", "host", "content-length", "connection", "accept-encoding", "te", "upgrade")
        private val PASSWORD_KEY = Regex("(?i)pass(word|wd|code)?|pwd|secret|mot_?de_?passe")
        /** Long opaque values (ids, nonces, hashes) are never typed by a user. */
        private val RANDOM_VALUE = Regex("[A-Za-z0-9_\\-]{24,}")
        private val TECHNICAL_KEY = Regex("(?i)token|state|handle|nonce|csrf|xsrf|uuid|session|client_?id|redirect|scope|challenge|^id$|_id$|Id$|fingerprint|signature|timestamp|^ts$")
        /** Login of a sign-in screen (Okta `identifier`, usual form names): typed by the user even inside a technical page. */
        private val LOGIN_KEY = Regex("(?i)^(identifier|username|user_?name|login|e-?mail|j_username)$")
        /**
         * Fields of a form that the page posts by itself (SAML / WS-Federation / OpenID form_post): hidden fields, the
         * browser sends them without any user action.
         */
        private val AUTO_POST_KEY = Regex("(?i)^(SAMLRequest|SAMLResponse|RelayState|wresult|wctx|wa|id_token|code)$")

        internal fun str(s: String): String = "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\r", "\\r").replace("\n", "\\n") + "'"

        private val VAR = Regex("""\$\{([^}]+)}""")

        /** Template literal (or plain string) of a NeoLoad value: `${x}` → `${v('x')}`. */
        internal fun tpl(s: String): String {
            if (!VAR.containsMatchIn(s)) return str(s)
            return "`" + tplInner(s) + "`"
        }

        internal fun tplInner(s: String): String {
            val sb = StringBuilder()
            var last = 0
            for (m in VAR.findAll(s)) {
                sb.append(escTpl(s.substring(last, m.range.first)))
                sb.append("\${v(").append(str(m.groupValues[1])).append(")}")
                last = m.range.last + 1
            }
            sb.append(escTpl(s.substring(last)))
            return sb.toString()
        }

        private fun escTpl(s: String) = s.replace("\\", "\\\\").replace("`", "\\`").replace("\${", "\\\${").replace("\r", "\\r").replace("\n", "\\n")

        /**
         * Body of a NeoLoad form request, built from its parameters like the k6 script (RequestGenerator.buildFormBody):
         * NeoLoad keeps names and values decoded, literals are URL-encoded here and variables at run time.
         */
        internal fun formData(params: List<com.neotys.k6.model.FormParam>): String {
            fun part(s: String, encode: Boolean): String {
                val sb = StringBuilder()
                var last = 0
                fun literal(t: String) { sb.append(escTpl(if (encode) java.net.URLEncoder.encode(t, Charsets.UTF_8) else t)) }
                for (m in VAR.findAll(s)) {
                    literal(s.substring(last, m.range.first))
                    val ref = "v(" + str(m.groupValues[1]) + ")"
                    sb.append("\${").append(if (encode) "encodeURIComponent($ref)" else ref).append("}")
                    last = m.range.last + 1
                }
                literal(s.substring(last))
                return sb.toString()
            }
            return "`" + params.joinToString("&") { part(it.name, it.encodeName) + it.separator + part(it.value, it.encodeValue) } + "`"
        }

        /** Environment variable overriding a NeoLoad variable: `NL_` + name (never `USER`, `PATH`… of the system). */
        internal fun envName(name: String) = "NL_" + name.replace(Regex("[^A-Za-z0-9]"), "_").uppercase(Locale.ROOT)

        internal fun pathOf(url: String): String {
            val noQuery = url.substringBefore('?').substringBefore('#')
            return if (noQuery.startsWith("http://") || noQuery.startsWith("https://"))
                "/" + noQuery.substringAfter("://").substringAfter('/', "")
            else noQuery.ifEmpty { "/" }
        }

        /** Regex literal matching the URL of a recorded request, whatever the host and query string. */
        internal fun urlRegex(url: String): String {
            val path = pathOf(url)
            val sb = StringBuilder("^https?:\\/\\/[^/]+")
            var last = 0
            for (m in VAR.findAll(path)) {
                sb.append(escRegex(path.substring(last, m.range.first))).append("[^/?#&]*")
                last = m.range.last + 1
            }
            sb.append(escRegex(path.substring(last))).append("(?:[?#]|$)")
            return "/" + sb + "/"
        }

        private fun escRegex(s: String) = s.replace(Regex("""[.*+?^${'$'}{}()|\[\]\\/]""")) { "\\" + it.value }

        /** Transaction name without its numbering ("05_Filtrer «National»" → "Filtrer «National»"). */
        internal fun businessName(name: String) = name.trim().replace(Regex("^\\d+\\s*[-_.)]?\\s*"), "").trim()

        /** UI action deduced from a transaction name: (verb, label) or null. */
        internal fun deduceAction(transaction: String): Pair<String, String>? {
            val n = businessName(transaction)
            fun label(s: String) = s.trim().trim('«', '»', '"', '\'', '“', '”', ' ', '\u00A0').trim()
            Regex("(?i)^(?:cliquer|clic|click|appuyer|s[ée]lectionner|choisir|ouvrir)(?:\\s+(?:sur|on|le|la|les|l'))*\\s+(.+)$").find(n)?.let { return "click" to label(it.groupValues[1]) }
            Regex("(?i)^(?:filtrer|rechercher|search|filter)(?:\\s+(?:sur|par|on|by))*\\s+(.+)$").find(n)?.let { return "click" to label(it.groupValues[1]) }
            Regex("(?i)^(?:saisir|remplir|renseigner|entrer|taper|fill|type|enter)\\b(.*)$").find(n)?.let { return "fill" to label(it.groupValues[1]) }
            Regex("(?i)^(?:se\\s+)?(?:d[ée]connexion|d[ée]connecter|logout|log out|sign out)").find(n)?.let { return "click" to "Déconnexion" }
            Regex("(?i)^(?:valider|envoyer|enregistrer|confirmer|submit|save|send)\\b").find(n)?.let { return "click" to label(n.split(Regex("\\s+")).first()) }
            return null
        }
    }

    private class Doc(val url: String, val html: Document)

    /** Role of a recorded request in a browser: loaded by the page, followed redirect, page (navigation/form), API call. */
    private enum class Kind { STATIC, AUTOMATIC, DOCUMENT, API }

    private inner class Gen(val up: UserPath, val project: NeoLoadProject, val o: Options) {
        val b = K6ScriptBuilder()
        val warnings = mutableListOf<String>()
        val stats = Stats()
        val dataFiles = mutableListOf<String>()
        val servers = ServerResolver(project.servers)
        val baseConsts = linkedMapOf<String, String>()
        val api = o.mode == PlaywrightMode.API
        var lastDoc: Doc? = null
        var pageOpened = false
        var decoders = 0
        val decoderDecls = mutableListOf<String>()
        val pending = ArrayDeque<MutableList<String>>()
        val recordedBase: Path? = o.projectDir?.let { if (it.toString().endsWith(".nlp")) it.parent else it }
        /** Responses followed later by a NeoLoad redirect request (see UserPath.farRedirectSources). */
        val farRedirects: Set<String> = up.farRedirectSources()

        fun mark(kind: String, name: String, detail: String? = null) { if (o.sourceMap) b.line(SourceMapMarkers.begin(kind, name, detail)) }
        fun end() { if (o.sourceMap) b.line(SourceMapMarkers.end()) }

        fun build(): String {
            // body first (it collects servers, decoders, warnings), then the header
            val saved = b
            testBody()
            val header = K6ScriptBuilder()
            header.line("// Playwright (${o.mode.label}) — parcours NeoLoad « ${up.name} »")
            header.line(if (api) "// Rejoue les requêtes enregistrées par NeoLoad (APIRequestContext), comme le script k6."
                else "// Script navigateur déduit de l'enregistrement NeoLoad : vérifier les lignes « ⚠ à confirmer ».")
            header.line("import { test, expect } from '@playwright/test';")
            header.line("import { ctx, v, defineVariables, nlStep, nlThink, nlTodo, nlCsv, nlList, nlCounter, NL_ITERATIONS,")
            header.line(if (api) "  nlFetch, nlExpectStatus, nlExtract, nlCheck } from './nl-runtime';"
                else "  nlWatch, nlExpectResponses, nlClick, nlClickLink, nlFill, nlSubmit, nlSubmitActive, NL_TODO_WAIT_MS } from './nl-runtime';")
            header.emptyLine()
            if (baseConsts.isNotEmpty()) {
                if (o.sourceMap) header.line(SourceMapMarkers.begin("pw-config", "Serveurs", "BASE_URL_*"))
                header.comment("Serveurs NeoLoad (surchargeables par variables d'environnement)")
                for ((name, url) in baseConsts) header.line("const $name = process.env.$name ?? ${str(url)};")
                if (o.sourceMap) header.line(SourceMapMarkers.end())
                header.emptyLine()
            }
            variables(header)
            for (d in decoderDecls) header.line(d)
            if (decoderDecls.isNotEmpty()) header.emptyLine()
            return header.build() + "\n" + saved.build()
        }

        // ------------------------------------------------------------------ variables

        fun variables(h: K6ScriptBuilder) {
            val refs = mutableSetOf<String>()
            fun scan(s: String?) { if (s != null) VAR.findAll(s).forEach { refs += it.groupValues[1] } }
            fun walk(steps: List<Step>) {
                for (st in steps) when (st) {
                    is RequestStep -> st.request.let { r ->
                        scan(r.url); scan(r.body); r.headers.forEach { scan(it.value) }
                        r.extractors.forEach { e -> e.fromVariable?.let { refs += it } }
                        r.assertions.forEach { scan(it.contains); scan(it.regexp) }
                    }
                    is TransactionStep -> walk(st.transaction.steps)
                    is LoopStep -> walk(st.loop.steps)
                    is WhileStep -> { st.whileLoop.conditions.forEach { scan(it.operand1); scan(it.operand2) }; walk(st.whileLoop.steps) }
                    is IfStep -> { st.ifThenElse.conditions.forEach { scan(it.operand1); scan(it.operand2) }; walk(st.ifThenElse.then.steps); st.ifThenElse.elseContainer?.let { walk(it.steps) } }
                    is SwitchStep -> { scan(st.switch.value); st.switch.cases.forEach { walk(it.steps) }; st.switch.defaultCase?.let { walk(it.steps) } }
                    is TryStep -> { walk(st.steps); walk(st.catchSteps) }
                    is JavaScriptStep -> Regex("""getValue\(\s*["']([^"']+)""").findAll(st.originalScript ?: st.script).forEach { refs += it.groupValues[1] }
                    else -> {}
                }
            }
            up.init?.let { walk(it.steps) }; walk(up.actions.steps); up.end?.let { walk(it.steps) }
            val used = project.variables.filter { v -> refs.any { it == v.name || it.startsWith(v.name + ".") } }
            if (used.isEmpty()) return
            if (o.sourceMap) h.line(SourceMapMarkers.begin("pw-config", "Variables", "${used.size} variable(s) du projet"))
            h.comment("Variables du projet NeoLoad utilisées par le parcours (valeur par défaut surchargeable par l'environnement)")
            val vars = used.filter { it !is FileVariable && it !is ListVariable }
            val files = used.filter { it is FileVariable || it is ListVariable }
            h.line("defineVariables({")
            for (v in vars) {
                val key = str(v.name)
                when (v) {
                    is ConstantVariable -> h.line("  $key: () => process.env.${envName(v.name)} ?? ${str(v.value)},")
                    is CounterVariable -> h.line("  $key: nlCounter(${v.start}, ${v.end}, ${v.increment}),")
                    is RandomNumberVariable -> h.line("  $key: () => Math.floor(Math.random() * (${v.max} - ${v.min} + 1)) + ${v.min},")
                    is JavaScriptVariable -> {
                        if (Regex("\\b(context|logger|java)\\.").containsMatchIn(v.script)) warnings += "Variable JavaScript « ${v.name} » : API NeoLoad à revoir"
                        h.line("  $key: () => { ${v.script.replace("\n", " ")} },")
                    }
                    else -> {}
                }
            }
            h.line("}, {")
            for (v in files) {
                when (v) {
                    is FileVariable -> {
                        val file = v.path.substringAfterLast('/').substringAfterLast('\\')
                        dataFiles += v.path
                        // NeoLoad "start from line" N: the first N-1 rows of data are skipped
                        h.line("  ${str(v.name)}: nlCsv(${str(file)}, ${str(v.delimiter)}, ${v.isFirstLineHeader}, [${v.columnNames.joinToString(", ") { str(it) }}], ${v.order == FileOrder.RANDOM}" +
                            (if (v.startFromLine > 1) ", ${v.startFromLine}" else "") + "),")
                    }
                    is ListVariable -> h.line("  ${str(v.name)}: nlList([${v.columnNames.joinToString(", ") { str(it) }}], [" +
                        v.rows.joinToString(", ") { row -> "[" + row.joinToString(", ") { str(it) } + "]" } + "], ${v.order == FileOrder.RANDOM}),")
                    else -> {}
                }
            }
            h.line("});")
            if (o.sourceMap) h.line(SourceMapMarkers.end())
            h.emptyLine()
        }

        // ------------------------------------------------------------------ test

        fun testBody() {
            val title = if (api) "${up.name} (API)" else up.name
            b.openBlock("test(${str(title)}, async ({ ${if (api) "request" else "page"} }) =>")
            if (api) b.line("let r: any;") else b.line("nlWatch(page);")
            up.init?.takeIf { it.steps.isNotEmpty() }?.let {
                mark("init", "Init")
                container("Init", it.steps)
                end()
            }
            mark("actions", "Actions")
            b.openBlock("for (let it = 0; it < NL_ITERATIONS; it++)")
            container("Actions", up.actions.steps, iterationTitle = true)
            b.closeBlock()
            end()
            up.end?.takeIf { it.steps.isNotEmpty() }?.let {
                mark("end", "End")
                container("End", it.steps)
                end()
            }
            b.closeBlock(");")
        }

        fun stepArgs() = if (api) "" else ", page"

        fun container(name: String, steps: List<Step>, iterationTitle: Boolean = false) {
            val title = if (iterationTitle) "NL_ITERATIONS > 1 ? `Actions · itération \${it + 1}` : 'Actions'" else str(name)
            b.openBlock("await nlStep($title, async () =>")
            pending.addLast(mutableListOf())
            steps(steps)
            flush()
            pending.removeLast()
            b.closeBlock("${stepArgs()});")
        }

        fun steps(steps: List<Step>) { for (s in steps) step(s) }

        fun step(s: Step) {
            when (s) {
                is RequestStep -> request(s.request)
                is TransactionStep -> transaction(s.transaction)
                is DelayStep -> { mark("delay", s.name ?: "Delay", s.duration); b.line("await nlThink(${ms(s.duration)});"); end() }
                is ThinkTimeStep -> { mark("thinktime", s.name ?: "Think time", s.duration); b.line("await nlThink(${ms(s.duration)});"); end() }
                is LoopStep -> {
                    mark("loop", s.loop.name ?: "Loop", "x ${s.loop.count}")
                    b.openBlock("for (let i${depth()} = 0; i${depth()} < ${s.loop.count}; i${depth()}++)")
                    loopDepth++; steps(s.loop.steps); loopDepth--
                    b.closeBlock()
                    end()
                }
                is WhileStep -> {
                    mark("while", s.whileLoop.name ?: "While")
                    if (api) {
                        b.line("let guard${depth()} = 0;")
                        b.openBlock("while ((${conditions(s.whileLoop.conditions, s.whileLoop.match)}) && guard${depth()}++ < ${s.whileLoop.maxIterations})")
                        loopDepth++; steps(s.whileLoop.steps); loopDepth--
                        b.closeBlock()
                    } else {
                        b.comment("Boucle « Tant que » NeoLoad jouée une fois (la condition porte sur des valeurs non extraites en mode navigateur)")
                        steps(s.whileLoop.steps)
                    }
                    end()
                }
                is IfStep -> {
                    mark("if", s.ifThenElse.name ?: "If")
                    if (api) {
                        b.openBlock("if (${conditions(s.ifThenElse.conditions, s.ifThenElse.match)})")
                        steps(s.ifThenElse.then.steps)
                        s.ifThenElse.elseContainer?.let { b.closeBlock(); b.openBlock("else"); steps(it.steps) }
                        b.closeBlock()
                    } else {
                        b.comment("Condition NeoLoad : branche « Alors » seulement (${conditionText(s.ifThenElse.conditions)})")
                        warnings += "Condition « ${s.ifThenElse.name ?: "If"} » : seule la branche « Alors » est jouée en mode navigateur"
                        steps(s.ifThenElse.then.steps)
                    }
                    end()
                }
                is SwitchStep -> {
                    mark("switch", s.switch.name ?: "Switch")
                    if (api) {
                        b.openBlock("switch (${tpl(s.switch.value)})")
                        for (c in s.switch.cases) { b.line("case ${tpl(c.value)}: {"); steps(c.steps); b.line("  break;"); b.line("}") }
                        s.switch.defaultCase?.let { b.line("default: {"); steps(it.steps); b.line("}") }
                        b.closeBlock()
                    } else {
                        b.comment("Switch NeoLoad : premier cas seulement")
                        s.switch.cases.firstOrNull()?.let { steps(it.steps) }
                    }
                    end()
                }
                is JavaScriptStep -> {
                    mark("javascript", s.name ?: "JavaScript")
                    if (api) {
                        b.comment("JavaScript NeoLoad converti (ctx = variables) : à revoir")
                        b.openBlock("try")
                        playwrightJs(s).lines().filter { it.isNotBlank() }.forEach { b.line(it.trim()) }
                        b.closeBlock(" catch (e) { console.warn('JavaScript « ${(s.name ?: "JavaScript").replace("'", "")} » : ' + e); }")
                        warnings += "JavaScript « ${s.name ?: "JavaScript"} » : code k6 repris tel quel, à revoir"
                    } else {
                        b.comment("JavaScript NeoLoad non joué en mode navigateur (« ${s.name ?: "JavaScript"} »)")
                    }
                    end()
                }
                is TryStep -> {
                    mark("try", s.name ?: "try")
                    b.openBlock("try")
                    steps(s.steps)
                    b.closeBlock()
                    b.openBlock("catch (e)")
                    b.line("console.error('Try…Catch : ' + e);")
                    steps(s.catchSteps)
                    b.closeBlock()
                    end()
                }
                is SapStep -> {
                    mark("sap", s.name, "Sap${s.action}")
                    b.line("nlTodo(${str("${s.name} : action SAP GUI (client Windows) non jouable dans un navigateur — voir l'onglet K6 SAP")});")
                    if (warnings.none { it.startsWith("SAP GUI") }) warnings += "SAP GUI : actions du client lourd SAP non convertibles en Playwright (voir l'onglet K6 SAP)"
                    end()
                }
                is KafkaSendStep, is SqlConnectionStep, is SqlStatementStep, is SqlDisconnectionStep, is CustomActionStep -> {
                    val (kind, name) = when (s) {
                        is KafkaSendStep -> "kafka" to s.name
                        is SqlConnectionStep -> "sql-connection" to s.name
                        is SqlStatementStep -> "sql" to s.name
                        is SqlDisconnectionStep -> "sql-disconnection" to s.name
                        is CustomActionStep -> "custom" to (s.name ?: s.type)
                        else -> "custom" to "?"
                    }
                    mark(kind, name)
                    if (com.neotys.k6.generator.WebSocketGenerator.isWebSocket(s) && !api) {
                        b.comment("$name : WebSocket ouvert et utilisé par la page elle-même")
                    } else if (com.neotys.k6.generator.WebSocketGenerator.isWebSocket(s)) {
                        b.line("nlTodo(${str("$name : WebSocket non rejoué en mode API (le script k6 le rejoue avec k6/websockets)")});")
                        warnings += "$name : WebSocket non rejoué en mode API Playwright"
                    } else {
                        b.line("nlTodo(${str("$name : action non HTTP non convertie en Playwright")});")
                        warnings += "$name : action non HTTP (Kafka, SQL, action personnalisée) non convertie en Playwright"
                    }
                    end()
                }
            }
        }

        var loopDepth = 0
        fun depth() = loopDepth

        fun ms(duration: String) = String.format(Locale.ROOT, "%.0f", ThinkTimeGenerator.parseDuration(duration) * 1000)

        /**
         * Operand of a NeoLoad condition: `${x}` references, or the bare name of a variable (NeoLoad accepts
         * `var_nombre_total` without `${}`, the k6 generator treats it the same way), otherwise a literal.
         */
        fun operand(s: String): String {
            val t = s.trim()
            if (!VAR.containsMatchIn(t) && Regex("[A-Za-z_][A-Za-z0-9_.]*").matches(t) &&
                (t in extracted || project.variables.any { it.name == t || t.startsWith(it.name + ".") })) return "v(${str(t)})"
            return tpl(s)
        }

        fun conditions(list: List<Condition>, match: MatchType): String {
            if (list.isEmpty()) return "true"
            return list.joinToString(if (match == MatchType.ALL) " && " else " || ") { c ->
                val a = operand(c.operand1)
                val b2 = operand(c.operand2 ?: "")
                when (c.operator) {
                    ConditionOperator.EQUALS -> "$a === $b2"
                    ConditionOperator.NOT_EQUALS -> "$a !== $b2"
                    ConditionOperator.CONTAINS -> "$a.includes($b2)"
                    ConditionOperator.NOT_CONTAINS -> "!$a.includes($b2)"
                    ConditionOperator.STARTS_WITH -> "$a.startsWith($b2)"
                    ConditionOperator.ENDS_WITH -> "$a.endsWith($b2)"
                    ConditionOperator.MATCHES -> "new RegExp($b2).test($a)"
                    ConditionOperator.EXISTS -> "$a !== ''"
                    ConditionOperator.NOT_EXISTS -> "$a === ''"
                    ConditionOperator.GREATER_THAN -> "Number($a) > Number($b2)"
                    ConditionOperator.LESS_THAN -> "Number($a) < Number($b2)"
                    ConditionOperator.GREATER_OR_EQUAL -> "Number($a) >= Number($b2)"
                    ConditionOperator.LESS_OR_EQUAL -> "Number($a) <= Number($b2)"
                }
            }
        }

        fun conditionText(list: List<Condition>) = list.joinToString(" / ") { "${it.operand1} ${it.operator} ${it.operand2 ?: ""}".trim() }

        // ------------------------------------------------------------------ transactions

        /** A business transaction ("05_Filtrer…", not a page "/login"): the user action it stands for is deduced once. */
        inner class Frame(val t: Transaction, val business: Boolean) {
            var acted = false; var deduced = false
            /** The user action could not be deduced (nlTodo): nothing will trigger the requests of this transaction. */
            var todo = false
        }
        val frames = ArrayDeque<Frame>()

        fun transaction(t: Transaction) {
            mark("transaction", t.name)
            b.openBlock("await nlStep(${str(t.name)}, async () =>")
            pending.addLast(mutableListOf())
            frames.addLast(Frame(t, !api && !t.name.startsWith("/") && !t.name.contains("://") && frames.none { it.business }))
            steps(t.steps)
            flush()
            frames.removeLast()
            pending.removeLast()
            b.closeBlock("${stepArgs()});")
            end()
        }

        fun businessFrame() = frames.firstOrNull { it.business }
        fun markActed() { businessFrame()?.acted = true }

        /** First request of a business transaction that needs a user action: the action deduced from its name, once. */
        fun ensureAction() {
            val f = businessFrame() ?: return
            if (f.acted || f.deduced) return
            f.deduced = true
            deducedAction(f.t)
        }

        /** Action deduced from the transaction name (to confirm), placed before the requests it triggers. */
        fun deducedAction(t: Transaction) {
            val requests = mutableListOf<Request>()
            fun walk(steps: List<Step>) {
                for (s in steps) when (s) {
                    is RequestStep -> requests += s.request
                    is TransactionStep -> walk(s.transaction.steps)
                    is LoopStep -> walk(s.loop.steps)
                    is IfStep -> walk(s.ifThenElse.then.steps)
                    is WhileStep -> walk(s.whileLoop.steps)
                    is SwitchStep -> s.switch.cases.firstOrNull()?.let { walk(it.steps) }
                    is TryStep -> walk(s.steps)
                    else -> {}
                }
            }
            walk(t.steps)
            val kinds = requests.map { classify(it) }
            val action = deduceAction(t.name)
            val post = requests.firstOrNull { it.method != HttpMethod.GET && userFields(it).isNotEmpty() }
            when (if (action == null && post != null) "fill" else action?.first) {
                "click" -> {
                    b.line("// ⚠ à confirmer : clic déduit du nom de la transaction")
                    b.line("await nlClick(page, ${str(action!!.second)});")
                    stats.actions++; stats.toConfirm++
                    warnings += "⚠ ${t.name} : clic sur « ${action.second} » déduit du nom de la transaction, à confirmer"
                }
                "fill" -> {
                    val fields = post?.let { userFields(it) }.orEmpty()
                    if (fields.isEmpty()) {
                        b.line("nlTodo(${str("${t.name} : champs à saisir introuvables dans la requête enregistrée")});")
                        stats.toConfirm++
                        warnings += "⚠ ${t.name} : saisie à compléter (aucun champ dans les requêtes enregistrées)"
                    } else {
                        fills(post!!, fields)
                        warnings += "⚠ ${t.name} : ${fields.size} champ(s) déduit(s) du corps de ${post.method} ${pathOf(post.url)}, à confirmer"
                    }
                }
                else -> {
                    b.line("nlTodo(${str("${t.name} : action de l'utilisateur à compléter")});")
                    stats.toConfirm++
                    businessFrame()?.todo = true
                    warnings += "⚠ ${t.name} : action de l'utilisateur à compléter (déclenche ${kinds.count { it == Kind.API }} appel(s) API)"
                }
            }
        }

        fun flush() {
            val list = pending.lastOrNull() ?: return
            if (list.isEmpty()) return
            b.line("await nlExpectResponses(page, [")
            list.forEach { b.line("  $it,") }
            // action to complete: the requests are still reported as not observed, without waiting NL_WAIT_MS for them
            b.line(if (businessFrame()?.todo == true) "], NL_TODO_WAIT_MS);  // action à compléter : pas d'attente complète" else "]);")
            list.clear()
        }

        // ------------------------------------------------------------------ requests

        fun request(r: Request) {
            stats.requests++
            val name = r.name ?: r.url
            mark("request", name, "${r.method} ${r.url}")
            if (api) apiRequest(r) else browserRequest(r)
            end()
        }

        fun urlExpr(r: Request): String {
            if (r.url.startsWith("http://") || r.url.startsWith("https://")) return tpl(r.url)
            val server = servers.getServer(r) ?: return tpl(r.url)
            val const = "BASE_URL_" + server.host.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]"), "_")
            baseConsts[const] = server.toBaseUrl()
            val path = if (r.url.startsWith("/")) r.url else "/" + r.url
            return "`\${$const}" + tplInner(path) + "`"
        }

        fun apiRequest(r: Request) {
            val headers = r.headers.filter { h ->
                val n = h.name.lowercase()
                !n.startsWith(":") && n != "cookie" && (n !in SKIPPED_HEADERS || (h.value?.contains("\${") == true))
            }
            val opts = mutableListOf<String>()
            if (headers.isNotEmpty()) opts += "headers: { " + headers.joinToString(", ") { str(it.name) + ": " + tpl(it.value ?: "") } + " }"
            // Recorded Cookie header kept for its variables (same rule as the k6 script): its cookies that still
            // have the recorded value give way to the ones of the session, a cookie whose value is a variable is
            // an explicit injection. nlFetch merges them with the cookies of the request context.
            r.headers.firstOrNull { it.name.equals("cookie", true) && it.value?.contains("\${") == true }?.value?.let { cookie ->
                val (injected, recorded) = cookie.split(';').map { it.trim() }.filter { it.isNotEmpty() }
                    .partition { it.substringAfter('=', "").contains("\${") }
                opts += "cookie: { recorded: ${tpl(recorded.joinToString("; "))}" +
                    (if (injected.isEmpty()) "" else ", injected: ${tpl(injected.joinToString("; "))}") + " }"
            }
            if (r.formParams.isNotEmpty()) opts += "data: " + formData(r.formParams)
            else if (!r.body.isNullOrEmpty() && r.method != HttpMethod.GET) opts += "data: " + tpl(r.body)
            // NeoLoad redirect: Location of the previous response, or of the response named by refererUid
            if (r.followsRedirect) opts += (r.redirectOfUid?.takeIf { it in farRedirects }?.let { "redirect: ${str(it)}" } ?: "redirect: true")
            r.uid?.takeIf { it in farRedirects }?.let { opts += "keep: ${str(it)}" }
            val ext = com.neotys.k6.generator.RequestGenerator.extensionOf(r.url)
            if (r.extractors.isEmpty() && ext in STATIC_EXT) opts += "ext: ${str(ext)}"
            val label = "${r.method} ${pathOf(r.url)}"
            b.line("r = await nlFetch(request, ${str(r.method.name)}, ${urlExpr(r)}" + (if (opts.isEmpty()) "" else ", { ${opts.joinToString(", ")} }") + ");")
            b.line("nlExpectStatus(r, ${r.recordedStatus ?: "undefined"}, ${str(label)});")
            for (e in r.extractors) extractor(e)
            for (a in r.assertions) assertion(a, label)
        }

        fun extractor(e: Extractor) {
            stats.extractors++
            val spec = mutableListOf<String>()
            when {
                e.jsonpath != null -> spec += "jsonpath: ${str(e.jsonpath)}"
                e.regexp != null -> spec += "regexp: ${str(e.regexp)}"
                e.headerName != null -> spec += "header: ${str(e.headerName)}"
                else -> {
                    warnings += "Extracteur « ${e.name} » (${e.strategy}) non converti : valeur par défaut"
                    b.line("ctx[${str(e.name)}] = ${str(e.defaultValue ?: "<NOT FOUND>")};  // extracteur ${e.strategy} non converti")
                    return
                }
            }
            e.template?.let { spec += "template: ${str(it)}" }
            if (e.matchNumber != 1) spec += "match: ${e.matchNumber}"
            // like the k6 script: NeoLoad extractors search the body and the headers (Extractor.from is the extract type)
            e.fromVariable?.let { spec += "variable: ${str(it)}" }
            e.defaultValue?.let { spec += "def: ${str(it)}" }
            when (e.decode) {
                DecodeType.HTML -> spec += "decode: 'html'"
                DecodeType.URL -> spec += "decode: 'url'"
                DecodeType.CUSTOM -> e.jsDecoder?.let {
                    val n = "nlDecoder${++decoders}"
                    decoderDecls += "const $n = (() => { ${it.replace("\n", " ")}; return decode; })();"
                    spec += "custom: $n"
                }
                null -> {}
            }
            b.line("nlExtract(${str(e.name)}, r, { ${spec.joinToString(", ")} });")
        }

        fun assertion(a: Assertion, label: String) {
            val not = if (a.not) "!" else ""
            val expr = when {
                a.statusCode != null -> "${not}(r.status === ${a.statusCode})"
                a.contains != null -> "${not}r.body.includes(${tpl(a.contains)})"
                a.regexp != null -> "${not}new RegExp(${tpl(a.regexp)}).test(r.body)"
                else -> { warnings += "Assertion « ${a.name ?: label} » (${a.strategy}) non convertie"; return }
            }
            b.line("nlCheck(r, ${str((a.name ?: "assertion") + " — " + label)}, $expr);")
        }

        // ------------------------------------------------------------------ browser mode

        fun header(r: Request, name: String) = r.headers.firstOrNull { it.name.equals(name, true) }?.value?.lowercase()

        fun recordedType(r: Request) = r.recordedResponseHeaders?.lines()?.firstOrNull { it.lowercase().startsWith("content-type:") }?.lowercase().orEmpty()

        fun classify(r: Request): Kind {
            if (r.followsRedirect) return Kind.AUTOMATIC
            val ext = com.neotys.k6.generator.RequestGenerator.extensionOf(r.url)
            val dest = header(r, "sec-fetch-dest")
            val mode = header(r, "sec-fetch-mode")
            if (dest == "iframe" || dest == "frame") return Kind.AUTOMATIC
            if (dest == "document" || mode == "navigate") return Kind.DOCUMENT
            if (ext in STATIC_EXT || dest in setOf("style", "script", "image", "font", "manifest", "audio", "video")) return Kind.STATIC
            val type = recordedType(r)
            if (dest == null && mode == null && header(r, "accept")?.startsWith("text/html") == true && type.contains("text/html")) return Kind.DOCUMENT
            if (type.contains("image/") || type.contains("font") || type.contains("text/css") || type.contains("javascript")) return Kind.STATIC
            return Kind.API
        }

        /** Without browser headers (hand-made project): the first GET that looks like a page opens the browser. */
        fun looksLikePage(r: Request): Boolean {
            if (r.method != HttpMethod.GET) return false
            val ext = com.neotys.k6.generator.RequestGenerator.extensionOf(r.url)
            val type = recordedType(r)
            val path = pathOf(r.url)
            return header(r, "accept")?.contains("text/html") == true || type.contains("text/html") ||
                ((ext.isEmpty() || ext == ".html" || ext == ".htm") && !path.contains("/api/") && type.isEmpty() && header(r, "sec-fetch-dest") == null)
        }

        fun browserRequest(r: Request) {
            val kind = classify(r).let { if (it == Kind.API && !pageOpened && looksLikePage(r)) Kind.DOCUMENT else it }
            when (kind) {
                Kind.STATIC -> { stats.staticSkipped++; b.line("// ${r.method} ${pathOf(r.url)} : ressource chargée par le navigateur") }
                Kind.AUTOMATIC -> { stats.automatic++; b.line("// ${r.method} ${pathOf(r.url)} : " + (if (r.followsRedirect) "redirection suivie par le navigateur" else "cadre (iframe) chargé par la page")) }
                Kind.API -> {
                    // sign-in API call (Okta /idp/idx/identify, /challenge/answer…): the login and the password are typed
                    // by the user even when the transaction is a technical page ("/auth/services/…") with no business name
                    val credentials = if (r.method == HttpMethod.GET) emptyList()
                        else userFields(r).filter { (k, _) -> LOGIN_KEY.matches(k) || PASSWORD_KEY.containsMatchIn(k) }
                    if (credentials.isNotEmpty()) {
                        fills(r, credentials)
                        warnings += "⚠ ${r.method} ${pathOf(r.url)} : écran de connexion, ${credentials.size} champ(s) déduit(s) du corps envoyé, à confirmer"
                    } else ensureAction()
                    stats.apiCalls++
                    b.line("// ${r.method} ${pathOf(r.url)} : appel API attendu")
                    pending.lastOrNull()?.add("[${str(r.method.name)}, ${urlRegex(r.url)}]")
                }
                Kind.DOCUMENT -> { flush(); document(r) }
            }
        }

        fun document(r: Request) {
            stats.pages++
            val prev = lastDoc
            val url = urlExpr(r)
            if (r.method == HttpMethod.GET) {
                val target = absolute(r)
                val link = if (prev != null && target != null) findLink(prev, target) else null
                when {
                    !pageOpened -> { flush(); b.line("await page.goto($url);"); stats.actions++; markActed() }
                    link != null -> { flush(); b.line("await nlClickLink(page, ${str(link)}, $url);  // lien de la page enregistrée"); stats.actions++; markActed() }
                    else -> {
                        // no link in the recorded page: opened by the application (redirect, script, SSO) → awaited
                        ensureAction()
                        b.line("// ${r.method} ${pathOf(r.url)} : page ouverte par l'application (attendue)")
                        pending.lastOrNull()?.add("[${str(r.method.name)}, ${urlRegex(r.url)}]")
                    }
                }
            } else {
                formSubmit(r, prev)
            }
            pageOpened = true
            readDoc(r)?.let { lastDoc = it }
        }

        fun formSubmit(r: Request, prev: Doc?) {
            val fields = postedFields(r)
            // SAML / OpenID form posted by the page itself (hidden fields): nothing to type or click, the browser sends it
            if (fields.any { (k, _) -> AUTO_POST_KEY.matches(k) }) {
                stats.automatic++
                b.line("// ${r.method} ${pathOf(r.url)} : formulaire envoyé automatiquement par la page (${fields.map { it.first }.filter { AUTO_POST_KEY.matches(it) }.joinToString(", ")})")
                pending.lastOrNull()?.add("[${str(r.method.name)}, ${urlRegex(r.url)}]")
                return
            }
            val form = prev?.let { findForm(it, r, fields.map { f -> f.first }) }
            if (form == null) {
                val label = "${r.method} ${pathOf(r.url)}"
                val f = businessFrame()
                val userFields = userFields(r)
                when {
                    f != null && !f.acted -> ensureAction()
                    userFields.isNotEmpty() -> { fills(r, userFields); warnings += "⚠ $label : formulaire absent de la page enregistrée, champs déduits du corps envoyé" }
                    else -> {
                        b.line("nlTodo(${str("$label : formulaire introuvable dans la page enregistrée, envoi à compléter")});")
                        stats.toConfirm++
                        warnings += "⚠ $label : formulaire introuvable dans la page enregistrée précédente"
                    }
                }
                b.line("// $label : envoi attendu")
                pending.lastOrNull()?.add("[${str(r.method.name)}, ${urlRegex(r.url)}]")
                return
            }
            flush()
            markActed()
            val (locator, el) = form
            b.openBlock("")
            b.line("const form = page.locator(${str(locator)}).first();  // formulaire de la page enregistrée")
            for ((k, v) in fields) {
                val input = el.selectFirst("[name=\"${k.replace("\"", "\\\"")}\"]")
                val type = input?.attr("type")?.lowercase().orEmpty()
                val sel = str("[name=\"$k\"]")
                when {
                    input == null || type == "hidden" || type == "submit" || type == "button" -> {}
                    type == "password" || PASSWORD_KEY.containsMatchIn(k) -> b.line("await form.locator($sel).fill(${password(v)});  // mot de passe jamais copié")
                    input.tagName() == "select" -> b.line("await form.locator($sel).selectOption(${tpl(v)});")
                    type == "checkbox" || type == "radio" -> b.line("await form.locator(${str("[name=\"$k\"][value=\"$v\"]")}).check();")
                    else -> b.line("await form.locator($sel).fill(${tpl(v)});")
                }
                if (input != null && type != "hidden") stats.actions++
            }
            b.line("await nlSubmit(form);")
            b.closeBlock()
            stats.actions++
        }

        /** Fields typed by the user: posted values without technical ones (tokens, ids, extracted values). */
        fun userFields(r: Request): List<Pair<String, String>> = postedFields(r).filter { (k, v) ->
            v.length in 1..300 && !k.startsWith("_") && !TECHNICAL_KEY.containsMatchIn(k) &&
                VAR.findAll(v).none { m -> m.groupValues[1] in extracted } && !v.startsWith("{") && !v.startsWith("[") &&
                !v.startsWith("http://") && !v.startsWith("https://") && !RANDOM_VALUE.matches(v)
        }

        val extracted: Set<String> by lazy { com.neotys.k6.transform.VariableInliner.collectExtractorNames(up) }

        /**
         * NeoLoad JavaScript in the conventions of the Playwright runtime, where variables keep their NeoLoad names
         * (`v('X')` reads, `ctx['X']` holds the values set by scripts and extractors). The k6 conversion of the same
         * script (`JavaScriptStep.script`) uses k6 identifiers (`ctx.varX`, `${X}` resolved by the k6 generator):
         * reused as is, the values set here were never seen by the following requests.
         */
        fun playwrightJs(s: JavaScriptStep): String {
            val original = s.originalScript
            if (original.isNullOrBlank()) {
                // no NeoLoad source (YAML project): at least turn the `${X}` references into v('X')
                return s.script.replace(Regex("`\\$\\{([^}`]+)}`")) { "v(${str(it.groupValues[1])})" }
            }
            return original
                .replace(Regex("""context\.variableManager\.getValue\(\s*["']([^"']+)["']\s*\)""")) { "v(${str(it.groupValues[1])})" }
                .replace(Regex("""context\.variableManager\.setValue\(\s*["']([^"']+)["']\s*,\s*(.+?)\)\s*;""")) {
                    "ctx[${str(it.groupValues[1])}] = String(${it.groupValues[2].trim()});"
                }
                .replace("logger.debug(", "console.log(").replace("logger.info(", "console.log(")
                .replace("logger.warn(", "console.warn(").replace("logger.error(", "console.error(")
                .replace(Regex("""new\s+java\.\w+[\s\S]*?\.close\(\);"""), "null; // NOTE: lecture de fichier Java non prise en charge")
        }

        /** NL_PASSWORD, else the NeoLoad variable the recording used (project data, read at run time), never a literal. */
        fun password(recorded: String): String =
            if (VAR.matches(recorded.trim())) "process.env.NL_PASSWORD ?? ${tpl(recorded.trim())}" else "process.env.NL_PASSWORD ?? ''"

        fun fills(r: Request, fields: List<Pair<String, String>>) {
            b.line("// ⚠ à confirmer : champs déduits du corps de ${r.method} ${pathOf(r.url)}")
            for ((k, v) in fields) {
                if (PASSWORD_KEY.containsMatchIn(k)) b.line("await nlFill(page, ${str(k)}, ${password(v)});  // mot de passe jamais copié")
                else b.line("await nlFill(page, ${str(k)}, ${tpl(v)});")
            }
            b.line("await nlSubmitActive(page);")
            stats.actions += fields.size + 1
            stats.toConfirm++
            markActed()
        }

        fun postedFields(r: Request): List<Pair<String, String>> {
            // form request: NeoLoad keeps the fields decoded, nothing to split or decode
            if (r.formParams.isNotEmpty()) return r.formParams.map { it.name to it.value }
            val body = r.body?.trim() ?: return emptyList()
            if (body.startsWith("{")) {
                return runCatching {
                    val out = mutableListOf<Pair<String, String>>()
                    fun leaves(key: String, n: com.fasterxml.jackson.databind.JsonNode, depth: Int) {
                        when {
                            n.isValueNode -> if (key.isNotEmpty()) out += key to n.asText()
                            n.isObject && depth < 3 -> n.fields().forEach { leaves(it.key, it.value, depth + 1) }
                        }
                    }
                    leaves("", com.fasterxml.jackson.databind.ObjectMapper().readTree(body), 0)
                    out
                }.getOrDefault(emptyList())
            }
            if (!body.contains('=') || body.contains('\n')) return emptyList()
            return body.split('&').mapNotNull { p ->
                val i = p.indexOf('=')
                if (i <= 0) null else decode(p.substring(0, i)) to decode(p.substring(i + 1))
            }
        }

        fun decode(s: String) = runCatching { URLDecoder.decode(s.replace("\${", "\u0000"), "UTF-8").replace("\u0000", "\${") }.getOrDefault(s)

        fun absolute(r: Request): String? {
            if (r.url.startsWith("http")) return r.url
            val server = servers.getServer(r) ?: return null
            return server.toBaseUrl() + (if (r.url.startsWith("/")) r.url else "/" + r.url)
        }

        fun readDoc(r: Request): Doc? {
            val base = recordedBase ?: return null
            val file = r.recordedResponseFile?.let { base.resolve(it) } ?: return null
            if (!Files.isRegularFile(file) || Files.size(file) > 5_000_000) return null
            val text = runCatching { String(Files.readAllBytes(file), StandardCharsets.UTF_8) }.getOrNull() ?: return null
            if (!text.trimStart().startsWith("<") && !recordedType(r).contains("html")) return null
            val url = absolute(r) ?: return null
            return runCatching { Doc(url, Jsoup.parse(text, url)) }.getOrNull()
        }

        /** href (as written in the page) of a link of [doc] pointing to [target] (same path and query). */
        fun findLink(doc: Doc, target: String): String? {
            val want = norm(target) ?: return null
            for (a in doc.html.select("a[href]")) {
                val abs = a.absUrl("href")
                if (abs.isNotEmpty() && norm(abs) == want) return a.attr("href")
            }
            return null
        }

        fun norm(url: String): String? = runCatching {
            val u = URI(url.replace(" ", "%20").substringBefore('#'))
            (u.rawPath ?: "/").ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
        }.getOrNull()

        /** Form of the recorded page that matches the POST: same action path, most posted fields. */
        fun findForm(doc: Doc, r: Request, names: List<String>): Pair<String, Element>? {
            val target = absolute(r)?.let { norm(it)?.substringBefore('?') } ?: pathOf(r.url)
            val forms = doc.html.select("form")
            var best: Pair<String, Element>? = null
            var bestScore = 0
            forms.forEachIndexed { i, f ->
                val action = f.absUrl("action").ifEmpty { doc.url }
                val samePath = norm(action)?.substringBefore('?') == target
                val overlap = names.count { n -> f.selectFirst("[name=\"${n.replace("\"", "\\\"")}\"]") != null }
                val score = (if (samePath) 100 else 0) + overlap
                if ((samePath || overlap > 0) && score > bestScore) {
                    bestScore = score
                    val locator = when {
                        f.id().isNotEmpty() -> "form#${f.id()}"
                        f.attr("action").isNotEmpty() -> "form[action=\"${f.attr("action").replace("\"", "\\\"")}\"]"
                        f.attr("name").isNotEmpty() -> "form[name=\"${f.attr("name")}\"]"
                        else -> "form >> nth=$i"
                    }
                    best = locator to f
                }
            }
            return best
        }
    }
}

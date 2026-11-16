package com.neotys.k6.gherkin

import com.neotys.k6.generator.K6ScriptBuilder
import com.neotys.k6.generator.SourceMapExtractor
import com.neotys.k6.generator.SourceMapMarkers
import com.neotys.k6.generator.SourceNode
import com.neotys.k6.model.*
import com.neotys.k6.playwright.Doc
import com.neotys.k6.playwright.Kind
import com.neotys.k6.playwright.PlaywrightGenerator
import com.neotys.k6.playwright.PlaywrightGenerator.Companion.businessName
import com.neotys.k6.playwright.PlaywrightGenerator.Companion.deduceAction
import com.neotys.k6.playwright.PlaywrightGenerator.Companion.pathOf
import com.neotys.k6.playwright.RecordingAnalyzer
import com.neotys.k6.transform.SanitizeName
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Writes a Gherkin feature (`# language: fr`, Cucumber syntax) that describes a NeoLoad web User Path as the user
 * lived it: pages opened, links clicked, forms filled, data loaded by the application, checks. It is a readable
 * specification, not an executable test: it has no step definitions.
 *
 * The user actions come from the same reading of the recording as the Playwright browser script
 * ([RecordingAnalyzer]): pages (`sec-fetch-dest: document`), links and forms found in the recorded pages, fields the
 * user typed, API calls the application makes; when a transaction has a business name and no visible action, the
 * action is deduced from the name and marked « ⚠ à confirmer ». File and list variables become a `Plan du scénario`
 * with an `Exemples` table (first rows of the CSV, password columns masked). Passwords are never written.
 */
class GherkinGenerator {

    data class Options(
        val sourceMap: Boolean = true,
        /** Project directory (where `recorded-responses/` and `variables/` live). */
        val projectDir: Path? = null,
        /** Rows of the Exemples table taken from each data file (0 = header only). */
        val exampleRows: Int = 3,
    )

    data class Stats(
        var requests: Int = 0,
        var pages: Int = 0,
        var steps: Int = 0,
        var toConfirm: Int = 0,
        var apiCalls: Int = 0,
        var skipped: Int = 0,
        var nonWeb: Int = 0,
    )

    data class Result(
        val fileName: String,
        val content: String,
        val sourceMap: List<SourceNode>,
        val warnings: List<String>,
        val stats: Stats,
    )

    fun generate(userPath: UserPath, project: NeoLoadProject, options: Options): Result {
        val g = Gen(userPath, project, options)
        val raw = g.build()
        val ex = SourceMapExtractor.extract(raw)
        return Result(fileName(userPath.name), ex.content, ex.nodes, g.warnings, g.stats)
    }

    companion object {
        /** `cdt01-connexion.feature`. */
        @JvmStatic
        fun fileName(userPath: String): String = SanitizeName.toFileName(userPath) + ".feature"

        /** Gherkin keywords of the French dialect (Cucumber `fr`). */
        const val GIVEN = "Étant donné que"
        const val GIVEN_AND = "Et que"
        const val WHEN = "Quand"
        const val THEN = "Alors"
        const val AND = "Et"

        private val PASSWORD_KEY = PlaywrightGenerator.PASSWORD_KEY
        private val VAR = PlaywrightGenerator.VAR

        /** Monitoring calls made by the page itself (Sentry, analytics…): not part of what the user does. */
        internal val TELEMETRY = Regex("(?i)sentry|/envelope/?(\\?|$)|google-analytics\\.com|googletagmanager|/gtm\\.js|datadoghq|hotjar|matomo|piwik|segment\\.io|/beacon(\\?|/|$)")

        /** `"text"` in a step: quotes and line breaks neutralised. */
        internal fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", " ").replace("\n", " ").trim() + "\""
        internal fun guillemets(s: String) = "« " + s.replace("\r", " ").replace("\n", " ").trim() + " »"
    }

    private enum class Phase { ACTION, CHECK }

    private inner class Gen(val up: UserPath, val project: NeoLoadProject, val o: Options) {
        val b = K6ScriptBuilder()
        val warnings = mutableListOf<String>()
        val stats = Stats()
        val recordedBase: Path? = o.projectDir?.let { if (it.toString().endsWith(".nlp")) it.parent else it }
        val rec = RecordingAnalyzer(up, project, recordedBase)
        var lastDoc: Doc? = null
        var pageOpened = false
        /** The previous page request answered a redirect (3xx): the next page is its target, not something the user did. */
        var prevRedirect = false
        /** Requests whose typed fields were already written by a deduced action (not written twice). */
        val filled: MutableSet<Request> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
        /** Placeholders `<x>` of the Exemples table, in order of first use: NeoLoad variable → column. */
        val placeholders = linkedMapOf<String, String>()
        /** API calls and application pages seen since the last user action, reported as one `Alors` step. */
        val pending = ArrayDeque<MutableList<String>>()
        /** First keyword of the current block (Contexte: Étant donné que / Et que ; Scénario: Quand / Alors / Et). */
        var background = false
        var phase: Phase? = null
        var first = true

        fun mark(kind: String, name: String, detail: String? = null) { if (o.sourceMap) b.line(SourceMapMarkers.begin(kind, name, detail)) }
        fun end() { if (o.sourceMap) b.line(SourceMapMarkers.end()) }

        fun build(): String {
            val body = K6ScriptBuilder()
            val saved = b
            // body first: it collects the placeholders of the Exemples table and the warnings
            renderBody()
            val head = K6ScriptBuilder()
            head.line("# language: fr")
            head.line("# Généré depuis le parcours NeoLoad « ${up.name} » (projet ${project.name}) : spécification lisible du")
            head.line("# parcours tel que l'utilisateur l'a joué. Les étapes « ⚠ à confirmer » sont déduites du nom des transactions.")
            head.line("@neoload @${SanitizeName.toFileName(up.name)}")
            head.line("Fonctionnalité: ${title(up.name)}")
            up.description?.takeIf { it.isNotBlank() }?.lines()?.forEach { head.line("  $it") }
            head.line("  En tant qu'utilisateur de ${mainHost()}")
            head.line("  Je veux ${verb(up.name)}")
            head.line("  Afin de reproduire le parcours enregistré dans NeoLoad")
            body.append(head)
            body.append(saved)
            return body.build()
        }

        fun renderBody() {
            b.emptyLine()
            up.init?.takeIf { it.steps.isNotEmpty() }?.let {
                mark("init", "Init")
                b.line("  Contexte: Init")
                background = true; phase = null; first = true
                pending.addLast(mutableListOf())
                steps(it.steps, "    ")
                flush("    ")
                pending.removeLast()
                background = false
                end()
                b.emptyLine()
            }
            mark("actions", "Actions")
            // the title is written once the body said whether the scenario is an outline (file variables used)
            val titleLine = b.lineCount()
            b.line("")
            phase = null; first = true
            pending.addLast(mutableListOf())
            steps(up.actions.steps, "    ")
            flush("    ")
            pending.removeLast()
            up.end?.takeIf { it.steps.isNotEmpty() }?.let {
                b.line("    # ── End")
                mark("end", "End")
                pending.addLast(mutableListOf())
                steps(it.steps, "    ")
                flush("    ")
                pending.removeLast()
                end()
            }
            if (placeholders.isNotEmpty()) {
                b.replaceLine(titleLine, "  Plan du scénario: ${title(up.name)}")
                b.emptyLine()
                examples()
            } else {
                b.replaceLine(titleLine, "  Scénario: ${title(up.name)}")
            }
            end()
        }

        // ------------------------------------------------------------------ steps

        fun steps(steps: List<Step>, indent: String) { for (s in steps) step(s, indent) }

        fun step(s: Step, indent: String) {
            when (s) {
                is RequestStep -> request(s.request, indent)
                is TransactionStep -> transaction(s.transaction, indent)
                is DelayStep, is ThinkTimeStep -> {}
                is LoopStep -> {
                    mark("loop", s.loop.name ?: "Loop", "x ${s.loop.count}")
                    b.line("$indent# répété ${s.loop.count} fois${s.loop.name?.let { " : $it" } ?: ""}")
                    steps(s.loop.steps, indent)
                    end()
                }
                is WhileStep -> {
                    mark("while", s.whileLoop.name ?: "While")
                    b.line("$indent# tant que ${conditionText(s.whileLoop.conditions)}")
                    steps(s.whileLoop.steps, indent)
                    end()
                }
                is IfStep -> {
                    mark("if", s.ifThenElse.name ?: "If")
                    b.line("$indent# si ${conditionText(s.ifThenElse.conditions)}")
                    steps(s.ifThenElse.then.steps, indent)
                    s.ifThenElse.elseContainer?.takeIf { it.steps.isNotEmpty() }?.let { b.line("$indent# sinon"); steps(it.steps, indent) }
                    end()
                }
                is SwitchStep -> {
                    mark("switch", s.switch.name ?: "Switch")
                    b.line("$indent# selon ${human(s.switch.value)}")
                    for (c in s.switch.cases) { b.line("$indent# cas ${human(c.value)}"); steps(c.steps, indent) }
                    s.switch.defaultCase?.takeIf { it.steps.isNotEmpty() }?.let { b.line("$indent# autres cas"); steps(it.steps, indent) }
                    end()
                }
                is TryStep -> {
                    mark("try", s.name ?: "try")
                    steps(s.steps, indent)
                    if (s.catchSteps.isNotEmpty()) { b.line("$indent# en cas d'erreur :"); steps(s.catchSteps, indent) }
                    end()
                }
                is JavaScriptStep -> {
                    mark("javascript", s.name ?: "JavaScript")
                    b.line("$indent# script NeoLoad « ${s.name ?: "JavaScript"} » (calcul interne, pas une action de l'utilisateur)")
                    end()
                }
                is SapStep -> nonWeb("sap", s.name, "action SAP GUI (hors périmètre web)", indent)
                is KafkaSendStep -> nonWeb("kafka", s.name, "message Kafka envoyé par le test", indent)
                is SqlConnectionStep -> nonWeb("sql-connection", s.name, "connexion SQL du test", indent)
                is SqlStatementStep -> nonWeb("sql", s.name, "requête SQL du test", indent)
                is SqlDisconnectionStep -> nonWeb("sql-disconnection", s.name, "déconnexion SQL du test", indent)
                is CustomActionStep -> nonWeb("custom", s.name ?: s.type,
                    if (com.neotys.k6.generator.WebSocketGenerator.isWebSocket(s)) "WebSocket ouvert par la page" else "action « ${s.type} » non web", indent)
            }
        }

        fun nonWeb(kind: String, name: String, what: String, indent: String) {
            mark(kind, name)
            b.line("$indent# $name : $what")
            stats.nonWeb++
            end()
        }

        fun transaction(t: Transaction, indent: String) {
            val name = t.name.trim()
            mark("transaction", t.name)
            // a NeoLoad page ("/login") is a technical grouping: no heading, and what it loads is reported with the
            // enclosing business transaction (one « s'affiche » per page, one « charge ses données » per action)
            val page = name.startsWith("/") || name.contains("://")
            if (!page) {
                b.line("$indent# ── $name")
                pending.addLast(mutableListOf())
            }
            frames.addLast(Frame(t, !page && frames.none { it.business }))
            steps(t.steps, indent)
            if (!page) {
                flush(indent)
                pending.removeLast()
            }
            frames.removeLast()
            end()
        }

        // ------------------------------------------------------------------ keywords

        fun emit(kind: Phase, text: String, indent: String, confirm: Boolean = false) {
            val kw = when {
                background -> if (first) GIVEN else GIVEN_AND
                first -> if (kind == Phase.CHECK) THEN else WHEN
                kind == phase -> AND
                kind == Phase.CHECK -> THEN
                else -> WHEN
            }
            first = false; phase = kind
            b.line("$indent$kw $text" + (if (confirm) "   # ⚠ à confirmer" else ""))
            stats.steps++
            if (confirm) stats.toConfirm++
        }

        /** Business transaction ("05_Filtrer…", not a page "/login"): the user action it stands for is deduced once. */
        inner class Frame(val t: Transaction, val business: Boolean) { var acted = false; var deduced = false }
        val frames = ArrayDeque<Frame>()
        fun businessFrame() = frames.firstOrNull { it.business }
        fun markActed() { businessFrame()?.acted = true }

        /**
         * Writes the user action a business transaction stands for, once, when nothing visible (link, form) was found:
         * deduced from its name, or from the fields of the first request the user typed in; [reachedUrl] is the page
         * the user got to without a link, when that is what triggered the call.
         */
        fun ensureAction(indent: String, reachedUrl: String? = null) {
            val f = businessFrame() ?: return
            if (f.acted || f.deduced) return
            f.deduced = true
            flush(indent)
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
            walk(f.t.steps)
            val action = deduceAction(f.t.name)
            val post = requests.firstOrNull { it.method != HttpMethod.GET && rec.userFields(it).isNotEmpty() }
            when (if (action == null && post != null) "fill" else action?.first) {
                "click" -> {
                    emit(Phase.ACTION, "je clique sur ${guillemets(action!!.second)}", indent, confirm = true)
                    warnings += "⚠ ${f.t.name} : clic sur « ${action.second} » déduit du nom de la transaction, à confirmer"
                }
                "fill" -> {
                    val fields = post?.let { rec.userFields(it) }.orEmpty()
                    if (fields.isEmpty()) {
                        emit(Phase.ACTION, doing(f.t.name, null), indent, confirm = true)
                        warnings += "⚠ ${f.t.name} : saisie à compléter (aucun champ dans les requêtes enregistrées)"
                    } else {
                        fills(fields, null, indent, "déduits du corps de ${post!!.method} ${pathOf(post.url)}")
                        filled += post
                        warnings += "⚠ ${f.t.name} : ${fields.size} champ(s) déduit(s) du corps de ${post.method} ${pathOf(post.url)}, à confirmer"
                    }
                }
                else -> {
                    emit(Phase.ACTION, doing(f.t.name, reachedUrl), indent, confirm = true)
                    warnings += if (reachedUrl != null) "⚠ ${f.t.name} : la page $reachedUrl est atteinte sans lien dans la page enregistrée (menu, script, adresse saisie ?), à confirmer"
                        else "⚠ ${f.t.name} : action de l'utilisateur déduite du nom de la transaction, à compléter"
                }
            }
            f.acted = true
        }

        // ------------------------------------------------------------------ requests

        fun request(r: Request, indent: String) {
            stats.requests++
            val raw = if (TELEMETRY.containsMatchIn(rec.absolute(r) ?: r.url)) Kind.STATIC else rec.classify(r)
            val kind = when {
                raw == Kind.API && !pageOpened && rec.looksLikePage(r) -> Kind.DOCUMENT
                // a followed redirect that lands on a page: the user sees that page open
                raw == Kind.AUTOMATIC && r.followsRedirect && documentLike(r) -> Kind.DOCUMENT
                else -> raw
            }
            if (kind == Kind.STATIC || kind == Kind.AUTOMATIC) {
                stats.skipped++
                if (r.assertions.isEmpty()) return // nothing the user sees: no step, no node
                mark("request", r.name ?: r.url, "${r.method} ${r.url}")
                assertions(r, indent)
                end()
                return
            }
            mark("request", r.name ?: r.url, "${r.method} ${r.url}")
            when (kind) {
                Kind.API -> {
                    val credentials = if (r.method == HttpMethod.GET || r in filled) emptyList()
                        else rec.userFields(r).filter { (k, _) -> PlaywrightGenerator.LOGIN_KEY.matches(k) || PASSWORD_KEY.containsMatchIn(k) }
                    if (credentials.isNotEmpty()) {
                        flush(indent)
                        fills(credentials, null, indent, "écran de connexion, déduits de ${r.method} ${pathOf(r.url)}")
                        filled += r
                        warnings += "⚠ ${r.method} ${pathOf(r.url)} : écran de connexion, ${credentials.size} champ(s) déduit(s) du corps envoyé, à confirmer"
                    } else ensureAction(indent)
                    stats.apiCalls++
                    b.line("$indent# ${r.method} ${pathOf(r.url)} : appel API de l'application")
                    pending.lastOrNull()?.add("${r.method} ${human(pathOf(r.url))}")
                }
                Kind.DOCUMENT -> document(r, indent)
                else -> {}
            }
            assertions(r, indent)
            end()
        }

        fun documentLike(r: Request) = rec.header(r, "sec-fetch-dest") == "document" || rec.header(r, "sec-fetch-mode") == "navigate" ||
            rec.recordedType(r).contains("text/html")

        fun document(r: Request, indent: String) {
            stats.pages++
            val prev = lastDoc
            val doc = rec.readDoc(r)
            // a redirect answer is never seen: the user sees the page it leads to
            val redirect = (r.recordedStatus ?: 0) in 300..399
            val tail = if (redirect) " : redirection (${r.recordedStatus})" else ""
            val automatic = r.followsRedirect || prevRedirect
            val title = doc?.html?.title()?.trim()?.takeIf { it.isNotEmpty() }
            val shown = if (title == null && pathOf(r.url) == "/") "la page d'accueil" else "la page ${guillemets(human(title ?: pathOf(r.url)))}"
            // where the user got to, when it is a page one can name (not a redirect, no correlated value, no long query)
            val reached = rec.absolute(r)?.let { human(it) }?.takeIf { !redirect && !it.contains('<') && it.length <= 120 }
            if (r.method == HttpMethod.GET) {
                val target = rec.absolute(r)
                val link = if (!automatic && prev != null && target != null) rec.findLinkElement(prev, target) else null
                when {
                    !pageOpened && !r.followsRedirect -> {
                        flush(indent)
                        emit(Phase.ACTION, "j'ouvre la page ${q(human(rec.absolute(r) ?: r.url))}", indent)
                        markActed()
                    }
                    link != null -> {
                        flush(indent)
                        val text = link.text().trim().ifEmpty { link.attr("title").trim() }.ifEmpty { link.attr("href") }
                        emit(Phase.ACTION, "je clique sur le lien ${guillemets(text)}", indent)
                        markActed()
                    }
                    // no link in the recorded page (menu drawn by a script, SSO, address typed): the transaction says what the user did
                    !automatic -> ensureAction(indent, reached)
                }
                if (!redirect) pending.lastOrNull()?.add(shown)
                b.line("$indent# ${r.method} ${pathOf(r.url)}$tail")
            } else {
                formSubmit(r, prev, indent, tail)
                if (!redirect && doc != null) pending.lastOrNull()?.add(shown)
            }
            pageOpened = true
            if (doc != null && !redirect) lastDoc = doc
            prevRedirect = redirect
        }

        fun formSubmit(r: Request, prev: Doc?, indent: String, tail: String) {
            val fields = rec.postedFields(r)
            if (fields.any { (k, _) -> PlaywrightGenerator.AUTO_POST_KEY.matches(k) }) {
                // SAML / OpenID form posted by the page itself: nothing the user does
                b.line("$indent# ${r.method} ${pathOf(r.url)} : formulaire envoyé automatiquement par la page (authentification)$tail")
                stats.skipped++
                return
            }
            val form = prev?.let { rec.findForm(it, r, fields.map { f -> f.first }) }
            if (form == null) {
                val f = businessFrame()
                val userFields = rec.userFields(r)
                when {
                    f != null && !f.acted -> ensureAction(indent)
                    userFields.isNotEmpty() -> {
                        flush(indent)
                        fills(userFields, null, indent, "formulaire absent de la page enregistrée, déduits de ${r.method} ${pathOf(r.url)}")
                        warnings += "⚠ ${r.method} ${pathOf(r.url)} : formulaire absent de la page enregistrée, champs déduits du corps envoyé"
                    }
                    else -> {
                        flush(indent)
                        emit(Phase.ACTION, "j'envoie le formulaire ${guillemets(pathOf(r.url))}", indent, confirm = true)
                        warnings += "⚠ ${r.method} ${pathOf(r.url)} : formulaire introuvable dans la page enregistrée précédente"
                    }
                }
                b.line("$indent# ${r.method} ${pathOf(r.url)}$tail")
                return
            }
            flush(indent)
            markActed()
            val (_, el) = form
            var typed = 0
            for ((k, v) in fields) {
                val input = el.selectFirst("[name=\"${k.replace("\"", "\\\"")}\"]")
                val type = input?.attr("type")?.lowercase().orEmpty()
                val label = guillemets(rec.fieldLabel(el, k))
                when {
                    input == null || type == "hidden" || type == "submit" || type == "button" -> continue
                    type == "password" || PASSWORD_KEY.containsMatchIn(k) -> emit(Phase.ACTION, "je saisis mon mot de passe dans $label", indent)
                    input.tagName() == "select" -> emit(Phase.ACTION, "je choisis ${value(v)} dans $label", indent)
                    type == "checkbox" -> emit(Phase.ACTION, "je coche $label", indent)
                    type == "radio" -> emit(Phase.ACTION, "je sélectionne $label", indent)
                    else -> emit(Phase.ACTION, "je saisis ${value(v)} dans $label", indent)
                }
                typed++
            }
            val submit = rec.submitLabel(el)
            emit(Phase.ACTION, if (submit != null) "je clique sur ${guillemets(submit)}" else "je valide le formulaire", indent)
            b.line("$indent# ${r.method} ${pathOf(r.url)}$tail")
        }

        /** Fields typed by the user, deduced from a posted body (no recorded form): one step each, to confirm. */
        fun fills(fields: List<Pair<String, String>>, form: org.jsoup.nodes.Element?, indent: String, why: String) {
            b.line("$indent# ⚠ à confirmer : champs $why")
            for ((k, v) in fields) {
                val label = guillemets(form?.let { rec.fieldLabel(it, k) } ?: k)
                if (PASSWORD_KEY.containsMatchIn(k)) emit(Phase.ACTION, "je saisis mon mot de passe dans $label", indent, confirm = true)
                else emit(Phase.ACTION, "je saisis ${value(v)} dans $label", indent, confirm = true)
            }
            emit(Phase.ACTION, "je valide", indent, confirm = true)
            markActed()
        }

        /** The API calls and application pages gathered since the last action: one `Alors` step. */
        fun flush(indent: String) {
            val list = pending.lastOrNull() ?: return
            if (list.isEmpty()) return
            val pages = list.filter { it.startsWith("la page ") }
            val calls = list.filter { !it.startsWith("la page ") }
            for (p in pages.distinct()) emit(Phase.CHECK, "$p s'affiche", indent)
            if (calls.isNotEmpty()) {
                val shown = calls.distinct()
                val text = if (shown.size <= 3) shown.joinToString(", ") else shown.take(3).joinToString(", ") + " et ${shown.size - 3} autre(s)"
                emit(Phase.CHECK, "l'application charge ses données ($text)", indent)
            }
            list.clear()
        }

        fun assertions(r: Request, indent: String) {
            for (a in r.assertions) {
                val text = when {
                    a.contains != null -> (if (a.not) "la page ne contient pas " else "la page contient ") + value(a.contains)
                    a.regexp != null -> (if (a.not) "la page ne correspond pas à " else "la page correspond à ") + q(a.regexp)
                    a.statusCode != null -> "la réponse a le statut ${a.statusCode}"
                    a.jsonpath != null -> "la réponse contient ${q(a.jsonpath)}"
                    a.xpath != null -> "la page contient ${q(a.xpath)}"
                    a.headerName != null -> "la réponse a l'en-tête ${q(a.headerName)}" + (a.headerValue?.let { " = ${q(it)}" } ?: "")
                    else -> continue
                }
                flush(indent)
                emit(Phase.CHECK, text + (a.name?.let { "   # $it" } ?: ""), indent)
            }
        }

        // ------------------------------------------------------------------ values and variables

        /** A value typed or checked: NeoLoad variables become `<placeholders>` (file columns feed the Exemples table). */
        fun value(v: String): String = q(human(v))

        fun human(s: String): String = VAR.replace(s) { m -> placeholder(m.groupValues[1]) }

        fun placeholder(ref: String): String {
            val base = ref.substringBefore('.')
            val variable = project.variables.firstOrNull { it.name == base }
            return when (variable) {
                is ConstantVariable -> if (PASSWORD_KEY.containsMatchIn(base)) "<${col(ref)}>" else variable.value
                is FileVariable, is ListVariable -> { placeholders.putIfAbsent(ref, col(ref)); "<${col(ref)}>" }
                else -> "<${col(ref)}>"
            }
        }

        fun col(ref: String) = ref.replace(Regex("[^A-Za-z0-9_.-]"), "_")

        /** `Exemples:` table: one column per file/list column used, rows read from the data files (passwords masked). */
        fun examples() {
            val columns = placeholders.entries.toList()
            val rows = mutableListOf<List<String>>()
            val byVariable = columns.groupBy { it.key.substringBefore('.') }
            val maxRows = o.exampleRows.coerceAtLeast(0)
            for (i in 0 until maxRows) {
                val row = columns.map { (ref, _) ->
                    val variable = project.variables.firstOrNull { it.name == ref.substringBefore('.') }
                    val column = ref.substringAfter('.', "")
                    val raw = rowValue(variable, column, i) ?: return@map null
                    if (PASSWORD_KEY.containsMatchIn(column) || PASSWORD_KEY.containsMatchIn(ref.substringBefore('.'))) "********" else raw
                }
                if (row.all { it == null }) break
                rows += row.map { it ?: "" }
            }
            if (rows.isEmpty()) rows += columns.map { "" }
            val widths = columns.indices.map { c -> maxOf(columns[c].value.length, rows.maxOf { it[c].length }) }
            fun line(cells: List<String>) = "      | " + cells.mapIndexed { c, v -> v.padEnd(widths[c]) }.joinToString(" | ") + " |"
            b.line("    Exemples: " + byVariable.keys.joinToString(", ") { "données « $it »" })
            b.line(line(columns.map { it.value }))
            for (r in rows) b.line(line(r))
        }

        private val fileRows = mutableMapOf<String, List<List<String>>?>()

        /** Row [i] of the data of a file/list variable, column [column] (or the first column when empty). */
        fun rowValue(variable: Variable?, column: String, i: Int): String? {
            val (names, rows) = when (variable) {
                is ListVariable -> variable.columnNames to variable.rows
                is FileVariable -> variable.columnNames to (fileRows.getOrPut(variable.name) { readCsv(variable) } ?: return null)
                else -> return null
            }
            val row = rows.getOrNull(i) ?: return null
            val idx = if (column.isEmpty()) 0 else names.indexOf(column).takeIf { it >= 0 } ?: return null
            return row.getOrNull(idx)?.trim()
        }

        fun readCsv(v: FileVariable): List<List<String>>? {
            val base = recordedBase ?: return null
            val file = base.resolve(v.path)
            if (!Files.isRegularFile(file) || Files.size(file) > 2_000_000) return null
            val lines = runCatching { Files.readAllLines(file, StandardCharsets.UTF_8) }.getOrNull() ?: return null
            val data = lines.map { it.removePrefix("﻿") }.filter { it.isNotBlank() }
                .drop(if (v.isFirstLineHeader) 1 else 0).drop((v.startFromLine - 1).coerceAtLeast(0))
            return data.take(o.exampleRows.coerceAtLeast(1)).map { it.split(v.delimiter.ifEmpty { "," }) }
        }

        // ------------------------------------------------------------------ wording

        fun title(name: String) = businessName(name).ifEmpty { name }

        /** « Je veux … » of the feature: what the path's name says, in the infinitive. */
        fun verb(name: String): String {
            val n = businessName(name)
            val action = deduceAction(n)
            return when {
                action?.first == "click" -> "cliquer sur « ${action.second} »"
                action?.first == "fill" -> "saisir ${action.second.ifEmpty { "les informations demandées" }}"
                Regex("(?i)d[ée]connexion|d[ée]connecter|logout").containsMatchIn(n) -> "me déconnecter"
                Regex("(?i)connexion|login|authentifi|connecter").containsMatchIn(n) -> "me connecter à l'application"
                else -> "réaliser « $n »"
            }
        }

        /** The user action a transaction stands for, first person, when its name does not say it precisely. */
        fun doing(name: String, reachedUrl: String?): String {
            val n = businessName(name)
            val action = deduceAction(n)
            return when (action?.first) {
                "click" -> "je clique sur « ${action.second} »"
                "fill" -> "je saisis ${action.second.ifEmpty { "les informations demandées" }}"
                else -> if (reachedUrl != null) "j'accède à la page ${q(reachedUrl)}" else "je réalise l'étape « $n »"
            }
        }

        /** The application's host: the one that serves the pages the user sees (then the most called one). */
        fun mainHost(): String {
            val weight = linkedMapOf<String, Int>()
            for (s in up.allSteps()) if (s is RequestStep) {
                val host = rec.server(s.request)?.host ?: continue
                val w = if (rec.classify(s.request) == Kind.DOCUMENT && !TELEMETRY.containsMatchIn(host)) 1000 else 1
                weight[host] = (weight[host] ?: 0) + w
            }
            return weight.maxByOrNull { it.value }?.key ?: "l'application"
        }

        fun conditionText(list: List<Condition>) = list.joinToString(" / ") { c ->
            "${human(c.operand1)} ${c.operator.name.lowercase().replace('_', ' ')} ${c.operand2?.let { human(it) } ?: ""}".trim()
        }
    }
}

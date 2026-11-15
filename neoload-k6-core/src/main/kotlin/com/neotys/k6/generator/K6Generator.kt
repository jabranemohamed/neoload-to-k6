package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.ServerResolver
import com.neotys.k6.transform.SanitizeName
import com.neotys.k6.transform.VariableInliner
import java.util.ServiceLoader

/**
 * Main K6 script generator. Orchestrates sub-generators to produce
 * complete K6 scripts from NeoLoad User Paths.
 */
class K6Generator {

    private val protocolGenerators: List<ProtocolGenerator> = ServiceLoader
        .load(ProtocolGenerator::class.java)
        .toList()

    /**
     * Generates a K6 script for a single User Path.
     *
     * @param embedScenario if true, embeds `export const options` in the script.
     *                      if false, scenario options are in a separate file.
     * @param sourceMap     if true, every NeoLoad element is mapped to its K6 lines
     *                      (see [GeneratedScript.sourceMap]); the script itself is unchanged.
     */
    fun generate(
        userPath: UserPath,
        project: NeoLoadProject,
        scenario: Scenario? = null,
        embedScenario: Boolean = true,
        sourceMap: Boolean = false,
        /**
         * Validation mode (Check User Path K6): every request is tagged with its recorded status and
         * traced (request, response, extracted variables) on the console; see [RequestGenerator].
         */
        validationTags: Boolean = false,
        ignoreExtensions: Set<String> = emptySet(),
    ): GeneratedScript {
        val imports = ImportCollector()
        val serverResolver = ServerResolver(project.servers)
        val extractorNames = VariableInliner.collectExtractorNames(userPath)
        val sqlResultNames = VariableInliner.collectSqlResultNames(userPath)

        // Collect all variable names actually referenced in this User Path
        val referencedVarNames = collectReferencedVariables(userPath)

        // Filter project variables to only those used by this User Path
        val relevantVariables = project.variables.filter { variable ->
            variable.name in referencedVarNames
        }

        val variableInliner = VariableInliner(relevantVariables, extractorNames, sqlResultNames)

        val context = GeneratorContext(
            imports = imports,
            variableInliner = variableInliner,
            serverResolver = serverResolver,
            sourceMap = sourceMap,
            definedElsewhere = definedElsewhere(project),
            trackLastResponse = validationTags || hasRedirectRequests(userPath),
            validationTags = validationTags,
            ignoreExtensions = ignoreExtensions.map { it.lowercase().let { e -> if (e.startsWith(".")) e else ".$e" } }.toSet(),
            sapPasswordRef = SapGenerator.passwordColumnRef(userPath, relevantVariables),
            redirectSources = farRedirectSources(userPath),
        )

        val body = K6ScriptBuilder()

        // Generate server base URL constants (only servers used by this User Path)
        generateServerConstants(userPath, serverResolver, body, context)

        // Generate common headers constant
        generateCommonHeaders(userPath, body, context)

        // Generate variable declarations (only variables used by this User Path)
        VariableGenerator.generateDeclarations(relevantVariables, body, context)

        // Generate Kafka producer declarations (xk6-kafka v2.1.0) if the path publishes to Kafka
        val kafkaSteps = KafkaGenerator.collectKafkaSteps(userPath)
        KafkaGenerator.generateDeclarations(kafkaSteps, body, context)

        // WebSocket channels and messages (k6/websockets)
        val usesWebSocket = WebSocketGenerator.usesWebSocket(userPath)
        if (usesWebSocket) WebSocketGenerator.generateHelpers(body, context)

        // NeoLoad redirect requests (actionType 2) take their URL from the previous response
        if (context.trackLastResponse) generateRedirectHelper(body)
        if (context.trackLastResponse && context.redirectSources.isNotEmpty()) {
            body.line("const __nlRef = {}; // responses followed later by a NeoLoad redirect request, by request uid")
        }
        // Recorded Cookie headers kept for their NeoLoad variables: the cookie jar wins (see RequestGenerator)
        if (hasCookieHeaderWithVariables(userPath)) {
            imports.needHttp()
            generateCookieHelper(body)
        }
        if (context.validationTags) generateTraceHelper(body)

        // Generate SQL connections (xk6-sql) if the path runs SQL statements
        val sqlSteps = SqlGenerator.collectSqlSteps(userPath)
        SqlGenerator.generateDeclarations(sqlSteps, body, context)

        // SAP GUI actions (xk6-sapgui): connection, encrypted values from __ENV, session of the VU
        val sapSteps = SapGenerator.collect(userPath)
        SapGenerator.generateDeclarations(sapSteps, body, context)

        // Generate K6 options (only if embedding scenario in script)
        if (embedScenario) {
            val matchingScenario = scenario ?: project.scenarios.firstOrNull()
            // Filter scenario to only the population(s) linked to this User Path
            val filteredScenario = filterScenarioForUserPath(matchingScenario, userPath, project.populations)
            ScenarioGenerator.generate(filteredScenario, project.slaProfiles, body)
        }

        // NeoLoad Init: played by each virtual user before its first iteration, with the same
        // cookies and variables as the Actions (k6 setup() runs once, in its own cookie jar)
        val hasInit = userPath.init?.steps?.isNotEmpty() == true
        if (hasInit) {
            body.emptyLine()
            beginMarker(body, context, "init", "Init")
            body.comment("NeoLoad Init: once per virtual user, before its first iteration (same cookies and variables as the Actions)")
            body.line("let __nlInit = null;")
            body.openBlock("function nlInit()")
            body.line("let ctx = {};")
            generateSteps(userPath.init!!.steps, body, context)
            body.line("return ctx;")
            body.closeBlock()
            endMarker(body, context)
        }

        // Generate default function from User Path actions
        body.emptyLine()
        beginMarker(body, context, "actions", "Actions")
        body.openBlock("export default function ()")

        // Cookie jar management based on session policy (a new browser for every iteration)
        if (userPath.userSession == UserSession.RESET_ON && (context.trackLastResponse || usesWebSocket || hasHttpRequest(userPath))) {
            imports.needHttp()
            if (hasInit) body.line("if (__nlInit !== null) http.cookieJar().clear(); // Session reset ON (Init cookies kept on the first iteration)")
            else body.line("http.cookieJar().clear(); // Session reset ON")
        }
        if (hasInit) {
            body.line("if (__nlInit === null) __nlInit = nlInit();")
            body.line("let ctx = Object.assign({}, __nlInit);")
        } else {
            body.line("let ctx = {};")
        }

        generateSteps(userPath.actions.steps, body, context)
        if (usesWebSocket) body.line("nlWsCloseAll(); // WebSocket channels: queued messages sent, then closed (end of the iteration)")

        // User Path level assertions
        if (userPath.assertions.isNotEmpty()) {
            body.emptyLine()
            body.comment("User Path level assertions")
            // These apply globally — generate as a warning comment
            for (assertion in userPath.assertions) {
                val desc = assertion.name ?: assertion.contains ?: assertion.jsonpath ?: "unknown"
                body.comment("TODO: Global assertion — $desc (apply to all requests or specific check)")
            }
        }

        body.closeBlock()
        endMarker(body, context)

        // Generate teardown() from User Path end (+ Kafka producer / SQL connection cleanup)
        val endSteps = userPath.end?.steps ?: emptyList()
        val needsTeardown = endSteps.isNotEmpty() || kafkaSteps.isNotEmpty() || context.sqlConnectionMap.isNotEmpty()
        if (needsTeardown) {
            body.emptyLine()
            beginMarker(body, context, "end", "End")
            body.openBlock("export function teardown(data)")
            if (endSteps.isNotEmpty()) {
                body.line("let ctx = {};")
                generateSteps(endSteps, body, context)
                if (usesWebSocket) body.line("nlWsCloseAll();")
            }
            if (kafkaSteps.isNotEmpty()) {
                if (endSteps.isNotEmpty()) body.emptyLine()
                KafkaGenerator.generateTeardownCloses(body, context)
            }
            if (context.sqlConnectionMap.isNotEmpty()) {
                if (endSteps.isNotEmpty() || kafkaSteps.isNotEmpty()) body.emptyLine()
                SqlGenerator.generateTeardownCloses(body, context)
            }
            body.closeBlock()
            endMarker(body, context)
        }

        // Assemble final script: imports + body
        val finalScript = K6ScriptBuilder()
        finalScript.raw(imports.generateImports())
        finalScript.append(body)
        finalScript.emptyLine()

        // Post-generation optimization: extract repeated string literals into constants
        val rawContent = finalScript.build()
        val optimizedContent = ScriptOptimizer.optimize(rawContent)

        // Source map: turn the marker comments into a node tree and strip them from the script
        val extracted = if (sourceMap) SourceMapExtractor.extract(optimizedContent) else null

        return GeneratedScript(
            fileName = "${SanitizeName.toFileName(userPath.name)}.js",
            content = extracted?.content ?: optimizedContent,
            warnings = context.warnings,
            issues = context.issues,
            userPathName = userPath.name,
            needsHelpers = imports.hasHelperImports(),
            needsKafka = kafkaSteps.isNotEmpty(),
            needsSql = !sqlSteps.isEmpty,
            sqlDrivers = sqlSteps.connections.mapNotNull { SqlGenerator.parseJdbcUrl(it.connectionUrl).driver?.id }.distinct(),
            needsSap = sapSteps.isNotEmpty(),
            sourceMap = extracted?.nodes ?: emptyList(),
        )
    }

    /** Variable name → names of the User Paths whose requests/scripts define it (cached per project). */
    private fun definedElsewhere(project: NeoLoadProject): Map<String, List<String>> {
        val cached = definedElsewhereCache[project]
        if (cached != null) return cached
        val map = mutableMapOf<String, MutableList<String>>()
        for (up in project.userPaths) {
            for (name in VariableInliner.collectExtractorNames(up)) map.getOrPut(name) { mutableListOf() }.add(up.name)
        }
        definedElsewhereCache[project] = map
        return map
    }

    private val definedElsewhereCache = java.util.WeakHashMap<NeoLoadProject, Map<String, List<String>>>()

    private fun beginMarker(builder: K6ScriptBuilder, context: GeneratorContext, kind: String, name: String, detail: String? = null) {
        if (context.sourceMap) builder.line(SourceMapMarkers.begin(kind, name, detail))
    }

    private fun endMarker(builder: K6ScriptBuilder, context: GeneratorContext) {
        if (context.sourceMap) builder.line(SourceMapMarkers.end())
    }

    /** Source-map kind, display name (as NeoLoad shows it in its tree) and detail of a step. */
    /** Source-map kind, name and detail of a step (also used by the conversion check). */
    fun describeStep(step: Step): Triple<String, String, String?> = when (step) {
        is RequestStep -> Triple("request", step.request.name ?: step.request.url, "${step.request.method} ${step.request.url}")
        is TransactionStep -> Triple("transaction", step.transaction.name, null)
        is DelayStep -> Triple("delay", step.name ?: "Delay", step.duration)
        is ThinkTimeStep -> Triple("thinktime", step.name ?: "Think time", step.duration)
        is LoopStep -> Triple("loop", step.loop.name ?: "Loop", "x ${step.loop.count}")
        is WhileStep -> Triple("while", step.whileLoop.name ?: "While", null)
        is IfStep -> Triple("if", step.ifThenElse.name ?: "If", null)
        is SwitchStep -> Triple("switch", step.switch.name ?: "Switch", null)
        is JavaScriptStep -> Triple("javascript", step.name ?: "JavaScript", null)
        is KafkaSendStep -> Triple("kafka", step.name, step.topic)
        is SqlConnectionStep -> Triple("sql-connection", step.name, step.connectionName)
        is SqlStatementStep -> Triple("sql", step.name, "${step.type} (${step.connectionName})")
        is SqlDisconnectionStep -> Triple("sql-disconnection", step.name, step.connectionName)
        is CustomActionStep -> Triple("custom", step.name ?: step.type, step.type)
        is TryStep -> Triple("try", step.name ?: "try", null)
        is SapStep -> Triple("sap", step.name, "Sap${step.action}" + (step.objectId?.let { " $it" } ?: ""))
    }

    /**
     * Scans a User Path and collects all variable names that are actually referenced.
     * Looks for ${varName} patterns in URLs, headers, bodies, conditions, and JS scripts.
     */
    fun collectReferencedVariables(userPath: UserPath): Set<String> {
        val refs = mutableSetOf<String>()
        val varPattern = Regex("\\$\\{([^}]+)}")

        fun scanString(s: String?) {
            if (s == null) return
            varPattern.findAll(s).forEach { match ->
                val varRef = match.groupValues[1]
                // Handle "varName.column" → add "varName"
                val baseName = varRef.split(".").first()
                refs.add(baseName)
                refs.add(varRef) // also add the full ref
            }
        }

        fun scanSteps(steps: List<Step>) {
            for (step in steps) {
                when (step) {
                    is RequestStep -> {
                        val req = step.request
                        scanString(req.url)
                        scanString(req.body)
                        req.headers.forEach { scanString(it.value) }
                    }
                    is TransactionStep -> scanSteps(step.transaction.steps)
                    is LoopStep -> scanSteps(step.loop.steps)
                    is WhileStep -> {
                        scanSteps(step.whileLoop.steps)
                        step.whileLoop.conditions.forEach {
                            scanString(it.operand1)
                            scanString(it.operand2)
                        }
                    }
                    is IfStep -> {
                        scanSteps(step.ifThenElse.then.steps)
                        step.ifThenElse.elseContainer?.let { scanSteps(it.steps) }
                        step.ifThenElse.conditions.forEach {
                            scanString(it.operand1)
                            scanString(it.operand2)
                        }
                    }
                    is SwitchStep -> {
                        scanString(step.switch.value)
                        step.switch.cases.forEach { scanSteps(it.steps) }
                        step.switch.defaultCase?.let { scanSteps(it.steps) }
                    }
                    is JavaScriptStep -> scanString(step.script)
                    is DelayStep -> scanString(step.duration)
                    is ThinkTimeStep -> scanString(step.duration)
                    is KafkaSendStep -> {
                        scanString(step.key)
                        scanString(step.value)
                        step.headers.values.forEach { scanString(it) }
                    }
                    is SqlStatementStep -> scanString(step.statement)
                    is SqlConnectionStep -> scanString(step.connectionUrl)
                    is SqlDisconnectionStep -> {}
                    is CustomActionStep -> step.parameters.values.forEach { scanString(it) }
                    is TryStep -> { scanSteps(step.steps); scanSteps(step.catchSteps) }
                    is SapStep -> step.parameters.values.forEach { scanString(it) }
                }
            }
        }

        userPath.init?.let { scanSteps(it.steps) }
        scanSteps(userPath.actions.steps)
        userPath.end?.let { scanSteps(it.steps) }

        return refs
    }

    /**
     * Generates BASE_URL constants for referenced servers
     * and builds a lookup map serverUid → constant name for RequestGenerator.
     */
    private fun hasRedirectRequests(userPath: UserPath): Boolean {
        fun scan(steps: List<Step>): Boolean = steps.any { step ->
            when (step) {
                is RequestStep -> step.request.followsRedirect
                is TransactionStep -> scan(step.transaction.steps)
                is LoopStep -> scan(step.loop.steps)
                is WhileStep -> scan(step.whileLoop.steps)
                is IfStep -> scan(step.ifThenElse.then.steps) ||
                    (step.ifThenElse.elseContainer?.let { scan(it.steps) } ?: false)
                is SwitchStep -> step.switch.cases.any { scan(it.steps) } ||
                    (step.switch.defaultCase?.let { scan(it.steps) } ?: false)
                is TryStep -> scan(step.steps) || scan(step.catchSteps)
                else -> false
            }
        }
        return scan(userPath.init?.steps ?: emptyList()) || scan(userPath.actions.steps) ||
            scan(userPath.end?.steps ?: emptyList())
    }

    private fun hasHttpRequest(userPath: UserPath): Boolean = userPath.allSteps().any { it is RequestStep }

    /**
     * A NeoLoad redirect request names the request it redirects from (`refererUid`). When other requests were
     * recorded in between, "the previous response" is the wrong one: the response of that request is kept.
     */
    private fun farRedirectSources(userPath: UserPath): Set<String> {
        val seen = mutableSetOf<String>()
        val far = mutableSetOf<String>()
        var previous: String? = null
        for (request in userPath.allSteps().filterIsInstance<RequestStep>().map { it.request }) {
            val source = request.redirectOfUid
            if (request.followsRedirect && source != null && source != previous && source in seen) far.add(source)
            request.uid?.let { seen.add(it) }
            previous = request.uid
        }
        return far
    }

    private fun hasCookieHeaderWithVariables(userPath: UserPath): Boolean = userPath.allSteps().any { step ->
        step is RequestStep && step.request.headers.any { it.name.equals("Cookie", ignoreCase = true) && it.value?.contains("\${") == true }
    }

    /**
     * A recorded Cookie header is replayed only when it holds NeoLoad variables. Its other cookies still have
     * the values of the recording: those that the cookie jar already holds for the URL are dropped, otherwise
     * k6 would send both and the server would read the stale one first (OpenID state cookie, JSESSIONID…).
     */
    private fun generateCookieHelper(body: K6ScriptBuilder) {
        body.emptyLine()
        body.comment("NeoLoad Cookie header with variables: its recorded cookies already in the cookie jar for the URL are not sent twice (the jar wins); cookies whose value is a variable are always sent")
        body.line("let __nlUrl; // URL of the request being built, evaluated once")
        body.openBlock("function nlCookie(url, recorded, injected)")
        body.line("let jar = {};")
        body.line("try { jar = http.cookieJar().cookiesForURL(url) || {}; } catch (e) { jar = {}; }")
        body.line("const kept = String(recorded || '').split(/;\\s*/).filter((c) => c && !(c.split('=')[0].trim() in jar));")
        body.line("if (injected) kept.unshift(injected);")
        body.line("return kept.join('; ');")
        body.closeBlock()
    }

    /** Module-level last response + URL resolution of a NeoLoad redirect request (Location header). */
    private fun generateRedirectHelper(body: K6ScriptBuilder) {
        body.emptyLine()
        body.comment("NeoLoad redirect requests: URL = Location header of the previous response")
        body.line("let __nlLast;")
        body.openBlock("function nlRedirectUrl(res, fallback)")
        body.line("const h = (res && res.headers) || {};")
        body.line("const loc = h['Location'] || h['location'];")
        body.line("if (!loc || !res.status || res.status < 300 || res.status >= 400) return fallback;")
        body.line("if (/^https?:\\/\\//i.test(loc)) return loc;")
        body.line("const m = String(res.url || '').match(/^(https?:\\/\\/[^\\/?#]+)([^?#]*)/i);")
        body.line("if (!m) return fallback;")
        body.line("if (loc.startsWith('//')) return m[1].split(':')[0] + ':' + loc;")
        body.line("if (loc.startsWith('/')) return m[1] + loc;")
        body.line("return m[1] + (m[2] || '/').replace(/[^\\/]*$/, '') + loc;")
        body.closeBlock()
    }

    /**
     * Validation trace: one console line per request, `@@NLTRACE@@{json}`, read back by K6Validator
     * (request sent, response, extracted variables). Bodies are cut at __ENV.NL_BODY_LIMIT characters.
     */
    private fun generateTraceHelper(body: K6ScriptBuilder) {
        body.emptyLine()
        body.comment("@nltrace:begin")
        body.comment("Check User Path K6: trace of every request (validation only, never in exported scripts)")
        body.line("const NL_BODY_LIMIT = parseInt(__ENV.NL_BODY_LIMIT || '262144', 10);")
        body.openBlock("function nlTrace(id, res, ctx, vars, skipped, rec)")
        body.line("const cut = (s) => { s = s == null ? '' : String(s); return s.length > NL_BODY_LIMIT ? s.slice(0, NL_BODY_LIMIT) : s; };")
        body.line("const t = { id: id, it: typeof __ITER === 'number' ? __ITER : -1, at: Date.now() };")
        body.line("if (skipped) t.skipped = true;")
        body.line("if (rec) t.rec = rec;")
        body.openBlock("if (res)")
        body.line("const rq = res.request || {};")
        body.line("const size = res.body == null ? 0 : (typeof res.body === 'string' ? res.body.length : res.body.byteLength || 0);")
        body.line("t.req = { method: rq.method, url: rq.url, headers: rq.headers, body: cut(rq.body) };")
        body.line("t.res = { status: res.status, proto: res.proto, url: res.url, headers: res.headers, body: typeof res.body === 'string' ? cut(res.body) : '', size: size,")
        body.line("  duration: res.timings ? res.timings.duration : 0, error: res.error || '', errorCode: res.error_code || 0,")
        body.line("  tm: res.timings ? [res.timings.blocked, res.timings.connecting, res.timings.tls_handshaking, res.timings.sending, res.timings.waiting, res.timings.receiving] : [] };")
        body.closeBlock()
        body.line("t.vars = (vars || []).map((v) => [v[0], v[1], ctx && ctx[v[1]] !== undefined ? String(ctx[v[1]]) : null, v[2]]);")
        body.line("console.log('@@NLTRACE@@' + JSON.stringify(t));")
        body.closeBlock()
        body.comment("@nltrace:end")
    }

    private fun generateServerConstants(
        userPath: UserPath,
        serverResolver: ServerResolver,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
    ) {
        val servers = serverResolver.getReferencedServers(userPath)
        if (servers.isEmpty()) return

        builder.emptyLine()
        builder.comment("=== Server base URLs ===")
        if (servers.size == 1) {
            val server = servers.first()
            builder.line("const BASE_URL = __ENV.BASE_URL || '${server.toBaseUrl()}';")
            context.serverConstantMap[server.name] = "BASE_URL"
        } else {
            for (server in servers) {
                val constName = "BASE_URL_${server.name.uppercase().replace(Regex("[^A-Z0-9]"), "_")}"
                builder.line("const $constName = __ENV.$constName || '${server.toBaseUrl()}';")
                context.serverConstantMap[server.name] = constName
            }
        }
    }

    /**
     * Analyzes all requests in a User Path to find common headers
     * that appear in most requests. These are extracted into a shared object.
     */
    private fun analyzeCommonHeaders(userPath: UserPath): Map<String, String> {
        val headerCounts = mutableMapOf<String, MutableMap<String, Int>>() // name -> value -> count
        var totalRequests = 0

        fun scanSteps(steps: List<Step>) {
            for (step in steps) {
                when (step) {
                    is RequestStep -> {
                        totalRequests++
                        for (h in step.request.headers) {
                            val value = h.value ?: continue
                            // Skip headers with variables (they differ per request)
                            if (value.contains("\${")) continue
                            headerCounts.getOrPut(h.name) { mutableMapOf() }
                                .merge(value, 1) { a, b -> a + b }
                        }
                    }
                    is TransactionStep -> scanSteps(step.transaction.steps)
                    is LoopStep -> scanSteps(step.loop.steps)
                    is WhileStep -> scanSteps(step.whileLoop.steps)
                    is IfStep -> {
                        scanSteps(step.ifThenElse.then.steps)
                        step.ifThenElse.elseContainer?.let { scanSteps(it.steps) }
                    }
                    is SwitchStep -> {
                        step.switch.cases.forEach { scanSteps(it.steps) }
                        step.switch.defaultCase?.let { scanSteps(it.steps) }
                    }
                    is TryStep -> { scanSteps(step.steps); scanSteps(step.catchSteps) }
                    else -> {}
                }
            }
        }

        scanSteps(userPath.actions.steps)
        userPath.init?.let { scanSteps(it.steps) }
        userPath.end?.let { scanSteps(it.steps) }

        if (totalRequests < 3) return emptyMap()

        // A header is "common" if same name+value appears in >50% of requests
        val threshold = totalRequests / 2
        val common = mutableMapOf<String, String>()
        for ((name, values) in headerCounts) {
            val topEntry = values.maxByOrNull { it.value } ?: continue
            if (topEntry.value >= threshold) {
                common[name] = topEntry.key
            }
        }

        return common
    }

    /**
     * Generates the COMMON_HEADERS constant and adds common headers to context.
     */
    private fun generateCommonHeaders(
        userPath: UserPath,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
    ) {
        val common = analyzeCommonHeaders(userPath)
        if (common.isEmpty()) return

        // Filter out headers we don't want to deduplicate (Host varies per server, Cookie varies)
        val dedup = common.filter { (name, _) ->
            !name.equals("Host", ignoreCase = true) &&
            !name.equals("Content-Length", ignoreCase = true) &&
            !name.equals("Cookie", ignoreCase = true) &&
            !name.equals("Referer", ignoreCase = true) &&
            !name.equals("Origin", ignoreCase = true) &&
            !name.equals("Content-Type", ignoreCase = true)
        }

        if (dedup.isEmpty()) return

        context.commonHeaders.putAll(dedup)

        builder.emptyLine()
        builder.comment("=== Common headers (shared across requests) ===")
        builder.openBlock("const COMMON_HEADERS =")
        for ((name, value) in dedup) {
            builder.line("'$name': '${escapeJs(value)}',")
        }
        builder.closeBlock(";")
    }

    /**
     * Generates K6 code for a list of steps.
     * This is the main dispatch loop.
     */
    private fun generateSteps(steps: List<Step>, builder: K6ScriptBuilder, context: GeneratorContext) {
        for ((index, step) in steps.withIndex()) {
            if (index > 0) builder.emptyLine()
            generateStep(step, builder, context)
        }
    }

    /**
     * Generates K6 code for a single step.
     */
    private fun generateStep(step: Step, builder: K6ScriptBuilder, context: GeneratorContext) {
        val (kind, name, detail) = describeStep(step)
        val occurrence = context.nameCounters.merge("occurrence:$kind\u0000$name", 1, Int::plus)!! - 1
        if (context.sourceMap) beginMarker(builder, context, kind, name, detail)
        val issuesBefore = context.issues.size
        generateStepBody(step, builder, context)
        if (context.sourceMap) endMarker(builder, context)
        // Issues raised inside this element (extractors) get its occurrence index
        for (i in issuesBefore until context.issues.size) {
            val issue = context.issues[i]
            if (issue.stepKind == kind && issue.stepName == name && issue.occurrence == 0) context.issues[i] = issue.copy(occurrence = occurrence)
        }
        // References that matched nothing while generating this element → one error per variable,
        // attributed to the innermost element (nested steps run this first and claim their entries)
        val unresolved = context.variableInliner.unresolved
        val seenHere = mutableSetOf<String>()
        for (i in context.unresolvedReported until unresolved.size) {
            val variable = unresolved[i]
            if (!seenHere.add(variable)) continue // once per element
            val elsewhere = context.definedElsewhere[variable.substringBefore('.')] ?: emptyList()
            val hint = if (elsewhere.isEmpty()) "aucune variable du projet, aucun extracteur ni script JS ne la définit (élément désactivé ou extracteur manquant ?)"
                else "elle n'est extraite dans aucun élément de ce parcours, mais l'est dans ${elsewhere.size} autre(s) parcours (${elsewhere.take(3).joinToString(", ")}${if (elsewhere.size > 3) ", …" else ""}) : extracteur manquant ici ?"
            context.issues.add(ConversionIssue(IssueLevel.ERROR,
                "Variable \${$variable} non résolue : $hint", kind, name, variable, occurrence))
        }
        context.unresolvedReported = unresolved.size
    }

    private fun generateStepBody(step: Step, builder: K6ScriptBuilder, context: GeneratorContext) {
        // Check protocol generators first
        for (pg in protocolGenerators) {
            if (pg.canHandle(step)) {
                pg.requiredImports().forEach { context.imports.addImport(it.module, it.name) }
                pg.generate(step, builder, context)
                return
            }
        }

        when (step) {
            is RequestStep -> {
                RequestGenerator.generate(step.request, builder, context)
            }

            is TransactionStep -> {
                context.imports.needGroup()
                val txName = step.transaction.name
                builder.block("group('${escapeJs(txName)}', function ()") {
                    generateSteps(step.transaction.steps, this, context)

                    // Transaction-level assertions
                    if (step.transaction.assertions.isNotEmpty()) {
                        emptyLine()
                        comment("Transaction assertions for '$txName'")
                        for (assertion in step.transaction.assertions) {
                            val desc = assertion.name ?: assertion.contains ?: "check"
                            comment("TODO: Transaction-level assertion — $desc")
                        }
                    }
                }
                builder.line(");")
            }

            is DelayStep -> {
                ThinkTimeGenerator.generate(step.duration, builder, context)
            }

            is ThinkTimeStep -> {
                ThinkTimeGenerator.generate(step.duration, builder, context, step.variability)
            }

            is LoopStep -> {
                FlowControlGenerator.generateLoop(step.loop, builder, context, ::generateStep)
            }

            is WhileStep -> {
                FlowControlGenerator.generateWhile(step.whileLoop, builder, context, ::generateStep)
            }

            is IfStep -> {
                FlowControlGenerator.generateIf(step.ifThenElse, builder, context, ::generateStep)
            }

            is SwitchStep -> {
                FlowControlGenerator.generateSwitch(step.switch, builder, context, ::generateStep)
            }

            is JavaScriptStep -> {
                step.name?.let { builder.comment("JavaScript: $it") }
                builder.comment("NOTE: NeoLoad JavaScript — may need manual adaptation for K6 runtime")
                context.warnings.add("JavaScript step '${step.name ?: "inline"}': NeoLoad JS may use APIs not available in K6")
                // NeoLoad getValue("x") calls were turned into `${x}` references: resolve them like everywhere else
                val resolvedScript = context.variableInliner.resolveString(step.script).value
                // Wrap in try-catch for safety
                builder.openBlock("try")
                for (line in resolvedScript.lines()) {
                    builder.line(line)
                }
                builder.closeBlock()
                builder.openBlock("catch (e)")
                builder.line("console.warn('JavaScript step error: ' + e.message);")
                builder.closeBlock()
            }

            is KafkaSendStep -> {
                KafkaGenerator.generate(step, builder, context)
            }

            is TryStep -> {
                FlowControlGenerator.generateTry(step, builder, context, ::generateStep)
            }

            is SapStep -> {
                SapGenerator.generate(step, builder, context)
            }

            is SqlConnectionStep, is SqlStatementStep, is SqlDisconnectionStep -> {
                SqlGenerator.generate(step, builder, context)
            }

            is CustomActionStep -> if (WebSocketGenerator.isWebSocket(step)) WebSocketGenerator.generate(step, builder, context) else {
                builder.comment("WARNING: Custom action '${step.type}' — not convertible to K6")
                builder.comment("Type: ${step.type}")
                if (step.parameters.isNotEmpty()) {
                    builder.comment("Parameters:")
                    for ((key, value) in step.parameters) {
                        if (key != "name" && key != step.type) {
                            builder.comment("  $key = $value")
                        }
                    }
                }
                context.warnings.add("Custom action '${step.type}': not supported in K6, skipped")
                context.issues.add(ConversionIssue(IssueLevel.WARNING,
                    "${step.type} « ${step.name ?: step.type} » non converti en k6 (élément commenté dans le script)",
                    "custom", step.name ?: step.type))
            }
        }
    }

    /**
     * Filters a scenario to only include populations linked to a specific User Path.
     *
     * Chain: Population.userPaths[].name == UserPath.name → PopulationPolicy.name == Population.name
     */
    fun filterScenarioForUserPath(
        scenario: Scenario?,
        userPath: UserPath,
        populations: List<Population>,
    ): Scenario? {
        if (scenario == null) return null

        // Find which population(s) reference this User Path
        val linkedPopNames = findPopulationNamesForUserPath(userPath.name, populations)

        if (linkedPopNames.isEmpty()) return scenario // fallback: return full scenario

        // Filter scenario populations to only those linked to this User Path
        val filteredPops = scenario.populations.filter { it.name in linkedPopNames }

        return if (filteredPops.isEmpty()) {
            scenario // fallback if no match found
        } else {
            scenario.copy(populations = filteredPops)
        }
    }

    /**
     * Finds population names that reference a given User Path name.
     */
    fun findPopulationNamesForUserPath(userPathName: String, populations: List<Population>): Set<String> {
        return populations
            .filter { pop -> pop.userPaths.any { it.name == userPathName } }
            .map { it.name }
            .toSet()
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
}

/**
 * Result of generating a K6 script.
 */
data class GeneratedScript(
    val fileName: String,
    val content: String,
    val warnings: List<String>,
    val userPathName: String,
    val needsHelpers: Boolean = false,
    /** Element-level problems (unresolved variables, extractors not converted). */
    val issues: List<ConversionIssue> = emptyList(),
    /** True if the script uses xk6-kafka (needs a k6 binary built with the extension). */
    val needsKafka: Boolean = false,
    /** True if the script uses xk6-sql (needs a k6 binary built with the extension and a driver). */
    val needsSql: Boolean = false,
    /** xk6-sql driver ids used by the script (postgres, mysql, ...). */
    val sqlDrivers: List<String> = emptyList(),
    /** True if the script uses xk6-sapgui (SAP GUI for Windows). */
    val needsSap: Boolean = false,
    /** NeoLoad element → K6 line ranges (only filled when generated with sourceMap = true). */
    val sourceMap: List<SourceNode> = emptyList(),
)

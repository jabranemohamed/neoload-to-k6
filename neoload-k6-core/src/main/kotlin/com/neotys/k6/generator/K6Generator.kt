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
            redirectSources = userPath.farRedirectSources(),
            // NeoLoad « Reset user session »: a cookie jar per iteration (see the start of default below)
            cookieJar = if (userPath.userSession == UserSession.RESET_ON &&
                (hasHttpRequest(userPath) || WebSocketGenerator.usesWebSocket(userPath))) "__nlJar" else null,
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
            generateCookieHelper(body, context.cookieJar)
        }
        if (context.validationTags) generateTraceHelper(body, userPath)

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
        } else if (hasHttpRequest(userPath) || usesWebSocket) {
            // k6 empties the cookie jar after every iteration by default, NeoLoad keeps the session of the virtual
            // user (Init login included); "Reset user session" paths use a new cookie jar for every iteration (below)
            body.emptyLine()
            body.comment("Cookies kept from one iteration to the next, like NeoLoad (k6 empties the cookie jar after each iteration by default)")
            body.line("export const options = { noCookiesReset: true };")
        }
        // NeoLoad « Reset user session »: k6 cannot empty the cookie jar of the virtual user (cookieJar().clear()
        // without a URL does nothing, clear(url) misses domain cookies and cookies of other paths), and noCookiesReset
        // is global to the test: each iteration gets its own jar, passed to every request (GeneratorContext.cookieJar)
        if (context.cookieJar != null) {
            imports.needHttp()
            body.emptyLine()
            body.comment("NeoLoad \"Reset user session\": a new cookie jar (a new browser) for every iteration, passed to every request")
            body.line("let ${context.cookieJar} = null;")
        }

        // NeoLoad GoToNext / Stop Virtual User: thrown up to the iteration (see FlowJump)
        val initJumps = flowJumps(userPath.init?.steps ?: emptyList())
        val actionJumps = flowJumps(userPath.actions.steps)
        val endJumps = flowJumps(userPath.end?.steps ?: emptyList())
        val allJumps = initJumps + actionJumps + endJumps
        val stopVu = FlowJump.STOP_VU in allJumps
        if (allJumps.isNotEmpty()) generateFlowJumpHelpers(body)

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
            if (initJumps.isNotEmpty()) {
                // GoToNext / Stop Virtual User end the Init here (variables set so far kept); closed in a finally like the End
                if (context.validationTags) body.line("nlB(${ValidationTrace.NODE_INIT}); ${ValidationTrace.MARK}")
                body.openBlock("try")
                generateSteps(userPath.init!!.steps, body, context)
                generateJumpCatch(body, context, ValidationTrace.NODE_INIT, "in the Init: the rest of the Init is skipped")
                body.closeBlock()
                if (context.validationTags) body.line("finally { nlE(${ValidationTrace.NODE_INIT}); } ${ValidationTrace.MARK}")
            } else {
                if (context.validationTags) {
                    // closed in a finally like the End: an exception in the Init still closes it
                    body.line("nlB(${ValidationTrace.NODE_INIT}); ${ValidationTrace.MARK}")
                    body.line("try { ${ValidationTrace.MARK}")
                }
                generateSteps(userPath.init!!.steps, body, context)
                if (context.validationTags) {
                    body.line("} catch (__nlErr) { nlX(__nlErr, ${ValidationTrace.NODE_INIT}); throw __nlErr; } finally { nlE(${ValidationTrace.NODE_INIT}); } ${ValidationTrace.MARK}")
                }
            }
            body.line("return ctx;")
            body.closeBlock()
            endMarker(body, context)
        }

        // Generate default function from User Path actions
        body.emptyLine()
        beginMarker(body, context, "actions", "Actions")
        body.openBlock("export default function ()")
        val mark = ValidationTrace.MARK
        // k6 cannot stop a single virtual user: after a NeoLoad Stop Virtual User, its next iterations are empty
        if (stopVu) body.line("if (__nlVuStopped) { nlVuIdle(); return; } // NeoLoad Stop Virtual User: this virtual user plays nothing more")
        // Check User Path K6: the iteration is wrapped to report the exception that stops it (rethrown: k6 unchanged)
        if (context.validationTags) {
            body.line("try { $mark")
            body.line("nlIter(); $mark")
        }
        // Stop Virtual User « start a new virtual user »: the next iteration is the first one of a new virtual user
        if (FlowJump.NEW_VU in allJumps) {
            body.line("if (__nlNewVu) { __nlNewVu = false;${if (hasInit) " __nlInit = null;" else ""} } // NeoLoad Stop Virtual User, new virtual user" +
                (if (hasInit) ": its Init is played again (with the cookies of this k6 virtual user)" else ""))
        }

        // NeoLoad « Reset user session »: a new browser for every iteration. The Init, played in the first iteration,
        // shares its jar with the Actions of that iteration (its cookies are kept on the first iteration only); the
        // End played by the virtual user uses the jar of its last iteration, the one of teardown() the default jar
        if (context.cookieJar != null) {
            body.line("${context.cookieJar} = new http.CookieJar(); // Session reset ON: a new cookie jar for every iteration" +
                (if (hasInit) " (the Init cookies are kept on the first iteration)" else ""))
        }
        val endSteps = userPath.end?.steps ?: emptyList()
        if (hasInit) {
            body.line("if (__nlInit === null) __nlInit = nlInit();")
            body.line("let ctx = Object.assign({}, __nlInit);")
            // Stop Virtual User played in the Init: no Actions, the End is played
            if (initJumps.any { it != FlowJump.GOTO_NEXT }) {
                body.line("if (__nlVuStopped || __nlNewVu) { ${if (endSteps.isNotEmpty()) "nlEnd(ctx); " else ""}return; } " +
                    "// NeoLoad Stop Virtual User in the Init: no Actions" + (if (endSteps.isNotEmpty()) ", the End is played" else ""))
            }
        } else {
            body.line("let ctx = {};")
        }

        // End of the iteration: NeoLoad End played by the virtual user after its last iteration (same session and
        // variables) when k6 knows that iteration, then the pacing of the Actions container
        val pacing = userPath.actions.pacing
        val wrapIteration = endSteps.isNotEmpty() || pacing != null || actionJumps.isNotEmpty()
        if (pacing != null) body.line("const __nlIterationStart = Date.now();")
        if (context.validationTags) body.line("nlB(${ValidationTrace.NODE_ACTIONS}); $mark")
        if (wrapIteration) body.openBlock("try")

        generateSteps(userPath.actions.steps, body, context)
        if (usesWebSocket) body.line("nlWsCloseAll(); // WebSocket channels: queued messages sent, then closed (end of the iteration)")

        if (wrapIteration) {
            if (actionJumps.isNotEmpty()) {
                generateJumpCatch(body, context, ValidationTrace.NODE_ACTIONS, "in the Actions: the rest of the iteration is skipped")
            } else if (context.validationTags) {
                // the exception is reported before the finally block closes the Actions
                body.line("} catch (__nlErr) { nlX(__nlErr, ${ValidationTrace.NODE_ACTIONS}); throw __nlErr; $mark")
            }
            val paced = pacing?.let {
                imports.needSleep()
                val bounds = if (it.isRandom) "${jsNumber(it.minSeconds)}, ${jsNumber(it.maxSeconds)}" else jsNumber(it.minSeconds)
                "nlPacing(__nlIterationStart, $bounds); // NeoLoad pacing of the Actions" +
                    (if (it.isRandom) " (random)" else "") + ": the iteration lasts at least that long"
            }
            // Stop Virtual User in the Actions: the End is played now, and no pacing
            val stopInActions = actionJumps.any { it != FlowJump.GOTO_NEXT }
            if (context.validationTags || endSteps.isNotEmpty() || paced != null) {
                body.nextBlock("finally")
                if (context.validationTags) body.line("nlE(${ValidationTrace.NODE_ACTIONS}); $mark")
                if (endSteps.isNotEmpty()) {
                    imports.needExecution()
                    if (stopInActions) body.line("if (nlIsLastIteration() || __nlVuStopped || __nlNewVu) nlEnd(ctx); // NeoLoad End: once per virtual user, after its last iteration or its Stop Virtual User")
                    else body.line("if (nlIsLastIteration()) nlEnd(ctx); // NeoLoad End: once per virtual user, after its last iteration")
                    if (paced != null) body.line("else $paced")
                } else if (paced != null) {
                    body.line(if (stopInActions) "if (!__nlVuStopped && !__nlNewVu) $paced" else paced)
                }
            }
            body.closeBlock()
        } else if (context.validationTags) {
            body.line("nlE(${ValidationTrace.NODE_ACTIONS}); $mark")
        }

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

        // a GoToNext / Stop Virtual User is never an exception of the iteration (nlAbort returns false)
        if (context.validationTags) body.line("} catch (__nlErr) { if (nlAbort(__nlErr)) throw __nlErr; } finally { nlIterEnd(); } $mark")
        body.closeBlock()
        endMarker(body, context)

        // NeoLoad End: a function played by each virtual user after its last iteration (see nlIsLastIteration),
        // or once by teardown() when k6 cannot know that iteration (duration-based tests)
        if (endSteps.isNotEmpty()) {
            body.emptyLine()
            beginMarker(body, context, "end", "End")
            body.comment("NeoLoad End: played by the virtual user after its last iteration, with its session and variables")
            body.line("let __nlInEnd = false;")
            body.openBlock("function nlEnd(ctx)")
            body.line("__nlInEnd = true;")
            body.openBlock("try")
            if (context.validationTags) body.line("nlB(${ValidationTrace.NODE_END}); $mark")
            generateSteps(endSteps, body, context)
            if (usesWebSocket) body.line("nlWsCloseAll();")
            if (endJumps.isNotEmpty()) generateJumpCatch(body, context, ValidationTrace.NODE_END, "in the End: the rest of the End is skipped")
            else if (context.validationTags) body.line("} catch (__nlErr) { nlX(__nlErr, ${ValidationTrace.NODE_END}); throw __nlErr; $mark")
            body.nextBlock("finally")
            // closed while __nlInEnd is still true: iteration -1, like the requests of the End
            if (context.validationTags) body.line("nlE(${ValidationTrace.NODE_END}); $mark")
            body.line("__nlInEnd = false;")
            body.closeBlock()
            body.closeBlock()
            endMarker(body, context)
        }
        if (endSteps.isNotEmpty() || stopVu) generateEndHelpers(body, endSteps.isNotEmpty(), stopVu, imports)
        if (pacing != null) generatePacingHelper(body)

        // teardown(): End when the virtual users could not play it (+ Kafka producer / SQL connection cleanup)
        val needsTeardown = endSteps.isNotEmpty() || kafkaSteps.isNotEmpty() || context.sqlConnectionMap.isNotEmpty()
        if (needsTeardown) {
            body.emptyLine()
            body.openBlock("export function teardown(data)")
            if (endSteps.isNotEmpty()) {
                body.comment("Duration-based test: k6 has no end hook per virtual user, the End is played once here (without their session)")
                body.line("if (!nlEndPerVu()) nlEnd({});")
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
        }

        // Assemble final script: imports + body
        val finalScript = K6ScriptBuilder()
        finalScript.raw(imports.generateImports())
        finalScript.append(body)
        finalScript.emptyLine()

        // Post-generation optimization: extract repeated string literals into constants
        // (validation: the number of steps is known only now, see ValidationTrace.helpers)
        val rawContent = finalScript.build().let {
            if (context.validationTags) it.replace(ValidationTrace.NODES_PLACEHOLDER, context.nodeIndex.toString()) else it
        }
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

    private fun hasCookieHeaderWithVariables(userPath: UserPath): Boolean = userPath.allSteps().any { step ->
        step is RequestStep && step.request.headers.any { it.name.equals("Cookie", ignoreCase = true) && it.value?.contains("\${") == true }
    }

    /**
     * A recorded Cookie header is replayed only when it holds NeoLoad variables. Its other cookies still have
     * the values of the recording: those that the cookie jar already holds for the URL are dropped, otherwise
     * k6 would send both and the server would read the stale one first (OpenID state cookie, JSESSIONID…).
     */
    private fun generateCookieHelper(body: K6ScriptBuilder, cookieJar: String?) {
        body.emptyLine()
        body.comment("NeoLoad Cookie header with variables: its recorded cookies already in the cookie jar for the URL are not sent twice (the jar wins); cookies whose value is a variable are always sent")
        body.line("let __nlUrl; // URL of the request being built, evaluated once")
        body.openBlock("function nlCookie(url, recorded, injected)")
        body.line("let jar = {};")
        // « Reset user session »: the jar of the iteration (null in teardown(): the default jar, like the requests)
        val jarExpr = if (cookieJar != null) "($cookieJar || http.cookieJar())" else "http.cookieJar()"
        body.line("try { jar = $jarExpr.cookiesForURL(url) || {}; } catch (e) { jar = {}; }")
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
    /**
     * k6 has no end hook per virtual user: the last iteration of a VU is only known when the scenario plays a
     * fixed number of iterations per VU (`per-vu-iterations`, or `shared-iterations` with one VU such as
     * `k6 run --iterations N` and the Check User Path K6). Otherwise the End falls back to teardown().
     */
    private fun generateEndHelpers(body: K6ScriptBuilder, end: Boolean = true, stopVu: Boolean = false, imports: ImportCollector? = null) {
        imports?.needExecution()
        body.emptyLine()
        body.comment("Iterations played by each virtual user of a k6 scenario, 0 when k6 cannot know them (duration-based test)")
        body.openBlock("function nlScenarioIterations(s)")
        body.line("if (!s || !s.iterations) return 0;")
        body.line("if (s.executor === 'per-vu-iterations') return s.iterations;")
        body.line("if (s.executor === 'shared-iterations' && (s.vus || 1) === 1) return s.iterations;")
        body.line("return 0;")
        body.closeBlock()
        if (end) {
            body.openBlock("function nlIsLastIteration()")
            body.line("try { const n = nlScenarioIterations(exec.test.options.scenarios[exec.scenario.name]); return n > 0 && exec.vu.iterationInScenario + 1 >= n; } catch (e) { return false; }")
            body.closeBlock()
            body.openBlock("function nlEndPerVu()")
            body.line("try { const all = Object.values(exec.test.options.scenarios || {}); return all.length > 0 && all.every((s) => nlScenarioIterations(s) > 0); } catch (e) { return false; }")
            body.closeBlock()
        }
        if (stopVu) {
            imports?.needSleep()
            body.comment("Virtual user stopped by a NeoLoad Stop Virtual User: its iterations are empty, one per second in a test by duration (not a busy loop)")
            body.openBlock("function nlVuIdle()")
            body.line("let n = 0;")
            body.line("try { n = nlScenarioIterations(exec.test.options.scenarios[exec.scenario.name]); } catch (e) { n = 0; }")
            body.line("if (n === 0) sleep(1);")
            body.closeBlock()
        }
    }

    /**
     * NeoLoad GoToNext / Stop Virtual User are thrown (a `return` would only leave the `group()` callback of the
     * enclosing transaction) and caught by the iteration, the Init or the End, which are not in error; the NeoLoad
     * Try…Catch and the JavaScript steps let them through. See [FlowJump].
     */
    private fun generateFlowJumpHelpers(body: K6ScriptBuilder) {
        body.emptyLine()
        body.comment("NeoLoad GoToNext / Stop Virtual User: thrown up to the iteration (a return would only leave the group() of the transaction)")
        body.line("const NL_GOTO_NEXT = { nl: 'goto' };")
        body.line("const NL_STOP_VU = { nl: 'stopvu' };")
        body.line("const NL_NEW_VU = { nl: 'newvu' };")
        body.line("let __nlVuStopped = false; // Stop Virtual User: the End is played, then this virtual user plays nothing more")
        body.line("let __nlNewVu = false; // Stop Virtual User « start a new virtual user »: the End, then the Init again")
        body.line("function nlFlow(e) { return e === NL_GOTO_NEXT || e === NL_STOP_VU || e === NL_NEW_VU; }")
    }

    /**
     * `} catch (__nlErr) {` of a section (Init, Actions, End) containing a GoToNext / Stop Virtual User: the jump ends
     * the section without error (Check User Path K6: its open elements are closed as stopped), any other exception is
     * reported and thrown again. The caller closes the block (or opens its finally).
     */
    private fun generateJumpCatch(body: K6ScriptBuilder, context: GeneratorContext, section: Int, what: String) {
        body.nextBlock("catch (__nlErr)")
        if (context.validationTags) body.line("if (nlFlow(__nlErr)) nlJump($section, __nlErr); else nlX(__nlErr, $section); ${ValidationTrace.MARK}")
        body.line("if (!nlFlow(__nlErr)) throw __nlErr; // NeoLoad GoToNext / Stop Virtual User $what")
    }

    /** Code of a NeoLoad GoToNext / Stop Virtual User step (closed as stopped before the jump in the Check User Path K6). */
    private fun generateFlowJump(step: JavaScriptStep, flow: FlowJump, builder: K6ScriptBuilder, context: GeneratorContext) {
        val node = context.currentNode
        val name = step.name?.let { " « $it »" } ?: ""
        val mark = ValidationTrace.MARK
        when (flow) {
            FlowJump.GOTO_NEXT -> {
                builder.comment("NeoLoad GoToNext$name: the rest of the iteration is skipped (End after the last iteration only)")
                if (context.validationTags) builder.line("nlE($node, \"stop\", \"GoToNext : itération suivante\"); $mark")
                builder.line("throw NL_GOTO_NEXT;")
            }
            FlowJump.STOP_VU -> {
                builder.comment("NeoLoad Stop Virtual User$name: the End is played, then this virtual user plays nothing more")
                if (context.validationTags) builder.line("nlEmit({ ev: \"vu\", st: \"stop\" }); nlE($node, \"stop\", \"Stop VU : utilisateur virtuel arrêté\"); $mark")
                builder.line("__nlVuStopped = true;")
                builder.line("throw NL_STOP_VU;")
            }
            FlowJump.NEW_VU -> {
                builder.comment("NeoLoad Stop Virtual User$name, « start a new virtual user »: the End is played, then the Init again")
                if (context.validationTags) builder.line("nlEmit({ ev: \"vu\", st: \"new\" }); nlE($node, \"stop\", \"Stop VU : nouvel utilisateur virtuel\"); $mark")
                builder.line("__nlNewVu = true;")
                builder.line("throw NL_NEW_VU;")
            }
        }
    }

    /** NeoLoad pacing: the iteration lasts at least `min` seconds (a random duration up to `max` for a random pacing). */
    private fun generatePacingHelper(body: K6ScriptBuilder) {
        body.emptyLine()
        body.comment("NeoLoad pacing: waits until the iteration has lasted min seconds (random between min and max)")
        body.openBlock("function nlPacing(start, min, max)")
        body.line("const target = max === undefined ? min : min + Math.random() * (max - min);")
        body.line("const rest = target - (Date.now() - start) / 1000;")
        body.line("if (rest > 0) sleep(rest);")
        body.closeBlock()
    }

    private fun jsNumber(d: Double): String = if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()

    /**
     * Validation trace: one console line per event, `@@NLTRACE@@{json}`, read live by K6Validator (elements begun
     * and ended, request sent, response, assertions, extracted variables, exceptions). See [ValidationTrace].
     */
    private fun generateTraceHelper(body: K6ScriptBuilder, userPath: UserPath) = ValidationTrace.helpers(body, userPath.name)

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
        // node id of the Check User Path K6 events = rank in pre-order, counted in every mode (same as the source map)
        val node = context.nodeIndex++
        val parentNode = context.currentNode
        context.currentNode = node
        if (context.sourceMap) beginMarker(builder, context, kind, name, detail)
        if (context.validationTags) builder.line("nlB($node${ValidationTrace.beginOptions(step, context)}); ${ValidationTrace.MARK}")
        val issuesBefore = context.issues.size
        generateStepBody(step, builder, context)
        if (context.validationTags) ValidationTrace.endCall(step, node)?.let { builder.line("$it ${ValidationTrace.MARK}") }
        if (context.sourceMap) endMarker(builder, context)
        context.currentNode = parentNode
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

            is JavaScriptStep -> if (step.flow != null) generateFlowJump(step, step.flow, builder, context) else {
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
                // Check User Path K6: the error is caught here, the element is reported « JS-KO » with its message
                if (context.validationTags) builder.line("nlFail(\"JavaScript : \" + nlMsg(e)); ${ValidationTrace.MARK}")
                // in a NeoLoad Try…Catch, the error plays its catch steps
                if (context.tryDepth > 0) builder.line("throw e; // NeoLoad Try…Catch: the catch steps are played")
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

package com.neotys.k6.parser.xml

import com.neotys.k6.model.*
import com.neotys.k6.parser.ParseResult
import com.neotys.k6.parser.ParserContext
import com.neotys.k6.parser.ParserWarning
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.exists
import kotlin.io.path.name

/**
 * Parser for NeoLoad native project format (repository.xml inside config.zip).
 *
 * NeoLoad native projects store everything in a flat XML file where elements
 * are linked by UID references. The structure is:
 *
 * - <virtual-user> = User Path, contains init/actions/end containers
 * - <basic-logical-action-container> = named container (transaction-like)
 * - <http-page> = page grouping requests, with think time
 * - <http-action> = HTTP request with headers, params, extractors, assertions
 * - <if-action>, <loop-action>, <while-action> = flow control
 * - <delay-action>, <js-action> = misc steps
 * - <http-server> = server definitions
 * - <variable-*> = variable definitions
 * - <population> = population definitions
 *
 * All elements are referenced by uid. Containers hold <weighted-embedded-action uid="..."/>
 * or <embedded-action>uid</embedded-action> to reference child elements.
 */
class NeoLoadXmlParser {

    /**
     * Parse a NeoLoad native project from its directory.
     * Expects either config.zip or repository.xml.
     */
    fun parse(projectDir: Path): ParseResult {
        val ctx = ParserContext(projectDir)

        val (doc, storage) = loadDocument(projectDir, ctx) ?: return ParseResult(NeoLoadProject(), ctx.warnings)

        // Read project name from .nlp file
        val projectName = readProjectName(projectDir)

        // Build UID index — maps every uid to its XML element
        val uidIndex = buildUidIndex(doc)

        // Parse servers
        val servers = parseServers(doc, ctx)

        // Parse variables
        val variables = parseVariables(doc, ctx)

        // Parse virtual users (User Paths)
        val userPaths = parseUserPaths(doc, uidIndex, ctx)

        // Parse populations
        val populations = parsePopulations(doc, ctx)

        // Parse scenarios from scenario.xml (separate file in config.zip)
        val scenarios = parseScenarioXml(storage, ctx)

        val project = NeoLoadProject(
            name = projectName,
            servers = servers,
            variables = variables,
            userPaths = userPaths,
            populations = populations,
            scenarios = scenarios,
        )

        if (ctx.disabledElements > 0) {
            ctx.warn("${ctx.disabledElements} element(s) disabled in NeoLoad (enabled=\"false\") were skipped")
        }
        return ParseResult(project, ctx.warnings)
    }

    // --- Document Loading ---

    /**
     * Where a NeoLoad project stores its configuration. All known layouts are tried, in order:
     * the path declared in the .nlp (`project.config.path`, a ZIP or a directory), `config.zip`,
     * the `config/` directory of older versions, `repository.xml` at the root, and the `team/`
     * directory of the collaboration storage (team server / git).
     */
    internal sealed interface Storage {
        data class Zip(val zip: Path) : Storage
        /** A directory holding repository.xml (+ scenario.xml, settings.xml). */
        data class Directory(val dir: Path) : Storage
        data class Team(val teamDir: Path) : Storage
    }

    /**
     * Candidate storages of a project, most authoritative first. With `team.server.enabled=true`
     * in the .nlp the project lives in `team/` and config.zip is only a cache NeoLoad rewrites
     * (sometimes partially) when it opens the project, so team/ comes first in that case.
     */
    internal fun candidateStorages(projectDir: Path): List<Storage> {
        val candidates = mutableListOf<Storage>()
        val teamDir = projectDir.resolve("team")
        val teamFirst = readNlpProperty(projectDir, "team.server.enabled")?.equals("true", ignoreCase = true) == true
        if (teamFirst && Files.isDirectory(teamDir)) candidates.add(Storage.Team(teamDir))
        // Path declared in the .nlp descriptor
        val declared = readNlpProperty(projectDir, "project.config.path")?.let { projectDir.resolve(it) }
        if (declared != null && declared.exists()) {
            if (Files.isRegularFile(declared) && declared.name.endsWith(".zip", ignoreCase = true)) candidates.add(Storage.Zip(declared))
            if (Files.isDirectory(declared) && declared.resolve("repository.xml").exists()) candidates.add(Storage.Directory(declared))
        }
        // Default native layouts
        val configZip = projectDir.resolve("config.zip")
        if (configZip.exists()) candidates.add(Storage.Zip(configZip))
        val configDir = projectDir.resolve("config")
        if (Files.isDirectory(configDir) && configDir.resolve("repository.xml").exists()) candidates.add(Storage.Directory(configDir))
        if (projectDir.resolve("repository.xml").exists()) candidates.add(Storage.Directory(projectDir))
        // Collaboration storage as a fallback
        if (Files.isDirectory(teamDir)) candidates.add(Storage.Team(teamDir))
        return candidates.distinct()
    }

    /** First candidate storage (for tools that only need to know where the project is). */
    internal fun detectStorage(projectDir: Path): Storage? = candidateStorages(projectDir).firstOrNull()

    /**
     * Loads the repository document from the first storage that holds at least one User Path;
     * a storage that cannot be read or has no `virtual-user` (e.g. a partial config.zip written
     * by NeoLoad next to a team/ project) is skipped with a warning.
     */
    private fun loadDocument(projectDir: Path, ctx: ParserContext): Pair<Document, Storage>? {
        val candidates = candidateStorages(projectDir)
        if (candidates.isEmpty()) {
            ctx.warn("No NeoLoad configuration found in $projectDir (config.zip, config/, repository.xml or team/)")
            return null
        }
        var fallback: Pair<Document, Storage>? = null
        for (storage in candidates) {
            val probe = ParserContext(projectDir)
            val doc = when (storage) {
                is Storage.Zip -> loadFromZip(storage.zip, probe)
                is Storage.Directory -> loadFromFile(storage.dir.resolve("repository.xml"), probe)
                is Storage.Team -> loadFromTeamDir(storage.teamDir, probe)
            }
            if (doc == null) {
                if (candidates.size > 1) ctx.warn("${describe(storage, projectDir)} ignored: ${probe.warnings.joinToString("; ") { it.message }}")
                else probe.warnings.forEach { ctx.warn(it.message) }
                continue
            }
            if (doc.getElementsByTagName("virtual-user").length > 0) {
                probe.warnings.forEach { ctx.warn(it.message) }
                return doc to storage
            }
            if (candidates.size > 1) ctx.warn("${describe(storage, projectDir)} ignored: it contains no User Path")
            if (fallback == null) fallback = doc to storage
        }
        return fallback
    }

    /**
     * Parses one collaboration fragment, which is not always a well-formed document: NeoLoad writes
     * a page and its requests one after the other in the same file. The content (without its XML
     * declaration) is wrapped in a synthetic root and every top-level element is returned.
     */
    internal fun parseFragment(builder: javax.xml.parsers.DocumentBuilder, path: Path): List<Element> {
        val bytes = Files.readAllBytes(path)
        val head = String(bytes, 0, minOf(bytes.size, 200), Charsets.ISO_8859_1)
        val charset = Regex("""^\s*<\?xml[^>]*encoding\s*=\s*["']([^"']+)["']""").find(head)?.groupValues?.get(1)
            ?.let { runCatching { java.nio.charset.Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
        var text = String(bytes, charset).removePrefix("\uFEFF")
        text = text.replace(Regex("""^\s*<\?xml.*?\?>""", RegexOption.DOT_MATCHES_ALL), "")
        val wrapped = "<neoload-fragment>$text</neoload-fragment>"
        val doc = builder.parse(org.xml.sax.InputSource(java.io.StringReader(wrapped)))
        val out = mutableListOf<Element>()
        val children = doc.documentElement.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n is Element) out.add(n)
        }
        return out
    }

    private fun describe(storage: Storage, projectDir: Path): String = when (storage) {
        is Storage.Zip -> projectDir.relativize(storage.zip).toString()
        is Storage.Directory -> projectDir.relativize(storage.dir).toString().ifEmpty { "repository.xml" }
        is Storage.Team -> "team/"
    }

    /** Reads one property of the .nlp descriptor found in [projectDir], or null. */
    private fun readNlpProperty(projectDir: Path, key: String): String? {
        if (!Files.isDirectory(projectDir)) return null
        val nlp = Files.list(projectDir).use { s -> s.filter { it.name.endsWith(".nlp", ignoreCase = true) }.findFirst().orElse(null) } ?: return null
        return try {
            Files.readAllLines(nlp).firstOrNull { it.trim().startsWith("$key=") }?.substringAfter('=')?.trim()?.ifEmpty { null }
        } catch (e: Exception) {
            null
        }
    }

    /** Sub-folders of team/ that hold no User Path / variable / server / population elements. */
    private val TEAM_SKIPPED_DIRS = setOf("%resources%", "project-settings", "monitoring-agents", "zones", "scenarios", "js-libraries")

    /**
     * Rebuilds a repository document from NeoLoad's collaboration storage: `team/` contains one
     * XML fragment per element (vus/<path>.xml, vus/<path>/actions-container/<element>.xml,
     * populations/, servers/, variables/...), using the same elements and uid references as
     * repository.xml. Every fragment is parsed and appended under a single `<repository>` root.
     */
    private fun loadFromTeamDir(teamDir: Path, ctx: ParserContext): Document? {
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            factory.setFeature("http://xml.org/sax/features/validation", false)
            val builder = factory.newDocumentBuilder()
            val doc = builder.newDocument()
            val root = doc.createElement("repository")
            doc.appendChild(root)
            var files = 0
            Files.walk(teamDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".xml", ignoreCase = true) }
                    .filter { path -> teamDir.relativize(path).none { it.toString() in TEAM_SKIPPED_DIRS } }
                    .sorted()
                    .forEach { path ->
                        try {
                            // A fragment may hold several top-level elements (an http-page followed by
                            // its http-actions): parse it wrapped in a synthetic root, keep every element
                            for (element in parseFragment(builder, path)) {
                                root.appendChild(doc.importNode(element, true))
                            }
                            files++
                        } catch (e: Exception) {
                            ctx.warn("team/${teamDir.relativize(path)}: cannot be read (${e.message})")
                        }
                    }
            }
            if (files == 0) {
                ctx.warn("No element found under $teamDir")
                return null
            }
            doc
        } catch (e: Exception) {
            ctx.warn("Failed to read the team/ directory: ${e.message}")
            null
        }
    }

    private fun loadFromZip(zipPath: Path, ctx: ParserContext): Document? {
        return try {
            ZipFile(zipPath.toFile()).use { zip ->
                val entry = zip.getEntry("repository.xml") ?: run {
                    ctx.warn("repository.xml not found in config.zip")
                    return null
                }
                val factory = DocumentBuilderFactory.newInstance()
                // Disable DTD validation (the DTD is inline and may cause issues)
                factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                factory.setFeature("http://xml.org/sax/features/validation", false)
                val builder = factory.newDocumentBuilder()
                builder.parse(zip.getInputStream(entry))
            }
        } catch (e: Exception) {
            ctx.warn("Failed to parse config.zip: ${e.message}")
            null
        }
    }

    private fun loadFromFile(xmlPath: Path, ctx: ParserContext): Document? {
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            factory.setFeature("http://xml.org/sax/features/validation", false)
            val builder = factory.newDocumentBuilder()
            builder.parse(xmlPath.toFile())
        } catch (e: Exception) {
            ctx.warn("Failed to parse repository.xml: ${e.message}")
            null
        }
    }

    private fun readProjectName(projectDir: Path): String {
        val nlpFiles = projectDir.toFile().listFiles { f -> f.extension == "nlp" }
        val nlpFile = nlpFiles?.firstOrNull() ?: return projectDir.name
        return try {
            val props = java.util.Properties()
            nlpFile.inputStream().use { props.load(it) }
            props.getProperty("project.name", projectDir.name)
        } catch (e: Exception) {
            projectDir.name
        }
    }

    // --- UID Index ---

    private fun buildUidIndex(doc: Document): Map<String, Element> {
        val index = mutableMapOf<String, Element>()
        val root = doc.documentElement
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element) {
                val uid = node.getAttribute("uid")
                if (uid.isNotEmpty()) {
                    index[uid] = node
                }
            }
        }
        return index
    }

    // --- Server Parsing ---

    private fun parseServers(doc: Document, ctx: ParserContext): List<Server> {
        val elements = doc.getElementsByTagName("http-server")
        return (0 until elements.length).mapNotNull { i ->
            val el = elements.item(i) as Element
            val uid = el.getAttribute("uid")
            val hostname = el.getAttribute("hostname")
            if (hostname.isEmpty()) return@mapNotNull null

            val ssl = el.getAttribute("ssl") == "true"
            val port = el.getAttribute("port").toIntOrNull()

            // Parse auth
            val authElements = el.getElementsByTagName("authorization")
            val basicAuth = if (authElements.length > 0) {
                val authEl = authElements.item(0) as Element
                if (authEl.getAttribute("scheme") == "Basic") {
                    BasicAuthentication(
                        login = authEl.getAttribute("userName"),
                        password = authEl.getAttribute("password"),
                        realm = authEl.getAttribute("realm").ifEmpty { null },
                    )
                } else null
            } else null

            Server(
                name = uid.ifEmpty { hostname },
                host = hostname,
                scheme = if (ssl) "https" else "http",
                port = port,
                basicAuthentication = basicAuth,
            )
        }
    }

    // --- Variable Parsing ---

    private fun parseVariables(doc: Document, ctx: ParserContext): List<Variable> {
        val variables = mutableListOf<Variable>()

        // Constant variables
        forEachElement(doc, "variable-constant") { el ->
            variables.add(ConstantVariable(
                name = el.getAttribute("name"),
                value = el.getAttribute("constantValue"),
                description = getDescriptionText(el),
                changePolicy = policyFromInt(el.getAttribute("policy")),
                scope = rangeToScope(el.getAttribute("range")),
            ))
        }

        // File variables
        forEachElement(doc, "variable-file") { el ->
            val columns = columnsByNumber(el)
            variables.add(FileVariable(
                name = el.getAttribute("name"),
                path = el.getAttribute("filename"),
                columnNames = columns,
                delimiter = el.getAttribute("delimiters").ifEmpty { "," },
                isFirstLineHeader = el.getAttribute("useFirstLine") == "true",
                startFromLine = el.getAttribute("offset").toIntOrNull() ?: 1,
                order = if (el.getAttribute("order") == "2") FileOrder.RANDOM else FileOrder.SEQUENTIAL,
                description = getDescriptionText(el),
                changePolicy = policyFromInt(el.getAttribute("policy")),
                scope = rangeToScope(el.getAttribute("range")),
            ))
        }

        // Password variables: the encrypted value is never read; the script takes it from the environment
        forEachElement(doc, "variable-password") { el ->
            variables.add(PasswordVariable(
                name = el.getAttribute("name"),
                description = getDescriptionText(el),
                changePolicy = policyFromInt(el.getAttribute("policy")),
                scope = rangeToScope(el.getAttribute("range")),
            ))
        }

        // List variables (inline table; NeoLoad stores the rows as a Java-serialized String[][])
        forEachElement(doc, "variable-list") { el ->
            val columns = columnsByNumber(el)
            val valuesEl = el.getElementsByTagName("values").item(0)
            val rows = valuesEl?.textContent?.trim()?.let { decodeSerializedRows(it) } ?: emptyList()
            if (valuesEl != null && rows.isEmpty()) {
                ctx.warn("List variable '${el.getAttribute("name")}': values could not be decoded")
            }
            variables.add(ListVariable(
                name = el.getAttribute("name"),
                columnNames = columns.ifEmpty { listOf("value") },
                rows = rows,
                order = if (el.getAttribute("order") == "2") FileOrder.RANDOM else FileOrder.SEQUENTIAL,
                description = getDescriptionText(el),
                changePolicy = policyFromInt(el.getAttribute("policy")),
                scope = rangeToScope(el.getAttribute("range")),
            ))
        }

        // Counter variables
        forEachElement(doc, "variable-counter") { el ->
            variables.add(CounterVariable(
                name = el.getAttribute("name"),
                // NeoLoad 2024+ writes starting/max/inc; older exports used startValue/maxValue/increment
                start = (el.getAttribute("starting").ifEmpty { el.getAttribute("startValue") }).toIntOrNull() ?: 1,
                end = (el.getAttribute("max").ifEmpty { el.getAttribute("maxValue") }).toIntOrNull() ?: Int.MAX_VALUE,
                increment = (el.getAttribute("inc").ifEmpty { el.getAttribute("increment") }).toIntOrNull() ?: 1,
                changePolicy = policyFromInt(el.getAttribute("policy")),
            ))
        }

        // Random number variables
        forEachElement(doc, "variable-random-number") { el ->
            variables.add(RandomNumberVariable(
                name = el.getAttribute("name"),
                min = el.getAttribute("min-value").toIntOrNull() ?: 0,
                max = el.getAttribute("max-value").toIntOrNull() ?: 100,
                changePolicy = policyFromInt(el.getAttribute("policy")),
            ))
        }

        // JavaScript variables
        forEachElement(doc, "variable-javascript") { el ->
            val scriptElements = el.getElementsByTagName("script")
            val script = if (scriptElements.length > 0) {
                (scriptElements.item(0) as Element).getAttribute("content")
            } else ""
            variables.add(JavaScriptVariable(
                name = el.getAttribute("name"),
                script = script,
                changePolicy = policyFromInt(el.getAttribute("policy")),
            ))
        }

        // Current date variables → mapped as JavaScript variables
        forEachElement(doc, "variable-currentdate") { el ->
            val pattern = el.getAttribute("pattern")
            val incType = el.getAttribute("inc-type").toIntOrNull() ?: 0
            val incValue = el.getAttribute("inc-value").toIntOrNull() ?: 0
            val jsScript = generateDateScript(pattern, incType, incValue)
            variables.add(JavaScriptVariable(
                name = el.getAttribute("name"),
                script = jsScript,
                description = "Date variable: $pattern (offset: $incValue)",
                changePolicy = policyFromInt(el.getAttribute("policy")),
            ))
        }

        return variables
    }

    // --- User Path Parsing ---

    private fun parseUserPaths(doc: Document, uidIndex: Map<String, Element>, ctx: ParserContext): List<UserPath> {
        val elements = doc.getElementsByTagName("virtual-user")
        return (0 until elements.length).mapNotNull { i ->
            val el = elements.item(i) as Element
            val name = el.getAttribute("uid")
            if (name.isEmpty()) return@mapNotNull null

            ctx.withLocation("UserPath[$name]") {
                // Parse think time policy
                val ttPolicy = el.getElementsByTagName("thinktime-policy")
                val thinkTimeMs = if (ttPolicy.length > 0) {
                    (ttPolicy.item(0) as Element).getAttribute("thinktimeValue").toIntOrNull()
                } else null

                UserPath(
                    name = name,
                    userSession = if (el.getAttribute("type") == "LEGACY") UserSession.RESET_AUTO else UserSession.RESET_ON,
                    init = parseContainerElement(el, "init-container", uidIndex, ctx),
                    actions = parseContainerElement(el, "actions-container", uidIndex, ctx) ?: Container(),
                    end = parseContainerElement(el, "end-container", uidIndex, ctx),
                )
            }
        }
    }

    private fun parseContainerElement(
        parent: Element,
        tagName: String,
        uidIndex: Map<String, Element>,
        ctx: ParserContext,
    ): Container? {
        val containers = parent.getElementsByTagName(tagName)
        if (containers.length == 0) return null
        val containerEl = containers.item(0) as Element

        val steps = resolveEmbeddedActions(containerEl, uidIndex, ctx)
        return Container(steps = steps, pacing = parsePacing(containerEl, ctx))
    }

    /**
     * Pacing of a container (in seconds): `MODE_NO_PACING`, `MODE_PACING_SIMPLE` (pacingValue) or a random
     * pacing between pacingStart and pacingEnd. Disabled pacing keeps its value in the XML: it is ignored.
     */
    internal fun parsePacing(el: Element, ctx: ParserContext): Pacing? {
        val mode = el.getAttribute("pacingMode")
        if (mode.isEmpty() || mode == "MODE_NO_PACING") return null
        fun seconds(attr: String) = el.getAttribute(attr).replace(',', '.').toDoubleOrNull()
        return when {
            mode == "MODE_PACING_SIMPLE" -> seconds("pacingValue")?.takeIf { it > 0 }?.let { Pacing(it) }
            mode.contains("RANGE") || mode.contains("RANDOM") -> {
                val start = seconds("pacingStart") ?: 0.0
                val end = seconds("pacingEnd") ?: 0.0
                if (end > 0) Pacing(minOf(start, end), maxOf(start, end)) else null
            }
            else -> {
                ctx.warn("Pacing mode '$mode' not supported: no pacing in k6")
                null
            }
        }
    }

    /**
     * Resolves embedded action references to actual Step objects.
     * This is the core of the UID-based linking system.
     */
    private fun resolveEmbeddedActions(
        containerEl: Element,
        uidIndex: Map<String, Element>,
        ctx: ParserContext,
    ): List<Step> {
        val steps = mutableListOf<Step>()

        // Collect UIDs from weighted-embedded-action and embedded-action
        val uids = mutableListOf<String>()

        val weightedActions = containerEl.childNodes
        for (j in 0 until weightedActions.length) {
            val node = weightedActions.item(j)
            if (node is Element) {
                when (node.tagName) {
                    "weighted-embedded-action" -> uids.add(node.getAttribute("uid"))
                    "embedded-action" -> uids.add(node.textContent.trim())
                }
            }
        }

        for (uid in uids) {
            val element = uidIndex[uid]
            if (element == null) {
                ctx.warn("Referenced element not found: $uid")
                continue
            }
            val step = parseElement(element, uidIndex, ctx)
            if (step != null) steps.add(step)
        }

        return steps
    }

    /**
     * Parses any element by its tag name into the appropriate Step type.
     */
    private fun parseElement(el: Element, uidIndex: Map<String, Element>, ctx: ParserContext): Step? {
        // Elements disabled in NeoLoad (enabled="false") are not executed: skip them
        if (el.getAttribute("enabled") == "false") {
            ctx.disabledElements++
            return null
        }
        return when (el.tagName) {
            "http-action", "http-dynamic-resources-action", "http-soap-action" ->
                parseHttpAction(el, ctx)

            "http-page" ->
                parseHttpPage(el, uidIndex, ctx)

            "basic-logical-action-container", "random-logical-action-container" ->
                parseLogicalContainer(el, uidIndex, ctx)

            "delay-action" ->
                parseDelayAction(el)

            "js-action" ->
                parseJsAction(el, ctx.projectDir)

            "if-action" ->
                parseIfAction(el, uidIndex, ctx)

            "loop-action" ->
                parseLoopAction(el, uidIndex, ctx)

            "while-action" ->
                parseWhileAction(el, uidIndex, ctx)

            "try-action" ->
                parseTryAction(el, uidIndex, ctx)

            // GoToNext / Stop Virtual User: jumps out of the iteration (K6Generator throws them up to it, see FlowJump);
            // `script` is what the other generators (Playwright) still play
            "gotonext-action" -> {
                JavaScriptStep(name = el.getAttribute("name").ifBlank { "GoToNextIteration" },
                    script = "return; // GoToNext: skip to next iteration", flow = FlowJump.GOTO_NEXT)
            }

            "stopvu-action" -> {
                JavaScriptStep(name = el.getAttribute("name").ifBlank { "StopVU" },
                    script = "return; // StopVU: stop virtual user execution",
                    flow = if (el.getAttribute("startNewVu").equals("true", ignoreCase = true)) FlowJump.NEW_VU else FlowJump.STOP_VU)
            }

            "custom-action" -> {
                parseCustomAction(el, ctx)
            }

            // WebSocket actions: channel (connection) and message (send on a channel) → k6/websockets (WebSocketGenerator)
            "websocket-channel-action", "websocket-action", "push-message" -> {
                val type = when (el.tagName) {
                    "websocket-channel-action" -> "WebSocket channel"
                    "websocket-action" -> "WebSocket message"
                    else -> "WebSocket push message"
                }
                val params = linkedMapOf<String, String>()
                el.getAttribute("uid").takeIf { it.isNotEmpty() }?.let { params["uid"] = it }
                el.getAttribute("path").takeIf { it.isNotEmpty() }?.let { params["path"] = it }
                el.getAttribute("websocket-body-type").takeIf { it.isNotEmpty() }?.let { params["bodyType"] = it }
                val headers = mutableListOf<String>()
                forEachChildElement(el, "header") { h -> headers += h.getAttribute("name") + ": " + h.getAttribute("value") }
                if (headers.isNotEmpty()) params["headers"] = headers.joinToString("\n")
                el.getAttribute("serverUid").takeIf { it.isNotEmpty() }?.let { params["server"] = it }
                el.getAttribute("websocket-channel-uid").takeIf { it.isNotEmpty() }?.let { params["channel"] = it }
                el.getAttribute("synchronous-type").takeIf { it.isNotEmpty() }?.let { params["mode"] = it }
                getChildText(el, "binaryPostContentBase64")?.let { b64 ->
                    runCatching { String(java.util.Base64.getMimeDecoder().decode(b64.trim()), Charsets.UTF_8) }.getOrNull()
                        ?.let { params["body"] = it }
                }
                forEachChildElement(el, "variable-extractor") { ex -> params["extracts"] = (params["extracts"]?.let { "$it, " } ?: "") + ex.getAttribute("name") }
                if (el.tagName == "push-message" || params.containsKey("extracts"))
                    ctx.warn("$type '${el.getAttribute("name")}': push messages and WebSocket extractors are not converted to k6 (k6/websockets)")
                CustomActionStep(type = type, name = el.getAttribute("name").ifEmpty { type }, parameters = params)
            }

            "fork-action" -> {
                // Fork = parallel execution. K6 doesn't support true threads, convert to sequential.
                ctx.warn("Fork action converted to sequential execution (K6 has no thread support)")
                val steps = resolveEmbeddedActions(el, uidIndex, ctx)
                TransactionStep(Transaction(
                    name = el.getAttribute("name").ifEmpty { "parallel (sequential)" },
                    description = "Originally a fork/parallel block. Converted to sequential.",
                    steps = steps,
                ))
            }

            "variable-modifier-action" -> {
                val varName = el.getAttribute("variableName")
                val value = el.getAttribute("variableValue")
                if (varName.isNotEmpty()) {
                    JavaScriptStep(
                        name = "Set $varName",
                        script = "ctx.${com.neotys.k6.transform.SanitizeName.toJsIdentifier(varName)} = '${value.replace("'", "\\'")}';",
                    )
                } else null
            }

            "wait-until-action" -> {
                // Wait-until = poll until condition met. Convert to a comment/sleep.
                val conditions = parseConditions(el)
                val condStr = conditions.joinToString(" && ") { "${it.operand1} ${it.operator} ${it.operand2 ?: ""}" }
                JavaScriptStep(
                    name = "WaitUntil",
                    script = "// WaitUntil: $condStr\nsleep(1); // Polling not supported in K6, using fixed wait",
                )
            }

            "rdv-action" -> {
                // Rendezvous point = synchronization. K6 has no equivalent.
                JavaScriptStep(
                    name = "Rendezvous",
                    script = "// Rendezvous point '${el.getAttribute("name")}' — K6 has no equivalent, all VUs run independently",
                )
            }

            else -> {
                ctx.warn("Unknown element type: ${el.tagName}")
                null
            }
        }
    }

    /**
     * Parses Kafka, SQL and other custom (advanced) actions.
     */
    private fun parseCustomAction(el: Element, ctx: ParserContext): Step {
        val name = el.getAttribute("name")
        val actionType = el.getAttribute("actionType").ifEmpty { "custom" }

        // Collect parameters; encrypted ones (passwords) are listed but their value is unusable
        val params = linkedMapOf<String, String>()
        val encrypted = mutableSetOf<String>()
        forEachChildElement(el, "custom-action-parameter") { paramEl ->
            val pName = paramEl.getAttribute("name")
            if (pName.isNotEmpty()) params[pName] = paramEl.getAttribute("value")
        }
        forEachChildElement(el, "encrypted-custom-action-parameter") { paramEl ->
            val pName = paramEl.getAttribute("name")
            if (pName.isNotEmpty()) {
                params[pName] = ""
                encrypted.add(pName)
            }
        }

        val normalizedType = actionType.trim().lowercase().replace(Regex("\\s+"), " ")
        if (actionType.startsWith("Sap") && actionType.length > 3 && actionType[3].isUpperCase()) {
            // SAP GUI advanced action (neotys-sap-gui-actions): converted with xk6-sapgui
            return SapStep(
                action = actionType.removePrefix("Sap"),
                name = name.ifEmpty { actionType },
                parameters = params.filterKeys { it !in encrypted },
                encrypted = encrypted,
                uid = el.getAttribute("uid").ifEmpty { null },
                screenshot = getChildText(el, "screenshotFileDescription"),
                recordedResponse = getChildText(el, "responsePageFileDescription"),
            )
        }
        return when {
            actionType == "KafkaSendAction" -> parseKafkaSendAction(name, params, ctx)
            normalizedType == "sql connection" || normalizedType == "sql connexion" -> parseSqlConnection(name, params, encrypted, ctx)
            normalizedType == "sql" || normalizedType == "sql statement" -> parseSqlStatement(name, params, ctx)
            normalizedType == "sql disconnection" || normalizedType == "sql deconnexion" || normalizedType == "sql déconnexion" ->
                SqlDisconnectionStep(name = name, connectionName = params["connectionName"]?.trim().orEmpty())
            else -> {
                ctx.warn("Custom action '$name' ($actionType) not convertible to K6")
                CustomActionStep(type = actionType, name = name, parameters = params)
            }
        }
    }

    private fun parseKafkaSendAction(name: String, params: Map<String, String>, ctx: ParserContext): Step {
        val topic = params["topic"]?.trim()?.ifEmpty { null } ?: "unknown-topic"
        val bootstrapServers = params["bootstrap.servers"]?.trim()?.ifEmpty { null } ?: "localhost:9092"
        val key = params["key"]?.takeIf { it.isNotEmpty() }
        val value = params["value"] ?: ""

        // sasl.jaas.config = org.apache...PlainLoginModule required username="u" password="p";
        val jaas = params["sasl.jaas.config"] ?: ""
        val saslUser = Regex("username\\s*=\\s*\"([^\"]*)\"").find(jaas)?.groupValues?.get(1)
            ?: params["sasl.username"]?.takeIf { it.isNotEmpty() }
        val saslPassword = Regex("password\\s*=\\s*\"([^\"]*)\"").find(jaas)?.groupValues?.get(1)
            ?: params["sasl.password"]?.takeIf { it.isNotEmpty() }
        // Confluent registry credentials: basic.auth.user.info = "user:password"
        val registryUser = params["basic.auth.user.info"]?.substringBefore(':')?.trim()?.ifEmpty { null }

        val step = KafkaSendStep(
            name = name,
            topic = topic,
            bootstrapServers = bootstrapServers,
            key = key,
            value = value,
            headers = parseKafkaHeaders(params["headers"]),
            keySerializer = params["key.serializer"]?.trim()?.ifEmpty { null },
            valueSerializer = params["value.serializer"]?.trim()?.ifEmpty { null },
            schemaRegistryUrl = params["schema.registry.url"]?.trim()?.ifEmpty { null },
            keySchema = params["key.schema"]?.trim()?.ifEmpty { null },
            valueSchema = params["value.schema"]?.trim()?.ifEmpty { null },
            securityProtocol = params["security.protocol"]?.trim()?.ifEmpty { null },
            saslMechanism = params["sasl.mechanism"]?.trim()?.ifEmpty { null },
            saslUsername = saslUser,
            saslPassword = saslPassword,
            schemaRegistryUser = registryUser,
            sslTruststoreLocation = params["ssl.truststore.location"]?.trim()?.ifEmpty { null },
            acks = params["acks"]?.trim()?.ifEmpty { null },
            compressionType = params["compression.type"]?.trim()?.ifEmpty { null },
            properties = params.filterKeys { it != "value" },
        )

        ctx.warn(
            "Kafka action '$name' → topic '$topic'. Requires a k6 binary built with " +
                "xk6-kafka v2.1.0 (CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0)."
        )
        if (step.usesAvroValue || step.usesAvroKey) {
            ctx.warn("Kafka action '$name': Avro serialization — the schema is fetched from the registry at runtime (subject '${step.valueSchema ?: "$topic-value"}')")
        }
        if (step.sslTruststoreLocation != null) {
            ctx.warn("Kafka action '$name': JKS truststore '${step.sslTruststoreLocation}' must be exported to PEM for k6 (KAFKA_CA_PEM)")
        }
        return step
    }

    /** NeoLoad headers format: 'Key=Value,Key=Value' where '=' and ',' can be escaped with a backslash. */
    internal fun parseKafkaHeaders(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        val key = StringBuilder()
        val value = StringBuilder()
        var inValue = false
        fun flush() {
            if (key.isNotBlank()) result[key.toString().trim()] = value.toString()
            key.setLength(0); value.setLength(0); inValue = false
        }
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '\\' && i + 1 < raw.length -> { (if (inValue) value else key).append(raw[i + 1]); i++ }
                c == ',' -> flush()
                c == '=' && !inValue -> inValue = true
                else -> (if (inValue) value else key).append(c)
            }
            i++
        }
        flush()
        return result
    }

    private fun parseSqlConnection(name: String, params: Map<String, String>, encrypted: Set<String>, ctx: ParserContext): Step {
        val connectionName = params["connectionName"]?.trim().orEmpty().ifEmpty { "default" }
        val url = params["connectionURL"]?.trim().orEmpty()
        if (url.isEmpty()) ctx.warn("SQL connection '$name' ($connectionName): missing connectionURL")
        val extra = params.filterKeys { k ->
            k.startsWith("connection.") && k != "connection.user" && k != "connection.password"
        }.mapKeys { it.key.removePrefix("connection.") }
        val step = SqlConnectionStep(
            name = name,
            connectionName = connectionName,
            connectionUrl = url,
            user = params["connection.user"]?.takeIf { it.isNotEmpty() },
            password = params["connection.password"]?.takeIf { it.isNotEmpty() && "connection.password" !in encrypted },
            passwordEncrypted = "connection.password" in encrypted,
            driverClassName = params["driverClassName"]?.trim()?.ifEmpty { null },
            autoCommit = params["autoCommit"]?.trim()?.lowercase()?.let { if (it == "true") true else if (it == "false") false else null },
            properties = extra,
        )
        ctx.warn(
            "SQL connection '$connectionName' → xk6-sql. Requires a k6 binary built with " +
                "xk6-sql and the matching driver (xk6 build --with github.com/grafana/xk6-sql@latest --with github.com/grafana/xk6-sql-driver-<driver>@latest)."
        )
        return step
    }

    private fun parseSqlStatement(name: String, params: Map<String, String>, ctx: ParserContext): Step {
        val statement = params["sqlStatement"] ?: ""
        if (statement.isBlank()) ctx.warn("SQL action '$name': empty sqlStatement")
        return SqlStatementStep(
            name = name,
            connectionName = params["connectionName"]?.trim().orEmpty().ifEmpty { "default" },
            type = SqlStatementType.fromString(params["type"]),
            statement = statement,
            variableName = params["variableName"]?.trim()?.ifEmpty { null },
            includeQueryResults = params["includeQueryResults"]?.trim()?.equals("false", ignoreCase = true) != true,
            batchSize = params["batchSize"]?.trim()?.toIntOrNull(),
            autoCommit = params["autoCommit"]?.trim()?.lowercase()?.let { if (it == "true") true else if (it == "false") false else null },
        )
    }

    // --- HTTP Action ---

    private fun parseHttpAction(el: Element, ctx: ParserContext): Step {
        val method = el.getAttribute("method").ifEmpty { "GET" }
        val path = el.getAttribute("path")
        val name = el.getAttribute("name")
        val serverUid = el.getAttribute("serverUid")

        // Headers
        val headers = mutableListOf<Header>()
        forEachChildElement(el, "header") { headerEl ->
            headers.add(Header(
                name = headerEl.getAttribute("name"),
                value = headerEl.getAttribute("value"),
            ))
        }

        // Determine content type from headers
        val contentType = headers.find { it.name.equals("Content-Type", ignoreCase = true) }?.value
            ?: el.getAttribute("contentType")

        // Body
        val body = extractBody(el)

        // <parameter>: form body of a POST/PUT/PATCH (postType 1), URL parameters for any other request
        val params = mutableListOf<Pair<String, String>>()
        val paramDefs = mutableListOf<FormParam>()
        forEachChildElement(el, "parameter") { paramEl ->
            params.add(paramEl.getAttribute("name") to paramEl.getAttribute("value"))
            paramDefs.add(FormParam(
                name = paramEl.getAttribute("name"),
                value = paramEl.getAttribute("value"),
                encodeName = paramEl.getAttribute("encodeName") != "false",
                encodeValue = paramEl.getAttribute("encodeValue") != "false",
                separator = if (paramEl.hasAttribute("separator")) paramEl.getAttribute("separator") else "=",
            ))
        }

        // <urlPostParameter>: URL parameters of a request that has a body (POST/PUT…), e.g. ?sentry_key=…
        val urlParams = mutableListOf<Pair<String, String>>()
        forEachChildElement(el, "urlPostParameter") { paramEl ->
            urlParams.add(paramEl.getAttribute("name") to paramEl.getAttribute("value"))
        }

        val bodyMethod = method.uppercase() in setOf("POST", "PUT", "PATCH") && el.getAttribute("postType") != "6"
        val queryParams = if (bodyMethod) urlParams else params + urlParams
        val formParams = if (bodyMethod) params else emptyList()

        // Build URL with query params
        val url = if (queryParams.isNotEmpty()) {
            val queryString = queryParams.joinToString("&") { "${it.first}=${it.second}" }
            if (path.contains("?")) "$path&$queryString" else "$path?$queryString"
        } else {
            path
        }

        // Form request (postType 1): NeoLoad builds the body from its <parameter> elements, which carry the
        // variables (`SAMLRequest=${Var_SAMLRequest}`). A <binaryPostContentBase64> next to them is only the
        // recorded raw form, with the values of the recording: replaying it would send stale values.
        val formBody = formParams.isNotEmpty() && (el.getAttribute("postType") == "1" || body == null)
        val finalBody = if (formBody) formParams.joinToString("&") { "${it.first}=${it.second}" } else body

        // Extractors
        val extractors = mutableListOf<Extractor>()
        forEachChildElement(el, "variable-extractor") { extEl ->
            parseExtractor(extEl)?.let { extractors.add(it) }
        }

        // Assertions
        val assertions = parseAssertions(el)

        return RequestStep(Request(
            name = name.ifEmpty { null },
            url = url,
            server = serverUid.ifEmpty { null },
            method = HttpMethod.fromString(method),
            headers = headers,
            body = finalBody,
            bodyType = BodyType.fromContentType(contentType),
            followRedirects = el.getAttribute("followRedirects") != "false",
            followsRedirect = el.getAttribute("actionType") == "2",
            recordedStatus = el.getAttribute("recordedResponseCode").toIntOrNull(),
            recordedResponseFile = getChildText(el, "responsePageFileDescription")?.trim()?.ifEmpty { null },
            recordedResponseHeaders = getChildText(el, "responseHeaders")?.trim()?.ifEmpty { null },
            uid = el.getAttribute("uid").ifEmpty { null },
            extractors = extractors,
            assertions = assertions,
            formParams = if (formBody) paramDefs else emptyList(),
            redirectOfUid = if (el.getAttribute("actionType") == "2") el.getAttribute("refererUid").ifEmpty { null } else null,
            recordedBody = if (formBody) body else null,
        ))
    }

    private fun extractBody(el: Element): String? {
        // Text post content
        val textContent = getChildText(el, "textPostContent")
        if (!textContent.isNullOrBlank()) return textContent

        // Binary post content (base64)
        val b64Content = getChildText(el, "binaryPostContentBase64")
        if (!b64Content.isNullOrBlank()) {
            return try {
                String(java.util.Base64.getDecoder().decode(b64Content.trim()))
            } catch (e: Exception) {
                null // Binary content, can't decode as string
            }
        }

        return null
    }

    // --- HTTP Page (Transaction) ---

    private fun parseHttpPage(el: Element, uidIndex: Map<String, Element>, ctx: ParserContext): Step {
        val name = el.getAttribute("name")
        val thinkTime = el.getAttribute("thinkTime")

        val steps = resolveEmbeddedActions(el, uidIndex, ctx)

        // Add think time as a delay step if present
        val allSteps = if (thinkTime.isNotEmpty() && thinkTime != "0") {
            steps + DelayStep(duration = "${thinkTime}ms")
        } else steps

        return TransactionStep(Transaction(
            name = name.ifEmpty { "Page" },
            steps = allSteps,
        ))
    }

    // --- Logical Container (Named group / Transaction) ---

    private fun parseLogicalContainer(el: Element, uidIndex: Map<String, Element>, ctx: ParserContext): Step {
        val name = el.getAttribute("name")
        val steps = resolveEmbeddedActions(el, uidIndex, ctx)

        return TransactionStep(Transaction(
            name = name.ifEmpty { "Container" },
            steps = steps,
        ))
    }

    // --- Flow Control ---

    private fun parseIfAction(el: Element, uidIndex: Map<String, Element>, ctx: ParserContext): Step {
        val thenSteps = parseInnerContainer(el, "then-container", uidIndex, ctx)
        val elseSteps = parseInnerContainer(el, "else-container", uidIndex, ctx)
        val conditions = parseConditions(el)

        return IfStep(IfThenElse(
            name = el.getAttribute("name").ifEmpty { null },
            conditions = conditions,
            match = MatchType.ALL,
            then = Container(steps = thenSteps),
            elseContainer = if (elseSteps.isNotEmpty()) Container(steps = elseSteps) else null,
        ))
    }

    private fun parseLoopAction(el: Element, uidIndex: Map<String, Element>, ctx: ParserContext): Step {
        // NeoLoad stores the iteration count in the "loop" attribute (older exports: loopCount/count)
        val count = el.getAttribute("loop").toIntOrNull()
            ?: el.getAttribute("loopCount").toIntOrNull()
            ?: el.getAttribute("count").toIntOrNull()
            ?: 1
        val steps = resolveEmbeddedActions(el, uidIndex, ctx)
        return LoopStep(Loop(
            name = el.getAttribute("name").ifEmpty { null },
            count = count,
            steps = steps,
        ))
    }

    private fun parseWhileAction(el: Element, uidIndex: Map<String, Element>, ctx: ParserContext): Step {
        val steps = resolveEmbeddedActions(el, uidIndex, ctx)
        val conditions = parseConditions(el)
        return WhileStep(WhileLoop(
            name = el.getAttribute("name").ifEmpty { null },
            conditions = conditions,
            steps = steps,
        ))
    }

    private fun parseTryAction(el: Element, uidIndex: Map<String, Element>, ctx: ParserContext): Step {
        // Try…Catch: the catch steps run when a try step fails (catch-errors / catch-assertions)
        fun own(tag: String): List<Step> {
            var found: Element? = null
            forEachChildElement(el, tag) { if (found == null) found = it }
            return found?.let { resolveEmbeddedActions(it, uidIndex, ctx) } ?: emptyList()
        }
        return TryStep(
            name = el.getAttribute("name").ifEmpty { null },
            steps = own("try-container"),
            catchSteps = own("catch-container"),
            catchErrors = el.getAttribute("catch-errors") != "false",
            catchAssertions = el.getAttribute("catch-assertions") == "true",
        )
    }

    private fun parseDelayAction(el: Element): Step {
        val duration = el.getAttribute("duration").ifEmpty { "1000" }
        return DelayStep(duration = "${duration}ms", name = el.getAttribute("name").ifEmpty { null })
    }

    private fun parseJsAction(el: Element, projectDir: java.nio.file.Path? = null): Step {
        val name = el.getAttribute("name")
        val filename = el.getAttribute("filename")

        // Try to read the JS file from the scripts/ directory
        var script = ""
        if (filename.isNotEmpty() && projectDir != null) {
            val jsFile = projectDir.resolve(filename)
            if (jsFile.toFile().exists()) {
                script = try {
                    jsFile.toFile().readText()
                        .removePrefix("\uFEFF") // Remove BOM
                } catch (e: Exception) {
                    ""
                }
            }
        }

        // Fallback to inline attributes
        if (script.isEmpty()) {
            script = el.getAttribute("jsCode").ifEmpty {
                el.getAttribute("content").ifEmpty { getDescriptionText(el) ?: "" }
            }
        }

        // Auto-convert NeoLoad JS patterns to K6 equivalents
        val convertedScript = convertNeoLoadJsToK6(script, name)
        val defined = Regex("""context\.variableManager\.setValue\(\s*"([^"]+)"""").findAll(script)
            .map { it.groupValues[1] }.distinct().toList()

        return JavaScriptStep(name = name.ifEmpty { null }, script = convertedScript, definedVariables = defined, originalScript = script)
    }

    /**
     * Converts NeoLoad JavaScript patterns to K6-compatible code.
     *
     * Handles common patterns:
     * - context.variableManager.getValue("X") → ctx.X
     * - context.variableManager.setValue("X", val) → ctx.X = val
     * - logger.info/debug/warn → console.log/warn
     * - StateToken decode (\xNN replacement)
     * - JSON.parse extraction
     */
    private fun convertNeoLoadJsToK6(script: String, name: String?): String {
        if (script.isBlank()) return script

        var converted = script
            // getValue → NeoLoad reference `${name}` (a template literal): the generator resolves it like
            // any other reference (extracted value, declared variable, file column, JS-defined variable)
            // and NeoLoad's getValue returns a string anyway
            .replace(Regex("""context\.variableManager\.getValue\(\s*"([^"]+)"\s*\)""")) { match ->
                "`\${${match.groupValues[1]}}`"
            }
            // setValue → ctx assignment
            .replace(Regex("""context\.variableManager\.setValue\("([^"]+)",\s*(.+?)\);""")) { match ->
                val varName = match.groupValues[1]
                val value = match.groupValues[2].trim()
                "ctx.${com.neotys.k6.transform.SanitizeName.toJsIdentifier(varName)} = $value;"
            }
            // logger → console
            .replace("logger.debug(", "console.log(")
            .replace("logger.info(", "console.log(")
            .replace("logger.warn(", "console.warn(")
            .replace("logger.error(", "console.error(")
            // Remove Java-specific code (BufferedReader, etc.) — keep the statement
            // syntactically valid even as an assignment RHS (var x = null; // NOTE...)
            .replace(Regex("""new\s+java\.\w+[\s\S]*?\.close\(\);"""), "null; // NOTE: Java file reading not supported in K6")

        return converted
    }

    // --- Inner Container ---

    private fun parseInnerContainer(parent: Element, tagName: String, uidIndex: Map<String, Element>, ctx: ParserContext): List<Step> {
        val containers = parent.getElementsByTagName(tagName)
        if (containers.length == 0) return emptyList()
        return resolveEmbeddedActions(containers.item(0) as Element, uidIndex, ctx)
    }

    // --- Conditions ---

    private fun parseConditions(el: Element): List<Condition> {
        val conditionsEl = el.getElementsByTagName("conditions")
        if (conditionsEl.length == 0) return emptyList()

        val conditions = mutableListOf<Condition>()
        val condElements = (conditionsEl.item(0) as Element).getElementsByTagName("condition")
        for (j in 0 until condElements.length) {
            val condEl = condElements.item(j) as Element
            conditions.add(Condition(
                operand1 = condEl.getAttribute("operand1"),
                operator = ConditionOperator.fromString(condEl.getAttribute("operator")),
                operand2 = condEl.getAttribute("operand2").ifEmpty { null },
            ))
        }
        return conditions
    }

    // --- Extractor ---

    private fun parseExtractor(el: Element): Extractor? {
        val name = el.getAttribute("name")
        if (name.isEmpty()) return null

        val regExp = el.getAttribute("regExp")
        val xpath = el.getAttribute("xpath")
        val extractType = el.getAttribute("extractType").toIntOrNull() ?: 0

        // Value decoding (NeoLoad "Decode" options): custom JavaScript decoder, HTML or URL decoding
        val jsDecoderText = getChildText(el, "jsDecoder")
        val decoder: Pair<DecodeType, String?>? = when {
            el.getAttribute("valueCustomEncoded") == "true" && !jsDecoderText.isNullOrBlank() -> DecodeType.CUSTOM to jsDecoderText
            el.getAttribute("valueHtmlEncoded") == "true" -> DecodeType.HTML to null
            el.getAttribute("valueUrlEncoded") == "true" -> DecodeType.URL to null
            else -> null
        }

        // NeoLoad extractType: 0=Headers, 1=Body, 2=Both, 3=XPath, 4=JSONPath, 5=RegExp, 6=Header name
        // JSONPath extractors store their expression in the "jsonpath" attribute
        val jsonpathAttr = el.getAttribute("jsonpath")
        val jsonpath: String? = if (jsonpathAttr.isNotEmpty()) {
            jsonpathAttr
        } else if (extractType == 4 || (regExp.isEmpty() && xpath.isEmpty())) {
            // Try to build from startsWithSimple/endsWithSimple for JSON
            val starts = el.getAttribute("startsWithSimple")
            if (starts.isNotEmpty()) "$.${starts.removeSuffix("\":").removeSuffix("\":")}" else null
        } else null

        return Extractor(
            name = name,
            from = when (extractType) {
                0 -> ExtractionSource.HEADER
                2 -> ExtractionSource.BOTH
                else -> ExtractionSource.BODY
            },
            regexp = regExp.ifEmpty { null }?.replace("&quot;", "\"")?.replace("&lt;", "<")?.replace("&gt;", ">"),
            xpath = xpath.ifEmpty { null },
            jsonpath = jsonpath,
            matchNumber = el.getAttribute("matchNumber").toIntOrNull() ?: 1,
            template = el.getAttribute("template").ifEmpty { null },
            defaultValue = el.getAttribute("defaultValue").ifEmpty { null }?.replace("&lt;", "<")?.replace("&gt;", ">"),
            extractOnce = el.getAttribute("extractOnce") == "true",
            throwAssertionError = el.getAttribute("assertionOnNoMatch") == "true",
            decode = decoder?.first,
            jsDecoder = decoder?.second,
            fromVariable = listOf("extractFromVarName", if (el.getAttribute("displayMode") == "1") "extractFromVarNameAdv" else "extractFromVarNameSimple")
                .map { el.getAttribute(it).trim() }.firstOrNull { it.isNotEmpty() }
                ?.removePrefix("\${")?.removeSuffix("}"),
        )
    }

    // --- Assertions ---

    private fun parseAssertions(el: Element): List<Assertion> {
        val assertionsEl = el.getElementsByTagName("assertions")
        if (assertionsEl.length == 0) return emptyList()

        val assertions = mutableListOf<Assertion>()
        val parent = assertionsEl.item(0) as Element

        forEachChildElement(parent, "assertion-content") { assertEl ->
            // NeoLoad stores the expected text in the "pattern" attribute (notType = negation)
            val content = assertEl.getAttribute("pattern").ifEmpty { assertEl.textContent.trim() }
            val negate = assertEl.getAttribute("notType") == "true" || assertEl.getAttribute("not") == "true"
            if (content.isNotEmpty()) {
                assertions.add(Assertion(
                    name = assertEl.getAttribute("name").ifEmpty { null },
                    contains = content,
                    not = negate,
                ))
            }
        }

        forEachChildElement(parent, "assertion-response") { assertEl ->
            val testStrings = assertEl.getElementsByTagName("testString")
            for (k in 0 until testStrings.length) {
                val testStr = testStrings.item(k).textContent.trim()
                if (testStr.isNotEmpty()) {
                    assertions.add(Assertion(contains = testStr))
                }
            }
        }

        return assertions
    }

    // --- Populations ---

    private fun parsePopulations(doc: Document, ctx: ParserContext): List<Population> {
        val elements = doc.getElementsByTagName("population")
        return (0 until elements.length).mapNotNull { i ->
            val el = elements.item(i) as Element
            val name = el.getAttribute("name").ifEmpty { el.getAttribute("uid") }
            if (name.isEmpty()) return@mapNotNull null

            val splits = mutableListOf<PopulationUserPath>()
            forEachChildElement(el, "split") { splitEl ->
                // NeoLoad uses virtualUserUid (native XML) or virtualUser (older format)
                val vuName = splitEl.getAttribute("virtualUserUid").ifEmpty {
                    splitEl.getAttribute("virtualUser")
                }
                // NeoLoad uses factor (native XML) or percentage (older format)
                val pct = splitEl.getAttribute("factor").toDoubleOrNull()
                    ?: splitEl.getAttribute("percentage").toDoubleOrNull()
                    ?: 100.0
                if (vuName.isNotEmpty()) {
                    splits.add(PopulationUserPath(name = vuName, distribution = pct))
                }
            }

            Population(name = name, userPaths = splits)
        }
    }

    // --- Scenario XML Parsing (scenario.xml from config.zip) ---

    /**
     * Parses scenario.xml from config.zip to extract scenario definitions
     * with their population load policies (constant, rampup, peaks, custom).
     */
    private fun parseScenarioXml(storage: Storage, ctx: ParserContext): List<Scenario> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        factory.setFeature("http://xml.org/sax/features/validation", false)
        val builder = factory.newDocumentBuilder()

        val doc: Document = when (storage) {
            is Storage.Zip -> try {
                ZipFile(storage.zip.toFile()).use { zip ->
                    val entry = zip.getEntry("scenario.xml") ?: return emptyList()
                    builder.parse(zip.getInputStream(entry))
                }
            } catch (e: Exception) {
                ctx.warn("Failed to parse scenario.xml: ${e.message}")
                return emptyList()
            }
            is Storage.Directory -> {
                val file = storage.dir.resolve("scenario.xml")
                if (!file.exists()) return emptyList()
                try {
                    builder.parse(file.toFile())
                } catch (e: Exception) {
                    ctx.warn("Failed to parse scenario.xml: ${e.message}")
                    return emptyList()
                }
            }
            // Collaboration storage: team/scenarios/<name>.xml, one <scenario> per file
            is Storage.Team -> {
                val teamScenarios = storage.teamDir.resolve("scenarios")
                if (!Files.isDirectory(teamScenarios)) return emptyList()
                val merged = builder.newDocument()
                val root = merged.createElement("scenarios")
                merged.appendChild(root)
                Files.list(teamScenarios).use { stream ->
                    stream.filter { it.fileName.toString().endsWith(".xml", ignoreCase = true) }.sorted().forEach { path ->
                        try {
                            for (element in parseFragment(builder, path)) root.appendChild(merged.importNode(element, true))
                        } catch (e: Exception) {
                            ctx.warn("team/scenarios/${path.fileName}: cannot be read (${e.message})")
                        }
                    }
                }
                merged
            }
        }

        val scenarios = mutableListOf<Scenario>()
        forEachElement(doc, "scenario") { scenarioEl ->
            val uid = scenarioEl.getAttribute("uid")
            if (uid.isEmpty()) return@forEachElement

            val slaProfileName = scenarioEl.getAttribute("slaProfileName").ifEmpty { null }
            val description = getDescriptionText(scenarioEl)

            val populationPolicies = mutableListOf<PopulationPolicy>()
            forEachChildElement(scenarioEl, "population-policy") { popEl ->
                val popName = popEl.getAttribute("name")
                if (popName.isEmpty()) return@forEachChildElement

                val durationPolicy = parseDurationPolicyEntry(popEl)
                val loadPolicy = parseVolumePolicy(popEl, ctx)
                var startDelay: String? = null
                var stopDelay: String? = null
                forEachChildElement(popEl, "start-stop-policy-entry") { el ->
                    startDelay = el.getAttribute("start-delay").toLongOrNull()?.takeIf { it > 0 }?.let { formatMillis(it) }
                    stopDelay = el.getAttribute("stop-delay").toLongOrNull()?.takeIf { it > 0 }?.let { formatMillis(it) }
                }

                if (loadPolicy != null) {
                    populationPolicies.add(PopulationPolicy(
                        name = popName,
                        loadPolicy = loadPolicy,
                        duration = (durationPolicy as? ByTime)?.duration,
                        durationPolicy = durationPolicy,
                        startDelay = startDelay,
                        stopDelay = stopDelay,
                    ))
                }
            }

            scenarios.add(Scenario(
                name = uid,
                description = description,
                slaProfile = slaProfileName,
                populations = populationPolicies,
            ))
        }

        return scenarios
    }

    /**
     * Parses duration-policy-entry from a population-policy element, as NeoLoad 2024+ writes it:
     * type 0 = "No limit (stop manually)", 1 = "By iteration" (iterations attr),
     * 2 = "By time" (time attr, timeUnit 0 = seconds, 1 = minutes, 2 = hours).
     * A 5-minute population is written time="300" timeUnit="0" type="2".
     */
    private fun parseDurationPolicyEntry(popEl: Element): DurationPolicy {
        var result: DurationPolicy = NoLimit
        forEachChildElement(popEl, "duration-policy-entry") { durationEl ->
            when (durationEl.getAttribute("type")) {
                "1" -> result = ByIterations(durationEl.getAttribute("iterations").toIntOrNull()?.coerceAtLeast(1) ?: 1)
                "2" -> {
                    val timeValue = durationEl.getAttribute("time").toLongOrNull() ?: 0
                    val seconds = when (durationEl.getAttribute("timeUnit")) {
                        "1" -> timeValue * 60
                        "2" -> timeValue * 3600
                        else -> timeValue
                    }
                    result = ByTime(formatSeconds(seconds))
                }
                else -> result = NoLimit
            }
        }
        return result
    }

    /** Backward-compatible helper: the duration of a "By time" policy, else null. */
    private fun parseDurationPolicy(popEl: Element): String? = (parseDurationPolicyEntry(popEl) as? ByTime)?.duration

    private fun formatSeconds(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val sec = seconds % 60
        val sb = StringBuilder()
        if (h > 0) sb.append(h).append('h')
        if (m > 0) sb.append(m).append('m')
        if (sec > 0 || sb.isEmpty()) sb.append(sec).append('s')
        return sb.toString()
    }

    private fun formatMillis(millis: Long): String =
        if (millis % 1000 == 0L) formatSeconds(millis / 1000) else "${millis}ms"

    /**
     * Parses volume-policy-entry to extract the load policy
     * (constant, rampup, peaks, or custom).
     */
    private fun parseVolumePolicy(popEl: Element, ctx: ParserContext): LoadPolicy? {
        var loadPolicy: LoadPolicy? = null

        forEachChildElement(popEl, "volume-policy-entry") { volumeEl ->
            // Constant load
            forEachChildElement(volumeEl, "constant-volume-policy") { el ->
                val users = el.getAttribute("userNumber").toIntOrNull() ?: 1
                loadPolicy = ConstantLoad(
                    users = users,
                    duration = parseDurationPolicy(popEl) ?: "5m",
                )
            }

            // Rampup load
            forEachChildElement(volumeEl, "rampup-volume-policy") { el ->
                val initialUsers = el.getAttribute("initialUserNumber").toIntOrNull() ?: 0
                val maxUsers = el.getAttribute("maxUserNumber").toIntOrNull() ?: 10
                val userIncrement = el.getAttribute("userIncrement").toIntOrNull() ?: 1
                // NeoLoad writes the delay as a float ("5.0")
                val delayIncrement = el.getAttribute("delayIncrement").toDoubleOrNull()?.toInt() ?: 10
                // NeoLoad 2024+ unit codes (verified in the GUI): 1 = seconds, 2 = minutes, 3 = iterations;
                // 0 is a legacy value that NeoLoad computes as seconds
                val delayType = el.getAttribute("delayTypeIncrement")
                val incrementEvery = when (delayType) {
                    "0", "1" -> "${delayIncrement}s"
                    "2" -> "${delayIncrement}m"
                    "3" -> {
                        ctx.warn("Population '${popEl.getAttribute("name")}': ramp-up step every $delayIncrement iteration(s) has no k6 equivalent — approximated as ${delayIncrement * 10}s")
                        "${delayIncrement * 10}s"
                    }
                    else -> "${delayIncrement}s"
                }
                loadPolicy = RampupLoad(
                    minUsers = initialUsers,
                    maxUsers = maxUsers,
                    incrementUsers = userIncrement,
                    incrementEvery = incrementEvery,
                    duration = parseDurationPolicy(popEl),
                )
            }

            // Peaks load
            forEachChildElement(volumeEl, "peaks-volume-policy") { el ->
                val defaultUsers = el.getAttribute("defaultUserNumber").toIntOrNull() ?: 1
                val peakUsers = el.getAttribute("peakUserNumber").toIntOrNull() ?: 10
                val defaultDelay = el.getAttribute("defaultDelay").toDoubleOrNull()?.toInt() ?: 5
                val peakDelay = el.getAttribute("peakDelay").toDoubleOrNull()?.toInt() ?: 1
                val defaultDelayType = el.getAttribute("defaultDelayType")
                val peakDelayType = el.getAttribute("peakDelayType")
                val startPoint = el.getAttribute("startPoint")

                // unit codes: 1 = seconds, 2 = minutes, 3 = hours (0 = legacy, seconds)
                fun delayToString(delay: Int, delayType: String): String = when (delayType) {
                    "0", "1" -> "${delay}s"
                    "2" -> "${delay}m"
                    "3" -> "${delay}h"
                    else -> "${delay}s"
                }

                loadPolicy = PeaksLoad(
                    minimum = ConstantLoad(users = defaultUsers, duration = delayToString(defaultDelay, defaultDelayType)),
                    maximum = ConstantLoad(users = peakUsers, duration = delayToString(peakDelay, peakDelayType)),
                    start = PeakStart.fromString(if (startPoint == "1") "maximum" else "minimum"),
                )
            }

            // Custom / Personalized load
            forEachChildElement(volumeEl, "custom-volume-policy") { el ->
                val maxUsers = el.getAttribute("maxUsers").toIntOrNull() ?: 0
                val totalLength = el.getAttribute("totalLength").toIntOrNull() ?: 0

                val nodes = mutableListOf<LoadNode>()
                forEachChildElement(el, "custom-load-node") { nodeEl ->
                    val time = nodeEl.getAttribute("time").toIntOrNull() ?: 0
                    val users = nodeEl.getAttribute("users").toIntOrNull() ?: 0
                    val position = nodeEl.getAttribute("position").toIntOrNull() ?: 0
                    nodes.add(LoadNode(timeSeconds = time, users = users, position = position))
                }

                // Sort by position to ensure correct order
                nodes.sortBy { it.position }

                loadPolicy = CustomLoad(
                    nodes = nodes,
                    maxUsers = maxUsers,
                    totalLengthSeconds = totalLength,
                )
            }
        }

        return loadPolicy
    }

    /**
     * Decodes the rows of a list variable: base64 of a Java-serialized `String[][]`
     * (one array per row). Deserialization is restricted to String arrays.
     */
    internal fun decodeSerializedRows(base64: String): List<List<String>> {
        return try {
            val bytes = java.util.Base64.getMimeDecoder().decode(base64)
            val input = java.io.ObjectInputStream(java.io.ByteArrayInputStream(bytes))
            input.objectInputFilter = java.io.ObjectInputFilter.Config.createFilter("java.lang.String;[Ljava.lang.String;[[Ljava.lang.String;!*")
            when (val obj = input.readObject()) {
                is Array<*> -> obj.map { row ->
                    when (row) {
                        is Array<*> -> row.map { it?.toString() ?: "" }
                        null -> emptyList()
                        else -> listOf(row.toString())
                    }
                }
                else -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Column names of a file/list variable placed at their `number` (the CSV column index):
     * NeoLoad lists columns in any order (e.g. Email=0, MAIA=1, Nom=3, Password=2). Unnamed
     * positions in between get a placeholder name so indexes stay aligned with the CSV.
     */
    internal fun columnsByNumber(variableEl: Element): List<String> {
        val cols = mutableListOf<Pair<Int, String>>()
        val colElements = variableEl.getElementsByTagName("column")
        for (j in 0 until colElements.length) {
            val colEl = colElements.item(j) as Element
            cols.add((colEl.getAttribute("number").toIntOrNull() ?: j) to colEl.getAttribute("name"))
        }
        if (cols.isEmpty()) return emptyList()
        val size = cols.maxOf { it.first } + 1
        val names = MutableList(size) { "column${it + 1}" }
        for ((n, name) in cols) if (n >= 0) names[n] = name
        return names
    }

    // --- Utility methods ---

    /**
     * NeoLoad `policy` attribute. Codes read in NeoLoad's own project writer (`neoload-writer`,
     * `VariableWriter.getPolicyCode`): 1 = each use, 2 = each request, 3 = each page, 4 = each virtual user,
     * 5 = each iteration. Data files are usually 5 (a new row for every iteration), user files 4 (one account
     * per virtual user).
     */
    private fun policyFromInt(value: String): ChangePolicy = when (value) {
        "1" -> ChangePolicy.EACH_USE
        "2" -> ChangePolicy.EACH_REQUEST
        "3" -> ChangePolicy.EACH_PAGE
        "4" -> ChangePolicy.EACH_USER
        "5" -> ChangePolicy.EACH_ITERATION
        else -> ChangePolicy.EACH_ITERATION
    }

    private fun rangeToScope(value: String): VariableScope = when (value) {
        "1" -> VariableScope.GLOBAL
        "2" -> VariableScope.LOCAL
        else -> VariableScope.GLOBAL
    }

    private fun getDescriptionText(el: Element): String? {
        val descElements = el.getElementsByTagName("description")
        return if (descElements.length > 0) descElements.item(0).textContent.trim().ifEmpty { null } else null
    }

    private fun getChildText(el: Element, tagName: String): String? {
        val children = el.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName == tagName) {
                return node.textContent.trim().ifEmpty { null }
            }
        }
        return null
    }

    private inline fun forEachElement(doc: Document, tagName: String, action: (Element) -> Unit) {
        val elements = doc.getElementsByTagName(tagName)
        for (i in 0 until elements.length) {
            action(elements.item(i) as Element)
        }
    }

    private inline fun forEachChildElement(parent: Element, tagName: String, action: (Element) -> Unit) {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName == tagName) {
                action(node)
            }
        }
    }

    /**
     * JavaScript body of a date variable. NeoLoad patterns follow java.text.SimpleDateFormat:
     * letters are fields (yyyy, MM, dd, HH, mm, ss, SSS, a...), text between single quotes is
     * literal and '' is a quote. The increment unit codes are 0 = seconds, 1 = minutes, 2 = hours,
     * 3 = days, 4 = months, 5 = years (-1 = none).
     */
    internal fun generateDateScript(pattern: String, incType: Int, incValue: Int): String {
        val shift = when {
            incValue == 0 -> ""
            incType == 0 -> "d.setSeconds(d.getSeconds() + ($incValue)); "
            incType == 1 -> "d.setMinutes(d.getMinutes() + ($incValue)); "
            incType == 2 -> "d.setHours(d.getHours() + ($incValue)); "
            incType == 3 -> "d.setDate(d.getDate() + ($incValue)); "
            incType == 4 -> "d.setMonth(d.getMonth() + ($incValue)); "
            incType == 5 -> "d.setFullYear(d.getFullYear() + ($incValue)); "
            else -> ""
        }
        if (pattern == "milliseconds since the UNIX epoch") {
            return "var d = new Date(); ${shift}return d.getTime();"
        }
        val parts = mutableListOf<String>()
        val literal = StringBuilder()
        fun flushLiteral() {
            if (literal.isNotEmpty()) {
                parts.add("'" + literal.toString().replace("\\", "\\\\").replace("'", "\\'") + "'")
                literal.setLength(0)
            }
        }
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            if (c == '\'') {
                if (i + 1 < pattern.length && pattern[i + 1] == '\'') { literal.append('\''); i += 2; continue }
                val close = pattern.indexOf('\'', i + 1)
                if (close < 0) { literal.append(pattern.substring(i + 1)); break }
                literal.append(pattern, i + 1, close)
                i = close + 1
                continue
            }
            if (c.isLetter()) {
                var j = i
                while (j < pattern.length && pattern[j] == c) j++
                val count = j - i
                val expr = when (c) {
                    'y' -> if (count <= 2) "String(d.getFullYear()).slice(-2)" else "d.getFullYear()"
                    'M' -> if (count >= 2) "String(d.getMonth() + 1).padStart(2, '0')" else "(d.getMonth() + 1)"
                    'd' -> if (count >= 2) "String(d.getDate()).padStart(2, '0')" else "d.getDate()"
                    'H' -> if (count >= 2) "String(d.getHours()).padStart(2, '0')" else "d.getHours()"
                    'h' -> if (count >= 2) "String(d.getHours() % 12 || 12).padStart(2, '0')" else "(d.getHours() % 12 || 12)"
                    'm' -> if (count >= 2) "String(d.getMinutes()).padStart(2, '0')" else "d.getMinutes()"
                    's' -> if (count >= 2) "String(d.getSeconds()).padStart(2, '0')" else "d.getSeconds()"
                    'S' -> "String(d.getMilliseconds()).padStart(3, '0')"
                    'a' -> "(d.getHours() < 12 ? 'AM' : 'PM')"
                    'E' -> "['Sun','Mon','Tue','Wed','Thu','Fri','Sat'][d.getDay()]"
                    'Z' -> "(function () { var o = -d.getTimezoneOffset(); var s = o >= 0 ? '+' : '-'; o = Math.abs(o); return s + String(Math.floor(o / 60)).padStart(2, '0') + String(o % 60).padStart(2, '0'); })()"
                    'X' -> "(function () { var o = -d.getTimezoneOffset(); if (o === 0) return 'Z'; var s = o >= 0 ? '+' : '-'; o = Math.abs(o); return s + String(Math.floor(o / 60)).padStart(2, '0') + ':' + String(o % 60).padStart(2, '0'); })()"
                    else -> null
                }
                if (expr == null) {
                    literal.append(pattern, i, j) // unknown letter: kept as text
                } else {
                    flushLiteral()
                    parts.add(expr)
                }
                i = j
                continue
            }
            literal.append(c)
            i++
        }
        flushLiteral()
        val concat = if (parts.isEmpty()) "''" else parts.joinToString(" + ")
        return "var d = new Date(); ${shift}return '' + $concat;"
    }
}

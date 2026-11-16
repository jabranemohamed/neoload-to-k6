package com.neotys.k6.converter

import com.neotys.k6.generator.K6Generator
import com.neotys.k6.generator.KafkaGenerator
import com.neotys.k6.generator.SourceNode
import com.neotys.k6.generator.SqlGenerator
import com.neotys.k6.model.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * In-memory conversion of a single User Path, with a source map, for live previews
 * (e.g. the K6 tab injected in the NeoLoad GUI). Nothing is written to disk.
 */
class LiveConverter {

    private val pipeline = ConversionPipeline()
    private val generator = K6Generator()

    /** A parsed NeoLoad project together with the signature of the files it was read from. */
    data class LoadedProject(
        val projectDir: Path,
        val project: NeoLoadProject,
        val warnings: List<String>,
        val signature: Long,
        /** Parser warnings with their location ("UserPath[name] > …" or empty for project-wide ones). */
        val warningDetails: List<com.neotys.k6.parser.ParserWarning> = emptyList(),
    ) {
        /**
         * Project warnings relevant to one User Path: those raised while parsing it, plus the
         * project-wide ones (no location). Warnings of the other User Paths are left out.
         */
        fun warningsFor(userPathName: String): List<String> {
            if (warningDetails.isEmpty()) return warnings
            val prefix = "UserPath[$userPathName]"
            return warningDetails
                .filter { it.location.isEmpty() || it.location == prefix || it.location.startsWith("$prefix > ") }
                .map { it.message }
                .distinct()
        }

        /** Project-wide warnings only (no User Path location). */
        val globalWarnings: List<String>
            get() = if (warningDetails.isEmpty()) warnings else warningDetails.filter { it.location.isEmpty() }.map { it.message }.distinct()

        val userPathNames: List<String> get() = project.userPaths.map { it.name }
        val scenarioNames: List<String> get() = project.scenarios.map { it.name }
        val populationNames: List<String> get() = project.populations.map { it.name }

        /** Protocols used by a User Path: HTTP, KAFKA, SQL (empty if the path is unknown). */
        fun protocolsOf(userPathName: String): Set<Protocol> =
            project.userPaths.find { it.name == userPathName }?.let { protocolsOf(it) } ?: emptySet()

        /**
         * SAP GUI actions of a User Path in generation order: element i is the i-th "sap" node of the
         * source map (Init, Actions, End; try then catch, then then else…).
         */
        fun sapStepsOf(userPathName: String): List<SapStep> =
            project.userPaths.find { it.name == userPathName }?.allSteps()?.filterIsInstance<SapStep>()?.toList() ?: emptyList()

        /** Folder of the project (recorded-screenshots/, recorded-responses/…), even when [projectDir] is the .nlp file. */
        val projectRoot: Path
            get() = if (projectDir.extension.equals("nlp", ignoreCase = true)) projectDir.parent ?: projectDir else projectDir

        /** Names of the User Paths using [protocol], in project order. */
        fun userPathsUsing(protocol: Protocol): List<String> =
            project.userPaths.filter { protocol in protocolsOf(it) }.map { it.name }
    }

    enum class Protocol { HTTP, KAFKA, SQL, SAP }

    /** The K6 script of one User Path plus the NeoLoad element → K6 lines mapping. */

    data class LiveScript(
        val userPathName: String,
        val fileName: String,
        val content: String,
        val nodes: List<SourceNode>,
        val warnings: List<String>,
        val protocols: Set<Protocol> = emptySet(),
        /** xk6-sql driver ids used by the script (postgres, mysql...). */
        val sqlDrivers: List<String> = emptyList(),
        /** Element-level problems: unresolved variables, extractors not converted (shown in red). */
        val issues: List<com.neotys.k6.generator.ConversionIssue> = emptyList(),
        /** Counts of a Playwright script (pages, deduced actions, actions to confirm…), null for k6. */
        val playwrightStats: com.neotys.k6.playwright.PlaywrightGenerator.Stats? = null,
        /** Counts of a Gherkin feature (steps, pages, steps to confirm…), null otherwise. */
        val gherkinStats: com.neotys.k6.gherkin.GherkinGenerator.Stats? = null,
    )

    /** The k6 scenario file of one NeoLoad scenario (Runtime view) plus its source map. */
    data class LiveScenario(
        val scenarioName: String,
        val fileName: String,
        val content: String,
        val nodes: List<SourceNode>,
        val warnings: List<String>,
        /** Population names of the scenario, in order. */
        val populationNames: List<String>,
    )

    /**
     * Generates the runnable scenario file of [scenarioName] (imports of the User Path scripts,
     * `options` with one k6 scenario per population, exec functions) with a source map.
     * Throws [IllegalArgumentException] if the scenario does not exist.
     */
    fun convertScenario(loaded: LoadedProject, scenarioName: String): LiveScenario {
        val project = loaded.project
        val scenario = project.scenarios.find { it.name == scenarioName }
            ?: throw IllegalArgumentException("Scenario '$scenarioName' not found in project '${project.name}'")
        val context = com.neotys.k6.generator.ScenarioGenerator.Context(sourceMap = true)
        val raw = com.neotys.k6.generator.ScenarioGenerator.generateScenarioFile(
            scenario, project.slaProfiles, project.populations, emptyMap(), context,
        )
        val extracted = com.neotys.k6.generator.SourceMapExtractor.extract(raw)
        return LiveScenario(
            scenarioName = scenarioName,
            fileName = "${com.neotys.k6.transform.SanitizeName.toFileName(scenarioName)}.js",
            content = extracted.content,
            nodes = extracted.nodes,
            warnings = context.warnings,
            populationNames = scenario.populations.map { it.name },
        )
    }

    /** Parses the project (native config.zip/repository.xml or as-code YAML). */
    fun load(projectDir: Path): LoadedProject {
        val result = pipeline.parseProject(projectDir)
        return LoadedProject(
            projectDir = projectDir,
            project = result.project,
            warnings = result.warnings.map { it.message },
            signature = signature(projectDir),
            warningDetails = result.warnings,
        )
    }

    /** Reloads the project only if its files changed since [loaded] was read. */
    fun reloadIfChanged(loaded: LoadedProject): LoadedProject =
        if (signature(loaded.projectDir) != loaded.signature) load(loaded.projectDir) else loaded

    /**
     * Generates the K6 script of [userPathName] with embedded scenario options and
     * a source map. Throws [IllegalArgumentException] if the User Path does not exist.
     */
    fun convert(loaded: LoadedProject, userPathName: String, scenarioName: String? = null): LiveScript {
        val project = loaded.project
        val userPath = project.userPaths.find { it.name == userPathName }
            ?: throw IllegalArgumentException("User Path '$userPathName' not found in project '${project.name}'")
        val scenario = scenarioName?.let { name -> project.scenarios.find { it.name == name } }
            ?: project.scenarios.firstOrNull()

        val script = generator.generate(
            userPath = userPath,
            project = project,
            scenario = scenario,
            embedScenario = true,
            sourceMap = true,
        )
        return LiveScript(
            userPathName = userPathName,
            fileName = script.fileName,
            content = script.content,
            nodes = script.sourceMap,
            warnings = script.warnings,
            protocols = protocolsOf(userPath),
            sqlDrivers = script.sqlDrivers,
            issues = script.issues,
        )
    }

    /**
     * Generates the Playwright test of [userPathName] (API or browser mode) with a source map, like [convert].
     * The browser mode reads the recorded pages of the project to find links and forms.
     */
    fun convertPlaywright(loaded: LoadedProject, userPathName: String, mode: com.neotys.k6.playwright.PlaywrightMode): LiveScript {
        val project = loaded.project
        val userPath = project.userPaths.find { it.name == userPathName }
            ?: throw IllegalArgumentException("User Path '$userPathName' not found in project '${project.name}'")
        val result = com.neotys.k6.playwright.PlaywrightGenerator().generate(userPath, project,
            com.neotys.k6.playwright.PlaywrightGenerator.Options(mode, sourceMap = true, projectDir = loaded.projectDir))
        return LiveScript(
            userPathName = userPathName,
            fileName = result.fileName,
            content = result.content,
            nodes = result.sourceMap,
            warnings = result.warnings,
            protocols = protocolsOf(userPath),
            playwrightStats = result.stats,
        )
    }

    /**
     * Generates the Gherkin feature of [userPathName] (readable specification of the web path) with a source map,
     * like [convert]. Reads the recorded pages and the data files of the project.
     */
    fun convertGherkin(loaded: LoadedProject, userPathName: String): LiveScript {
        val project = loaded.project
        val userPath = project.userPaths.find { it.name == userPathName }
            ?: throw IllegalArgumentException("User Path '$userPathName' not found in project '${project.name}'")
        val result = com.neotys.k6.gherkin.GherkinGenerator().generate(userPath, project,
            com.neotys.k6.gherkin.GherkinGenerator.Options(sourceMap = true, projectDir = loaded.projectDir))
        return LiveScript(
            userPathName = userPathName,
            fileName = result.fileName,
            content = result.content,
            nodes = result.sourceMap,
            warnings = result.warnings,
            protocols = protocolsOf(userPath),
            gherkinStats = result.stats,
        )
    }

    companion object {
        /** Protocols used by a User Path (HTTP if it has at least one request). */
        fun protocolsOf(userPath: UserPath): Set<Protocol> {
            val result = linkedSetOf<Protocol>()
            if (hasRequest(userPath)) result.add(Protocol.HTTP)
            if (KafkaGenerator.usesKafka(userPath)) result.add(Protocol.KAFKA)
            if (SqlGenerator.usesSql(userPath)) result.add(Protocol.SQL)
            if (com.neotys.k6.generator.SapGenerator.usesSap(userPath)) result.add(Protocol.SAP)
            return result
        }

        private fun hasRequest(userPath: UserPath): Boolean {
            fun scan(steps: List<Step>): Boolean = steps.any { step ->
                when (step) {
                    is RequestStep -> true
                    is TransactionStep -> scan(step.transaction.steps)
                    is LoopStep -> scan(step.loop.steps)
                    is WhileStep -> scan(step.whileLoop.steps)
                    is IfStep -> scan(step.ifThenElse.then.steps) || (step.ifThenElse.elseContainer?.let { scan(it.steps) } ?: false)
                    is SwitchStep -> step.switch.cases.any { scan(it.steps) } || (step.switch.defaultCase?.let { scan(it.steps) } ?: false)
                    is TryStep -> scan(step.steps) || scan(step.catchSteps)
                    else -> false
                }
            }
            return (userPath.init?.let { scan(it.steps) } ?: false) || scan(userPath.actions.steps) || (userPath.end?.let { scan(it.steps) } ?: false)
        }
    }

    /**
     * Cheap change signature of a project directory: last-modified time of config.zip /
     * repository.xml / .nlp, or of the YAML files for as-code projects.
     */
    fun signature(projectDir: Path): Long {
        val dir = if (projectDir.extension.equals("nlp", ignoreCase = true)) projectDir.parent ?: projectDir else projectDir
        if (!dir.isDirectory()) return 0L
        var sig = 0L
        Files.list(dir).use { stream ->
            stream.filter { it.isRegularFile() }
                .filter { p ->
                    val n = p.fileName.toString().lowercase()
                    n == "config.zip" || n == "repository.xml" || n.endsWith(".nlp") ||
                        n.endsWith(".yaml") || n.endsWith(".yml")
                }
                .forEach { p -> sig = 31 * sig + p.getLastModifiedTime().toMillis() + p.fileName.toString().hashCode() }
        }
        // Older layout: config/ directory
        val configDir = dir.resolve("config")
        if (configDir.isDirectory()) {
            Files.list(configDir).use { stream ->
                stream.filter { it.isRegularFile() && it.fileName.toString().endsWith(".xml", ignoreCase = true) }
                    .forEach { p -> sig = 31 * sig + p.getLastModifiedTime().toMillis() + p.fileName.toString().hashCode() }
            }
        }
        // Collaboration storage: every XML fragment under team/ counts
        val team = dir.resolve("team")
        if (team.isDirectory()) {
            Files.walk(team).use { stream ->
                stream.filter { it.isRegularFile() && it.fileName.toString().endsWith(".xml", ignoreCase = true) }
                    .forEach { p -> sig = 31 * sig + p.getLastModifiedTime().toMillis() + p.fileName.toString().hashCode() }
            }
        }
        return sig
    }
}

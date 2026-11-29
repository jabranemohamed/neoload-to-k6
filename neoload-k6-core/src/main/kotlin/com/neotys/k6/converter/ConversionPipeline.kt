package com.neotys.k6.converter

import com.neotys.k6.generator.GeneratedScript
import com.neotys.k6.generator.HelperModuleGenerator
import com.neotys.k6.generator.K6Generator
import com.neotys.k6.generator.ScenarioGenerator
import com.neotys.k6.model.*
import com.neotys.k6.output.OutputWriter
import com.neotys.k6.output.ReadmeGenerator
import com.neotys.k6.output.ReportGenerator
import com.neotys.k6.parser.NeoLoadYamlParser
import com.neotys.k6.parser.ParseResult
import com.neotys.k6.parser.xml.NeoLoadXmlParser
import com.neotys.k6.transform.CorrelationDetector
import com.neotys.k6.transform.SanitizeName
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.extension

/**
 * Main conversion pipeline. Orchestrates parsing, transformation,
 * generation, and output.
 *
 * Supports both NeoLoad native format (config.zip/repository.xml)
 * and NeoLoad as-code format (YAML files).
 */
class ConversionPipeline {

    private val yamlParser = NeoLoadYamlParser()
    private val xmlParser = NeoLoadXmlParser()
    private val generator = K6Generator()
    private val correlationDetector = CorrelationDetector()

    /**
     * Detects the project format (native config.zip/repository.xml or as-code YAML)
     * and parses it. Public so the GUI can parse once and generate many times.
     */
    fun parseProject(projectDir: java.nio.file.Path): ParseResult = detectAndParse(projectDir)

    /**
     * Detects the project format and uses the appropriate parser.
     */
    private fun detectAndParse(projectDir: java.nio.file.Path): ParseResult {
        val dir = resolveProjectDir(projectDir)

        return when {
            // Native format: config.zip or repository.xml present
            isNativeProjectDir(dir) -> {
                xmlParser.parse(dir)
            }
            // YAML as-code format: .yaml/.yml files present
            hasYamlFiles(dir) -> {
                yamlParser.parse(dir)
            }
            // Not a NeoLoad project: fail loudly instead of converting nothing
            else -> {
                ParseResult(
                    project = NeoLoadProject(name = dir.fileName?.toString() ?: "unknown"),
                    warnings = listOf(
                        com.neotys.k6.parser.ParserWarning(
                            location = dir.toString(),
                            message = "No NeoLoad project found in '$dir' " +
                                "(no config.zip/repository.xml/.nlp, and no as-code YAML files). " +
                                "Check the project path.",
                        )
                    ),
                )
            }
        }
    }

    /**
     * Normalizes the given path to the actual NeoLoad project directory.
     * Accepts: a .nlp file path, the project directory itself, or a parent
     * directory containing the project one level down (e.g. Vega/Vega/config.zip).
     */
    private fun resolveProjectDir(path: java.nio.file.Path): java.nio.file.Path {
        // A .nlp file given directly → its parent is the project directory
        if (path.extension.equals("nlp", ignoreCase = true)) {
            return path.parent ?: path
        }
        if (isNativeProjectDir(path) || hasYamlFiles(path)) return path

        // Parent folder given: look for a project directory one level down
        if (Files.isDirectory(path)) {
            Files.list(path).use { stream ->
                val candidate = stream
                    .filter { Files.isDirectory(it) && isNativeProjectDir(it) }
                    .sorted()
                    .findFirst()
                if (candidate.isPresent) return candidate.get()
            }
        }
        return path
    }

    private fun isNativeProjectDir(dir: java.nio.file.Path): Boolean {
        if (!Files.isDirectory(dir)) return false
        if (dir.resolve("config.zip").exists() || dir.resolve("repository.xml").exists()) return true
        // Older layout: config/repository.xml
        if (dir.resolve("config").resolve("repository.xml").exists()) return true
        // Collaboration storage (team server / git): elements under team/
        if (Files.isDirectory(dir.resolve("team")) && Files.isDirectory(dir.resolve("team").resolve("vus"))) return true
        // A .nlp descriptor also marks a native project (config path defaults to config.zip)
        Files.list(dir).use { stream ->
            return stream.anyMatch { it.extension.equals("nlp", ignoreCase = true) }
        }
    }

    private fun hasYamlFiles(dir: java.nio.file.Path): Boolean {
        if (!Files.isDirectory(dir)) return false
        Files.list(dir).use { stream ->
            return stream.anyMatch { it.extension in setOf("yaml", "yml") }
        }
    }

    /**
     * Executes the full conversion pipeline.
     */
    fun execute(config: ConversionConfig): ConversionReport {
        val allWarnings = mutableListOf<ConversionWarning>()
        val generatedFiles = mutableListOf<String>()

        // Phase 1: Parse (auto-detect format)
        val parseResult = detectAndParse(config.projectDir)
        val project = parseResult.project

        for (warning in parseResult.warnings) {
            allWarnings.add(ConversionWarning(
                level = WarningLevel.WARNING,
                category = "Parser",
                message = warning.message,
                source = warning.location,
            ))
        }

        if (project.userPaths.isEmpty()) {
            allWarnings.add(ConversionWarning(
                level = WarningLevel.ERROR,
                category = "Parser",
                message = "No User Path found in '${config.projectDir}'. " +
                    "Nothing to convert — check that this is a NeoLoad project directory.",
                source = config.projectDir.toString(),
            ))
        }

        // Phase 2: Filter User Paths
        val userPathsToConvert = if (config.userPathFilter.isEmpty()) {
            project.userPaths
        } else {
            project.userPaths.filter { it.name in config.userPathFilter }
        }

        val skippedPaths = project.userPaths.filter { it.name !in userPathsToConvert.map { up -> up.name } }

        // Phase 3: Select scenario
        val scenario = config.scenarioName?.let { name ->
            project.scenarios.find { it.name == name }
        } ?: project.scenarios.firstOrNull()

        // Determine if we're exporting a subset or all User Paths
        val isFilteredExport = config.userPathFilter.isNotEmpty()

        // Phase 4: Generate scripts (without embedded scenario — scenarios go in separate files)
        val scripts = mutableListOf<GeneratedScript>()
        var totalRequests = 0
        var totalExtractors = 0
        var totalAssertions = 0
        val allCorrelations = mutableListOf<CorrelationDetector.Correlation>()

        for (userPath in userPathsToConvert) {
            val script = generator.generate(
                userPath = userPath,
                project = project,
                scenario = scenario,
                embedScenario = false, // scenarios are written as separate files
                validationTags = config.validationTags,
                ignoreExtensions = config.validationIgnoreExtensions,
            )
            scripts.add(script)

            // Collect statistics
            val stats = countElements(userPath)
            totalRequests += stats.requests
            totalExtractors += stats.extractors
            totalAssertions += stats.assertions

            // Detect correlations
            allCorrelations.addAll(correlationDetector.detect(userPath))

            // Element-level errors (unresolved variables, extractors not converted)
            for (issue in script.issues) {
                allWarnings.add(ConversionWarning(
                    level = if (issue.level == com.neotys.k6.generator.IssueLevel.ERROR) WarningLevel.ERROR else WarningLevel.WARNING,
                    category = "Variables",
                    message = issue.message,
                    source = "UserPath[${userPath.name}]" + (issue.stepName?.let { " > ${issue.stepKind}[$it]" } ?: ""),
                ))
            }
            // Collect generator warnings
            for (warning in script.warnings) {
                allWarnings.add(ConversionWarning(
                    level = WarningLevel.WARNING,
                    category = "Generator",
                    message = warning,
                    source = "UserPath[${userPath.name}]",
                ))
            }
        }

        // Phase 5: Write output
        val writer = OutputWriter(config.outputDir)

        // Write K6 scripts
        for (script in scripts) {
            writer.writeScript(script.fileName, script.content)
            generatedFiles.add("scripts/${script.fileName}")
        }

        // Phase 5b: Write scenario files in scenarios/ directory
        if (scenario != null) {
            if (isFilteredExport) {
                // Exporting specific User Path(s) → one scenario file per User Path with only linked populations
                for (userPath in userPathsToConvert) {
                    val filteredScenario = generator.filterScenarioForUserPath(
                        scenario, userPath, project.populations
                    )
                    if (filteredScenario != null && filteredScenario.populations.isNotEmpty()) {
                        val scenarioContent = ScenarioGenerator.generateScenarioFile(
                            filteredScenario, project.slaProfiles, project.populations
                        )
                        val scenarioFileName = "${SanitizeName.toFileName(userPath.name)}-scenario.js"
                        writer.writeScenario(scenarioFileName, scenarioContent)
                        generatedFiles.add("scenarios/$scenarioFileName")
                    }
                }
            } else {
                // Exporting ALL User Paths → one combined scenario file with all populations
                val scenarioContent = ScenarioGenerator.generateScenarioFile(
                    scenario, project.slaProfiles, project.populations
                )
                writer.writeScenario("all-scenarios.js", scenarioContent)
                generatedFiles.add("scenarios/all-scenarios.js")
            }
        }

        // Copy the CSV files of the file variables used by the converted User Paths to data/
        val resolvedProjectDir = resolveProjectDir(config.projectDir)
        val referencedNames = userPathsToConvert.flatMap { generator.collectReferencedVariables(it) }.toSet()
        val copiedData = mutableSetOf<String>()
        for (variable in project.variables.filterIsInstance<FileVariable>()) {
            if (variable.name !in referencedNames) continue
            val fileName = variable.path.substringAfterLast("/").substringAfterLast("\\")
            if (fileName.isEmpty() || !copiedData.add(fileName)) continue
            val source = resolvedProjectDir.resolve(variable.path)
            if (source.exists()) {
                writer.copyDataFile(source, fileName)
                generatedFiles.add("data/$fileName")
            } else {
                allWarnings.add(ConversionWarning(
                    level = WarningLevel.WARNING,
                    category = "Data",
                    message = "CSV file '${variable.path}' of variable '${variable.name}' not found in the project; " +
                        "copy it to data/$fileName before running the script.",
                    source = "Variable[${variable.name}]",
                ))
            }
        }

        // Write helpers module (force if any script needs helper imports like buildUrl)
        val anyScriptNeedsHelpers = scripts.any { it.needsHelpers }
        if (config.generateHelpers || anyScriptNeedsHelpers) {
            val helpers = HelperModuleGenerator.generate()
            writer.writeLib("helpers.js", helpers)
            generatedFiles.add("lib/helpers.js")
        }

        // Proxy configuration (separate file, never the password) and the launchers that apply it before k6 run
        writer.writeConfig("proxy.env", com.neotys.k6.config.ProxyConfig.envFile(config.proxy))
        generatedFiles.add(com.neotys.k6.config.ProxyConfig.FILE)
        writer.writeExecutable("run.sh", com.neotys.k6.output.Launchers.sh())
        writer.writeFile("run.ps1", com.neotys.k6.output.Launchers.ps1())
        generatedFiles.add("run.sh")
        generatedFiles.add("run.ps1")

        // Write README
        if (config.generateReadme) {
            val readme = ReadmeGenerator.generate(
                projectName = project.name,
                scripts = scripts,
                config = config,
            )
            writer.writeFile("README.md", readme)
            generatedFiles.add("README.md")
        }

        // error.log: every problem met during the conversion (ERROR / WARNING / INFO, grouped by NeoLoad element)
        if (config.generateReport) generatedFiles.add("error.log")

        // Build report
        val report = ConversionReport(
            projectName = project.name,
            userPathsConverted = userPathsToConvert.map { it.name },
            userPathsSkipped = skippedPaths.map { it.name },
            totalRequests = totalRequests,
            totalExtractors = totalExtractors,
            totalAssertions = totalAssertions,
            correlations = allCorrelations,
            warnings = allWarnings,
            generatedFiles = generatedFiles,
        )

        // Write report
        if (config.generateReport) {
            writer.writeFile("error.log", com.neotys.k6.output.ReportGenerator.generateErrorLog(report, config.projectDir, config.outputDir))
            writer.writeFile("conversion-report.json", report.toJsonString())
            generatedFiles.add("conversion-report.json")
        }

        return report
    }

    /**
     * Convenience method to convert from a YAML string (for testing/CLI).
     */
    fun convertYaml(yaml: String, config: ConversionConfig): ConversionReport {
        val parseResult = yamlParser.parseYaml(yaml, config.projectDir)
        // Create a temporary project with the parsed data and continue
        return execute(config)
    }

    private data class ElementStats(val requests: Int, val extractors: Int, val assertions: Int)

    private fun countElements(userPath: UserPath): ElementStats {
        var requests = 0
        var extractors = 0
        var assertions = 0

        fun countSteps(steps: List<Step>) {
            for (step in steps) {
                when (step) {
                    is RequestStep -> {
                        requests++
                        extractors += step.request.extractors.size
                        assertions += step.request.assertions.size
                    }
                    is TransactionStep -> {
                        assertions += step.transaction.assertions.size
                        countSteps(step.transaction.steps)
                    }
                    is LoopStep -> countSteps(step.loop.steps)
                    is WhileStep -> countSteps(step.whileLoop.steps)
                    is IfStep -> {
                        countSteps(step.ifThenElse.then.steps)
                        step.ifThenElse.elseContainer?.let { countSteps(it.steps) }
                    }
                    is SwitchStep -> {
                        step.switch.cases.forEach { countSteps(it.steps) }
                        step.switch.defaultCase?.let { countSteps(it.steps) }
                    }
                    is TryStep -> { countSteps(step.steps); countSteps(step.catchSteps) }
                    else -> {}
                }
            }
        }

        countSteps(userPath.actions.steps)
        userPath.init?.let { countSteps(it.steps) }
        userPath.end?.let { countSteps(it.steps) }
        assertions += userPath.assertions.size

        return ElementStats(requests, extractors, assertions)
    }
}

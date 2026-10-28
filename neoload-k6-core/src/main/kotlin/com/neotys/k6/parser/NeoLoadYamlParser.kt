package com.neotys.k6.parser

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.neotys.k6.model.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.name

/**
 * Main entry point for parsing NeoLoad project YAML files.
 *
 * Reads all YAML files in the project directory, resolves includes,
 * and merges them into a single NeoLoadProject model.
 */
class NeoLoadYamlParser {

    private val mapper: ObjectMapper = ObjectMapper(YAMLFactory()).apply {
        registerKotlinModule()
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        configure(DeserializationFeature.ACCEPT_SINGLE_VALUE_AS_ARRAY, true)
    }

    /**
     * Parse a NeoLoad project from a directory containing YAML files.
     */
    fun parse(projectDir: Path): ParseResult {
        val ctx = ParserContext(projectDir)

        val yamlFiles = findYamlFiles(projectDir)
        if (yamlFiles.isEmpty()) {
            ctx.warn("No YAML files found in project directory: $projectDir")
            return ParseResult(NeoLoadProject(), ctx.warnings)
        }

        val allVariables = mutableListOf<Variable>()
        val allServers = mutableListOf<Server>()
        val allUserPaths = mutableListOf<UserPath>()
        val allPopulations = mutableListOf<Population>()
        val allScenarios = mutableListOf<Scenario>()
        val allSlaProfiles = mutableListOf<SlaProfile>()
        var projectName = "Unnamed Project"

        for (yamlFile in yamlFiles) {
            ctx.withLocation(yamlFile.name) {
                try {
                    val root = mapper.readValue(yamlFile.toFile(), Map::class.java) ?: return@withLocation

                    // Project name
                    (root["name"] as? String)?.let { projectName = it }

                    // Includes
                    val includes = IncludeResolver.resolveIncludes(root, projectDir, ctx)
                    for (includeRoot in includes) {
                        parseRootMap(includeRoot, ctx, allVariables, allServers, allUserPaths,
                            allPopulations, allScenarios, allSlaProfiles)
                    }

                    // Parse this file's contents
                    parseRootMap(root, ctx, allVariables, allServers, allUserPaths,
                        allPopulations, allScenarios, allSlaProfiles)
                } catch (e: Exception) {
                    ctx.warn("Failed to parse YAML file ${yamlFile.name}: ${e.message}")
                }
            }
        }

        val project = NeoLoadProject(
            name = projectName,
            variables = allVariables,
            servers = allServers,
            userPaths = allUserPaths,
            populations = allPopulations,
            scenarios = allScenarios,
            slaProfiles = allSlaProfiles,
        )

        return ParseResult(project, ctx.warnings)
    }

    /**
     * Parse a single YAML content string (useful for testing).
     */
    fun parseYaml(yaml: String, projectDir: Path = Path.of(".")): ParseResult {
        val ctx = ParserContext(projectDir)
        val root = mapper.readValue(yaml, Map::class.java) ?: return ParseResult(NeoLoadProject(), ctx.warnings)

        val allVariables = mutableListOf<Variable>()
        val allServers = mutableListOf<Server>()
        val allUserPaths = mutableListOf<UserPath>()
        val allPopulations = mutableListOf<Population>()
        val allScenarios = mutableListOf<Scenario>()
        val allSlaProfiles = mutableListOf<SlaProfile>()

        parseRootMap(root, ctx, allVariables, allServers, allUserPaths,
            allPopulations, allScenarios, allSlaProfiles)

        val project = NeoLoadProject(
            name = (root["name"] as? String) ?: "Unnamed Project",
            variables = allVariables,
            servers = allServers,
            userPaths = allUserPaths,
            populations = allPopulations,
            scenarios = allScenarios,
            slaProfiles = allSlaProfiles,
        )

        return ParseResult(project, ctx.warnings)
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseRootMap(
        root: Map<*, *>,
        ctx: ParserContext,
        variables: MutableList<Variable>,
        servers: MutableList<Server>,
        userPaths: MutableList<UserPath>,
        populations: MutableList<Population>,
        scenarios: MutableList<Scenario>,
        slaProfiles: MutableList<SlaProfile>,
    ) {
        // Variables
        (root["variables"] as? List<*>)?.forEach { item ->
            if (item is Map<*, *>) {
                VariableParser.parse(item as Map<String, Any?>, ctx)?.let { variables.add(it) }
            }
        }

        // Servers
        (root["servers"] as? List<*>)?.forEach { item ->
            if (item is Map<*, *>) {
                ServerParser.parse(item as Map<String, Any?>, ctx)?.let { servers.add(it) }
            }
        }

        // User Paths
        (root["user-paths"] as? List<*>)?.forEach { item ->
            if (item is Map<*, *>) {
                UserPathParser.parse(item as Map<String, Any?>, ctx)?.let { userPaths.add(it) }
            }
        }

        // Populations
        (root["populations"] as? List<*>)?.forEach { item ->
            if (item is Map<*, *>) {
                ScenarioParser.parsePopulation(item as Map<String, Any?>, ctx)?.let { populations.add(it) }
            }
        }

        // Scenarios
        (root["scenarios"] as? List<*>)?.forEach { item ->
            if (item is Map<*, *>) {
                ScenarioParser.parseScenario(item as Map<String, Any?>, ctx)?.let { scenarios.add(it) }
            }
        }

        // SLA Profiles
        (root["sla-profiles"] as? List<*>)?.forEach { item ->
            if (item is Map<*, *>) {
                ScenarioParser.parseSlaProfile(item as Map<String, Any?>, ctx)?.let { slaProfiles.add(it) }
            }
        }
    }

    private fun findYamlFiles(projectDir: Path): List<Path> {
        if (!projectDir.exists()) return emptyList()
        return Files.walk(projectDir, 3)
            .filter { it.extension in setOf("yaml", "yml") }
            .filter { !it.name.startsWith(".") }
            .toList()
            .sortedBy { it.name } // default.yaml first
    }
}

data class ParseResult(
    val project: NeoLoadProject,
    val warnings: List<ParserWarning>,
)

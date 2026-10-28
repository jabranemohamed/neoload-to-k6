package com.neotys.k6.parser

import com.neotys.k6.model.*

/**
 * Parses scenario, population, and SLA profile definitions from YAML.
 */
object ScenarioParser {

    @Suppress("UNCHECKED_CAST")
    fun parseScenario(map: Map<String, Any?>, ctx: ParserContext): Scenario? {
        val name = map["name"] as? String ?: return null

        val populations = (map["populations"] as? List<*>)?.mapNotNull { item ->
            when (item) {
                is Map<*, *> -> parsePopulationPolicy(item as Map<String, Any?>, ctx)
                else -> null
            }
        } ?: emptyList()

        return Scenario(
            name = name,
            description = map["description"] as? String,
            slaProfile = map["sla-profile"] as? String,
            populations = populations,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parsePopulationPolicy(map: Map<String, Any?>, ctx: ParserContext): PopulationPolicy? {
        val name = map["name"] as? String ?: return null

        val loadPolicy: LoadPolicy = when {
            map.containsKey("constant-load") || map.containsKey("constant_load") -> {
                val loadMap = (map["constant-load"] ?: map["constant_load"]) as? Map<String, Any?> ?: emptyMap()
                ConstantLoad(
                    users = (loadMap["users"] as? Number)?.toInt() ?: 1,
                    duration = loadMap["duration"]?.toString() ?: "5m",
                )
            }
            map.containsKey("rampup-load") || map.containsKey("rampup_load") -> {
                val loadMap = (map["rampup-load"] ?: map["rampup_load"]) as? Map<String, Any?> ?: emptyMap()
                RampupLoad(
                    minUsers = (loadMap["min-users"] as? Number)?.toInt() ?: 0,
                    maxUsers = (loadMap["max-users"] as? Number)?.toInt() ?: 10,
                    incrementUsers = (loadMap["increment-users"] as? Number)?.toInt() ?: 1,
                    incrementEvery = loadMap["increment-every"]?.toString() ?: "1s",
                    duration = loadMap["duration"]?.toString(),
                )
            }
            map.containsKey("peaks-load") || map.containsKey("peaks_load") -> {
                val loadMap = (map["peaks-load"] ?: map["peaks_load"]) as? Map<String, Any?> ?: emptyMap()
                val minMap = loadMap["minimum"] as? Map<String, Any?> ?: emptyMap()
                val maxMap = loadMap["maximum"] as? Map<String, Any?> ?: emptyMap()
                PeaksLoad(
                    minimum = ConstantLoad(
                        users = (minMap["users"] as? Number)?.toInt() ?: 1,
                        duration = minMap["duration"]?.toString() ?: "1m",
                    ),
                    maximum = ConstantLoad(
                        users = (maxMap["users"] as? Number)?.toInt() ?: 10,
                        duration = maxMap["duration"]?.toString() ?: "1m",
                    ),
                    start = PeakStart.fromString(loadMap["start"] as? String),
                )
            }
            else -> {
                ctx.warn("Unknown load policy for population '$name', defaulting to constant 1 user")
                ConstantLoad(users = 1, duration = "5m")
            }
        }

        return PopulationPolicy(
            name = name,
            loadPolicy = loadPolicy,
            rampup = map["rampup"]?.toString(),
            duration = map["duration"]?.toString(),
        )
    }

    @Suppress("UNCHECKED_CAST")
    fun parsePopulation(map: Map<String, Any?>, ctx: ParserContext): Population? {
        val name = map["name"] as? String ?: return null

        val userPaths = (map["user-paths"] ?: map["user_paths"])?.let { paths ->
            when (paths) {
                is List<*> -> paths.mapNotNull { item ->
                    when (item) {
                        is Map<*, *> -> {
                            val upMap = item as Map<String, Any?>
                            PopulationUserPath(
                                name = upMap["name"]?.toString() ?: return@mapNotNull null,
                                distribution = (upMap["distribution"] as? Number)?.toDouble() ?: 100.0,
                            )
                        }
                        is String -> PopulationUserPath(name = item, distribution = 100.0)
                        else -> null
                    }
                }
                else -> emptyList()
            }
        } ?: emptyList()

        return Population(
            name = name,
            description = map["description"] as? String,
            userPaths = userPaths,
        )
    }

    @Suppress("UNCHECKED_CAST")
    fun parseSlaProfile(map: Map<String, Any?>, ctx: ParserContext): SlaProfile? {
        val name = map["name"] as? String ?: return null

        val thresholds = (map["thresholds"] as? List<*>)?.mapNotNull { item ->
            when (item) {
                is Map<*, *> -> {
                    val tMap = item as Map<String, Any?>
                    SlaThreshold(
                        metric = tMap["metric"]?.toString() ?: return@mapNotNull null,
                        condition = tMap["condition"]?.toString() ?: return@mapNotNull null,
                        scope = tMap["scope"]?.toString() ?: "per_test",
                    )
                }
                else -> null
            }
        } ?: emptyList()

        return SlaProfile(name = name, description = map["description"] as? String, thresholds = thresholds)
    }
}

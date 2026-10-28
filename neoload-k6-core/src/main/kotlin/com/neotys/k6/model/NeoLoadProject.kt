package com.neotys.k6.model

/**
 * Root model representing a NeoLoad project parsed from YAML as-code format.
 */
data class NeoLoadProject(
    val name: String = "Unnamed Project",
    val includes: List<String> = emptyList(),
    val variables: List<Variable> = emptyList(),
    val servers: List<Server> = emptyList(),
    val slaProfiles: List<SlaProfile> = emptyList(),
    val userPaths: List<UserPath> = emptyList(),
    val populations: List<Population> = emptyList(),
    val scenarios: List<Scenario> = emptyList(),
)

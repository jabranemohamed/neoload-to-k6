package com.neotys.k6.model

/**
 * Represents a NeoLoad test scenario with load policies.
 */
data class Scenario(
    val name: String,
    val description: String? = null,
    val slaProfile: String? = null,
    val populations: List<PopulationPolicy> = emptyList(),
)

data class PopulationPolicy(
    val name: String,
    val loadPolicy: LoadPolicy,
    val rampup: String? = null,
    val duration: String? = null,
)

sealed interface LoadPolicy

data class ConstantLoad(
    val users: Int,
    val duration: String,
) : LoadPolicy

data class RampupLoad(
    val minUsers: Int = 0,
    val maxUsers: Int,
    val incrementUsers: Int = 1,
    val incrementEvery: String = "1s",
    val duration: String? = null,
) : LoadPolicy

data class PeaksLoad(
    val minimum: ConstantLoad,
    val maximum: ConstantLoad,
    val start: PeakStart = PeakStart.MINIMUM,
) : LoadPolicy

/**
 * Custom/personalized load policy — arbitrary curve defined by load nodes.
 * Each node defines a (time, users) point. K6 equivalent: ramping-vus with stages.
 */
data class CustomLoad(
    val nodes: List<LoadNode>,
    val maxUsers: Int = 0,
    val totalLengthSeconds: Int = 0,
) : LoadPolicy

data class LoadNode(
    val timeSeconds: Int,
    val users: Int,
    val position: Int = 0,
)

enum class PeakStart {
    MINIMUM, MAXIMUM;

    companion object {
        fun fromString(value: String?): PeakStart = when (value?.lowercase()) {
            "maximum" -> MAXIMUM
            else -> MINIMUM
        }
    }
}

data class Population(
    val name: String,
    val description: String? = null,
    val userPaths: List<PopulationUserPath> = emptyList(),
)

data class PopulationUserPath(
    val name: String,
    val distribution: Double = 100.0,
)

data class SlaProfile(
    val name: String,
    val description: String? = null,
    val thresholds: List<SlaThreshold> = emptyList(),
)

data class SlaThreshold(
    val metric: String,
    val condition: String,
    val scope: String = "per_test",
)

package com.neotys.k6.model

/**
 * A container groups steps together. Used for init/actions/end sections
 * and as the body of flow control structures.
 */
data class Container(
    val name: String? = null,
    val slaProfile: String? = null,
    val steps: List<Step> = emptyList(),
    val assertions: List<Assertion> = emptyList(),
    /** NeoLoad pacing of the container (Actions): minimum duration of one iteration, null = no pacing. */
    val pacing: Pacing? = null,
)

/**
 * NeoLoad pacing: an iteration lasts at least [minSeconds] (fixed pacing) or a random duration between
 * [minSeconds] and [maxSeconds] (random pacing). If the iteration takes longer, the next one starts at once.
 */
data class Pacing(val minSeconds: Double, val maxSeconds: Double = minSeconds) {
    val isRandom: Boolean get() = maxSeconds > minSeconds
}

/**
 * A named transaction groups steps for metrics reporting.
 * Maps directly to K6 group().
 */
data class Transaction(
    val name: String,
    val description: String? = null,
    val slaProfile: String? = null,
    val steps: List<Step> = emptyList(),
    val assertions: List<Assertion> = emptyList(),
)

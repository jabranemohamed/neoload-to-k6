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
)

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

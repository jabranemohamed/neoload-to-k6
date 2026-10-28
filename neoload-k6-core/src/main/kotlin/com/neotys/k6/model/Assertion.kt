package com.neotys.k6.model

/**
 * Represents a validation/assertion on an HTTP response.
 * Maps to K6 check() calls.
 */
data class Assertion(
    val name: String? = null,
    val xpath: String? = null,
    val jsonpath: String? = null,
    val contains: String? = null,
    val regexp: String? = null,
    val not: Boolean = false,
    val statusCode: Int? = null,
    val headerName: String? = null,
    val headerValue: String? = null,
) {
    /** Determines the assertion strategy for K6 generation. */
    val strategy: AssertionStrategy
        get() = when {
            statusCode != null -> AssertionStrategy.STATUS_CODE
            jsonpath != null -> AssertionStrategy.JSONPATH
            xpath != null -> AssertionStrategy.XPATH
            regexp != null -> AssertionStrategy.REGEXP
            contains != null -> AssertionStrategy.CONTAINS
            headerName != null -> AssertionStrategy.HEADER
            else -> AssertionStrategy.UNKNOWN
        }
}

enum class AssertionStrategy {
    STATUS_CODE,
    CONTAINS,
    REGEXP,
    JSONPATH,
    XPATH,
    HEADER,
    UNKNOWN,
}

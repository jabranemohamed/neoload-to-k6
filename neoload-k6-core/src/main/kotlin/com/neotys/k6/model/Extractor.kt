package com.neotys.k6.model

/**
 * Represents a variable extractor that captures values from HTTP responses.
 * Extractors define correlations between requests.
 */
data class Extractor(
    val name: String,
    val from: ExtractionSource = ExtractionSource.BODY,
    val xpath: String? = null,
    val jsonpath: String? = null,
    val regexp: String? = null,
    val headerName: String? = null,
    val cookieName: String? = null,
    val matchNumber: Int = 1,
    val template: String? = null,
    val decode: DecodeType? = null,
    val extractOnce: Boolean = false,
    val defaultValue: String? = null,
    val throwAssertionError: Boolean = false,
    /** Body of NeoLoad's custom decoder (`function decode(encodedValue) {...}`), when decode = CUSTOM. */
    val jsDecoder: String? = null,
    /** Extract from the value of this NeoLoad variable instead of the response (extractFromVarName). */
    val fromVariable: String? = null,
) {
    /** Determines the extraction strategy to use for K6 generation. */
    val strategy: ExtractionStrategy
        get() = when {
            jsonpath != null -> ExtractionStrategy.JSONPATH
            regexp != null -> ExtractionStrategy.REGEXP
            xpath != null -> ExtractionStrategy.XPATH
            headerName != null -> ExtractionStrategy.HEADER
            cookieName != null -> ExtractionStrategy.COOKIE
            else -> ExtractionStrategy.UNKNOWN
        }
}

enum class ExtractionSource {
    HEADER, BODY, BOTH;

    companion object {
        fun fromString(value: String?): ExtractionSource = when (value?.lowercase()) {
            "header", "headers" -> HEADER
            "both" -> BOTH
            else -> BODY
        }
    }
}

enum class ExtractionStrategy {
    JSONPATH,
    REGEXP,
    XPATH,
    HEADER,
    COOKIE,
    UNKNOWN,
}

enum class DecodeType {
    HTML, URL, CUSTOM;

    companion object {
        fun fromString(value: String?): DecodeType? = when (value?.lowercase()) {
            "html" -> HTML
            "url" -> URL
            else -> null
        }
    }
}

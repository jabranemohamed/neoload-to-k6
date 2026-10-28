package com.neotys.k6.transform

/**
 * Utilities for converting NeoLoad names to valid JavaScript identifiers.
 */
object SanitizeName {

    private val INVALID_JS_CHARS = Regex("[^a-zA-Z0-9_]")
    private val LEADING_DIGITS = Regex("^[0-9]")

    /**
     * Converts a NeoLoad name (e.g., "Login Page - Auth") to a valid JS identifier (e.g., "loginPageAuth").
     */
    fun toJsIdentifier(name: String): String {
        val sanitized = name
            .replace(Regex("[\\s\\-/]+"), "_")
            .replace(INVALID_JS_CHARS, "")
            .let { if (LEADING_DIGITS.containsMatchIn(it)) "_$it" else it }
        return toCamelCase(sanitized).ifEmpty { "_unnamed" }
    }

    /**
     * Converts a NeoLoad name to a valid K6 file name (kebab-case).
     */
    fun toFileName(name: String): String {
        return name
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifEmpty { "unnamed" }
    }

    /**
     * Converts a NeoLoad variable reference ${varName} to a JS-safe variable name.
     */
    fun toVariableName(name: String): String {
        return name
            .replace(Regex("[^a-zA-Z0-9_.]"), "_")
            .let { if (LEADING_DIGITS.containsMatchIn(it)) "_$it" else it }
            .ifEmpty { "_var" }
    }

    private fun toCamelCase(input: String): String {
        val parts = input.split("_").filter { it.isNotEmpty() }
        if (parts.size == 1) {
            // Single word — preserve existing casing, just ensure first char is lowercase
            return parts[0].replaceFirstChar { it.lowercase() }
        }
        return parts.mapIndexed { index, part ->
            if (index == 0) part.replaceFirstChar { it.lowercase() }
            else part.replaceFirstChar { it.uppercase() }
        }.joinToString("")
    }
}

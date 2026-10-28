package com.neotys.k6.converter

/**
 * Represents a warning or note generated during conversion.
 */
data class ConversionWarning(
    val level: WarningLevel,
    val category: String,
    val message: String,
    val source: String? = null, // e.g., "UserPath[Login] > Transaction[Auth] > Request[POST /login]"
)

enum class WarningLevel {
    INFO,     // Informational: feature converted with minor differences
    WARNING,  // Partial: feature partially converted, manual review recommended
    ERROR,    // Not converted: feature could not be converted
}

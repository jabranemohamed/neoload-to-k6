package com.neotys.k6.converter

import com.neotys.k6.transform.CorrelationDetector

/**
 * Complete report of a conversion run.
 */
data class ConversionReport(
    val projectName: String,
    val userPathsConverted: List<String>,
    val userPathsSkipped: List<String>,
    val totalRequests: Int,
    val totalExtractors: Int,
    val totalAssertions: Int,
    val correlations: List<CorrelationDetector.Correlation>,
    val warnings: List<ConversionWarning>,
    val generatedFiles: List<String>,
) {
    val fullyConverted: Int get() = warnings.count { it.level == WarningLevel.INFO }
    val partiallyConverted: Int get() = warnings.count { it.level == WarningLevel.WARNING }
    val notConverted: Int get() = warnings.count { it.level == WarningLevel.ERROR }

    fun toJsonString(): String {
        val sb = StringBuilder()
        sb.appendLine("{")
        sb.appendLine("  \"projectName\": \"$projectName\",")
        sb.appendLine("  \"summary\": {")
        sb.appendLine("    \"userPathsConverted\": ${userPathsConverted.size},")
        sb.appendLine("    \"userPathsSkipped\": ${userPathsSkipped.size},")
        sb.appendLine("    \"totalRequests\": $totalRequests,")
        sb.appendLine("    \"totalExtractors\": $totalExtractors,")
        sb.appendLine("    \"totalAssertions\": $totalAssertions,")
        sb.appendLine("    \"correlationsDetected\": ${correlations.size},")
        sb.appendLine("    \"infoCount\": $fullyConverted,")
        sb.appendLine("    \"warningCount\": $partiallyConverted,")
        sb.appendLine("    \"errorCount\": $notConverted")
        sb.appendLine("  },")

        // Correlations
        sb.appendLine("  \"correlations\": [")
        for ((i, corr) in correlations.withIndex()) {
            val comma = if (i < correlations.size - 1) "," else ""
            sb.appendLine("    { \"name\": \"${corr.extractorName}\", \"from\": \"${escapeJson(corr.extractedFrom)}\", \"usedIn\": [${corr.usedIn.joinToString(", ") { "\"${escapeJson(it)}\"" }}], \"type\": \"${corr.extractionType}\" }$comma")
        }
        sb.appendLine("  ],")

        // Warnings
        sb.appendLine("  \"warnings\": [")
        for ((i, warn) in warnings.withIndex()) {
            val comma = if (i < warnings.size - 1) "," else ""
            sb.appendLine("    { \"level\": \"${warn.level}\", \"category\": \"${escapeJson(warn.category)}\", \"message\": \"${escapeJson(warn.message)}\"${warn.source?.let { ", \"source\": \"${escapeJson(it)}\"" } ?: ""} }$comma")
        }
        sb.appendLine("  ],")

        // Generated files
        sb.appendLine("  \"generatedFiles\": [")
        for ((i, file) in generatedFiles.withIndex()) {
            val comma = if (i < generatedFiles.size - 1) "," else ""
            sb.appendLine("    \"${escapeJson(file)}\"$comma")
        }
        sb.appendLine("  ]")

        sb.appendLine("}")
        return sb.toString()
    }

    fun toSummaryString(): String {
        val sb = StringBuilder()
        sb.appendLine("=== NeoLoad to K6 Conversion Report ===")
        sb.appendLine("Project: $projectName")
        sb.appendLine("User Paths converted: ${userPathsConverted.size}")
        if (userPathsSkipped.isNotEmpty()) {
            sb.appendLine("User Paths skipped: ${userPathsSkipped.joinToString(", ")}")
        }
        sb.appendLine("Requests: $totalRequests")
        sb.appendLine("Extractors: $totalExtractors")
        sb.appendLine("Assertions: $totalAssertions")
        sb.appendLine("Correlations detected: ${correlations.size}")
        val errors = warnings.filter { it.level == WarningLevel.ERROR }
        sb.appendLine("Errors (not converted): ${errors.size}")
        sb.appendLine()
        if (errors.isNotEmpty()) {
            sb.appendLine("--- Errors: variables not extracted / not resolved ---")
            for (err in errors) {
                sb.appendLine("[ERROR] ${err.source ?: ""}: ${err.message}")
            }
            sb.appendLine()
        }
        val others = warnings.filter { it.level != WarningLevel.ERROR }
        if (others.isNotEmpty()) {
            sb.appendLine("--- Warnings ---")
            for (warn in others) {
                sb.appendLine("[${warn.level}] ${warn.category}: ${warn.message}")
            }
        }
        sb.appendLine()
        sb.appendLine("Generated files:")
        for (file in generatedFiles) {
            sb.appendLine("  - $file")
        }
        return sb.toString()
    }

    private fun escapeJson(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
}

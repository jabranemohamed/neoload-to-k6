package com.neotys.k6.output

import com.neotys.k6.converter.ConversionReport

/**
 * Generates human-readable conversion reports.
 */
object ReportGenerator {

    /**
     * Generates a console-friendly summary of the conversion.
     */
    fun generateConsoleSummary(report: ConversionReport): String = report.toSummaryString()

    /**
     * Generates a JSON report.
     */
    fun generateJsonReport(report: ConversionReport): String = report.toJsonString()
}

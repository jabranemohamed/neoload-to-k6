package com.neotys.k6.output

import com.neotys.k6.converter.ConversionReport
import com.neotys.k6.converter.ConversionWarning
import com.neotys.k6.converter.WarningLevel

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

    /**
     * `error.log` of an export: every problem met while converting the NeoLoad project, most serious first
     * (ERROR = not converted, WARNING = partially converted or to review, INFO = converted with a difference),
     * one block per level, grouped by the NeoLoad element that caused it (`source`), plus the User Paths left out.
     */
    fun generateErrorLog(report: ConversionReport, projectDir: java.nio.file.Path?, outputDir: java.nio.file.Path?): String {
        val sb = StringBuilder()
        val errors = report.warnings.filter { it.level == WarningLevel.ERROR }
        val warnings = report.warnings.filter { it.level == WarningLevel.WARNING }
        val infos = report.warnings.filter { it.level == WarningLevel.INFO }
        sb.appendLine("# error.log — conversion NeoLoad → k6")
        sb.appendLine("# Projet   : ${report.projectName}" + (projectDir?.let { " ($it)" } ?: ""))
        if (outputDir != null) sb.appendLine("# Sortie   : $outputDir")
        sb.appendLine("# Date     : " + java.time.ZonedDateTime.now().format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        sb.appendLine("# Parcours : ${report.userPathsConverted.size} converti(s)" +
            (if (report.userPathsSkipped.isEmpty()) "" else ", ${report.userPathsSkipped.size} non exporté(s)") +
            " ; requêtes ${report.totalRequests}, extracteurs ${report.totalExtractors}, assertions ${report.totalAssertions}")
        sb.appendLine("# Bilan    : ${errors.size} erreur(s), ${warnings.size} avertissement(s), ${infos.size} information(s)")
        sb.appendLine("# Niveaux  : ERROR = non converti (à corriger dans NeoLoad ou dans le script) ; WARNING = converti partiellement, à revoir ;")
        sb.appendLine("#            INFO = converti avec une différence. Le détail JSON est dans conversion-report.json.")
        sb.appendLine()
        if (report.warnings.isEmpty()) {
            sb.appendLine("Aucune erreur ni avertissement : le projet a été converti sans remarque.")
        }
        fun section(title: String, items: List<ConversionWarning>) {
            if (items.isEmpty()) return
            sb.appendLine("=".repeat(78))
            sb.appendLine("$title (${items.size})")
            sb.appendLine("=".repeat(78))
            // grouped by source, in first-seen order; global problems (no source) first
            val bySource = LinkedHashMap<String, MutableList<ConversionWarning>>()
            items.forEach { bySource.getOrPut(it.source ?: "") { mutableListOf() } }
            items.forEach { bySource[it.source ?: ""]!!.add(it) }
            bySource.forEach { (source, list) ->
                sb.appendLine(if (source.isEmpty()) "[Projet]" else "[$source]")
                list.forEach { w -> sb.appendLine("  ${w.level} [${w.category}] ${w.message.replace("\n", "\n      ")}") }
                sb.appendLine()
            }
        }
        section("ERREURS — non converti", errors)
        section("AVERTISSEMENTS — à revoir", warnings)
        section("INFORMATIONS", infos)
        if (report.userPathsSkipped.isNotEmpty()) {
            sb.appendLine("=".repeat(78))
            sb.appendLine("PARCOURS NON EXPORTÉS (${report.userPathsSkipped.size})")
            sb.appendLine("=".repeat(78))
            report.userPathsSkipped.forEach { sb.appendLine("  - $it") }
            sb.appendLine()
        }
        return sb.toString()
    }
}

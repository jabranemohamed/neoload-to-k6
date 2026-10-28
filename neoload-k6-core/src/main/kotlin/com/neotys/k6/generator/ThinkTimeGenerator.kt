package com.neotys.k6.generator

/**
 * Generates K6 sleep() calls from NeoLoad delay/think-time steps.
 */
object ThinkTimeGenerator {

    /**
     * Generates a sleep() call for a given duration string.
     * NeoLoad durations can be "1s", "500ms", "2m", etc.
     */
    fun generate(duration: String, builder: K6ScriptBuilder, context: GeneratorContext, variability: Double? = null) {
        context.imports.needSleep()
        val seconds = parseDuration(duration)

        if (variability != null && variability > 0.0) {
            // Add variability: sleep between (1-var)*seconds and (1+var)*seconds
            val min = (seconds * (1.0 - variability)).coerceAtLeast(0.0)
            val max = seconds * (1.0 + variability)
            builder.line("sleep(${formatNumber(min)} + Math.random() * ${formatNumber(max - min)}); // ${duration} ±${(variability * 100).toInt()}%")
        } else {
            builder.line("sleep(${formatNumber(seconds)}); // $duration")
        }
    }

    /**
     * Parses a NeoLoad duration string to seconds.
     * Supports: "1s", "500ms", "2m", "1.5s", "100", etc.
     */
    fun parseDuration(duration: String): Double {
        val trimmed = duration.trim().lowercase()

        // Try regex patterns
        val msMatch = Regex("^([0-9.]+)\\s*ms$").find(trimmed)
        if (msMatch != null) return msMatch.groupValues[1].toDouble() / 1000.0

        val secMatch = Regex("^([0-9.]+)\\s*s$").find(trimmed)
        if (secMatch != null) return secMatch.groupValues[1].toDouble()

        val minMatch = Regex("^([0-9.]+)\\s*m$").find(trimmed)
        if (minMatch != null) return minMatch.groupValues[1].toDouble() * 60.0

        val hourMatch = Regex("^([0-9.]+)\\s*h$").find(trimmed)
        if (hourMatch != null) return hourMatch.groupValues[1].toDouble() * 3600.0

        // Plain number — assume seconds
        return trimmed.toDoubleOrNull() ?: 1.0
    }

    /** JS number literal, locale independent (never "0,50"), millisecond precision, no trailing zeros. */
    fun formatNumber(value: Double): String {
        if (value == value.toLong().toDouble()) return value.toLong().toString()
        val text = String.format(java.util.Locale.ROOT, "%.3f", value).trimEnd('0').trimEnd('.')
        return if (text.isEmpty() || text == "-0") "0" else text
    }
}

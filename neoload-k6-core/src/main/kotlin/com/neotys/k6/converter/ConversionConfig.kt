package com.neotys.k6.converter

import java.nio.file.Path

/**
 * Configuration for the conversion pipeline.
 */
data class ConversionConfig @JvmOverloads constructor(
    /** NeoLoad project directory containing YAML files. */
    val projectDir: Path,

    /** Output directory for generated K6 scripts. */
    val outputDir: Path,

    /** Filter: only convert these User Paths (empty = all). */
    val userPathFilter: Set<String> = emptySet(),

    /** Which scenario to use for K6 options generation (null = first found). */
    val scenarioName: String? = null,

    /** Generate the helpers module. */
    val generateHelpers: Boolean = true,

    /** Generate the README. */
    val generateReadme: Boolean = true,

    /** Generate the conversion report. */
    val generateReport: Boolean = true,

    /** Include SLA profiles as K6 thresholds. */
    val includeThresholds: Boolean = true,

    /** Base URL override (replaces server URLs). */
    val baseUrlOverride: String? = null,

    /** Tag every request with its NeoLoad recorded status (nl_recorded), for the k6 validation. */
    val validationTags: Boolean = false,

    /** Validation mode: static requests to skip, by URL extension (".css", ".jpg"…). */
    val validationIgnoreExtensions: Set<String> = emptySet(),

    /**
     * Proxy written to `config/proxy.env` (read by `run.sh` / `run.ps1` before `k6 run`); null = the file
     * says "no proxy". The password is never written.
     */
    val proxy: com.neotys.k6.config.ProxyConfig? = null,
)

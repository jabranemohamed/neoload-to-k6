package com.neotys.k6.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.types.path
import com.neotys.k6.converter.ConversionConfig
import com.neotys.k6.converter.ConversionPipeline
import com.neotys.k6.output.ReportGenerator
import java.nio.file.Path

/**
 * CLI entry point for the NeoLoad-to-K6 converter.
 *
 * Usage:
 *   java -jar neoload-k6-cli-all.jar \
 *     --project /path/to/neoload/project \
 *     --output ./k6-export \
 *     --user-path "Login Flow" \
 *     --user-path "Checkout"
 */
class NeoLoadToK6Command : CliktCommand(
    name = "neoload-to-k6",
    help = "Convert NeoLoad User Paths to K6 load testing scripts.",
) {
    private val projectDir: Path by option("--project", "-p", help = "NeoLoad project: directory, .nlp file, or parent folder")
        .path(mustExist = true, canBeFile = true)
        .default(Path.of("."))

    private val outputDir: Path by option("--output", "-o", help = "Output directory for generated K6 scripts")
        .path()
        .default(Path.of("./k6-export"))

    private val userPaths: List<String> by option("--user-path", "-u", help = "User Path name to export (can be repeated, empty = all)")
        .multiple()

    private val scenarioName: String? by option("--scenario", "-s", help = "NeoLoad scenario name for K6 options")

    private val baseUrl: String? by option("--base-url", help = "Override base URL for all servers")

    private val noHelpers: Boolean by option("--no-helpers", help = "Skip generating helper modules").flag()

    private val noReadme: Boolean by option("--no-readme", help = "Skip generating README").flag()

    private val verbose: Boolean by option("--verbose", "-v", help = "Show detailed conversion output").flag()

    private val proxy: String? by option("--proxy", help = "Proxy written to config/proxy.env for the launchers (http://host:port)")

    private val proxyUser: String? by option("--proxy-user", help = "Proxy user (the password is never written: PROXY_PASSWORD at run time)")

    private val noProxy: String? by option("--no-proxy", help = "Hosts reached without the proxy, comma-separated (*.grdf.net, 10.0.0.0/8)")

    private val insecureTls: Boolean by option("--insecure-tls", help = "K6_INSECURE_SKIP_TLS_VERIFY=true in config/proxy.env").flag()

    private fun proxyConfig(): com.neotys.k6.config.ProxyConfig? {
        val url = proxy?.trim()?.ifEmpty { null } ?: return null
        val exclusions = noProxy?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        return com.neotys.k6.config.ProxyConfig.fromEnvFile(mapOf("PROXY_URL" to url, "PROXY_USER" to proxyUser.orEmpty(),
            "NO_PROXY" to exclusions.joinToString(","), "K6_INSECURE_SKIP_TLS_VERIFY" to insecureTls.toString()))
            ?: throw IllegalArgumentException("--proxy attend http://hote:port, reçu « $url »")
    }

    override fun run() {
        echo("NeoLoad to K6 Converter v1.0.0")
        echo("Project: $projectDir")
        echo("Output:  $outputDir")
        if (userPaths.isNotEmpty()) {
            echo("User Paths: ${userPaths.joinToString(", ")}")
        } else {
            echo("User Paths: ALL")
        }
        echo()

        val config = ConversionConfig(
            projectDir = projectDir,
            outputDir = outputDir,
            userPathFilter = userPaths.toSet(),
            scenarioName = scenarioName,
            generateHelpers = !noHelpers,
            generateReadme = !noReadme,
            generateReport = true,
            baseUrlOverride = baseUrl,
            proxy = proxyConfig(),
        )

        try {
            val pipeline = ConversionPipeline()
            val report = pipeline.execute(config)

            // Print summary
            echo(ReportGenerator.generateConsoleSummary(report))

            if (report.userPathsConverted.isEmpty()) {
                echo("WARNING: No User Paths were converted. Check your project directory and filters.")
                throw SystemExitException(1)
            }

            if (verbose && report.warnings.isNotEmpty()) {
                echo()
                echo("--- Detailed Warnings ---")
                for (warning in report.warnings) {
                    echo("[${warning.level}] ${warning.category}: ${warning.message}")
                    warning.source?.let { echo("  at $it") }
                }
            }

            echo()
            val errors = report.warnings.count { it.level == com.neotys.k6.converter.WarningLevel.ERROR }
            echo((if (errors > 0) "$errors conversion error(s): " else "") + "all errors and warnings are listed in $outputDir/error.log")
            echo("Conversion complete! Run your K6 scripts with:")
            echo("  cd $outputDir && ./run.sh scripts/<script-name>.js     (run.ps1 on Windows; proxy in config/proxy.env)")

        } catch (e: SystemExitException) {
            throw e
        } catch (e: Exception) {
            echo("ERROR: ${e.message}", err = true)
            if (verbose) {
                e.printStackTrace()
            }
            throw SystemExitException(1)
        }
    }
}

class SystemExitException(val code: Int) : RuntimeException()

fun main(args: Array<String>) {
    try {
        NeoLoadToK6Command().main(args)
    } catch (e: SystemExitException) {
        kotlin.system.exitProcess(e.code)
    }
}

package com.neotys.k6.output

import com.neotys.k6.converter.ConversionConfig
import com.neotys.k6.generator.GeneratedScript

/**
 * Generates a README.md with usage instructions for the generated K6 scripts.
 */
object ReadmeGenerator {

    fun generate(
        projectName: String,
        scripts: List<GeneratedScript>,
        config: ConversionConfig,
    ): String {
        val sb = StringBuilder()

        sb.appendLine("# K6 Scripts — $projectName")
        sb.appendLine()
        sb.appendLine("Generated from NeoLoad project by **neoload-to-k6** plugin.")
        sb.appendLine()

        val needsKafka = scripts.any { it.needsKafka }
        val needsSql = scripts.any { it.needsSql }
        val sqlDrivers = scripts.flatMap { it.sqlDrivers }.distinct()

        sb.appendLine("## Prerequisites")
        sb.appendLine()
        sb.appendLine("- [K6 v2.3+](https://grafana.com/docs/k6/latest/get-started/installation/) installed")
        if (needsKafka) {
            sb.appendLine("- [xk6-kafka v2.1.0](https://github.com/mostafa/xk6-kafka) — some scripts publish to Kafka (see the Kafka section below)")
        }
        if (needsSql) {
            sb.appendLine("- [xk6-sql](https://github.com/grafana/xk6-sql) — some scripts run SQL statements (see the SQL section below)")
        }
        sb.appendLine("- Node.js (optional, for syntax validation)")
        sb.appendLine()

        if (needsSql) {
            sb.appendLine("## SQL (xk6-sql)")
            sb.appendLine()
            sb.appendLine("The following scripts run SQL statements (NeoLoad SQL advanced actions) and require a k6 binary built with xk6-sql and the database driver:")
            sb.appendLine()
            for (script in scripts.filter { it.needsSql }) {
                sb.appendLine("- `scripts/${script.fileName}`" + (if (script.sqlDrivers.isNotEmpty()) " — driver(s): ${script.sqlDrivers.joinToString(", ")}" else ""))
            }
            sb.appendLine()
            sb.appendLine("```bash")
            sb.appendLine("# Install xk6 (requires Go)")
            sb.appendLine("go install go.k6.io/xk6/cmd/xk6@latest")
            sb.appendLine()
            val driverFlags = (sqlDrivers.ifEmpty { listOf("postgres") }).joinToString(" ") { "--with github.com/grafana/xk6-sql-driver-$it@latest" }
            sb.appendLine("# Build a k6 binary with xk6-sql and the driver(s)")
            sb.appendLine("xk6 build --with github.com/grafana/xk6-sql@latest $driverFlags")
            sb.appendLine()
            sb.appendLine("# Credentials are never copied in the scripts: pass them at run time")
            sb.appendLine("./k6 run --env DB_<CONNECTION>_PASSWORD=... scripts/<script-name>.js")
            sb.appendLine("```")
            sb.appendLine()
            sb.appendLine("Each NeoLoad SQL connection becomes `DB_<CONNECTION>_USER`, `DB_<CONNECTION>_PASSWORD` and `DB_<CONNECTION>_DSN` environment variables (the DSN is derived from the JDBC URL). Statement timings are reported in the `sql_duration` custom metric (tag `name`), failures in `sql_errors`.")
            sb.appendLine()
        }

        if (needsKafka) {
            sb.appendLine("## Kafka (xk6-kafka v2.1.0)")
            sb.appendLine()
            val kafkaScripts = scripts.filter { it.needsKafka }
            sb.appendLine("The following scripts publish Kafka messages and require a k6 binary built with the xk6-kafka extension:")
            sb.appendLine()
            for (script in kafkaScripts) {
                sb.appendLine("- `scripts/${script.fileName}`")
            }
            sb.appendLine()
            sb.appendLine("```bash")
            sb.appendLine("# Install xk6 (requires Go)")
            sb.appendLine("go install go.k6.io/xk6/cmd/xk6@latest")
            sb.appendLine()
            sb.appendLine("# Build a k6 binary with xk6-kafka v2.1.0 (CGO required by confluent-kafka-go)")
            sb.appendLine("CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0")
            sb.appendLine()
            sb.appendLine("# Run Kafka scripts with the built binary (./k6), not the standard one")
            sb.appendLine("./k6 run --env KAFKA_BROKERS=broker1:9092,broker2:9092 --env KAFKA_SASL_PASSWORD=... scripts/<script-name>.js")
            sb.appendLine("```")
            sb.appendLine()
        }

        sb.appendLine("## Generated Scripts")
        sb.appendLine()
        for (script in scripts) {
            sb.appendLine("- `scripts/${script.fileName}` — User Path: **${script.userPathName}**")
        }
        sb.appendLine()

        sb.appendLine("## How to Run")
        sb.appendLine()
        if (scripts.size == 1) {
            val script = scripts.first()
            sb.appendLine("```bash")
            sb.appendLine("# Basic run (1 VU, 1 iteration)")
            sb.appendLine("k6 run scripts/${script.fileName}")
            sb.appendLine()
            sb.appendLine("# With environment variables")
            sb.appendLine("k6 run \\")
            sb.appendLine("  --env BASE_URL=https://your-server.com \\")
            sb.appendLine("  scripts/${script.fileName}")
            sb.appendLine()
            sb.appendLine("# With custom VUs and duration")
            sb.appendLine("k6 run \\")
            sb.appendLine("  --vus 10 --duration 5m \\")
            sb.appendLine("  --env BASE_URL=https://your-server.com \\")
            sb.appendLine("  scripts/${script.fileName}")
            sb.appendLine("```")
        } else {
            sb.appendLine("```bash")
            sb.appendLine("# Run a specific script")
            sb.appendLine("k6 run scripts/<script-name>.js")
            sb.appendLine()
            sb.appendLine("# With environment variables")
            sb.appendLine("k6 run \\")
            sb.appendLine("  --env BASE_URL=https://your-server.com \\")
            sb.appendLine("  scripts/<script-name>.js")
            sb.appendLine("```")
        }
        sb.appendLine()

        sb.appendLine("## Proxy and environment (`config/proxy.env`, `run.sh`, `run.ps1`)")
        sb.appendLine()
        sb.appendLine("k6 has no proxy option: it only reads `HTTP_PROXY`, `HTTPS_PROXY` and `NO_PROXY` from its environment")
        sb.appendLine("(no PAC script, no system proxy, Basic authentication only). The proxy therefore lives in a separate file,")
        sb.appendLine("`config/proxy.env`, that the launchers apply before `k6 run`:")
        sb.appendLine()
        sb.appendLine("```bash")
        sb.appendLine("./run.sh scripts/<script-name>.js                          # macOS, Linux, Git Bash")
        sb.appendLine(".\\run.ps1 scripts\\<script-name>.js                        # Windows PowerShell")
        sb.appendLine("./run.sh --env-file config/recette.env scenarios/<scenario>.js   # another environment file")
        sb.appendLine("```")
        sb.appendLine()
        val p = config.proxy
        if (p != null && p.unsupported == null) {
            sb.appendLine("Exported proxy: **${p.name}** (`${p.url}`" + (if (p.login.isNullOrBlank()) "" else ", user `${p.login}`") + ").")
        } else if (p != null) {
            sb.appendLine("The NeoLoad proxy **${p.name}** cannot be used by k6 (${p.unsupported}): set `PROXY_URL` by hand.")
        } else {
            sb.appendLine("No proxy was exported (`PROXY_URL` is empty): the launchers run k6 directly.")
        }
        sb.appendLine()
        sb.appendLine("| `config/proxy.env` | Meaning |")
        sb.appendLine("|---|---|")
        sb.appendLine("| `PROXY_URL` | `http://host:port`; empty = no proxy |")
        sb.appendLine("| `PROXY_USER` | proxy user (Basic). The password is **never written**: `PROXY_PASSWORD` in the environment, asked by the launcher otherwise |")
        sb.appendLine("| `NO_PROXY` | hosts reached directly, comma-separated (`.grdf.net` = the domain and its subdomains) |")
        sb.appendLine("| `K6_INSECURE_SKIP_TLS_VERIFY` | `true` behind a proxy that inspects TLS and whose certificate k6 does not trust |")
        sb.appendLine()
        sb.appendLine("Copy the file (`config/recette.env`, `config/prod.env`) to keep one configuration per environment.")
        sb.appendLine("`K6_BINARY` selects another k6 binary (xk6 build).")
        sb.appendLine()

        sb.appendLine("## Environment Variables")
        sb.appendLine()
        sb.appendLine("| Variable | Description | Default |")
        sb.appendLine("|----------|-------------|---------|")
        sb.appendLine("| `BASE_URL` | Server base URL | (from NeoLoad server config) |")
        sb.appendLine("| `USERNAME` | Login username | (if applicable) |")
        sb.appendLine("| `PASSWORD` | Login password | (if applicable) |")
        if (needsKafka) {
            sb.appendLine("| `KAFKA_BROKERS` | Kafka bootstrap servers, comma-separated | (from NeoLoad Kafka action) |")
            sb.appendLine("| `KAFKA_SASL_USERNAME` / `KAFKA_SASL_PASSWORD` | SASL credentials (password never copied from NeoLoad) | |")
            sb.appendLine("| `KAFKA_CA_PEM` | CA certificate (PEM) for TLS brokers — export it from the NeoLoad JKS truststore | system CAs |")
            sb.appendLine("| `KAFKA_TLS_INSECURE` | `true` to skip TLS verification | `false` |")
            sb.appendLine("| `SCHEMA_REGISTRY_URL` | Confluent schema registry (Avro messages) | (from NeoLoad Kafka action) |")
        }
        sb.appendLine()

        sb.appendLine("## Project Structure")
        sb.appendLine()
        sb.appendLine("```")
        sb.appendLine(".")
        sb.appendLine("├── scripts/          # K6 test scripts (one per User Path)")
        sb.appendLine("├── scenarios/        # K6 scenario files (populations, load policies)")
        sb.appendLine("├── lib/              # Helper modules")
        sb.appendLine("│   └── helpers.js    # Utility functions")
        sb.appendLine("├── data/             # CSV/data files (if any)")
        sb.appendLine("├── config/")
        sb.appendLine("│   └── proxy.env     # Proxy configuration applied by the launchers (no password)")
        sb.appendLine("├── run.sh / run.ps1  # Launchers: load config/proxy.env, then k6 run")
        sb.appendLine("├── README.md         # This file")
        sb.appendLine("├── error.log         # Every conversion error / warning, grouped by NeoLoad element")
        sb.appendLine("└── conversion-report.json  # Detailed conversion report (JSON)")
        sb.appendLine("```")
        sb.appendLine()

        sb.appendLine("## Conversion Notes")
        sb.appendLine()
        sb.appendLine("`error.log` lists every problem met during the conversion, most serious first: ERROR (not converted),")
        sb.appendLine("WARNING (partially converted, to review), INFO (converted with a difference), grouped by NeoLoad element.")
        sb.appendLine()
        sb.appendLine("See `conversion-report.json` for a detailed report including:")
        sb.appendLine("- Features fully converted")
        sb.appendLine("- Features partially converted (with warnings)")
        sb.appendLine("- Features not converted (require manual implementation)")
        sb.appendLine("- Detected correlations between requests")
        sb.appendLine()

        sb.appendLine("## Manual Review Checklist")
        sb.appendLine()
        sb.appendLine("After generation, review the following:")
        sb.appendLine()
        sb.appendLine("- [ ] Verify BASE_URL and environment variables")
        sb.appendLine("- [ ] Check extracted values match expected format")
        sb.appendLine("- [ ] Review `TODO` comments in generated scripts")
        sb.appendLine("- [ ] Adjust think times if needed")
        sb.appendLine("- [ ] Validate check assertions")
        sb.appendLine("- [ ] Run with `--http-debug=full` for request/response debugging")

        return sb.toString()
    }
}

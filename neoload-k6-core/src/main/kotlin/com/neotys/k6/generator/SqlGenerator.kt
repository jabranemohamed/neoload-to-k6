package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates xk6-sql code for the NeoLoad SQL advanced actions
 * (SQL Connection / SQL statement / SQL Disconnection).
 *
 * One database handle is opened at module scope per NeoLoad connection name
 * (`sql.open(driver, DSN)`), statements run through small timed wrappers that feed
 * `sql_duration` / `sql_errors` custom metrics, and every handle is closed in teardown().
 *
 * Requires a k6 binary built with xk6-sql and the driver of the database:
 *   xk6 build --with github.com/grafana/xk6-sql@latest --with github.com/grafana/xk6-sql-driver-postgres@latest
 */
object SqlGenerator {

    /** A supported xk6-sql driver and how to build a DSN for it from a JDBC URL. */
    data class Driver(val id: String, val goModule: String) {
        val jsImport: String get() = "k6/x/sql/driver/$id"
        val jsIdentifier: String get() = "driver_$id"
    }

    val DRIVERS: Map<String, Driver> = listOf(
        Driver("postgres", "github.com/grafana/xk6-sql-driver-postgres"),
        Driver("mysql", "github.com/grafana/xk6-sql-driver-mysql"),
        Driver("sqlserver", "github.com/grafana/xk6-sql-driver-sqlserver"),
        Driver("azuresql", "github.com/grafana/xk6-sql-driver-azuresql"),
        Driver("clickhouse", "github.com/grafana/xk6-sql-driver-clickhouse"),
        Driver("sqlite3", "github.com/grafana/xk6-sql-driver-sqlite3"),
    ).associateBy { it.id }

    /** Parsed JDBC URL. */
    data class JdbcUrl(
        val driver: Driver?,
        val subprotocol: String,
        val host: String?,
        val port: String?,
        val database: String?,
        val params: Map<String, String>,
        val raw: String,
    )

    data class SqlSteps(
        val connections: List<SqlConnectionStep>,
        val statements: List<SqlStatementStep>,
        val disconnections: List<SqlDisconnectionStep>,
    ) {
        val isEmpty: Boolean get() = connections.isEmpty() && statements.isEmpty() && disconnections.isEmpty()
    }

    /** Collects every SQL step of a User Path (init, actions, end), recursively. */
    fun collectSqlSteps(userPath: UserPath): SqlSteps {
        val conns = mutableListOf<SqlConnectionStep>()
        val stmts = mutableListOf<SqlStatementStep>()
        val discs = mutableListOf<SqlDisconnectionStep>()

        fun scan(steps: List<Step>) {
            for (step in steps) {
                when (step) {
                    is SqlConnectionStep -> conns.add(step)
                    is SqlStatementStep -> stmts.add(step)
                    is SqlDisconnectionStep -> discs.add(step)
                    is TransactionStep -> scan(step.transaction.steps)
                    is LoopStep -> scan(step.loop.steps)
                    is WhileStep -> scan(step.whileLoop.steps)
                    is IfStep -> {
                        scan(step.ifThenElse.then.steps)
                        step.ifThenElse.elseContainer?.let { scan(it.steps) }
                    }
                    is SwitchStep -> {
                        step.switch.cases.forEach { scan(it.steps) }
                        step.switch.defaultCase?.let { scan(it.steps) }
                    }
                    is TryStep -> { scan(step.steps); scan(step.catchSteps) }
                    else -> {}
                }
            }
        }

        userPath.init?.let { scan(it.steps) }
        scan(userPath.actions.steps)
        userPath.end?.let { scan(it.steps) }
        return SqlSteps(conns, stmts, discs)
    }

    /** True if the User Path contains at least one SQL step. */
    fun usesSql(userPath: UserPath): Boolean = !collectSqlSteps(userPath).isEmpty

    /**
     * Parses a JDBC URL (jdbc:postgresql://host:5432/db?sslmode=require,
     * jdbc:sqlserver://host:1433;databaseName=db, jdbc:mysql://host/db ...).
     */
    fun parseJdbcUrl(url: String): JdbcUrl {
        val trimmed = url.trim()
        val body = trimmed.removePrefix("jdbc:")
        val colon = body.indexOf(':')
        val subprotocol = (if (colon > 0) body.substring(0, colon) else body).lowercase()
        val rest = if (colon > 0) body.substring(colon + 1) else ""
        val driver = when (subprotocol) {
            "postgresql", "postgres" -> DRIVERS["postgres"]
            "mysql", "mariadb" -> DRIVERS["mysql"]
            "sqlserver", "microsoft" -> DRIVERS["sqlserver"]
            "clickhouse" -> DRIVERS["clickhouse"]
            "sqlite" -> DRIVERS["sqlite3"]
            else -> null
        }
        val params = linkedMapOf<String, String>()
        var host: String? = null
        var port: String? = null
        var database: String? = null

        if (subprotocol == "sqlite") {
            database = rest
        } else {
            var main = rest.removePrefix("//")
            // ";key=value" style (SQL Server)
            if (main.contains(';')) {
                val parts = main.split(';')
                main = parts[0]
                for (p in parts.drop(1)) {
                    val eq = p.indexOf('=')
                    if (eq > 0) params[p.substring(0, eq).trim()] = p.substring(eq + 1).trim()
                }
            }
            // "?key=value&..." style
            val q = main.indexOf('?')
            if (q >= 0) {
                for (p in main.substring(q + 1).split('&')) {
                    val eq = p.indexOf('=')
                    if (eq > 0) params[p.substring(0, eq)] = p.substring(eq + 1)
                }
                main = main.substring(0, q)
            }
            val slash = main.indexOf('/')
            val hostPort = if (slash >= 0) main.substring(0, slash) else main
            if (slash >= 0 && slash + 1 < main.length) database = main.substring(slash + 1)
            val hp = hostPort.removePrefix("@")
            val c = hp.lastIndexOf(':')
            if (c > 0 && hp.substring(c + 1).all { it.isDigit() }) {
                host = hp.substring(0, c); port = hp.substring(c + 1)
            } else {
                host = hp.ifEmpty { null }
            }
            if (database == null) database = params["databaseName"] ?: params["database"]
        }
        return JdbcUrl(driver, subprotocol, host, port, database, params, trimmed)
    }

    /**
     * Builds the DSN expression (JS) of a connection. `${password}` placeholders are JS template
     * fragments, so the result is a backtick template literal.
     */
    fun buildDsnTemplate(conn: SqlConnectionStep, jdbc: JdbcUrl, userExpr: String, passwordExpr: String): String {
        val host = jdbc.host ?: "localhost"
        val db = jdbc.database ?: ""
        val query = jdbc.params.filterKeys { it != "databaseName" && it != "database" }
        fun qs(): String = if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") { "${it.key}=${it.value}" }
        return when (jdbc.driver?.id) {
            "postgres" -> "postgres://$userExpr:$passwordExpr@$host${jdbc.port?.let { ":$it" } ?: ":5432"}/$db${qs()}"
            "mysql" -> "$userExpr:$passwordExpr@tcp($host${jdbc.port?.let { ":$it" } ?: ":3306"})/$db${qs()}"
            "sqlserver", "azuresql" -> "sqlserver://$userExpr:$passwordExpr@$host${jdbc.port?.let { ":$it" } ?: ""}?database=$db" +
                (if (query.isEmpty()) "" else "&" + query.entries.joinToString("&") { "${it.key}=${it.value}" })
            "clickhouse" -> "clickhouse://$userExpr:$passwordExpr@$host${jdbc.port?.let { ":$it" } ?: ":9000"}/$db${qs()}"
            "sqlite3" -> db
            else -> jdbc.raw
        }
    }

    /** Env variable prefix of a connection (DB_<CONNECTION>). */
    fun envPrefix(connectionName: String): String =
        "DB_" + connectionName.uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_').ifEmpty { "DEFAULT" }

    fun handleName(connectionName: String): String = "db_" + SanitizeName.toJsIdentifier(connectionName)

    /**
     * Module-scope declarations: driver imports, one `sql.open()` per connection, the timed
     * exec/query wrappers and the NeoLoad-compatible result-variable helper.
     */
    fun generateDeclarations(sqlSteps: SqlSteps, builder: K6ScriptBuilder, context: GeneratorContext) {
        if (sqlSteps.isEmpty) return
        context.imports.needSql()
        context.imports.needTrend()
        context.imports.needCounter()

        builder.emptyLine()
        mark(builder, context, "sql-config", "Connexions SQL", "xk6-sql")
        builder.comment("=== SQL connections (xk6-sql) ===")
        val drivers = linkedSetOf<Driver>()
        val connections = sqlSteps.connections.distinctBy { it.connectionName }
        for (conn in connections) {
            val jdbc = parseJdbcUrl(conn.connectionUrl)
            val driver = jdbc.driver
            if (driver != null) drivers.add(driver)
            val prefix = envPrefix(conn.connectionName)
            val handle = handleName(conn.connectionName)
            context.sqlConnectionMap[conn.connectionName] = handle

            mark(builder, context, "sql-connection-config", "Connexion ${conn.connectionName}", conn.connectionUrl)
            builder.comment("NeoLoad connection '${conn.connectionName}': ${conn.connectionUrl}")
            if (driver == null) {
                context.warnings.add("SQL connection '${conn.connectionName}': no xk6-sql driver for JDBC subprotocol '${jdbc.subprotocol}' — DSN must be set via \$$prefix" + "_DSN")
                builder.comment("WARNING: no xk6-sql driver for '${jdbc.subprotocol}' — set ${prefix}_DSN and import the right driver")
            }
            val userExpr = "\${${prefix}_USER}"
            val passwordExpr = "\${encodeURIComponent(${prefix}_PASSWORD)}"
            mark(builder, context, "sql-credentials", "Identifiants", "${prefix}_USER, ${prefix}_PASSWORD")
            builder.line("const ${prefix}_USER = __ENV.${prefix}_USER || '${escapeJs(conn.user ?: "")}';")
            if (conn.passwordEncrypted) {
                builder.line("const ${prefix}_PASSWORD = __ENV.${prefix}_PASSWORD || ''; // encrypted in NeoLoad: set ${prefix}_PASSWORD")
                context.warnings.add("SQL connection '${conn.connectionName}': password is encrypted in NeoLoad — set ${prefix}_PASSWORD at run time")
            } else if (conn.password != null) {
                builder.line("const ${prefix}_PASSWORD = __ENV.${prefix}_PASSWORD || ''; // not copied from NeoLoad: set ${prefix}_PASSWORD")
                context.warnings.add("SQL connection '${conn.connectionName}': password not copied in the script — set ${prefix}_PASSWORD at run time")
            } else {
                builder.line("const ${prefix}_PASSWORD = __ENV.${prefix}_PASSWORD || '';")
            }
            endMark(builder, context)
            val dsn = buildDsnTemplate(conn, jdbc, userExpr, passwordExpr)
            mark(builder, context, "sql-open", "Ouverture", "${prefix}_DSN → ${handle}")
            if (driver != null) {
                builder.line("const ${prefix}_DSN = __ENV.${prefix}_DSN || `${escapeTemplate(dsn)}`;")
                builder.line("const $handle = sql.open(${driver.jsIdentifier}, ${prefix}_DSN);")
            } else {
                builder.line("const ${prefix}_DSN = __ENV.${prefix}_DSN || '${escapeJs(jdbc.raw)}';")
                builder.line("const $handle = sql.open(undefined /* TODO: driver for ${jdbc.subprotocol} */, ${prefix}_DSN);")
            }
            if (conn.autoCommit == false) {
                builder.comment("NOTE: autoCommit=false in NeoLoad — xk6-sql runs statements in auto-commit mode; wrap in BEGIN/COMMIT if needed")
            }
            endMark(builder, context)
            endMark(builder, context)
        }
        // Statements that reference a connection never declared in this User Path
        for (stmt in sqlSteps.statements) {
            if (context.sqlConnectionMap.containsKey(stmt.connectionName)) continue
            val prefix = envPrefix(stmt.connectionName)
            val handle = handleName(stmt.connectionName)
            context.sqlConnectionMap[stmt.connectionName] = handle
            context.warnings.add("SQL statement '${stmt.name}': connection '${stmt.connectionName}' is not opened in this User Path — DSN taken from \$${prefix}_DSN")
            builder.comment("WARNING: connection '${stmt.connectionName}' is opened in another User Path — set ${prefix}_DSN")
            builder.line("const $handle = sql.open(${drivers.firstOrNull()?.jsIdentifier ?: "undefined /* TODO: driver */"}, __ENV.${prefix}_DSN || '');")
        }
        for (driver in drivers) context.imports.needSqlDriver(driver.id)

        builder.emptyLine()
        mark(builder, context, "sql-helpers", "Métriques & helpers", "sql_duration, sql_errors, sqlExec(), sqlQuery(), sqlVariables()")
        builder.line("const sqlDuration = new Trend('sql_duration', true);")
        builder.line("const sqlErrors = new Counter('sql_errors');")
        builder.emptyLine()
        builder.comment("Timed wrappers: one sql_duration sample per statement (tag name=<NeoLoad action>)")
        builder.comment("An error is logged and counted (sql_errors), then thrown again when rethrow is true: statement in a NeoLoad Try…Catch")
        builder.block("function sqlExec(db, name, statement, rethrow)") {
            line("const t0 = Date.now();")
            openBlock("try")
            line("const result = db.exec(statement);")
            line("sqlDuration.add(Date.now() - t0, { name });")
            line("return result;")
            closeBlock()
            openBlock("catch (e)")
            line("sqlDuration.add(Date.now() - t0, { name });")
            line("sqlErrors.add(1, { name });")
            line("console.error(`SQL ${'$'}{name}: ${'$'}{e}`);")
            // Check User Path K6: the error is swallowed here, the SQL element is reported in error with its message
            if (context.validationTags) line("nlFail(\"SQL \" + name + \" : \" + e); ${ValidationTrace.MARK}")
            line("if (rethrow) throw e;")
            line("return null;")
            closeBlock()
        }
        builder.block("function sqlQuery(db, name, statement, rethrow)") {
            line("const t0 = Date.now();")
            openBlock("try")
            line("const rows = db.query(statement);")
            line("sqlDuration.add(Date.now() - t0, { name });")
            line("return rows;")
            closeBlock()
            openBlock("catch (e)")
            line("sqlDuration.add(Date.now() - t0, { name });")
            line("sqlErrors.add(1, { name });")
            line("console.error(`SQL ${'$'}{name}: ${'$'}{e}`);")
            // Check User Path K6: the error is swallowed here, the SQL element is reported in error with its message
            if (context.validationTags) line("nlFail(\"SQL \" + name + \" : \" + e); ${ValidationTrace.MARK}")
            line("if (rethrow) throw e;")
            line("return [];")
            closeBlock()
        }
        if (sqlSteps.statements.any { it.type == SqlStatementType.QUERY && it.variableName != null }) {
            builder.comment("Exposes a result set the NeoLoad way: name, name_col, name_col_<row> (1-based), name_col_count, name_col_rand")
            builder.block("function sqlVariables(ctx, name, rows)") {
                line("const cols = rows.length ? Object.keys(rows[0]) : [];")
                line("ctx[name] = rows.length && cols.length ? rows[0][cols[0]] : undefined;")
                openBlock("for (const col of cols)")
                line("const c = String(col).replace(/[^A-Za-z0-9_.\\-]/g, ''); // NeoLoad strips invalid XML characters (count(*) → count)")
                line("ctx[`${'$'}{name}_${'$'}{c}`] = rows[0][col];")
                line("ctx[`${'$'}{name}_${'$'}{c}_count`] = rows.length;")
                line("ctx[`${'$'}{name}_${'$'}{c}_matchNr`] = rows.length;")
                line("ctx[`${'$'}{name}_${'$'}{c}_rand`] = rows[Math.floor(Math.random() * rows.length)][col];")
                line("rows.forEach((row, i) => { ctx[`${'$'}{name}_${'$'}{c}_${'$'}{i + 1}`] = row[col]; });")
                closeBlock()
                line("return rows;")
            }
        }
        endMark(builder, context)
        endMark(builder, context)
    }

    private fun mark(builder: K6ScriptBuilder, context: GeneratorContext, kind: String, name: String, detail: String? = null) {
        if (context.sourceMap) builder.line(SourceMapMarkers.begin(kind, name, detail))
    }

    private fun endMark(builder: K6ScriptBuilder, context: GeneratorContext) {
        if (context.sourceMap) builder.line(SourceMapMarkers.end())
    }

    /** Code of a single SQL step, at its position in the User Path. */
    fun generate(step: Step, builder: K6ScriptBuilder, context: GeneratorContext) {
        when (step) {
            is SqlConnectionStep -> {
                val handle = context.sqlConnectionMap[step.connectionName] ?: handleName(step.connectionName)
                builder.comment("SQL connection '${step.connectionName}' ($handle) is opened once per VU at module scope (xk6-sql)")
            }
            is SqlDisconnectionStep -> {
                val handle = context.sqlConnectionMap[step.connectionName] ?: handleName(step.connectionName)
                builder.comment("SQL disconnection '${step.connectionName}': $handle.close() runs in teardown()")
            }
            is SqlStatementStep -> generateStatement(step, builder, context)
            else -> {}
        }
    }

    private fun generateStatement(step: SqlStatementStep, builder: K6ScriptBuilder, context: GeneratorContext) {
        val handle = context.sqlConnectionMap[step.connectionName]
        if (handle == null) {
            builder.comment("WARNING: SQL statement '${step.name}' uses unknown connection '${step.connectionName}'")
            context.warnings.add("SQL statement '${step.name}': unknown connection '${step.connectionName}'")
            return
        }
        val resolved = context.variableInliner.resolveString(step.statement)
        val literal = if (resolved.hasVariables) "`${escapeTemplate(resolved.value)}`" else "'${escapeJs(resolved.value)}'"
        val label = escapeJs(step.name)
        val statementCount = step.statement.split(';').count { it.isNotBlank() }
        builder.comment("SQL ${step.type} « ${step.name} » (connection '${step.connectionName}')")
        if (statementCount > 1) {
            builder.comment("NOTE: $statementCount statements in one action — some drivers reject multi-statement exec; split if needed")
        }
        // in a NeoLoad Try…Catch, an SQL error plays the catch steps
        val rethrow = if (context.tryDepth > 0) ", true); // in a NeoLoad Try…Catch: an error plays the catch steps" else ");"
        when (step.type) {
            SqlStatementType.UPDATE -> {
                builder.line("sqlExec($handle, '$label', $literal$rethrow")
            }
            SqlStatementType.QUERY -> {
                val n = context.nameCounters.merge("sqlRows", 1, Int::plus)!!
                val rowsVar = "rows$n"
                builder.line("const $rowsVar = sqlQuery($handle, '$label', $literal$rethrow")
                if (step.variableName != null) {
                    builder.line("sqlVariables(ctx, '${escapeJs(step.variableName)}', $rowsVar); // \${${step.variableName}}, \${${step.variableName}_<col>}, \${${step.variableName}_<col>_<row>} ...")
                }
            }
        }
    }

    /** Closes every database handle (for teardown). */
    fun generateTeardownCloses(builder: K6ScriptBuilder, context: GeneratorContext) {
        if (context.sqlConnectionMap.isEmpty()) return
        builder.comment("Close SQL connections")
        for (handle in context.sqlConnectionMap.values) {
            builder.line("$handle.close();")
        }
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")

    /** Escapes a string for use inside a backtick template literal (keeps `${...}` interpolations). */
    private fun escapeTemplate(s: String): String = s
        .replace("\\", "\\\\")
        .replace("`", "\\`")
}

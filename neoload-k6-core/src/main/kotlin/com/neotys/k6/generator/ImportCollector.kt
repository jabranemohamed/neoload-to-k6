package com.neotys.k6.generator

/**
 * Tracks required K6 module imports during code generation.
 */
class ImportCollector {

    private val imports = mutableMapOf<String, MutableSet<String>>()
    /** module → identifier for `import x from 'module'` (default exports) */
    private val defaultImports = linkedMapOf<String, String>()
    private val helperImports = mutableSetOf<String>()

    fun addImport(module: String, name: String) {
        imports.getOrPut(module) { mutableSetOf() }.add(name)
    }

    fun addDefaultImport(module: String, identifier: String) {
        defaultImports[module] = identifier
    }

    fun needHttp() = addDefaultImport("k6/http", "http")
    fun needCheck() = addImport("k6", "check")
    fun needGroup() = addImport("k6", "group")
    fun needSleep() = addImport("k6", "sleep")
    fun needSharedArray() = addImport("k6/data", "SharedArray")
    fun needHtmlParser() = addImport("k6/html", "parseHTML")
    fun needEncoding() = addImport("k6/encoding", "b64encode")
    fun needTrend() = addImport("k6/metrics", "Trend")
    /** k6/execution (default export `exec`): scenario/iteration information */
    fun needExecution() = addDefaultImport("k6/execution", "exec")
    fun needCounter() = addImport("k6/metrics", "Counter")

    /** xk6-kafka v2.1.0 extension (k6/x/kafka) */
    fun needKafkaProducer() {
        addImport("k6/x/kafka", "Producer")
        addImport("k6/x/kafka", "SchemaRegistry")
        addImport("k6/x/kafka", "SCHEMA_TYPE_STRING")
    }

    /** Extra xk6-kafka constant (SASL_PLAIN, TLS_1_2, SCHEMA_TYPE_AVRO, CODEC_GZIP...) */
    fun needKafkaConstant(name: String) = addImport("k6/x/kafka", name)

    /** xk6-sql extension (k6/x/sql) */
    fun needSql() = addDefaultImport("k6/x/sql", "sql")

    /** xk6-sql driver module (k6/x/sql/driver/<id>) imported as driver_<id> */
    fun needSqlDriver(id: String) = addDefaultImport("k6/x/sql/driver/$id", "driver_$id")

    fun needBuildUrl() { helperImports.add("buildUrl") }
    fun needUrlEncode() { helperImports.add("urlEncode") }

    fun hasHelperImports(): Boolean = helperImports.isNotEmpty()
    fun getHelperImports(): Set<String> = helperImports.toSet()

    /**
     * Generates the import statements block.
     */
    fun generateImports(): String {
        val builder = K6ScriptBuilder()

        // Default imports (http first, then the others in declaration order)
        defaultImports["k6/http"]?.let { builder.line("import $it from 'k6/http';") }
        for ((module, identifier) in defaultImports) {
            if (module == "k6/http") continue
            builder.line("import $identifier from '$module';")
        }

        // Named imports grouped by module
        for ((module, names) in imports.toSortedMap()) {
            val nameList = names.sorted().joinToString(", ")
            builder.line("import { $nameList } from '$module';")
        }

        // Helper imports from lib/helpers.js
        if (helperImports.isNotEmpty()) {
            val nameList = helperImports.sorted().joinToString(", ")
            builder.line("import { $nameList } from '../lib/helpers.js';")
        }

        return builder.build()
    }

    fun hasImports(): Boolean = imports.isNotEmpty() || defaultImports.isNotEmpty() || helperImports.isNotEmpty()
}

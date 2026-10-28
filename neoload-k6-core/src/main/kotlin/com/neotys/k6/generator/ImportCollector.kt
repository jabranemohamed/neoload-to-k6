package com.neotys.k6.generator

/**
 * Tracks required K6 module imports during code generation.
 */
class ImportCollector {

    private val imports = mutableMapOf<String, MutableSet<String>>()
    private val helperImports = mutableSetOf<String>()

    fun addImport(module: String, name: String) {
        imports.getOrPut(module) { mutableSetOf() }.add(name)
    }

    fun needHttp() = addImport("k6/http", "http")
    fun needCheck() = addImport("k6", "check")
    fun needGroup() = addImport("k6", "group")
    fun needSleep() = addImport("k6", "sleep")
    fun needSharedArray() = addImport("k6/data", "SharedArray")
    fun needHtmlParser() = addImport("k6/html", "parseHTML")
    fun needEncoding() = addImport("k6/encoding", "b64encode")

    /** xk6-kafka v2.1.0 extension (k6/x/kafka) */
    fun needKafkaProducer() {
        addImport("k6/x/kafka", "Producer")
        addImport("k6/x/kafka", "SchemaRegistry")
        addImport("k6/x/kafka", "SCHEMA_TYPE_STRING")
    }

    fun needBuildUrl() { helperImports.add("buildUrl") }
    fun needUrlEncode() { helperImports.add("urlEncode") }

    fun hasHelperImports(): Boolean = helperImports.isNotEmpty()
    fun getHelperImports(): Set<String> = helperImports.toSet()

    /**
     * Generates the import statements block.
     */
    fun generateImports(): String {
        val builder = K6ScriptBuilder()

        // Default import for http (it's a default export)
        if (imports.containsKey("k6/http")) {
            builder.line("import http from 'k6/http';")
            imports.remove("k6/http")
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

    fun hasImports(): Boolean = imports.isNotEmpty() || helperImports.isNotEmpty()
}

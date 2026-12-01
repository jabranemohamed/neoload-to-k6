package com.neotys.k6.generator

import com.neotys.k6.model.Assertion
import com.neotys.k6.model.AssertionStrategy

/**
 * Generates K6 check() calls from NeoLoad assertions.
 */
object AssertionGenerator {

    /**
     * Generates check() calls for a set of assertions.
     * @param responseVar the JS variable name holding the HTTP response
     * @param assertions the list of assertions to process
     * @param builder the code builder
     * @param context the generator context
     * @param requestName optional request name for check labels
     * @return the (label, predicate of `r`) pairs written in the check() call (the Check User Path K6 reports each one)
     */
    fun generate(
        responseVar: String,
        assertions: List<Assertion>,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
        requestName: String? = null,
    ): List<Pair<String, String>> {
        if (assertions.isEmpty()) return emptyList()

        context.imports.needCheck()
        builder.emptyLine()

        val checks = mutableListOf<Pair<String, String>>() // label -> predicate

        for (assertion in assertions) {
            val check = generateCheck(assertion, context, requestName)
            if (check != null) {
                checks.add(check)
            }
        }

        if (checks.isEmpty()) return emptyList()

        builder.openBlock("check($responseVar,")
        for ((index, check) in checks.withIndex()) {
            val comma = if (index < checks.size - 1) "," else ""
            builder.line("'${escapeJs(check.first)}': (r) => ${check.second}$comma")
        }
        builder.closeBlock(");")
        return checks
    }

    /** JS label of a check, as written in the check() call. */
    fun jsLabel(label: String): String = "'${escapeJs(label)}'"

    private fun generateCheck(
        assertion: Assertion,
        context: GeneratorContext,
        requestName: String?,
    ): Pair<String, String>? {
        val prefix = requestName?.let { "$it - " } ?: ""

        return when (assertion.strategy) {
            AssertionStrategy.STATUS_CODE -> {
                val label = assertion.name ?: "${prefix}status is ${assertion.statusCode}"
                val predicate = if (assertion.not) {
                    "r.status !== ${assertion.statusCode}"
                } else {
                    "r.status === ${assertion.statusCode}"
                }
                label to predicate
            }

            AssertionStrategy.CONTAINS -> {
                val value = assertion.contains!!
                val label = assertion.name ?: "${prefix}body contains '${value.take(30)}'"
                val predicate = if (assertion.not) {
                    "!String(r.body || '').includes('${escapeJs(value)}')"
                } else {
                    "String(r.body || '').includes('${escapeJs(value)}')"
                }
                label to predicate
            }

            AssertionStrategy.REGEXP -> {
                val pattern = assertion.regexp!!
                val label = assertion.name ?: "${prefix}body matches /${pattern.take(30)}/"
                val predicate = if (assertion.not) {
                    "!/${escapeJsRegex(pattern)}/.test(String(r.body || ''))"
                } else {
                    "/${escapeJsRegex(pattern)}/.test(String(r.body || ''))"
                }
                label to predicate
            }

            AssertionStrategy.JSONPATH -> {
                val path = assertion.jsonpath!!
                val k6Path = path.removePrefix("$.").removePrefix("$")
                val label = assertion.name ?: "${prefix}json $path exists"
                // r.json() throws on a body that is not JSON (error page, empty body): an exception in check() would
                // stop the iteration, so the value is read once, protected, and missing means undefined
                val v = "(() => { try { return r.json('${escapeJs(k6Path)}'); } catch (e) { return undefined; } })()"
                val containsCheck = assertion.contains?.let { value ->
                    val s = escapeJs(value)
                    if (assertion.not) {
                        "((v) => v !== '$s')($v)"
                    } else {
                        "((v) => v === '$s' || (v !== undefined && JSON.stringify(v).includes('$s')))($v)"
                    }
                }
                val predicate = containsCheck ?: if (assertion.not) {
                    "((v) => v === undefined || v === null)($v)"
                } else {
                    "((v) => v !== undefined && v !== null)($v)"
                }
                label to predicate
            }

            AssertionStrategy.XPATH -> {
                context.warnings.add("Assertion XPath '${assertion.xpath}' requires manual conversion")
                val label = assertion.name ?: "${prefix}xpath ${assertion.xpath}"
                val predicate = "true /* TODO: XPath assertion — manual conversion needed: ${assertion.xpath} */"
                label to predicate
            }

            AssertionStrategy.HEADER -> {
                val headerName = assertion.headerName!!
                val label = assertion.name ?: "${prefix}header '$headerName' present"
                val predicate = if (assertion.headerValue != null) {
                    if (assertion.not) {
                        "r.headers['$headerName'] !== '${escapeJs(assertion.headerValue)}'"
                    } else {
                        "r.headers['$headerName'] === '${escapeJs(assertion.headerValue)}'"
                    }
                } else {
                    if (assertion.not) {
                        "r.headers['$headerName'] === undefined"
                    } else {
                        "r.headers['$headerName'] !== undefined"
                    }
                }
                label to predicate
            }

            AssertionStrategy.UNKNOWN -> {
                context.warnings.add("Unknown assertion type: ${assertion.name ?: "unnamed"}")
                null
            }
        }
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\n", "\\n")

    private fun escapeJsRegex(s: String): String = s.replace("/", "\\/")
}

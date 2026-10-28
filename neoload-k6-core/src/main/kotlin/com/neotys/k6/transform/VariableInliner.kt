package com.neotys.k6.transform

import com.neotys.k6.model.*

/**
 * Catalogs all variables and resolves ${varName} references to K6 equivalents.
 *
 * NeoLoad variables use ${variableName} syntax. This transform:
 * 1. Catalogs all declared variables and extracted variables
 * 2. Detects ${varName} references in URLs, headers, body, etc.
 * 3. Maps them to the appropriate K6 representation
 */
class VariableInliner(
    private val variables: List<Variable>,
    private val extractorNames: Set<String>,
) {
    private val varPattern = Regex("\\$\\{([^}]+)}")

    private val variableMap: Map<String, Variable> = variables.associateBy { it.name }

    /**
     * Converts a string containing ${varName} references to K6 template literals.
     * Returns the converted string and whether it needs backtick quoting.
     */
    fun resolveString(input: String): ResolvedString {
        if (!input.contains("\${") || !varPattern.containsMatchIn(input)) {
            return ResolvedString(input, hasVariables = false)
        }

        var hasVars = false
        val resolved = varPattern.replace(input) { match ->
            hasVars = true
            val varName = match.groupValues[1]
            resolveVariable(varName)
        }

        return ResolvedString(resolved, hasVariables = hasVars)
    }

    /**
     * Resolves a single variable name to its K6 representation.
     */
    fun resolveVariable(varName: String): String {
        // Check if it's a file variable column reference (e.g., varName.columnName)
        val dotIndex = varName.indexOf('.')
        if (dotIndex > 0) {
            val baseName = varName.substring(0, dotIndex)
            val columnName = varName.substring(dotIndex + 1)
            val variable = variableMap[baseName]
            if (variable is FileVariable) {
                return "\${get_${SanitizeName.toJsIdentifier(baseName)}()['$columnName']}"
            }
        }

        // Check if it's an extracted variable (from an extractor)
        if (varName in extractorNames) {
            return "\${ctx.${SanitizeName.toJsIdentifier(varName)}}"
        }

        // Check declared variables
        val variable = variableMap[varName]
        return when (variable) {
            is ConstantVariable -> "\${${SanitizeName.toJsIdentifier(varName)}}"
            // Bare reference to a file variable = its first column (NeoLoad semantics)
            is FileVariable -> {
                val first = variable.columnNames.firstOrNull()
                if (first != null) "\${get_${SanitizeName.toJsIdentifier(varName)}()['$first']}"
                else "\${get_${SanitizeName.toJsIdentifier(varName)}()}"
            }
            is CounterVariable -> "\${counter_${SanitizeName.toJsIdentifier(varName)}()}"
            is RandomNumberVariable -> "\${random_${SanitizeName.toJsIdentifier(varName)}()}"
            is JavaScriptVariable -> "\${js_${SanitizeName.toJsIdentifier(varName)}()}"
            null -> {
                // Unknown variable — keep as environment variable fallback
                "\${__ENV.${varName.uppercase().replace(Regex("[^A-Z0-9]"), "_")} || '${varName}'}"
            }
        }
    }

    /**
     * Checks if a string contains any variable references.
     */
    fun hasVariables(input: String): Boolean = varPattern.containsMatchIn(input)

    /**
     * Extracts all variable names referenced in a string.
     */
    fun extractVariableNames(input: String): Set<String> {
        return varPattern.findAll(input).map { it.groupValues[1] }.toSet()
    }

    companion object {
        /**
         * Collects all extractor names from a User Path's requests.
         */
        fun collectExtractorNames(userPath: UserPath): Set<String> {
            val names = mutableSetOf<String>()
            collectFromSteps(userPath.actions.steps, names)
            userPath.init?.let { collectFromSteps(it.steps, names) }
            userPath.end?.let { collectFromSteps(it.steps, names) }
            return names
        }

        private fun collectFromSteps(steps: List<Step>, names: MutableSet<String>) {
            for (step in steps) {
                when (step) {
                    is RequestStep -> step.request.extractors.forEach { names.add(it.name) }
                    is TransactionStep -> collectFromSteps(step.transaction.steps, names)
                    is LoopStep -> collectFromSteps(step.loop.steps, names)
                    is WhileStep -> collectFromSteps(step.whileLoop.steps, names)
                    is IfStep -> {
                        collectFromSteps(step.ifThenElse.then.steps, names)
                        step.ifThenElse.elseContainer?.let { collectFromSteps(it.steps, names) }
                    }
                    is SwitchStep -> {
                        step.switch.cases.forEach { collectFromSteps(it.steps, names) }
                        step.switch.defaultCase?.let { collectFromSteps(it.steps, names) }
                    }
                    else -> {}
                }
            }
        }
    }
}

data class ResolvedString(
    val value: String,
    val hasVariables: Boolean,
) {
    /**
     * Returns the string as a JS string literal.
     * Uses backticks if it contains variable references, single quotes otherwise.
     */
    fun toJsLiteral(): String {
        return if (hasVariables) "`$value`" else "'${escapeJs(value)}'"
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")
}

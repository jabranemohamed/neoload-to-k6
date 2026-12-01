package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates K6 code for NeoLoad variable declarations.
 * Each variable type maps to a different K6 pattern.
 */
object VariableGenerator {

    /**
     * Generates variable declarations at the top of the script (module scope).
     */
    fun generateDeclarations(variables: List<Variable>, builder: K6ScriptBuilder, context: GeneratorContext) {
        if (variables.isEmpty()) return

        builder.emptyLine()
        builder.comment("=== Variables ===")

        for (variable in variables) {
            when (variable) {
                is ConstantVariable -> generateConstant(variable, builder)
                is FileVariable -> generateFileVariable(variable, builder, context)
                is ListVariable -> generateListVariable(variable, builder, context)
                is CounterVariable -> generateCounter(variable, builder)
                is RandomNumberVariable -> generateRandom(variable, builder)
                is JavaScriptVariable -> generateJavaScript(variable, builder, context)
                is PasswordVariable -> generatePassword(variable, builder, context)
            }
        }
    }

    /**
     * NeoLoad password variable: the value is encrypted in the project and never exported. The script
     * reads it from the environment and stops at load time when it is missing (rather than sending
     * the variable name as the password). The K6 tools of NeoLoad recognise [PasswordVariable.MISSING_MARKER].
     */
    private fun generatePassword(variable: PasswordVariable, builder: K6ScriptBuilder, context: GeneratorContext) {
        val varName = SanitizeName.toJsIdentifier(variable.name)
        val env = variable.envName
        builder.comment("Password variable: ${variable.name} (encrypted in NeoLoad, never exported): give it at run time, e.g. --env $env=…")
        builder.line("const password_$varName = __ENV.$env;")
        builder.line("if (!password_$varName) throw new Error('${PasswordVariable.MISSING_MARKER}$env ${escapeJs(variable.name)} : mot de passe NeoLoad non exporté, à fournir au lancement (--env $env=… ou variable d\\'environnement $env)');")
        context.issues.add(ConversionIssue(IssueLevel.WARNING,
            "Variable mot de passe \${${variable.name}} : valeur chiffrée dans NeoLoad, non exportée ; " +
                "à fournir au lancement dans la variable d'environnement $env (--env $env=…)",
            variable = variable.name))
    }

    private fun generateConstant(variable: ConstantVariable, builder: K6ScriptBuilder) {
        val varName = SanitizeName.toJsIdentifier(variable.name)
        val value = variable.value
        builder.line("const $varName = __ENV.${variable.name.uppercase().replace(Regex("[^A-Z0-9]"), "_")} || '${escapeJs(value)}';")
    }

    /** NeoLoad list variable → SharedArray with the rows embedded in the script. */
    private fun generateListVariable(variable: ListVariable, builder: K6ScriptBuilder, context: GeneratorContext) {
        context.imports.addImport("k6/data", "SharedArray")
        val varName = SanitizeName.toJsIdentifier(variable.name)
        builder.emptyLine()
        builder.comment("List variable: ${variable.name} (${variable.rows.size} row(s), columns: ${variable.columnNames.joinToString(", ")})")
        builder.openBlock("const data_$varName = new SharedArray('$varName', function ()")
        builder.line("return [")
        for (row in variable.rows) {
            val cells = variable.columnNames.mapIndexed { i, col -> "'${escapeJs(col)}': '${escapeJs(row.getOrNull(i) ?: "")}'" }
            builder.line("  { ${cells.joinToString(", ")} },")
        }
        builder.line("];")
        builder.closeBlock(");")
        generateRowAccessor(varName, variable.order, variable.changePolicy, builder, context)
    }

    /**
     * `get_<var>()` returns the row of a file/list variable:
     * - random order → random row;
     * - "each VU" policy → one row per VU (`__VU`), stable across iterations;
     * - otherwise → the next row for every iteration of the whole test
     *   (`exec.scenario.iterationInTest`, unique across VUs, like NeoLoad's shared sequential access).
     * Works in setup()/teardown() too (no `__ITER` there): falls back to the VU number.
     */
    private fun generateRowAccessor(
        varName: String, order: FileOrder, policy: ChangePolicy, builder: K6ScriptBuilder, context: GeneratorContext,
        /** NeoLoad "start from line" N of a file variable: the first N-1 rows are skipped (data already used). */
        startFromLine: Int = 1,
    ) {
        val data = "data_$varName"
        val skip = (startFromLine - 1).coerceAtLeast(0)
        if (skip > 0 && order != FileOrder.RANDOM) {
            builder.comment("NeoLoad \"start from line\" $startFromLine: the first $skip row(s) are skipped, then the file is read to its end and cycles")
        }
        when {
            order == FileOrder.RANDOM ->
                builder.line("function get_$varName() { return $data.length ? $data[Math.floor(Math.random() * $data.length)] : {}; }")
            policy == ChangePolicy.EACH_USER -> {
                val index = if (skip > 0) "(Math.max(0, vu - 1) + $skip)" else "Math.max(0, vu - 1)"
                builder.line("function get_$varName() { const vu = typeof __VU === 'number' ? __VU : 1; return $data.length ? $data[$index % $data.length] : {}; }")
            }
            else -> {
                context.imports.needExecution()
                val index = if (skip > 0) "(i + $skip)" else "i"
                builder.line("function get_$varName() { let i; try { i = exec.scenario.iterationInTest; } catch (e) { i = typeof __VU === 'number' ? Math.max(0, __VU - 1) : 0; } return $data.length ? $data[$index % $data.length] : {}; }")
            }
        }
    }

    private fun generateFileVariable(variable: FileVariable, builder: K6ScriptBuilder, context: GeneratorContext) {
        context.imports.addImport("k6/data", "SharedArray")
        val varName = SanitizeName.toJsIdentifier(variable.name)
        val fileName = variable.path.substringAfterLast("/").substringAfterLast("\\")

        builder.emptyLine()
        builder.comment("File variable: ${variable.name} (from $fileName)")
        builder.openBlock("const data_$varName = new SharedArray('$varName', function ()")
            .line("return open('../data/$fileName').split(/\\r?\\n/) // path relative to scripts/ (CRLF safe)")
            .line("  .filter(line => line.trim() !== '')")
        if (variable.isFirstLineHeader) {
            builder.line("  .slice(1) // skip header")
        }
        builder.line("  .map(line => {")
        builder.line("    const cols = line.split('${escapeJs(variable.delimiter)}');")
        builder.line("    return {")
        for ((index, col) in variable.columnNames.withIndex()) {
            builder.line("      '${escapeJs(col)}': cols[$index] || '',")
        }
        builder.line("    };")
        builder.line("  });")
        builder.closeBlock(");")
        builder.emptyLine()

        // Helper to get the current row (sequential rows are shared by all VUs, as in NeoLoad)
        generateRowAccessor(varName, variable.order, variable.changePolicy, builder, context, variable.startFromLine)
    }

    private fun generateCounter(variable: CounterVariable, builder: K6ScriptBuilder) {
        val varName = SanitizeName.toJsIdentifier(variable.name)
        builder.emptyLine()
        builder.comment("Counter variable: ${variable.name} (${variable.start} to ${variable.end}, step ${variable.increment})")
        builder.openBlock("const counter_$varName = (() =>")
            .line("let val = ${variable.start - variable.increment};")
            .openBlock("return () =>")
            .line("val += ${variable.increment};")
            .line("if (val > ${variable.end}) val = ${variable.start};")
            .line("return val;")
            .closeBlock(";")
            .closeBlock(")();")
    }

    private fun generateRandom(variable: RandomNumberVariable, builder: K6ScriptBuilder) {
        val varName = SanitizeName.toJsIdentifier(variable.name)
        builder.line("function random_$varName() { return Math.floor(Math.random() * (${variable.max} - ${variable.min} + 1)) + ${variable.min}; }")
    }

    private fun generateJavaScript(variable: JavaScriptVariable, builder: K6ScriptBuilder, context: GeneratorContext) {
        val varName = SanitizeName.toJsIdentifier(variable.name)
        builder.emptyLine()
        builder.comment("JavaScript variable: ${variable.name}")
        builder.comment("NOTE: NeoLoad JavaScript may use APIs not available in K6. Manual review recommended.")
        context.warnings.add("JavaScript variable '${variable.name}': NeoLoad JS runtime differs from K6. Manual review needed.")
        builder.line("function js_$varName() { ${variable.script} }")
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
}

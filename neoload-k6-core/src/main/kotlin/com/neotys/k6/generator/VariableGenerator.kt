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
                is CounterVariable -> generateCounter(variable, builder)
                is RandomNumberVariable -> generateRandom(variable, builder)
                is JavaScriptVariable -> generateJavaScript(variable, builder, context)
            }
        }
    }

    private fun generateConstant(variable: ConstantVariable, builder: K6ScriptBuilder) {
        val varName = SanitizeName.toJsIdentifier(variable.name)
        val value = variable.value
        builder.line("const $varName = __ENV.${variable.name.uppercase().replace(Regex("[^A-Z0-9]"), "_")} || '${escapeJs(value)}';")
    }

    private fun generateFileVariable(variable: FileVariable, builder: K6ScriptBuilder, context: GeneratorContext) {
        context.imports.addImport("k6/data", "SharedArray")
        val varName = SanitizeName.toJsIdentifier(variable.name)
        val fileName = variable.path.substringAfterLast("/").substringAfterLast("\\")

        builder.emptyLine()
        builder.comment("File variable: ${variable.name} (from $fileName)")
        builder.openBlock("const data_$varName = new SharedArray('$varName', function ()")
            .line("return open('../data/$fileName').split('\\n') // path relative to scripts/")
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

        // Helper to get current row based on VU and iteration
        when (variable.order) {
            FileOrder.RANDOM -> {
                builder.line("function get_$varName() { return data_$varName[Math.floor(Math.random() * data_$varName.length)]; }")
            }
            else -> {
                builder.line("function get_$varName() { return data_$varName[(__VU * __ITER) % data_$varName.length]; }")
            }
        }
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

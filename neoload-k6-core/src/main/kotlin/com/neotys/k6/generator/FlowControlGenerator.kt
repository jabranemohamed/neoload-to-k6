package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates K6 code for flow control structures:
 * loops, while loops, if/then/else, switch/case.
 */
object FlowControlGenerator {

    fun generateLoop(loop: Loop, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        loop.name?.let { builder.comment("Loop: $it") }
        builder.block("for (let i = 0; i < ${loop.count}; i++)") {
            for (step in loop.steps) {
                stepGenerator(step, this, context)
            }
        }
    }

    fun generateWhile(whileLoop: WhileLoop, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        whileLoop.name?.let { builder.comment("While: $it") }
        val condition = convertConditions(whileLoop.conditions, whileLoop.match, context)
        val maxIter = whileLoop.maxIterations

        // Unique counter name: several while loops can share the same scope
        val n = context.nameCounters.merge("while", 1, Int::plus)!!
        val counterVar = if (n == 1) "_whileCount" else "_whileCount$n"
        builder.line("let $counterVar = 0;")
        builder.block("while (($condition) && $counterVar < $maxIter)") {
            line("$counterVar++;")
            for (step in whileLoop.steps) {
                stepGenerator(step, this, context)
            }
        }
        builder.line("if ($counterVar >= $maxIter) { console.warn('While loop reached max iterations ($maxIter)'); }")
    }

    fun generateIf(ifThenElse: IfThenElse, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        ifThenElse.name?.let { builder.comment("Condition: $it") }
        val condition = convertConditions(ifThenElse.conditions, ifThenElse.match, context)

        builder.block("if ($condition)") {
            for (step in ifThenElse.then.steps) {
                stepGenerator(step, this, context)
            }
        }
        ifThenElse.elseContainer?.let { elseContainer ->
            if (elseContainer.steps.isNotEmpty()) {
                builder.openBlock(" else")
                for (step in elseContainer.steps) {
                    stepGenerator(step, builder, context)
                }
                builder.closeBlock()
            }
        }
    }

    /**
     * NeoLoad Try…Catch → try { } catch (e) { }. NeoLoad jumps to the catch steps when a try step is in
     * error; in k6 that means an exception (SAP, Kafka, SQL calls, JavaScript): an HTTP status in error
     * does not throw, as with `http.get`.
     */
    fun generateTry(step: TryStep, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        builder.comment("NeoLoad Try…Catch${step.name?.let { " '$it'" } ?: ""}" +
            (if (step.catchAssertions) " (errors and failed assertions)" else " (errors)"))
        builder.openBlock("try")
        step.steps.forEachIndexed { i, s -> if (i > 0) builder.emptyLine(); stepGenerator(s, builder, context) }
        builder.closeBlock()
        builder.openBlock("catch (e)")
        builder.line("console.error(`Try…Catch${step.name?.let { " " + it.replace("`", "'") } ?: ""}: \${e && e.message ? e.message : e} — catch steps played`);")
        step.catchSteps.forEach { s -> builder.emptyLine(); stepGenerator(s, builder, context) }
        builder.closeBlock()
    }

    fun generateSwitch(switchBlock: SwitchBlock, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        switchBlock.name?.let { builder.comment("Switch: $it") }
        val value = resolveOperand(switchBlock.value, context)

        builder.block("switch ($value)") {
            for (case in switchBlock.cases) {
                line("case '${escapeJs(case.value)}':")
                for (step in case.steps) {
                    stepGenerator(step, this, context)
                }
                line("  break;")
            }
            switchBlock.defaultCase?.let { defaultCase ->
                line("default:")
                for (step in defaultCase.steps) {
                    stepGenerator(step, this, context)
                }
                line("  break;")
            }
        }
    }

    /**
     * Converts NeoLoad conditions to a JavaScript boolean expression.
     */
    private fun convertConditions(conditions: List<Condition>, match: MatchType, context: GeneratorContext): String {
        if (conditions.isEmpty()) return "true"

        val jsConditions = conditions.map { convertCondition(it, context) }
        val operator = when (match) {
            MatchType.ALL -> " && "
            MatchType.ANY -> " || "
        }

        return jsConditions.joinToString(operator)
    }

    private fun convertCondition(condition: Condition, context: GeneratorContext): String {
        val left = resolveOperand(condition.operand1, context)
        val right = condition.operand2?.let { resolveOperand(it, context) }

        return when (condition.operator) {
            ConditionOperator.EQUALS -> "$left === ${right ?: "null"}"
            ConditionOperator.NOT_EQUALS -> "$left !== ${right ?: "null"}"
            ConditionOperator.CONTAINS -> "$left.includes(${right ?: "''"})"
            ConditionOperator.NOT_CONTAINS -> "!$left.includes(${right ?: "''"})"
            ConditionOperator.STARTS_WITH -> "$left.startsWith(${right ?: "''"})"
            ConditionOperator.ENDS_WITH -> "$left.endsWith(${right ?: "''"})"
            ConditionOperator.MATCHES -> "${right ?: "/.*/"}.test($left)"
            ConditionOperator.EXISTS -> "$left !== undefined && $left !== null"
            ConditionOperator.NOT_EXISTS -> "$left === undefined || $left === null"
            ConditionOperator.GREATER_THAN -> "Number($left) > Number(${right ?: "0"})"
            ConditionOperator.LESS_THAN -> "Number($left) < Number(${right ?: "0"})"
            ConditionOperator.GREATER_OR_EQUAL -> "Number($left) >= Number(${right ?: "0"})"
            ConditionOperator.LESS_OR_EQUAL -> "Number($left) <= Number(${right ?: "0"})"
        }
    }

    /**
     * Resolves an operand that may contain ${variable} references.
     */
    private fun resolveOperand(operand: String, context: GeneratorContext): String {
        val resolved = context.variableInliner.resolveString(operand)
        return if (resolved.hasVariables) {
            resolved.toJsLiteral()
        } else {
            // Check if it looks like a variable reference without ${}
            val varName = SanitizeName.toJsIdentifier(operand)
            if (operand.matches(Regex("[a-zA-Z_][a-zA-Z0-9_]*"))) {
                "ctx.$varName"
            } else {
                "'${escapeJs(operand)}'"
            }
        }
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
}

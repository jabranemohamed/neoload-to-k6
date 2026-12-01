package com.neotys.k6.generator

import com.neotys.k6.model.*

/**
 * Generates K6 code for flow control structures:
 * loops, while loops, if/then/else, switch/case.
 */
object FlowControlGenerator {

    /** Check User Path K6 instrumentation line (see ValidationTrace), only in validation mode. */
    private fun trace(builder: K6ScriptBuilder, context: GeneratorContext, call: String) {
        if (context.validationTags) builder.line("$call ${ValidationTrace.MARK}")
    }

    fun generateLoop(loop: Loop, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        val node = context.currentNode
        loop.name?.let { builder.comment("Loop: $it") }
        builder.block("for (let i = 0; i < ${loop.count}; i++)") {
            trace(this, context, "nlTour($node, i);")
            for (step in loop.steps) {
                stepGenerator(step, this, context)
            }
        }
    }

    fun generateWhile(whileLoop: WhileLoop, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        val node = context.currentNode
        whileLoop.name?.let { builder.comment("While: $it") }
        val condition = convertConditions(whileLoop.conditions, whileLoop.match, context)
        val maxIter = whileLoop.maxIterations

        // Unique counter name: several while loops can share the same scope
        val n = context.nameCounters.merge("while", 1, Int::plus)!!
        val counterVar = if (n == 1) "_whileCount" else "_whileCount$n"
        builder.line("let $counterVar = 0;")
        builder.block("while (($condition) && $counterVar < $maxIter)") {
            line("$counterVar++;")
            trace(this, context, "nlTour($node, $counterVar - 1);")
            for (step in whileLoop.steps) {
                stepGenerator(step, this, context)
            }
        }
        builder.line("if ($counterVar >= $maxIter) { console.warn('While loop reached max iterations ($maxIter)'); }")
    }

    fun generateIf(ifThenElse: IfThenElse, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        val node = context.currentNode
        ifThenElse.name?.let { builder.comment("Condition: $it") }
        val condition = convertConditions(ifThenElse.conditions, ifThenElse.match, context)

        builder.block("if ($condition)") {
            trace(this, context, "nlBr($node, \"then\");")
            for (step in ifThenElse.then.steps) {
                stepGenerator(step, this, context)
            }
        }
        ifThenElse.elseContainer?.let { elseContainer ->
            if (elseContainer.steps.isNotEmpty()) {
                builder.openBlock(" else")
                trace(builder, context, "nlBr($node, \"else\");")
                for (step in elseContainer.steps) {
                    stepGenerator(step, builder, context)
                }
                builder.closeBlock()
            }
        }
    }

    /**
     * NeoLoad Try…Catch → try { } catch (e) { }. NeoLoad jumps to the catch steps when a try step is in
     * error; in k6 that means an exception (SAP, Kafka, SQL calls, JavaScript: the last two are thrown again by
     * their own catch while [GeneratorContext.tryDepth] > 0): an HTTP status in error does not throw, as with
     * `http.get`. A GoToNext / Stop Virtual User is not an error: it goes through the catch.
     */
    fun generateTry(step: TryStep, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        builder.comment("NeoLoad Try…Catch${step.name?.let { " '$it'" } ?: ""}" +
            (if (step.catchAssertions) " (errors and failed assertions)" else " (errors)"))
        builder.openBlock("try")
        context.tryDepth++
        try {
            step.steps.forEachIndexed { i, s -> if (i > 0) builder.emptyLine(); stepGenerator(s, builder, context) }
        } finally {
            context.tryDepth--
        }
        builder.closeBlock()
        builder.openBlock("catch (e)")
        if (flowJumps(step.steps).isNotEmpty()) builder.line("if (nlFlow(e)) throw e; // NeoLoad GoToNext / Stop Virtual User: not an error, the catch steps are not played")
        trace(builder, context, "nlCatch(${context.currentNode}, e);")
        builder.line("console.error(`Try…Catch${step.name?.let { " " + it.replace("`", "'") } ?: ""}: \${e && e.message ? e.message : e} — catch steps played`);")
        step.catchSteps.forEach { s -> builder.emptyLine(); stepGenerator(s, builder, context) }
        builder.closeBlock()
    }

    fun generateSwitch(switchBlock: SwitchBlock, builder: K6ScriptBuilder, context: GeneratorContext, stepGenerator: (Step, K6ScriptBuilder, GeneratorContext) -> Unit) {
        val node = context.currentNode
        switchBlock.name?.let { builder.comment("Switch: $it") }
        val value = resolveOperand(switchBlock.value, context)

        builder.block("switch ($value)") {
            for ((index, case) in switchBlock.cases.withIndex()) {
                line("case '${escapeJs(case.value)}':")
                trace(this, context, "nlBr($node, $index);")
                for (step in case.steps) {
                    stepGenerator(step, this, context)
                }
                line("  break;")
            }
            switchBlock.defaultCase?.let { defaultCase ->
                line("default:")
                trace(this, context, "nlBr($node, -1);")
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
     * Resolves an operand that may contain ${variable} references. NeoLoad also accepts the bare name of a
     * variable (`var_nombre_total > 0`), resolved like `${var_nombre_total}`; any other word is a literal:
     * `${var_est_recevable} == true` compares with the text `true` (turning it into `ctx.true`, undefined,
     * meant the branch was never played).
     */
    private fun resolveOperand(operand: String, context: GeneratorContext): String {
        val resolved = context.variableInliner.resolveString(operand)
        if (resolved.hasVariables) return resolved.toJsLiteral()
        val name = operand.trim()
        if (name.matches(Regex("[a-zA-Z_][a-zA-Z0-9_.]*")) && context.variableInliner.isKnown(name)) {
            return context.variableInliner.resolveString("\${$name}").toJsLiteral()
        }
        return "'${escapeJs(operand)}'"
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
}

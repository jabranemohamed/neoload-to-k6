package com.neotys.k6.parser

import com.neotys.k6.model.*

/**
 * Dispatches step parsing based on the YAML map keys.
 * Each step type is identified by a specific key (request, transaction, delay, etc.).
 */
object StepParser {

    @Suppress("UNCHECKED_CAST")
    fun parse(map: Map<String, Any?>, ctx: ParserContext): Step? {
        return when {
            // Request
            map.containsKey("request") -> {
                val reqMap = map["request"]
                when (reqMap) {
                    is Map<*, *> -> RequestParser.parse(reqMap as Map<String, Any?>, ctx)?.let { RequestStep(it) }
                    else -> {
                        ctx.warn("Invalid request format: expected map")
                        null
                    }
                }
            }

            // Transaction
            map.containsKey("transaction") -> {
                val txMap = map["transaction"]
                when (txMap) {
                    is Map<*, *> -> parseTransaction(txMap as Map<String, Any?>, ctx)?.let { TransactionStep(it) }
                    else -> {
                        ctx.warn("Invalid transaction format: expected map")
                        null
                    }
                }
            }

            // Delay
            map.containsKey("delay") -> {
                val duration = map["delay"]?.toString() ?: "0s"
                DelayStep(duration = duration, name = map["name"] as? String)
            }

            // Think time
            map.containsKey("think-time") || map.containsKey("think_time") -> {
                val duration = (map["think-time"] ?: map["think_time"])?.toString() ?: "0s"
                ThinkTimeStep(
                    duration = duration,
                    name = map["name"] as? String,
                    variability = (map["variability"] as? Number)?.toDouble(),
                )
            }

            // Loop
            map.containsKey("loop") -> {
                val loopMap = map["loop"]
                when (loopMap) {
                    is Map<*, *> -> parseLoop(loopMap as Map<String, Any?>, ctx)?.let { LoopStep(it) }
                    else -> {
                        ctx.warn("Invalid loop format")
                        null
                    }
                }
            }

            // While
            map.containsKey("while") -> {
                val whileMap = map["while"]
                when (whileMap) {
                    is Map<*, *> -> parseWhile(whileMap as Map<String, Any?>, ctx)?.let { WhileStep(it) }
                    else -> {
                        ctx.warn("Invalid while format")
                        null
                    }
                }
            }

            // If/Then/Else
            map.containsKey("if") -> {
                val ifMap = map["if"]
                when (ifMap) {
                    is Map<*, *> -> parseIfThenElse(ifMap as Map<String, Any?>, ctx)?.let { IfStep(it) }
                    else -> {
                        ctx.warn("Invalid if format")
                        null
                    }
                }
            }

            // Switch
            map.containsKey("switch") -> {
                val switchMap = map["switch"]
                when (switchMap) {
                    is Map<*, *> -> parseSwitchBlock(switchMap as Map<String, Any?>, ctx)?.let { SwitchStep(it) }
                    else -> {
                        ctx.warn("Invalid switch format")
                        null
                    }
                }
            }

            // JavaScript
            map.containsKey("javascript") || map.containsKey("js") -> {
                val script = (map["javascript"] ?: map["js"])?.toString() ?: ""
                JavaScriptStep(name = map["name"] as? String, script = script)
            }

            // Unknown / custom action
            else -> {
                val type = map.keys.firstOrNull()?.toString() ?: "unknown"
                ctx.warn("Unknown step type: $type — treating as custom action")
                CustomActionStep(
                    type = type,
                    name = map["name"] as? String,
                    parameters = map.mapKeys { it.key.toString() }.mapValues { it.value?.toString() ?: "" },
                )
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseTransaction(map: Map<String, Any?>, ctx: ParserContext): Transaction? {
        val name = map["name"] as? String ?: "Unnamed Transaction"
        return ctx.withLocation("Transaction[$name]") {
            val steps = (map["steps"] as? List<*>)?.mapNotNull { step ->
                when (step) {
                    is Map<*, *> -> parse(step as Map<String, Any?>, ctx)
                    else -> null
                }
            } ?: emptyList()

            Transaction(
                name = name,
                description = map["description"] as? String,
                slaProfile = map["sla-profile"] as? String,
                steps = steps,
                assertions = UserPathParser.parseAssertions(map["assertions"], ctx),
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseLoop(map: Map<String, Any?>, ctx: ParserContext): Loop {
        val steps = (map["steps"] as? List<*>)?.mapNotNull { step ->
            when (step) {
                is Map<*, *> -> parse(step as Map<String, Any?>, ctx)
                else -> null
            }
        } ?: emptyList()

        return Loop(
            name = map["name"] as? String,
            count = (map["count"] as? Number)?.toInt() ?: 1,
            steps = steps,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseWhile(map: Map<String, Any?>, ctx: ParserContext): WhileLoop {
        val steps = (map["steps"] as? List<*>)?.mapNotNull { step ->
            when (step) {
                is Map<*, *> -> parse(step as Map<String, Any?>, ctx)
                else -> null
            }
        } ?: emptyList()

        return WhileLoop(
            name = map["name"] as? String,
            conditions = parseConditions(map["conditions"], ctx),
            match = MatchType.fromString(map["match"] as? String),
            maxIterations = (map["max-iterations"] as? Number)?.toInt() ?: 100,
            steps = steps,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseIfThenElse(map: Map<String, Any?>, ctx: ParserContext): IfThenElse {
        return IfThenElse(
            name = map["name"] as? String,
            conditions = parseConditions(map["conditions"], ctx),
            match = MatchType.fromString(map["match"] as? String),
            then = when (val thenVal = map["then"]) {
                is Map<*, *> -> UserPathParser.parseContainer(thenVal as Map<String, Any?>, ctx)
                else -> Container()
            },
            elseContainer = when (val elseVal = map["else"]) {
                is Map<*, *> -> UserPathParser.parseContainer(elseVal as Map<String, Any?>, ctx)
                else -> null
            },
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseSwitchBlock(map: Map<String, Any?>, ctx: ParserContext): SwitchBlock {
        val cases = (map["cases"] as? List<*>)?.mapNotNull { caseItem ->
            when (caseItem) {
                is Map<*, *> -> {
                    val caseMap = caseItem as Map<String, Any?>
                    val caseValue = caseMap["value"]?.toString() ?: return@mapNotNull null
                    val caseSteps = (caseMap["steps"] as? List<*>)?.mapNotNull { step ->
                        when (step) {
                            is Map<*, *> -> parse(step as Map<String, Any?>, ctx)
                            else -> null
                        }
                    } ?: emptyList()
                    SwitchCase(value = caseValue, steps = caseSteps)
                }
                else -> null
            }
        } ?: emptyList()

        return SwitchBlock(
            name = map["name"] as? String,
            value = map["value"]?.toString() ?: "",
            cases = cases,
            defaultCase = when (val defaultVal = map["default"]) {
                is Map<*, *> -> UserPathParser.parseContainer(defaultVal as Map<String, Any?>, ctx)
                else -> null
            },
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseConditions(value: Any?, ctx: ParserContext): List<Condition> {
        if (value == null) return emptyList()
        val list = value as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            when (item) {
                is Map<*, *> -> {
                    val condMap = item as Map<String, Any?>
                    Condition(
                        operand1 = condMap["operand1"]?.toString() ?: condMap["left"]?.toString() ?: "",
                        operator = ConditionOperator.fromString(
                            condMap["operator"]?.toString() ?: condMap["op"]?.toString() ?: "equals"
                        ),
                        operand2 = condMap["operand2"]?.toString() ?: condMap["right"]?.toString(),
                    )
                }
                is String -> parseConditionString(item, ctx)
                else -> null
            }
        }
    }

    /**
     * Parses a condition string like "'${var}' equals 'value'" into a Condition object.
     */
    private fun parseConditionString(condition: String, ctx: ParserContext): Condition? {
        val operators = listOf(
            "not_equals", "not_contains", "not_exists",
            "equals", "contains", "starts_with", "ends_with", "matches",
            "exists", "greater_than", "less_than", "greater_or_equal", "less_or_equal",
            "!=", "==", ">=", "<=", ">", "<",
        )

        for (op in operators) {
            val index = condition.indexOf(" $op ", ignoreCase = true)
            if (index >= 0) {
                val left = condition.substring(0, index).trim().removeSurrounding("'").removeSurrounding("\"")
                val right = condition.substring(index + op.length + 2).trim().removeSurrounding("'").removeSurrounding("\"")
                return Condition(
                    operand1 = left,
                    operator = ConditionOperator.fromString(op),
                    operand2 = right.ifEmpty { null },
                )
            }
        }

        ctx.warn("Could not parse condition: $condition")
        return Condition(operand1 = condition, operator = ConditionOperator.EQUALS, operand2 = "true")
    }
}

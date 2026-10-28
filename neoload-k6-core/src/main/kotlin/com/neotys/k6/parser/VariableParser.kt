package com.neotys.k6.parser

import com.neotys.k6.model.*

/**
 * Parses variable definitions from YAML maps.
 * Supports all 5 NeoLoad variable types.
 */
object VariableParser {

    @Suppress("UNCHECKED_CAST")
    fun parse(map: Map<String, Any?>, ctx: ParserContext): Variable? {
        val name = map["name"] as? String
        if (name == null) {
            ctx.warn("Variable missing 'name' field, skipping")
            return null
        }

        return ctx.withLocation("Variable[$name]") {
            when {
                // Constant variable
                map.containsKey("value") -> {
                    ConstantVariable(
                        name = name,
                        value = map["value"]?.toString() ?: "",
                        description = map["description"] as? String,
                        changePolicy = ChangePolicy.fromString(map["change-policy"] as? String),
                        scope = VariableScope.fromString(map["scope"] as? String),
                    )
                }

                // File variable
                map.containsKey("path") || map.containsKey("file") -> {
                    val columns = (map["column-names"] ?: map["columns"]) as? List<*>
                    FileVariable(
                        name = name,
                        path = (map["path"] ?: map["file"])?.toString() ?: "",
                        columnNames = columns?.map { it.toString() } ?: emptyList(),
                        delimiter = map["delimiter"] as? String ?: ",",
                        isFirstLineHeader = map["is-first-line-header"] as? Boolean
                            ?: map["first-line-header"] as? Boolean ?: true,
                        startFromLine = (map["start-from-line"] as? Number)?.toInt() ?: 1,
                        order = FileOrder.fromString(map["order"] as? String),
                        description = map["description"] as? String,
                        changePolicy = ChangePolicy.fromString(map["change-policy"] as? String),
                        scope = VariableScope.fromString(map["scope"] as? String),
                    )
                }

                // Counter variable
                map.containsKey("start") || map.containsKey("counter") -> {
                    CounterVariable(
                        name = name,
                        start = (map["start"] as? Number)?.toInt() ?: 1,
                        end = (map["end"] as? Number)?.toInt() ?: Int.MAX_VALUE,
                        increment = (map["increment"] as? Number)?.toInt() ?: 1,
                        description = map["description"] as? String,
                        changePolicy = ChangePolicy.fromString(map["change-policy"] as? String),
                        scope = VariableScope.fromString(map["scope"] as? String),
                    )
                }

                // Random number variable
                map.containsKey("min") || map.containsKey("random") -> {
                    RandomNumberVariable(
                        name = name,
                        min = (map["min"] as? Number)?.toInt() ?: 0,
                        max = (map["max"] as? Number)?.toInt() ?: 100,
                        predictable = map["predictable"] as? Boolean ?: false,
                        description = map["description"] as? String,
                        changePolicy = ChangePolicy.fromString(map["change-policy"] as? String),
                        scope = VariableScope.fromString(map["scope"] as? String),
                    )
                }

                // JavaScript variable
                map.containsKey("script") || map.containsKey("javascript") -> {
                    JavaScriptVariable(
                        name = name,
                        script = (map["script"] ?: map["javascript"])?.toString() ?: "",
                        description = map["description"] as? String,
                        changePolicy = ChangePolicy.fromString(map["change-policy"] as? String),
                        scope = VariableScope.fromString(map["scope"] as? String),
                    )
                }

                else -> {
                    ctx.warn("Unknown variable type for '$name', treating as constant with empty value")
                    ConstantVariable(
                        name = name,
                        value = "",
                        description = map["description"] as? String,
                    )
                }
            }
        }
    }
}

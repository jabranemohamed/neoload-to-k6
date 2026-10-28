package com.neotys.k6.parser

import com.neotys.k6.model.*

/**
 * Parses a User Path definition from a YAML map.
 */
object UserPathParser {

    @Suppress("UNCHECKED_CAST")
    fun parse(map: Map<String, Any?>, ctx: ParserContext): UserPath? {
        val name = map["name"] as? String
        if (name == null) {
            ctx.warn("User path missing 'name' field, skipping")
            return null
        }

        return ctx.withLocation("UserPath[$name]") {
            UserPath(
                name = name,
                description = map["description"] as? String,
                userSession = UserSession.fromString(map["user-session"] as? String),
                init = parseContainerField(map["init"], ctx, "init"),
                actions = parseContainerField(map["actions"], ctx, "actions") ?: Container(),
                end = parseContainerField(map["end"], ctx, "end"),
                assertions = parseAssertions(map["assertions"], ctx),
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseContainerField(value: Any?, ctx: ParserContext, label: String): Container? {
        if (value == null) return null
        return ctx.withLocation(label) {
            when (value) {
                is Map<*, *> -> parseContainer(value as Map<String, Any?>, ctx)
                else -> {
                    ctx.warn("Expected map for container '$label', got ${value::class.simpleName}")
                    null
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun parseContainer(map: Map<String, Any?>, ctx: ParserContext): Container {
        val steps = (map["steps"] as? List<*>)?.mapNotNull { step ->
            when (step) {
                is Map<*, *> -> StepParser.parse(step as Map<String, Any?>, ctx)
                else -> null
            }
        } ?: emptyList()

        return Container(
            name = map["name"] as? String,
            slaProfile = map["sla-profile"] as? String ?: map["sla_profile"] as? String,
            steps = steps,
            assertions = parseAssertions(map["assertions"], ctx),
        )
    }

    @Suppress("UNCHECKED_CAST")
    fun parseAssertions(value: Any?, ctx: ParserContext): List<Assertion> {
        if (value == null) return emptyList()
        val list = value as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            when (item) {
                is Map<*, *> -> parseAssertion(item as Map<String, Any?>, ctx)
                is String -> Assertion(contains = item)
                else -> null
            }
        }
    }

    private fun parseAssertion(map: Map<String, Any?>, ctx: ParserContext): Assertion {
        return Assertion(
            name = map["name"] as? String,
            xpath = map["xpath"] as? String,
            jsonpath = map["jsonpath"] as? String,
            contains = map["contains"] as? String,
            regexp = map["regexp"] as? String,
            not = map["not"] as? Boolean ?: false,
            statusCode = (map["status-code"] ?: map["status_code"] ?: map["statusCode"])?.toString()?.toIntOrNull(),
            headerName = map["header-name"] as? String ?: map["header_name"] as? String,
            headerValue = map["header-value"] as? String ?: map["header_value"] as? String,
        )
    }
}

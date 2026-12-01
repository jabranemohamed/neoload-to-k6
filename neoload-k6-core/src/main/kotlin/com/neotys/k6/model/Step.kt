package com.neotys.k6.model

/**
 * Sealed interface representing all possible step types in a NeoLoad User Path.
 * This is the central type hierarchy that parsers produce and generators consume.
 */
sealed interface Step

/** An HTTP request step. */
data class RequestStep(val request: Request) : Step

/** A named transaction grouping steps for metrics. */
data class TransactionStep(val transaction: Transaction) : Step

/** A fixed delay (think time). */
data class DelayStep(val duration: String, val name: String? = null) : Step

/** A think time with optional variability. */
data class ThinkTimeStep(
    val duration: String,
    val name: String? = null,
    val variability: Double? = null, // percentage 0.0-1.0
) : Step

/** A counted loop. */
data class LoopStep(val loop: Loop) : Step

/** A conditional while loop. */
data class WhileStep(val whileLoop: WhileLoop) : Step

/** An if/then/else conditional branch. */
data class IfStep(val ifThenElse: IfThenElse) : Step

/** A switch/case branch. */
data class SwitchStep(val switch: SwitchBlock) : Step

/**
 * An inline JavaScript step. [definedVariables] are the NeoLoad variables the script sets
 * (`context.variableManager.setValue("x", …)`): they live in `ctx` like extracted values.
 */
data class JavaScriptStep(
    val name: String? = null,
    val script: String,
    val definedVariables: List<String> = emptyList(),
    /** Script as written in NeoLoad, before conversion (null when unknown). */
    val originalScript: String? = null,
    /** NeoLoad GoToNext / Stop Virtual User action (not a script): generated as a jump by K6Generator. */
    val flow: FlowJump? = null,
) : Step

/**
 * NeoLoad actions that leave the iteration: « Go To Next Iteration » and « Stop Virtual User » (with or without
 * « start a new virtual user »). In k6 they are thrown up to the iteration (`throw NL_GOTO_NEXT`), since a `return`
 * would only leave the `group()` callback of the enclosing transaction.
 */
enum class FlowJump {
    /** The rest of the iteration is skipped, the next iteration starts (End only after the last one). */
    GOTO_NEXT,
    /** The End is played, then the virtual user plays nothing more. */
    STOP_VU,
    /** The End is played, then the virtual user starts again as a new one (its Init is played again). */
    NEW_VU,
}

/** NeoLoad GoToNext / Stop Virtual User steps of [steps], nested containers included. */
fun flowJumps(steps: List<Step>): List<FlowJump> = flattenSteps(steps).mapNotNull { (it as? JavaScriptStep)?.flow }.toList()

/**
 * A Kafka message publication (NeoLoad KafkaSendAction) — generated as xk6-kafka v2 code.
 * Security (SASL/TLS) and schema-registry settings come from the NeoLoad action parameters.
 */
data class KafkaSendStep(
    val name: String,
    val topic: String,
    val bootstrapServers: String,
    val key: String? = null,
    val value: String = "",
    /** Record headers (NeoLoad format "Key=Value,Key=Value" already parsed). */
    val headers: Map<String, String> = emptyMap(),
    val keySerializer: String? = null,
    val valueSerializer: String? = null,
    val schemaRegistryUrl: String? = null,
    /** Schema-registry subject of the key / value (NeoLoad key.schema / value.schema). */
    val keySchema: String? = null,
    val valueSchema: String? = null,
    /** PLAINTEXT, SSL, SASL_PLAINTEXT or SASL_SSL (NeoLoad security.protocol). */
    val securityProtocol: String? = null,
    /** PLAIN, SCRAM-SHA-256, SCRAM-SHA-512... (NeoLoad sasl.mechanism). */
    val saslMechanism: String? = null,
    val saslUsername: String? = null,
    /** Clear-text password found in sasl.jaas.config; never copied in the generated script. */
    val saslPassword: String? = null,
    /** Schema-registry basic-auth user (NeoLoad basic.auth.user.info "user:password"); password never copied. */
    val schemaRegistryUser: String? = null,
    val sslTruststoreLocation: String? = null,
    val acks: String? = null,
    val compressionType: String? = null,
    /** Every raw NeoLoad parameter (for the conversion report and unhandled settings). */
    val properties: Map<String, String> = emptyMap(),
) : Step {
    val usesAvroValue: Boolean get() = valueSerializer?.contains("Avro", ignoreCase = true) == true
    val usesAvroKey: Boolean get() = keySerializer?.contains("Avro", ignoreCase = true) == true
    val usesSasl: Boolean get() = securityProtocol?.startsWith("SASL", ignoreCase = true) == true || saslMechanism != null
    val usesTls: Boolean get() = securityProtocol?.endsWith("SSL", ignoreCase = true) == true
}

/** NeoLoad "SQL Connection" advanced action — generated as a module-scope xk6-sql database handle. */
data class SqlConnectionStep(
    val name: String,
    val connectionName: String,
    /** JDBC URL as written in NeoLoad (jdbc:postgresql://host:5432/db?sslmode=require). */
    val connectionUrl: String,
    val user: String? = null,
    /** Clear-text password if NeoLoad stored it unencrypted; never copied in the generated script. */
    val password: String? = null,
    /** True when NeoLoad stored the password encrypted (value unusable). */
    val passwordEncrypted: Boolean = false,
    val driverClassName: String? = null,
    val autoCommit: Boolean? = null,
    /** Extra "connection.<property>" parameters. */
    val properties: Map<String, String> = emptyMap(),
) : Step

enum class SqlStatementType {
    QUERY, UPDATE;

    companion object {
        fun fromString(value: String?): SqlStatementType =
            if (value?.trim().equals("QUERY", ignoreCase = true)) QUERY else UPDATE
    }
}

/** NeoLoad "SQL" (statement) advanced action — generated as db.query() / db.exec(). */
data class SqlStatementStep(
    val name: String,
    val connectionName: String,
    val type: SqlStatementType,
    val statement: String,
    /** NeoLoad variable receiving the result set (variableName, variableName_col, variableName_col_N...). */
    val variableName: String? = null,
    val includeQueryResults: Boolean = true,
    val batchSize: Int? = null,
    val autoCommit: Boolean? = null,
) : Step

/** NeoLoad "SQL Disconnection" advanced action — db.close() in teardown(). */
data class SqlDisconnectionStep(
    val name: String,
    val connectionName: String,
) : Step

/**
 * NeoLoad Try…Catch: the try steps run; if one of them fails (error or, when [catchAssertions], failed
 * assertion) NeoLoad jumps to the catch steps. Generated as a JavaScript try { } catch (e) { }.
 */
data class TryStep(
    val name: String? = null,
    val steps: List<Step> = emptyList(),
    val catchSteps: List<Step> = emptyList(),
    val catchErrors: Boolean = true,
    val catchAssertions: Boolean = false,
) : Step

/**
 * NeoLoad SAP GUI advanced action (SapConnect, SapSetText, SapPress, SapClick…), generated as
 * xk6-sapgui code (SAP GUI Scripting API, Windows). [parameters] are the NeoLoad parameters
 * (objectId, value, key, caretPosition…), without the encrypted ones, whose names are in [encrypted].
 */
data class SapStep(
    /** NeoLoad action type without the "Sap" prefix: Connect, SetText, Press, Click… */
    val action: String,
    val name: String,
    val parameters: Map<String, String> = emptyMap(),
    val encrypted: Set<String> = emptySet(),
    val uid: String? = null,
    /** Screen recorded by NeoLoad for this action (recorded-screenshots/sc_….jpg), relative to the project. */
    val screenshot: String? = null,
    /** Text read by a SapRead action during the recording (recorded-responses/res_…). */
    val recordedResponse: String? = null,
) : Step {
    val objectId: String? get() = parameters["objectId"]?.takeIf { it.isNotBlank() }
    val objectType: String? get() = parameters["objectType"]?.takeIf { it.isNotBlank() }
}

/** Nested step lists of a container step (transaction, loop, if/else, switch, try/catch), in execution order. */
val Step.children: List<List<Step>>
    get() = when (this) {
        is TransactionStep -> listOf(transaction.steps)
        is LoopStep -> listOf(loop.steps)
        is WhileStep -> listOf(whileLoop.steps)
        is IfStep -> listOfNotNull(ifThenElse.then.steps, ifThenElse.elseContainer?.steps)
        is SwitchStep -> switch.cases.map { it.steps } + listOfNotNull(switch.defaultCase?.steps)
        is TryStep -> listOf(steps, catchSteps)
        else -> emptyList()
    }

/** Every step of [steps] and of their nested containers, depth first, in execution order. */
fun flattenSteps(steps: List<Step>): Sequence<Step> = sequence {
    for (s in steps) {
        yield(s)
        for (c in s.children) yieldAll(flattenSteps(c))
    }
}

/** A custom action step (protocol-specific, e.g. Citrix). */
data class CustomActionStep(
    val type: String,
    val name: String? = null,
    val parameters: Map<String, String> = emptyMap(),
) : Step

// --- Flow control structures ---

data class Loop(
    val name: String? = null,
    val count: Int = 1,
    val steps: List<Step> = emptyList(),
)

data class WhileLoop(
    val name: String? = null,
    val conditions: List<Condition> = emptyList(),
    val match: MatchType = MatchType.ANY,
    val maxIterations: Int = 100,
    val steps: List<Step> = emptyList(),
)

data class IfThenElse(
    val name: String? = null,
    val conditions: List<Condition> = emptyList(),
    val match: MatchType = MatchType.ANY,
    val then: Container = Container(),
    val elseContainer: Container? = null,
)

data class SwitchBlock(
    val name: String? = null,
    val value: String,
    val cases: List<SwitchCase> = emptyList(),
    val defaultCase: Container? = null,
)

data class SwitchCase(
    val value: String,
    val steps: List<Step> = emptyList(),
)

data class Condition(
    val operand1: String,
    val operator: ConditionOperator,
    val operand2: String? = null,
)

enum class ConditionOperator {
    EQUALS,
    NOT_EQUALS,
    CONTAINS,
    NOT_CONTAINS,
    STARTS_WITH,
    ENDS_WITH,
    MATCHES,
    EXISTS,
    NOT_EXISTS,
    GREATER_THAN,
    LESS_THAN,
    GREATER_OR_EQUAL,
    LESS_OR_EQUAL;

    companion object {
        fun fromString(value: String): ConditionOperator = when (value.lowercase().replace(" ", "_")) {
            "equals", "==" -> EQUALS
            "not_equals", "!=" -> NOT_EQUALS
            "contains" -> CONTAINS
            "not_contains" -> NOT_CONTAINS
            "starts_with" -> STARTS_WITH
            "ends_with" -> ENDS_WITH
            "matches", "match_regexp" -> MATCHES
            "exists" -> EXISTS
            "not_exists" -> NOT_EXISTS
            "greater_than", "greater", ">" -> GREATER_THAN
            "less_than", "less", "<" -> LESS_THAN
            "greater_or_equal", ">=" -> GREATER_OR_EQUAL
            "less_or_equal", "<=" -> LESS_OR_EQUAL
            else -> EQUALS
        }
    }
}

enum class MatchType {
    ANY, ALL;

    companion object {
        fun fromString(value: String?): MatchType = when (value?.lowercase()) {
            "all" -> ALL
            else -> ANY
        }
    }
}

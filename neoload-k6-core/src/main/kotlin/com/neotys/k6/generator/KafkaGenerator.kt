package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates xk6-kafka v2.1.0 code for Kafka steps (NeoLoad KafkaSendAction).
 *
 * Producers are declared once at module scope (init context) per unique
 * (bootstrapServers, topic) pair, then reused by every produce() call.
 * Requires a k6 binary built with the extension:
 *   CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0
 */
object KafkaGenerator {

    /**
     * Collects all Kafka steps of a User Path (init, actions, end), recursively.
     */
    fun collectKafkaSteps(userPath: UserPath): List<KafkaSendStep> {
        val result = mutableListOf<KafkaSendStep>()

        fun scan(steps: List<Step>) {
            for (step in steps) {
                when (step) {
                    is KafkaSendStep -> result.add(step)
                    is TransactionStep -> scan(step.transaction.steps)
                    is LoopStep -> scan(step.loop.steps)
                    is WhileStep -> scan(step.whileLoop.steps)
                    is IfStep -> {
                        scan(step.ifThenElse.then.steps)
                        step.ifThenElse.elseContainer?.let { scan(it.steps) }
                    }
                    is SwitchStep -> {
                        step.switch.cases.forEach { scan(it.steps) }
                        step.switch.defaultCase?.let { scan(it.steps) }
                    }
                    else -> {}
                }
            }
        }

        userPath.init?.let { scan(it.steps) }
        scan(userPath.actions.steps)
        userPath.end?.let { scan(it.steps) }
        return result
    }

    /**
     * Generates module-scope declarations: broker constants (with __ENV override),
     * a SchemaRegistry instance for string serdes, and one Producer per unique
     * (bootstrapServers, topic) pair. Registers producer names in the context.
     */
    fun generateDeclarations(
        kafkaSteps: List<KafkaSendStep>,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
    ) {
        if (kafkaSteps.isEmpty()) return
        context.imports.needKafkaProducer()

        builder.emptyLine()
        builder.comment("=== Kafka producers (xk6-kafka v2.1.0) ===")
        builder.comment("Requires: CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0")

        // One broker-list constant per unique bootstrap.servers value
        val uniqueBootstraps = kafkaSteps.map { it.bootstrapServers }.distinct()
        val brokerConstMap = mutableMapOf<String, String>()
        uniqueBootstraps.forEachIndexed { index, bootstrap ->
            val constName = if (uniqueBootstraps.size == 1) "KAFKA_BROKERS" else "KAFKA_BROKERS_${index + 1}"
            brokerConstMap[bootstrap] = constName
            builder.line("const $constName = (__ENV.$constName || '${escapeJs(bootstrap)}').split(',');")
        }

        builder.line("const schemaRegistry = new SchemaRegistry();")

        // One Producer per unique (bootstrapServers, topic) pair
        val usedNames = mutableSetOf<String>()
        for (step in kafkaSteps) {
            val producerKey = producerKey(step)
            if (context.kafkaProducerMap.containsKey(producerKey)) continue

            var producerName = "kafkaProducer_${SanitizeName.toJsIdentifier(step.topic)}"
            var suffix = 2
            while (!usedNames.add(producerName)) {
                producerName = "kafkaProducer_${SanitizeName.toJsIdentifier(step.topic)}_$suffix"
                suffix++
            }
            context.kafkaProducerMap[producerKey] = producerName

            builder.line("const $producerName = new Producer({")
            builder.line("  brokers: ${brokerConstMap[step.bootstrapServers]},")
            builder.line("  topic: '${escapeJs(step.topic)}',")
            builder.line("});")
        }
    }

    /**
     * Generates a produce() call for a single Kafka step.
     */
    fun generate(step: KafkaSendStep, builder: K6ScriptBuilder, context: GeneratorContext) {
        val producerName = context.kafkaProducerMap[producerKey(step)]
        if (producerName == null) {
            // Should not happen: declarations are generated from the same collected steps
            builder.comment("WARNING: Kafka producer not declared for topic '${step.topic}'")
            context.warnings.add("Kafka step '${step.name}': producer declaration missing")
            return
        }

        builder.comment("Kafka: ${step.name} → topic '${step.topic}'")
        builder.line("$producerName.produce({")
        builder.line("  messages: [{")
        step.key?.let { key ->
            val keyExpr = context.variableInliner.resolveString(key).toJsLiteral()
            builder.line("    key: schemaRegistry.serialize({ data: $keyExpr, schemaType: SCHEMA_TYPE_STRING }),")
        }
        val valueExpr = context.variableInliner.resolveString(step.value).toJsLiteral()
        builder.line("    value: schemaRegistry.serialize({ data: $valueExpr, schemaType: SCHEMA_TYPE_STRING }),")
        builder.line("  }],")
        builder.line("});")
    }

    /**
     * Generates producer.close() calls (for teardown).
     */
    fun generateTeardownCloses(builder: K6ScriptBuilder, context: GeneratorContext) {
        if (context.kafkaProducerMap.isEmpty()) return
        builder.comment("Close Kafka producers")
        for (producerName in context.kafkaProducerMap.values) {
            builder.line("$producerName.close();")
        }
    }

    private fun producerKey(step: KafkaSendStep): String = "${step.bootstrapServers}|${step.topic}"

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
}

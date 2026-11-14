package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates xk6-kafka v2.1.0 code for Kafka steps (NeoLoad KafkaSendAction).
 *
 * Producers are declared once at module scope (init context) per unique
 * (bootstrapServers, topic) pair, then reused by every produce() call. SASL / TLS settings
 * and the schema registry (Avro) come from the NeoLoad action parameters; secrets are never
 * copied in the script (KAFKA_SASL_PASSWORD, KAFKA_CA_PEM environment variables).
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
                    is TryStep -> { scan(step.steps); scan(step.catchSteps) }
                    else -> {}
                }
            }
        }

        userPath.init?.let { scan(it.steps) }
        scan(userPath.actions.steps)
        userPath.end?.let { scan(it.steps) }
        return result
    }

    /** True if the User Path publishes to Kafka. */
    fun usesKafka(userPath: UserPath): Boolean = collectKafkaSteps(userPath).isNotEmpty()

    /**
     * Generates module-scope declarations: broker constants (with __ENV override),
     * SASL/TLS configuration, SchemaRegistry instances and one Producer per unique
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
        mark(builder, context, "kafka-config", "Configuration Kafka", "xk6-kafka v2.1.0")
        builder.comment("=== Kafka producers (xk6-kafka v2.1.0) ===")
        builder.comment("Requires: CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0")

        // One broker-list constant per unique bootstrap.servers value
        val uniqueBootstraps = kafkaSteps.map { it.bootstrapServers }.distinct()
        val brokerConstMap = mutableMapOf<String, String>()
        mark(builder, context, "kafka-brokers", "Brokers", uniqueBootstraps.joinToString(" ; "))
        uniqueBootstraps.forEachIndexed { index, bootstrap ->
            val constName = if (uniqueBootstraps.size == 1) "KAFKA_BROKERS" else "KAFKA_BROKERS_${index + 1}"
            brokerConstMap[bootstrap] = constName
            builder.line("const $constName = (__ENV.$constName || '${escapeJs(bootstrap)}').split(',');")
        }
        endMark(builder, context)

        // Security: SASL / TLS (shared by every producer of the script)
        val secured = kafkaSteps.firstOrNull { it.usesSasl || it.usesTls }
        var saslConst: String? = null
        var tlsConst: String? = null
        if (secured != null) {
            if (secured.usesSasl) {
                saslConst = "KAFKA_SASL"
                val algorithm = saslAlgorithm(secured.saslMechanism)
                context.imports.needKafkaConstant(algorithm)
                mark(builder, context, "kafka-credentials", "Identifiants SASL", "${secured.securityProtocol ?: "SASL"} / ${secured.saslMechanism ?: "PLAIN"} — KAFKA_SASL_USERNAME, KAFKA_SASL_PASSWORD")
                builder.line("const KAFKA_SASL_USERNAME = __ENV.KAFKA_SASL_USERNAME || '${escapeJs(secured.saslUsername ?: "")}';")
                builder.line("const KAFKA_SASL_PASSWORD = __ENV.KAFKA_SASL_PASSWORD || ''; // not copied from NeoLoad (sasl.jaas.config): set KAFKA_SASL_PASSWORD")
                builder.line("const $saslConst = { username: KAFKA_SASL_USERNAME, password: KAFKA_SASL_PASSWORD, algorithm: $algorithm };")
                if (secured.saslPassword != null) {
                    context.warnings.add("Kafka: SASL password not copied in the script — set KAFKA_SASL_PASSWORD at run time (mechanism ${secured.saslMechanism ?: "PLAIN"})")
                }
                endMark(builder, context)
            }
            if (secured.usesTls) {
                tlsConst = "KAFKA_TLS"
                context.imports.needKafkaConstant("TLS_1_2")
                mark(builder, context, "kafka-tls", "TLS", secured.sslTruststoreLocation?.let { "truststore $it → KAFKA_CA_PEM" } ?: "KAFKA_CA_PEM, KAFKA_TLS_INSECURE")
                if (secured.sslTruststoreLocation != null) {
                    builder.comment("NeoLoad truststore: ${secured.sslTruststoreLocation} (JKS). Export the CA to PEM for k6:")
                    builder.comment("  keytool -exportcert -rfc -keystore <truststore.jks> -alias <alias> -file kafka-ca.pem")
                }
                builder.line("const KAFKA_CA_PEM = __ENV.KAFKA_CA_PEM || ''; // path of the CA certificate (PEM); empty = system CAs")
                builder.line("const $tlsConst = {")
                builder.line("  enableTls: true,")
                builder.line("  insecureSkipTlsVerify: (__ENV.KAFKA_TLS_INSECURE || 'false') === 'true',")
                builder.line("  minVersion: TLS_1_2,")
                builder.line("  ...(KAFKA_CA_PEM ? { serverCaPem: KAFKA_CA_PEM } : {}),")
                builder.line("};")
                endMark(builder, context)
            }
        }

        // Schema registry: one instance per URL (plain one for string serdes when none is configured)
        val registryConstMap = mutableMapOf<String?, String>()
        val registryUrls = kafkaSteps.map { it.schemaRegistryUrl }.distinct()
        registryUrls.forEachIndexed { index, url ->
            if (url == null) {
                registryConstMap[null] = "schemaRegistry"
                builder.line("const schemaRegistry = new SchemaRegistry();")
            } else {
                mark(builder, context, "kafka-registry", "Schema registry", url)
                val constName = if (registryUrls.filterNotNull().size == 1) "schemaRegistry" else "schemaRegistry${index + 1}"
                registryConstMap[url] = constName
                val envName = if (constName == "schemaRegistry") "SCHEMA_REGISTRY_URL" else "SCHEMA_REGISTRY_URL_${index + 1}"
                builder.line("const $envName = __ENV.$envName || '${escapeJs(url)}';")
                val opts = mutableListOf("url: $envName")
                if (tlsConst != null && url.startsWith("https", ignoreCase = true)) opts.add("tls: $tlsConst")
                val registryStep = kafkaSteps.first { it.schemaRegistryUrl == url }
                val registryUser = registryStep.schemaRegistryUser
                if (registryUser != null) {
                    val userEnv = if (constName == "schemaRegistry") "SCHEMA_REGISTRY_USERNAME" else "SCHEMA_REGISTRY_USERNAME_${index + 1}"
                    val pwdEnv = if (constName == "schemaRegistry") "SCHEMA_REGISTRY_PASSWORD" else "SCHEMA_REGISTRY_PASSWORD_${index + 1}"
                    builder.line("const $userEnv = __ENV.$userEnv || '${escapeJs(registryUser)}';")
                    builder.line("const $pwdEnv = __ENV.$pwdEnv || ${if (saslConst != null) "KAFKA_SASL_PASSWORD" else "''"}; // basic.auth.user.info password not copied: set $pwdEnv")
                    opts.add("basicAuth: { username: $userEnv, password: $pwdEnv }")
                    context.warnings.add("Kafka: schema registry password (basic.auth.user.info) not copied in the script — set $pwdEnv at run time")
                } else if (saslConst != null) {
                    opts.add("basicAuth: { username: KAFKA_SASL_USERNAME, password: KAFKA_SASL_PASSWORD }")
                }
                builder.line("const $constName = new SchemaRegistry({ ${opts.joinToString(", ")} });")
                endMark(builder, context)
            }
        }
        if (registryConstMap.isEmpty()) builder.line("const schemaRegistry = new SchemaRegistry();")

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
            context.kafkaRegistryMap[producerKey] = registryConstMap[step.schemaRegistryUrl] ?: registryConstMap[null] ?: "schemaRegistry"

            mark(builder, context, "kafka-producer", "Producteur ${step.topic}", step.bootstrapServers)
            builder.line("const $producerName = new Producer({")
            builder.line("  brokers: ${brokerConstMap[step.bootstrapServers]},")
            builder.line("  topic: '${escapeJs(step.topic)}',")
            step.acks?.let { acks ->
                val v = when (acks.lowercase()) { "all" -> "-1"; else -> acks.toIntOrNull()?.toString() }
                if (v != null) builder.line("  requiredAcks: $v,")
            }
            step.compressionType?.let { comp ->
                val codec = when (comp.lowercase()) {
                    "gzip" -> "CODEC_GZIP"; "snappy" -> "CODEC_SNAPPY"; "lz4" -> "CODEC_LZ4"; "zstd" -> "CODEC_ZSTD"; else -> null
                }
                if (codec != null) {
                    context.imports.needKafkaConstant(codec)
                    builder.line("  compression: $codec,")
                }
            }
            if (saslConst != null && (step.usesSasl || step.usesTls)) builder.line("  sasl: $saslConst,")
            if (tlsConst != null && step.usesTls) builder.line("  tls: $tlsConst,")
            builder.line("});")
            endMark(builder, context)
        }
        endMark(builder, context)
    }

    private fun mark(builder: K6ScriptBuilder, context: GeneratorContext, kind: String, name: String, detail: String? = null) {
        if (context.sourceMap) builder.line(SourceMapMarkers.begin(kind, name, detail))
    }

    private fun endMark(builder: K6ScriptBuilder, context: GeneratorContext) {
        if (context.sourceMap) builder.line(SourceMapMarkers.end())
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
        val registry = context.kafkaRegistryMap[producerKey(step)] ?: "schemaRegistry"

        builder.comment("Kafka: ${step.name} → topic '${step.topic}'")
        builder.line("$producerName.produce({")
        builder.line("  messages: [{")
        step.key?.let { key ->
            val keyExpr = context.variableInliner.resolveString(key).toJsLiteral()
            if (step.usesAvroKey) {
                context.imports.needKafkaConstant("SCHEMA_TYPE_AVRO")
                val subject = step.keySchema ?: "${step.topic}-key"
                builder.line("    key: $registry.serialize({ data: JSON.parse($keyExpr), schema: $registry.getSchema({ subject: '${escapeJs(subject)}' }), schemaType: SCHEMA_TYPE_AVRO }),")
            } else {
                builder.line("    key: $registry.serialize({ data: $keyExpr, schemaType: SCHEMA_TYPE_STRING }),")
            }
        }
        val valueExpr = context.variableInliner.resolveString(step.value).toJsLiteral()
        if (step.usesAvroValue) {
            context.imports.needKafkaConstant("SCHEMA_TYPE_AVRO")
            val subject = step.valueSchema ?: "${step.topic}-value"
            builder.line("    value: $registry.serialize({")
            builder.line("      data: JSON.parse($valueExpr),")
            builder.line("      schema: $registry.getSchema({ subject: '${escapeJs(subject)}' }), // latest version from the registry")
            builder.line("      schemaType: SCHEMA_TYPE_AVRO,")
            builder.line("    }),")
        } else {
            builder.line("    value: $registry.serialize({ data: $valueExpr, schemaType: SCHEMA_TYPE_STRING }),")
        }
        if (step.headers.isNotEmpty()) {
            builder.line("    headers: {")
            for ((k, v) in step.headers) {
                builder.line("      '${escapeJs(k)}': ${context.variableInliner.resolveString(v).toJsLiteral()},")
            }
            builder.line("    },")
        }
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

    /** NeoLoad sasl.mechanism → xk6-kafka SASL_MECHANISMS constant. */
    fun saslAlgorithm(mechanism: String?): String = when (mechanism?.trim()?.uppercase()?.replace('_', '-')) {
        "SCRAM-SHA-256" -> "SASL_SCRAM_SHA256"
        "SCRAM-SHA-512" -> "SASL_SCRAM_SHA512"
        "GSSAPI" -> "SASL_GSSAPI"
        "AWS-MSK-IAM", "AWS-IAM" -> "SASL_AWS_IAM"
        else -> "SASL_PLAIN"
    }

    private fun producerKey(step: KafkaSendStep): String = "${step.bootstrapServers}|${step.topic}"

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
}

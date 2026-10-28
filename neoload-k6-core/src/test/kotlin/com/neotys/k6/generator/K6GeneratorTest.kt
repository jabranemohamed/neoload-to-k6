package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.parser.NeoLoadYamlParser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class K6GeneratorTest {

    private val parser = NeoLoadYamlParser()
    private val generator = K6Generator()

    @Test
    fun `should generate basic GET request`() {
        val project = NeoLoadProject(
            servers = listOf(Server(name = "api", host = "api.example.com")),
            userPaths = listOf(
                UserPath(
                    name = "Simple Test",
                    actions = Container(
                        steps = listOf(
                            RequestStep(Request(url = "/health", server = "api", method = HttpMethod.GET))
                        )
                    )
                )
            )
        )

        val result = generator.generate(project.userPaths[0], project)

        assertThat(result.fileName).isEqualTo("simple-test.js")
        assertThat(result.content).contains("import http from 'k6/http';")
        assertThat(result.content).contains("http.get(")
        assertThat(result.content).contains("BASE_URL")
    }

    @Test
    fun `should generate POST with JSON body and extractors`() {
        val project = NeoLoadProject(
            servers = listOf(Server(name = "api", host = "api.example.com")),
            userPaths = listOf(
                UserPath(
                    name = "Login Test",
                    actions = Container(
                        steps = listOf(
                            TransactionStep(Transaction(
                                name = "Login",
                                steps = listOf(
                                    RequestStep(Request(
                                        name = "POST Login",
                                        url = "/api/login",
                                        server = "api",
                                        method = HttpMethod.POST,
                                        headers = listOf(Header("Content-Type", "application/json")),
                                        body = """{"user":"test","pass":"123"}""",
                                        bodyType = BodyType.JSON,
                                        extractors = listOf(
                                            Extractor(name = "token", jsonpath = "$.access_token")
                                        ),
                                        assertions = listOf(
                                            Assertion(statusCode = 200),
                                            Assertion(contains = "access_token"),
                                        )
                                    ))
                                )
                            ))
                        )
                    )
                )
            )
        )

        val result = generator.generate(project.userPaths[0], project)

        assertThat(result.content).contains("import { check, group } from 'k6';")
        assertThat(result.content).contains("group('Login', function ()")
        assertThat(result.content).contains("http.post(")
        assertThat(result.content).contains("Content-Type")
        assertThat(result.content).contains("ctx.token = ")
        assertThat(result.content).contains(".json('access_token')")
        assertThat(result.content).contains("check(")
        assertThat(result.content).contains("r.status === 200")
        assertThat(result.content).contains("String(r.body || '').includes('access_token')")
    }

    @Test
    fun `should generate sleep for delays`() {
        val project = NeoLoadProject(
            userPaths = listOf(
                UserPath(
                    name = "Delay Test",
                    actions = Container(
                        steps = listOf(
                            DelayStep(duration = "2s"),
                            ThinkTimeStep(duration = "500ms", variability = 0.2),
                        )
                    )
                )
            )
        )

        val result = generator.generate(project.userPaths[0], project)

        assertThat(result.content).contains("import { sleep } from 'k6';")
        assertThat(result.content).contains("sleep(2)")
        assertThat(result.content).contains("sleep(0.4 + Math.random() * 0.2)")
    }

    @Test
    fun `should generate loop construct`() {
        val project = NeoLoadProject(
            userPaths = listOf(
                UserPath(
                    name = "Loop Test",
                    actions = Container(
                        steps = listOf(
                            LoopStep(Loop(
                                name = "Repeat",
                                count = 5,
                                steps = listOf(
                                    RequestStep(Request(url = "http://example.com/api/item", method = HttpMethod.GET))
                                )
                            ))
                        )
                    )
                )
            )
        )

        val result = generator.generate(project.userPaths[0], project)

        assertThat(result.content).contains("for (let i = 0; i < 5; i++)")
        assertThat(result.content).contains("http.get(")
    }

    @Test
    fun `should generate complete script from YAML`() {
        val yaml = """
            name: E2E Test
            servers:
            - name: api
              host: api.example.com
            user-paths:
            - name: Full Flow
              actions:
                steps:
                - transaction:
                    name: Auth
                    steps:
                    - request:
                        name: Login
                        url: /login
                        server: api
                        method: POST
                        headers:
                        - name: Content-Type
                          value: application/json
                        body: '{"user":"admin"}'
                        extractors:
                        - name: token
                          jsonpath: $.token
                - delay: 1s
                - transaction:
                    name: Dashboard
                    steps:
                    - request:
                        name: Get Dashboard
                        url: /dashboard
                        server: api
                        headers:
                        - name: Authorization
                          value: "Bearer ${'$'}{token}"
                        assertions:
                        - status-code: 200
        """.trimIndent()

        val parseResult = parser.parseYaml(yaml)
        val result = generator.generate(parseResult.project.userPaths[0], parseResult.project)

        // Verify complete script structure
        assertThat(result.content).contains("import http from 'k6/http';")
        assertThat(result.content).contains("export default function ()")
        assertThat(result.content).contains("let ctx = {};")
        assertThat(result.content).contains("group('Auth'")
        assertThat(result.content).contains("group('Dashboard'")
        assertThat(result.content).contains("ctx.token")
        assertThat(result.content).contains("sleep(1)")
    }

    @Test
    fun `should handle custom actions with warning`() {
        val project = NeoLoadProject(
            userPaths = listOf(
                UserPath(
                    name = "Custom Action Test",
                    actions = Container(
                        steps = listOf(
                            CustomActionStep(type = "SAPAction", parameters = mapOf("transaction" to "VA01"))
                        )
                    )
                )
            )
        )

        val result = generator.generate(project.userPaths[0], project)

        assertThat(result.content).contains("WARNING: Custom action 'SAPAction'")
        assertThat(result.warnings).anyMatch { it.contains("SAPAction") }
    }

    @Test
    fun `think times must be locale independent JS numbers`() {
        val previous = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.FRANCE)
        try {
            assertThat(ThinkTimeGenerator.formatNumber(0.004)).isEqualTo("0.004")
            assertThat(ThinkTimeGenerator.formatNumber(1.5)).isEqualTo("1.5")
            assertThat(ThinkTimeGenerator.formatNumber(2.0)).isEqualTo("2")
            assertThat(ThinkTimeGenerator.formatNumber(0.0001)).isEqualTo("0")
            val project = NeoLoadProject(
                userPaths = listOf(UserPath(name = "Delay", actions = Container(steps = listOf(DelayStep(duration = "4ms"), ThinkTimeStep(duration = "1500ms")))))
            )
            val content = generator.generate(project.userPaths[0], project).content
            assertThat(content).contains("sleep(0.004); // 4ms")
            assertThat(content).contains("sleep(1.5); // 1500ms")
            assertThat(content).doesNotContain("sleep(0,")
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test
    fun `should generate xk6-kafka v2 producer code for Kafka steps`() {
        val project = NeoLoadProject(
            userPaths = listOf(
                UserPath(
                    name = "Kafka Test",
                    actions = Container(
                        steps = listOf(
                            KafkaSendStep(
                                name = "Send order event",
                                topic = "orders",
                                bootstrapServers = "broker1:9092,broker2:9092",
                                key = "order-123",
                                value = """{"id":123,"status":"NEW"}""",
                            )
                        )
                    )
                )
            )
        )

        val result = generator.generate(project.userPaths[0], project)

        // xk6-kafka v2 imports
        assertThat(result.content).contains("from 'k6/x/kafka';")
        assertThat(result.content).contains("Producer")
        assertThat(result.content).contains("SCHEMA_TYPE_STRING")

        // Producer declared once at module scope, reused in default function
        assertThat(result.content).contains("const KAFKA_BROKERS = (__ENV.KAFKA_BROKERS || 'broker1:9092,broker2:9092').split(',');")
        assertThat(result.content).contains("new Producer({")
        assertThat(result.content).contains("topic: 'orders',")
        assertThat(result.content).contains(".produce({")
        assertThat(result.content).contains("schemaRegistry.serialize({ data: 'order-123', schemaType: SCHEMA_TYPE_STRING })")

        // Producer closed in teardown
        assertThat(result.content).contains("export function teardown(data)")
        assertThat(result.content).contains(".close();")

        assertThat(result.needsKafka).isTrue()
    }

    @Test
    fun `should declare one producer per unique topic and inline variables in Kafka payload`() {
        val project = NeoLoadProject(
            variables = listOf(
                ConstantVariable(name = "orderId", value = "42")
            ),
            userPaths = listOf(
                UserPath(
                    name = "Kafka Multi",
                    actions = Container(
                        steps = listOf(
                            KafkaSendStep(name = "Send 1", topic = "orders", bootstrapServers = "localhost:9092", value = "\${orderId}"),
                            KafkaSendStep(name = "Send 2", topic = "orders", bootstrapServers = "localhost:9092", value = "again"),
                            KafkaSendStep(name = "Send 3", topic = "audit", bootstrapServers = "localhost:9092", value = "log"),
                        )
                    )
                )
            )
        )

        val result = generator.generate(project.userPaths[0], project)

        // Two producers (orders, audit), one shared broker constant
        assertThat(result.content).contains("kafkaProducer_orders")
        assertThat(result.content).contains("kafkaProducer_audit")
        assertThat(result.content.split("new Producer({").size - 1).isEqualTo(2)
        assertThat(result.content.split("const KAFKA_BROKERS").size - 1).isEqualTo(1)

        // NeoLoad variable inlined as JS template literal
        assertThat(result.content).contains("data: `\${orderId}`")
    }
}

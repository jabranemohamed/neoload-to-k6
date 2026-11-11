package com.neotys.k6.validate

import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

class K6ValidatorTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `parses requests, durations, checks and iterations of the k6 json output`() {
        val lines = sequenceOf(
            """{"metric":"http_reqs","type":"Metric","data":{"name":"http_reqs","type":"counter"}}""",
            """{"metric":"http_reqs","type":"Point","data":{"time":"t","value":1,"tags":{"expected_response":"true","group":"::01 - Login","method":"POST","name":"/api/login","proto":"HTTP/1.1","scenario":"default","status":"200","url":"http://h/api/login"}}}""",
            """{"metric":"http_req_duration","type":"Point","data":{"time":"t","value":12.5,"tags":{"group":"::01 - Login","status":"200"}}}""",
            """{"metric":"http_reqs","type":"Point","data":{"time":"t","value":1,"tags":{"error":"lookup h: no such host","error_code":"1101","group":"::02","method":"GET","name":"/x","status":"0","url":"http://h/x"}}}""",
            """{"metric":"http_req_duration","type":"Point","data":{"time":"t","value":0,"tags":{}}}""",
            """{"metric":"checks","type":"Point","data":{"time":"t","value":1,"tags":{"check":"token présent","group":"::01 - Login"}}}""",
            """{"metric":"checks","type":"Point","data":{"time":"t","value":0,"tags":{"check":"token présent","group":"::01 - Login"}}}""",
            """{"metric":"iterations","type":"Point","data":{"time":"t","value":1,"tags":{}}}""",
        )
        val (requests, checks, iterations) = K6Validator.parseJsonOutput(lines)
        assertThat(requests).hasSize(2)
        assertThat(requests[0]).isEqualTo(K6Validator.RequestResult("::01 - Login", "/api/login", "POST", "http://h/api/login", 200, 12.5, null))
        assertThat(requests[0].ok).isTrue()
        assertThat(requests[1].status).isEqualTo(0)
        assertThat(requests[1].error).isEqualTo("lookup h: no such host")
        assertThat(requests[1].ok).isFalse()
        assertThat(checks.single()).isEqualTo(K6Validator.CheckResult("::01 - Login", "token présent", 1, 1))
        assertThat(iterations).isEqualTo(1)
    }

    @Test
    fun `NeoLoad redirect requests follow the Location of the previous response and recorded statuses are expected`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        val fresh = "code-" + System.nanoTime()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/authorize") { ex ->
            ex.responseHeaders.add("Location", "/callback?code=$fresh&state=s1")
            ex.sendResponseHeaders(302, -1); ex.close()
        }
        server.createContext("/callback") { ex ->
            val ok = ex.requestURI.query == "code=$fresh&state=s1"
            ex.sendResponseHeaders(if (ok) 200 else 400, -1); ex.close()
        }
        server.createContext("/denied") { ex -> ex.sendResponseHeaders(401, -1); ex.close() }
        server.start()
        try {
            val port = server.address.port
            val dir = tempDir.resolve("Redirect")
            Files.createDirectories(dir)
            dir.resolve("Redirect.nlp").writeText("project.name=Redirect\n")
            dir.resolve("repository.xml").writeText("""
                <?xml version="1.0" encoding="UTF-8"?>
                <repository>
                  <http-server hostname="127.0.0.1" port="$port" ssl="false" uid="local"/>
                  <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="SSO">
                    <init-container element-number="1" execution-type="0" weightsEnabled="false">
                      <weighted-embedded-action uid="r1"/>
                      <weighted-embedded-action uid="r2"/>
                    </init-container>
                    <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                      <weighted-embedded-action uid="r3"/>
                    </actions-container>
                    <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
                  </virtual-user>
                  <http-action actionType="1" method="GET" name="/authorize" path="/authorize" serverUid="local" uid="r1" followRedirects="false" recordedResponseCode="302"/>
                  <http-action actionType="2" method="GET" name="/callback" path="/callback?code=RECORDED&amp;state=s0" serverUid="local" uid="r2" followRedirects="false" recordedResponseCode="200"/>
                  <http-action actionType="1" method="GET" name="/denied" path="/denied" serverUid="local" uid="r3" recordedResponseCode="401"/>
                </repository>
            """.trimIndent())

            val result = K6Validator().validate(dir, "SSO", k6!!, workDir = tempDir.resolve("work-redirect"), timeoutSeconds = 120)

            assertThat(result.loads).withFailMessage(result.log).isTrue()
            assertThat(result.requests.map { it.name to it.status })
                .withFailMessage(result.log)
                .containsExactly("/authorize" to 302, "/callback" to 200, "/denied" to 401)
            assertThat(result.requests.map { it.recordedStatus }).containsExactly(302, 200, 401)
            // the 401 was recorded by NeoLoad too: expected, not a failure
            assertThat(result.failedRequests).withFailMessage(result.requests.toString() + "\n" + result.log).isEqualTo(0)
            assertThat(result.success).withFailMessage(result.log).isTrue()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `validates a user path with the real k6 binary against a local server`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/login") { ex ->
            val body = """{"token":"abc"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        server.createContext("/api/missing") { ex -> ex.sendResponseHeaders(404, -1); ex.close() }
        server.start()
        try {
            val port = server.address.port
            val dir = tempDir.resolve("Local")
            Files.createDirectories(dir)
            dir.resolve("Local.nlp").writeText("project.name=Local\n")
            dir.resolve("repository.xml").writeText("""
                <?xml version="1.0" encoding="UTF-8"?>
                <repository>
                  <http-server hostname="127.0.0.1" port="$port" ssl="false" uid="local"/>
                  <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Parcours local">
                    <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                    <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                      <weighted-embedded-action uid="tx"/>
                    </actions-container>
                    <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
                  </virtual-user>
                  <basic-logical-action-container element-number="1" execution-type="0" name="01 - Login" uid="tx" weightsEnabled="false">
                    <weighted-embedded-action uid="r1"/>
                    <weighted-embedded-action uid="r2"/>
                  </basic-logical-action-container>
                  <http-action actionType="1" method="POST" name="/api/login" path="/api/login" serverUid="local" uid="r1">
                    <variable-extractor name="token" uid="e1" extractType="4" jsonpath="${'$'}.token" defaultValue="NONE"/>
                    <assertions><assertion-content name="token présent" notType="false" pattern="token"/></assertions>
                    <textPostContent><![CDATA[{"u":"x"}]]></textPostContent>
                  </http-action>
                  <http-action actionType="1" method="GET" name="/api/missing" path="/api/missing" serverUid="local" uid="r2"/>
                </repository>
            """.trimIndent())

            val phases = mutableListOf<K6Validator.Phase>()
            val result = K6Validator().validate(dir, "Parcours local", k6!!, workDir = tempDir.resolve("work"), timeoutSeconds = 120, onPhase = { phases.add(it) })

            assertThat(result.loads).withFailMessage(result.log).isTrue()
            assertThat(result.ran).isTrue()
            assertThat(result.iterations).withFailMessage(result.log).isEqualTo(1)
            assertThat(result.requests.map { it.method to it.status }).containsExactly("POST" to 200, "GET" to 404)
            assertThat(result.requests[0].group).isEqualTo("::01 - Login")
            assertThat(result.checks.single().name).isEqualTo("token présent")
            assertThat(result.checks.single().passes).isEqualTo(1)
            assertThat(result.failedRequests).isEqualTo(1)
            assertThat(result.success).isFalse()
            assertThat(phases).containsExactly(K6Validator.Phase.EXPORT, K6Validator.Phase.INSPECT, K6Validator.Phase.RUN, K6Validator.Phase.DONE)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `think times are replaced by a no-op sleep for the validation`() {
        val script = tempDir.resolve("s.js")
        script.writeText("import http from 'k6/http';\nimport { group, sleep } from 'k6';\nexport default function () {\n  group('a', function () { sleep(13.2); });\n}\n")
        K6Validator().withoutThinkTimes(script)
        val text = Files.readString(script)
        assertThat(text).contains("import { group } from 'k6';")
        assertThat(text).contains("function sleep() {}")
        assertThat(text).contains("sleep(13.2);")
        val k6 = K6Validator.findK6()
        if (k6 != null) {
            val p = ProcessBuilder(k6, "inspect", script.toString()).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertThat(p.waitFor()).withFailMessage(out).isEqualTo(0)
        }
    }

    @Test
    fun `extracts the k6 error and the missing extension hint`() {
        assertThat(K6Validator.firstError("time=\"x\" level=error msg=\"SyntaxError: Unexpected token (1:5)\\n  at file\" ")).isEqualTo("SyntaxError: Unexpected token (1:5)")
        assertThat(K6Validator.missingExtension("level=error msg=\"invalid build parameters: unknown dependency : k6/x/kafka\"", "import { Producer } from 'k6/x/kafka';")).contains("xk6-kafka")
    }
}

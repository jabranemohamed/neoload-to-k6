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
    fun `decodes Go-quoted logfmt messages`() {
        val line = "time=\"t\" level=info msg=\"@@NLTRACE@@{\\\"a\\\":\\\"x\\\\\\\"y\\\\n\\\"}\" source=console"
        assertThat(K6Validator.goUnquote(line, line.indexOf("msg=") + 4)).isEqualTo("@@NLTRACE@@{\"a\":\"x\\\"y\\n\"}")
        // runes Go does not print are escaped as \U00xxxxxx (font and binary bodies)
        val font = "level=info msg=\"@@NLTRACE@@{\\\"id\\\":7,\\\"res\\\":{\\\"status\\\":200,\\\"body\\\":\\\"wOFF\\U000e0001\\x01\\\"}}\""
        val trace = K6Validator.parseTraces(sequenceOf(font)).single()
        assertThat(trace.id).isEqualTo(7)
        assertThat(trace.responseBody).startsWith("wOFF").contains(String(Character.toChars(0xE0001)))
    }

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
            val body = if (ok) """{"token":"tok-42"}""".toByteArray() else ByteArray(0)
            ex.sendResponseHeaders(if (ok) 200 else 400, if (body.isEmpty()) -1 else body.size.toLong())
            if (body.isNotEmpty()) ex.responseBody.use { it.write(body) } else ex.close()
        }
        server.createContext("/style.css") { ex -> ex.sendResponseHeaders(404, -1); ex.close() }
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
                      <weighted-embedded-action uid="r4"/>
                    </actions-container>
                    <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
                  </virtual-user>
                  <http-action actionType="1" method="GET" name="/authorize" path="/authorize" serverUid="local" uid="r1" followRedirects="false" recordedResponseCode="302"/>
                  <http-action actionType="2" method="GET" name="/callback" path="/callback?code=RECORDED&amp;state=s0" serverUid="local" uid="r2" followRedirects="false" recordedResponseCode="200">
                    <variable-extractor name="Tok" uid="e1" extractType="0" regExp="&quot;token&quot;:&quot;(.*?)&quot;" matchNumber="1" defaultValue="NONE"/>
                    <variable-extractor name="Missing" uid="e2" extractType="0" regExp="absent=(\\w+)" matchNumber="1" defaultValue="NONE"/>
                  </http-action>
                  <http-action actionType="1" method="GET" name="/denied" path="/denied" serverUid="local" uid="r3" recordedResponseCode="401"/>
                  <http-action actionType="1" method="GET" name="/style.css" path="/style.css" serverUid="local" uid="r4" recordedResponseCode="200"/>
                </repository>
            """.trimIndent())

            val result = K6Validator().validate(dir, "SSO", k6!!, workDir = tempDir.resolve("work-redirect"), timeoutSeconds = 120,
                iterations = 2, ignoreExtensions = setOf(".css"))

            assertThat(result.loads).withFailMessage(result.log).isTrue()
            // Init once (first iteration), Actions twice, the .css never played
            assertThat(result.requests.map { it.name to it.status })
                .withFailMessage(result.log)
                .containsExactly("/authorize" to 302, "/callback" to 200, "/denied" to 401, "/denied" to 401)
            assertThat(result.requests.map { it.recordedStatus }).containsExactly(302, 200, 401, 401)
            // the 401 was recorded by NeoLoad too: expected, not a failure
            assertThat(result.failedRequests).withFailMessage(result.requests.toString() + "\n" + result.log).isEqualTo(0)
            assertThat(result.success).withFailMessage(result.log).isTrue()

            // traces: request ids follow the User Path order, one per played (or skipped) request and iteration
            val traces = result.traces
            assertThat(traces.map { it.id to it.iteration }).withFailMessage(result.log)
                .containsExactly(0 to 0, 1 to 0, 2 to 0, 3 to 0, 2 to 1, 3 to 1)
            val callback = traces[1]
            assertThat(callback.method).isEqualTo("GET")
            assertThat(callback.url).isEqualTo("http://127.0.0.1:$port/callback?code=$fresh&state=s1")
            assertThat(callback.status).isEqualTo(200)
            assertThat(callback.recordedStatus).isEqualTo(200)
            assertThat(callback.responseBody).isEqualTo("{\"token\":\"tok-42\"}")
            assertThat(callback.requestHeaders).containsKey("User-Agent")
            assertThat(callback.vars.map { Triple(it.name, it.k6Key, it.value) })
                .containsExactly(Triple("Tok", "tok", "tok-42"), Triple("Missing", "missing", "NONE"))
            assertThat(callback.vars.map { it.found }).containsExactly(true, false)
            assertThat(callback.statusOk).isTrue()
            assertThat(callback.ok).isFalse() // a variable was not found
            val css = traces[3]
            assertThat(css.skipped).isTrue()
            assertThat(css.ok).isTrue()
            assertThat(traces[0].responseHeaders["Location"]).isEqualTo("/callback?code=$fresh&state=s1")
        } finally {
            server.stop(0)
        }
    }

    /**
     * The browser sent other requests between a redirecting response and the request that follows it: the
     * NeoLoad redirect request names the response it comes from (`refererUid`), which is not the previous one.
     */
    @Test
    fun `a NeoLoad redirect request follows the response named by its refererUid, not the previous one`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        val fresh = "live-" + System.nanoTime()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/refresh") { ex ->
            ex.responseHeaders.add("Location", "/info?error_code=$fresh")
            ex.sendResponseHeaders(302, -1); ex.close()
        }
        server.createContext("/other") { ex -> ex.sendResponseHeaders(200, -1); ex.close() }
        server.createContext("/info") { ex ->
            ex.sendResponseHeaders(if (ex.requestURI.query == "error_code=$fresh") 200 else 404, -1); ex.close()
        }
        server.start()
        try {
            val port = server.address.port
            val dir = tempDir.resolve("FarRedirect")
            Files.createDirectories(dir)
            dir.resolve("FarRedirect.nlp").writeText("project.name=FarRedirect\n")
            dir.resolve("repository.xml").writeText("""
                <?xml version="1.0" encoding="UTF-8"?>
                <repository>
                  <http-server hostname="127.0.0.1" port="$port" ssl="false" uid="local"/>
                  <http-server hostname="elsewhere.invalid" port="443" ssl="true" uid="recorded"/>
                  <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Far">
                    <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                    <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                      <weighted-embedded-action uid="r1"/>
                      <weighted-embedded-action uid="r2"/>
                      <weighted-embedded-action uid="r3"/>
                      <weighted-embedded-action uid="r4"/>
                    </actions-container>
                    <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
                  </virtual-user>
                  <http-action actionType="1" method="GET" name="/refresh" path="/refresh" serverUid="local" uid="r1" followRedirects="false" recordedResponseCode="302"/>
                  <http-action actionType="1" method="GET" name="/other" path="/other" serverUid="local" uid="r2" recordedResponseCode="200"/>
                  <http-action actionType="1" method="GET" name="/other2" path="/other" serverUid="local" uid="r3" recordedResponseCode="200"/>
                  <http-action actionType="2" method="GET" name="/info" path="/info?error_code=RECORDED" refererUid="r1" serverUid="recorded" uid="r4" followRedirects="false" recordedResponseCode="200"/>
                </repository>
            """.trimIndent())

            val result = K6Validator().validate(dir, "Far", k6!!, workDir = tempDir.resolve("work-far"), timeoutSeconds = 120)

            assertThat(result.loads).withFailMessage(result.log).isTrue()
            assertThat(result.traces.map { it.url to it.status }).withFailMessage(result.log).containsExactly(
                "http://127.0.0.1:$port/refresh" to 302,
                "http://127.0.0.1:$port/other" to 200,
                "http://127.0.0.1:$port/other" to 200,
                "http://127.0.0.1:$port/info?error_code=$fresh" to 200,
            )
            assertThat(result.success).withFailMessage(result.log).isTrue()
        } finally {
            server.stop(0)
        }
    }

    /**
     * SAML post of an Okta login, as recorded by NeoLoad: a form request (postType 1) keeps the recorded raw
     * form next to its parameters, the hidden fields of the page use numeric HTML entities, and the recorded
     * Cookie header was kept because the name of one cookie holds a variable.
     */
    @Test
    fun `form parameters, numeric HTML entities and a recorded Cookie header are replayed like NeoLoad does`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        val seen = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/idp") { ex ->
            ex.responseHeaders.add("Set-Cookie", "state_s1=LIVE; Path=/")
            val html = ("<form><input name=\"SAMLRequest\" type=\"hidden\" value=\"AB&#x2b;CD&#x2f;EF&#x3d;&#61;\"/>" +
                "<input name=\"RelayState\" type=\"hidden\" value=\"&#x25;2Fauthorize&#x25;3Fk&#x25;3Dv&amp;x\"/></form>").toByteArray()
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/sso/saml") { ex ->
            seen["body"] = String(ex.requestBody.readAllBytes())
            seen["cookie"] = ex.requestHeaders.getFirst("Cookie") ?: ""
            ex.sendResponseHeaders(200, -1); ex.close()
        }
        server.start()
        try {
            val port = server.address.port
            val recorded = java.util.Base64.getEncoder().encodeToString("SAMLRequest=RECORDED&RelayState=RECORDED&LoginHint=bob".toByteArray())
            val dir = tempDir.resolve("Saml")
            Files.createDirectories(dir)
            dir.resolve("Saml.nlp").writeText("project.name=Saml\n")
            dir.resolve("repository.xml").writeText("""
                <?xml version="1.0" encoding="UTF-8"?>
                <repository>
                  <http-server hostname="127.0.0.1" port="$port" ssl="false" uid="local"/>
                  <variable-constant constantValue="alice" name="NlLoginHint" order="1" policy="1" range="2" uid="v1"/>
                  <variable-constant constantValue="s1" name="NlState" order="1" policy="1" range="2" uid="v2"/>
                  <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="SAML">
                    <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                    <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                      <weighted-embedded-action uid="r1"/>
                      <weighted-embedded-action uid="r2"/>
                    </actions-container>
                    <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
                  </virtual-user>
                  <http-action actionType="1" method="GET" name="/idp" path="/idp" serverUid="local" uid="r1" recordedResponseCode="200">
                    <variable-extractor name="Var_SAMLRequest" uid="e1" extractType="5" regExp="&quot;SAMLRequest&quot; type=&quot;hidden&quot; value=&quot;(.*?)&quot;" matchNumber="1" defaultValue="NONE" valueHtmlEncoded="true"/>
                    <variable-extractor name="Var_RelayState" uid="e2" extractType="5" regExp="&quot;RelayState&quot; type=&quot;hidden&quot; value=&quot;(.*?)&quot;" matchNumber="1" defaultValue="NONE" valueHtmlEncoded="true"/>
                  </http-action>
                  <http-action actionType="1" method="POST" name="/sso/saml" path="/sso/saml" postType="1" serverUid="local" uid="r2" recordedResponseCode="200">
                    <binaryPostContentBase64><![CDATA[$recorded]]></binaryPostContentBase64>
                    <parameter encodeName="true" encodeValue="true" name="SAMLRequest" value="${'$'}{Var_SAMLRequest}" valueMode="USE_VALUE"/>
                    <parameter encodeName="true" encodeValue="true" name="RelayState" value="${'$'}{Var_RelayState}" valueMode="USE_VALUE"/>
                    <parameter encodeName="true" encodeValue="true" name="LoginHint" value="${'$'}{NlLoginHint}" valueMode="USE_VALUE"/>
                    <parameter encodeName="true" encodeValue="true" name="lang" value="fr/FR" valueMode="USE_VALUE"/>
                    <parameter encodeName="true" encodeValue="true" name="mix" value="a b/${'$'}{NlState}'s" valueMode="USE_VALUE"/>
                    <parameter encodeName="true" encodeValue="false" name="raw" value="a/b" valueMode="USE_VALUE"/>
                    <header name="Content-Type" value="application/x-www-form-urlencoded"/>
                    <header name="Cookie" value="state_${'$'}{NlState}=RECORDED; other=1; tok=${'$'}{NlLoginHint}"/>
                  </http-action>
                </repository>
            """.trimIndent())

            val result = K6Validator().validate(dir, "SAML", k6!!, workDir = tempDir.resolve("work-saml"), timeoutSeconds = 120)

            assertThat(result.success).withFailMessage(result.log).isTrue()
            // the parameters are sent, not the recorded raw form; entities decoded once, then URL-encoded
            assertThat(seen["body"]).withFailMessage(result.log)
                .isEqualTo("SAMLRequest=AB%2BCD%2FEF%3D%3D&RelayState=%252Fauthorize%253Fk%253Dv%26x&LoginHint=alice&lang=fr%2FFR&mix=a+b%2Fs1%27s&raw=a/b")
            // the cookie held by the jar is sent once, with its live value; the other recorded cookie is kept,
            // and a cookie whose value is a variable (explicit injection) is always sent
            assertThat(seen["cookie"]).contains("state_s1=LIVE").contains("other=1").contains("tok=alice").doesNotContain("RECORDED")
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
        // not played: only counted as a computed wait by the Check User Path K6 events (nlWait), when they exist
        assertThat(text).contains("function sleep(s) { if (typeof nlWait === 'function') nlWait(s); }")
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

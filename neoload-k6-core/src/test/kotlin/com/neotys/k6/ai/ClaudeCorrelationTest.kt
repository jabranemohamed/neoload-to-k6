package com.neotys.k6.ai

import com.neotys.k6.model.*
import com.neotys.k6.validate.K6Validator
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/** "Créer le script k6 avec Claude": workspace, masking, export cleaning, and a run with a fake `claude`. */
class ClaudeCorrelationTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `strips every extractor, including in nested containers`() {
        val ext = Extractor(name = "Tok", jsonpath = "$.token")
        val req = { n: String -> RequestStep(Request(name = n, url = "/$n", extractors = listOf(ext))) }
        val loop = LoopStep(Loop(steps = listOf(req("c"))))
        val tx = TransactionStep(Transaction("T", steps = listOf(req("b"), loop)))
        val up = UserPath(name = "P", init = Container(steps = listOf(req("a"))),
            actions = Container(steps = listOf(tx)), end = Container(steps = listOf(req("d"))))
        val stripped = ClaudeCorrelation.stripExtractors(up)
        assertThat(K6Validator.requestsOf(up).sumOf { it.extractors.size }).isEqualTo(4)
        assertThat(K6Validator.requestsOf(stripped).map { it.name to it.extractors.size }).containsExactly("a" to 0, "b" to 0, "c" to 0, "d" to 0)
    }

    @Test
    fun `masks passwords, cookies and authorization values but keeps the token scheme`() {
        assertThat(ClaudeCorrelation.maskBody("login=alice&password=S3cret&client_id=x")).isEqualTo("login=alice&password=‹masqué›&client_id=x")
        assertThat(ClaudeCorrelation.maskBody("""{"username":"a","passwd":"p\"w","stateToken":"abc"}"""))
            .isEqualTo("""{"username":"a","passwd":"‹masqué›","stateToken":"abc"}""")
        assertThat(ClaudeCorrelation.maskHeader("Authorization", "Bearer eyJabc", true)).isEqualTo("Bearer ‹masqué›")
        assertThat(ClaudeCorrelation.maskHeader("Set-Cookie", "SESSION=1; Path=/", true)).isEqualTo("‹masqué›")
        assertThat(ClaudeCorrelation.maskHeader("Location", "/callback?code=1", true)).isEqualTo("/callback?code=1")
        assertThat(ClaudeCorrelation.maskHeader("Cookie", "a=1", false)).isEqualTo("a=1")
    }

    @Test
    fun `removes the validation trace from a script for export`() {
        val script = """
            import http from 'k6/http';
            // @nltrace:begin
            // Check User Path K6: trace of every request
            function nlTrace(id, res) { console.log(id); }
            // @nltrace:end
            export default function () {
              __nlLast = http.get(`${'$'}{BASE_URL}/a`, { tags: { name: '/a', nl_recorded: '200' } });
              nlTrace(0, __nlLast, ctx, [['Tok', 'tok', 'NONE']], false, 200);
            }
        """.trimIndent()
        val clean = ClaudeCorrelation.cleanForExport(script)
        assertThat(clean).doesNotContain("nlTrace").doesNotContain("nl_recorded").doesNotContain("@nltrace")
        assertThat(clean).contains("tags: { name: '/a' }").contains("export default function")
    }

    @Test
    fun `prepares the workspace, runs claude and checks the final script itself`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")
        assumeTrue(!System.getProperty("os.name").lowercase().contains("win"), "fake claude is a shell script")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/token") { ex ->
            val b = """{"token":"tok-42"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.createContext("/use") { ex ->
            val ok = ex.requestHeaders.getFirst("X-Token") == "tok-42"
            ex.sendResponseHeaders(if (ok) 200 else 401, -1); ex.close()
        }
        server.start()
        try {
            val port = server.address.port
            val dir = tempDir.resolve("Corr")
            Files.createDirectories(dir.resolve("recorded-responses"))
            dir.resolve("Corr.nlp").writeText("project.name=Corr\nproject.config.path=repository.xml\n")
            dir.resolve("recorded-responses").resolve("res_1").writeText("""{"token":"tok-RECORDED"}""")
            dir.resolve("repository.xml").writeText("""
                <?xml version="1.0" encoding="UTF-8"?>
                <repository>
                  <http-server hostname="127.0.0.1" port="$port" ssl="false" uid="local"/>
                  <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="P">
                    <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                      <weighted-embedded-action uid="r1"/>
                      <weighted-embedded-action uid="r2"/>
                    </actions-container>
                  </virtual-user>
                  <http-action actionType="1" method="POST" name="/token" path="/token" serverUid="local" uid="r1" recordedResponseCode="200">
                    <variable-extractor name="Tok" uid="e1" extractType="4" jsonpath="${'$'}.token" defaultValue="NONE"/>
                    <textPostContent><![CDATA[login=alice&password=S3cret]]></textPostContent>
                    <responsePageFileDescription>recorded-responses/res_1</responsePageFileDescription>
                    <responseHeaders>HTTP/1.1 200 OK&#xd;
                content-type: application/json&#xd;
                set-cookie: SESSION=xyz</responseHeaders>
                  </http-action>
                  <http-action actionType="1" method="GET" name="/use" path="/use" serverUid="local" uid="r2" recordedResponseCode="200">
                    <header name="X-Token" value="${'$'}{Tok}"/>
                  </http-action>
                </repository>
            """.trimIndent())

            // fake Claude Code: one verify.sh run, a report, stream-json events
            val fake = tempDir.resolve("claude")
            fake.writeText("""
                #!/bin/sh
                cat > /dev/null
                echo '{"type":"system","subtype":"init","model":"fake"}'
                echo '{"type":"assistant","message":{"content":[{"type":"text","text":"Je lis les consignes."},{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"sh verify.sh"}}]}}'
                LINE=${'$'}(sh verify.sh | grep 'REQUÊTES CONFORMES' | head -1)
                printf '{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"t1","content":"%s"}]}}\n' "${'$'}LINE"
                cat > rapport-correlation.json <<'J'
                {"verdict":"partiel","resume":"Tok non corrigé par le faux claude","iterations":1,
                 "correlations":[{"variable":"Tok","valeurEnregistree":"tok-RECORDED","source":"POST /token","extracteur":"jsonpath $.token","utiliseeDans":["GET /use"],"valeurRejeu":null,"verifiee":false}],
                 "nonCorrelees":[{"valeur":"abc","utiliseeDans":["GET /use"],"raison":"test"}]}
                J
                echo '{"type":"result","subtype":"success","num_turns":3,"total_cost_usd":0.01,"result":"fini","is_error":false}'
            """.trimIndent() + "\n")
            fake.toFile().setExecutable(true)

            val java = File(System.getProperty("java.home"), "bin/java").path
            val options = ClaudeCorrelation.Options(claudePath = fake.toString(), k6Binary = k6!!,
                verifyCommand = listOf(java, "-cp", System.getProperty("java.class.path"), "com.neotys.k6.ai.VerifyMain"))
            val corr = ClaudeCorrelation()
            val events = mutableListOf<ClaudeCorrelation.Event>()
            val ws = corr.prepare(dir, "P", options, tempDir.resolve("ws")) { events += it }

            // starting point without correlation: the token is hardcoded, /use gets a 401
            assertThat(ws.initial.loads).withFailMessage(ws.initial.text).isTrue()
            assertThat(ws.initial.conform to ws.initial.total).withFailMessage(ws.initial.text).isEqualTo(1 to 2)
            assertThat(Files.readString(ws.script)).doesNotContain("ctx.tok =").contains("nlTrace(")
            val recorded = Files.readString(ws.dir.resolve("enregistrement/000.txt"))
            assertThat(recorded).contains("POST http://127.0.0.1:$port/token").contains("password=‹masqué›")
                .contains("set-cookie: ‹masqué›").contains("tok-RECORDED")
            assertThat(Files.readString(ws.dir.resolve("enregistrement/index.tsv"))).contains("001\tGET\thttp://127.0.0.1:$port/use\t200")
            assertThat(Files.readString(ws.dir.resolve("CONSIGNES.md"))).contains("sans aucune corrélation").contains("rapport-correlation.json")

            val report = corr.run(ws, "P", options) { events += it }
            assertThat(report.error).withFailMessage(events.joinToString("\n")).isNull()
            assertThat(events.map { it.text }).contains("Je lis les consignes.", "Itération 1 : 1 / 2 requêtes conformes")
            assertThat(report.before!!.conform).isEqualTo(1)
            assertThat(report.after!!.conform to report.after!!.total).isEqualTo(1 to 2)
            assertThat(report.verdict).isEqualTo("partiel")
            assertThat(report.claudeTurns).isEqualTo(3)
            val tok = report.correlations.single()
            assertThat(tok.variable).isEqualTo("Tok")
            assertThat(tok.usedIn).containsExactly("GET /use")
            assertThat(tok.checkFound).isNull() // not traced: the fake claude did not add the extractor
            assertThat(tok.ok).isFalse()
            assertThat(report.notCorrelated.single().reason).isEqualTo("test")
            assertThat(report.success).isFalse()
        } finally {
            server.stop(0)
        }
    }
}

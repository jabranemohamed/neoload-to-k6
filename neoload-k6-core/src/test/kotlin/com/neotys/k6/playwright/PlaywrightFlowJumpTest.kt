package com.neotys.k6.playwright

import com.neotys.k6.model.*
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

/**
 * NeoLoad GoToNext / Stop Virtual User in the Playwright scripts. Transactions are `await nlStep(name, async () => …)`:
 * the `return;` generated before only left the step of the transaction, and the following transactions were still
 * played. The jump is now thrown up to nlVirtualUser (nl-runtime.ts). Played with the real Playwright against a local
 * server when npm, or a runtime prepared from NeoLoad, is available.
 */
class PlaywrightFlowJumpTest {

    @TempDir
    lateinit var tempDir: Path

    private fun req(path: String) = RequestStep(Request(name = path, url = path, server = "local", method = HttpMethod.GET, recordedStatus = 200))
    private fun tx(name: String, vararg steps: Step) = TransactionStep(Transaction(name = name, steps = steps.toList()))
    // as parsed from gotonext-action / stopvu-action (NeoLoadXmlParser): the script is not what is generated
    private val gotoNext = JavaScriptStep(name = "Itération suivante", script = "return; // GoToNext: skip to next iteration", flow = FlowJump.GOTO_NEXT)
    private val stopVu = JavaScriptStep(name = "Arrêt", script = "return; // StopVU: stop virtual user execution", flow = FlowJump.STOP_VU)
    private val newVu = JavaScriptStep(name = "Nouvel utilisateur", script = "return; // StopVU: stop virtual user execution", flow = FlowJump.NEW_VU)

    private fun project(port: Int, name: String, actions: List<Step>, init: List<Step> = listOf(req("/login")), end: List<Step> = listOf(req("/logout"))) =
        NeoLoadProject(
            servers = listOf(Server(name = "local", host = "127.0.0.1", scheme = "http", port = port)),
            userPaths = listOf(UserPath(name = name, init = Container(steps = init), actions = Container(steps = actions), end = Container(steps = end))),
        )

    private fun generate(p: NeoLoadProject, mode: PlaywrightMode, sourceMap: Boolean = false) =
        PlaywrightGenerator().generate(p.userPaths[0], p, PlaywrightGenerator.Options(mode, sourceMap = sourceMap))

    /** Local server answering 200 to every path, recording the paths in the order they are received. */
    private class Site : AutoCloseable {
        private val hits: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                hits += ex.requestURI.path
                val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
            }
            start()
        }
        val port: Int get() = http.address.port
        /** Paths received since the previous call. */
        fun take(): List<String> = synchronized(hits) { hits.toList().also { hits.clear() } }
        override fun close() = http.stop(0)
    }

    @Test
    fun `GoToNext and Stop VU are thrown up to nlVirtualUser, a path without them is unchanged`() {
        val p = project(8080, "Flow", listOf(
            tx("T1", req("/a"), gotoNext, req("/b")),
            tx("T2", req("/c"), TryStep(name = "Try", steps = listOf(stopVu), catchSteps = listOf(req("/catch")))),
        ))
        val api = generate(p, PlaywrightMode.API).content
        assertThat(api)
            .contains("import { nlVirtualUser, nlJump, nlFlow, NL_GOTO_NEXT, NL_STOP_VU, NL_NEW_VU } from './nl-runtime';")
            .contains("throw nlJump(NL_GOTO_NEXT, 'Itération suivante');")
            .contains("throw nlJump(NL_STOP_VU, 'Arrêt');")
            // the jump goes through the catch of a NeoLoad Try…Catch: it is not an error
            .contains("if (nlFlow(e)) throw e;")
            .contains("const nlInit = async () => {", "const nlActions = async (it: number) => {", "const nlEnd = async () => {")
            .contains("await nlVirtualUser({ init: nlInit, actions: nlActions, end: nlEnd });")
            // not a script any more: no `return` that only leaves the step, no try/catch of a JavaScript step
            .doesNotContain("return; //").doesNotContain("JavaScript «")
            .doesNotContain("for (let it = 0; it < NL_ITERATIONS; it++)")
        // one source-map node per element, in the same order as before (Init, Actions, End, jumps included)
        val roots = generate(p, PlaywrightMode.API, sourceMap = true).sourceMap
        fun flat(n: com.neotys.k6.generator.SourceNode): List<com.neotys.k6.generator.SourceNode> = listOf(n) + n.children.flatMap { flat(it) }
        assertThat(roots.map { it.kind }).containsSubsequence("init", "actions", "end")
        assertThat(roots.flatMap { flat(it) }.filter { it.kind == "javascript" }.map { it.name }).containsExactly("Itération suivante", "Arrêt")

        val plain = project(8080, "Plain", listOf(tx("T1", req("/a"))))
        assertThat(generate(plain, PlaywrightMode.API).content)
            .contains("for (let it = 0; it < NL_ITERATIONS; it++) {")
            .doesNotContain("nlVirtualUser").doesNotContain("NL_GOTO_NEXT").doesNotContain("nlFlow")
    }

    @Test
    fun `browser mode plays a jump unless it is under a condition it does not evaluate`() {
        val cond = IfStep(IfThenElse(name = "Erreur ?", conditions = listOf(Condition("\${statut}", ConditionOperator.EQUALS, "KO")),
            then = Container(steps = listOf(gotoNext))))
        val p = project(8080, "Flow", listOf(tx("T1", req("/a"), cond, req("/b")), tx("T2", req("/c"), stopVu)))
        val ui = generate(p, PlaywrightMode.BROWSER)
        assertThat(ui.content)
            .contains("// NeoLoad GoToNext « Itération suivante » non joué : la condition qui le contient n'est pas évaluée en mode navigateur")
            .doesNotContain("throw nlJump(NL_GOTO_NEXT")
            .contains("throw nlJump(NL_STOP_VU, 'Arrêt');")
            .contains("await nlVirtualUser({ init: nlInit, actions: nlActions, end: nlEnd });")
        assertThat(ui.warnings).anyMatch { it.contains("GoToNext « Itération suivante » : non joué en mode navigateur") }

        // only a jump under a condition: nothing is thrown, the script keeps its usual shape
        val conditional = project(8080, "Flow2", listOf(tx("T1", req("/a"), cond)))
        assertThat(generate(conditional, PlaywrightMode.BROWSER).content).doesNotContain("nlVirtualUser").doesNotContain("nlFlow")
        // the API mode evaluates the condition: the jump is played when it is true
        assertThat(generate(conditional, PlaywrightMode.API).content).contains("throw nlJump(NL_GOTO_NEXT, 'Itération suivante');")
    }

    @Test
    fun `with the real Playwright, GoToNext skips the following transactions and Stop VU plays the End then stops`() {
        val npm = PlaywrightRunner.findNpm()
        // without npm: a runtime prepared from NeoLoad (Node of its Playwright driver + its browsers) also works
        val runtime = PlaywrightRunner.defaultRuntimeDir()
        val bare = PlaywrightRunner.findNode(runtime) != null && Files.isRegularFile(runtime.resolve(PlaywrightRunner.PLAYWRIGHT_CLI))
        assumeTrue(npm != null || bare, "neither npm nor a Playwright runtime prepared without npm")
        val runner = PlaywrightRunner()
        val info = { r: PlaywrightRunner.Result -> "passed=${r.passed} status=${r.status} error=${r.error} steps=${r.steps}\n${r.scriptContent}\n${r.log}" }
        fun run(p: NeoLoadProject, iterations: Int) =
            runner.validate(tempDir, p, p.userPaths[0].name, PlaywrightRunner.Options(PlaywrightMode.API, iterations = iterations))

        Site().use { site ->
            // GoToNext in the first transaction: the rest of it (/b) and the whole of T2 (/c) are skipped in every round,
            // the End is played after the last round only (before: /login /a /c /a /c /logout)
            val goto = run(project(site.port, "Flow GoToNext", listOf(tx("T1", req("/a"), gotoNext, req("/b")), tx("T2", req("/c")))), 2)
            assertThat(site.take()).withFailMessage(info(goto)).containsExactly("/login", "/a", "/a", "/logout")
            assertThat(goto.passed).withFailMessage(info(goto)).isTrue()
            // the jump is not an error of the step it leaves
            val rounds = goto.steps.filter { it.title.startsWith("Actions") }
            assertThat(rounds.map { it.title }).withFailMessage(info(goto)).containsExactly("Actions · itération 1", "Actions · itération 2")
            assertThat(rounds).allSatisfy { assertThat(it.children.map { c -> c.title to c.failed }).containsExactly("T1" to false) }
            assertThat(goto.steps.map { it.title }).contains("Init", "End")
            assertThat(goto.log).contains("[NeoLoad] « Itération suivante » (T1) : itération suivante")

            // Stop VU inside a Try…Catch: not caught (no /catch), the End is played, then no more rounds
            val stop = run(project(site.port, "Flow StopVU", listOf(
                tx("T1", req("/work"), TryStep(name = "Try", steps = listOf(stopVu), catchSteps = listOf(req("/catch"))), req("/never")),
                req("/never2"),
            )), 3)
            assertThat(site.take()).withFailMessage(info(stop)).containsExactly("/login", "/work", "/logout")
            assertThat(stop.passed).withFailMessage(info(stop)).isTrue()

            // « start a new virtual user »: the End, then the Init again before the next round (End not played twice)
            val renew = run(project(site.port, "Flow NewVU", listOf(req("/a"), newVu, req("/never"))), 2)
            assertThat(site.take()).withFailMessage(info(renew)).containsExactly("/login", "/a", "/logout", "/login", "/a", "/logout")
            assertThat(renew.passed).withFailMessage(info(renew)).isTrue()

            // Stop VU in the Init: no Actions, the End is played
            val early = run(project(site.port, "Flow StopInit", listOf(req("/never")), init = listOf(req("/login"), stopVu, req("/never-init"))), 2)
            assertThat(site.take()).withFailMessage(info(early)).containsExactly("/login", "/logout")
        }
    }
}

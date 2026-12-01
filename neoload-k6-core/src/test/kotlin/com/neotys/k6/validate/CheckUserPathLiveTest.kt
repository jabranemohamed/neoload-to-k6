package com.neotys.k6.validate

import com.neotys.k6.ai.ClaudeCorrelation
import com.neotys.k6.generator.K6Generator
import com.neotys.k6.generator.SourceNode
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
 * Real-time Check User Path K6: the validation script reports every element (begin / end, request with its
 * assertions, loop rounds, branch, script in error), the export never does, and the events reach the window
 * while k6 runs, not at the end.
 */
class CheckUserPathLiveTest {

    @TempDir
    lateinit var tempDir: Path

    private val generator = K6Generator()

    private fun req(path: String, assertions: List<Assertion> = emptyList()) =
        RequestStep(Request(name = path, url = path, server = "local", method = HttpMethod.GET, assertions = assertions, recordedStatus = 200))

    /** Init /login ; Actions: page « 01 Accueil » (/home + délai), boucle × 2 (/item), If faux (/never), script KO, /slow ; End /logout. */
    private fun project(port: Int) = NeoLoadProject(
        servers = listOf(Server(name = "local", host = "127.0.0.1", scheme = "http", port = port)),
        userPaths = listOf(UserPath(
            name = "Live",
            init = Container(steps = listOf(req("/login"))),
            actions = Container(steps = listOf(
                TransactionStep(Transaction(name = "01 Accueil", steps = listOf(req("/home"), DelayStep("1500ms", "Delay")))),
                LoopStep(Loop(name = "Boucle", count = 2, steps = listOf(req("/item")))),
                IfStep(IfThenElse(name = "Si", conditions = listOf(Condition("a", ConditionOperator.EQUALS, "b")),
                    then = Container(steps = listOf(req("/never"))))),
                JavaScriptStep(name = "Script KO", script = "throw new Error('boom');"),
                req("/slow", listOf(Assertion(name = "contient OK", contains = "OK"), Assertion(name = "json absent", jsonpath = "$.absent"))),
            )),
            end = Container(steps = listOf(req("/logout"))),
        )),
    )

    private fun find(nodes: List<SourceNode>, name: String): SourceNode? {
        for (n in nodes) { if (n.name == name) return n; find(n.children, name)?.let { return it } }
        return null
    }

    @Test
    fun `the validation script reports every element, the export and the cleaned script never do`() {
        val p = project(8080)
        val up = p.userPaths[0]
        val tree = generator.generate(up, p, embedScenario = false, sourceMap = true).sourceMap
        val timeline = CheckTimeline(tree, compareRecorded = true)
        assertThat(timeline.nodeCount).isEqualTo(11)

        val normal = generator.generate(up, p, embedScenario = false).content
        assertThat(normal).doesNotContain("@nlv").doesNotContain("nlB(").doesNotContain("nlTrace").doesNotContain("@@NLTRACE@@")
        // the JSONPath assertion is protected in every mode: a body that is not JSON must not stop the iteration
        assertThat(normal).contains("try { return r.json('absent'); } catch (e) { return undefined; }")

        val validation = generator.generate(up, p, embedScenario = false, validationTags = true).content
        assertThat(validation).contains("const NL_NODES = 11;").contains("const NL_UP = \"Live\";")
        for (n in 0 until 11) assertThat(validation).contains("nlB($n")
        assertThat(validation).contains("nlB(-1); // @nlv").contains("nlB(-2); // @nlv").contains("nlB(-3); // @nlv")
        assertThat(validation).contains("nlTour(").contains("nlBr(").contains("nlFail(\"JavaScript : \"")
        assertThat(validation).contains("a: [['contient OK', (r) => ")

        val clean = ClaudeCorrelation.cleanForExport(validation)
        assertThat(clean).doesNotContain("@nlv").doesNotContain("nlB(").doesNotContain("nlE(").doesNotContain("nlIter(")
            .doesNotContain("nlTrace(").doesNotContain("@@NLTRACE@@")
        val k6 = K6Validator.findK6() ?: return
        val f = tempDir.resolve("clean.js")
        Files.writeString(f, clean)
        val proc = ProcessBuilder(k6, "inspect", f.toString()).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertThat(proc.waitFor()).withFailMessage(out).isEqualTo(0)
    }

    @Test
    fun `the elements reach the window while k6 runs, in the order they are played`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        for (path in listOf("/login", "/home", "/item", "/never", "/logout")) {
            server.createContext(path) { ex -> val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        }
        server.createContext("/slow") { ex ->
            Thread.sleep(1500)
            val b = "KO".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.executor = java.util.concurrent.Executors.newFixedThreadPool(4)
        server.start()
        try {
            val p = project(server.address.port)
            val up = p.userPaths[0]
            val dir = tempDir.resolve("k6/scripts")
            Files.createDirectories(dir)
            val script = dir.resolve("live.js")
            Files.writeString(script, generator.generate(up, p, embedScenario = false, validationTags = true).content)

            // traces and events come from the same reader thread: one ordered list, with the time they arrived
            val received = Collections.synchronizedList(mutableListOf<Pair<Any, Long>>())
            val v = K6Validator()
            v.liveIntervalMs = 50
            v.onTrace = { received += it to System.currentTimeMillis() }
            v.onEvent = { received += it to System.currentTimeMillis() }
            val result = v.checkScript(script, k6!!, workDir = tempDir.resolve("work"), timeoutSeconds = 120)
            val returned = System.currentTimeMillis()

            assertThat(result.loads).withFailMessage(result.log).isTrue()
            // live: /home was received well before the run ended (/slow alone takes 1.5 s)
            val home = received.first { (x, _) -> x is K6Validator.Trace && x.url.endsWith("/home") }.second
            assertThat(returned - home).withFailMessage(result.log).isGreaterThan(1000)
            // the live list is the final one, in the same order
            assertThat(received.mapNotNull { it.first as? K6Validator.Trace }.map { it.url })
                .isEqualTo(result.traces.map { it.url })
            assertThat(result.events).isNotEmpty()

            val tree = generator.generate(up, p, embedScenario = false, sourceMap = true).sourceMap
            val t = CheckTimeline(tree, compareRecorded = true)
            for ((x, _) in received.toList()) when (x) {
                is K6Validator.Trace -> t.onTrace(x)
                is K6Validator.NodeEvent -> t.onEvent(x)
            }
            t.finish(stopped = false, timedOut = false, exitCode = result.exitCode)
            assertThat(t.mappingOk).isTrue()

            val labels = t.lines.map { it.label }
            assertThat(labels).withFailMessage(labels.toString()).containsSubsequence(
                "Live", "Init", "/login", "Actions", "01 Accueil", "/home", "Delay", "Boucle", "Tour 1", "/item", "Tour 2", "/item",
                "Si", "Script KO", "/slow", "End", "/logout")
            assertThat(labels).doesNotContain("/never")
            // the delay is not played but counted (« temps d'attente calculés, non joués »)
            assertThat(t.lines.first { it.label == "Delay" }.waitMs).isEqualTo(1500)
            assertThat(t.lines.first { it.label == "Si" }.branch).isNull()
            val js = t.lines.first { it.label == "Script KO" }
            assertThat(js.state).isEqualTo(CheckTimeline.State.KO)
            assertThat(js.message).contains("boom")
            val slow = t.lines.first { it.label == "/slow" }
            assertThat(slow.state).isEqualTo(CheckTimeline.State.KO)
            assertThat(slow.trace!!.assertions.map { it.name to it.ok }).containsExactly("contient OK" to false, "json absent" to false)
            // the failed assertions did not stop the iteration: the End was played by the virtual user
            assertThat(t.lines.first { it.label == "/logout" }.iteration).isEqualTo(-1)
            val never = t.idOf(find(tree, "/never")!!)!!
            assertThat(t.notPlayed(never, 0)).isEqualTo(CheckTimeline.NotPlayed.NEUTRAL)

            val s = t.summary()
            assertThat(s.expectedRequests).isEqualTo(6)
            // once per element of the tree: /item (played in 2 rounds) counts once, /never not played
            assertThat(s.playedRequests).isEqualTo(5)
            assertThat(s.koRequests).isEqualTo(1)
            assertThat(s.jsKo).isEqualTo(1)
            assertThat(s.notPlayedNeutral).isEqualTo(1)
            assertThat(s.waitNotPlayedMs).isGreaterThanOrEqualTo(1500)
            assertThat(s.aborts).isEmpty()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `stop kills k6 and returns what was played`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            if (ex.requestURI.path == "/slow") Thread.sleep(20_000)
            val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.executor = java.util.concurrent.Executors.newFixedThreadPool(4)
        server.start()
        try {
            val p = NeoLoadProject(
                servers = listOf(Server(name = "local", host = "127.0.0.1", scheme = "http", port = server.address.port)),
                userPaths = listOf(UserPath(name = "Stop", actions = Container(steps = listOf(req("/fast"), req("/slow"), req("/after"))))),
            )
            val dir = tempDir.resolve("stop/scripts")
            Files.createDirectories(dir)
            val script = dir.resolve("stop.js")
            Files.writeString(script, generator.generate(p.userPaths[0], p, embedScenario = false, validationTags = true).content)
            val v = K6Validator()
            v.liveIntervalMs = 50
            v.onTrace = { if (it.url.endsWith("/fast")) Thread { Thread.sleep(500); v.stop() }.start() }
            val started = System.currentTimeMillis()
            val result = v.checkScript(script, k6!!, workDir = tempDir.resolve("work-stop"), timeoutSeconds = 120)
            assertThat(System.currentTimeMillis() - started).withFailMessage(result.log).isLessThan(15_000)
            assertThat(result.stopped).isTrue()
            assertThat(result.timedOut).isFalse()
            assertThat(result.traces.map { it.url.substringAfterLast('/') }).containsExactly("fast")
        } finally {
            server.stop(0)
        }
    }
}

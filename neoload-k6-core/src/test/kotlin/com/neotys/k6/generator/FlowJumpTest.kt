package com.neotys.k6.generator

import com.neotys.k6.ai.ClaudeCorrelation
import com.neotys.k6.model.*
import com.neotys.k6.parser.xml.NeoLoadXmlParser
import com.neotys.k6.validate.CheckTimeline
import com.neotys.k6.validate.K6Validator
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * NeoLoad GoToNext / Stop Virtual User leave the iteration (a `return` only left the `group()` of the transaction),
 * and the catch of a NeoLoad Try…Catch is played after an error of a JavaScript step or of an SQL statement (both
 * swallowed by their own catch before). Played with the real k6 against a local server.
 */
class FlowJumpTest {

    @TempDir
    lateinit var tempDir: Path

    private val generator = K6Generator()

    private fun req(path: String) = RequestStep(Request(name = path, url = path, server = "local", method = HttpMethod.GET, recordedStatus = 200))
    private fun tx(name: String, vararg steps: Step) = TransactionStep(Transaction(name = name, steps = steps.toList()))
    private val gotoNext = JavaScriptStep(name = "Itération suivante", script = "return;", flow = FlowJump.GOTO_NEXT)
    private val stopVu = JavaScriptStep(name = "Arrêt", script = "return;", flow = FlowJump.STOP_VU)
    private val newVu = JavaScriptStep(name = "Nouvel utilisateur", script = "return;", flow = FlowJump.NEW_VU)

    private fun project(port: Int, actions: List<Step>, init: List<Step> = listOf(req("/login")), end: List<Step> = listOf(req("/logout")),
                        pacing: Pacing? = null) = NeoLoadProject(
        servers = listOf(Server(name = "local", host = "127.0.0.1", scheme = "http", port = port)),
        userPaths = listOf(UserPath(name = "Flow", init = Container(steps = init), actions = Container(steps = actions, pacing = pacing),
            end = Container(steps = end))),
    )

    /** Local server answering 200 to every path, recording the paths in the order they are received. */
    private class Site : AutoCloseable {
        val hits: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                hits += ex.requestURI.path
                val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
            }
            start()
        }
        val port: Int get() = http.address.port
        override fun close() = http.stop(0)
    }

    private fun write(name: String, content: String): Path {
        val dir = tempDir.resolve(name).resolve("scripts")
        Files.createDirectories(dir)
        return dir.resolve("$name.js").also { Files.writeString(it, content) }
    }

    private fun k6(): String {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")
        return k6!!
    }

    private fun run(k6: String, script: Path, vararg args: String): String {
        val p = ProcessBuilder(listOf(k6, "run", "--quiet", "--no-usage-report") + args + script.toString())
            .redirectErrorStream(true).also { it.environment()["K6_NO_USAGE_REPORT"] = "true" }.start()
        val log = p.inputStream.bufferedReader().readText()
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue()
        assertThat(p.exitValue()).withFailMessage(log).isEqualTo(0)
        return log
    }

    /** Validation script played by k6 with N iterations, its events read back like the Check User Path K6 window. */
    private fun timeline(k6: String, p: NeoLoadProject, name: String, iterations: Int): CheckTimeline {
        val up = p.userPaths[0]
        val script = write(name, generator.generate(up, p, embedScenario = false, validationTags = true).content)
        val console = tempDir.resolve("$name-console.log")
        run(k6, script, "--vus", "1", "--iterations", iterations.toString(), "--console-output", console.toString())
        val t = CheckTimeline(generator.generate(up, p, embedScenario = false, sourceMap = true).sourceMap, compareRecorded = true, iterations = iterations)
        Files.readAllLines(console).forEach { line ->
            when (val x = K6Validator.parseLine(line)) {
                is K6Validator.Trace -> t.onTrace(x)
                is K6Validator.NodeEvent -> t.onEvent(x)
            }
        }
        t.finish(stopped = false, timedOut = false, exitCode = 0)
        assertThat(t.mappingOk).isTrue()
        return t
    }

    /** Node id of the element named [name] in the tree of this timeline. */
    private fun CheckTimeline.node(name: String): Int = (0 until nodeCount).first { sourceOf(it)?.name == name }

    @Test
    fun `GoToNext and Stop VU are thrown up to the iteration, a path without them is unchanged`() {
        val p = project(8080, listOf(tx("T1", req("/a"), gotoNext, req("/b")), tx("T2", req("/c"), TryStep(name = "Try", steps = listOf(stopVu)))))
        val script = generator.generate(p.userPaths[0], p, embedScenario = false).content
        assertThat(script).contains("const NL_GOTO_NEXT = { nl: 'goto' };", "let __nlVuStopped = false;")
        assertThat(script).contains("throw NL_GOTO_NEXT;", "__nlVuStopped = true;", "throw NL_STOP_VU;")
        assertThat(script).contains("if (__nlVuStopped) { nlVuIdle(); return; }")
        assertThat(script).contains("if (!nlFlow(__nlErr)) throw __nlErr;")
        assertThat(script).contains("if (nlIsLastIteration() || __nlVuStopped || __nlNewVu) nlEnd(ctx);")
        // the jump goes through the catch of a NeoLoad Try…Catch: it is not an error
        assertThat(script).contains("if (nlFlow(e)) throw e;")
        // not a script: no `return`, no try/catch of a JavaScript step
        assertThat(script).doesNotContain("return; //").doesNotContain("JavaScript step error")

        val plain = project(8080, listOf(tx("T1", req("/a"))))
        assertThat(generator.generate(plain.userPaths[0], plain, embedScenario = false).content)
            .doesNotContain("NL_GOTO_NEXT").doesNotContain("nlFlow").doesNotContain("__nlVuStopped")
    }

    @Test
    fun `the validation scripts with jumps in the Init, the Actions and the End stay valid once cleaned`() {
        val k6 = K6Validator.findK6()
        val variants = mapOf(
            "actions" to project(8080, listOf(tx("T1", req("/a"), gotoNext), req("/b"))),
            "pacing" to project(8080, listOf(req("/a"), stopVu), end = emptyList(), pacing = Pacing(1.0)),
            "plain" to project(8080, listOf(gotoNext), init = emptyList(), end = emptyList()),
            "init" to project(8080, listOf(req("/a")), init = listOf(req("/login"), newVu, req("/never"))),
            "end" to project(8080, listOf(req("/a")), end = listOf(req("/logout"), stopVu, req("/never"))),
        )
        for ((name, p) in variants) {
            val validation = generator.generate(p.userPaths[0], p, embedScenario = false, validationTags = true).content
            val clean = ClaudeCorrelation.cleanForExport(validation)
            assertThat(clean).withFailMessage(clean).doesNotContain("@nlv").doesNotContain("nlJump").doesNotContain("nlEmit(")
            if (k6 == null) continue
            for ((kind, js) in listOf("validation" to validation, "clean" to clean, "export" to generator.generate(p.userPaths[0], p, embedScenario = false).content)) {
                val f = write("$name-$kind", js)
                val proc = ProcessBuilder(k6, "inspect", f.toString()).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().readText()
                assertThat(proc.waitFor()).withFailMessage("$name/$kind\n$out\n$js").isEqualTo(0)
            }
        }
    }

    @Test
    fun `the parser reads GoToNext and Stop VU with their names and the new virtual user option`() {
        val dir = tempDir.resolve("Flow")
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("Flow.nlp"), "project.name=Flow\nproject.config.path=repository.xml\n")
        Files.writeString(dir.resolve("repository.xml"), """
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Flow">
                <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                <actions-container clearUserIterationDataMode="AUTO" element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="tx"/>
                </actions-container>
                <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
              </virtual-user>
              <basic-logical-action-container element-number="1" execution-type="0" name="01 Commande" uid="tx" weightsEnabled="false">
                <weighted-embedded-action uid="g"/>
                <weighted-embedded-action uid="s"/>
                <weighted-embedded-action uid="n"/>
              </basic-logical-action-container>
              <gotonext-action name="Itération suivante" uid="g"/>
              <stopvu-action name="Arrêt" startNewVu="false" uid="s"/>
              <stopvu-action name="Nouvel utilisateur" startNewVu="true" uid="n"/>
            </repository>
        """.trimIndent())
        val up = NeoLoadXmlParser().parse(dir).project.userPaths.single { it.name == "Flow" }
        val steps = (up.actions.steps.single() as TransactionStep).transaction.steps.map { it as JavaScriptStep }
        assertThat(steps.map { it.name to it.flow }).containsExactly(
            "Itération suivante" to FlowJump.GOTO_NEXT, "Arrêt" to FlowJump.STOP_VU, "Nouvel utilisateur" to FlowJump.NEW_VU)
    }

    @Test
    fun `a GoToNext in a transaction skips the rest of the iteration`() {
        val k6 = k6()
        Site().use { site ->
            val p = project(site.port, listOf(tx("T1", req("/a"), gotoNext, req("/b")), tx("T2", req("/c"))))
            run(k6, write("goto", generator.generate(p.userPaths[0], p, embedScenario = false).content), "--vus", "1", "--iterations", "2")
            // before: /a /c in each iteration (the `return` only left T1)
            assertThat(site.hits).containsExactly("/login", "/a", "/a", "/logout")

            // Check User Path K6: no exception, the elements after the jump are not played, normally
            site.hits.clear()
            val t = timeline(k6, p, "goto-check", 1)
            val labels = t.lines.map { it.label }
            assertThat(labels).withFailMessage(labels.toString())
                .containsSubsequence("Init", "/login", "Actions", "T1", "/a", "Itération suivante", "End", "/logout")
                .doesNotContain("/b", "T2", "/c")
            assertThat(t.lines.first { it.label == "Itération suivante" }.state).isEqualTo(CheckTimeline.State.OK)
            assertThat(t.lines.first { it.label == "T1" }.state).isEqualTo(CheckTimeline.State.OK)
            assertThat(t.notPlayed(t.node("/b"), 0)).isEqualTo(CheckTimeline.NotPlayed.NEUTRAL)
            assertThat(t.notPlayed(t.node("/c"), 0)).isEqualTo(CheckTimeline.NotPlayed.NEUTRAL)
            val s = t.summary()
            assertThat(s.errors).isEqualTo(0)
            assertThat(s.exceptions).isEmpty()
            assertThat(s.aborts).isEmpty()
        }
    }

    @Test
    fun `a Stop VU plays the End once and stops the virtual user`() {
        val k6 = k6()
        Site().use { site ->
            val p = project(site.port, listOf(tx("T1", req("/work"), stopVu, req("/never")), tx("T2", req("/never2"))))
            run(k6, write("stop", generator.generate(p.userPaths[0], p, embedScenario = false).content), "--vus", "1", "--iterations", "3")
            // before: /work /never2 in each of the 3 iterations
            assertThat(site.hits).containsExactly("/login", "/work", "/logout")

            // Check User Path K6 with 3 iterations: the iterations after the stop are not played, normally
            site.hits.clear()
            val t = timeline(k6, p, "stop-check", 3)
            assertThat(site.hits).containsExactly("/login", "/work", "/logout")
            assertThat(t.lines.filter { it.label == "/logout" }.map { it.iteration }).containsExactly(-1)
            assertThat(t.notPlayed(t.node("/never"), 0)).isEqualTo(CheckTimeline.NotPlayed.NEUTRAL)
            assertThat(t.notPlayed(t.node("/work"), 1)).isEqualTo(CheckTimeline.NotPlayed.NEUTRAL)
            assertThat(t.notPlayed(t.node("/never2"), 2)).isEqualTo(CheckTimeline.NotPlayed.NEUTRAL)
            val s = t.summary(3)
            assertThat(s.errors).isEqualTo(0)
            assertThat(s.exceptions).isEmpty()

            // Stop VU in the Init: no Actions, the End is played
            site.hits.clear()
            val inInit = project(site.port, listOf(req("/never")), init = listOf(req("/login"), stopVu, req("/never-init")))
            run(k6, write("stop-init", generator.generate(inInit.userPaths[0], inInit, embedScenario = false).content), "--vus", "1", "--iterations", "2")
            assertThat(site.hits).containsExactly("/login", "/logout")

            // a test by duration: the stopped virtual user does not spin (one empty iteration per second)
            site.hits.clear()
            val noEnd = project(site.port, listOf(req("/work"), stopVu), end = emptyList())
            val json = tempDir.resolve("idle.json")
            run(k6, write("idle", generator.generate(noEnd.userPaths[0], noEnd, embedScenario = false).content),
                "--vus", "1", "--duration", "3s", "--out", "json=$json")
            assertThat(site.hits).containsExactly("/login", "/work")
            val (_, _, iterations) = Files.newBufferedReader(json).use { K6Validator.parseJsonOutput(it.lineSequence()) }
            assertThat(iterations).isBetween(1, 6)
        }
    }

    @Test
    fun `a Stop VU that starts a new virtual user plays the End, then the Init again`() {
        val k6 = k6()
        Site().use { site ->
            val p = project(site.port, listOf(req("/work"), newVu, req("/never")))
            run(k6, write("newvu", generator.generate(p.userPaths[0], p, embedScenario = false).content), "--vus", "1", "--iterations", "2")
            assertThat(site.hits).containsExactly("/login", "/work", "/logout", "/login", "/work", "/logout")
        }
    }

    @Test
    fun `the catch of a NeoLoad Try is played after a JavaScript or an SQL error`() {
        val k6 = k6()
        Site().use { site ->
            val p = project(site.port, init = listOf(SqlConnectionStep(name = "Connexion", connectionName = "db", connectionUrl = "jdbc:postgresql://127.0.0.1:5432/x", user = "u")),
                end = emptyList(), actions = listOf(
                    TryStep(name = "Try JS", steps = listOf(JavaScriptStep(name = "Script KO", script = "throw new Error('boom');"), req("/never-js")),
                        catchSteps = listOf(req("/caught-js"))),
                    TryStep(name = "Try SQL", steps = listOf(tx("Base", SqlStatementStep(name = "Insertion", connectionName = "db",
                        type = SqlStatementType.UPDATE, statement = "INSERT INTO commandes VALUES (1)"), req("/never-sql"))),
                        catchSteps = listOf(req("/caught-sql"))),
                    // outside a Try the errors are still swallowed, the iteration goes on (like NeoLoad)
                    SqlStatementStep(name = "Lecture", connectionName = "db", type = SqlStatementType.QUERY, statement = "SELECT * FROM stock", variableName = "stock"),
                    JavaScriptStep(name = "Script KO hors Try", script = "throw new Error('ignored');"),
                    req("/after"),
                ))
            val export = generator.generate(p.userPaths[0], p, embedScenario = false).content
            assertThat(export).contains("function sqlExec(db, name, statement, rethrow) {", "if (rethrow) throw e;")
            assertThat(export).contains("sqlExec(db_db, 'Insertion', 'INSERT INTO commandes VALUES (1)', true);")
            assertThat(export).contains("const rows1 = sqlQuery(db_db, 'Lecture', 'SELECT * FROM stock');")
            assertThat(export.split("throw e; // NeoLoad Try…Catch").size - 1).isEqualTo(1) // the script in the Try only

            // xk6-sql replaced by a module whose statements fail (the extension is not needed to play the wrappers)
            fun fakeSql(js: String) = js.replace(Regex("from 'k6/x/sql/driver/[a-z0-9]+'"), "from './fake-driver.js'")
                .replace("from 'k6/x/sql'", "from './fake-sql.js'")
            val script = write("try", fakeSql(export))
            Files.writeString(script.resolveSibling("fake-driver.js"), "export default 'fake-driver';\n")
            Files.writeString(script.resolveSibling("fake-sql.js"), """
                export default { open() { return {
                  exec(s) { throw new Error('relation "commandes" does not exist'); },
                  query(s) { throw new Error('relation "stock" does not exist'); },
                  close() {},
                }; } };
            """.trimIndent())
            run(k6, script, "--vus", "1", "--iterations", "1")
            // before: /never-js, /never-sql, /after (the errors never reached the catch)
            assertThat(site.hits).containsExactly("/caught-js", "/caught-sql", "/after")

            // Check User Path K6: the elements in error are red, the catch branch is played
            site.hits.clear()
            val check = write("try-check", fakeSql(generator.generate(p.userPaths[0], p, embedScenario = false, validationTags = true).content))
            Files.copy(script.resolveSibling("fake-driver.js"), check.resolveSibling("fake-driver.js"))
            Files.copy(script.resolveSibling("fake-sql.js"), check.resolveSibling("fake-sql.js"))
            val events = mutableListOf<Any>()
            val v = K6Validator()
            v.onTrace = { synchronized(events) { events += it } }
            v.onEvent = { synchronized(events) { events += it } }
            val result = v.checkScript(check, k6, workDir = tempDir.resolve("work-try"), timeoutSeconds = 120)
            assertThat(result.loads).withFailMessage(result.log).isTrue()
            val t = CheckTimeline(generator.generate(p.userPaths[0], p, embedScenario = false, sourceMap = true).sourceMap, compareRecorded = true)
            for (x in events) when (x) { is K6Validator.Trace -> t.onTrace(x); is K6Validator.NodeEvent -> t.onEvent(x) }
            t.finish(stopped = false, timedOut = false, exitCode = result.exitCode)
            assertThat(t.mappingOk).isTrue()
            assertThat(t.lines.first { it.label == "Try JS" }.branch).isEqualTo("catch")
            assertThat(t.lines.first { it.label == "Try SQL" }.branch).isEqualTo("catch")
            assertThat(t.lines.first { it.label == "Script KO" }.state).isEqualTo(CheckTimeline.State.KO)
            assertThat(t.lines.first { it.label == "Insertion" }.state).isEqualTo(CheckTimeline.State.KO)
            assertThat(t.lines.first { it.label == "Insertion" }.message).contains("commandes")
            assertThat(t.lines.map { it.label }).contains("/caught-js", "/caught-sql", "/after").doesNotContain("/never-js", "/never-sql")
            assertThat(t.notPlayed(t.node("/never-sql"), 0)).isEqualTo(CheckTimeline.NotPlayed.NEUTRAL)
            assertThat(t.summary().aborts).isEmpty()
        }
    }
}

package com.neotys.k6.validate

import com.neotys.k6.generator.SourceNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

/** Real-time Check User Path K6 without k6: console reader, chronology of the events, « Différence » column. */
class CheckTimelineTest {

    @TempDir
    lateinit var tempDir: Path

    // ------------------------------------------------------------------ ConsoleTail

    @Test
    fun `the console reader gives each line once, whole, even when a line or a UTF-8 character is cut between two writes`() {
        val file = tempDir.resolve("k6-console.log")
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val tail = ConsoleTail(file, 20) { lines += it }.start()
        val e = "è".toByteArray(Charsets.UTF_8) // C3 A8
        FileOutputStream(file.toFile()).use { out ->
            out.write("première ligne\r\n".toByteArray(Charsets.UTF_8)); out.flush(); Thread.sleep(80)
            out.write("deuxi".toByteArray()); out.write(e, 0, 1); out.flush(); Thread.sleep(80)   // « é » cut after its 1st byte
            out.write(e, 1, 1); out.write("me ligne\n".toByteArray()); out.flush(); Thread.sleep(80)
            out.write("troisième ligne, sans fin".toByteArray(Charsets.UTF_8)); out.flush()
        }
        tail.stopAndDrain()
        // the last line has no '\n': k6 always ends its lines, an incomplete one is a line being written
        assertThat(lines).containsExactly("première ligne", "deuxième ligne")
    }

    @Test
    fun `the console reader reads what is left when it is stopped`() {
        val file = tempDir.resolve("late.log")
        val lines = mutableListOf<String>()
        val tail = ConsoleTail(file, 10_000) { lines += it }.start()
        Files.writeString(file, "a\nb\n")
        tail.stopAndDrain()
        assertThat(lines).containsExactly("a", "b")
    }

    // ------------------------------------------------------------------ ResponseDiff

    @Test
    fun `the difference of a replayed response is the share of characters that differ, like NeoLoad's`() {
        val recorded = """{"user":"alice","token":"AAAA","items":[1,2,3]}"""
        assertThat(ResponseDiff.ratio(recorded, recorded, "application/json", false)).isEqualTo(0.0)
        val changed = ResponseDiff.ratio(recorded, """{"user":"alice","token":"BBBB","items":[1,2,3]}""", "application/json", false)
        assertThat(changed).isGreaterThan(0.0).isLessThan(0.5)
        assertThat(ResponseDiff.ratio(recorded, "<html>erreur</html>", "text/html", false)).isEqualTo(1.0)
        assertThat(ResponseDiff.ratio(recorded, recorded, "image/png", false)).isEqualTo(ResponseDiff.NOT_APPLICABLE)
        assertThat(ResponseDiff.ratio(null, recorded, "application/json", false)).isEqualTo(ResponseDiff.NOT_APPLICABLE)
        assertThat(ResponseDiff.ratio(recorded, recorded, "application/json", true)).isEqualTo(ResponseDiff.UNKNOWN)
    }

    // ------------------------------------------------------------------ CheckTimeline

    private fun node(kind: String, name: String, vararg children: SourceNode, detail: String? = null): SourceNode {
        val n = SourceNode(kind, name, 1, 1, children.toMutableList(), detail = detail)
        children.forEach { it.parent = n }
        return n
    }

    /** Actions › « 01 Tx » › /a, /b ; Actions › If › /c ; Actions › /d ; End › /e (nodes 0..6 in pre-order). */
    private fun tree(): List<SourceNode> = listOf(
        node("actions", "Actions",
            node("transaction", "01 Tx", node("request", "/a", detail = "GET /a"), node("request", "/b", detail = "GET /b")),
            node("if", "Si", node("request", "/c", detail = "GET /c")),
            node("request", "/d", detail = "GET /d")),
        node("end", "End", node("request", "/e", detail = "GET /e")),
    )

    private var clock = 1_000_000L
    private fun ev(kind: String, node: Int? = null, it: Int = 0, status: String? = null, msg: String? = null, br: String? = null,
                   nodes: Int? = null, abort: String? = null, path: List<Int> = emptyList()) =
        K6Validator.NodeEvent(kind, node, it, "", clock++, status = status, message = msg, branch = br, nodes = nodes, abort = abort, path = path,
            userPath = if (kind == "start") "Parcours" else null)

    private fun trace(id: Int, node: Int, status: Int, recorded: Int = status, it: Int = 0) = K6Validator.Trace(
        id = id, iteration = it, skipped = false, recordedStatus = recorded, method = "GET", url = "http://x/$id", requestHeaders = emptyMap(),
        requestBody = "", status = status, proto = "HTTP/1.1", responseUrl = "", responseHeaders = emptyMap(), responseBody = "ok", responseSize = 2,
        durationMs = 5.0, error = null, errorCode = 0, vars = emptyList(), at = clock++, node = node)

    @Test
    fun `the chronology shows the User Path, sections, containers and elements in the order they are played`() {
        val t = CheckTimeline(tree(), compareRecorded = true)
        assertThat(t.nodeCount).isEqualTo(7)
        t.onEvent(ev("start", nodes = 7))
        t.onEvent(ev("iter"))
        t.onEvent(ev("b", -2))
        t.onEvent(ev("b", 0))
        t.onEvent(ev("b", 1)); t.onTrace(trace(0, 1, 200)); t.onEvent(ev("e", 1, status = "ok"))
        // a request is red as soon as its trace arrives, and its open container shows it
        t.onEvent(ev("b", 2)); val d = t.onTrace(trace(1, 2, 500, recorded = 200))
        assertThat(d.changed.map { it.label }).contains("/b")
        assertThat(t.lines.first { it.label == "01 Tx" }.koInside).isTrue()
        t.onEvent(ev("e", 2, status = "ok")); t.onEvent(ev("e", 0, status = "ok"))
        t.onEvent(ev("b", 3)); t.onEvent(ev("e", 3, status = "ok"))           // If: condition false, /c not played
        t.onEvent(ev("b", 5)); t.onTrace(trace(3, 5, 200)); t.onEvent(ev("e", 5, status = "ok"))
        t.onEvent(ev("e", -2, status = "ok"))
        t.onEvent(ev("b", -3, it = -1)); t.onEvent(ev("b", 6, it = -1)); t.onTrace(trace(4, 6, 200, it = -1))
        t.onEvent(ev("e", 6, it = -1, status = "ok")); t.onEvent(ev("e", -3, it = -1, status = "ok"))
        t.onEvent(ev("fin"))
        t.finish(stopped = false, timedOut = false, exitCode = 0)

        assertThat(t.lines.map { it.kind to it.label }).containsExactly(
            CheckTimeline.Kind.PATH to "Parcours", CheckTimeline.Kind.SECTION to "Actions", CheckTimeline.Kind.PAGE to "01 Tx",
            CheckTimeline.Kind.REQUEST to "/a", CheckTimeline.Kind.REQUEST to "/b", CheckTimeline.Kind.CONDITION to "Si",
            CheckTimeline.Kind.REQUEST to "/d", CheckTimeline.Kind.SECTION to "End", CheckTimeline.Kind.REQUEST to "/e")
        assertThat(t.lines.map { it.depth }).containsExactly(0, 1, 2, 3, 3, 2, 2, 1, 2)
        assertThat(t.lines.first { it.label == "/b" }.state).isEqualTo(CheckTimeline.State.KO)
        assertThat(t.lines.first { it.label == "01 Tx" }.state).isEqualTo(CheckTimeline.State.KO)
        assertThat(t.stateOf(-2, 0)).isEqualTo(CheckTimeline.State.KO)
        assertThat(t.lines.first().state).isEqualTo(CheckTimeline.State.KO)
        // branch not taken: not played, normally
        assertThat(t.notPlayed(4, 0)).isEqualTo(CheckTimeline.NotPlayed.NEUTRAL)
        assertThat(t.notPlayed(1, 0)).isNull()
        val s = t.summary()
        assertThat(s.expectedRequests).isEqualTo(5)
        assertThat(s.playedRequests).isEqualTo(4)
        assertThat(s.koRequests).isEqualTo(1)
        assertThat(s.notPlayedNeutral).isEqualTo(1)
        assertThat(s.notPlayedError).isEqualTo(0)
        assertThat(s.pages).isEqualTo(1)
        assertThat(s.errors).isEqualTo(1)
    }

    @Test
    fun `an exception that stops the iteration marks the element in error and what was not reached as interrupted`() {
        val t = CheckTimeline(tree(), compareRecorded = true)
        t.onEvent(ev("start", nodes = 7)); t.onEvent(ev("iter"))
        t.onEvent(ev("b", -2)); t.onEvent(ev("b", 0))
        t.onEvent(ev("b", 1)); t.onTrace(trace(0, 1, 200)); t.onEvent(ev("e", 1, status = "ok"))
        t.onEvent(ev("b", 2))
        t.onEvent(ev("x", 2, msg = "URIError: URI malformed", path = listOf(-2, 0, 2)))
        t.onEvent(ev("e", 2, status = "ko", msg = "URIError: URI malformed"))
        t.onEvent(ev("e", 0, status = "abort")); t.onEvent(ev("e", -2, status = "abort"))
        t.onEvent(ev("fin", abort = "URIError: URI malformed"))
        t.finish(stopped = false, timedOut = false, exitCode = 0)

        assertThat(t.lines.first { it.label == "/b" }.state).isEqualTo(CheckTimeline.State.KO)
        assertThat(t.lines.first { it.label == "/b" }.message).isEqualTo("URIError: URI malformed")
        // /d (node 5) comes after the exception in the same Actions: an error, even though k6 exits with 0
        assertThat(t.notPlayed(5, 0)).isEqualTo(CheckTimeline.NotPlayed.INTERRUPTED)
        // the End (not played since the exception stopped the iteration before it here)
        assertThat(t.notPlayed(6, -1)).isEqualTo(CheckTimeline.NotPlayed.INTERRUPTED)
        val s = t.summary()
        assertThat(s.aborts).hasSize(1)
        assertThat(s.exceptions.single()).contains("/b").contains("URIError")
        assertThat(s.notPlayedError).isGreaterThanOrEqualTo(2)
    }

    @Test
    fun `a stopped run closes the open lines as stopped`() {
        val t = CheckTimeline(tree(), compareRecorded = true)
        t.onEvent(ev("start", nodes = 7)); t.onEvent(ev("iter"))
        t.onEvent(ev("b", -2)); t.onEvent(ev("b", 0)); t.onEvent(ev("b", 1))
        assertThat(t.stateOf(1, 0)).isEqualTo(CheckTimeline.State.RUNNING)
        t.finish(stopped = true, timedOut = false, exitCode = -1)
        assertThat(t.lines.first { it.label == "/a" }.state).isEqualTo(CheckTimeline.State.STOPPED)
        assertThat(t.notPlayed(5, 0)).isEqualTo(CheckTimeline.NotPlayed.STOPPED)
        assertThat(t.lines.first().state).isEqualTo(CheckTimeline.State.STOPPED)
    }

    @Test
    fun `the rounds of a loop are lines of their own, and each round keeps its request`() {
        val loop = listOf(node("actions", "Actions", node("loop", "Boucle", node("request", "/item", detail = "GET /item"))))
        val t = CheckTimeline(loop, compareRecorded = true)
        t.onEvent(ev("start", nodes = 2)); t.onEvent(ev("iter")); t.onEvent(ev("b", -2)); t.onEvent(ev("b", 0))
        for (i in 0..1) {
            t.onEvent(K6Validator.NodeEvent("tour", 0, 0, "", clock++, round = i))
            t.onEvent(K6Validator.NodeEvent("b", 1, 0, "0:$i", clock++))
            t.onTrace(trace(0, 1, if (i == 0) 500 else 200, recorded = 200).copy(loopKey = "0:$i"))
            t.onEvent(K6Validator.NodeEvent("e", 1, 0, "0:$i", clock++, status = "ok"))
        }
        t.onEvent(K6Validator.NodeEvent("e", 0, 0, "", clock++, status = "ok", round = 2))
        t.onEvent(ev("e", -2, status = "ok")); t.onEvent(ev("fin"))
        t.finish(false, false, 0)
        assertThat(t.lines.map { it.label }).containsExactly("Parcours", "Actions", "Boucle", "Tour 1", "/item", "Tour 2", "/item")
        assertThat(t.lines.first { it.label == "Boucle" }.rounds).isEqualTo(2)
        // the first round failed: the element of the tree is red even though the last round is green
        assertThat(t.stateOf(1, 0)).isEqualTo(CheckTimeline.State.KO)
        assertThat(t.linesOf(1, 0)).hasSize(2)
    }

    @Test
    fun `changing the comparison with the recorded statuses after the run recomputes the states`() {
        val t = CheckTimeline(tree(), compareRecorded = true)
        t.onEvent(ev("start", nodes = 7)); t.onEvent(ev("iter")); t.onEvent(ev("b", -2)); t.onEvent(ev("b", 0))
        // 200 played, 404 recorded: an error when comparing with the recording, fine otherwise
        t.onEvent(ev("b", 1)); t.onTrace(trace(0, 1, 200, recorded = 404)); t.onEvent(ev("e", 1, status = "ok"))
        t.onEvent(ev("b", 2)); t.onTrace(trace(1, 2, 200)); t.onEvent(ev("e", 2, status = "ok"))
        t.onEvent(ev("e", 0, status = "ok")); t.onEvent(ev("b", 3)); t.onEvent(ev("e", 3, status = "ok"))
        t.onEvent(ev("b", 5)); t.onTrace(trace(2, 5, 200)); t.onEvent(ev("e", 5, status = "ok")); t.onEvent(ev("e", -2, status = "ok"))
        t.onEvent(ev("b", -3, it = -1)); t.onEvent(ev("b", 6, it = -1)); t.onTrace(trace(3, 6, 200, it = -1))
        t.onEvent(ev("e", 6, it = -1, status = "ok")); t.onEvent(ev("e", -3, it = -1, status = "ok")); t.onEvent(ev("fin"))
        t.finish(false, false, 0)
        assertThat(t.lines.first { it.label == "01 Tx" }.state).isEqualTo(CheckTimeline.State.KO)
        assertThat(t.summary().errors).isEqualTo(1)
        t.reevaluate(false)
        assertThat(t.lines.first { it.label == "/a" }.state).isEqualTo(CheckTimeline.State.OK)
        assertThat(t.lines.first { it.label == "01 Tx" }.state).isEqualTo(CheckTimeline.State.OK)
        assertThat(t.lines.first().state).isEqualTo(CheckTimeline.State.OK)
        assertThat(t.summary().errors).isEqualTo(0)
    }

    @Test
    fun `an element of an If not reached because of an exception is an error, not a branch not taken`() {
        val t = CheckTimeline(tree(), compareRecorded = true)
        t.onEvent(ev("start", nodes = 7)); t.onEvent(ev("iter")); t.onEvent(ev("b", -2))
        t.onEvent(ev("b", 0)); t.onEvent(ev("e", 0, status = "ok"))
        // the condition of the If throws: no branch, the If ends in error
        t.onEvent(ev("b", 3)); t.onEvent(ev("x", 3, msg = "TypeError", path = listOf(-2, 3)))
        t.onEvent(ev("e", 3, status = "ko", msg = "TypeError")); t.onEvent(ev("e", -2, status = "abort"))
        t.onEvent(ev("fin", abort = "TypeError"))
        t.finish(false, false, 0)
        assertThat(t.notPlayed(4, 0)).isEqualTo(CheckTimeline.NotPlayed.INTERRUPTED)
        assertThat(t.notPlayed(5, 0)).isEqualTo(CheckTimeline.NotPlayed.INTERRUPTED)
        // the If's own exception counts as an error even though no leaf element failed
        assertThat(t.summary().otherKo).isEqualTo(1)
    }

    @Test
    fun `older traces without element events still give lines, under the User Path`() {
        val t = CheckTimeline(tree(), compareRecorded = true)
        t.onTrace(trace(0, 1, 200).copy(node = null))
        t.onTrace(trace(1, 2, 200).copy(node = null))
        t.finish(false, false, 0)
        assertThat(t.lines.map { it.kind }).containsExactly(CheckTimeline.Kind.PATH, CheckTimeline.Kind.REQUEST, CheckTimeline.Kind.REQUEST)
        // request ids are mapped back to the i-th request of the tree
        assertThat(t.lines[1].node).isEqualTo(1)
        assertThat(t.lines[2].state).isEqualTo(CheckTimeline.State.OK)
    }
}

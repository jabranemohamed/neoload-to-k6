package com.neotys.k6.validate

import com.neotys.k6.generator.SourceNode
import com.neotys.k6.generator.ValidationTrace
import java.util.IdentityHashMap

/**
 * Chronology of a Check User Path K6, like the table of NeoLoad's « Valider un Parcours Utilisateur »: a line for
 * the User Path, then Init / Actions / End, transactions, pages, loops (one line per round) and every element
 * (request, SAP action, JavaScript, delay…) in the order they are played, each with its state.
 *
 * Fed live, in execution order, by the events and traces of the validation script ([onEvent], [onTrace], see
 * `generator/ValidationTrace`), then closed by [finish]. Pure logic (no Swing, no k6): the window only renders it.
 *
 * [tops] are the source-map nodes of the User Path (`LiveConverter.LiveScript.nodes`): the step nodes under
 * init / actions / end, in pre-order, are the node ids `n` of the events (same order as the generator).
 */
class CheckTimeline(tops: List<SourceNode>, compareRecorded: Boolean, private val iterations: Int = 1) {

    /** Compare the statuses with the ones recorded by NeoLoad (option); changed after the run by [reevaluate]. */
    var compareRecorded: Boolean = compareRecorded
        private set

    enum class State { RUNNING, OK, KO, SKIPPED, INTERRUPTED, STOPPED, NOT_CONVERTED }

    enum class Kind { PATH, SECTION, CONTAINER, PAGE, LOOP, ROUND, CONDITION, REQUEST, SAP, JS, DELAY, OTHER }

    /** Why an element of the tree was not played (see [notPlayed]). */
    enum class NotPlayed {
        /** Branch not taken, loop without round, after a GoToNext / Stop VU, Try without exception: normal. */
        NEUTRAL,
        /** Not reached because an exception, the time limit or a k6 error stopped the iteration: an error. */
        INTERRUPTED,
        /** Not reached because the user stopped the verification. */
        STOPPED,
        /** Its container was played to the end without it: unexpected (counted as an error). */
        UNEXPECTED,
    }

    class Line internal constructor(
        val index: Int,
        val kind: Kind,
        /** Node id (rank in pre-order, -1 Init, -2 Actions, -3 End), null for the User Path line. */
        val node: Int?,
        val source: SourceNode?,
        val iteration: Int,
        val loopKey: String,
        val depth: Int,
        val start: Long,
        val label: String,
        /** Loop round (0-based) of a ROUND line. */
        val round: Int = -1,
    ) {
        var end: Long = 0; internal set
        var durationMs: Long = -1; internal set
        var state: State = State.RUNNING; internal set
        var trace: K6Validator.Trace? = null; internal set
        var message: String? = null; internal set
        var branch: String? = null; internal set
        var rounds: Int? = null; internal set
        var waitMs: Long = 0; internal set
        var plannedWaitMs: Long = 0; internal set
        /** `st` of the end event: ok, ko, abort, stop, skip (null while open). */
        var endStatus: String? = null; internal set
        /** A descendant is in error (shown while the container is still open). */
        var koInside: Boolean = false; internal set
        var parent: Line? = null; internal set
        internal val children = ArrayList<Line>()
        /** Closed by [finish] (still open when the run ended), and by the user's stop. */
        internal var closedAtFinish = false
        internal var stoppedByUser = false
        val closed: Boolean get() = end > 0
        override fun toString() = "#$index $kind $label it=$iteration $state"
    }

    /** Lines added and lines changed by one call (the window inserts / repaints only those). */
    class Delta(val added: List<Line>, val changed: List<Line>) {
        val isEmpty: Boolean get() = added.isEmpty() && changed.isEmpty()
    }

    /**
     * Requests and SAP actions are counted once per element and iteration (a request played in every round of a loop
     * counts once, in error if one round is), like the tree; [expectedRequests] / [expectedSap] are the elements of the tree.
     */
    class Summary(
        val expectedRequests: Int, val playedRequests: Int, val okRequests: Int, val koRequests: Int, val skippedRequests: Int,
        val expectedSap: Int, val sapActions: Int, val sapKo: Int, val jsSteps: Int, val jsKo: Int, val otherKo: Int,
        val notPlayedNeutral: Int, val notPlayedError: Int, val notPlayedStopped: Int,
        val pages: Int, val pagesPlayed: Int, val bytes: Long, val firstStart: Long, val lastEnd: Long,
        val waitNotPlayedMs: Long, val iterationsStarted: Int, val failedAssertions: Int,
        val exceptions: List<String>, val aborts: List<String>,
    ) {
        /** Elements in error: requests, SAP actions, scripts, other elements, and elements not played because of an error. */
        val errors: Int get() = koRequests + sapKo + jsKo + otherKo + notPlayedError
        /** Played duration + waits computed and not played (NeoLoad's « Temps d'exécution »). */
        val executionMs: Long get() = (if (firstStart > 0 && lastEnd >= firstStart) lastEnd - firstStart else 0) + waitNotPlayedMs
    }

    // ------------------------------------------------------------------ node table

    private val nodes = ArrayList<SourceNode>()
    private val nodeIndex = IdentityHashMap<SourceNode, Int>()
    private val sections = HashMap<Int, SourceNode>()
    private val requestNodes = ArrayList<SourceNode>()
    private val sapNodes = ArrayList<SourceNode>()

    init {
        fun walk(n: SourceNode) {
            nodeIndex[n] = nodes.size
            nodes += n
            when (n.kind) { "request" -> requestNodes += n; "sap" -> sapNodes += n }
            n.children.forEach(::walk)
        }
        // generation order: Init, Actions, End
        for ((kind, id) in listOf("init" to ValidationTrace.NODE_INIT, "actions" to ValidationTrace.NODE_ACTIONS, "end" to ValidationTrace.NODE_END)) {
            val top = tops.firstOrNull { it.kind == kind } ?: continue
            sections[id] = top
            nodeIndex[top] = id
            top.children.forEach(::walk)
        }
    }

    /** Number of step nodes (must equal the `nodes` of the start event, otherwise the project changed). */
    val nodeCount: Int get() = nodes.size

    /** False when the script played does not match the tree (project changed between the conversion and the run). */
    var mappingOk: Boolean = true; private set

    var userPathName: String? = null; private set

    /** Node id of a source node (-1 Init, -2 Actions, -3 End), null if it is not a step of Init / Actions / End. */
    fun idOf(src: SourceNode): Int? = nodeIndex[src]

    fun sourceOf(id: Int): SourceNode? = if (id < 0) sections[id] else nodes.getOrNull(id)

    // ------------------------------------------------------------------ lines

    private val all = ArrayList<Line>()
    val lines: List<Line> get() = all

    private val open = ArrayList<Line>()
    private val linesOf = HashMap<String, MutableList<Line>>()
    private val traces = ArrayList<K6Validator.Trace>()
    private val iterationAbort = HashMap<Int, String>()
    private val iterationWait = HashMap<Int, Long>()
    private val iterationsSeen = LinkedHashSet<Int>()
    private val exceptions = ArrayList<String>()
    private var sawElementEvents = false
    /** Iteration of a NeoLoad Stop Virtual User: the virtual user plays nothing more after it (End excepted). */
    private var vuStoppedAt: Int? = null
    private var finished = false
    private var stopped = false
    private var failedRun = false
    private var lastAt = 0L

    var firstStart: Long = 0; private set

    /** Number of traces received (requests and SAP actions). */
    fun traceCount(): Int = traces.size

    val isFinished: Boolean get() = finished

    private fun key(node: Int?, iteration: Int) = "$node|$iteration"

    private fun add(kind: Kind, node: Int?, src: SourceNode?, iteration: Int, loopKey: String, at: Long, label: String,
                    added: MutableList<Line>, round: Int = -1): Line {
        val parent = open.lastOrNull()
        val l = Line(all.size, kind, node, src, iteration, loopKey, if (parent == null) 0 else parent.depth + 1, at, label, round)
        l.parent = parent
        parent?.children?.add(l)
        all += l
        added += l
        if (node != null && kind != Kind.ROUND) linesOf.getOrPut(key(node, iteration)) { mutableListOf() } += l
        if (firstStart == 0L && at > 0) firstStart = at
        return l
    }

    private fun ensurePath(at: Long, added: MutableList<Line>) {
        if (open.isEmpty() && all.isEmpty()) open += add(Kind.PATH, null, null, 0, "", at, userPathName ?: "", added)
    }

    private fun kindOf(src: SourceNode?, node: Int): Kind = when {
        node < 0 -> Kind.SECTION
        src == null -> Kind.OTHER
        else -> when (src.kind) {
            "request" -> Kind.REQUEST
            "sap" -> Kind.SAP
            "javascript" -> Kind.JS
            "delay", "thinktime" -> Kind.DELAY
            "loop", "while" -> Kind.LOOP
            "if", "switch", "try" -> Kind.CONDITION
            "transaction" -> if (isPage(src)) Kind.PAGE else Kind.CONTAINER
            else -> Kind.OTHER
        }
    }

    private fun labelOf(src: SourceNode?, node: Int, iteration: Int): String = when (node) {
        ValidationTrace.NODE_INIT -> "Init"
        ValidationTrace.NODE_END -> "End"
        ValidationTrace.NODE_ACTIONS -> if (iterations > 1) "Actions · itération ${iteration + 1}" else "Actions"
        else -> src?.name ?: "élément #$node"
    }

    private fun findOpen(node: Int?, iteration: Int, loopKey: String): Int {
        for (i in open.indices.reversed()) {
            val l = open[i]
            if (l.kind != Kind.ROUND && l.node == node && l.iteration == iteration && l.loopKey == loopKey) return i
        }
        return -1
    }

    // ------------------------------------------------------------------ events

    fun onEvent(e: K6Validator.NodeEvent): Delta {
        val added = mutableListOf<Line>()
        val changed = mutableListOf<Line>()
        if (e.at > lastAt) lastAt = e.at
        when (e.kind) {
            "start" -> {
                userPathName = e.userPath
                if (e.nodes != null && e.nodes != nodes.size) mappingOk = false
                ensurePath(e.at, added)
            }
            "iter" -> { ensurePath(e.at, added); iterationsSeen += e.iteration }
            "b" -> {
                ensurePath(e.at, added)
                sawElementEvents = true
                val node = e.node ?: return Delta(added, changed)
                val src = if (mappingOk) sourceOf(node) else null
                val l = add(kindOf(src, node), node, src, e.iteration, e.loopKey, e.at, labelOf(src, node, e.iteration), added)
                l.plannedWaitMs = e.plannedWaitMs
                open += l
            }
            "e" -> {
                val i = findOpen(e.node, e.iteration, e.loopKey)
                if (i < 0) return Delta(added, changed)
                while (open.size > i + 1) closeLine(open.removeAt(open.size - 1), e.at, null, "stop", null, changed)
                val l = open.removeAt(i)
                l.waitMs = e.waitMs
                if (e.branch != null) l.branch = e.branch
                if (e.round != null) l.rounds = e.round
                closeLine(l, e.at, e.durationMs, e.status ?: "ok", e.message, changed)
            }
            "tour" -> {
                val i = findOpen(e.node, e.iteration, e.loopKey)
                if (i < 0) return Delta(added, changed)
                while (open.size > i + 1) closeLine(open.removeAt(open.size - 1), e.at, null, "ok", null, changed)
                val loop = open[i]
                loop.rounds = (e.round ?: 0) + 1
                changed += loop
                val r = add(Kind.ROUND, loop.node, loop.source, e.iteration, e.loopKey, e.at, "Tour ${(e.round ?: 0) + 1}", added, e.round ?: 0)
                open += r
            }
            "br" -> {
                val i = findOpen(e.node, e.iteration, e.loopKey)
                if (i >= 0) { open[i].branch = e.branch; changed += open[i] }
            }
            "x" -> {
                val where = e.node?.let { n -> (if (mappingOk) sourceOf(n)?.name else null) ?: "#$n" } ?: "itération"
                exceptions += "$where : ${e.message ?: "exception"}"
                val i = findOpen(e.node, e.iteration, e.loopKey)
                if (i >= 0) {
                    val l = open[i]
                    if (l.message == null) l.message = e.message
                    setState(l, State.KO, changed)
                }
            }
            "fin" -> {
                if (e.waitMs > 0) iterationWait[e.iteration] = e.waitMs
                if (e.abort != null) iterationAbort[e.iteration] = e.abort
            }
            // NeoLoad Stop Virtual User (End: iteration -1, nothing follows it)
            "vu" -> if (e.status == "stop" && e.iteration >= 0) vuStoppedAt = minOf(vuStoppedAt ?: e.iteration, e.iteration)
        }
        return Delta(added, changed)
    }

    fun onTrace(t: K6Validator.Trace): Delta {
        val added = mutableListOf<Line>()
        val changed = mutableListOf<Line>()
        traces += t
        if (t.at > lastAt) lastAt = t.at
        ensurePath(if (t.at > 0) t.at - t.durationMs.toLong() else lastAt, added)
        val node = t.node ?: nodeOfTraceId(t.id)
        val i = if (node == null) -1 else findOpen(node, t.iteration, t.loopKey)
        val line = if (i >= 0) open[i] else {
            // older script (no element events) or element begun before a reset: a closed line under the open container
            val src = node?.let { if (mappingOk) sourceOf(it) else null }
            val start = if (t.skipped || t.at == 0L) maxOf(lastAt, t.at) else t.at - t.totalWithConnectMs.toLong()
            add(if (t.id >= K6Validator.SAP_TRACE_BASE) Kind.SAP else Kind.REQUEST, node ?: (-1000 - t.id), src, t.iteration,
                t.loopKey, start, src?.name ?: t.url.ifEmpty { "#${t.id}" }, added).also {
                it.end = maxOf(t.at, start)
                it.durationMs = t.durationMs.toLong()
                it.endStatus = "ok"
            }
        }
        line.trace = t
        if (t.exception != null && line.message == null) line.message = t.exception
        setState(line, stateOf(t), changed)
        if (line !in added) changed += line
        return Delta(added, changed)
    }

    private fun nodeOfTraceId(id: Int): Int? {
        val src = if (id >= K6Validator.SAP_TRACE_BASE) sapNodes.getOrNull(id - K6Validator.SAP_TRACE_BASE) else requestNodes.getOrNull(id)
        return src?.let { nodeIndex[it] }
    }

    private fun stateOf(t: K6Validator.Trace): State = when {
        t.skipped -> State.SKIPPED
        t.ok(compareRecorded) -> State.OK
        else -> State.KO
    }

    /** Sets the state of a line and marks its open ancestors when it is an error. */
    private fun setState(l: Line, s: State, changed: MutableList<Line>) {
        if (l.state != s) { l.state = s; changed += l }
        if (s == State.KO || s == State.INTERRUPTED) {
            var p = l.parent
            while (p != null) { if (!p.koInside) { p.koInside = true; changed += p }; p = p.parent }
        }
    }

    private fun closeLine(l: Line, at: Long, duration: Long?, st: String, msg: String?, changed: MutableList<Line>) {
        l.end = maxOf(at, l.start)
        l.durationMs = duration ?: (l.end - l.start)
        l.endStatus = st
        if (msg != null && l.message == null) l.message = msg
        setState(l, closedState(l, st), changed)
        changed += l
    }

    /** State of a closed line from its end status ([st]) and its children. */
    private fun closedState(l: Line, st: String): State {
        val children = l.children
        return when {
            l.trace != null && st != "ko" -> stateOf(l.trace!!)
            st == "ko" -> State.KO
            st == "skip" -> State.NOT_CONVERTED
            children.any { it.state == State.KO } -> State.KO
            st == "abort" || children.any { it.state == State.INTERRUPTED } -> State.INTERRUPTED
            children.isNotEmpty() && children.all { it.state == State.SKIPPED } -> State.SKIPPED
            (l.kind == Kind.REQUEST || l.kind == Kind.SAP) && l.trace == null -> State.INTERRUPTED // begun, never traced
            else -> State.OK
        }
    }

    /**
     * The option « comparer aux statuts enregistrés » changed after the run: the states of the requests and of their
     * containers are computed again (the window then repaints every line).
     */
    fun reevaluate(compareRecorded: Boolean) {
        if (compareRecorded == this.compareRecorded) return
        this.compareRecorded = compareRecorded
        val sink = mutableListOf<Line>()
        for (l in all) l.koInside = false
        // children have a larger index than their parent: compute them first
        for (l in all.asReversed()) {
            if (l.kind == Kind.PATH) continue
            when {
                !l.closed -> if (l.trace != null) l.state = stateOf(l.trace!!)
                l.closedAtFinish && l.trace == null -> {
                    val s = closedState(l, l.endStatus ?: "ok")
                    l.state = if (s == State.KO) s else if (l.stoppedByUser) State.STOPPED else State.INTERRUPTED
                }
                else -> l.state = closedState(l, l.endStatus ?: "ok")
            }
        }
        for (l in all) if (l.state == State.KO || l.state == State.INTERRUPTED) setState(l, l.state, sink)
        val path = all.firstOrNull { it.kind == Kind.PATH }
        if (path != null && path.closed) path.state = pathState(path)
    }

    private fun pathState(path: Line): State {
        val bad = all.any { it !== path && (it.state == State.KO || it.state == State.INTERRUPTED) }
        return when { bad -> State.KO; stopped -> State.STOPPED; failedRun -> State.INTERRUPTED; else -> State.OK }
    }

    /**
     * End of the run: the lines still open are closed (stopped by the user, or interrupted by the time limit, a k6
     * error or an exception), and the tree states of the elements not played can be asked with [notPlayed].
     */
    fun finish(stopped: Boolean, timedOut: Boolean, exitCode: Int): Delta {
        val changed = mutableListOf<Line>()
        this.stopped = stopped
        failedRun = timedOut || (exitCode != 0 && !stopped)
        val st = if (stopped) "stop" else "abort"
        while (open.isNotEmpty()) {
            val l = open.removeAt(open.size - 1)
            if (l.kind == Kind.PATH) {
                l.end = maxOf(lastAt, l.start)
                l.durationMs = l.end - l.start
                l.endStatus = if (stopped) "stop" else "ok"
                setState(l, pathState(l), changed)
                changed += l
                continue
            }
            if (!sawElementEvents) { closeLine(l, lastAt, null, "ok", null, changed); continue }
            l.closedAtFinish = true
            l.stoppedByUser = stopped
            closeLine(l, lastAt, null, st, if (stopped) "arrêté par l'utilisateur" else if (timedOut) "délai maximal atteint" else null, changed)
            // still open at the end: it did not finish (an error inside it stays red)
            if (l.state != State.KO && l.trace == null) l.state = if (stopped) State.STOPPED else State.INTERRUPTED
        }
        finished = true
        return Delta(emptyList(), changed.distinct())
    }

    // ------------------------------------------------------------------ states for the tree

    /** Lines of an element in one iteration (several in a loop). */
    fun linesOf(node: Int, iteration: Int): List<Line> = linesOf[key(node, iteration)] ?: emptyList()

    /** Aggregated state of an element in one iteration (KO > interrupted > running > OK > …), null if not played. */
    fun stateOf(node: Int, iteration: Int): State? {
        val ls = linesOf(node, iteration)
        if (ls.isEmpty()) return null
        val states = ls.map { if (it.state == State.RUNNING && it.koInside) State.KO else it.state }
        return listOf(State.KO, State.INTERRUPTED, State.RUNNING, State.OK, State.STOPPED, State.SKIPPED, State.NOT_CONVERTED)
            .firstOrNull { it in states }
    }

    /** Why an element of the tree was not played in [iteration] (call after [finish]); null if it was played. */
    fun notPlayed(node: Int, iteration: Int): NotPlayed? {
        if (linesOf(node, iteration).isNotEmpty()) return null
        // the script played does not match the tree, or an older script without element events: nothing can be told
        if (!mappingOk || !sawElementEvents) return NotPlayed.NEUTRAL
        // the iterations after a Stop Virtual User are not played, normally
        val stoppedAt = vuStoppedAt
        if (stoppedAt != null && iteration > stoppedAt) return NotPlayed.NEUTRAL
        var src = sourceOf(node) ?: return NotPlayed.NEUTRAL
        // an exception caught by a Try (its catch was played): the rest of its body is not played, as in NeoLoad
        // (the element in error is already red), whatever transactions are in between
        if (caughtByTry(src, iteration)) return NotPlayed.NEUTRAL
        // nearest ancestor played in this iteration
        while (true) {
            val parent = src.parent ?: break
            val pid = nodeIndex[parent] ?: break
            val pls = linesOf(pid, iteration)
            if (pls.isNotEmpty()) {
                val last = pls.last()
                // a GoToNext / Stop VU (closed "stop", like the containers it left) in a previous sibling: the rest is not played, normally
                val returned = last.children.any { it.endStatus == "stop" && !it.stoppedByUser }
                return when {
                    last.stoppedByUser || (stopped && last.state == State.STOPPED) -> NotPlayed.STOPPED
                    // interrupted (exception, time limit, k6 error), even under an If / a loop
                    last.endStatus == null || last.endStatus == "abort" || last.endStatus == "ko" || last.state == State.INTERRUPTED -> NotPlayed.INTERRUPTED
                    parent.kind in CONDITIONAL -> NotPlayed.NEUTRAL
                    last.endStatus == "stop" || returned -> NotPlayed.NEUTRAL
                    else -> NotPlayed.UNEXPECTED
                }
            }
            if (parent.kind in CONDITIONAL) {
                // the conditional ancestor itself was not played: same reason as for it
                return notPlayed(pid, iteration) ?: NotPlayed.NEUTRAL
            }
            src = parent
        }
        // the section itself (Init, Actions of this iteration, End) was not played: never normal, every section is
        // played in a run that goes to its end, except the Actions after a Stop Virtual User played in the Init
        if (stoppedAt != null && iteration >= stoppedAt) return NotPlayed.NEUTRAL
        return if (stopped) NotPlayed.STOPPED else NotPlayed.INTERRUPTED
    }

    /** An ancestor Try of [src] caught an exception (branch « catch ») in this iteration. */
    private fun caughtByTry(src: SourceNode, iteration: Int): Boolean {
        var p = src.parent
        while (p != null) {
            if (p.kind == "try") {
                val id = nodeIndex[p]
                if (id != null && linesOf(id, iteration).any { it.branch == "catch" }) return true
            }
            p = p.parent
        }
        return false
    }

    // ------------------------------------------------------------------ summary

    /** Counters for the « Détails » tab and the verdict. [iterationsShown] = iterations of the Actions in the tree. */
    fun summary(iterationsShown: Int = iterations): Summary {
        // expected: request nodes of Init and End once, of the Actions once per iteration
        var expected = 0
        var expectedSap = 0
        var pages = 0
        for ((sid, top) in sections) {
            val times = if (sid == ValidationTrace.NODE_ACTIONS) iterationsShown.coerceAtLeast(1) else 1
            fun count(n: SourceNode) {
                if (n.kind == "request") expected += times
                if (n.kind == "sap") expectedSap += times
                if (n.kind == "transaction" && isPage(n)) pages += times
                n.children.forEach(::count)
            }
            top.children.forEach(::count)
        }
        // once per element and iteration (the rounds of a loop are aggregated, KO if one round is), like the tree
        fun groups(kind: Kind) = all.filter { it.kind == kind && it.trace != null }.groupBy { it.node to it.iteration }.values
        val reqGroups = groups(Kind.REQUEST)
        val played = reqGroups.count { g -> g.any { it.trace?.skipped == false } }
        val skipped = reqGroups.count { g -> g.all { it.trace?.skipped == true } }
        val ko = reqGroups.count { g -> g.any { it.state == State.KO } }
        val ok = reqGroups.count { g -> g.any { it.trace?.skipped == false } && g.none { it.state == State.KO || it.state == State.INTERRUPTED } }
        val sapGroups = groups(Kind.SAP)
        val js = all.filter { it.kind == Kind.JS }
        val otherKo = all.count { it.kind in setOf(Kind.OTHER, Kind.DELAY) && it.state == State.KO } +
            // request / SAP action begun but never traced (exception, interruption)
            all.count { (it.kind == Kind.REQUEST || it.kind == Kind.SAP) && it.trace == null && (it.state == State.KO || it.state == State.INTERRUPTED) } +
            // exception thrown by the code of a container itself (condition of an If / a While…)
            all.count { it.kind in setOf(Kind.CONTAINER, Kind.PAGE, Kind.LOOP, Kind.CONDITION, Kind.SECTION) && it.endStatus == "ko" }
        var neutral = 0
        var error = 0
        var stoppedCount = 0
        if (finished) forEachTreeElement(iterationsShown) { id, it ->
            when (notPlayed(id, it)) {
                NotPlayed.NEUTRAL -> neutral++
                NotPlayed.INTERRUPTED, NotPlayed.UNEXPECTED -> error++
                NotPlayed.STOPPED -> stoppedCount++
                null -> {}
            }
        }
        val pagesPlayed = all.count { it.kind == Kind.PAGE }
        val lastEnd = all.maxOfOrNull { maxOf(it.end, it.trace?.at ?: 0L) } ?: 0L
        return Summary(
            expectedRequests = expected, playedRequests = played, okRequests = ok, koRequests = ko, skippedRequests = skipped,
            expectedSap = expectedSap, sapActions = sapGroups.size, sapKo = sapGroups.count { g -> g.any { it.state == State.KO } },
            jsSteps = js.size, jsKo = js.count { it.state == State.KO },
            otherKo = otherKo, notPlayedNeutral = neutral, notPlayedError = error, notPlayedStopped = stoppedCount,
            pages = pages, pagesPlayed = pagesPlayed, bytes = traces.sumOf { if (it.skipped) 0L else it.responseSize },
            firstStart = firstStart, lastEnd = maxOf(lastEnd, lastAt), waitNotPlayedMs = iterationWait.values.sum(),
            iterationsStarted = iterationsSeen.size, failedAssertions = traces.sumOf { t -> t.assertions.count { !it.ok } },
            exceptions = exceptions.toList(), aborts = iterationAbort.entries.sortedBy { it.key }.map { (k, v) -> "itération ${k + 1} : $v" },
        )
    }

    /** Leaf elements of the tree (requests, SAP, JS, delays, other actions) with the iteration of each copy. */
    private fun forEachTreeElement(iterationsShown: Int, f: (Int, Int) -> Unit) {
        for ((sid, top) in sections) {
            val its = when (sid) {
                ValidationTrace.NODE_INIT -> listOf(0)
                ValidationTrace.NODE_END -> listOf(-1)
                else -> (0 until iterationsShown.coerceAtLeast(1)).toList()
            }
            fun walk(n: SourceNode) {
                if (n.children.isEmpty() && n.kind !in CONTAINERS) nodeIndex[n]?.let { id -> its.forEach { f(id, it) } }
                n.children.forEach(::walk)
            }
            top.children.forEach(::walk)
        }
    }

    companion object {
        /** Containers whose children may legitimately not be played. */
        private val CONDITIONAL = setOf("if", "switch", "while", "loop", "try")
        private val CONTAINERS = setOf("transaction", "if", "switch", "while", "loop", "try")

        /** A NeoLoad page becomes a transaction made of requests (and delays): shown as a page, like NeoLoad. */
        @JvmStatic
        fun isPage(n: SourceNode): Boolean = n.kind == "transaction" && n.children.any { it.kind == "request" } &&
            n.children.all { it.kind == "request" || it.kind == "delay" || it.kind == "thinktime" }
    }
}

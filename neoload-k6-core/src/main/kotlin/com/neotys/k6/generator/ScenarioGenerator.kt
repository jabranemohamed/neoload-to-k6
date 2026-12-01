package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates K6 options (scenarios, thresholds) from NeoLoad scenario definitions
 * (NeoLoad Runtime view: scenarios, populations, duration policy, load variation policy).
 *
 * Each NeoLoad population becomes an isolated K6 scenario with its own executor,
 * using the `exec` property to route to the exported function of the population.
 */
object ScenarioGenerator {

    /** Context of one generation: optional source-map markers and collected warnings. */
    class Context(val sourceMap: Boolean = false) {
        val warnings = mutableListOf<String>()
    }

    /**
     * Generates a standalone, runnable scenario file (scenarios/ directory output):
     * imports of the User Path scripts linked to the populations, `export const options`
     * and one exported function per population routing to its User Path(s).
     *
     * @param populations NeoLoad populations (User Path split) — needed for the exec functions
     * @param scriptFiles User Path name → script file name (scripts/<file>.js); defaults to the
     *                    file name derived from the User Path name
     */
    fun generateScenarioFile(
        scenario: Scenario,
        slaProfiles: List<SlaProfile>,
        populations: List<Population> = emptyList(),
        scriptFiles: Map<String, String> = emptyMap(),
        context: Context = Context(),
    ): String {
        val builder = K6ScriptBuilder()
        mark(builder, context, "scenario", scenario.name, "${scenario.populations.size} population(s)")
        builder.line("// K6 scenario: ${scenario.name}")
        scenario.description?.takeIf { it.isNotBlank() }?.let { builder.line("// ${it.trim().lines().first()}") }
        builder.line("// Generated from the NeoLoad Runtime configuration (scenario.xml)")
        builder.line("// Run: k6 run scenarios/${SanitizeName.toFileName(scenario.name)}.js")

        // Imports: one per User Path used by the populations of the scenario
        val popByName = populations.associateBy { it.name }
        val userPathNames = scenario.populations
            .flatMap { popByName[it.name]?.userPaths?.map { up -> up.name } ?: emptyList() }
            .distinct()
        val importNames = mutableMapOf<String, String>()
        if (userPathNames.isNotEmpty()) {
            builder.emptyLine()
            mark(builder, context, "imports", "Scripts des parcours", userPathNames.joinToString(", "))
            builder.comment("User Path scripts (scripts/ directory): their default function is the User Path 'Actions' container")
            for ((index, name) in userPathNames.withIndex()) {
                val ident = "path_" + SanitizeName.toJsIdentifier(name).let { if (importNames.containsValue("path_$it")) "${it}_$index" else it }
                importNames[name] = ident
                val file = scriptFiles[name] ?: "${SanitizeName.toFileName(name)}.js"
                builder.line("import * as $ident from '../scripts/$file';")
            }
            endMark(builder, context)
        }
        // Populations with several User Paths pick one per virtual user (exec.vu.idInTest)
        val multiPath = scenario.populations.any { (popByName[it.name]?.userPaths?.size ?: 0) > 1 }
        if (multiPath) builder.line("import exec from 'k6/execution';")

        generate(scenario, slaProfiles, builder, context)

        // One exported function per population → its User Path(s)
        if (scenario.populations.isNotEmpty()) {
            builder.emptyLine()
            mark(builder, context, "exec-functions", "Fonctions des populations", "exec de chaque scénario k6")
            builder.comment("Each k6 scenario above calls the function of its population (exec)")
            for (pop in scenario.populations) {
                val fn = SanitizeName.toJsIdentifier(pop.name)
                val population = popByName[pop.name]
                val paths = population?.userPaths ?: emptyList()
                val detail = if (paths.isEmpty()) "aucun parcours" else paths.joinToString(", ") { "${it.name} ${fmtPct(it.distribution)}%" }
                mark(builder, context, "exec", pop.name, detail)
                if (population == null) {
                    context.warnings.add("Population '${pop.name}' is not defined in the project (no User Path to run)")
                    builder.comment("WARNING: population '${pop.name}' not found in the project")
                    builder.block("export function $fn()") { line("// TODO: call the User Path function(s) of '${pop.name}'") }
                } else if (paths.size == 1) {
                    val ident = importNames[paths[0].name]!!
                    builder.comment("Population ${pop.name}: 100% ${paths[0].name}")
                    builder.block("export function $fn()") { line("$ident.default();") }
                } else {
                    // Like NeoLoad, a virtual user plays ONE User Path of the population for the whole test (its Init,
                    // session and End belong to that path): the path is chosen once per VU, by VU number
                    builder.comment("Population ${pop.name}: " + paths.joinToString(", ") { "${fmtPct(it.distribution)}% ${it.name}" } +
                        " (one User Path per virtual user, like NeoLoad)")
                    builder.line("const mix_$fn = [" + paths.joinToString(", ") { "[${fmtPct(it.distribution)}, ${importNames[it.name]!!}]" } + "];")
                    builder.line("let up_$fn = null;")
                    builder.block("export function $fn()") {
                        line("if (up_$fn === null) up_$fn = nlPathOfVu(mix_$fn, exec.vu.idInTest);")
                        line("return up_$fn.default();")
                    }
                }
                endMark(builder, context)
            }
            endMark(builder, context)

            if (multiPath) {
                builder.emptyLine()
                builder.comment("User Path of a virtual user: VU n takes the path furthest below its percentage after n-1 VUs,")
                builder.comment("so the split matches the population at every load level (30 VU at 11/11/…/5 % → 4/3/…/2)")
                builder.openBlock("function nlPathOfVu(mix, vu)")
                builder.line("const assigned = mix.map(() => 0);")
                builder.line("let choice = 0;")
                builder.openBlock("for (let n = 1; n <= vu; n++)")
                builder.line("let best = -Infinity;")
                builder.line("mix.forEach((m, i) => { const gap = (m[0] * n) / 100 - assigned[i]; if (gap > best) { best = gap; choice = i; } });")
                builder.line("assigned[choice]++;")
                builder.closeBlock()
                builder.line("return mix[choice][1];")
                builder.closeBlock()
            }

            // Init runs per VU inside each User Path's default function; End per VU after its last iteration
            // when k6 knows it (fixed iterations), otherwise once in teardown()
            if (importNames.isNotEmpty()) {
                builder.emptyLine()
                mark(builder, context, "lifecycle", "teardown()", "End des parcours")
                builder.comment("Init containers run in each User Path's default function, once per VU (like NeoLoad)")
                builder.comment("End containers: played by each VU after its last iteration when the population plays a fixed number")
                builder.comment("of iterations; otherwise (duration-based test) once here by k6 at the end of the test")
                builder.block("export function teardown()") {
                    for ((_, ident) in importNames) line("if ($ident.teardown) $ident.teardown();")
                }
                endMark(builder, context)
            }
        }
        endMark(builder, context)
        builder.emptyLine()
        return builder.build()
    }

    /**
     * Generates the export const options block.
     */
    fun generate(
        scenario: Scenario?,
        slaProfiles: List<SlaProfile>,
        builder: K6ScriptBuilder,
        context: Context = Context(),
    ) {
        builder.emptyLine()
        mark(builder, context, "options", "options k6", scenario?.name)
        builder.openBlock("export const options =")
        // NeoLoad keeps the session of a virtual user (Init login included) between iterations; k6 empties the
        // cookie jar after each iteration by default. "Reset user session" paths clear the jar themselves.
        builder.line("noCookiesReset: true, // cookies kept between iterations, like NeoLoad")

        if (scenario != null && scenario.populations.isNotEmpty()) {
            generateScenarios(scenario, builder, context)
        } else {
            // Default minimal options
            builder.line("vus: 1,")
            builder.line("iterations: 1,")
        }

        // Thresholds from SLA profiles
        if (slaProfiles.isNotEmpty()) {
            mark(builder, context, "thresholds", "SLA → thresholds", slaProfiles.joinToString(", ") { it.name })
            generateThresholds(slaProfiles, builder)
            endMark(builder, context)
        }

        builder.closeBlock(";")
        endMark(builder, context)
    }

    private fun generateScenarios(scenario: Scenario, builder: K6ScriptBuilder, context: Context) {
        builder.openBlock("scenarios:")
        for (pop in scenario.populations) {
            val scenarioName = SanitizeName.toJsIdentifier(pop.name)
            mark(builder, context, "population", pop.name, summarize(pop))
            builder.comment("Population ${pop.name}")
            builder.openBlock("$scenarioName:")
            builder.line("exec: '$scenarioName',")

            when (val policy = pop.loadPolicy) {
                is ConstantLoad -> {
                    mark(builder, context, "load-policy", "Charge constante", "${policy.users} utilisateur(s)")
                    when (val dp = pop.durationPolicy) {
                        is ByIterations -> {
                            builder.line("executor: 'per-vu-iterations', // constant load, duration policy \"by iteration\"")
                            builder.line("vus: ${policy.users},")
                            endMark(builder, context)
                            mark(builder, context, "duration-policy", "Durée : par itération", "${dp.iterations} itération(s) par VU")
                            builder.line("iterations: ${dp.iterations},")
                            builder.line("maxDuration: '1h', // safety net")
                            endMark(builder, context)
                        }
                        is ByTime -> {
                            builder.line("executor: 'constant-vus',")
                            builder.line("vus: ${policy.users},")
                            endMark(builder, context)
                            mark(builder, context, "duration-policy", "Durée : par temps", dp.duration)
                            builder.line("duration: '${dp.duration}',")
                            endMark(builder, context)
                        }
                        NoLimit -> {
                            builder.line("executor: 'constant-vus',")
                            builder.line("vus: ${policy.users},")
                            endMark(builder, context)
                            mark(builder, context, "duration-policy", "Durée : sans limite", "arrêt manuel dans NeoLoad → 1h par défaut")
                            builder.line("duration: __ENV.DURATION || '1h', // NeoLoad: no limit (stop manually) — override with --env DURATION=…")
                            endMark(builder, context)
                            context.warnings.add("Population '${pop.name}': duration policy \"No limit\" has no k6 equivalent — 1h by default (DURATION env var)")
                        }
                    }
                }
                is RampupLoad -> {
                    mark(builder, context, "load-policy", "Montée en charge", "${policy.minUsers} → ${policy.maxUsers} VU, +${policy.incrementUsers} toutes les ${policy.incrementEvery}")
                    builder.line("executor: 'ramping-vus',")
                    builder.line("startVUs: ${policy.minUsers},")
                    builder.line("stages: [")
                    val rampDuration = calculateRampDuration(policy)
                    builder.line("  { duration: '$rampDuration', target: ${policy.maxUsers} }, // +${policy.incrementUsers} VU every ${policy.incrementEvery}")
                    val hold = holdDuration(pop, rampDuration)
                    if (hold != null) builder.line("  { duration: '$hold', target: ${policy.maxUsers} }, // hold until the end of the duration policy")
                    builder.line("],")
                    endMark(builder, context)
                    durationNote(pop, builder, context)
                }
                is PeaksLoad -> {
                    mark(builder, context, "load-policy", "Pics de charge", "${policy.minimum.users} VU pendant ${policy.minimum.duration}, ${policy.maximum.users} VU pendant ${policy.maximum.duration}")
                    builder.line("executor: 'ramping-vus',")
                    val startMin = policy.start == PeakStart.MINIMUM
                    val startUsers = if (startMin) policy.minimum.users else policy.maximum.users
                    builder.line("startVUs: $startUsers,")
                    builder.line("stages: [")
                    val cycles = peakCycles(pop, policy)
                    repeat(cycles) {
                        if (startMin) {
                            builder.line("  { duration: '${policy.minimum.duration}', target: ${policy.minimum.users} },")
                            builder.line("  { duration: '${policy.maximum.duration}', target: ${policy.maximum.users} },")
                        } else {
                            builder.line("  { duration: '${policy.maximum.duration}', target: ${policy.maximum.users} },")
                            builder.line("  { duration: '${policy.minimum.duration}', target: ${policy.minimum.users} },")
                        }
                    }
                    builder.line("],")
                    endMark(builder, context)
                    durationNote(pop, builder, context)
                }
                is CustomLoad -> {
                    mark(builder, context, "load-policy", "Charge personnalisée", "${policy.nodes.size} points, max ${policy.maxUsers} VU")
                    generateCustomLoad(policy, pop, builder)
                    endMark(builder, context)
                    durationNote(pop, builder, context)
                }
            }

            pop.startDelay?.let {
                mark(builder, context, "start-stop", "Démarrage différé", it)
                builder.line("startTime: '$it', // start delay")
                endMark(builder, context)
            }
            pop.stopDelay?.let {
                mark(builder, context, "start-stop", "Délai d'arrêt", it)
                builder.line("gracefulStop: '$it', // stop delay")
                endMark(builder, context)
            }

            builder.closeBlock(",")
            endMark(builder, context)
        }
        builder.closeBlock(",")
    }

    private fun durationNote(pop: PopulationPolicy, builder: K6ScriptBuilder, context: Context) {
        when (val dp = pop.durationPolicy) {
            is ByIterations -> {
                mark(builder, context, "duration-policy", "Durée : par itération", "${dp.iterations} itération(s) — approximée par les stages")
                builder.comment("NeoLoad duration policy: ${dp.iterations} iteration(s) per VU — ramping-vus is time based, stages above approximate it")
                endMark(builder, context)
                context.warnings.add("Population '${pop.name}': duration policy \"by iteration\" with a ramp-up/peaks/custom load — k6 stages are time based")
            }
            is ByTime -> {
                mark(builder, context, "duration-policy", "Durée : par temps", dp.duration)
                builder.comment("NeoLoad duration policy: by time, ${dp.duration} (stages above cover it)")
                endMark(builder, context)
            }
            NoLimit -> {
                mark(builder, context, "duration-policy", "Durée : sans limite", "arrêt manuel dans NeoLoad")
                builder.comment("NeoLoad duration policy: no limit (stop manually) — add a final stage to hold the load")
                endMark(builder, context)
            }
        }
    }

    /** Human summary of a population policy for the source map (tree detail). */
    fun summarize(pop: PopulationPolicy): String {
        val load = when (val p = pop.loadPolicy) {
            is ConstantLoad -> "constant ${p.users} VU"
            is RampupLoad -> "ramp-up ${p.minUsers}→${p.maxUsers} VU"
            is PeaksLoad -> "peaks ${p.minimum.users}/${p.maximum.users} VU"
            is CustomLoad -> "custom max ${p.maxUsers} VU"
        }
        val duration = when (val d = pop.durationPolicy) {
            is ByIterations -> "${d.iterations} itération(s)"
            is ByTime -> d.duration
            NoLimit -> "sans limite"
        }
        return "$load · $duration"
    }

    private fun fmtPct(d: Double): String = if (d == Math.floor(d)) d.toInt().toString() else d.toString()

    /** Seconds of a k6 duration string ("1h5m30s"), or null if unknown. */
    fun durationSeconds(d: String): Long? {
        val m = Regex("^(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?$").matchEntire(d.trim()) ?: return null
        if (m.groupValues.drop(1).all { it.isEmpty() }) return null
        return (m.groupValues[1].toLongOrNull() ?: 0) * 3600 + (m.groupValues[2].toLongOrNull() ?: 0) * 60 + (m.groupValues[3].toLongOrNull() ?: 0)
    }

    /** Time left after the ramp to reach the "by time" duration policy, as a stage to hold the load. */
    private fun holdDuration(pop: PopulationPolicy, rampDuration: String): String? {
        val total = (pop.durationPolicy as? ByTime)?.let { durationSeconds(it.duration) } ?: return null
        val ramp = durationSeconds(rampDuration) ?: return null
        val left = total - ramp
        return if (left > 0) formatDuration(left.toInt()) else null
    }

    /** Number of min/max cycles that fit in a "by time" duration policy (at least 1). */
    private fun peakCycles(pop: PopulationPolicy, policy: PeaksLoad): Int {
        val total = (pop.durationPolicy as? ByTime)?.let { durationSeconds(it.duration) } ?: return 1
        val cycle = (durationSeconds(policy.minimum.duration) ?: 0) + (durationSeconds(policy.maximum.duration) ?: 0)
        if (cycle <= 0) return 1
        return (total / cycle).toInt().coerceIn(1, 50)
    }

    /**
     * Generates K6 ramping-vus stages from NeoLoad custom load nodes.
     *
     * NeoLoad custom nodes define (time, users) points. We convert them to
     * K6 stages where each stage is a transition between two consecutive nodes:
     *   { duration: '<deltaTime>', target: <users> }
     */
    private fun generateCustomLoad(policy: CustomLoad, pop: PopulationPolicy, builder: K6ScriptBuilder) {
        builder.line("executor: 'ramping-vus',")

        val nodes = policy.nodes
        if (nodes.isEmpty()) {
            builder.line("startVUs: 0,")
            builder.line("stages: [],")
            return
        }

        // A first node at t=0 gives the initial VU count
        val first = nodes.first()
        builder.line("startVUs: ${if (first.timeSeconds == 0) first.users else 0},")
        builder.line("stages: [")

        var previousTime = 0
        for (node in nodes) {
            val deltaSeconds = node.timeSeconds - previousTime
            if (deltaSeconds > 0) {
                val durationStr = formatDuration(deltaSeconds)
                builder.line("  { duration: '$durationStr', target: ${node.users} }, // t=${formatDuration(node.timeSeconds)}")
            }
            previousTime = node.timeSeconds
        }
        // NeoLoad keeps the last load until the end of the test (duration policy or length of the custom policy)
        val end = (pop.durationPolicy as? ByTime)?.let { durationSeconds(it.duration)?.toInt() } ?: policy.totalLengthSeconds
        if (end > previousTime) {
            builder.line("  { duration: '${formatDuration(end - previousTime)}', target: ${nodes.last().users} }, // t=${formatDuration(end)}: last load held until the end, like NeoLoad")
        }

        builder.line("],")
    }

    /**
     * Formats a duration in seconds to a human-readable K6 duration string.
     */
    private fun formatDuration(seconds: Int): String {
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return when {
            hours > 0 && minutes > 0 && secs > 0 -> "${hours}h${minutes}m${secs}s"
            hours > 0 && minutes > 0 -> "${hours}h${minutes}m"
            hours > 0 && secs > 0 -> "${hours}h${secs}s"
            hours > 0 -> "${hours}h"
            minutes > 0 && secs > 0 -> "${minutes}m${secs}s"
            minutes > 0 -> "${minutes}m"
            else -> "${secs}s"
        }
    }

    private fun generateThresholds(slaProfiles: List<SlaProfile>, builder: K6ScriptBuilder) {
        builder.openBlock("thresholds:")
        for (sla in slaProfiles) {
            for (threshold in sla.thresholds) {
                val k6Metric = mapMetric(threshold.metric)
                val k6Condition = mapCondition(threshold.condition)
                if (k6Metric != null && k6Condition != null) {
                    builder.line("'$k6Metric': ['$k6Condition'],")
                }
            }
        }
        builder.closeBlock(",")
    }

    /**
     * Maps NeoLoad SLA metrics to K6 threshold metrics.
     */
    private fun mapMetric(metric: String): String? = when (metric.lowercase()) {
        "avg_resp_time", "average_response_time" -> "http_req_duration"
        "avg_ttfb", "average_ttfb" -> "http_req_waiting"
        "error_rate", "errors" -> "http_req_failed"
        "throughput" -> "http_reqs"
        "percentile_90", "p90" -> "http_req_duration"
        "percentile_95", "p95" -> "http_req_duration"
        "percentile_99", "p99" -> "http_req_duration"
        else -> null
    }

    /**
     * Maps NeoLoad SLA conditions to K6 threshold expressions.
     */
    private fun mapCondition(condition: String): String? {
        // NeoLoad conditions like "< 500ms", "> 100/s", "< 1%"
        val numMatch = Regex("([<>=!]+)\\s*([0-9.]+)\\s*(ms|s|%|/s)?").find(condition) ?: return null
        val op = numMatch.groupValues[1]
        val value = numMatch.groupValues[2]
        val unit = numMatch.groupValues[3]

        return when (unit) {
            "ms" -> "${op.replace("=", "")}$value"
            "s" -> "${op.replace("=", "")}${value.toDouble() * 1000}"
            "%" -> "rate${op}${value.toDouble() / 100}"
            else -> "${op.replace("=", "")}$value"
        }
    }

    private fun calculateRampDuration(policy: RampupLoad): String {
        val steps = ((policy.maxUsers - policy.minUsers) / policy.incrementUsers.coerceAtLeast(1))
        val perStepMs = ThinkTimeGenerator.parseDuration(policy.incrementEvery) * 1000
        val totalMs = steps * perStepMs
        return formatDuration((totalMs / 1000).toInt().coerceAtLeast(1))
    }

    private fun mark(builder: K6ScriptBuilder, context: Context, kind: String, name: String, detail: String? = null) {
        if (context.sourceMap) builder.line(SourceMapMarkers.begin(kind, name, detail))
    }

    private fun endMark(builder: K6ScriptBuilder, context: Context) {
        if (context.sourceMap) builder.line(SourceMapMarkers.end())
    }

    private fun escapeJs(s: String): String = s.replace("\\", "\\\\").replace("'", "\\'")
}

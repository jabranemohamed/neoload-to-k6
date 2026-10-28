package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates K6 options (scenarios, thresholds) from NeoLoad scenario definitions.
 *
 * Each NeoLoad population becomes an isolated K6 scenario with its own executor,
 * using the `exec` property to route to the correct exported function.
 */
object ScenarioGenerator {

    /**
     * Generates a standalone scenario file content as a JS module.
     * This is used for the scenarios/ directory output.
     *
     * The file exports an `options` object that can be imported from a K6 script:
     *   import { options } from '../scenarios/my-scenario.js';
     */
    fun generateScenarioFile(
        scenario: Scenario,
        slaProfiles: List<SlaProfile>,
    ): String {
        val builder = K6ScriptBuilder()
        builder.line("// K6 scenario: ${scenario.name}")
        builder.line("// Generated from NeoLoad scenario configuration")
        builder.emptyLine()
        generate(scenario, slaProfiles, builder)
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
    ) {
        builder.emptyLine()
        builder.openBlock("export const options =")

        if (scenario != null && scenario.populations.isNotEmpty()) {
            generateScenarios(scenario, builder)
        } else {
            // Default minimal options
            builder.line("vus: 1,")
            builder.line("iterations: 1,")
        }

        // Thresholds from SLA profiles
        if (slaProfiles.isNotEmpty()) {
            generateThresholds(slaProfiles, builder)
        }

        builder.closeBlock(";")
    }

    private fun generateScenarios(scenario: Scenario, builder: K6ScriptBuilder) {
        builder.openBlock("scenarios:")
        for (pop in scenario.populations) {
            val scenarioName = SanitizeName.toJsIdentifier(pop.name)
            builder.openBlock("$scenarioName:")

            when (val policy = pop.loadPolicy) {
                is ConstantLoad -> {
                    builder.line("executor: 'constant-vus',")
                    builder.line("vus: ${policy.users},")
                    builder.line("duration: '${policy.duration}',")
                }
                is RampupLoad -> {
                    builder.line("executor: 'ramping-vus',")
                    builder.line("startVUs: ${policy.minUsers},")
                    builder.line("stages: [")
                    val rampDuration = policy.duration ?: calculateRampDuration(policy)
                    builder.line("  { duration: '$rampDuration', target: ${policy.maxUsers} },")
                    builder.line("],")
                }
                is PeaksLoad -> {
                    builder.line("executor: 'ramping-vus',")
                    val startUsers = if (policy.start == PeakStart.MINIMUM) policy.minimum.users else policy.maximum.users
                    builder.line("startVUs: $startUsers,")
                    builder.line("stages: [")
                    builder.line("  { duration: '${policy.minimum.duration}', target: ${policy.minimum.users} },")
                    builder.line("  { duration: '${policy.maximum.duration}', target: ${policy.maximum.users} },")
                    builder.line("],")
                }
                is CustomLoad -> {
                    generateCustomLoad(policy, builder)
                }
            }

            builder.closeBlock(",")
        }
        builder.closeBlock(",")
    }

    /**
     * Generates K6 ramping-vus stages from NeoLoad custom load nodes.
     *
     * NeoLoad custom nodes define (time, users) points. We convert them to
     * K6 stages where each stage is a transition between two consecutive nodes:
     *   { duration: '<deltaTime>', target: <users> }
     */
    private fun generateCustomLoad(policy: CustomLoad, builder: K6ScriptBuilder) {
        builder.line("executor: 'ramping-vus',")

        val nodes = policy.nodes
        if (nodes.isEmpty()) {
            builder.line("startVUs: 0,")
            builder.line("stages: [],")
            return
        }

        builder.line("startVUs: 0,")
        builder.line("stages: [")

        var previousTime = 0
        for (node in nodes) {
            val deltaSeconds = node.timeSeconds - previousTime
            if (deltaSeconds > 0) {
                val durationStr = formatDuration(deltaSeconds)
                builder.line("  { duration: '$durationStr', target: ${node.users} },")
            }
            previousTime = node.timeSeconds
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
        return when {
            totalMs >= 60000 -> "${(totalMs / 60000).toInt()}m"
            else -> "${(totalMs / 1000).toInt()}s"
        }
    }
}

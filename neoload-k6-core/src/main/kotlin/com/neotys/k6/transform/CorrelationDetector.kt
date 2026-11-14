package com.neotys.k6.transform

import com.neotys.k6.model.*

/**
 * Detects correlations between requests: where one request extracts a value
 * that is used by subsequent requests. This information is used to:
 * 1. Add comments documenting the correlation chain
 * 2. Ensure proper variable scoping in K6
 * 3. Generate the conversion report
 */
class CorrelationDetector {

    data class Correlation(
        val extractorName: String,
        val extractedFrom: String, // request name/URL
        val usedIn: List<String>,  // request names/URLs where it's consumed
        val extractionType: String, // jsonpath, regexp, xpath, etc.
    )

    /**
     * Analyzes a User Path and returns all detected correlations.
     */
    fun detect(userPath: UserPath): List<Correlation> {
        val extractors = mutableMapOf<String, ExtractorInfo>()
        val consumers = mutableMapOf<String, MutableList<String>>()

        // Pass 1: collect all extractors
        collectExtractors(userPath.actions.steps, extractors)
        userPath.init?.let { collectExtractors(it.steps, extractors) }
        userPath.end?.let { collectExtractors(it.steps, extractors) }

        // Pass 2: find consumers of extracted variables
        collectConsumers(userPath.actions.steps, extractors.keys, consumers)
        userPath.init?.let { collectConsumers(it.steps, extractors.keys, consumers) }
        userPath.end?.let { collectConsumers(it.steps, extractors.keys, consumers) }

        // Build correlations
        return extractors.mapNotNull { (name, info) ->
            val usedIn = consumers[name] ?: return@mapNotNull null
            if (usedIn.isEmpty()) return@mapNotNull null
            Correlation(
                extractorName = name,
                extractedFrom = info.requestName,
                usedIn = usedIn,
                extractionType = info.strategy,
            )
        }
    }

    private data class ExtractorInfo(
        val requestName: String,
        val strategy: String,
    )

    private fun collectExtractors(steps: List<Step>, extractors: MutableMap<String, ExtractorInfo>) {
        for (step in steps) {
            when (step) {
                is RequestStep -> {
                    val reqName = step.request.name ?: step.request.url
                    for (ext in step.request.extractors) {
                        extractors[ext.name] = ExtractorInfo(reqName, ext.strategy.name)
                    }
                }
                is TransactionStep -> collectExtractors(step.transaction.steps, extractors)
                is LoopStep -> collectExtractors(step.loop.steps, extractors)
                is WhileStep -> collectExtractors(step.whileLoop.steps, extractors)
                is IfStep -> {
                    collectExtractors(step.ifThenElse.then.steps, extractors)
                    step.ifThenElse.elseContainer?.let { collectExtractors(it.steps, extractors) }
                }
                is SwitchStep -> {
                    step.switch.cases.forEach { collectExtractors(it.steps, extractors) }
                    step.switch.defaultCase?.let { collectExtractors(it.steps, extractors) }
                }
                is TryStep -> { collectExtractors(step.steps, extractors); collectExtractors(step.catchSteps, extractors) }
                else -> {}
            }
        }
    }

    private fun collectConsumers(
        steps: List<Step>,
        extractorNames: Set<String>,
        consumers: MutableMap<String, MutableList<String>>,
    ) {
        val varPattern = Regex("\\$\\{([^}]+)}")

        for (step in steps) {
            when (step) {
                is RequestStep -> {
                    val reqName = step.request.name ?: step.request.url
                    val allText = buildString {
                        append(step.request.url)
                        step.request.headers.forEach {
                            append(it.name).append(it.value ?: "")
                        }
                        append(step.request.body ?: "")
                    }
                    varPattern.findAll(allText).forEach { match ->
                        val varName = match.groupValues[1].split(".").first()
                        if (varName in extractorNames) {
                            consumers.getOrPut(varName) { mutableListOf() }.add(reqName)
                        }
                    }
                }
                is TransactionStep -> collectConsumers(step.transaction.steps, extractorNames, consumers)
                is LoopStep -> collectConsumers(step.loop.steps, extractorNames, consumers)
                is WhileStep -> collectConsumers(step.whileLoop.steps, extractorNames, consumers)
                is IfStep -> {
                    collectConsumers(step.ifThenElse.then.steps, extractorNames, consumers)
                    step.ifThenElse.elseContainer?.let { collectConsumers(it.steps, extractorNames, consumers) }
                }
                is SwitchStep -> {
                    step.switch.cases.forEach { collectConsumers(it.steps, extractorNames, consumers) }
                    step.switch.defaultCase?.let { collectConsumers(it.steps, extractorNames, consumers) }
                }
                is TryStep -> { collectConsumers(step.steps, extractorNames, consumers); collectConsumers(step.catchSteps, extractorNames, consumers) }
                else -> {}
            }
        }
    }
}

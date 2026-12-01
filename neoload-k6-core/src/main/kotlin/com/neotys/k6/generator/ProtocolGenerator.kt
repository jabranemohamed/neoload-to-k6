package com.neotys.k6.generator

import com.neotys.k6.model.Step

/**
 * Extension point for protocol-specific generators.
 * Implement this interface and register via ServiceLoader to add support
 * for additional protocols (WebSocket, gRPC, Browser, etc.).
 */
interface ProtocolGenerator {

    /**
     * Returns true if this generator can handle the given step.
     */
    fun canHandle(step: Step): Boolean

    /**
     * Generates K6 code for the given step.
     */
    fun generate(step: Step, builder: K6ScriptBuilder, context: GeneratorContext)

    /**
     * Returns the K6 imports required by this generator.
     */
    fun requiredImports(): Set<K6Import>
}

data class K6Import(val module: String, val name: String)

/**
 * Shared context passed to generators during code generation.
 */
data class GeneratorContext(
    val imports: ImportCollector,
    val variableInliner: com.neotys.k6.transform.VariableInliner,
    val serverResolver: com.neotys.k6.transform.ServerResolver,
    val warnings: MutableList<String> = mutableListOf(),
    /** Problems attached to NeoLoad elements (unresolved variables, extractors not converted...) */
    val issues: MutableList<ConversionIssue> = mutableListOf(),
    /** How many entries of VariableInliner.unresolved were already attributed to an element */
    var unresolvedReported: Int = 0,
    /** The User Path has NeoLoad redirect requests: every response is kept in __nlLast */
    val trackLastResponse: Boolean = false,
    /** Add the recorded HTTP status as a request tag (nl_recorded) — used by the k6 validation */
    val validationTags: Boolean = false,
    /** Validation mode: requests whose URL ends with one of these extensions (".css"…) are not played. */
    val ignoreExtensions: Set<String> = emptySet(),
    /** Validation mode: index of the next HTTP request (same order as the source-map "request" nodes). */
    var traceIndex: Int = 0,
    /** Variable name → User Paths of the project that extract/define it (hint for unresolved references) */
    val definedElsewhere: Map<String, List<String>> = emptyMap(),
    val requestCounter: RequestCounter = RequestCounter(),
    /** Maps server UID → BASE_URL constant name (e.g., "h2-portailfournisseur.grdf.net" → "BASE_URL_H2_...") */
    val serverConstantMap: MutableMap<String, String> = mutableMapOf(),
    /** Headers that are common across most requests → extracted into COMMON_HEADERS */
    val commonHeaders: MutableMap<String, String> = mutableMapOf(),
    /** Maps "bootstrapServers|topic" → Kafka producer constant name (xk6-kafka v2) */
    val kafkaProducerMap: MutableMap<String, String> = mutableMapOf(),
    /** Maps "bootstrapServers|topic" → SchemaRegistry constant used by that producer */
    val kafkaRegistryMap: MutableMap<String, String> = mutableMapOf(),
    /** Maps NeoLoad SQL connection name → xk6-sql database handle (db_<name>) */
    val sqlConnectionMap: MutableMap<String, String> = mutableMapOf(),
    /** Unique-suffix counters for generated local variables (e.g. while-loop counters) */
    val nameCounters: MutableMap<String, Int> = mutableMapOf(),
    /** Emit source-map marker comments around every NeoLoad element (see SourceMapMarkers) */
    val sourceMap: Boolean = false,
    /** SAP connection string → constant (SAP_CONNECTION, SAP_CONNECTION_2…) */
    val sapConnections: MutableMap<String, String> = mutableMapOf(),
    /** `${File.password}` column used for SAP password fields encrypted in NeoLoad (null: __ENV only) */
    val sapPasswordRef: String? = null,
    /**
     * uids of the requests whose response is followed by a NeoLoad redirect request that does not come right
     * after them: their response is kept in `__nlRef[uid]` (the other redirects use `__nlLast`).
     */
    val redirectSources: Set<String> = emptySet(),
    /**
     * Rank of the next step in `UserPath.allSteps()` order (pre-order of Init, Actions, End): the node id `n` of the
     * Check User Path K6 events. Counted in every mode, so it equals the pre-order rank of the source-map step nodes.
     */
    var nodeIndex: Int = 0,
    /** Node id of the step being generated (-1 outside any step), read by the generators of nested elements. */
    var currentNode: Int = -1,
    /**
     * Number of NeoLoad Try…Catch whose try steps are being generated: an error that k6 code swallows (JavaScript
     * step, SQL statement) is thrown again there, so that the catch steps are played like in NeoLoad.
     */
    var tryDepth: Int = 0,
    /**
     * NeoLoad « Reset user session » ([com.neotys.k6.model.UserSession.RESET_ON]): JavaScript expression of the cookie
     * jar of the current iteration, passed as `jar` to every request and WebSocket (k6 cannot empty the cookie jar of
     * the virtual user); null: the jar of the virtual user, kept from one iteration to the next.
     */
    val cookieJar: String? = null,
)

/**
 * Generates unique variable names for HTTP responses.
 */
class RequestCounter {
    private var count = 0
    fun next(): String {
        count++
        return "res$count"
    }

    fun reset() { count = 0 }
}

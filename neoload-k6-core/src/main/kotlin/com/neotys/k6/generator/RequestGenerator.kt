package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates K6 HTTP request code from NeoLoad Request model.
 * This is the most complex generator — handles URL resolution, headers,
 * body serialization, extractors, and assertions.
 */
object RequestGenerator {

    fun generate(
        request: Request,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
    ) {
        context.imports.needHttp()
        val traceId = if (context.validationTags) context.traceIndex++ else -1

        // Check User Path K6: static resources can be skipped (unless they extract a variable)
        if (context.validationTags && request.extractors.isEmpty() && extensionOf(request.url) in context.ignoreExtensions) {
            request.name?.let { builder.comment(it) }
            builder.line("nlTrace($traceId, null, ctx, [], true, ${request.recordedStatus ?: 0}); // static resource not played (Check User Path K6 option)")
            return
        }

        val hasExtractors = request.extractors.isNotEmpty()
        val hasAssertions = request.assertions.isNotEmpty()
        val needsResponse = hasExtractors || hasAssertions
        val responseVar = if (needsResponse) context.requestCounter.next() else null

        // Comment with request name
        request.name?.let { builder.comment(it) }

        // Resolve URL using BASE_URL constants where possible
        val urlExpr = resolveUrlWithConstants(request, context)

        // Split URL and query params for encoding
        val recordedUrlJsExpr = buildUrlExpression(urlExpr, context)
        // NeoLoad redirect request: the URL is the Location of the previous response (recorded URL as fallback)
        val urlJsExpr = if (request.followsRedirect && context.trackLastResponse) {
            builder.comment("NeoLoad redirect: follows the Location of the previous response")
            "nlRedirectUrl(__nlLast, $recordedUrlJsExpr)"
        } else recordedUrlJsExpr

        // Build params object
        val params = buildParams(request, context)

        // Build body
        val bodyExpr = buildBody(request, context)

        // Generate the HTTP call (the last response is kept when the path has NeoLoad redirects)
        val assign = when {
            responseVar != null && context.trackLastResponse -> "const $responseVar = __nlLast = "
            responseVar != null -> "const $responseVar = "
            context.trackLastResponse -> "__nlLast = "
            else -> ""
        }

        when (request.method) {
            HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS -> {
                val methodName = request.method.name.lowercase()
                if (params != null) {
                    builder.line("${assign}http.$methodName($urlJsExpr, $params);")
                } else {
                    builder.line("${assign}http.$methodName($urlJsExpr);")
                }
            }

            HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH -> {
                val methodName = request.method.name.lowercase()
                when {
                    bodyExpr != null && params != null ->
                        builder.line("${assign}http.$methodName($urlJsExpr, $bodyExpr, $params);")
                    bodyExpr != null ->
                        builder.line("${assign}http.$methodName($urlJsExpr, $bodyExpr);")
                    params != null ->
                        builder.line("${assign}http.$methodName($urlJsExpr, null, $params);")
                    else ->
                        builder.line("${assign}http.$methodName($urlJsExpr);")
                }
            }

            HttpMethod.DELETE, HttpMethod.TRACE -> {
                val method = request.method.name
                when {
                    bodyExpr != null && params != null ->
                        builder.line("${assign}http.request('$method', $urlJsExpr, $bodyExpr, $params);")
                    bodyExpr != null ->
                        builder.line("${assign}http.request('$method', $urlJsExpr, $bodyExpr);")
                    params != null ->
                        builder.line("${assign}http.request('$method', $urlJsExpr, null, $params);")
                    else ->
                        builder.line("${assign}http.request('$method', $urlJsExpr);")
                }
            }
        }

        // Generate extractors
        if (hasExtractors && responseVar != null) {
            ExtractorGenerator.generate(responseVar, request.extractors, builder, context, request.name ?: request.url)
        }

        // Generate assertions
        if (hasAssertions && responseVar != null) {
            AssertionGenerator.generate(responseVar, request.assertions, builder, context, request.name)
        }

        // Check User Path K6: trace the request, its response and the variables it extracted
        if (context.validationTags) {
            val vars = request.extractors.joinToString(", ") { ext ->
                "['${escapeJs(ext.name)}', '${SanitizeName.toJsIdentifier(ext.name)}', ${ext.defaultValue?.let { "'${escapeJs(it)}'" } ?: "null"}]"
            }
            builder.line("nlTrace($traceId, __nlLast, ctx, [$vars], false, ${request.recordedStatus ?: 0});")
        }
    }

    /** Lower-case extension of the last path segment of a URL (".css"), "" when there is none. */
    fun extensionOf(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val last = path.substringAfterLast('/')
        val dot = last.lastIndexOf('.')
        return if (dot < 0 || last.contains("\${")) "" else last.substring(dot).lowercase()
    }

    /**
     * Resolves a request URL using BASE_URL_* constants instead of hardcoded URLs.
     */
    private fun resolveUrlWithConstants(request: Request, context: GeneratorContext): com.neotys.k6.transform.ResolvedString {
        val serverUid = request.server
        val path = request.url

        // If server is known and has a constant, use it
        if (serverUid != null && context.serverConstantMap.containsKey(serverUid)) {
            val constName = context.serverConstantMap[serverUid]!!
            val cleanPath = if (path.startsWith("/")) path else "/$path"
            val resolvedPath = context.variableInliner.resolveString(cleanPath)
            // Return as template literal: `${BASE_URL}/path`
            return com.neotys.k6.transform.ResolvedString(
                "\${$constName}${resolvedPath.value}", hasVariables = true
            )
        }

        // If URL is absolute and matches a known server, replace with constant
        if (path.startsWith("http://") || path.startsWith("https://")) {
            for ((uid, constName) in context.serverConstantMap) {
                val server = context.serverResolver.getServer(request)
                    ?: context.serverResolver.run {
                        // Try matching by URL prefix
                        val baseUrl = com.neotys.k6.model.Server(uid, uid).toBaseUrl()
                        null
                    }
            }
        }

        // Fallback: resolve normally
        val resolvedUrl = context.serverResolver.resolveUrl(request)
        return context.variableInliner.resolveString(resolvedUrl)
    }

    /**
     * Builds the K6 params object (headers, timeout, redirects, tags).
     * Skips headers that are already in COMMON_HEADERS.
     */
    private fun buildParams(request: Request, context: GeneratorContext): String? {
        val parts = mutableListOf<String>()
        val hasCommonHeaders = context.commonHeaders.isNotEmpty()

        // Headers — only include those NOT in COMMON_HEADERS
        if (request.headers.isNotEmpty()) {
            val headerEntries = request.headers.mapNotNull { header ->
                val value = header.value ?: return@mapNotNull null
                // Recorded cookies are not replayed: k6's cookie jar manages them per VU, like NeoLoad.
                // A Cookie header built from NeoLoad variables is kept (explicit injection).
                if (header.name.equals("Cookie", ignoreCase = true) && !value.contains("\${")) return@mapNotNull null
                // Host and Content-Length come from the URL and the body (a redirect or a BASE_URL override
                // may target another host), as NeoLoad computes them at replay time.
                if ((header.name.equals("Host", ignoreCase = true) || header.name.equals("Content-Length", ignoreCase = true))
                    && !value.contains("\${")) return@mapNotNull null

                // Skip if this exact header is in COMMON_HEADERS
                val commonValue = context.commonHeaders[header.name]
                if (commonValue != null && value == commonValue) {
                    return@mapNotNull null // Already in COMMON_HEADERS
                }

                val resolved = context.variableInliner.resolveString(value)
                "'${header.name}': ${resolved.toJsLiteral()}"
            }

            if (hasCommonHeaders && headerEntries.isNotEmpty()) {
                parts.add("headers: Object.assign({}, COMMON_HEADERS, { ${headerEntries.joinToString(", ")} })")
            } else if (hasCommonHeaders && headerEntries.isEmpty()) {
                parts.add("headers: COMMON_HEADERS")
            } else if (headerEntries.isNotEmpty()) {
                parts.add("headers: { ${headerEntries.joinToString(", ")} }")
            }
        } else if (hasCommonHeaders) {
            parts.add("headers: COMMON_HEADERS")
        }

        // Server authentication
        val server = context.serverResolver.getServer(request)
        if (server?.basicAuthentication != null) {
            // Add Basic auth header if not already present
            val hasAuthHeader = request.headers.any { it.name.equals("Authorization", ignoreCase = true) }
            if (!hasAuthHeader) {
                val authHeader = context.serverResolver.getBasicAuthHeader(server)
                if (authHeader != null) {
                    val existingHeaders = parts.find { it.startsWith("headers:") }
                    if (existingHeaders != null) {
                        parts.remove(existingHeaders)
                        val newHeaders = existingHeaders.removeSuffix(" }") + ", 'Authorization': '$authHeader' }"
                        parts.add(newHeaders)
                    } else {
                        parts.add("headers: { 'Authorization': '$authHeader' }")
                    }
                }
            }
        }

        // Redirects
        if (!request.followRedirects) {
            parts.add("redirects: 0")
        }

        // Timeout
        request.timeout?.let {
            parts.add("timeout: '${it}ms'")
        }

        // Tags (use request name if available)
        val tags = mutableListOf<String>()
        request.name?.let { tags.add("name: '${escapeJs(it)}'") }
        if (context.validationTags) request.recordedStatus?.let { tags.add("nl_recorded: '$it'") }
        if (tags.isNotEmpty()) parts.add("tags: { ${tags.joinToString(", ")} }")

        return if (parts.isEmpty()) null
        else "{ ${parts.joinToString(", ")} }"
    }

    /**
     * Builds the request body expression.
     */
    private fun buildBody(request: Request, context: GeneratorContext): String? {
        val body = request.body ?: return null

        return when (request.bodyType) {
            BodyType.JSON -> {
                val resolved = context.variableInliner.resolveString(body)
                if (resolved.hasVariables) {
                    // Body has variables — use template literal
                    resolved.toJsLiteral()
                } else {
                    // Try to parse and re-stringify for proper formatting
                    try {
                        // If it's already valid JSON, wrap in JSON.stringify for readability
                        com.fasterxml.jackson.databind.ObjectMapper().readTree(body)
                        "JSON.stringify(${formatJsonBody(body)})"
                    } catch (e: Exception) {
                        "'${escapeJs(body)}'"
                    }
                }
            }

            BodyType.FORM_URLENCODED, BodyType.MULTIPART -> {
                val resolved = context.variableInliner.resolveString(body)
                resolved.toJsLiteral()
            }

            else -> {
                val resolved = context.variableInliner.resolveString(body)
                resolved.toJsLiteral()
            }
        }
    }

    /**
     * Formats a JSON body string as a JS object literal for readability.
     */
    private fun formatJsonBody(json: String): String {
        return try {
            val mapper = com.fasterxml.jackson.databind.ObjectMapper()
            val tree = mapper.readTree(json)
            mapper.writerWithDefaultPrettyPrinter().writeValueAsString(tree)
        } catch (e: Exception) {
            json
        }
    }

    /**
     * Builds the JS expression for the URL. If query params are present,
     * uses buildUrl() helper for proper encoding. Otherwise returns the URL as-is.
     */
    private fun buildUrlExpression(
        urlExpr: com.neotys.k6.transform.ResolvedString,
        context: GeneratorContext,
    ): String {
        val (basePath, queryParams) = splitUrlAndQueryParams(urlExpr.value)

        // No query params → return URL as-is (no buildUrl needed)
        if (queryParams.isEmpty()) {
            return urlExpr.toJsLiteral()
        }

        // Register the buildUrl import
        context.imports.needBuildUrl()

        // Build the base URL expression
        val baseExpr = if (urlExpr.hasVariables) {
            com.neotys.k6.transform.ResolvedString(basePath, hasVariables = basePath.contains("\${"))
        } else {
            com.neotys.k6.transform.ResolvedString(basePath, hasVariables = false)
        }

        // Build the params object entries
        val paramEntries = queryParams.map { (key, value) ->
            val resolvedValue = resolveParamValue(value)
            "'${escapeJs(key)}': $resolvedValue"
        }

        return "buildUrl(${baseExpr.toJsLiteral()}, { ${paramEntries.joinToString(", ")} })"
    }

    /**
     * Splits a URL into base path and query parameters.
     * Preserves ${variable} references in both parts.
     */
    private fun splitUrlAndQueryParams(url: String): Pair<String, List<Pair<String, String>>> {
        val questionMarkIndex = url.indexOf('?')
        if (questionMarkIndex < 0) return Pair(url, emptyList())

        val basePath = url.substring(0, questionMarkIndex)
        val queryString = url.substring(questionMarkIndex + 1)

        if (queryString.isBlank()) return Pair(basePath, emptyList())

        val params = queryString.split("&").mapNotNull { segment ->
            val eqIndex = segment.indexOf('=')
            if (eqIndex < 0) {
                // Bare key without value — keep as key with empty value
                Pair(segment, "")
            } else {
                Pair(segment.substring(0, eqIndex), segment.substring(eqIndex + 1))
            }
        }

        return Pair(basePath, params)
    }

    /**
     * Resolves a query parameter value to a JS expression.
     * - Pure variable ${varName} → varName (direct reference, no quotes)
     * - Static value → 'value' (quoted string)
     * - Mixed → template literal `static ${varName} more`
     */
    private fun resolveParamValue(value: String): String {
        val varPattern = Regex("\\$\\{([^}]+)}")

        // Check if the entire value is a single variable reference
        val fullMatch = varPattern.matchEntire(value)
        if (fullMatch != null) {
            return fullMatch.groupValues[1]
        }

        // Check if the value contains any variable references
        if (varPattern.containsMatchIn(value)) {
            // Mixed static + variable → use template literal
            return "`$value`"
        }

        // Pure static value → quoted string
        return "'${escapeJs(value)}'"
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\n", "\\n")
}

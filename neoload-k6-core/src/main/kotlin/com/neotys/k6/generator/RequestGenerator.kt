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
            builder.line("nlTrace($traceId, null, ctx, [], true, ${request.recordedStatus ?: 0}, { n: ${context.currentNode} }); // static resource not played (Check User Path K6 option)")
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
        val farSource = request.redirectOfUid?.takeIf { it in context.redirectSources }
        val urlJsExpr = if (request.followsRedirect && context.trackLastResponse) {
            if (farSource != null) {
                // other requests were recorded between the redirecting response and this request
                builder.comment("NeoLoad redirect: follows the Location of the response it redirects from (not the previous one)")
                "nlRedirectUrl(__nlRef['$farSource'] || __nlLast, $recordedUrlJsExpr)"
            } else {
                builder.comment("NeoLoad redirect: follows the Location of the previous response")
                "nlRedirectUrl(__nlLast, $recordedUrlJsExpr)"
            }
        } else recordedUrlJsExpr

        // Build params object. A Cookie header kept for its variables needs the URL to ask the cookie jar:
        // the URL is evaluated once, into __nlUrl (it may call a counter or a JavaScript variable).
        val cookieWithVariables = request.headers.any { it.name.equals("Cookie", ignoreCase = true) && it.value?.contains("\${") == true }
        val params = buildParams(request, context, if (cookieWithVariables) "__nlUrl" else urlJsExpr)
        val callUrl = if (cookieWithVariables) "(__nlUrl = $urlJsExpr)" else urlJsExpr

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
                    builder.line("${assign}http.$methodName($callUrl, $params);")
                } else {
                    builder.line("${assign}http.$methodName($callUrl);")
                }
            }

            HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH -> {
                val methodName = request.method.name.lowercase()
                when {
                    bodyExpr != null && params != null ->
                        builder.line("${assign}http.$methodName($callUrl, $bodyExpr, $params);")
                    bodyExpr != null ->
                        builder.line("${assign}http.$methodName($callUrl, $bodyExpr);")
                    params != null ->
                        builder.line("${assign}http.$methodName($callUrl, null, $params);")
                    else ->
                        builder.line("${assign}http.$methodName($callUrl);")
                }
            }

            HttpMethod.DELETE, HttpMethod.TRACE -> {
                val method = request.method.name
                when {
                    bodyExpr != null && params != null ->
                        builder.line("${assign}http.request('$method', $callUrl, $bodyExpr, $params);")
                    bodyExpr != null ->
                        builder.line("${assign}http.request('$method', $callUrl, $bodyExpr);")
                    params != null ->
                        builder.line("${assign}http.request('$method', $callUrl, null, $params);")
                    else ->
                        builder.line("${assign}http.request('$method', $callUrl);")
                }
            }
        }

        // Response followed later by a NeoLoad redirect request (see K6Generator.farRedirectSources)
        if (context.trackLastResponse && request.uid != null && request.uid in context.redirectSources) {
            builder.line("__nlRef['${request.uid}'] = __nlLast;")
        }

        // Generate extractors
        if (hasExtractors && responseVar != null) {
            ExtractorGenerator.generate(responseVar, request.extractors, builder, context, request.name ?: request.url)
        }

        // Generate assertions
        val checks = if (hasAssertions && responseVar != null) {
            AssertionGenerator.generate(responseVar, request.assertions, builder, context, request.name)
        } else emptyList()

        // Check User Path K6: trace the request, its response, the variables it extracted and each assertion
        // (the 6 first arguments are unchanged: Claude's correlation instructions rely on them)
        if (context.validationTags) {
            val vars = request.extractors.joinToString(", ") { ext ->
                "['${escapeJs(ext.name)}', '${SanitizeName.toJsIdentifier(ext.name)}', ${ext.defaultValue?.let { "'${escapeJs(it)}'" } ?: "null"}]"
            }
            val asr = checks.joinToString(", ") { (label, predicate) -> "[${AssertionGenerator.jsLabel(label)}, (r) => $predicate]" }
            val o = "{ n: ${context.currentNode}" + (if (asr.isEmpty()) "" else ", a: [$asr]") + " }"
            builder.line("nlTrace($traceId, __nlLast, ctx, [$vars], false, ${request.recordedStatus ?: 0}, $o);")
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
    private fun buildParams(request: Request, context: GeneratorContext, urlJsExpr: String): String? {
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

                // Recorded Cookie header kept for its variables. Its cookies whose value is still the recorded
                // one are dropped at run time when the jar already holds them for this URL: sent twice, the
                // stale value would come first and win on the server, e.g.
                // `mod_auth_openidc_state_${state}=<recorded value>`. A cookie whose value is a variable is an
                // explicit injection: it is always sent.
                if (header.name.equals("Cookie", ignoreCase = true)) {
                    val cookies = value.split(';').map { it.trim() }.filter { it.isNotEmpty() }
                    val (injected, recorded) = cookies.partition { it.substringAfter('=', "").contains("\${") }
                    val recordedJs = context.variableInliner.resolveString(recorded.joinToString("; ")).toJsLiteral()
                    val injectedJs = if (injected.isEmpty()) ""
                        else ", " + context.variableInliner.resolveString(injected.joinToString("; ")).toJsLiteral()
                    return@mapNotNull "'${header.name}': nlCookie($urlJsExpr, $recordedJs$injectedJs)"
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

        // NeoLoad « Reset user session »: the cookie jar of the iteration (see GeneratorContext.cookieJar)
        context.cookieJar?.let { parts.add("jar: $it") }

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
        if (request.formParams.isNotEmpty()) return buildFormBody(request.formParams, context)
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
     * Body of a NeoLoad form request, built from its parameters. NeoLoad stores names and values decoded and
     * URL-encodes them when it sends the request (`encodeName` / `encodeValue`): literals are encoded here,
     * variables at run time (`encodeURIComponent`), so that an extracted base64 value (`+`, `/`, `=`) or a
     * value that is already percent-encoded (`%2F…` sent as `%252F…`) reaches the server unchanged.
     */
    private fun buildFormBody(params: List<FormParam>, context: GeneratorContext): String {
        var dynamic = false
        // each piece is either literal text or one `${js expression}` placeholder of the final template literal.
        // No nested template literal: a value mixing text and variables is split, its text encoded here and each
        // variable at run time (ScriptOptimizer does not follow `${…}` nesting and would rewrite quoted text in it).
        val pieces = mutableListOf<Pair<String, Boolean>>()
        val reference = Regex("\\$\\{([^}]+)}")
        fun literal(text: String, encode: Boolean) {
            if (text.isNotEmpty()) pieces.add((if (encode) java.net.URLEncoder.encode(text, Charsets.UTF_8) else text) to false)
        }
        fun add(text: String, encode: Boolean) {
            var last = 0
            for (m in reference.findAll(text)) {
                literal(text.substring(last, m.range.first), encode)
                // resolveVariable returns `${expression}` (and reports a reference that nothing defines)
                val expr = context.variableInliner.resolveVariable(m.groupValues[1]).removePrefix("\${").removeSuffix("}")
                pieces.add((if (encode) "\${encodeURIComponent($expr)}" else "\${$expr}") to true)
                dynamic = true
                last = m.range.last + 1
            }
            literal(text.substring(last), encode)
        }
        params.forEachIndexed { i, p ->
            if (i > 0) pieces.add("&" to false)
            add(p.name, p.encodeName)
            pieces.add(p.separator to false)
            add(p.value, p.encodeValue)
        }
        return if (!dynamic) "'${escapeJs(pieces.joinToString("") { it.first })}'"
        else "`" + pieces.joinToString("") { (text, js) ->
            if (js) text else text.replace("\\", "\\\\").replace("`", "\\`").replace("\${", "\\\${")
        } + "`"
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

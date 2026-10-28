package com.neotys.k6.parser

import com.neotys.k6.model.*

/**
 * Parses HTTP request definitions from YAML maps.
 * Handles URL, method, headers, body, extractors, and assertions.
 */
object RequestParser {

    @Suppress("UNCHECKED_CAST")
    fun parse(map: Map<String, Any?>, ctx: ParserContext): Request? {
        val url = map["url"] as? String
        if (url == null) {
            ctx.warn("Request missing 'url' field, skipping")
            return null
        }

        val name = map["name"] as? String
        return ctx.withLocation("Request[${name ?: url}]") {
            val headers = parseHeaders(map["headers"], ctx)
            val contentType = headers.find { it.name.equals("Content-Type", ignoreCase = true) }?.value

            Request(
                name = name,
                url = url,
                server = map["server"] as? String,
                method = HttpMethod.fromString(map["method"] as? String),
                headers = headers,
                body = extractBody(map, ctx),
                bodyType = BodyType.fromContentType(contentType),
                followRedirects = map["follow-redirects"] as? Boolean
                    ?: map["follow_redirects"] as? Boolean ?: true,
                timeout = (map["timeout"] as? Number)?.toInt(),
                extractors = parseExtractors(map["extractors"] ?: map["variable-extractors"], ctx),
                assertions = UserPathParser.parseAssertions(map["assertions"], ctx),
                slaProfile = map["sla-profile"] as? String,
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseHeaders(value: Any?, ctx: ParserContext): List<Header> {
        if (value == null) return emptyList()
        val list = value as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            when (item) {
                is Map<*, *> -> {
                    val headerMap = item as Map<String, Any?>
                    val name = headerMap["name"] as? String ?: return@mapNotNull null
                    Header(name = name, value = headerMap["value"]?.toString())
                }
                is String -> {
                    // Support "Name: Value" format
                    val colonIndex = item.indexOf(':')
                    if (colonIndex > 0) {
                        Header(
                            name = item.substring(0, colonIndex).trim(),
                            value = item.substring(colonIndex + 1).trim(),
                        )
                    } else null
                }
                else -> null
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractBody(map: Map<String, Any?>, ctx: ParserContext): String? {
        // Direct body field
        map["body"]?.let { body ->
            return when (body) {
                is String -> body
                is Map<*, *> -> {
                    // Body as structured object — serialize to JSON string
                    try {
                        com.fasterxml.jackson.databind.ObjectMapper()
                            .writeValueAsString(body)
                    } catch (e: Exception) {
                        ctx.warn("Failed to serialize body map: ${e.message}")
                        body.toString()
                    }
                }
                else -> body.toString()
            }
        }

        // Form fields as body
        (map["form"] as? Map<*, *>)?.let { form ->
            return (form as Map<String, Any?>).entries.joinToString("&") { (k, v) ->
                "$k=${java.net.URLEncoder.encode(v?.toString() ?: "", "UTF-8")}"
            }
        }

        // Multipart — flag but can't fully represent binary in YAML
        (map["parts"] as? List<*>)?.let {
            ctx.warn("Multipart body detected — binary parts cannot be represented in YAML. Manual K6 adjustment needed.")
            return null
        }

        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseExtractors(value: Any?, ctx: ParserContext): List<Extractor> {
        if (value == null) return emptyList()
        val list = value as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            when (item) {
                is Map<*, *> -> parseExtractor(item as Map<String, Any?>, ctx)
                else -> null
            }
        }
    }

    private fun parseExtractor(map: Map<String, Any?>, ctx: ParserContext): Extractor? {
        val name = map["name"] as? String
        if (name == null) {
            ctx.warn("Extractor missing 'name' field, skipping")
            return null
        }

        return Extractor(
            name = name,
            from = ExtractionSource.fromString(map["from"] as? String),
            xpath = map["xpath"] as? String,
            jsonpath = map["jsonpath"] as? String,
            regexp = map["regexp"] as? String ?: map["regex"] as? String,
            headerName = map["header-name"] as? String ?: map["header_name"] as? String,
            cookieName = map["cookie-name"] as? String ?: map["cookie_name"] as? String,
            matchNumber = (map["match-number"] ?: map["match_number"] ?: map["matchNumber"])
                ?.toString()?.toIntOrNull() ?: 1,
            template = map["template"] as? String,
            decode = DecodeType.fromString(map["decode"] as? String),
            extractOnce = map["extract-once"] as? Boolean ?: map["extractOnce"] as? Boolean ?: false,
            defaultValue = map["default"] as? String ?: map["default-value"] as? String,
            throwAssertionError = map["throw-assertion-error"] as? Boolean ?: false,
        )
    }
}

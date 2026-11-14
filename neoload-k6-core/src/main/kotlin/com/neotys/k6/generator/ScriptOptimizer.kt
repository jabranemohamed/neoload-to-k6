package com.neotys.k6.generator

// Post-generation optimizer that scans generated K6 scripts for repeated
// string literals and extracts them into named constants.
//
// Example:
//   Before: headers: { 'Accept': 'application/json, text/plain' }  (x15 times)
//   After:  const ACCEPT_JSON = 'application/json, text/plain';
//           headers: { 'Accept': ACCEPT_JSON }
object ScriptOptimizer {

    /** Minimum number of occurrences to justify extracting a constant. */
    private const val MIN_OCCURRENCES = 3

    /** Minimum string length to be a candidate for extraction. */
    private const val MIN_STRING_LENGTH = 10

    /** Maximum number of constants to generate (avoid clutter). */
    private const val MAX_CONSTANTS = 30

    /**
     * Optimizes a generated K6 script by extracting repeated string literals into constants.
     */
    fun optimize(scriptContent: String): String {
        // Phase 1: Find all string literals and count occurrences
        val occurrences = countStringLiterals(scriptContent)

        // Phase 2: Filter candidates
        val candidates = occurrences
            .filter { (str, count) -> count >= MIN_OCCURRENCES && str.length >= MIN_STRING_LENGTH }
            .filter { (str, _) -> isGoodCandidate(str) }
            .toList()
            .sortedByDescending { (str, count) -> str.length * count }
            .take(MAX_CONSTANTS)

        if (candidates.isEmpty()) return scriptContent

        // Phase 3: Generate constant names and perform a single replacement pass
        val usedNames = mutableSetOf<String>()
        val constants = mutableListOf<Triple<String, String, Int>>() // constName, value, count
        val mapping = mutableMapOf<String, String>() // literal value → constName

        for ((str, count) in candidates) {
            val constName = generateConstantName(str, usedNames)
            usedNames.add(constName)
            constants.add(Triple(constName, str, count))
            mapping[str] = constName
        }

        var result = replaceLiterals(scriptContent, mapping)

        // Phase 4: Insert constant declarations after imports
        val constantsBlock = buildConstantsBlock(constants)
        result = insertConstantsBlock(result, constantsBlock)

        return result
    }

    /**
     * Scans the script and invokes [onLiteral] for every single-quoted string literal
     * found in CODE context. Skips double-quoted strings, template literals (including
     * their interpolations), line/block comments, and regex literals — apostrophes
     * inside any of those must not open a string (this exact confusion used to corrupt
     * generated scripts on real-world projects with French text like "l'adresse").
     *
     * [onLiteral] receives the literal bounds (including quotes), its raw (still escaped)
     * value, and whether it is used as an object key ('name': value).
     */
    private inline fun scanSingleQuotedLiterals(
        script: String,
        onLiteral: (start: Int, endExclusive: Int, rawValue: String, isObjectKey: Boolean) -> Unit,
    ) {
        val n = script.length
        var i = 0
        var lastCode = ' ' // last significant char seen in code context, for regex-vs-division
        while (i < n) {
            when (val c = script[i]) {
                '/' -> {
                    val next = if (i + 1 < n) script[i + 1] else ' '
                    when {
                        next == '/' -> { while (i < n && script[i] != '\n') i++ }
                        next == '*' -> {
                            i += 2
                            while (i + 1 < n && !(script[i] == '*' && script[i + 1] == '/')) i++
                            i = minOf(i + 2, n)
                        }
                        // Regex literal if '/' cannot be a division (after operator/opening punct)
                        lastCode in "(,=:[!&|?{};+-*%~^<>\n" || lastCode == ' ' -> {
                            i++
                            var inClass = false
                            while (i < n && script[i] != '\n') {
                                val d = script[i]
                                when {
                                    d == '\\' -> i++
                                    d == '[' -> inClass = true
                                    d == ']' -> inClass = false
                                    d == '/' && !inClass -> break
                                }
                                i++
                            }
                            i++
                            lastCode = '/'
                        }
                        else -> { lastCode = '/'; i++ }
                    }
                }
                '"' -> {
                    i++
                    while (i < n && script[i] != '"') {
                        if (script[i] == '\\') i++
                        i++
                    }
                    i++
                    lastCode = '"'
                }
                '`' -> {
                    i++
                    while (i < n && script[i] != '`') {
                        if (script[i] == '\\') i++
                        i++
                    }
                    i++
                    lastCode = '`'
                }
                '\'' -> {
                    val start = i
                    i++
                    val sb = StringBuilder()
                    var closed = false
                    while (i < n) {
                        val d = script[i]
                        when {
                            d == '\\' && i + 1 < n -> { sb.append(d).append(script[i + 1]); i += 2 }
                            d == '\'' -> { closed = true; i++ }
                            d == '\n' -> break // unterminated on this line: not a literal
                            else -> { sb.append(d); i++ }
                        }
                        if (closed) break
                    }
                    if (closed) {
                        var j = i
                        while (j < n && (script[j] == ' ' || script[j] == '\t')) j++
                        val isObjectKey = j < n && script[j] == ':'
                        onLiteral(start, i, sb.toString(), isObjectKey)
                        lastCode = '\''
                    }
                }
                else -> {
                    if (!c.isWhitespace()) lastCode = c
                    i++
                }
            }
        }
    }

    /**
     * Replaces every counted literal occurrence with its constant name in one pass.
     * Object keys are never replaced: in JS, { CONST: x } would silently change the
     * key to the identifier name (e.g. a 'Sec-Fetch-Dest' header becoming SEC_FETCH_DEST).
     */
    private fun replaceLiterals(script: String, mapping: Map<String, String>): String {
        val sb = StringBuilder(script.length)
        var last = 0
        scanSingleQuotedLiterals(script) { start, end, rawValue, isObjectKey ->
            if (!isObjectKey) {
                val unescaped = rawValue.replace("\\'", "'").replace("\\\\", "\\")
                val constName = mapping[unescaped]
                if (constName != null) {
                    sb.append(script, last, start).append(constName)
                    last = end
                }
            }
        }
        sb.append(script, last, script.length)
        return sb.toString()
    }

    /**
     * Counts occurrences of each single-quoted string literal used as a VALUE
     * (object keys are excluded — they are never replaced, see [replaceLiterals]).
     *
     * Uses the context-aware character scanner instead of a regex: the previous
     * pattern ('((?:[^'\\]|\\.)+)') triggered a StackOverflowError in
     * java.util.regex on very long lines (large single-line request bodies).
     */
    private fun countStringLiterals(script: String): Map<String, Int> {
        val counts = mutableMapOf<String, Int>()
        scanSingleQuotedLiterals(script) { _, _, rawValue, isObjectKey ->
            if (!isObjectKey && rawValue.isNotEmpty()) {
                val unescaped = rawValue.replace("\\'", "'").replace("\\\\", "\\")
                counts.merge(unescaped, 1) { a, b -> a + b }
            }
        }
        return counts
    }

    /**
     * Determines if a string is a good candidate for constant extraction.
     */
    private fun isGoodCandidate(str: String): Boolean {
        // Skip strings that look like variable interpolation
        if (str.contains("\${")) return false
        // Skip strings that are just numbers
        if (str.toDoubleOrNull() != null) return false
        // Skip strings that look like simple identifiers
        if (str.matches(Regex("[a-zA-Z_][a-zA-Z0-9_]*"))) return false
        // Skip short strings
        if (str.length < MIN_STRING_LENGTH) return false
        // Skip strings that are URL paths (unique per request)
        if (str.startsWith("/") && !str.contains(" ")) return false
        // Skip selector-like strings
        if (str.startsWith(".") || str.startsWith("#")) return false
        // Skip SAP GUI object ids (wnd[0]/usr/txtX): kept inline, as in the NeoLoad tree
        if (str.matches(Regex("(ses\\[\\d+]/)?(wnd|app)\\[\\d+].*"))) return false

        return true
    }

    /**
     * Generates a meaningful constant name from a string value.
     */
    private fun generateConstantName(value: String, usedNames: Set<String>): String {
        // Try known patterns first for better naming
        val knownName = matchKnownPattern(value)
        if (knownName != null && knownName !in usedNames) return knownName

        // Generic: take meaningful words from the string
        val words = value
            .replace(Regex("[^a-zA-Z0-9]+"), " ")
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .take(4)
            .map { it.uppercase() }

        var name = if (words.isEmpty()) "CONST_STR" else words.joinToString("_")

        // Ensure it starts with a letter
        if (name.first().isDigit()) name = "STR_$name"

        // Ensure uniqueness
        if (name in usedNames) {
            var suffix = 2
            while ("${name}_$suffix" in usedNames) suffix++
            name = "${name}_$suffix"
        }

        return name
    }

    /**
     * Matches well-known HTTP header values and MIME types to nice constant names.
     */
    private fun matchKnownPattern(value: String): String? {
        val lower = value.lowercase()
        return when {
            lower.startsWith("application/json") && lower.contains("text/plain") -> "ACCEPT_JSON_TEXT"
            lower == "application/json" -> "CONTENT_TYPE_JSON"
            lower == "application/json; charset=utf-8" -> "CONTENT_TYPE_JSON_UTF8"
            lower == "application/json;charset=utf-8" -> "CONTENT_TYPE_JSON_UTF8"
            lower == "application/x-www-form-urlencoded" -> "CONTENT_TYPE_FORM_URLENCODED"
            lower.startsWith("application/x-www-form-urlencoded") -> "CONTENT_TYPE_FORM_URLENCODED"
            lower.startsWith("multipart/form-data") -> "CONTENT_TYPE_MULTIPART"
            lower == "text/html" -> "CONTENT_TYPE_HTML"
            lower.startsWith("text/html") -> "CONTENT_TYPE_HTML"
            lower == "text/plain" -> "CONTENT_TYPE_TEXT"
            lower.startsWith("text/xml") -> "CONTENT_TYPE_XML"
            lower.startsWith("application/xml") -> "CONTENT_TYPE_XML"
            lower.startsWith("application/soap+xml") -> "CONTENT_TYPE_SOAP_XML"

            lower == "xmlhttprequest" -> "XHR_REQUEST"
            lower == "no-cache" -> "NO_CACHE"
            lower == "keep-alive" -> "KEEP_ALIVE"
            lower.startsWith("max-age=") -> "CACHE_MAX_AGE"
            lower == "gzip, deflate, br" -> "ACCEPT_ENCODING_GZIP"
            lower == "gzip, deflate" -> "ACCEPT_ENCODING_GZIP"
            lower.startsWith("mozilla/") -> "USER_AGENT"

            lower.startsWith("fr-fr") || lower.startsWith("fr,") -> "ACCEPT_LANGUAGE_FR"
            lower.startsWith("en-us") || lower.startsWith("en,") -> "ACCEPT_LANGUAGE_EN"

            lower == "same-origin" -> "SAME_ORIGIN"
            lower == "cors" -> "FETCH_MODE_CORS"
            lower == "navigate" -> "FETCH_MODE_NAVIGATE"
            lower == "?1" -> "SEC_FETCH_USER"
            lower.startsWith("bearer ") -> "AUTH_BEARER_TOKEN"

            else -> null
        }
    }

    /**
     * Builds the constants declaration block.
     */
    private fun buildConstantsBlock(constants: List<Triple<String, String, Int>>): String {
        val sb = StringBuilder()
        sb.appendLine()
        sb.appendLine("// === Repeated values extracted as constants ===")

        for ((constName, value, count) in constants) {
            val escaped = value.replace("\\", "\\\\").replace("'", "\\'")
            sb.appendLine("const $constName = '$escaped'; // used ${count}x")
        }

        return sb.toString()
    }

    /**
     * Inserts the constants block after imports, before existing code.
     */
    private fun insertConstantsBlock(script: String, constantsBlock: String): String {
        val lines = script.lines()

        // Find insertion point: after last import line
        var insertIndex = 0
        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("import ")) {
                insertIndex = i + 1
            }
            // Skip empty lines right after imports
            if (insertIndex > 0 && trimmed.isEmpty() && i == insertIndex) {
                insertIndex = i + 1
            }
        }

        val before = lines.take(insertIndex).joinToString("\n")
        val after = lines.drop(insertIndex).joinToString("\n")

        return before + constantsBlock + after
    }
}

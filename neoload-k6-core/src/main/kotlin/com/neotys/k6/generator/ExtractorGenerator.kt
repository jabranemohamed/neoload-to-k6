package com.neotys.k6.generator

import com.neotys.k6.model.DecodeType
import com.neotys.k6.model.Extractor
import com.neotys.k6.model.ExtractionStrategy
import com.neotys.k6.transform.SanitizeName

/**
 * Generates K6 code for extracting values from HTTP responses.
 * Maps NeoLoad extractors (jsonpath, regexp, xpath, header, cookie) to K6 equivalents.
 */
object ExtractorGenerator {

    /**
     * Generates extraction code for all extractors of a request.
     * @param responseVar the JS variable name holding the HTTP response
     * @param extractors the list of extractors to process
     * @param builder the code builder
     * @param context the generator context
     */
    fun generate(
        responseVar: String,
        extractors: List<Extractor>,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
        requestName: String? = null,
    ) {
        if (extractors.isEmpty()) return
        builder.emptyLine()
        builder.comment("Extract dynamic values")

        for (ext in extractors) {
            val varName = SanitizeName.toJsIdentifier(ext.name)
            val defaultExpr = ext.defaultValue?.let { "'${escapeJs(it)}'" } ?: "null"

            when (ext.strategy) {
                ExtractionStrategy.JSONPATH -> generateJsonPath(ext, varName, responseVar, defaultExpr, builder)
                ExtractionStrategy.REGEXP -> generateRegexp(ext, varName, responseVar, defaultExpr, builder, context, requestName)
                ExtractionStrategy.XPATH -> generateXPath(ext, varName, responseVar, defaultExpr, builder, context)
                ExtractionStrategy.HEADER -> generateHeader(ext, varName, responseVar, defaultExpr, builder)
                ExtractionStrategy.COOKIE -> generateCookie(ext, varName, responseVar, defaultExpr, builder, context)
                ExtractionStrategy.UNKNOWN -> {
                    builder.comment("ERROR: extractor '${ext.name}' not converted (no regexp, JSONPath, XPath or header) — default value")
                    builder.line("ctx.$varName = $defaultExpr;")
                    context.warnings.add("Extractor '${ext.name}': unknown strategy, using default value")
                    context.issues.add(ConversionIssue(IssueLevel.ERROR,
                        "Variable '${ext.name}' non extraite : l'extracteur n'a ni expression régulière, ni JSONPath, ni XPath (valeur par défaut utilisée)",
                        "request", requestName, ext.name))
                }
            }

            // Apply decode if specified
            when (ext.decode) {
                // NeoLoad's HTML decoder handles numeric entities too: Okta writes `&#x2b;`, `&#x3d;`, `&#x25;` in
                // the hidden fields of its SAML forms. One pass, so that nothing is decoded twice (`&#38;lt;`
                // gives `&lt;`); an entity that is not a code point is left as it is.
                DecodeType.HTML -> builder.line("ctx.$varName = ctx.$varName ? String(ctx.$varName)" +
                    ".replace(/&(#[xX][0-9a-fA-F]+|#\\d+|lt|gt|quot|apos|amp);/g, (m, e) => e[0] !== '#' ? { lt: '<', gt: '>', quot: '\"', apos: \"'\", amp: '&' }[e]" +
                    " : ((c) => (c <= 0x10FFFF ? String.fromCodePoint(c) : m))(/^#x/i.test(e) ? parseInt(e.slice(2), 16) : parseInt(e.slice(1), 10)))" +
                    " : ctx.$varName;")
                DecodeType.URL -> builder.line("ctx.$varName = ctx.$varName ? decodeURIComponent(ctx.$varName) : ctx.$varName;")
                DecodeType.CUSTOM -> {
                    // NeoLoad custom decoder: `function decode(encodedValue) {...}` applied to the extracted value
                    builder.comment("NeoLoad custom decoder of '${ext.name}'")
                    builder.line("ctx.$varName = ctx.$varName == null ? ctx.$varName : (function () {")
                    for (line in (ext.jsDecoder ?: "function decode(v) { return v; }").trimIndent().lines()) builder.line("  $line")
                    builder.line("  return decode;")
                    builder.line("})()(ctx.$varName);")
                }
                null -> {}
            }
        }
    }

    private fun generateJsonPath(
        ext: Extractor,
        varName: String,
        responseVar: String,
        defaultExpr: String,
        builder: K6ScriptBuilder,
    ) {
        val jsonPath = ext.jsonpath!!
        // Convert JSONPath to K6 json() selector
        // K6 json() uses dot notation: $.data.token → 'data.token'
        val k6Path = jsonPath
            .removePrefix("$.")
            .removePrefix("$")
            .replace(Regex("\\[([0-9]+)]"), ".$1") // [0] → .0

        if (ext.matchNumber > 1) {
            builder.comment("JSONPath: $jsonPath (match #${ext.matchNumber})")
            val tmp = "${varName}_$responseVar"
            builder.line("let ${tmp}Array; try { ${tmp}Array = $responseVar.json('$k6Path'); } catch (e) { ${tmp}Array = undefined; }")
            builder.line("ctx.$varName = Array.isArray(${tmp}Array) && ${tmp}Array.length >= ${ext.matchNumber} ? ${tmp}Array[${ext.matchNumber - 1}] : $defaultExpr;")
        } else {
            // res.json() throws on a non-JSON body (failed request, HTML error page): NeoLoad falls back to the default value
            builder.line("try { ctx.$varName = $responseVar.json('$k6Path') || $defaultExpr; } catch (e) { ctx.$varName = $defaultExpr; }")
        }
    }

    private fun generateRegexp(
        ext: Extractor,
        varName: String,
        responseVar: String,
        defaultExpr: String,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
        requestName: String? = null,
    ) {
        val pattern = ext.regexp!!
        builder.comment("Regex extraction: $pattern")

        try {
            // Validate regex by trying to compile it
            Regex(pattern)

            // Temp names include the response var: the same NeoLoad variable can be
            // extracted from several requests in one scope (let redeclaration is illegal)
            val tmp = "${varName}_$responseVar"
            if (ext.matchNumber > 1) {
                builder.line("let ${tmp}Matches = ${subject(ext, responseVar, context)}.matchAll(/${escapeJsRegex(pattern)}/g);")
                builder.line("let ${tmp}All = [...${tmp}Matches];")
                builder.line("ctx.$varName = ${tmp}All.length >= ${ext.matchNumber} ? ${template(ext, "${tmp}All[${ext.matchNumber - 1}]")} : $defaultExpr;")
            } else if (ext.matchNumber == 0) {
                // NeoLoad occurrence 0 = a random occurrence
                builder.line("let ${tmp}All = [...${subject(ext, responseVar, context)}.matchAll(/${escapeJsRegex(pattern)}/g)];")
                builder.line("let ${tmp}Pick = ${tmp}All.length ? ${tmp}All[Math.floor(Math.random() * ${tmp}All.length)] : null; // random occurrence (NeoLoad)")
                builder.line("ctx.$varName = ${tmp}Pick ? ${template(ext, "${tmp}Pick")} : $defaultExpr;")
            } else {
                builder.line("let ${tmp}Match = ${subject(ext, responseVar, context)}.match(/${escapeJsRegex(pattern)}/);")
                builder.line("ctx.$varName = ${tmp}Match ? ${template(ext, "${tmp}Match")} : $defaultExpr;")
            }
        } catch (e: Exception) {
            context.warnings.add("Extractor '${ext.name}': invalid regex pattern '$pattern'")
            builder.comment("ERROR: invalid regex pattern, using default")
            builder.line("ctx.$varName = $defaultExpr;")
            context.issues.add(ConversionIssue(IssueLevel.ERROR,
                "Variable '${ext.name}' non extraite : expression régulière invalide « $pattern »", "request", requestName, ext.name))
        }
    }

    /**
     * Text searched by a regexp extractor: the value of a NeoLoad variable (extract from variable),
     * otherwise the response body followed by its headers — NeoLoad extractors also match headers,
     * e.g. the Location of a 302 redirect.
     */
    private fun subject(ext: Extractor, responseVar: String, context: GeneratorContext): String {
        ext.fromVariable?.let { v -> return context.variableInliner.resolveString("\${$v}").toJsLiteral() }
        return "(String($responseVar.body || '') + '\\n' + Object.entries($responseVar.headers || {}).map(([k, v]) => k + ': ' + v).join('\\n'))"
    }

    /**
     * Value built from a regexp match with NeoLoad's template: `$1$` = group 1, `$0$` = whole match,
     * other text is literal (e.g. `$1$-$2$`). Without a template, group 1 (or the whole match).
     */
    private fun template(ext: Extractor, match: String): String {
        val t = ext.template?.takeIf { it.isNotBlank() } ?: return "($match[1] || $match[0])"
        if (t == "$1$") return "($match[1] || $match[0])"
        val parts = mutableListOf<String>()
        var last = 0
        for (m in Regex("""\$(\d+)\$""").findAll(t)) {
            if (m.range.first > last) parts.add("'${escapeJs(t.substring(last, m.range.first))}'")
            parts.add("($match[${m.groupValues[1]}] || '')")
            last = m.range.last + 1
        }
        if (last < t.length) parts.add("'${escapeJs(t.substring(last))}'")
        return if (parts.isEmpty()) "($match[1] || $match[0])" else "(" + parts.joinToString(" + ") + ")"
    }

    private fun generateXPath(
        ext: Extractor,
        varName: String,
        responseVar: String,
        defaultExpr: String,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
    ) {
        // K6 has limited HTML parsing via k6/html module
        context.imports.needHtmlParser()
        context.warnings.add("Extractor '${ext.name}': XPath '${ext.xpath}' converted to k6/html selector (may need manual adjustment)")

        builder.comment("XPath: ${ext.xpath} — converted to k6/html (may need manual adjustment)")
        builder.line("try {")
        builder.line("  let ${varName}Doc = parseHTML(String($responseVar.body || ''));")
        // Best-effort XPath to CSS selector conversion
        val cssSelector = xpathToCssHint(ext.xpath!!)
        builder.line("  ctx.$varName = ${varName}Doc.find('$cssSelector').first().text() || $defaultExpr;")
        builder.line("} catch (e) {")
        builder.line("  ctx.$varName = $defaultExpr;")
        builder.line("}")
    }

    private fun generateHeader(
        ext: Extractor,
        varName: String,
        responseVar: String,
        defaultExpr: String,
        builder: K6ScriptBuilder,
    ) {
        val headerName = ext.headerName!!
        builder.line("ctx.$varName = $responseVar.headers['${headerName}'] || $defaultExpr;")
    }

    private fun generateCookie(
        ext: Extractor,
        varName: String,
        responseVar: String,
        defaultExpr: String,
        builder: K6ScriptBuilder,
        context: GeneratorContext,
    ) {
        val cookieName = ext.cookieName!!
        builder.line("ctx.$varName = $responseVar.cookies && $responseVar.cookies['$cookieName'] ? $responseVar.cookies['$cookieName'][0].value : $defaultExpr;")
    }

    /**
     * Best-effort conversion of simple XPath to CSS selector hints.
     * This is not a full XPath parser — just handles common patterns.
     */
    private fun xpathToCssHint(xpath: String): String {
        return xpath
            .replace("//", " ")
            .replace("/", " > ")
            .replace(Regex("\\[@id='([^']+)']"), "#$1")
            .replace(Regex("\\[@class='([^']+)']"), ".$1")
            .replace(Regex("\\[@([^=]+)='([^']+)']"), "[$1='$2']")
            .replace(Regex("\\[([0-9]+)]")) { ":nth-child(${it.groupValues[1]})" }
            .trim()
            .ifEmpty { "*" }
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")

    private fun escapeJsRegex(s: String): String = s
        .replace("/", "\\/")
}

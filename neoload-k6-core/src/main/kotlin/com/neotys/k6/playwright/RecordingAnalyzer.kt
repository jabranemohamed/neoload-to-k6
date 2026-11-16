package com.neotys.k6.playwright

import com.neotys.k6.generator.RequestGenerator
import com.neotys.k6.model.HttpMethod
import com.neotys.k6.model.NeoLoadProject
import com.neotys.k6.model.Request
import com.neotys.k6.model.UserPath
import com.neotys.k6.playwright.PlaywrightGenerator.Companion.pathOf
import com.neotys.k6.transform.ServerResolver
import com.neotys.k6.transform.VariableInliner
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** A recorded HTML page: its absolute URL and its parsed content. */
internal class Doc(val url: String, val html: Document)

/** Role of a recorded request in a browser: loaded by the page, followed redirect, page (navigation/form), API call. */
internal enum class Kind { STATIC, AUTOMATIC, DOCUMENT, API }

/**
 * What a browser user did, read from a NeoLoad recording: which requests are pages, forms, API calls or static
 * resources, the fields the user typed, and the links and forms of the recorded pages. Shared by the Playwright
 * browser script and the Gherkin feature.
 */
internal class RecordingAnalyzer(private val up: UserPath, project: NeoLoadProject, private val recordedBase: Path?) {

    private val servers = ServerResolver(project.servers)

    /** Variables extracted by the path (correlation values): never typed by the user. */
    val extracted: Set<String> by lazy { VariableInliner.collectExtractorNames(up) }

    fun header(r: Request, name: String) = r.headers.firstOrNull { it.name.equals(name, true) }?.value?.lowercase()

    fun recordedType(r: Request) = r.recordedResponseHeaders?.lines()?.firstOrNull { it.lowercase().startsWith("content-type:") }?.lowercase().orEmpty()

    fun classify(r: Request): Kind {
        if (r.followsRedirect) return Kind.AUTOMATIC
        val ext = RequestGenerator.extensionOf(r.url)
        val dest = header(r, "sec-fetch-dest")
        val mode = header(r, "sec-fetch-mode")
        if (dest == "iframe" || dest == "frame") return Kind.AUTOMATIC
        if (dest == "document" || mode == "navigate") return Kind.DOCUMENT
        if (ext in PlaywrightGenerator.STATIC_EXT || dest in setOf("style", "script", "image", "font", "manifest", "audio", "video")) return Kind.STATIC
        val type = recordedType(r)
        if (dest == null && mode == null && header(r, "accept")?.startsWith("text/html") == true && type.contains("text/html")) return Kind.DOCUMENT
        if (type.contains("image/") || type.contains("font") || type.contains("text/css") || type.contains("javascript")) return Kind.STATIC
        return Kind.API
    }

    /** Without browser headers (hand-made project): the first GET that looks like a page opens the browser. */
    fun looksLikePage(r: Request): Boolean {
        if (r.method != HttpMethod.GET) return false
        val ext = RequestGenerator.extensionOf(r.url)
        val type = recordedType(r)
        val path = pathOf(r.url)
        return header(r, "accept")?.contains("text/html") == true || type.contains("text/html") ||
            ((ext.isEmpty() || ext == ".html" || ext == ".htm") && !path.contains("/api/") && type.isEmpty() && header(r, "sec-fetch-dest") == null)
    }

    /** Fields typed by the user: posted values without technical ones (tokens, ids, extracted values). */
    fun userFields(r: Request): List<Pair<String, String>> = postedFields(r).filter { (k, v) ->
        v.length in 1..300 && v != "null" && !k.startsWith("_") && !PlaywrightGenerator.TECHNICAL_KEY.containsMatchIn(k) &&
            PlaywrightGenerator.VAR.findAll(v).none { m -> m.groupValues[1] in extracted } && !v.startsWith("{") && !v.startsWith("[") &&
            !v.startsWith("http://") && !v.startsWith("https://") && !PlaywrightGenerator.RANDOM_VALUE.matches(v)
    }

    fun postedFields(r: Request): List<Pair<String, String>> {
        // form request: NeoLoad keeps the fields decoded, nothing to split or decode
        if (r.formParams.isNotEmpty()) return r.formParams.map { it.name to it.value }
        val body = r.body?.trim() ?: return emptyList()
        if (body.startsWith("{")) {
            return runCatching {
                val out = mutableListOf<Pair<String, String>>()
                fun leaves(key: String, n: com.fasterxml.jackson.databind.JsonNode, depth: Int) {
                    when {
                        n.isValueNode -> if (key.isNotEmpty()) out += key to n.asText()
                        n.isObject && depth < 3 -> n.fields().forEach { leaves(it.key, it.value, depth + 1) }
                    }
                }
                leaves("", com.fasterxml.jackson.databind.ObjectMapper().readTree(body), 0)
                out
            }.getOrDefault(emptyList())
        }
        if (!body.contains('=') || body.contains('\n')) return emptyList()
        return body.split('&').mapNotNull { p ->
            val i = p.indexOf('=')
            if (i <= 0) null else decode(p.substring(0, i)) to decode(p.substring(i + 1))
        }
    }

    fun decode(s: String) = runCatching { URLDecoder.decode(s.replace("\${", "\u0000"), "UTF-8").replace("\u0000", "\${") }.getOrDefault(s)

    fun absolute(r: Request): String? {
        if (r.url.startsWith("http")) return r.url
        val server = servers.getServer(r) ?: return null
        return server.toBaseUrl() + (if (r.url.startsWith("/")) r.url else "/" + r.url)
    }

    fun server(r: Request) = servers.getServer(r)

    fun readDoc(r: Request): Doc? {
        val base = recordedBase ?: return null
        val file = r.recordedResponseFile?.let { base.resolve(it) } ?: return null
        if (!Files.isRegularFile(file) || Files.size(file) > 5_000_000) return null
        val text = runCatching { String(Files.readAllBytes(file), StandardCharsets.UTF_8) }.getOrNull() ?: return null
        if (!text.trimStart().startsWith("<") && !recordedType(r).contains("html")) return null
        val url = absolute(r) ?: return null
        return runCatching { Doc(url, Jsoup.parse(text, url)) }.getOrNull()
    }

    /** Link of [doc] pointing to [target] (same path and query), or null. */
    fun findLinkElement(doc: Doc, target: String): Element? {
        val want = norm(target) ?: return null
        for (a in doc.html.select("a[href]")) {
            val abs = a.absUrl("href")
            if (abs.isNotEmpty() && norm(abs) == want) return a
        }
        return null
    }

    /** href (as written in the page) of a link of [doc] pointing to [target] (same path and query). */
    fun findLink(doc: Doc, target: String): String? = findLinkElement(doc, target)?.attr("href")

    fun norm(url: String): String? = runCatching {
        val u = URI(url.replace(" ", "%20").substringBefore('#'))
        (u.rawPath ?: "/").ifEmpty { "/" } + (u.rawQuery?.let { "?$it" } ?: "")
    }.getOrNull()

    /** Form of the recorded page that matches the POST: same action path, most posted fields. */
    fun findForm(doc: Doc, r: Request, names: List<String>): Pair<String, Element>? {
        val target = absolute(r)?.let { norm(it)?.substringBefore('?') } ?: pathOf(r.url)
        val forms = doc.html.select("form")
        var best: Pair<String, Element>? = null
        var bestScore = 0
        forms.forEachIndexed { i, f ->
            val action = f.absUrl("action").ifEmpty { doc.url }
            val samePath = norm(action)?.substringBefore('?') == target
            val overlap = names.count { n -> f.selectFirst("[name=\"${n.replace("\"", "\\\"")}\"]") != null }
            val score = (if (samePath) 100 else 0) + overlap
            if ((samePath || overlap > 0) && score > bestScore) {
                bestScore = score
                val locator = when {
                    f.id().isNotEmpty() -> "form#${f.id()}"
                    f.attr("action").isNotEmpty() -> "form[action=\"${f.attr("action").replace("\"", "\\\"")}\"]"
                    f.attr("name").isNotEmpty() -> "form[name=\"${f.attr("name")}\"]"
                    else -> "form >> nth=$i"
                }
                best = locator to f
            }
        }
        return best
    }

    /** Human label of a form field: its `<label for>`, wrapping label, aria-label, placeholder, title, or name. */
    fun fieldLabel(form: Element, name: String): String {
        val input = form.selectFirst("[name=\"${name.replace("\"", "\\\"")}\"]") ?: return name
        val id = input.id()
        val forLabel = if (id.isNotEmpty()) form.ownerDocument()?.selectFirst("label[for=\"${id.replace("\"", "\\\"")}\"]")?.text() else null
        val wrapping = input.parents().firstOrNull { it.tagName() == "label" }?.ownText()
        return listOf(forLabel, wrapping, input.attr("aria-label"), input.attr("placeholder"), input.attr("title"))
            .firstOrNull { !it.isNullOrBlank() }?.trim()?.trimEnd(':', ' ', '*') ?: name
    }

    /** Text of the submit control of a form, or null. */
    fun submitLabel(form: Element): String? {
        val b = form.selectFirst("button[type=submit], input[type=submit], button:not([type])") ?: return null
        val text = if (b.tagName() == "input") b.attr("value") else b.text()
        return text.trim().ifEmpty { null }
    }
}

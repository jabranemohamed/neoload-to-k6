package com.neotys.k6.config

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * The proxies of NeoLoad's preferences (Preferences → Proxy → "Proxies list"), read in
 * `~/.neotys/neoload/v<version>/conf/controller_user.properties`, section `[Proxy]`:
 * `proxy.total.count=N` then one group of keys per proxy (`proxy.<i>.<key>`). The key names are
 * matched by their meaning (name, host, port, login, password, exclusions, type) so that a renamed
 * key in a NeoLoad version still gives a usable proxy. Passwords stay encrypted ([ProxyConfig.encryptedPassword]).
 */
object NeoLoadProxies {

    data class Result(val proxies: List<ProxyConfig>, val applicationProxy: String?, val file: Path?)

    /** `~/.neotys/neoload/v<latest>/conf/controller_user.properties`, or null. */
    fun defaultFile(home: Path = Path.of(System.getProperty("user.home"))): Path? {
        System.getenv("NEOLOAD_PROXY_FILE")?.takeIf { it.isNotBlank() }?.let { return Path.of(it) }
        val root = home.resolve(".neotys").resolve("neoload")
        if (!Files.isDirectory(root)) return null
        val versions = Files.list(root).use { s -> s.filter { Files.isDirectory(it) && it.fileName.toString().startsWith("v") }.toList() }
        return versions.sortedWith { a, b -> compareVersions(b.fileName.toString(), a.fileName.toString()) }
            .map { it.resolve("conf").resolve("controller_user.properties") }
            .firstOrNull { Files.isRegularFile(it) }
    }

    private fun compareVersions(a: String, b: String): Int {
        val x = a.removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrNull(i) ?: 0).compareTo(y.getOrNull(i) ?: 0)
            if (c != 0) return c
        }
        return 0
    }

    fun read(file: Path? = defaultFile()): Result {
        if (file == null || !Files.isRegularFile(file)) return Result(emptyList(), null, file)
        return parse(Files.readString(file), file)
    }

    fun parse(text: String, file: Path? = null): Result {
        // the [Proxy] section only (a Java Properties file split in INI-like sections)
        val section = LinkedHashMap<String, String>()
        var inProxy = false
        text.lines().forEach { raw ->
            val line = raw.trim()
            if (line.startsWith("[") && line.endsWith("]")) { inProxy = line.equals("[Proxy]", true); return@forEach }
            if (!inProxy || line.isEmpty() || line.startsWith("#") || line.startsWith("!")) return@forEach
            val eq = line.indexOf('=')
            if (eq <= 0) return@forEach
            section[line.substring(0, eq).trim()] = unescape(line.substring(eq + 1).trim())
        }
        val count = section["proxy.total.count"]?.toIntOrNull()
        // keys per index: proxy.<i>.<rest>
        val byIndex = sortedMapOf<Int, MutableMap<String, String>>()
        val others = LinkedHashMap<String, String>()
        for ((k, v) in section) {
            val m = Regex("^proxy\\.(\\d+)\\.(.+)$").find(k)
            if (m != null) byIndex.getOrPut(m.groupValues[1].toInt()) { LinkedHashMap() }[m.groupValues[2]] = v
            else others[k] = v
        }
        val proxies = byIndex.entries.take(count ?: byIndex.size).mapNotNull { (i, keys) -> toProxy(i, keys) }
        val application = others.entries.firstOrNull { (k, _) -> k.lowercase(Locale.ROOT).contains("application") }?.value
            ?.takeIf { it.isNotBlank() && !it.equals("none", true) }
        return Result(proxies, application, file)
    }

    private fun toProxy(index: Int, keys: Map<String, String>): ProxyConfig? {
        fun find(vararg words: String, exclude: List<String> = emptyList()): String? = keys.entries.firstOrNull { (k, _) ->
            val l = k.lowercase(Locale.ROOT)
            words.any { l.contains(it) } && exclude.none { l.contains(it) }
        }?.value
        val name = find("name")?.trim()?.ifEmpty { null } ?: "Proxy ${index + 1}"
        val httpsHost = find("httpshost", "https.host")?.trim()
        val httpsPort = find("httpsport", "https.port")?.trim()?.toIntOrNull()
        val httpHost = find("host", exclude = listOf("https", "ftp"))?.trim()
        val httpPort = find("port", exclude = listOf("https", "ftp"))?.trim()?.toIntOrNull()
        val login = find("login", "user")?.trim()?.ifEmpty { null }
        val encrypted = find("password", "pwd")?.trim()?.ifEmpty { null }
        val exclusions = find("exclu", "bypass", "noproxy")?.split(',', ';', '\n')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val manual = find("manual")?.trim()?.lowercase(Locale.ROOT)
        val autoConfig = find("autoconfig", "autoconf", "pac", "script")?.trim()
        val autoDiscover = find("autodiscover", "discover")?.trim()?.equals("true", true) == true
        val type = find("type")?.trim()?.lowercase(Locale.ROOT)
        // k6 goes through one proxy for http and https: NeoLoad's HTTPS proxy wins, then the HTTP one
        val host = httpsHost?.ifEmpty { null } ?: httpHost?.ifEmpty { null }
        val port = (if (httpsHost?.isNotEmpty() == true) httpsPort else httpPort) ?: 80
        val unsupported = when {
            manual == "false" && (!autoConfig.isNullOrEmpty() && autoConfig != "false" || autoDiscover) ->
                "configuration automatique (script PAC / détection) : k6 attend une adresse explicite"
            type != null && (type.contains("auto") || type.contains("pac")) -> "proxy de type « $type » : k6 attend une adresse explicite"
            host.isNullOrEmpty() -> "aucun hôte de proxy dans la configuration NeoLoad"
            else -> null
        }
        return ProxyConfig(name, host ?: "", port, login, null, exclusions, false, ProxyConfig.Source.NEOLOAD, unsupported, encrypted)
    }

    /** Java Properties escapes (`\:`, `\=`, `\\`, `\uXXXX`). */
    internal fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                val n = s[i + 1]
                when (n) {
                    'u' -> if (i + 5 < s.length) { sb.append(s.substring(i + 2, i + 6).toInt(16).toChar()); i += 6; continue }
                    't' -> sb.append('\t'); 'n' -> sb.append('\n'); 'r' -> sb.append('\r')
                    else -> sb.append(n)
                }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }
}

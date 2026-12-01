package com.neotys.k6.config

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * An HTTP proxy for the generated scripts. k6 (Go) knows no proxy option: it reads `HTTP_PROXY`,
 * `HTTPS_PROXY` and `NO_PROXY` in its environment, and its options can come from `K6_…` variables
 * (`K6_INSECURE_SKIP_TLS_VERIFY`). So the proxy lives in a separate file of the exported project,
 * `config/proxy.env` ([envFile]), applied by the launchers `run.sh` / `run.ps1` before `k6 run`; the
 * plugin applies the same file the same way for its own replays ([EnvFile]).
 *
 * The password is never written: the file holds `PROXY_USER` only, the launchers take `PROXY_PASSWORD`
 * from the environment (or ask for it), the plugin passes it in the process environment.
 */
data class ProxyConfig(
    val name: String,
    val host: String,
    val port: Int,
    val login: String? = null,
    val password: String? = null,
    /** Hosts reached directly, as NeoLoad writes them (`*.grdf.net`, `localhost`, `10.0.0.0/8`). */
    val exclusions: List<String> = emptyList(),
    /** `K6_INSECURE_SKIP_TLS_VERIFY=true`: a proxy that inspects TLS (Zscaler) without its CA in the system store. */
    val insecureTls: Boolean = false,
    val source: Source = Source.CUSTOM,
    /** Why k6 cannot use this proxy (PAC script, auto-detection), null when it can. */
    val unsupported: String? = null,
    /** NeoLoad proxy: the password as NeoLoad stores it (encrypted, `…$3`), decrypted by the GUI. */
    val encryptedPassword: String? = null,
) {
    enum class Source { NEOLOAD, CUSTOM }

    val url: String get() = "http://$host:$port"

    /** One line for logs and status bars, never the password. */
    fun describe(): String {
        val sb = StringBuilder()
        if (name.isNotBlank() && name != "$host:$port") sb.append(name).append(" : ")
        sb.append(host).append(':').append(port)
        if (!login.isNullOrBlank()) sb.append(" (login : ").append(login).append(')')
        if (exclusions.isNotEmpty()) sb.append(", ").append(exclusions.size).append(" exclusion(s)")
        if (insecureTls) sb.append(", TLS non vérifié")
        if (unsupported != null) sb.append(" — non supporté par k6 : ").append(unsupported)
        return sb.toString()
    }

    /** `NO_PROXY` value: localhost (k6's REST API, local servers) then the NeoLoad exclusions converted for Go. */
    fun noProxy(): String =
        (listOf("localhost", "127.0.0.1", "::1") + exclusions.mapNotNull { convertExclusion(it) }).distinct().joinToString(",")

    /** Content of `config/proxy.env`: comments on their own lines, no password. */
    fun envFile(): String = envFile(this)

    /** Variables for the k6 / Node process: the same result as the launchers reading [envFile]. */
    fun environment(): Map<String, String> = EnvFile.proxyEnvironment(EnvFile.parse(envFile()), password)

    companion object {
        const val FILE = "config/proxy.env"

        /** `*.grdf.net` → `.grdf.net` (Go matches the domain and its subdomains); a wildcard elsewhere cannot be expressed. */
        fun convertExclusion(s: String): String? {
            val t = s.trim().trim('"', '\'')
            if (t.isEmpty()) return null
            if (t == "*") return "*"
            val v = if (t.startsWith("*.")) t.substring(1) else t
            return if (v.contains('*')) null else v
        }

        /** `config/proxy.env` for [proxy], or the "no proxy" file when null. */
        fun envFile(proxy: ProxyConfig?): String {
            val sb = StringBuilder()
            sb.appendLine("# Proxy des scripts k6 — lu par run.sh / run.ps1 avant « k6 run » (jamais par les scripts eux-mêmes).")
            sb.appendLine("# Généré par neoload-to-k6. Un fichier par environnement est possible : copier ce fichier en")
            sb.appendLine("# config/recette.env et lancer « ./run.sh --env-file config/recette.env scripts/… ».")
            sb.appendLine()
            sb.appendLine("# Nom du proxy (information)")
            sb.appendLine("PROXY_NAME=${proxy?.name.orEmpty()}")
            sb.appendLine("# URL du proxy, vide = pas de proxy. k6 ne connaît que cette forme (pas de script PAC, pas de proxy système).")
            sb.appendLine("PROXY_URL=${proxy?.takeIf { it.unsupported == null }?.url.orEmpty()}")
            sb.appendLine("# Utilisateur du proxy (authentification Basic). Le mot de passe n'est jamais écrit ici :")
            sb.appendLine("# variable d'environnement PROXY_PASSWORD, demandée par le lanceur si elle manque.")
            sb.appendLine("PROXY_USER=${proxy?.login.orEmpty()}")
            sb.appendLine("# Hôtes joints sans proxy, séparés par des virgules (.grdf.net = le domaine et ses sous-domaines).")
            sb.appendLine("NO_PROXY=${proxy?.noProxy() ?: "localhost,127.0.0.1,::1"}")
            sb.appendLine("# true derrière un proxy qui inspecte le TLS (Zscaler) dont le certificat n'est pas reconnu par k6.")
            sb.appendLine("K6_INSECURE_SKIP_TLS_VERIFY=${proxy?.insecureTls ?: false}")
            if (proxy?.unsupported != null) {
                sb.appendLine()
                sb.appendLine("# Le proxy NeoLoad « ${proxy.name} » n'est pas utilisable par k6 : ${proxy.unsupported}.")
                sb.appendLine("# Renseigner PROXY_URL avec l'adresse explicite du proxy (http://hote:port).")
            }
            return sb.toString()
        }

        /** A [ProxyConfig] read back from a `config/proxy.env` (name, URL, user, exclusions; password from the environment). */
        fun fromEnvFile(vars: Map<String, String>, password: String? = null): ProxyConfig? {
            val url = vars["PROXY_URL"]?.trim().orEmpty()
            if (url.isEmpty()) return null
            val m = Regex("^(?:[a-z]+://)?(?:([^@/]*)@)?([^:/]+)(?::(\\d+))?/?$", RegexOption.IGNORE_CASE).find(url) ?: return null
            val userInfo = m.groupValues[1]
            val host = m.groupValues[2]
            val port = m.groupValues[3].toIntOrNull() ?: 80
            val login = vars["PROXY_USER"]?.trim()?.ifEmpty { null }
                ?: userInfo.substringBefore(':').ifEmpty { null }?.let { EnvFile.decode(it) }
            val pwd = password ?: userInfo.takeIf { it.contains(':') }?.substringAfter(':')?.let { EnvFile.decode(it) }
            val excl = vars["NO_PROXY"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() && it !in setOf("localhost", "127.0.0.1", "::1") }
                ?: emptyList()
            return ProxyConfig(vars["PROXY_NAME"]?.trim()?.ifEmpty { null } ?: "$host:$port", host, port, login, pwd, excl,
                vars["K6_INSECURE_SKIP_TLS_VERIFY"]?.trim().equals("true", true))
        }

        /** Reads [dir]/config/proxy.env, null when absent or without proxy. */
        fun readFrom(dir: Path, password: String? = null): ProxyConfig? {
            val f = dir.resolve(FILE)
            if (!Files.isRegularFile(f)) return null
            return fromEnvFile(EnvFile.read(f), password)
        }
    }
}

/**
 * `KEY=VALUE` files (`config/proxy.env`): read, and turned into the process environment exactly as the
 * launchers `run.sh` / `run.ps1` do it.
 */
object EnvFile {

    /** Lines `KEY=VALUE`; blank lines and `#` comments ignored; surrounding quotes removed. */
    fun parse(text: String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        text.removePrefix("﻿").lines().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val eq = line.indexOf('=')
            if (eq <= 0) return@forEach
            val key = line.substring(0, eq).trim().removePrefix("export ").trim()
            var value = line.substring(eq + 1).trim()
            if (value.length >= 2 && (value.startsWith("\"") && value.endsWith("\"") || value.startsWith("'") && value.endsWith("'"))) {
                value = value.substring(1, value.length - 1)
            }
            out[key] = value
        }
        return out
    }

    fun read(file: Path): LinkedHashMap<String, String> = parse(Files.readString(file))

    /**
     * Environment derived from the file's variables, like the launchers: `HTTP_PROXY` / `HTTPS_PROXY` (with
     * `PROXY_USER:PROXY_PASSWORD@` when a user is set), `NO_PROXY`, their lowercase twins (Node, npm, curl),
     * `K6_INSECURE_SKIP_TLS_VERIFY`. Empty when `PROXY_URL` is empty (apart from `NO_PROXY` / TLS if set).
     *
     * Without `PROXY_URL`, k6 keeps the proxy of its environment (`HTTPS_PROXY` set in Windows, e.g. Zscaler): its
     * `NO_PROXY` must then be kept too, merged with the file's, or the internal hosts it excludes (`.grdf.net`) would
     * be sent to that proxy ("Bad Gateway").
     */
    fun proxyEnvironment(vars: Map<String, String>, password: String?, inherited: Map<String, String> = System.getenv()): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val url = vars["PROXY_URL"]?.trim().orEmpty()
        if (url.isNotEmpty()) {
            val user = vars["PROXY_USER"]?.trim().orEmpty()
            val pwd = password ?: vars["PROXY_PASSWORD"]
            val auth = if (user.isNotEmpty()) encode(user) + ":" + encode(pwd.orEmpty()) + "@" else ""
            val proxy = if (auth.isEmpty()) url else url.replaceFirst(Regex("^([a-zA-Z]+://)"), "$1$auth")
                .let { if (it == url) auth + url else it }
            out["HTTP_PROXY"] = proxy
            out["HTTPS_PROXY"] = proxy
            out["http_proxy"] = proxy
            out["https_proxy"] = proxy
        }
        val own = vars["NO_PROXY"]?.trim().orEmpty()
        val kept = if (url.isEmpty()) (inherited["NO_PROXY"] ?: inherited["no_proxy"]).orEmpty().trim() else ""
        val noProxy = (own.split(',') + kept.split(',')).map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")
        if (noProxy.isNotEmpty()) { out["NO_PROXY"] = noProxy; out["no_proxy"] = noProxy }
        vars["K6_INSECURE_SKIP_TLS_VERIFY"]?.trim()?.takeIf { it.equals("true", true) }?.let { out["K6_INSECURE_SKIP_TLS_VERIFY"] = "true" }
        return out
    }

    /** Applies [file] (when it exists) to a process environment; [password] replaces `PROXY_PASSWORD`. Returns what was set. */
    fun applyTo(env: MutableMap<String, String>, file: Path, password: String?): Map<String, String> {
        if (!Files.isRegularFile(file)) return emptyMap()
        val vars = proxyEnvironment(read(file), password)
        env.putAll(vars)
        return vars
    }

    /** Percent-encoding of the user-info characters that break a URL, the same set as the launchers (`sed`). */
    fun encode(s: String): String = s.replace("%", "%25").replace("@", "%40").replace(":", "%3A").replace("/", "%2F")
        .replace("#", "%23").replace("?", "%3F").replace(" ", "%20")

    fun decode(s: String): String = runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    /** Values shown in a log: the proxy password is replaced. */
    fun mask(env: Map<String, String>): Map<String, String> = env.mapValues { (k, v) ->
        if (k.lowercase(Locale.ROOT).endsWith("_proxy")) v.replace(Regex("(://[^:@/]*:)[^@]*@"), "$1******@") else v
    }
}

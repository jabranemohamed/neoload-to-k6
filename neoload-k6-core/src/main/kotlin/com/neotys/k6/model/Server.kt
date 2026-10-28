package com.neotys.k6.model

/**
 * Represents a named server definition (base URL).
 */
data class Server(
    val name: String,
    val host: String,
    val scheme: String = "https",
    val port: Int? = null,
    val basicAuthentication: BasicAuthentication? = null,
    val ntlmAuthentication: NtlmAuthentication? = null,
) {
    /** Constructs the full base URL for this server. */
    fun toBaseUrl(): String {
        val portSuffix = when {
            port == null -> ""
            scheme == "https" && port == 443 -> ""
            scheme == "http" && port == 80 -> ""
            else -> ":$port"
        }
        return "$scheme://$host$portSuffix"
    }
}

data class BasicAuthentication(
    val login: String,
    val password: String,
    val realm: String? = null,
)

data class NtlmAuthentication(
    val login: String,
    val password: String,
    val domain: String? = null,
)

package com.neotys.k6.parser

import com.neotys.k6.model.BasicAuthentication
import com.neotys.k6.model.NtlmAuthentication
import com.neotys.k6.model.Server

/**
 * Parses server definitions from YAML maps.
 */
object ServerParser {

    @Suppress("UNCHECKED_CAST")
    fun parse(map: Map<String, Any?>, ctx: ParserContext): Server? {
        val name = map["name"] as? String
        val host = map["host"] as? String

        if (name == null || host == null) {
            ctx.warn("Server missing 'name' or 'host' field, skipping")
            return null
        }

        return Server(
            name = name,
            host = host,
            scheme = map["scheme"] as? String ?: map["protocol"] as? String ?: "https",
            port = (map["port"] as? Number)?.toInt(),
            basicAuthentication = (map["basic-authentication"] as? Map<*, *>)?.let { authMap ->
                BasicAuthentication(
                    login = (authMap["login"] ?: authMap["username"])?.toString() ?: "",
                    password = authMap["password"]?.toString() ?: "",
                    realm = authMap["realm"]?.toString(),
                )
            },
            ntlmAuthentication = (map["ntlm-authentication"] as? Map<*, *>)?.let { authMap ->
                NtlmAuthentication(
                    login = (authMap["login"] ?: authMap["username"])?.toString() ?: "",
                    password = authMap["password"]?.toString() ?: "",
                    domain = authMap["domain"]?.toString(),
                )
            },
        )
    }
}

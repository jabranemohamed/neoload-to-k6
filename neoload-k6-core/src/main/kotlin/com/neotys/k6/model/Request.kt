package com.neotys.k6.model

/**
 * Represents an HTTP request in a NeoLoad User Path.
 */
data class Request(
    val name: String? = null,
    val url: String,
    val server: String? = null,
    val method: HttpMethod = HttpMethod.GET,
    val headers: List<Header> = emptyList(),
    val body: String? = null,
    val bodyType: BodyType? = null,
    val followRedirects: Boolean = true,
    val timeout: Int? = null, // milliseconds
    val extractors: List<Extractor> = emptyList(),
    val assertions: List<Assertion> = emptyList(),
    val slaProfile: String? = null,
    /** NeoLoad redirect request (actionType 2): its URL is the Location of the previous response. */
    val followsRedirect: Boolean = false,
    /** HTTP status recorded by NeoLoad for this request (used to validate a replay). */
    val recordedStatus: Int? = null,
    /** Recorded response body file, relative to the project (`recorded-responses/res_…`). */
    val recordedResponseFile: String? = null,
    /** Recorded response status line and headers (CRLF separated). */
    val recordedResponseHeaders: String? = null,
    /** NeoLoad element uid (`http-action uid`), the key of NeoLoad's Check User Path results. */
    val uid: String? = null,
)

enum class HttpMethod {
    GET, POST, PUT, DELETE, HEAD, OPTIONS, TRACE, PATCH;

    companion object {
        fun fromString(value: String?): HttpMethod = when (value?.uppercase()) {
            "POST" -> POST
            "PUT" -> PUT
            "DELETE" -> DELETE
            "HEAD" -> HEAD
            "OPTIONS" -> OPTIONS
            "TRACE" -> TRACE
            "PATCH" -> PATCH
            else -> GET
        }
    }
}

enum class BodyType {
    JSON,
    FORM_URLENCODED,
    MULTIPART,
    TEXT,
    XML,
    BINARY;

    companion object {
        fun fromContentType(contentType: String?): BodyType? = when {
            contentType == null -> null
            contentType.contains("json", ignoreCase = true) -> JSON
            contentType.contains("x-www-form-urlencoded", ignoreCase = true) -> FORM_URLENCODED
            contentType.contains("multipart", ignoreCase = true) -> MULTIPART
            contentType.contains("xml", ignoreCase = true) -> XML
            contentType.contains("octet-stream", ignoreCase = true) -> BINARY
            else -> TEXT
        }
    }
}

data class Header(
    val name: String,
    val value: String?,
)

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
    /**
     * Form parameters of a form POST/PUT/PATCH (NeoLoad `postType="1"`), in order. When not empty, the k6
     * body is built from them (names and values URL-encoded as NeoLoad does) ; [body] keeps the raw
     * `name=value&…` string for the variable audit and the other generators.
     */
    val formParams: List<FormParam> = emptyList(),
    /**
     * For a NeoLoad redirect request ([followsRedirect]): uid of the request whose response redirects to it
     * (`refererUid`). It is usually the request just before, but the browser may have sent other requests in
     * between when the page was recorded.
     */
    val redirectOfUid: String? = null,
    /**
     * Recorded raw form of a form request that is replayed from its [formParams] (`binaryPostContentBase64`):
     * the values of the recording, URL-encoded. Never replayed by an export ; the correlation with Claude
     * shows it as the recorded request and starts from it when the NeoLoad extractors are removed.
     */
    val recordedBody: String? = null,
)

/** A NeoLoad form parameter: [value] may hold `${variables}` ; NeoLoad URL-encodes name and value when asked to. */
data class FormParam(
    val name: String,
    val value: String,
    val encodeName: Boolean = true,
    val encodeValue: Boolean = true,
    /** Between name and value: `=`, or nothing for a parameter that NeoLoad sends as a name only. */
    val separator: String = "=",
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

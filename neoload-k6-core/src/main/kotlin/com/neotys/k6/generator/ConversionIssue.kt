package com.neotys.k6.generator

/**
 * A problem found while converting one NeoLoad element, attached to that element
 * (kind + display name as shown in the NeoLoad tree / source map) so a GUI can flag it.
 */
data class ConversionIssue(
    val level: IssueLevel,
    val message: String,
    /** Source-map kind of the element (request, javascript, kafka...), null = whole User Path. */
    val stepKind: String? = null,
    /** Display name of the element (same as the source-map node name). */
    val stepName: String? = null,
    /** NeoLoad variable concerned, if any. */
    val variable: String? = null,
    /** 0-based index of this element among the elements with the same kind and name, in User Path order. */
    val occurrence: Int = 0,
) {
    override fun toString(): String =
        (if (stepName != null) "$stepName: " else "") + message
}

enum class IssueLevel {
    /** Not converted: the generated code cannot work as NeoLoad does (unresolved variable, extractor not converted). */
    ERROR,
    /** Converted with a difference worth checking. */
    WARNING,
}

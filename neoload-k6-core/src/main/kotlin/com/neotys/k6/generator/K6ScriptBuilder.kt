package com.neotys.k6.generator

/**
 * Builder utility for generating formatted K6 JavaScript code.
 * Manages indentation levels and provides convenience methods for
 * common code patterns (blocks, comments, empty lines).
 */
class K6ScriptBuilder {

    private val lines = mutableListOf<String>()
    private var indentLevel = 0
    private val indentStr = "  " // 2-space indent

    fun line(code: String = ""): K6ScriptBuilder {
        if (code.isEmpty()) {
            lines.add("")
        } else {
            lines.add("${indent()}$code")
        }
        return this
    }

    fun emptyLine(): K6ScriptBuilder = line()

    fun comment(text: String): K6ScriptBuilder {
        lines.add("${indent()}// $text")
        return this
    }

    fun blockComment(vararg texts: String): K6ScriptBuilder {
        lines.add("${indent()}/**")
        for (text in texts) {
            lines.add("${indent()} * $text")
        }
        lines.add("${indent()} */")
        return this
    }

    /**
     * Opens a block with a header line (e.g., "if (condition) {")
     * and increases indentation.
     */
    fun openBlock(header: String): K6ScriptBuilder {
        line("$header {")
        indentLevel++
        return this
    }

    /**
     * Closes a block with "}" and optional suffix (e.g., ");").
     */
    fun closeBlock(suffix: String = ""): K6ScriptBuilder {
        indentLevel--
        line("}$suffix")
        return this
    }

    /**
     * Closes the current block and opens the next one on the same line (e.g., "} finally {", "} else {").
     */
    fun nextBlock(header: String): K6ScriptBuilder {
        indentLevel--
        line("} $header {")
        indentLevel++
        return this
    }

    /**
     * Convenience for opening and closing a block inline.
     */
    inline fun block(header: String, suffix: String = "", content: K6ScriptBuilder.() -> Unit): K6ScriptBuilder {
        openBlock(header)
        content()
        closeBlock(suffix)
        return this
    }

    fun indent(): String = indentStr.repeat(indentLevel)

    /**
     * Appends raw lines without adding indentation.
     */
    fun raw(code: String): K6ScriptBuilder {
        lines.add(code)
        return this
    }

    /**
     * Appends all lines from another builder.
     */
    fun append(other: K6ScriptBuilder): K6ScriptBuilder {
        lines.addAll(other.lines)
        return this
    }

    /** Number of lines written so far (the index of the next line). */
    fun lineCount(): Int = lines.size

    /** Replaces the line at [index] (0-based, as returned by [lineCount] before writing it), without indentation. */
    fun replaceLine(index: Int, text: String): K6ScriptBuilder {
        lines[index] = text
        return this
    }

    fun build(): String = lines.joinToString("\n")

    override fun toString(): String = build()
}

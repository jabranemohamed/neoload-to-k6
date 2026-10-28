package com.neotys.k6.generator

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * One NeoLoad element (section, transaction, request, delay, loop, ...) mapped to the
 * range of lines it produced in the generated K6 script. Lines are 1-based and inclusive.
 *
 * Nodes form a tree that mirrors the NeoLoad User Path structure, so a GUI can show
 * the NeoLoad element tree next to the K6 script and highlight the code of any element.
 */
class SourceNode(
    val kind: String,
    val name: String,
    var startLine: Int,
    var endLine: Int,
    val children: MutableList<SourceNode> = mutableListOf(),
    var parent: SourceNode? = null,
    /** Secondary info shown next to the name (e.g. "POST /api/login", "1500ms", "x 2"). */
    val detail: String? = null,
) {
    fun contains(line: Int): Boolean = line in startLine..endLine

    /** Deepest node of this subtree covering [line], or null if this node does not cover it. */
    fun deepestAt(line: Int): SourceNode? {
        if (!contains(line)) return null
        for (child in children) {
            child.deepestAt(line)?.let { return it }
        }
        return this
    }

    /** Names from the root of the tree down to this node. */
    fun namePath(): List<String> {
        val path = mutableListOf<String>()
        var n: SourceNode? = this
        while (n != null) {
            path.add(0, n.name)
            n = n.parent
        }
        return path
    }

    override fun toString(): String = "$kind:$name[$startLine-$endLine]"
}

/**
 * Comment markers inserted by the generator (only when source mapping is requested)
 * around the code of every NeoLoad element. They are plain JS comments, so the
 * [ScriptOptimizer] ignores them, and [SourceMapExtractor] strips them afterwards.
 */
object SourceMapMarkers {
    const val BEGIN = "// @nl:begin:"
    const val END = "// @nl:end"

    fun begin(kind: String, name: String, detail: String? = null): String =
        BEGIN + kind + ":" + URLEncoder.encode(name, "UTF-8") +
            (if (detail.isNullOrEmpty()) "" else ":" + URLEncoder.encode(detail, "UTF-8"))

    fun end(): String = END
}

/**
 * Parses the marker comments of a generated script, builds the [SourceNode] tree and
 * returns the script without the marker lines (line numbers refer to that clean script).
 */
object SourceMapExtractor {

    data class Result(val content: String, val nodes: List<SourceNode>)

    fun extract(content: String): Result {
        val output = ArrayList<String>()
        val roots = mutableListOf<SourceNode>()
        val stack = ArrayDeque<SourceNode>()

        for (rawLine in content.split("\n")) {
            val trimmed = rawLine.trim()
            when {
                trimmed.startsWith(SourceMapMarkers.BEGIN) -> {
                    val parts = trimmed.removePrefix(SourceMapMarkers.BEGIN).split(":")
                    val kind = parts[0]
                    val name = if (parts.size > 1) URLDecoder.decode(parts[1], "UTF-8") else ""
                    val detail = if (parts.size > 2) URLDecoder.decode(parts[2], "UTF-8") else null
                    val node = SourceNode(kind, name, output.size + 1, output.size + 1, detail = detail)
                    val parent = stack.lastOrNull()
                    if (parent != null) {
                        node.parent = parent
                        parent.children.add(node)
                    } else {
                        roots.add(node)
                    }
                    stack.addLast(node)
                }
                trimmed == SourceMapMarkers.END -> {
                    val node = stack.removeLastOrNull()
                    if (node != null) {
                        node.endLine = maxOf(node.startLine, output.size)
                    }
                }
                else -> output.add(rawLine)
            }
        }

        // Unbalanced markers (should not happen): close whatever is left
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            node.endLine = maxOf(node.startLine, output.size)
        }

        return Result(output.joinToString("\n"), roots)
    }
}

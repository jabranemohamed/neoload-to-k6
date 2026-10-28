package com.neotys.k6.parser

import java.nio.file.Path

/**
 * Shared context during YAML parsing. Accumulates warnings and tracks
 * the current parsing location for error messages.
 */
class ParserContext(
    val projectDir: Path,
    val warnings: MutableList<ParserWarning> = mutableListOf(),
) {
    private val locationStack = ArrayDeque<String>()

    /** Elements skipped because they are disabled in NeoLoad (enabled="false"). */
    var disabledElements: Int = 0

    fun pushLocation(location: String) {
        locationStack.addLast(location)
    }

    fun popLocation() {
        if (locationStack.isNotEmpty()) locationStack.removeLast()
    }

    fun currentLocation(): String = locationStack.joinToString(" > ")

    fun warn(message: String) {
        warnings.add(ParserWarning(currentLocation(), message))
    }

    inline fun <T> withLocation(location: String, block: () -> T): T {
        pushLocation(location)
        try {
            return block()
        } finally {
            popLocation()
        }
    }
}

data class ParserWarning(
    val location: String,
    val message: String,
)

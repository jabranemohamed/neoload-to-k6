package com.neotys.k6.model

/**
 * Sealed interface for NeoLoad variables.
 * Five types are supported in NeoLoad as-code format.
 */
sealed interface Variable {
    val name: String
    val description: String?
    val changePolicy: ChangePolicy
    val scope: VariableScope
}

data class ConstantVariable(
    override val name: String,
    val value: String,
    override val description: String? = null,
    override val changePolicy: ChangePolicy = ChangePolicy.EACH_ITERATION,
    override val scope: VariableScope = VariableScope.GLOBAL,
) : Variable

data class FileVariable(
    override val name: String,
    val path: String,
    val columnNames: List<String> = emptyList(),
    val delimiter: String = ",",
    val isFirstLineHeader: Boolean = true,
    val startFromLine: Int = 1,
    val order: FileOrder = FileOrder.SEQUENTIAL,
    override val description: String? = null,
    override val changePolicy: ChangePolicy = ChangePolicy.EACH_ITERATION,
    override val scope: VariableScope = VariableScope.GLOBAL,
) : Variable

/**
 * NeoLoad "List" variable: an inline table of values (columns + rows) stored in the project
 * instead of a CSV file. Generated like a file variable, with the rows embedded in the script.
 */
data class ListVariable(
    override val name: String,
    val columnNames: List<String> = emptyList(),
    val rows: List<List<String>> = emptyList(),
    val order: FileOrder = FileOrder.SEQUENTIAL,
    override val description: String? = null,
    override val changePolicy: ChangePolicy = ChangePolicy.EACH_ITERATION,
    override val scope: VariableScope = VariableScope.GLOBAL,
) : Variable

data class CounterVariable(
    override val name: String,
    val start: Int = 1,
    val end: Int = Int.MAX_VALUE,
    val increment: Int = 1,
    override val description: String? = null,
    override val changePolicy: ChangePolicy = ChangePolicy.EACH_ITERATION,
    override val scope: VariableScope = VariableScope.GLOBAL,
) : Variable

data class RandomNumberVariable(
    override val name: String,
    val min: Int = 0,
    val max: Int = 100,
    val predictable: Boolean = false,
    override val description: String? = null,
    override val changePolicy: ChangePolicy = ChangePolicy.EACH_USE,
    override val scope: VariableScope = VariableScope.GLOBAL,
) : Variable

/**
 * NeoLoad "Password" variable: its value is encrypted in the project and is never exported.
 * The script reads it from the environment variable [envName] at run time (`--env` or the process
 * environment) and stops with an explicit message when it is missing.
 */
data class PasswordVariable(
    override val name: String,
    override val description: String? = null,
    override val changePolicy: ChangePolicy = ChangePolicy.EACH_ITERATION,
    override val scope: VariableScope = VariableScope.GLOBAL,
) : Variable {
    val envName: String get() = envNameOf(name)

    companion object {
        fun envNameOf(name: String): String = name.uppercase().replace(Regex("[^A-Z0-9]"), "_")

        /** Prefix of the error thrown by a script whose password variable is missing (read by the K6 tools). */
        const val MISSING_MARKER = "NL_SECRET_MISSING:"
    }
}

data class JavaScriptVariable(
    override val name: String,
    val script: String,
    override val description: String? = null,
    override val changePolicy: ChangePolicy = ChangePolicy.EACH_USE,
    override val scope: VariableScope = VariableScope.GLOBAL,
) : Variable

enum class ChangePolicy {
    EACH_USE,
    EACH_REQUEST,
    EACH_PAGE,
    EACH_ITERATION,
    EACH_USER;

    companion object {
        fun fromString(value: String?): ChangePolicy = when (value?.lowercase()?.replace(" ", "_")) {
            "each_use" -> EACH_USE
            "each_request" -> EACH_REQUEST
            "each_page" -> EACH_PAGE
            "each_iteration" -> EACH_ITERATION
            "each_user" -> EACH_USER
            else -> EACH_ITERATION
        }
    }
}

enum class VariableScope {
    GLOBAL, LOCAL, UNIQUE;

    companion object {
        fun fromString(value: String?): VariableScope = when (value?.lowercase()) {
            "local" -> LOCAL
            "unique" -> UNIQUE
            else -> GLOBAL
        }
    }
}

enum class FileOrder {
    SEQUENTIAL, RANDOM, ANY;

    companion object {
        fun fromString(value: String?): FileOrder = when (value?.lowercase()) {
            "random" -> RANDOM
            "any" -> ANY
            else -> SEQUENTIAL
        }
    }
}

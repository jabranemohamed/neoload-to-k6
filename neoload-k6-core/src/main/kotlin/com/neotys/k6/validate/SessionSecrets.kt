package com.neotys.k6.validate

import com.neotys.k6.model.PasswordVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.extension
import kotlin.io.path.isDirectory

/**
 * Values of the NeoLoad password variables typed by the user for the K6 replays of this NeoLoad session.
 *
 * They are kept in memory only (never written to the preferences, the export or a log) and given to k6
 * through the environment of its process: never on the command line (visible in the process list and
 * echoed in the replay log). A script reads them with `__ENV.<NAME>` (see [PasswordVariable]).
 */
object SessionSecrets {
    private val values = ConcurrentHashMap<String, String>()
    private val MISSING = Regex(Regex.escape(PasswordVariable.MISSING_MARKER) + "([A-Za-z0-9_]+)")

    @JvmStatic
    fun put(name: String, value: String) {
        if (value.isEmpty()) values.remove(name) else values[name] = value
    }

    /** True when the value is known: typed in this session or set in the environment of NeoLoad. */
    @JvmStatic
    fun isKnown(name: String): Boolean = values.containsKey(name) || !System.getenv(name).isNullOrEmpty()

    @JvmStatic
    fun forget(name: String) { values.remove(name) }

    /** Values to add to the environment of a k6 process. */
    @JvmStatic
    fun environment(): Map<String, String> = HashMap(values)

    /** Environment variable of a password missing at run time, read from a k6 log (null: none). */
    @JvmStatic
    fun missingIn(log: String?): String? = log?.let { MISSING.find(it)?.groupValues?.get(1) }

    /** Environment variables of the password variables used by the scripts of an export (scripts/ and scenarios/). */
    @JvmStatic
    fun requiredIn(exportDir: Path): List<String> {
        val found = linkedSetOf<String>()
        for (sub in listOf("scripts", "scenarios", ".")) {
            val dir = exportDir.resolve(sub)
            if (!dir.isDirectory()) continue
            Files.list(dir).use { files ->
                files.filter { it.extension == "js" }.forEach { f ->
                    runCatching { Files.readString(f) }.getOrNull()?.let { text -> MISSING.findAll(text).forEach { found += it.groupValues[1] } }
                }
            }
        }
        return found.toList()
    }
}

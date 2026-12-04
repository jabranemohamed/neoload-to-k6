package com.neotys.k6.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File

/**
 * The models Claude Code may use with the signed-in account, to propose them in the windows of the plugin.
 *
 * Claude Code keeps what the account is entitled to in `~/.claude.json` (only these keys are read, never the
 * account or token fields): `modelAccessCache` (`[{apiName, entitled}]`), `orgModelDefaultCache` (the
 * organisation's default model, e.g. `claude-sonnet-5-5` for GRDF) and `additionalModelOptionsCache`. An
 * `availableModels` list of the managed settings (IT department) or of `~/.claude/settings.json` restricts them.
 * Without any of these (Claude Code never started), the aliases `sonnet`, `opus`, `haiku` are proposed.
 */
object ClaudeCodeModels {

    /** A model to propose: [id] is given to `claude --model`, [label] is shown (« Sonnet 5.5 »). */
    data class Model(val id: String, val label: String, val isDefault: Boolean = false)

    data class Available(
        val models: List<Model>,
        /** Default model of the organisation (used when no model is chosen), null if unknown. */
        val orgDefault: String?,
        /** Where the list comes from, for the tooltip. */
        val source: String,
    )

    private val mapper = ObjectMapper()
    private val FAMILY = Regex("""claude-(opus|sonnet|haiku|fable)-(\d+)(?:-(\d{1,2}))?(?:-(\d{8}))?""")
    private val RANK = mapOf("opus" to 0, "sonnet" to 1, "haiku" to 2, "fable" to 3)

    /** Reads the models of the signed-in account from [home] (the user's home folder). */
    @JvmStatic
    @JvmOverloads
    fun available(home: File = File(System.getProperty("user.home")), managedSettings: List<File> = managedSettingsFiles()): Available {
        val config = read(File(home, ".claude.json"))
        val orgDefault = config?.path("orgModelDefaultCache")?.path("name")?.asText("")?.ifEmpty { null }
        val entitled = LinkedHashSet<String>()
        config?.path("modelAccessCache")?.forEach { m ->
            val id = m.path("apiName").asText("")
            // "-claude-ai" variants are those of the claude.ai web app, not usable by Claude Code
            if (m.path("entitled").asBoolean(false) && id.isNotEmpty() && !id.endsWith("-claude-ai")) entitled += id
        }
        // extra options offered by Claude Code ("claude-fable-5-2[1m]"), when the account may use their model
        config?.path("additionalModelOptionsCache")?.let { opts ->
            (if (opts.isArray) opts.toList() else listOf(opts)).forEach { o ->
                val v = o.path("value").asText("")
                val base = v.substringBefore('[')
                if (base.isNotEmpty() && (base in entitled || config.path("modelAccessCache").none { it.path("apiName").asText() == base })) entitled += base
            }
        }
        // an allow-list of the settings (managed first) restricts the choice
        val allowed = (managedSettings + File(home, ".claude/settings.json")).firstNotNullOfOrNull { f ->
            read(f)?.path("availableModels")?.takeIf { it.isArray && it.size() > 0 }?.map { it.asText() }
        }
        var ids: List<String> = entitled.toList()
        var source = "modèles autorisés du compte (~/.claude.json)"
        if (allowed != null) {
            ids = if (ids.isEmpty()) allowed else ids.filter { id -> allowed.any { a -> matches(id, a) } }.ifEmpty { allowed }
            source = "availableModels des réglages de Claude Code"
        }
        if (ids.isEmpty()) {
            return Available(listOf(Model("sonnet", "Sonnet (alias)"), Model("opus", "Opus (alias)"), Model("haiku", "Haiku (alias)")),
                orgDefault, "alias de Claude Code (liste du compte inconnue : lancez Claude Code une fois)")
        }
        val sorted = ids.distinct().sortedWith(compareBy<String>({ if (it == orgDefault) 0 else 1 }, { rank(it) }, { -versionOf(it) }, { it }))
        return Available(sorted.map { Model(it, labelOf(it), it == orgDefault) }, orgDefault, source)
    }

    /** « Sonnet 5.5 » for claude-sonnet-5-5, « Haiku 4.5 » for claude-haiku-4-5-20251001; the id itself otherwise. */
    @JvmStatic
    fun labelOf(id: String): String {
        val m = FAMILY.matchEntire(id) ?: return id
        val family = m.groupValues[1].replaceFirstChar { it.uppercase() }
        val minor = m.groupValues[3]
        return family + " " + m.groupValues[2] + (if (minor.isNotEmpty()) ".$minor" else "")
    }

    /** Managed settings of Claude Code (deployed by the IT department), per platform. */
    @JvmStatic
    fun managedSettingsFiles(): List<File> {
        val os = System.getProperty("os.name").lowercase()
        return when {
            os.contains("win") -> listOf(File("C:\\Program Files\\ClaudeCode\\managed-settings.json"), File("C:\\ProgramData\\ClaudeCode\\managed-settings.json"))
            os.contains("mac") -> listOf(File("/Library/Application Support/ClaudeCode/managed-settings.json"))
            else -> listOf(File("/etc/claude-code/managed-settings.json"))
        }
    }

    private fun matches(id: String, allowed: String): Boolean =
        id == allowed || id.startsWith("$allowed-") || (allowed in RANK && id.startsWith("claude-$allowed-"))

    private fun rank(id: String): Int = FAMILY.matchEntire(id)?.let { RANK[it.groupValues[1]] } ?: 9

    private fun versionOf(id: String): Int {
        val m = FAMILY.matchEntire(id) ?: return 0
        return m.groupValues[2].toInt() * 100 + (m.groupValues[3].toIntOrNull() ?: 0)
    }

    private fun read(f: File): JsonNode? = if (!f.isFile) null else runCatching { mapper.readTree(f) }.getOrNull()
}

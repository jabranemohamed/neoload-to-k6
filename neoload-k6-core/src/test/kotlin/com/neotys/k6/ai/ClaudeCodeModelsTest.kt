package com.neotys.k6.ai

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Claude Code installed by the Claude desktop application, and the models of the signed-in account. */
class ClaudeCodeModelsTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `the models proposed are the ones the account is entitled to, the organisation default first`() {
        val home = tempDir.resolve("home").toFile().apply { mkdirs() }
        File(home, ".claude.json").writeText("""
            {"userID":"secret-not-read","oauthAccount":{"emailAddress":"x@y"},
             "modelAccessCache":[
               {"apiName":"claude-haiku-4-5-20251001","entitled":true},
               {"apiName":"claude-haiku-5-5","entitled":true},
               {"apiName":"claude-opus-4-1-20250805-claude-ai","entitled":true},
               {"apiName":"claude-opus-5-5","entitled":true},
               {"apiName":"claude-sonnet-5-5","entitled":true},
               {"apiName":"claude-fable-5-2","entitled":false},
               {"apiName":"claude-opus-4-8","entitled":false}],
             "orgModelDefaultCache":{"name":"claude-sonnet-5-5"},
             "additionalModelOptionsCache":{"value":"claude-fable-5-2[1m]","label":"Fable"}}
        """.trimIndent())
        val a = ClaudeCodeModels.available(home, emptyList())
        assertThat(a.orgDefault).isEqualTo("claude-sonnet-5-5")
        // the claude.ai-only variant and the models not entitled (Fable offered but refused) are left out
        assertThat(a.models.map { it.id }).containsExactly("claude-sonnet-5-5", "claude-opus-5-5", "claude-haiku-5-5", "claude-haiku-4-5-20251001")
        assertThat(a.models.map { it.label }).containsExactly("Sonnet 5.5", "Opus 5.5", "Haiku 5.5", "Haiku 4.5")
        assertThat(a.models.first().isDefault).isTrue()
    }

    @Test
    fun `an availableModels list of the managed settings restricts the choice`() {
        val home = tempDir.resolve("home2").toFile().apply { mkdirs() }
        File(home, ".claude.json").writeText("""{"modelAccessCache":[{"apiName":"claude-opus-5-5","entitled":true},{"apiName":"claude-sonnet-5-5","entitled":true}]}""")
        val managed = tempDir.resolve("managed-settings.json").toFile()
        managed.writeText("""{"availableModels":["sonnet"]}""")
        assertThat(ClaudeCodeModels.available(home, listOf(managed)).models.map { it.id }).containsExactly("claude-sonnet-5-5")
    }

    @Test
    fun `without Claude Code configuration the aliases are proposed`() {
        val a = ClaudeCodeModels.available(tempDir.resolve("empty").toFile(), emptyList())
        assertThat(a.models.map { it.id }).containsExactly("sonnet", "opus", "haiku")
        assertThat(a.orgDefault).isNull()
    }

    @Test
    fun `the Claude Code of the desktop application is found, newest version first`() {
        val base = tempDir.resolve("Claude/claude-code")
        for ((version, hash) in listOf("2.1.99" to "aaa", "2.1.330" to "9424831ad51c", "2.0.5" to "bbb")) {
            val dir = base.resolve(version).resolve(hash)
            Files.createDirectories(dir)
            Files.writeString(dir.resolve("claude.exe"), "x")
        }
        val found = ClaudeCodeLocator.desktopBundled(base.toFile(), "claude.exe")
        assertThat(found).isNotNull()
        assertThat(found!!.replace('\\', '/')).endsWith("Claude/claude-code/2.1.330/9424831ad51c/claude.exe")
        assertThat(ClaudeCodeLocator.isDesktopBundled(found)).isTrue()
        assertThat(ClaudeCodeLocator.desktopBundled(tempDir.resolve("none").toFile(), "claude.exe")).isNull()
    }
}

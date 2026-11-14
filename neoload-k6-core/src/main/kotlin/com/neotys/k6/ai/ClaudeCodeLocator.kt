package com.neotys.k6.ai

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Finds the Claude Code command line on macOS, Linux and Windows: configured path, `CLAUDE_CODE_PATH`,
 * PATH entries, the usual install locations (native installer, Homebrew, npm), and on macOS/Linux a
 * login shell (GUI apps such as NeoLoad do not inherit the terminal PATH).
 */
object ClaudeCodeLocator {

    @JvmStatic
    fun find(configured: String?): String? {
        val windows = System.getProperty("os.name").lowercase().contains("win")
        val home = System.getProperty("user.home")
        // Windows: only launchable files (the extensionless "claude" next to claude.cmd is a shell script)
        val names = if (windows) listOf("claude.exe", "claude.cmd") else listOf("claude")
        val candidates = mutableListOf<String>()
        configured?.takeIf { it.isNotBlank() }?.let { candidates += it }
        System.getenv("CLAUDE_CODE_PATH")?.let { candidates += it }
        System.getenv("PATH")?.split(File.pathSeparator)?.forEach { dir -> names.forEach { candidates += File(dir, it).path } }
        if (!windows) candidates += listOf("$home/.local/bin/claude", "$home/.claude/local/claude", "/opt/homebrew/bin/claude",
            "/usr/local/bin/claude", "$home/.npm-global/bin/claude", "$home/.volta/bin/claude", "/usr/bin/claude")
        if (windows) {
            val appData = System.getenv("APPDATA") ?: "$home\\AppData\\Roaming"
            val local = System.getenv("LOCALAPPDATA") ?: "$home\\AppData\\Local"
            // not %LOCALAPPDATA%\AnthropicClaude\claude.exe: that is the Claude Desktop application, not Claude Code
            candidates += listOf("$home\\.local\\bin\\claude.exe", "$appData\\npm\\claude.cmd", "$local\\Programs\\claude\\claude.exe")
        }
        fun launchable(f: File) = if (windows) f.name.lowercase().let { n -> n.endsWith(".exe") || n.endsWith(".cmd") || n.endsWith(".bat") }
            else f.canExecute()
        candidates.firstOrNull { File(it).isFile && launchable(File(it)) }?.let { return it }
        if (!windows) runCatching {
            val p = ProcessBuilder("/bin/sh", "-lc", "command -v claude").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim().lines().lastOrNull().orEmpty()
            if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0 && File(out).canExecute()) return out
        }
        return null
    }

    /** "2.1.312 (Claude Code)", or null when the command does not answer. */
    @JvmStatic
    fun version(path: String): String? = runCatching {
        val lower = path.lowercase()
        val cmd = if (lower.endsWith(".cmd") || lower.endsWith(".bat")) listOf("cmd", "/c", path, "--version") else listOf(path, "--version")
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        if (p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0) out.lines().firstOrNull() else null
    }.getOrNull()
}

package com.neotys.k6.ai

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Finds the Claude Code command line on macOS, Linux and Windows: configured path, `CLAUDE_CODE_PATH`,
 * PATH entries, the usual install locations (native installer, Homebrew, npm), on macOS/Linux a
 * login shell (GUI apps such as NeoLoad do not inherit the terminal PATH), then the Claude Code that the
 * Claude desktop application installs for its « Code » tab (`%APPDATA%\Claude\claude-code\<version>\…\claude.exe`
 * on Windows: the one of a company workstation where Claude is deployed by the IT department, without the CLI).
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
        // last: the Claude Code of the Claude desktop application (newest version it installed)
        for (base in desktopBases(windows, home)) {
            desktopBundled(base, if (windows) "claude.exe" else "claude")?.let { return it }
        }
        return null
    }

    /** Folders where the Claude desktop application keeps the Claude Code versions it installs for its Code tab. */
    private fun desktopBases(windows: Boolean, home: String): List<File> {
        val mac = System.getProperty("os.name").lowercase().contains("mac")
        return when {
            windows -> {
                val appData = System.getenv("APPDATA") ?: "$home\\AppData\\Roaming"
                val local = System.getenv("LOCALAPPDATA") ?: "$home\\AppData\\Local"
                // the Store / company package (MSIX) may redirect %APPDATA% to its own LocalCache folder
                val packaged = File(local, "Packages").listFiles { f -> f.isDirectory && f.name.startsWith("Claude_") }
                    ?.map { File(it, "LocalCache\\Roaming\\Claude\\claude-code") } ?: emptyList()
                listOf(File(appData, "Claude\\claude-code")) + packaged
            }
            mac -> listOf(File(home, "Library/Application Support/Claude/claude-code"))
            else -> listOf(File(home, ".config/Claude/claude-code"))
        }
    }

    /**
     * The newest `<version>/…/<exe>` under [base] (`claude-code/2.1.330/9424831ad51c/claude.exe`), or null.
     * Versions are compared numerically (2.1.330 > 2.1.99); the executable is searched two levels deep at most.
     */
    @JvmStatic
    fun desktopBundled(base: File, exe: String): String? {
        val versions = base.listFiles { f -> f.isDirectory && f.name.firstOrNull()?.isDigit() == true } ?: return null
        for (v in versions.sortedWith(compareByDescending<File> { versionKey(it.name) }.thenByDescending { it.lastModified() })) {
            val direct = File(v, exe)
            if (direct.isFile) return direct.path
            val nested = v.listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() }
                ?.map { File(it, exe) }?.firstOrNull { it.isFile }
            if (nested != null) return nested.path
        }
        return null
    }

    /** "2.1.330" → comparable key (each number on 6 digits). */
    private fun versionKey(name: String): String =
        name.split('.', '-').map { part -> part.takeWhile { it.isDigit() }.ifEmpty { "0" }.padStart(6, '0') }.joinToString(".")

    /** Sign-in state of a Claude Code command (`claude auth status --json`); [method]: claude.ai, console, none… */
    data class AuthStatus(val loggedIn: Boolean, val method: String?, val expiresAt: String?)

    /**
     * `claude auth status --json`, without any request to Claude. The Claude Code of the desktop application is signed
     * in by the application only while it runs it: launched by NeoLoad it uses its own sign-in (`claude auth login`),
     * which may be missing or expired. Null when the command does not know `auth status` (older Claude Code).
     */
    @JvmStatic
    fun authStatus(path: String): AuthStatus? = runCatching {
        val lower = path.lowercase()
        val args = listOf("auth", "status", "--json")
        val cmd = if (lower.endsWith(".cmd") || lower.endsWith(".bat")) listOf("cmd", "/c", path) + args else listOf(path) + args
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); return@runCatching null }
        val json = out.substring(out.indexOf('{').takeIf { it >= 0 } ?: return@runCatching null)
        val n = com.fasterxml.jackson.databind.ObjectMapper().readTree(json)
        if (!n.has("loggedIn")) null
        else AuthStatus(n.path("loggedIn").asBoolean(false), n.path("authMethod").asText("").ifEmpty { null },
            n.get("loginExpiresAt")?.takeUnless { it.isNull }?.asText())
    }.getOrNull()

    /** Command that opens a console where the user signs Claude Code in to their account (`claude auth login`). */
    @JvmStatic
    fun loginCommand(path: String): List<String> {
        val windows = System.getProperty("os.name").lowercase().contains("win")
        val mac = System.getProperty("os.name").lowercase().contains("mac")
        return when {
            // `start "title"`: the quoted title is passed as is; cmd /k keeps the console open after the sign-in
            windows -> listOf("cmd", "/c", "start", "\"Claude Code\"", "cmd", "/k", path, "auth", "login")
            mac -> listOf("osascript", "-e", "tell application \"Terminal\" to do script \"'${path.replace("'", "'\\''")}' auth login\"")
            else -> listOf("x-terminal-emulator", "-e", path, "auth", "login")
        }
    }

    /** True when [path] is the Claude Code installed by the Claude desktop application (shown as such). */
    @JvmStatic
    fun isDesktopBundled(path: String): Boolean = path.replace('\\', '/').contains("/Claude/claude-code/")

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

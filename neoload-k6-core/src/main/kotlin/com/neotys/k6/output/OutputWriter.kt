package com.neotys.k6.output

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * Writes generated files to the output directory.
 */
class OutputWriter(private val outputDir: Path) {

    init {
        outputDir.createDirectories()
    }

    fun writeScript(fileName: String, content: String) {
        val scriptsDir = outputDir.resolve("scripts")
        scriptsDir.createDirectories()
        scriptsDir.resolve(fileName).writeText(content)
    }

    fun writeLib(fileName: String, content: String) {
        val libDir = outputDir.resolve("lib")
        libDir.createDirectories()
        libDir.resolve(fileName).writeText(content)
    }

    fun writeData(fileName: String, content: String) {
        val dataDir = outputDir.resolve("data")
        dataDir.createDirectories()
        dataDir.resolve(fileName).writeText(content)
    }

    fun writeScenario(fileName: String, content: String) {
        val scenariosDir = outputDir.resolve("scenarios")
        scenariosDir.createDirectories()
        scenariosDir.resolve(fileName).writeText(content)
    }

    fun writeFile(fileName: String, content: String) {
        outputDir.resolve(fileName).writeText(content)
    }

    /** `config/<fileName>`: the proxy / environment files read by the launchers. */
    fun writeConfig(fileName: String, content: String) {
        val dir = outputDir.resolve("config")
        dir.createDirectories()
        dir.resolve(fileName).writeText(content)
    }

    /** A launcher (`run.sh`), executable where the file system supports it. */
    fun writeExecutable(fileName: String, content: String) {
        val f = outputDir.resolve(fileName)
        f.writeText(content)
        runCatching { f.toFile().setExecutable(true) }
    }

    /**
     * Copies a data file from the NeoLoad project to the output data/ directory.
     */
    fun copyDataFile(source: Path, targetName: String) {
        val dataDir = outputDir.resolve("data")
        dataDir.createDirectories()
        Files.copy(source, dataDir.resolve(targetName), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
}

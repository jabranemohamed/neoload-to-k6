package com.neotys.k6.converter

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

class ConversionPipelineTest {

    @TempDir
    lateinit var tempDir: Path

    private val pipeline = ConversionPipeline()

    @Test
    fun `should execute full pipeline and produce output files`() {
        // Create a NeoLoad YAML project
        val projectDir = tempDir.resolve("project")
        Files.createDirectories(projectDir)

        projectDir.resolve("default.yaml").writeText("""
            name: Pipeline Test
            servers:
            - name: api
              host: api.example.com
            variables:
            - name: username
              value: testuser
            user-paths:
            - name: Login Flow
              actions:
                steps:
                - transaction:
                    name: Login
                    steps:
                    - request:
                        name: POST Login
                        url: /api/login
                        server: api
                        method: POST
                        headers:
                        - name: Content-Type
                          value: application/json
                        body: '{"username":"${'$'}{username}"}'
                        extractors:
                        - name: authToken
                          jsonpath: $.token
                        assertions:
                        - status-code: 200
                    - delay: 1s
                - transaction:
                    name: Dashboard
                    steps:
                    - request:
                        name: GET Dashboard
                        url: /api/dashboard
                        server: api
                        headers:
                        - name: Authorization
                          value: "Bearer ${'$'}{authToken}"
                        assertions:
                        - contains: widgets
        """.trimIndent())

        val outputDir = tempDir.resolve("output")

        val config = ConversionConfig(
            projectDir = projectDir,
            outputDir = outputDir,
        )

        val report = pipeline.execute(config)

        // Verify report
        assertThat(report.projectName).isEqualTo("Pipeline Test")
        assertThat(report.userPathsConverted).containsExactly("Login Flow")
        assertThat(report.totalRequests).isEqualTo(2)
        assertThat(report.totalExtractors).isEqualTo(1)
        assertThat(report.totalAssertions).isEqualTo(2)

        // Verify generated files exist
        assertThat(outputDir.resolve("scripts/login-flow.js")).exists()
        assertThat(outputDir.resolve("lib/helpers.js")).exists()
        assertThat(outputDir.resolve("README.md")).exists()
        assertThat(outputDir.resolve("conversion-report.json")).exists()

        // Verify script content
        val script = Files.readString(outputDir.resolve("scripts/login-flow.js"))
        assertThat(script).contains("import http from 'k6/http';")
        assertThat(script).contains("group('Login'")
        assertThat(script).contains("group('Dashboard'")
        assertThat(script).contains("ctx.authToken")
        assertThat(script).contains("http.post(")
        assertThat(script).contains("http.get(")
        assertThat(script).contains("sleep(1)")
        assertThat(script).contains("check(")
    }

    @Test
    fun `should filter user paths by name`() {
        val projectDir = tempDir.resolve("project2")
        Files.createDirectories(projectDir)

        projectDir.resolve("default.yaml").writeText("""
            user-paths:
            - name: Path A
              actions:
                steps:
                - request:
                    url: http://example.com/a
            - name: Path B
              actions:
                steps:
                - request:
                    url: http://example.com/b
        """.trimIndent())

        val outputDir = tempDir.resolve("output2")

        val config = ConversionConfig(
            projectDir = projectDir,
            outputDir = outputDir,
            userPathFilter = setOf("Path A"),
        )

        val report = pipeline.execute(config)

        assertThat(report.userPathsConverted).containsExactly("Path A")
        assertThat(report.userPathsSkipped).containsExactly("Path B")
        assertThat(outputDir.resolve("scripts/path-a.js")).exists()
    }

    @Test
    fun `should handle empty project gracefully`() {
        val projectDir = tempDir.resolve("empty")
        Files.createDirectories(projectDir)
        projectDir.resolve("empty.yaml").writeText("name: Empty Project")

        val outputDir = tempDir.resolve("output3")

        val config = ConversionConfig(
            projectDir = projectDir,
            outputDir = outputDir,
        )

        val report = pipeline.execute(config)

        assertThat(report.userPathsConverted).isEmpty()
    }

    @Test
    fun `should detect correlations between requests`() {
        val projectDir = tempDir.resolve("project3")
        Files.createDirectories(projectDir)

        projectDir.resolve("default.yaml").writeText("""
            user-paths:
            - name: Correlation Test
              actions:
                steps:
                - request:
                    url: http://example.com/login
                    method: POST
                    extractors:
                    - name: csrf
                      regexp: "csrf=([a-z0-9]+)"
                - request:
                    url: "http://example.com/action?csrf=${'$'}{csrf}"
                    method: POST
        """.trimIndent())

        val outputDir = tempDir.resolve("output4")

        val config = ConversionConfig(
            projectDir = projectDir,
            outputDir = outputDir,
        )

        val report = pipeline.execute(config)

        assertThat(report.correlations).isNotEmpty
        assertThat(report.correlations[0].extractorName).isEqualTo("csrf")
    }
}

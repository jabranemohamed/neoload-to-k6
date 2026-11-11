package com.neotys.k6.converter

import com.neotys.k6.generator.SourceMapMarkers
import com.neotys.k6.generator.SourceNode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

class LiveConverterTest {

    @TempDir
    lateinit var tempDir: Path

    private fun writeProject(): Path {
        val projectDir = tempDir.resolve("project")
        Files.createDirectories(projectDir)
        projectDir.resolve("default.yaml").writeText("""
            name: Live Test
            servers:
            - name: api
              host: api.example.com
            variables:
            - name: username
              value: testuser
            user-paths:
            - name: Login Flow
              init:
                steps:
                - request:
                    name: GET Warmup
                    url: /warmup
                    server: api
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
                        body: '{"username":"${'$'}{username}"}'
                        extractors:
                        - name: authToken
                          jsonpath: $.token
                    - delay: 1s
                - transaction:
                    name: Dashboard
                    steps:
                    - loop:
                        name: Refresh twice
                        count: 2
                        steps:
                        - request:
                            name: GET Dashboard
                            url: /api/dashboard
                            server: api
                            headers:
                            - name: Authorization
                              value: "Bearer ${'$'}{authToken}"
            - name: Other Path
              actions:
                steps:
                - request:
                    name: GET Ping
                    url: /ping
                    server: api
        """.trimIndent())
        return projectDir
    }

    private fun lines(content: String, node: SourceNode): List<String> =
        content.split("\n").subList(node.startLine - 1, node.endLine)

    @Test
    fun `should convert a single user path in memory with a source map`() {
        val converter = LiveConverter()
        val loaded = converter.load(writeProject())

        assertThat(loaded.userPathNames).containsExactly("Login Flow", "Other Path")

        val live = converter.convert(loaded, "Login Flow")

        // No marker comment survives in the displayed script
        assertThat(live.content).doesNotContain(SourceMapMarkers.BEGIN).doesNotContain(SourceMapMarkers.END)
        assertThat(live.content).contains("export default function")
        assertThat(live.fileName).isEqualTo("login-flow.js")

        // Sections: Init (setup) and Actions (default function)
        assertThat(live.nodes.map { it.kind }).containsExactly("init", "actions")
        val init = live.nodes[0]
        // Init is played once per VU (same cookies/variables as the Actions), not in k6 setup()
        assertThat(lines(live.content, init).joinToString("\n")).contains("function nlInit()")
        assertThat(live.content).doesNotContain("export function setup()")
        assertThat(live.content).contains("if (__nlInit === null) __nlInit = nlInit();")
        assertThat(live.content).contains("let ctx = Object.assign({}, __nlInit);")
        assertThat(init.children.single().name).isEqualTo("GET Warmup")

        val actions = live.nodes[1]
        assertThat(lines(live.content, actions).first()).startsWith("export default function")
        assertThat(actions.children.map { it.kind to it.name })
            .containsExactly("transaction" to "Login", "transaction" to "Dashboard")

        // Transaction → group(), request → http.post() inside it
        val login = actions.children[0]
        val loginLines = lines(live.content, login)
        assertThat(loginLines.first()).contains("group('Login'")
        assertThat(loginLines.last()).isEqualTo("  );")
        val postLogin = login.children[0]
        assertThat(postLogin.kind).isEqualTo("request")
        assertThat(lines(live.content, postLogin).joinToString("\n")).contains("http.post(")
        assertThat(postLogin.startLine).isGreaterThan(login.startLine)
        assertThat(postLogin.endLine).isLessThan(login.endLine)
        assertThat(login.children[1].kind).isEqualTo("delay")
        assertThat(lines(live.content, login.children[1]).single()).contains("sleep(1)")

        // Nested loop inside the second transaction
        val loop = actions.children[1].children.single()
        assertThat(loop.kind).isEqualTo("loop")
        assertThat(lines(live.content, loop).joinToString("\n")).contains("for (let i = 0; i < 2; i++)")
        assertThat(loop.children.single().name).isEqualTo("GET Dashboard")

        // Lookups used by the GUI
        assertThat(actions.deepestAt(postLogin.startLine)).isSameAs(postLogin)
        assertThat(postLogin.namePath()).containsExactly("Actions", "Login", "POST Login")
    }

    @Test
    fun `should not change the script when source map is disabled`() {
        val projectDir = writeProject()
        val converter = LiveConverter()
        val live = converter.convert(converter.load(projectDir), "Other Path")

        val plain = com.neotys.k6.generator.K6Generator().generate(
            userPath = converter.load(projectDir).project.userPaths.first { it.name == "Other Path" },
            project = converter.load(projectDir).project,
            scenario = null,
            embedScenario = true,
            sourceMap = false,
        )
        assertThat(live.content).isEqualTo(plain.content)
        assertThat(plain.sourceMap).isEmpty()
    }

    @Test
    fun `should detect project changes through the signature`() {
        val projectDir = writeProject()
        val converter = LiveConverter()
        val loaded = converter.load(projectDir)
        assertThat(converter.reloadIfChanged(loaded)).isSameAs(loaded)

        Thread.sleep(20)
        val yaml = projectDir.resolve("default.yaml")
        yaml.writeText(yaml.toFile().readText() + "\n")
        Files.setLastModifiedTime(yaml, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000))
        assertThat(converter.reloadIfChanged(loaded)).isNotSameAs(loaded)
    }

    @Test
    fun `should fail clearly for an unknown user path`() {
        val converter = LiveConverter()
        val loaded = converter.load(writeProject())
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { converter.convert(loaded, "Nope") }
    }
}

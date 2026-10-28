package com.neotys.k6.parser.xml

import com.neotys.k6.converter.ConversionConfig
import com.neotys.k6.converter.ConversionPipeline
import com.neotys.k6.model.*
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.groups.Tuple.tuple
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Native format (repository.xml) as written by NeoLoad 2024+: attributes `jsonpath`,
 * `loop`, `pattern`/`notType` and file variables.
 */
class NeoLoadXmlParserTest {

    @TempDir
    lateinit var tempDir: Path

    private fun writeNativeProject(): Path {
        val dir = tempDir.resolve("NativeDemo")
        Files.createDirectories(dir.resolve("variables"))
        dir.resolve("variables").resolve("users.csv").writeText("login;pwd\nalice;secret1\nbob;secret2\n")
        dir.resolve("NativeDemo.nlp").writeText("project.name=NativeDemo\nproject.config.path=repository.xml\n")
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="api.example.com" port="443" ssl="true" uid="api.example.com"/>
              <variable-constant constantValue="12345678" name="password" order="1" policy="1" range="2" uid="v-pwd"/>
              <variable-file delimiters=";" filename="variables/users.csv" name="users" offset="1" order="1" policy="1" range="1" uid="v-users" useFirstLine="true" whenOutOfValues="CYCLE_VALUES">
                <column name="login" number="0"/>
                <column name="pwd" number="1"/>
              </variable-file>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Parcours">
                <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                <actions-container clearUserIterationDataMode="AUTO" element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="tx-login"/>
                  <weighted-embedded-action uid="loop-refresh"/>
                </actions-container>
                <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
              </virtual-user>
              <basic-logical-action-container element-number="1" execution-type="0" name="01 - Login" uid="tx-login" weightsEnabled="false">
                <weighted-embedded-action uid="req-login"/>
              </basic-logical-action-container>
              <http-action actionType="1" method="POST" name="/api/login" path="/api/login" serverUid="api.example.com" uid="req-login">
                <variable-extractor name="token" uid="ext-token" extractType="4" jsonpath="${'$'}.token" setDefaultValue="true" defaultValue="NO_TOKEN" template="${'$'}1${'$'}"/>
                <assertions>
                  <assertion-content name="assertion_1" notType="false" pattern="token"/>
                  <assertion-content name="assertion_2" notType="true" pattern="error"/>
                </assertions>
                <header name="Content-Type" value="application/json"/>
                <textPostContent><![CDATA[{"username":"${'$'}{users.login}","password":"${'$'}{password}"}]]></textPostContent>
              </http-action>
              <loop-action name="Refresh" uid="loop-refresh" loop="3">
                <embedded-action>req-refresh</embedded-action>
                <embedded-action>req-disabled</embedded-action>
              </loop-action>
              <http-action actionType="1" enabled="false" method="GET" name="/api/disabled" path="/api/disabled" serverUid="api.example.com" uid="req-disabled"/>
              <variable-list name="pce_list" offset="1" order="1" policy="5" range="1" uid="v-list" whenOutOfValues="CYCLE_VALUES">
                <column name="NUM_PCE" number="0"/>
                <values><![CDATA[rO0ABXVyABRbW0xqYXZhLmxhbmcuU3RyaW5nOzJNCa2EMuRXAgAAeHAAAAABdXIAE1tMamF2YS5sYW5nLlN0cmluZzut0lbn6R17RwIAAHhwAAAAAXQADjI0MzAyNjA0ODU0ODY0]]></values>
              </variable-list>
              <http-action actionType="1" method="GET" name="/api/refresh" path="/api/refresh" serverUid="api.example.com" uid="req-refresh"/>
              <population uid="Pop">
                <split factor="100.0" virtualUserUid="Parcours"/>
              </population>
            </repository>
        """.trimIndent())
        return dir
    }

    @Test
    fun `should read jsonpath, loop count and assertion patterns from the native format`() {
        val result = NeoLoadXmlParser().parse(writeNativeProject())
        val userPath = result.project.userPaths.single()
        assertThat(userPath.name).isEqualTo("Parcours")

        val login = (userPath.actions.steps[0] as TransactionStep).transaction
        assertThat(login.name).isEqualTo("01 - Login")
        val request = (login.steps.single() as RequestStep).request
        assertThat(request.method).isEqualTo(HttpMethod.POST)
        assertThat(request.extractors.single().jsonpath).isEqualTo("$.token")
        assertThat(request.assertions).extracting("contains", "not")
            .containsExactly(tuple("token", false), tuple("error", true))

        val loop = (userPath.actions.steps[1] as LoopStep).loop
        assertThat(loop.name).isEqualTo("Refresh")
        assertThat(loop.count).isEqualTo(3)
        // the disabled request is skipped (NeoLoad does not execute it)
        assertThat(loop.steps).hasSize(1)
        assertThat(result.warnings.map { it.message }).anyMatch { it.contains("1 element(s) disabled") }

        // list variable: rows decoded from the Java-serialized String[][]
        val list = result.project.variables.filterIsInstance<ListVariable>().single()
        assertThat(list.name).isEqualTo("pce_list")
        assertThat(list.columnNames).containsExactly("NUM_PCE")
        assertThat(list.rows).containsExactly(listOf("24302604854864"))

        val file = result.project.variables.filterIsInstance<FileVariable>().single()
        assertThat(file.path).isEqualTo("variables/users.csv")
        assertThat(file.columnNames).containsExactly("login", "pwd")
    }

    @Test
    fun `should generate row accessors for file variables and copy the CSV to data`() {
        val projectDir = writeNativeProject()
        val outputDir = tempDir.resolve("out")
        val report = ConversionPipeline().execute(ConversionConfig(projectDir = projectDir, outputDir = outputDir))

        assertThat(report.userPathsConverted).containsExactly("Parcours")
        assertThat(report.generatedFiles).contains("data/users.csv")
        assertThat(outputDir.resolve("data/users.csv").readText()).startsWith("login;pwd")

        val script = outputDir.resolve("scripts/parcours.js").readText()
        assertThat(script).contains("new SharedArray('users'")
        assertThat(script).contains("get_users()['login']")
        assertThat(script).doesNotContain("data_users['login']")
        assertThat(script).contains(".json('token')")
        assertThat(script).contains("for (let i = 0; i < 3; i++)")
        assertThat(script).contains("includes('token')")
    }
}

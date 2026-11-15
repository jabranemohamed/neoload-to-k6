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
    fun `URL parameters and form parameters follow the NeoLoad request type`() {
        val dir = tempDir.resolve("Params")
        Files.createDirectories(dir)
        dir.resolve("Params.nlp").writeText("project.name=Params\nproject.config.path=repository.xml\n")
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="api.example.com" port="443" ssl="true" uid="api"/>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="P">
                <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="get"/>
                  <weighted-embedded-action uid="sentry"/>
                  <weighted-embedded-action uid="form"/>
                  <weighted-embedded-action uid="options"/>
                </actions-container>
              </virtual-user>
              <http-action actionType="1" method="GET" name="get" path="/folders" postType="6" serverUid="api" uid="get">
                <parameter name="type_id" value="2"/>
              </http-action>
              <http-action actionType="1" method="POST" name="sentry" path="/api/412/envelope/" postType="4" serverUid="api" uid="sentry">
                <urlPostParameter name="sentry_version" value="7"/>
                <urlPostParameter name="sentry_key" value="abc"/>
                <textPostContent><![CDATA[{"event_id":"1"}]]></textPostContent>
              </http-action>
              <http-action actionType="1" method="POST" name="form" path="/login" postType="1" serverUid="api" uid="form">
                <parameter name="req" value="r1"/>
                <parameter name="client_id" value="c1"/>
              </http-action>
              <http-action actionType="1" method="OPTIONS" name="options" path="/upload.csv" postType="6" serverUid="api" uid="options">
                <parameter name="X-Amz-Date" value="20261022T151146Z"/>
              </http-action>
            </repository>
        """.trimIndent())

        val requests = NeoLoadXmlParser().parse(dir).project.userPaths.single().actions.steps.map { (it as RequestStep).request }
        assertThat(requests.map { it.url to it.body }).containsExactly(
            "/folders?type_id=2" to null,
            "/api/412/envelope/?sentry_version=7&sentry_key=abc" to "{\"event_id\":\"1\"}",
            "/login" to "req=r1&client_id=c1",
            "/upload.csv?X-Amz-Date=20261022T151146Z" to null,
        )
        // only the form request keeps its parameters apart (they are URL-encoded when the k6 body is built)
        assertThat(requests.map { r -> r.formParams.map { it.name } }).containsExactly(
            emptyList(), emptyList(), listOf("req", "client_id"), emptyList())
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

        // columns are placed by their number, not by their order in the XML
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(
            "<variable-file name='u'><column name='Email' number='0'/><column name='MAIA' number='1'/><column name='Nom' number='3'/><column name='Password' number='2'/><column name='Extra' number='5'/></variable-file>")))
        assertThat(NeoLoadXmlParser().columnsByNumber(doc.documentElement)).containsExactly("Email", "MAIA", "Password", "Nom", "column5", "Extra")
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

    /** NeoLoad "Start from line" (offset): testers move it forward when the first rows of a data file are used up. */
    @Test
    fun `a file variable starts from its NeoLoad start line`() {
        val dir = tempDir.resolve("Offset")
        Files.createDirectories(dir.resolve("variables"))
        dir.resolve("variables").resolve("jdd.csv").writeText("NUMERO\n" + (1..30).joinToString("\n") { "D$it" } + "\n")
        dir.resolve("Offset.nlp").writeText("project.name=Offset\nproject.config.path=repository.xml\n")
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="api.example.com" port="443" ssl="true" uid="api"/>
              <variable-file delimiters="," filename="variables/jdd.csv" name="JDD" offset="16" order="1" policy="5" range="1" uid="v1" useFirstLine="true" whenOutOfValues="CYCLE_VALUES">
                <column name="NUMERO" number="0"/>
              </variable-file>
              <variable-file delimiters="," filename="variables/jdd.csv" name="FIRST" offset="1" order="1" policy="5" range="1" uid="v2" useFirstLine="true" whenOutOfValues="CYCLE_VALUES">
                <column name="NUMERO" number="0"/>
              </variable-file>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="P">
                <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="r1"/>
                </actions-container>
              </virtual-user>
              <http-action actionType="1" method="GET" name="get" path="/d/${'$'}{JDD.NUMERO}/${'$'}{FIRST.NUMERO}" serverUid="api" uid="r1"/>
            </repository>
        """.trimIndent())

        val file = NeoLoadXmlParser().parse(dir).project.variables.filterIsInstance<FileVariable>().first { it.name == "JDD" }
        assertThat(file.startFromLine).isEqualTo(16)

        val out = tempDir.resolve("out-offset")
        ConversionPipeline().execute(ConversionConfig(projectDir = dir, outputDir = out))
        val script = out.resolve("scripts/p.js").readText()
        // policy 5 = each iteration: the 16th row of data on the first iteration of the test, then the following ones
        assertThat(file.changePolicy).isEqualTo(ChangePolicy.EACH_ITERATION)
        assertThat(script).contains("data_jDD[(i + 15) % data_jDD.length]")
        // start line 1: unchanged accessor
        assertThat(script).contains("data_fIRST[i % data_fIRST.length]")
        // policy 4 = each virtual user: one row per VU (user accounts)
        val users = dir.resolve("repository.xml").readText().replace("name=\"FIRST\" offset=\"1\" order=\"1\" policy=\"5\"", "name=\"FIRST\" offset=\"1\" order=\"1\" policy=\"4\"")
        dir.resolve("repository.xml").writeText(users)
        ConversionPipeline().execute(ConversionConfig(projectDir = dir, outputDir = tempDir.resolve("out-users")))
        assertThat(tempDir.resolve("out-users").resolve("scripts/p.js").readText())
            .contains("data_fIRST[Math.max(0, vu - 1) % data_fIRST.length]")
    }
}

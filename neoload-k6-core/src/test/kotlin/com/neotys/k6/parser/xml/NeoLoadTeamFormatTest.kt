package com.neotys.k6.parser.xml

import com.neotys.k6.converter.LiveConverter
import com.neotys.k6.model.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * NeoLoad collaboration storage (team server / git): no config.zip, one XML fragment per
 * element under team/ (vus, populations, servers, variables, scenarios).
 */
class NeoLoadTeamFormatTest {

    @TempDir
    lateinit var tempDir: Path

    private fun writeProject(): Path {
        val dir = tempDir.resolve("vega-team")
        val team = dir.resolve("team")
        val vu = team.resolve("vus").resolve("@scenario 6 - @lister")
        Files.createDirectories(vu.resolve("actions-container").resolve("@t05_@liste"))
        Files.createDirectories(vu.resolve("%resources%"))
        Files.createDirectories(team.resolve("populations"))
        Files.createDirectories(team.resolve("servers"))
        Files.createDirectories(team.resolve("variables"))
        Files.createDirectories(team.resolve("scenarios"))
        Files.createDirectories(team.resolve("project-settings"))
        dir.resolve("VEGA_OSN.nlp").writeText("project.name=VEGA_OSN\nproject.config.path=config.zip\nproject.config.storage=ZIP\nteam.server.enabled=true\n")
        team.resolve("vus").resolve("@scenario 6 - @lister.xml").writeText("""
            <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Scenario 6 - Lister">
              <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
              <actions-container clearUserIterationDataMode="AUTO" element-number="1" execution-type="0" weightsEnabled="false">
                <weighted-embedded-action uid="tx-t05"/>
                <weighted-embedded-action uid="delay-1"/>
              </actions-container>
              <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
            </virtual-user>
        """.trimIndent())
        vu.resolve("actions-container").resolve("@t05_@liste.xml").writeText("""
            <basic-logical-action-container element-number="1" execution-type="0" name="T05_Liste" uid="tx-t05" weightsEnabled="false">
              <weighted-embedded-action uid="req-liste"/>
            </basic-logical-action-container>
        """.trimIndent())
        // NeoLoad writes a page and its requests in the same fragment (several top-level elements)
        Files.createDirectories(vu.resolve("init-container"))
        team.resolve("vus").resolve("@scenario 6 - @lister.xml").let { f ->
            f.writeText(f.toFile().readText().replace(
                """<init-container element-number="1" execution-type="0" weightsEnabled="false"/>""",
                """<init-container element-number="1" execution-type="0" weightsEnabled="false"><weighted-embedded-action uid="page-login"/></init-container>"""))
        }
        vu.resolve("init-container").resolve("#2F.xml").writeText("""
            <http-page name="/" thinkTime="2525" uid="page-login">
                <embedded-action>req-root</embedded-action>
                <embedded-action>req-css</embedded-action>
            </http-page>
            <http-action actionType="1" method="GET" name="/" path="/" serverUid="https://omega-gateway-pf.in.grdf.net" uid="req-root">
                <header name="Accept" value="text/html"/>
            </http-action>
            <http-action actionType="1" method="GET" name="/app.css" path="/app.css" serverUid="https://omega-gateway-pf.in.grdf.net" uid="req-css"/>
        """.trimIndent())
        vu.resolve("actions-container").resolve("delay.xml").writeText("""
            <delay-action duration="1500" isThinkTime="true" name="delay" uid="delay-1"/>
        """.trimIndent())
        vu.resolve("actions-container").resolve("@t05_@liste").resolve("req-liste.xml").writeText("""
            <http-action actionType="1" method="POST" name="" path="/gateway/index/v1/liste?page=0" serverUid="https://omega-gateway-pf.in.grdf.net" uid="req-liste">
              <responsePageFileDescription>team/vus/@scenario 6 - @lister/%resources%/recorded-responses/res_req-liste</responsePageFileDescription>
              <header name="Authorization" value="Bearer ${'$'}{Token}"/>
              <variable-extractor name="total" uid="ext-total" extractType="5" regExp="&quot;total&quot;:(\d+)" matchNumber="1" defaultValue="0"/>
              <textPostContent><![CDATA[{"user":"${'$'}{email.user}"}]]></textPostContent>
            </http-action>
        """.trimIndent())
        vu.resolve("%resources%").resolve("res_req-liste").writeText("<garbage>")
        team.resolve("project-settings").resolve("requestSettings.xml").writeText("<requestSettings a=\"1\"/>")
        team.resolve("servers").resolve("https#3A#2F#2Fomega-gateway-pf#2Ein#2Egrdf#2Enet.xml").writeText("""
            <http-server hostname="omega-gateway-pf.in.grdf.net" port="443" ssl="true" uid="https://omega-gateway-pf.in.grdf.net"/>
        """.trimIndent())
        team.resolve("variables").resolve("email.xml").writeText("""
            <variable-file delimiters=";" filename="custom-resources/email.csv" name="email" offset="1" order="1" policy="5" range="1" uid="v-email" useFirstLine="true" whenOutOfValues="CYCLE_VALUES">
              <column name="user" number="0"/>
            </variable-file>
        """.trimIndent())
        Files.createDirectories(dir.resolve("custom-resources"))
        dir.resolve("custom-resources").resolve("email.csv").writeText("user\nalice@example.com\n")
        team.resolve("populations").resolve("@s6.xml").writeText("""
            <population uid="S6"><split cache="2" factor="100.0" virtualUserUid="Scenario 6 - Lister"/></population>
        """.trimIndent())
        team.resolve("scenarios").resolve("@n@o@m@i@n@a@l@e.xml").writeText("""
            <scenario slaProfileEnabled="false" uid="NOMINALE">
              <description>CPU BDD 8 CPU</description>
              <population-policy name="S6">
                <duration-policy-entry iterations="1" time="3600" timeUnit="0" type="2"/>
                <volume-policy-entry><rampup-volume-policy delayIncrement="60.0" delayTypeIncrement="1" initialUserNumber="1" iterationNumber="1" maxUserNumber="4" userIncrement="1"/></volume-policy-entry>
                <start-stop-policy-entry start-delay="0" start-type="0" stop-delay="60000" stop-type="0"/>
              </population-policy>
            </scenario>
        """.trimIndent())
        return dir
    }

    @Test
    fun `should parse a project stored in the team directory`() {
        val converter = LiveConverter()
        val loaded = converter.load(writeProject())

        assertThat(loaded.warnings).noneMatch { it.contains("No config.zip") }
        assertThat(loaded.project.name).isEqualTo("VEGA_OSN")
        assertThat(loaded.userPathNames).containsExactly("Scenario 6 - Lister")
        assertThat(loaded.project.servers.map { it.name }).containsExactly("https://omega-gateway-pf.in.grdf.net")
        assertThat(loaded.project.variables.filterIsInstance<FileVariable>().single().path).isEqualTo("custom-resources/email.csv")
        assertThat(loaded.populationNames).containsExactly("S6")
        assertThat(loaded.scenarioNames).containsExactly("NOMINALE")

        val path = loaded.project.userPaths.single()
        val page = (path.init!!.steps.single() as TransactionStep).transaction
        assertThat(page.name).isEqualTo("/")
        assertThat(page.steps.filterIsInstance<RequestStep>().map { it.request.url }).containsExactly("/", "/app.css")
        assertThat(loaded.warnings).noneMatch { it.contains("cannot be read") }
        val tx = (path.actions.steps[0] as TransactionStep).transaction
        assertThat(tx.name).isEqualTo("T05_Liste")
        val req = (tx.steps.single() as RequestStep).request
        assertThat(req.url).isEqualTo("/gateway/index/v1/liste?page=0")
        assertThat(req.extractors.single().name).isEqualTo("total")
        assertThat(path.actions.steps[1]).isInstanceOf(DelayStep::class.java)

        val live = converter.convert(loaded, "Scenario 6 - Lister")
        assertThat(live.content).contains("group('T05_Liste'")
        assertThat(live.content).contains("http.post(")
        assertThat(live.content).contains("/gateway/index/v1/liste")
        assertThat(live.content).contains("get_email()['user']")

        val scenario = converter.convertScenario(loaded, "NOMINALE")
        assertThat(scenario.content).contains("executor: 'ramping-vus'")
        assertThat(scenario.content).contains("{ duration: '3m', target: 4 }")

        // NeoLoad writes a partial config.zip (settings only, empty scenario.xml) when it opens a team project:
        // team/ must still win and nothing must be lost
        java.util.zip.ZipOutputStream(Files.newOutputStream(loaded.projectDir.resolve("config.zip"))).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("repository.xml")); zip.write("<repository><http-server hostname=\"x\" port=\"80\" uid=\"x\"/></repository>".toByteArray()); zip.closeEntry()
            zip.putNextEntry(java.util.zip.ZipEntry("scenario.xml")); zip.write(" ".toByteArray()); zip.closeEntry()
        }
        val reloaded = converter.load(loaded.projectDir)
        assertThat(reloaded.userPathNames).containsExactly("Scenario 6 - Lister")
        assertThat(reloaded.scenarioNames).containsExactly("NOMINALE")
        assertThat(reloaded.warnings).noneMatch { it.contains("ignored") } // team/ is first when team.server.enabled=true

        // a change to any fragment invalidates the signature
        val before = loaded.signature
        loaded.projectDir.resolve("team/vus/@scenario 6 - @lister/actions-container/delay.xml")
            .writeText("<delay-action duration=\"2000\" isThinkTime=\"true\" name=\"delay\" uid=\"delay-1\"/>")
        java.nio.file.Files.setLastModifiedTime(loaded.projectDir.resolve("team/vus/@scenario 6 - @lister/actions-container/delay.xml"),
            java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000))
        assertThat(converter.signature(loaded.projectDir)).isNotEqualTo(before)
    }
}

class DatePatternTest {
    @Test
    fun `date patterns with quoted literals, milliseconds and increments become valid JavaScript`() {
        val parser = NeoLoadXmlParser()
        val iso = parser.generateDateScript("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", -1, 0)
        assertThat(iso).isEqualTo("var d = new Date(); return '' + d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0') + 'T' + String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0') + ':' + String(d.getSeconds()).padStart(2, '0') + '.' + String(d.getMilliseconds()).padStart(3, '0') + 'Z';")
        assertThat(parser.generateDateScript("dd/MM/yyyy", 3, 8)).startsWith("var d = new Date(); d.setDate(d.getDate() + (8)); return '' + ")
        assertThat(parser.generateDateScript("yyyy-MM", 4, -3)).contains("d.setMonth(d.getMonth() + (-3));")
        assertThat(parser.generateDateScript("HH 'h' mm", -1, 0)).contains("+ ' h ' +")
        assertThat(parser.generateDateScript("yyyy''MM", -1, 0)).contains("'\\''")
        assertThat(parser.generateDateScript("milliseconds since the UNIX epoch", 0, 30)).isEqualTo("var d = new Date(); d.setSeconds(d.getSeconds() + (30)); return d.getTime();")
    }
}

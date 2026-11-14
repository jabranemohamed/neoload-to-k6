package com.neotys.k6.generator

import com.neotys.k6.converter.LiveConverter
import com.neotys.k6.model.SapStep
import com.neotys.k6.model.TryStep
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * NeoLoad SAP GUI advanced actions (Sap*) → xk6-sapgui, and NeoLoad Try…Catch → try/catch.
 * The run test needs a k6 built with xk6-sapgui (K6_SAPGUI=<binary>), played in simulation.
 */
class SapGeneratorTest {

    @TempDir
    lateinit var tempDir: Path

    private fun p(name: String, value: String) = """<custom-action-parameter name="$name" type="TEXT" value="$value"/>"""

    private fun sap(uid: String, type: String, name: String, vararg params: String, encrypted: String? = null, shot: String? = null, response: String? = null) = """
        <custom-action actionType="Sap$type" isHit="true" name="$name" uid="$uid">
          ${params.joinToString("\n")}
          ${encrypted?.let { """<encrypted-custom-action-parameter name="$it" type="TEXT" value="QUJDREVGRw=="/>""" } ?: ""}
          ${shot?.let { "<screenshotFileDescription>$it</screenshotFileDescription>" } ?: ""}
          ${response?.let { "<responsePageFileDescription>$it</responsePageFileDescription>" } ?: ""}
        </custom-action>"""

    private fun project(): Path {
        val dir = tempDir.resolve("Sap")
        Files.createDirectories(dir.resolve("variables"))
        dir.resolve("Sap.nlp").writeText("project.name=Sap\nproject.config.path=repository.xml\n")
        dir.resolve("variables/users.csv").writeText("username;password\nUSER1;secret1\n")
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <variable-file delimiters=";" filename="variables/users.csv" name="Credentials" offset="1" order="1" policy="5" range="1" uid="v-users" useFirstLine="true" whenOutOfValues="CYCLE_VALUES">
                <column name="password" number="1"/>
                <column name="username" number="0"/>
              </variable-file>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="VF05">
                <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="try"/>
                </actions-container>
                <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
              </virtual-user>
              <try-action catch-assertions="false" catch-errors="true" name="try" uid="try">
                <try-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="tx1"/>
                  <weighted-embedded-action uid="tx2"/>
                </try-container>
                <catch-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="tx3"/>
                </catch-container>
              </try-action>
              <basic-logical-action-container element-number="1" execution-type="0" name="01 - Connexion" uid="tx1">
                <weighted-embedded-action uid="c"/>
                <weighted-embedded-action uid="u"/>
                <weighted-embedded-action uid="pw"/>
                <weighted-embedded-action uid="f"/>
                <weighted-embedded-action uid="e"/>
              </basic-logical-action-container>
              <basic-logical-action-container element-number="1" execution-type="0" name="02 - Grille" uid="tx2">
                <weighted-embedded-action uid="sel"/>
                <weighted-embedded-action uid="dbl"/>
                <weighted-embedded-action uid="rd"/>
              </basic-logical-action-container>
              <basic-logical-action-container element-number="1" execution-type="0" name="Deconnexion" uid="tx3">
                <weighted-embedded-action uid="end"/>
              </basic-logical-action-container>
              ${sap("c", "Connect", "Connect", p("connectionString", "   /H/sap.example.com/S/3200"))}
              ${sap("u", "SetText", "SetText GuiTextField (Utilisateur)", p("objectId", "ses[0]/wnd[0]/usr/txtRSYST-BNAME"), p("objectName", "RSYST-BNAME"), p("objectType", "GuiTextField"), p("value", "\${Credentials.username}"), shot = "recorded-screenshots/sc_u.jpg")}
              ${sap("pw", "SetText", "SetText GuiPasswordField (MotPasse)", p("objectId", "ses[0]/wnd[0]/usr/pwdRSYST-BCODE"), p("objectName", "RSYST-BCODE"), p("objectType", "GuiPasswordField"), encrypted = "value")}
              ${sap("f", "Focus", "SetFocus GuiPasswordField (MotPasse)", p("objectId", "ses[0]/wnd[0]/usr/pwdRSYST-BCODE"), p("objectType", "GuiPasswordField"), p("caretPosition", "16"))}
              ${sap("e", "Press", "Press GuiMainWindow (SAP)", p("objectId", "ses[0]/wnd[0]"), p("objectType", "GuiMainWindow"), p("key", "Enter"))}
              ${sap("sel", "Select", "Select GuiShell (Table)", p("objectId", "ses[0]/wnd[0]/usr/cntlGRID1/shellcont/shell"), p("objectType", "GuiShell"), p("rows", "0"))}
              ${sap("dbl", "DoubleClick", "DoubleClick GuiShell (Table)", p("objectId", "ses[0]/wnd[0]/usr/cntlGRID1/shellcont/shell"), p("objectType", "GuiShell"))}
              ${sap("rd", "Read", "Read GuiStatusbar (StatusBar)", p("objectId", "ses[0]/wnd[0]/sbar"), p("objectType", "GuiStatusbar"), p("textVariable", "status_text"), response = "recorded-responses/res_rd")}
              ${sap("end", "Click", "Click GuiButton (Terminer)", p("objectId", "ses[0]/wnd[0]/tbar[0]/btn[15]"), p("objectType", "GuiButton"))}
            </repository>
        """.trimIndent().trimStart())
        return dir
    }

    @Test
    fun `parses SAP actions and the try catch`() {
        val lp = LiveConverter().load(project())
        val up = lp.project.userPaths.single()
        val tryStep = up.actions.steps.single() as TryStep
        assertThat(tryStep.steps).hasSize(2)
        assertThat(tryStep.catchSteps).hasSize(1)
        val saps = lp.sapStepsOf("VF05")
        assertThat(saps.map { it.action }).containsExactly("Connect", "SetText", "SetText", "Focus", "Press", "Select", "DoubleClick", "Read", "Click")
        val pw = saps[2]
        assertThat(pw.encrypted).containsExactly("value")
        assertThat(pw.parameters).doesNotContainKey("value") // the encrypted value is never kept
        assertThat(saps[1].screenshot).isEqualTo("recorded-screenshots/sc_u.jpg")
        assertThat(saps[7].recordedResponse).isEqualTo("recorded-responses/res_rd")
        assertThat(lp.protocolsOf("VF05")).contains(LiveConverter.Protocol.SAP)
        assertThat(lp.userPathsUsing(LiveConverter.Protocol.SAP)).containsExactly("VF05")
    }

    @Test
    fun `generates xk6-sapgui code with a try catch, secrets from the environment`() {
        val lp = LiveConverter().load(project())
        val s = LiveConverter().convert(lp, "VF05")
        assertThat(s.content)
            .contains("import sapgui from 'k6/x/sapgui';")
            .contains("const SAP_CONNECTION = __ENV.SAP_CONNECTION || '/H/sap.example.com/S/3200';")
            .contains("const SAP_PASSWORD = __ENV.SAP_PASSWORD || '';")
            .contains("sap = sapgui.connect(SAP_CONNECTION);")
            .contains("sap.setText('wnd[0]/usr/txtRSYST-BNAME', `\${get_credentials()['username']}`);")
            // password: __ENV first, then the "password" column of the file already giving the user
            .contains("sap.setText('wnd[0]/usr/pwdRSYST-BCODE', SAP_PASSWORD || `\${get_credentials()['password']}`);")
            .contains("sap.focus('wnd[0]/usr/pwdRSYST-BCODE', { caretPosition: '16' });")
            .contains("sap.press('wnd[0]', 'Enter');")
            .contains("sap.select('wnd[0]/usr/cntlGRID1/shellcont/shell', { rows: '0' });")
            .contains("sap.doubleClick('wnd[0]/usr/cntlGRID1/shellcont/shell');")
            .contains("const sapRead = sap.read('wnd[0]/sbar');")
            .contains("ctx.statusText = sapRead.text;")
            .contains("try {").contains("catch (e) {")
            .doesNotContain("QUJDREVGRw==").doesNotContain("secret1")
            .doesNotContain("http.cookieJar") // no HTTP in the path
        // the catch (Deconnexion) comes after the try steps
        assertThat(s.content.indexOf("group('Deconnexion'")).isGreaterThan(s.content.indexOf("catch (e) {"))
        // source map: one "sap" node per action, a "try" node, configuration and credentials blocks
        fun all(nodes: List<SourceNode>): List<SourceNode> = nodes.flatMap { listOf(it) + all(it.children) }
        val nodes = all(s.nodes)
        assertThat(nodes.count { it.kind == "sap" }).isEqualTo(9)
        assertThat(nodes.map { it.kind }).contains("try", "sap-config", "sap-connection", "sap-credentials", "sap-session")
        assertThat(nodes.first { it.kind == "sap" && it.name.startsWith("Press") }.detail).isEqualTo("SapPress ses[0]/wnd[0]")
        assertThat(s.issues).isEmpty()
    }

    @Test
    fun `secret environment names`() {
        val pw = SapStep("SetText", "x", mapOf("objectType" to "GuiPasswordField", "objectName" to "RSYST-BCODE"), setOf("value"))
        val user = SapStep("SetText", "x", mapOf("objectType" to "GuiTextField", "objectName" to "BTCH2170-USERNAME"), setOf("value"))
        assertThat(SapGenerator.secretEnv(pw, "value")).isEqualTo("SAP_PASSWORD")
        assertThat(SapGenerator.secretEnv(user, "value")).isEqualTo("SAP_BTCH2170_USERNAME")
        assertThat(SapGenerator.relativeId("/app/con[0]/ses[0]/wnd[1]/usr/btnX")).isEqualTo("wnd[1]/usr/btnX")
    }

    @Test
    fun `Check User Path K6 traces every SAP action with the xk6-sapgui binary`() {
        val sapK6 = System.getenv("K6_SAPGUI")?.takeIf { java.io.File(it).canExecute() }
        val k6 = com.neotys.k6.validate.K6Validator.findK6()
        assumeTrue(sapK6 != null && k6 != null, "K6_SAPGUI or k6 not available")
        val dir = project()
        // the standard k6 binary is given: the validator switches to the k6 built with xk6-sapgui (K6_SAPGUI)
        // SAPGUI_MODE=simulate: on Windows the extension would otherwise drive the real SAP GUI
        val ok = com.neotys.k6.validate.K6Validator().validate(dir, "VF05", k6!!, env = mapOf("SAPGUI_MODE" to "simulate"),
            workDir = tempDir.resolve("check1"))
        assertThat(ok.loads && ok.ran).withFailMessage(ok.log).isTrue()
        assertThat(ok.log).contains("xk6-sapgui utilisé")
        val base = com.neotys.k6.validate.K6Validator.SAP_TRACE_BASE
        assertThat(ok.traces.map { it.id }).withFailMessage(ok.log).containsExactly(*(base until base + 8).toList().toTypedArray())
        assertThat(ok.traces).allMatch { it.ok && it.method == "SAP" }
        assertThat(ok.traces[1].url).isEqualTo("SapSetText wnd[0]/usr/txtRSYST-BNAME")
        assertThat(ok.traces[2].requestBody).contains("value=****** (SAP_PASSWORD)")
        assertThat(ok.traces[7].responseBody).isEqualTo("Success : simulation") // SapRead text
        val ko = com.neotys.k6.validate.K6Validator().validate(dir, "VF05", k6, env = mapOf("SAPGUI_MODE" to "simulate", "SAPGUI_SIM_FAIL" to "cntlGRID1"),
            workDir = tempDir.resolve("check2"))
        val failed = ko.traces.filter { !it.ok }
        assertThat(failed.map { it.url }).containsExactly("SapSelect wnd[0]/usr/cntlGRID1/shellcont/shell")
        assertThat(failed.single().error).contains("simulated failure")
        assertThat(ko.traces.last().id).isEqualTo(base + 8) // the catch (Deconnexion) was played
    }

    @Test
    fun `plays the script with xk6-sapgui in simulation, catch steps on failure`() {
        val k6 = System.getenv("K6_SAPGUI")?.takeIf { java.io.File(it).canExecute() }
        assumeTrue(k6 != null, "K6_SAPGUI (k6 built with xk6-sapgui) not set")
        val dir = project()
        val s = LiveConverter().convert(LiveConverter().load(dir), "VF05")
        val scripts = Files.createDirectories(tempDir.resolve("out/scripts"))
        Files.createDirectories(tempDir.resolve("out/data"))
        Files.copy(dir.resolve("variables/users.csv"), tempDir.resolve("out/data/users.csv"))
        val script = scripts.resolve("vf05.js")
        script.writeText(s.content.replace("export const options", "export const options_unused"))

        fun run(vararg env: String): String {
            val cmd = mutableListOf(k6!!, "run", "--vus", "1", "--iterations", "1", "-e", "SAPGUI_MODE=simulate")
            env.forEach { cmd += listOf("-e", it) }
            cmd += script.toString()
            val proc = ProcessBuilder(cmd).directory(scripts.toFile()).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor(2, TimeUnit.MINUTES)
            return out
        }
        val ok = run()
        assertThat(ok).contains("sapgui[simulate] SetText wnd[0]/usr/txtRSYST-BNAME value=USER1")
            .contains("value=******").contains("sap_action_failed").contains("0 out of 8")
            .doesNotContain("secret1")
        val failed = run("SAPGUI_SIM_FAIL=cntlGRID1")
        assertThat(failed).contains("catch steps played").contains("Click wnd[0]/tbar[0]/btn[15]").contains("1 out of")
    }
}

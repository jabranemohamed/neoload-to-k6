package com.neotys.k6.converter

import com.neotys.k6.generator.IssueLevel
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Variables and correlations: values set by JavaScript steps resolve like extracted ones,
 * getValue("FILE.col") reads the file row, and a reference nobody defines is reported
 * as an ERROR issue attached to the element that uses it (red remark in the GUI).
 */
class VariableAuditTest {

    @TempDir
    lateinit var tempDir: Path

    private fun writeProject(): Path {
        val dir = tempDir.resolve("Audit")
        Files.createDirectories(dir.resolve("variables"))
        Files.createDirectories(dir.resolve("scripts"))
        dir.resolve("variables").resolve("pce.csv").writeText("id_pce;zone\n{\"string\":\"PCE1\"};A\n")
        dir.resolve("scripts").resolve("jsAction_1.js").writeText("""
            var rawValue = context.variableManager.getValue("pce.id_pce");
            var token = context.variableManager.getValue("Var_StateToken");
            var jsonObj = JSON.parse(rawValue);
            context.variableManager.setValue("id_pce_clean", jsonObj.string);
            context.variableManager.setValue("Var_StateToken_Decode", token + "-decoded");
        """.trimIndent())
        dir.resolve("Audit.nlp").writeText("project.name=Audit\nproject.config.path=repository.xml\n")
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="api.example.com" port="443" ssl="true" uid="api.example.com"/>
              <variable-file delimiters=";" filename="variables/pce.csv" name="pce" offset="1" order="1" policy="5" range="1" uid="v-pce" useFirstLine="true" whenOutOfValues="CYCLE_VALUES">
                <column name="id_pce" number="0"/>
                <column name="zone" number="1"/>
              </variable-file>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Audit">
                <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                <actions-container clearUserIterationDataMode="AUTO" element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="req-token"/>
                  <weighted-embedded-action uid="js-decode"/>
                  <weighted-embedded-action uid="req-use"/>
                  <weighted-embedded-action uid="req-orphan"/>
                </actions-container>
                <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
              </virtual-user>
              <http-action actionType="1" method="GET" name="/token" path="/token" serverUid="api.example.com" uid="req-token">
                <variable-extractor name="Var_StateToken" uid="ext-token" extractType="5" regExp="stateToken=(.*?)&amp;" matchNumber="0" defaultValue="NONE"/>
                <variable-extractor name="Okta_Token" uid="ext-okta" extractType="0" regExp="stateToken = '(.*?)';" matchNumber="1" template="${'$'}1${'$'}" defaultValue="NONE" valueEncoded="true" valueCustomEncoded="true"><jsDecoder><![CDATA[function decode(encodedValue) {
                    return encodedValue.replace(/\x([0-9A-Fa-f]{2})/g, function(m, h) { return String.fromCharCode(parseInt(h, 16)); });
                }]]></jsDecoder></variable-extractor>
                <variable-extractor name="Pair" uid="ext-pair" extractType="5" regExp="id=(\d+)&amp;v=(\w+)" matchNumber="1" template="${'$'}2${'$'}-${'$'}1${'$'}" defaultValue="NONE"/>
                <header name="Cookie" value="JSESSIONID=RECORDED; DT=abc"/>
                <header name="Accept" value="text/html"/>
                <header name="Host" value="recorded.example.com"/>
                <header name="Content-Length" value="42"/>
              </http-action>
              <js-action enabled="true" filename="scripts/jsAction_1.js" name="Decode" uid="js-decode"/>
              <http-action actionType="1" method="POST" name="/use" path="/use/${'$'}{id_pce_clean}" serverUid="api.example.com" uid="req-use">
                <header name="X-Token" value="${'$'}{Var_StateToken_Decode}"/>
              </http-action>
              <http-action actionType="1" method="GET" name="/orphan" path="/orphan?state=${'$'}{var_redirect_state}&amp;code=${'$'}{var_redirect_code}" serverUid="api.example.com" uid="req-orphan"/>
              <population uid="Pop"><split factor="100.0" virtualUserUid="Audit"/></population>
            </repository>
        """.trimIndent())
        return dir
    }

    @Test
    fun `javascript defined variables and getValue references resolve like extracted ones`() {
        val converter = LiveConverter()
        val live = converter.convert(converter.load(writeProject()), "Audit")
        val js = live.content

        // getValue("pce.id_pce") → the file row column, getValue("Var_StateToken") → extracted value
        assertThat(js).contains("var rawValue = `${'$'}{get_pce()['id_pce']}`;")
        assertThat(js).contains("var token = `${'$'}{ctx.varStateToken}`;")
        // setValue → ctx, and later references resolve to ctx (no __ENV fallback)
        assertThat(js).contains("ctx.idPceClean = jsonObj.string;")
        assertThat(js).contains("/use/${'$'}{ctx.idPceClean}")
        assertThat(js).contains("`${'$'}{ctx.varStateTokenDecode}`")
        assertThat(js).doesNotContain("__ENV.ID_PCE_CLEAN")
        assertThat(js).doesNotContain("__ENV.VAR_STATETOKEN_DECODE")
        // custom decoder applied to the extracted value, template, body + headers searched, recorded cookies dropped
        assertThat(js).contains("ctx.oktaToken = ctx.oktaToken == null ? ctx.oktaToken : (function () {")
        assertThat(js).contains("return decode;")
        assertThat(js).contains("})()(ctx.oktaToken);")
        assertThat(js).contains("((pair_res1Match[2] || '') + '-' + (pair_res1Match[1] || ''))")
        assertThat(js).contains("Object.entries(res1.headers || {})")
        assertThat(js).doesNotContain("JSESSIONID=RECORDED")
        assertThat(js).doesNotContain("recorded.example.com").doesNotContain("'Content-Length'")
        // occurrence 0 = random occurrence
        assertThat(js).contains("Math.floor(Math.random() * varStateToken_res1All.length)")
    }

    @Test
    fun `references nobody defines are reported as errors on the element that uses them`() {
        val converter = LiveConverter()
        val live = converter.convert(converter.load(writeProject()), "Audit")

        val errors = live.issues.filter { it.level == IssueLevel.ERROR }
        assertThat(errors.map { it.variable }).containsExactly("var_redirect_state", "var_redirect_code")
        assertThat(errors).allMatch { it.stepKind == "request" && it.stepName == "/orphan" }
        assertThat(errors[0].message).contains("non résolue")
        // the fallback is still generated so the script runs
        assertThat(live.content).contains("__ENV.VAR_REDIRECT_STATE || 'var_redirect_state'")

        // and the CLI report lists them as ERROR with their location
        val out = tempDir.resolve("out")
        val report = ConversionPipeline().execute(ConversionConfig(projectDir = writeProject(), outputDir = out))
        assertThat(report.notConverted).isEqualTo(2)
        assertThat(report.toSummaryString()).contains("--- Errors: variables not extracted / not resolved ---")
        assertThat(report.toSummaryString()).contains("UserPath[Audit] > request[/orphan]: Variable ${'$'}{var_redirect_state} non résolue")
    }

    @Test
    fun `conversion check lists every NeoLoad variable with its k6 equivalent and status`() {
        val converter = LiveConverter()
        val loaded = converter.load(writeProject())
        val live = converter.convert(loaded, "Audit")
        val rows = VariableCheck.check(loaded, live)
        val byName = rows.associateBy { it.neoloadName }
        val lines = live.content.split("\n")

        assertThat(rows.map { it.neoloadName }).containsExactly(
            "pce", "Var_StateToken", "Okta_Token", "Pair", "id_pce_clean", "Var_StateToken_Decode",
            "var_redirect_state", "var_redirect_code")

        val pce = byName.getValue("pce")
        assertThat(pce.kind).isEqualTo("Variable fichier")
        assertThat(pce.k6Name).isEqualTo("get_pce()")
        assertThat(pce.neoloadExpression).contains("variables/pce.csv").contains("id_pce, zone").contains("\${pce.id_pce}")
        assertThat(pce.k6Expression).contains("const data_pce = new SharedArray").contains("function get_pce()")
        assertThat(pce.problems).isEmpty()

        val okta = byName.getValue("Okta_Token")
        assertThat(okta.kind).isEqualTo("Extracteur regexp")
        assertThat(okta.location).isEqualTo("Actions › /token")
        assertThat(okta.neoloadExpression).contains("stateToken = '(.*?)';").contains("Décodeur").contains("function decode")
        assertThat(okta.k6Name).isEqualTo("ctx.oktaToken")
        assertThat(okta.k6Expression).contains("ctx.oktaToken = ").contains("return decode;")
        assertThat(okta.k6Expression).isEqualTo(lines.subList(okta.k6Line!! - 1, okta.k6EndLine!!).joinToString("\n") { it.trim() })
        assertThat(lines[okta.k6Line!! - 1]).contains("oktaToken_res1Match")
        assertThat(lines[okta.k6EndLine!! - 1]).contains("})()(ctx.oktaToken);")
        assertThat(pce.k6EndLine!!).isGreaterThan(pce.k6Line!!)
        assertThat(lines[pce.k6EndLine!! - 1]).contains("function get_pce()")
        assertThat(okta.ok).isTrue()

        val js = byName.getValue("id_pce_clean")
        assertThat(js.kind).isEqualTo("Script JavaScript (setValue)")
        assertThat(js.neoloadExpression).contains("context.variableManager.setValue(\"id_pce_clean\", jsonObj.string);")
        assertThat(js.k6Expression).isEqualTo("ctx.idPceClean = jsonObj.string;")
        assertThat(js.ok).isTrue()

        val orphan = byName.getValue("var_redirect_state")
        assertThat(orphan.kind).isEqualTo("Référence non définie")
        assertThat(orphan.location).isEqualTo("/orphan")
        assertThat(orphan.k6Name).isEqualTo("__ENV.VAR_REDIRECT_STATE || 'var_redirect_state'")
        assertThat(orphan.ok).isFalse()
        assertThat(orphan.problems.single()).contains("non résolue")
    }
}

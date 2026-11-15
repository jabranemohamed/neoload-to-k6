package com.neotys.k6.generator

import com.neotys.k6.converter.LiveConverter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

class FlowControlGeneratorTest {

    @TempDir
    lateinit var tempDir: Path

    /**
     * Vega TR01 (« ${var_est_recevable} == true ») : the right operand is the text `true`, not a variable. It used to
     * become `ctx.true` (undefined), so the branch that creates the request was never played by k6.
     */
    @Test
    fun `condition operands - literal words stay literals, bare variable names are resolved`() {
        val dir = tempDir.resolve("Cond")
        Files.createDirectories(dir)
        dir.resolve("Cond.nlp").writeText("project.name=Cond\nproject.config.path=repository.xml\n")
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="app.example.com" port="443" ssl="true" uid="s"/>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="P">
                <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="p0"/><weighted-embedded-action uid="if1"/><weighted-embedded-action uid="if2"/>
                </actions-container>
              </virtual-user>
              <http-page name="/recevabilite" uid="p0"><embedded-action>r0</embedded-action></http-page>
              <http-page name="/demande" uid="p1"><embedded-action>r1</embedded-action></http-page>
              <http-page name="/liste" uid="p2"><embedded-action>r2</embedded-action></http-page>
              <http-action actionType="1" method="GET" name="/recevabilite" path="/recevabilite" serverUid="s" uid="r0" recordedResponseCode="200">
                <variable-extractor name="var_est_recevable" uid="e1" extractType="5" regExp="est_recevable&quot;:(.*?)\}" matchNumber="1" defaultValue="false"/>
                <variable-extractor name="var_nombre_total" uid="e2" extractType="5" regExp="total=(\d+)" matchNumber="1" defaultValue="0"/>
              </http-action>
              <http-action actionType="1" method="POST" name="/demande" path="/demande" serverUid="s" uid="r1" recordedResponseCode="200"/>
              <http-action actionType="1" method="GET" name="/liste" path="/liste" serverUid="s" uid="r2" recordedResponseCode="200"/>
              <if-action name="condition" uid="if1">
                <conditions><condition operand1="${'$'}{var_est_recevable}" operator="Equals" operand2="true"/></conditions>
                <then-container><weighted-embedded-action uid="p1"/></then-container>
              </if-action>
              <if-action name="total" uid="if2">
                <conditions><condition operand1="var_nombre_total" operator="GREATER" operand2="0"/></conditions>
                <then-container><weighted-embedded-action uid="p2"/></then-container>
              </if-action>
            </repository>
        """.trimIndent())
        val lc = LiveConverter()
        val k6 = lc.convert(lc.load(dir), "P").content
        assertThat(k6)
            .contains("if (`\${ctx.varEstRecevable}` === 'true')")
            .doesNotContain("ctx.true")
            .contains("if (Number(`\${ctx.varNombreTotal}`) > Number('0'))")
    }
}

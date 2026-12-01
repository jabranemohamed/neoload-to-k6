package com.neotys.k6.converter

import com.neotys.k6.model.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.writeText

/**
 * NeoLoad Runtime (scenario.xml in config.zip) → k6 scenario file: duration policies,
 * load variation policies, start/stop delays, exec functions and source map.
 */
class ScenarioConversionTest {

    @TempDir
    lateinit var tempDir: Path

    private val repository = """
        <?xml version="1.0" encoding="UTF-8"?>
        <repository>
          <http-server hostname="api.example.com" port="443" ssl="true" uid="api.example.com"/>
          <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Parcours A">
            <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
            <actions-container clearUserIterationDataMode="AUTO" element-number="1" execution-type="0" weightsEnabled="false">
              <weighted-embedded-action uid="req-a"/>
            </actions-container>
            <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
          </virtual-user>
          <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Parcours B">
            <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
            <actions-container clearUserIterationDataMode="AUTO" element-number="1" execution-type="0" weightsEnabled="false">
              <weighted-embedded-action uid="req-b"/>
            </actions-container>
            <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
          </virtual-user>
          <http-action actionType="1" method="GET" name="/a" path="/a" serverUid="api.example.com" uid="req-a"/>
          <http-action actionType="1" method="GET" name="/b" path="/b" serverUid="api.example.com" uid="req-b"/>
          <population uid="Pop_Mixte">
            <split factor="70.0" virtualUserUid="Parcours A"/>
            <split factor="30.0" virtualUserUid="Parcours B"/>
          </population>
          <population uid="Pop_Rampe">
            <split factor="100.0" virtualUserUid="Parcours A"/>
          </population>
          <population uid="Pop_Pics">
            <split factor="100.0" virtualUserUid="Parcours B"/>
          </population>
          <population uid="Pop_Iterations">
            <split factor="100.0" virtualUserUid="Parcours B"/>
          </population>
        </repository>
    """.trimIndent()

    private val scenarioXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <scenarios>
          <scenario uid="Charge" slaProfileEnabled="false">
            <description>Scénario de charge</description>
            <population-policy name="Pop_Mixte">
              <duration-policy-entry iterations="1" time="300" timeUnit="0" type="2"/>
              <volume-policy-entry><constant-volume-policy iterationNumber="1" userNumber="10"/></volume-policy-entry>
              <start-stop-policy-entry start-delay="30000" start-type="0" stop-delay="60000" stop-type="0"/>
            </population-policy>
            <population-policy name="Pop_Rampe">
              <duration-policy-entry iterations="1" time="10" timeUnit="1" type="2"/>
              <volume-policy-entry><rampup-volume-policy delayIncrement="30.0" delayTypeIncrement="1" initialUserNumber="2" iterationNumber="1" maxUserNumber="20" userIncrement="2"/></volume-policy-entry>
              <start-stop-policy-entry start-delay="0" start-type="0" stop-delay="0" stop-type="0"/>
            </population-policy>
            <population-policy name="Pop_Pics">
              <duration-policy-entry iterations="1" time="4" timeUnit="1" type="2"/>
              <volume-policy-entry><peaks-volume-policy defaultDelay="60.0" defaultDelayType="1" defaultUserNumber="2" iterationNumber="1" peakDelay="1.0" peakDelayType="2" peakUserNumber="10" startPoint="0"/></volume-policy-entry>
              <start-stop-policy-entry start-delay="0" start-type="0" stop-delay="0" stop-type="0"/>
            </population-policy>
            <population-policy name="Pop_Iterations">
              <duration-policy-entry iterations="50" time="0" timeUnit="0" type="1"/>
              <volume-policy-entry><constant-volume-policy iterationNumber="50" userNumber="5"/></volume-policy-entry>
              <start-stop-policy-entry start-delay="0" start-type="0" stop-delay="0" stop-type="0"/>
            </population-policy>
          </scenario>
          <scenario uid="Sans limite" slaProfileEnabled="false">
            <population-policy name="Pop_Rampe">
              <duration-policy-entry iterations="1" time="0" timeUnit="0" type="0"/>
              <volume-policy-entry><constant-volume-policy iterationNumber="1" userNumber="1"/></volume-policy-entry>
            </population-policy>
          </scenario>
        </scenarios>
    """.trimIndent()

    private fun writeProject(): Path {
        val dir = tempDir.resolve("Runtime")
        Files.createDirectories(dir)
        dir.resolve("Runtime.nlp").writeText("project.name=Runtime\nproject.config.path=config.zip\nproject.config.storage=ZIP\n")
        ZipOutputStream(Files.newOutputStream(dir.resolve("config.zip"))).use { zip ->
            zip.putNextEntry(ZipEntry("repository.xml")); zip.write(repository.toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("scenario.xml")); zip.write(scenarioXml.toByteArray()); zip.closeEntry()
        }
        return dir
    }

    @Test
    fun `should parse duration policies, start and stop delays`() {
        val loaded = LiveConverter().load(writeProject())
        assertThat(loaded.scenarioNames).containsExactly("Charge", "Sans limite")
        val charge = loaded.project.scenarios.first()
        assertThat(charge.description).isEqualTo("Scénario de charge")

        val mixte = charge.populations.first { it.name == "Pop_Mixte" }
        assertThat(mixte.durationPolicy).isEqualTo(ByTime("5m"))
        assertThat(mixte.startDelay).isEqualTo("30s")
        assertThat(mixte.stopDelay).isEqualTo("1m")
        assertThat((mixte.loadPolicy as ConstantLoad).users).isEqualTo(10)

        val rampe = charge.populations.first { it.name == "Pop_Rampe" }
        assertThat(rampe.durationPolicy).isEqualTo(ByTime("10m"))
        val ramp = rampe.loadPolicy as RampupLoad
        assertThat(ramp.minUsers).isEqualTo(2)
        assertThat(ramp.maxUsers).isEqualTo(20)
        assertThat(ramp.incrementUsers).isEqualTo(2)
        assertThat(ramp.incrementEvery).isEqualTo("30s")

        val pics = charge.populations.first { it.name == "Pop_Pics" }
        val peaks = pics.loadPolicy as PeaksLoad
        assertThat(peaks.minimum).isEqualTo(ConstantLoad(2, "60s"))
        assertThat(peaks.maximum).isEqualTo(ConstantLoad(10, "1m"))

        assertThat(charge.populations.first { it.name == "Pop_Iterations" }.durationPolicy).isEqualTo(ByIterations(50))
        assertThat(loaded.project.scenarios[1].populations.single().durationPolicy).isEqualTo(NoLimit)
    }

    @Test
    fun `should generate one k6 scenario per population with exec functions and stages`() {
        val converter = LiveConverter()
        val live = converter.convertScenario(converter.load(writeProject()), "Charge")
        val js = live.content

        assertThat(live.fileName).isEqualTo("charge.js")
        assertThat(live.populationNames).containsExactly("Pop_Mixte", "Pop_Rampe", "Pop_Pics", "Pop_Iterations")
        assertThat(js).contains("import * as path_parcoursA from '../scripts/parcours-a.js';")
        assertThat(js).contains("import * as path_parcoursB from '../scripts/parcours-b.js';")

        // constant + by time + delays
        assertThat(js).contains("popMixte: {")
        assertThat(js).contains("exec: 'popMixte',")
        assertThat(js).contains("executor: 'constant-vus',")
        assertThat(js).contains("vus: 10,")
        assertThat(js).contains("duration: '5m',")
        assertThat(js).contains("startTime: '30s',")
        assertThat(js).contains("gracefulStop: '1m',")
        // ramp-up: 2 → 20 by +2 every 30s = 9 steps = 4m30s, then hold until 10m
        assertThat(js).contains("executor: 'ramping-vus',")
        assertThat(js).contains("startVUs: 2,")
        assertThat(js).contains("{ duration: '4m30s', target: 20 }")
        assertThat(js).contains("{ duration: '5m30s', target: 20 }")
        // peaks: 2 VU 60s / 10 VU 1m, 4 min → 2 cycles
        assertThat(js.split("{ duration: '1m', target: 10 }").size - 1).isEqualTo(2)
        // by iteration
        assertThat(js).contains("executor: 'per-vu-iterations'")
        assertThat(js).contains("iterations: 50,")
        // exec functions: one User Path per virtual user for the mixed population (like NeoLoad)
        assertThat(js).contains("export function popMixte() {")
        assertThat(js).contains("const mix_popMixte = [[70, path_parcoursA], [30, path_parcoursB]];")
        assertThat(js).contains("return up_popMixte.default();")
        // Init runs per VU inside each path's default function: no global setup(), End in teardown()
        assertThat(js).doesNotContain("export function setup()")
        assertThat(js).contains("export function teardown() {")
        assertThat(js).contains("if (path_parcoursA.teardown) path_parcoursA.teardown();")
        assertThat(js).doesNotContain("@nl:")

        // source map: scenario → options → population → load/duration/start-stop
        val scenario = live.nodes.single()
        assertThat(scenario.kind).isEqualTo("scenario")
        val options = scenario.children.first { it.kind == "options" }
        val populations = options.children.filter { it.kind == "population" }
        assertThat(populations.map { it.name }).containsExactly("Pop_Mixte", "Pop_Rampe", "Pop_Pics", "Pop_Iterations")
        val mixte = populations[0]
        assertThat(mixte.detail).isEqualTo("constant 10 VU · 5m")
        assertThat(mixte.children.map { it.kind }).containsExactly("load-policy", "duration-policy", "start-stop", "start-stop")
        assertThat(js.lines()[mixte.startLine - 1]).contains("// Population Pop_Mixte")
        assertThat(js.lines()[mixte.endLine - 1].trim()).isEqualTo("},")
        assertThat(scenario.children.map { it.kind }).contains("imports", "exec-functions", "lifecycle")
    }

    @Test
    fun `no limit duration policy should fall back to an overridable duration with a warning`() {
        val converter = LiveConverter()
        val live = converter.convertScenario(converter.load(writeProject()), "Sans limite")
        assertThat(live.content).contains("duration: __ENV.DURATION || '1h'")
        assertThat(live.warnings).anyMatch { it.contains("No limit") }
    }
}

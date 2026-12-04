package com.neotys.k6.validate

import com.neotys.k6.model.*
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.writeText

/** "Lancer" of the Runtime K6 tab: scaled scenario, planned duration, live metrics of a real k6 run. */
class K6ScenarioRunnerTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `scales every load policy and keeps at least one VU`() {
        val scenario = Scenario("S", populations = listOf(
            PopulationPolicy("A", ConstantLoad(70, "10m"), duration = "16h25m"),
            PopulationPolicy("B", RampupLoad(minUsers = 14, maxUsers = 70, incrementUsers = 14, incrementEvery = "1m")),
            PopulationPolicy("C", PeaksLoad(ConstantLoad(2, "1m"), ConstantLoad(30, "1m"))),
            PopulationPolicy("D", CustomLoad(listOf(LoadNode(0, 0), LoadNode(60, 40)), maxUsers = 40)),
        ))
        val scaled = K6ScenarioRunner.scale(scenario, 10)
        assertThat((scaled.populations[0].loadPolicy as ConstantLoad).users).isEqualTo(7)
        val ramp = scaled.populations[1].loadPolicy as RampupLoad
        assertThat(listOf(ramp.minUsers, ramp.maxUsers, ramp.incrementUsers)).containsExactly(1, 7, 1)
        val peaks = scaled.populations[2].loadPolicy as PeaksLoad
        assertThat(listOf(peaks.minimum.users, peaks.maximum.users)).containsExactly(1, 3)
        assertThat((scaled.populations[3].loadPolicy as CustomLoad).nodes.map { it.users }).containsExactly(0, 4)
        assertThat(scaled.populations.sumOf { K6ScenarioRunner.maxUsers(it.loadPolicy) }).isEqualTo(7 + 7 + 3 + 4)
        assertThat(K6ScenarioRunner.plannedSeconds(scenario.populations[0])).isEqualTo(16 * 3600L + 25 * 60)
        assertThat(K6ScenarioRunner.plannedSeconds(PopulationPolicy("E", ConstantLoad(1, "1m"), startDelay = "30s", duration = "2m"))).isEqualTo(150)
        assertThat(K6ScenarioRunner.plannedSeconds(PopulationPolicy("F", ConstantLoad(1, "1m"), durationPolicy = ByIterations(5)))).isNull()
    }

    @Test
    fun `computes exact percentiles per transaction from the raw k6 output`() {
        val line = { g: String, v: Double, ok: Boolean ->
            """{"metric":"http_req_duration","type":"Point","data":{"time":"2026-11-12T10:00:00.000+01:00","value":$v,"tags":{"group":"::$g","expected_response":"$ok"}}}"""
        }
        val lines = (1..100).map { line("01 - Login", it.toDouble(), it != 50) } + line("02 - Liste", 7.0, true)
        val stats = K6RunResults.transactionStats(lines.asSequence())
        val login = stats.first { it.name == "01 - Login" }
        assertThat(listOf(login.count, login.errors)).containsExactly(100L, 1L)
        assertThat(listOf(login.minMs, login.p50Ms, login.p90Ms, login.p95Ms, login.p99Ms, login.maxMs))
            .containsExactly(1.0, 50.0, 90.0, 95.0, 99.0, 100.0)
        assertThat(login.avgMs).isEqualTo(50.5)
        assertThat(stats.map { it.name }).containsExactly("01 - Login", "02 - Liste")
    }

    @Test
    fun `reads the thresholds of a generated scenario file`() {
        val content = """
            export const options = {
              scenarios: { a: { executor: 'constant-vus', vus: 1, duration: '1m' } },
              thresholds: {
                'http_req_duration': ['p(95)<2000'],
                'http_req_failed': ['rate<0.01'],
              },
            };
        """.trimIndent()
        assertThat(K6ScenarioRunner.thresholdsOf(content))
            .containsExactly("http_req_duration" to "p(95)<2000", "http_req_failed" to "rate<0.01")
    }

    @Test
    fun `lists one threshold per condition, sub-metrics included`() {
        val content = """
            export const options = {
              noCookiesReset: true,
              thresholds: {
                'http_req_duration': ['p(95)<500', 'avg<200'],
                "http_req_duration{group:::01 - Home}": ['max<250'],
                http_req_failed: [{ threshold: 'rate<0.01', abortOnFail: true, delayAbortEval: '10s' }],
                'http_reqs': ['count>0'],
                'http_reqs': ['rate>1'],
              },
              scenarios: { a: { executor: 'constant-vus', vus: 1, duration: '1m' } },
            };
        """.trimIndent()
        assertThat(K6ScenarioRunner.thresholdsOf(content)).containsExactly(
            "http_req_duration" to "p(95)<500",
            "http_req_duration" to "avg<200",
            "http_req_duration{group:::01 - Home}" to "max<250",
            "http_req_failed" to "rate<0.01",
            "http_reqs" to "rate>1", // written twice: k6 only sees the last array
        )
        assertThat(K6ScenarioRunner.thresholdsOf("export const options = { vus: 1 };")).isEmpty()
    }

    @Test
    fun `each threshold gets its own state, from the summary export or else the REST API`() {
        val summary = K6ScenarioRunner.summaryThresholds("""
            {"metrics": {
              "http_req_duration": {"avg": 250, "p(95)": 300, "thresholds": {"p(95)<500": false, "avg<200": true}},
              "http_req_duration{group:::01 - Home}": {"max": 100, "thresholds": {"max<250": false}},
              "http_reqs": {"count": 10, "thresholds": {"count>0": {"ok": true}}},
              "vus": {"value": 1}
            }}
        """.trimIndent())
        assertThat(summary).containsOnlyKeys("http_req_duration", "http_req_duration{group:::01 - Home}", "http_reqs")
        assertThat(summary["http_req_duration"]).containsEntry("p(95)<500", false).containsEntry("avg<200", true)
        assertThat(summary["http_reqs"]).containsEntry("count>0", false)

        val mapper = com.fasterxml.jackson.databind.ObjectMapper()
        val samples = mapOf(
            "http_req_duration" to mapper.readTree("""{"avg":250,"min":1,"med":200,"max":600,"p(90)":300,"p(95)":320}"""),
            "http_req_duration{group:::01 - Home}" to mapper.readTree("""{"avg":5,"max":9,"p(95)":8}"""),
        )
        // the base metric is tainted (avg<200 is crossed) but its sub-metric and its p(95) threshold are not
        val tainted = mapOf("http_req_duration" to true, "http_req_duration{group:::01 - Home}" to false, "http_reqs" to null)
        fun live(metric: String, condition: String, n: Int) = K6ScenarioRunner.thresholdState(metric, condition, n, emptyMap(), tainted, samples)
        assertThat(live("http_req_duration", "p(95)<500", 2)).isFalse()            // evaluated on the REST values
        assertThat(live("http_req_duration", "avg<200", 2)).isTrue()
        assertThat(live("http_req_duration", "p(99)<500", 2)).isTrue()            // no p(99) in the sample: the metric's flag
        assertThat(live("http_req_duration{group:::01 - Home}", "max<250", 1)).isFalse() // the sub-metric's own flag
        assertThat(live("http_req_duration", "avg<200", 1)).isTrue()              // alone on its metric: the flag is its state
        assertThat(live("http_reqs", "count>0", 1)).isNull()                      // listed, not evaluated yet
        assertThat(live("http_req_duration{group:::02 - Slow}", "max<250", 1)).isTrue() // unknown to the API: base metric
        // at the end, the summary export wins over the REST API
        assertThat(K6ScenarioRunner.thresholdState("http_req_duration", "avg<200", 2, summary, mapOf("http_req_duration" to false), samples)).isTrue()
        assertThat(K6ScenarioRunner.thresholdState("http_req_duration", "p(95) < 500", 2, summary, tainted, emptyMap())).isFalse()
        assertThat(K6ScenarioRunner.evaluate("rate<0.01", mapper.readTree("""{"rate":0.02}"""))).isTrue()
        assertThat(K6ScenarioRunner.evaluate("count>=3", mapper.readTree("""{"count":3,"rate":1.5}"""))).isFalse()
        assertThat(K6ScenarioRunner.evaluate("avg<200", null)).isNull()
    }

    @Test
    fun `gives each threshold of a real k6 run its own state in the saved result`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/fast") { ex -> val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        server.createContext("/slow") { ex -> Thread.sleep(600); val b = "slow".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        server.start()
        try {
            val port = server.address.port
            val dir = tempDir.resolve("Sla")
            Files.createDirectories(dir)
            dir.resolve("Sla.nlp").writeText("project.name=Sla\nproject.config.path=config.zip\nproject.config.storage=ZIP\n")
            val repository = """
                <?xml version="1.0" encoding="UTF-8"?>
                <repository>
                  <http-server hostname="127.0.0.1" port="$port" ssl="false" uid="local"/>
                  <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Parcours">
                    <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                    <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                      <weighted-embedded-action uid="home"/>
                      <weighted-embedded-action uid="slow"/>
                    </actions-container>
                    <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
                  </virtual-user>
                  <basic-logical-action-container element-number="1" execution-type="0" name="01 - Home" uid="home" weightsEnabled="false">
                    <weighted-embedded-action uid="r1"/>
                  </basic-logical-action-container>
                  <basic-logical-action-container element-number="1" execution-type="0" name="02 - Slow" uid="slow" weightsEnabled="false">
                    <weighted-embedded-action uid="r2"/>
                  </basic-logical-action-container>
                  <http-action actionType="1" method="GET" name="/fast" path="/fast" serverUid="local" uid="r1"/>
                  <http-action actionType="1" method="GET" name="/slow" path="/slow" serverUid="local" uid="r2"/>
                  <population uid="Pop"><split factor="100.0" virtualUserUid="Parcours"/></population>
                </repository>
            """.trimIndent()
            val scenarioXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <scenarios>
                  <scenario uid="Sla" slaProfileEnabled="false">
                    <population-policy name="Pop">
                      <duration-policy-entry iterations="1" time="3" timeUnit="0" type="2"/>
                      <volume-policy-entry><constant-volume-policy iterationNumber="1" userNumber="1"/></volume-policy-entry>
                    </population-policy>
                  </scenario>
                </scenarios>
            """.trimIndent()
            ZipOutputStream(Files.newOutputStream(dir.resolve("config.zip"))).use { zip ->
                zip.putNextEntry(ZipEntry("repository.xml")); zip.write(repository.toByteArray()); zip.closeEntry()
                zip.putNextEntry(ZipEntry("scenario.xml")); zip.write(scenarioXml.toByteArray()); zip.closeEntry()
            }

            val runner = K6ScenarioRunner()
            val options = K6ScenarioRunner.Options(k6Binary = k6!!, loadPercent = 100, maxDurationSeconds = 0, thinkTimes = false)
            val generated = runner.prepare(dir, "Sla", options, tempDir.resolve("work-sla"))
            // /fast answers at once, /slow after 600 ms: avg ≈ 300 ms, p(95) ≈ 600 ms
            val thresholds = """
                thresholds: {
                    'http_req_duration': ['p(95)<5000', 'avg<200'],
                    'http_req_duration{group:::01 - Home}': ['max<400'],
                    'http_req_duration{group:::02 - Slow}': ['max<400'],
                    'http_req_failed': ['rate<0.5'],
                  },
            """.trimIndent()
            val content = generated.scenarioContent.replaceFirst(Regex("""export const options\s*=\s*\{"""), "export const options = {\n  $thresholds")
            Files.writeString(generated.scenarioFile, content)
            val prepared = generated.copy(scenarioContent = content, thresholds = K6ScenarioRunner.thresholdsOf(content))
            assertThat(prepared.thresholds).hasSize(5)

            val log = StringBuilder()
            val results = tempDir.resolve("results-sla")
            val run = runner.start(prepared, options, { line: String -> synchronized(log) { log.appendLine(line) }; Unit }, results, "Sla")
            val deadline = System.currentTimeMillis() + 90_000
            while (!run.finished && System.currentTimeMillis() < deadline) Thread.sleep(250)
            val s = run.snapshot()
            assertThat(run.finished).withFailMessage(log.toString()).isTrue()
            assertThat(s.exitCode).withFailMessage(log.toString()).isEqualTo(99) // thresholds crossed
            assertThat(s.state).isEqualTo(K6ScenarioRunner.State.FINISHED)

            val expected = listOf(
                K6ScenarioRunner.ThresholdStat("http_req_duration", "p(95)<5000", false),
                K6ScenarioRunner.ThresholdStat("http_req_duration", "avg<200", true),
                K6ScenarioRunner.ThresholdStat("http_req_duration{group:::01 - Home}", "max<400", false),
                K6ScenarioRunner.ThresholdStat("http_req_duration{group:::02 - Slow}", "max<400", true),
                K6ScenarioRunner.ThresholdStat("http_req_failed", "rate<0.5", false),
            )
            assertThat(s.thresholds).withFailMessage("${s.thresholds}\n$log").containsExactlyElementsOf(expected)
            assertThat(Files.exists(tempDir.resolve("work-sla").resolve("k6-summary.json"))).isTrue()
            // the same states in result.json (Results → K6 → Seuils (SLA), Résumé)
            val saved = K6RunResults.list(results).single()
            assertThat(saved.thresholds).containsExactlyElementsOf(expected)
            assertThat(saved.slaFailed).isTrue()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `runs a scaled scenario with k6 and reports live metrics until the max duration`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { ex -> val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        server.createContext("/ko") { ex -> ex.sendResponseHeaders(500, -1); ex.close() }
        server.start()
        try {
            val port = server.address.port
            val dir = tempDir.resolve("Run")
            Files.createDirectories(dir)
            dir.resolve("Run.nlp").writeText("project.name=Run\nproject.config.path=config.zip\nproject.config.storage=ZIP\n")
            val repository = """
                <?xml version="1.0" encoding="UTF-8"?>
                <repository>
                  <http-server hostname="127.0.0.1" port="$port" ssl="false" uid="local"/>
                  <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Parcours">
                    <init-container element-number="1" execution-type="0" weightsEnabled="false"/>
                    <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                      <weighted-embedded-action uid="tx"/>
                    </actions-container>
                    <end-container element-number="1" execution-type="0" weightsEnabled="false"/>
                  </virtual-user>
                  <basic-logical-action-container element-number="1" execution-type="0" name="01 - Home" uid="tx" weightsEnabled="false">
                    <weighted-embedded-action uid="r1"/>
                    <weighted-embedded-action uid="r2"/>
                    <weighted-embedded-action uid="d1"/>
                  </basic-logical-action-container>
                  <http-action actionType="1" method="GET" name="/ok" path="/ok" serverUid="local" uid="r1"/>
                  <http-action actionType="1" method="GET" name="/ko" path="/ko" serverUid="local" uid="r2"/>
                  <delay-action delay="200" name="Delay" uid="d1"/>
                  <population uid="Pop"><split factor="100.0" virtualUserUid="Parcours"/></population>
                </repository>
            """.trimIndent()
            val scenarioXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <scenarios>
                  <scenario uid="Local" slaProfileEnabled="false">
                    <population-policy name="Pop">
                      <duration-policy-entry iterations="1" time="60" timeUnit="0" type="2"/>
                      <volume-policy-entry><constant-volume-policy iterationNumber="1" userNumber="10"/></volume-policy-entry>
                    </population-policy>
                  </scenario>
                </scenarios>
            """.trimIndent()
            ZipOutputStream(Files.newOutputStream(dir.resolve("config.zip"))).use { zip ->
                zip.putNextEntry(ZipEntry("repository.xml")); zip.write(repository.toByteArray()); zip.closeEntry()
                zip.putNextEntry(ZipEntry("scenario.xml")); zip.write(scenarioXml.toByteArray()); zip.closeEntry()
            }

            val runner = K6ScenarioRunner()
            val options = K6ScenarioRunner.Options(k6Binary = k6!!, loadPercent = 20, maxDurationSeconds = 4)
            val prepared = runner.prepare(dir, "Local", options, tempDir.resolve("work"))
            assertThat(prepared.neoloadMaxVus).isEqualTo(10)
            assertThat(prepared.maxVus).isEqualTo(2)
            assertThat(prepared.plannedSeconds).isEqualTo(4)
            assertThat(prepared.targets).containsExactly("http://127.0.0.1:$port")
            assertThat(prepared.populationKeys).containsEntry("Pop", "pop")
            assertThat(prepared.scenarioContent).contains("vus: 2,")

            val log = StringBuilder()
            val results = tempDir.resolve("results")
            val run = runner.start(prepared, options, { line: String -> synchronized(log) { log.appendLine(line) }; Unit }, results, "Run")
            val deadline = System.currentTimeMillis() + 90_000
            while (!run.finished && System.currentTimeMillis() < deadline) Thread.sleep(250)
            val s = run.snapshot()

            assertThat(run.finished).withFailMessage(log.toString()).isTrue()
            assertThat(s.state).withFailMessage("${s.error}\n$log").isEqualTo(K6ScenarioRunner.State.FINISHED)
            assertThat(s.stoppedAtMaxDuration).isTrue()
            assertThat(s.requests).withFailMessage(log.toString()).isGreaterThan(0)
            assertThat(s.iterations).isGreaterThan(0)
            assertThat(s.points).isNotEmpty()
            val pop = s.populations.single()
            assertThat(pop.population).isEqualTo("Pop")
            assertThat(pop.requests).isGreaterThan(0)
            assertThat(pop.errors).isGreaterThan(0)
            val home = s.groups.single { it.name == "01 - Home" }
            assertThat(home.count).isGreaterThan(0)
            assertThat(home.errors).isGreaterThan(0)
            assertThat(s.errors.map { it.request to it.status }).contains("GET /ko" to 500)
            assertThat(s.errorRate).isBetween(0.3, 0.7)
            // the clock and the VUs stop with the test
            assertThat(s.vus).isEqualTo(0)
            Thread.sleep(1500)
            assertThat(run.snapshot().elapsedSeconds).isEqualTo(s.elapsedSeconds)

            // the result is saved for the Results K6 tab, with exact per-transaction statistics
            assertThat(s.resultId).withFailMessage(log.toString()).isNotNull()
            val saved = K6RunResults.list(results).single()
            assertThat(saved.id).isEqualTo(s.resultId)
            assertThat(saved.scenario).isEqualTo("Local")
            assertThat(saved.ending).isEqualTo("max-duration")
            assertThat(saved.loadPercent).isEqualTo(20)
            assertThat(saved.points).isNotEmpty()
            val tx = saved.transactions.single { it.name == "01 - Home" }
            assertThat(tx.count).isEqualTo(home.count)
            assertThat(tx.errors).isGreaterThan(0)
            assertThat(tx.minMs).isLessThanOrEqualTo(tx.p50Ms)
            assertThat(tx.p50Ms).isLessThanOrEqualTo(tx.p95Ms)
            assertThat(tx.p95Ms).isLessThanOrEqualTo(tx.maxMs)
            assertThat(K6RunResults.log(results, saved.id)).containsPattern("k6(\\.exe)? run") // k6.exe under Windows
            assertThat(K6RunResults.transactionSeries(results, saved.id, "01 - Home")).isNotEmpty()
            assertThat(K6RunResults.html(saved)).contains("01 - Home").contains("<svg").contains("Résultat k6 — Local")
            assertThat(K6RunResults.rename(results, saved.id, "Run de référence").label).isEqualTo("Run de référence")
            assertThat(K6RunResults.list(results).single().name).isEqualTo("Run de référence")
            K6RunResults.delete(results, saved.id)
            assertThat(K6RunResults.list(results)).isEmpty()
        } finally {
            server.stop(0)
        }
    }
}

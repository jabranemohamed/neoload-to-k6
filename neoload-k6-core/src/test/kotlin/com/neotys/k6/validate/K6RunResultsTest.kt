package com.neotys.k6.validate

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Verdict and automatic observations of the Results K6 summary. */
class K6RunResultsTest {

    private fun tx(name: String, count: Long, p95: Double, errors: Long = 0) =
        K6RunResults.TxStats(name, count, errors, p95 / 4, p95 / 2, p95 / 2, p95 * 0.9, p95, p95, p95)

    private fun result(
        ending: String = "finished", iterations: Long = 10, requests: Long = 400, errorRate: Double = 0.0,
        transactions: List<K6RunResults.TxStats> = emptyList(), errors: List<K6ScenarioRunner.ErrorStat> = emptyList(),
        thresholds: List<K6ScenarioRunner.ThresholdStat> = emptyList(), thinkTimes: Boolean = true, error: String? = null,
        exitCode: Int = 0, populations: List<K6ScenarioRunner.PopulationStat> = emptyList(),
    ) = K6RunResults.Result(
        id = "20261204-184408_TEST", name = "", project = "P", scenario = "TEST", startedAt = 0, durationSeconds = 89,
        loadPercent = 10, maxVus = 1, neoloadMaxVus = 2, maxDurationSeconds = 600, thinkTimes = thinkTimes, applySla = true,
        ending = ending, exitCode = exitCode, error = error, requests = requests, rps = 0.7, avgMs = 361.0, p95Ms = 1183.0,
        errorRate = errorRate, iterations = iterations, transactions = transactions, errors = errors, thresholds = thresholds,
        points = emptyList(), populations = populations, targets = emptyList(), command = emptyList(),
    )

    @Test
    fun `a run stopped by the user or without any finished iteration is partial, not successful`() {
        assertThat(result(ending = "stopped", iterations = 0).status).isEqualTo("partial")
        assertThat(result(ending = "stopped", iterations = 5).status).isEqualTo("partial")
        assertThat(result(ending = "max-duration", iterations = 0).status).isEqualTo("partial")
        assertThat(result(ending = "max-duration", iterations = 3).status).isEqualTo("ok")
        assertThat(result(ending = "finished").status).isEqualTo("ok")
        assertThat(result(ending = "failed", error = "boom").status).isEqualTo("failed")
        val sla = listOf(K6ScenarioRunner.ThresholdStat("http_req_duration", "p(95)<500", true))
        assertThat(result(ending = "stopped", thresholds = sla).status).isEqualTo("failed")
    }

    @Test
    fun `no finished iteration is explained according to how the run ended`() {
        val stopped = K6RunResults.notes(result(ending = "stopped", iterations = 0, requests = 60))
        assertThat(stopped.first().level).isEqualTo("warn")
        assertThat(stopped.first().text).contains("Aucune itération terminée en 1m29s : le run a été arrêté avant la fin de la première itération")
            .doesNotContain("relancez")
        val maxDuration = K6RunResults.notes(result(ending = "max-duration", iterations = 0)).first()
        assertThat(maxDuration.text).contains("dure plus longtemps que la durée max (10m)")
        assertThat(maxDuration.action).contains("durée max plus longue ou sans think times")
        assertThat(K6RunResults.notes(result(iterations = 0, thinkTimes = false)).first().text)
            .contains("chaque itération a été interrompue").doesNotContain("think times")
        assertThat(K6RunResults.notes(result(ending = "failed", iterations = 0, error = "x")).map { it.text })
            .noneMatch { it.startsWith("Aucune itération") }
    }

    @Test
    fun `the counts of the complete output win over the last REST poll of k6`() {
        // k6 exited less than a second after the only iteration of the VU: the REST poll still said 0
        val r = result(iterations = 0, requests = 50, errorRate = 0.0,
            transactions = listOf(tx("A › /p1", 40, 300.0), tx("A › /logout", 20, 200.0, errors = 3)),
            populations = listOf(K6ScenarioRunner.PopulationStat("Pop", "Pop", 1, 60, 3)))
        assertThat(r.finishedIterations).isEqualTo(1)
        assertThat(r.playedRequests).isEqualTo(60)
        assertThat(r.failedRate).isEqualTo(0.05)
        assertThat(r.status).isEqualTo("ok")
        assertThat(K6RunResults.notes(r).map { it.text }).noneMatch { it.startsWith("Aucune itération") }
    }

    @Test
    fun `thresholds reported by the exit code, runs without HTTP and stops after crossed thresholds`() {
        val unknown = listOf(K6ScenarioRunner.ThresholdStat("http_req_duration", "p(95)<500", null))
        val code99 = result(exitCode = 99, thresholds = unknown)
        assertThat(code99.status).isEqualTo("failed")
        assertThat(K6RunResults.notes(code99).first().text).isEqualTo("k6 signale des seuils SLA dépassés (code 99).")
        assertThat(K6RunResults.notes(code99).first().tab).isEqualTo("Journal k6")
        val sap = K6RunResults.notes(result(requests = 0, iterations = 12))
        assertThat(sap.map { it.level }).containsExactly("info")
        assertThat(sap.single().text).startsWith("Aucune requête HTTP")
        val crossed = listOf(K6ScenarioRunner.ThresholdStat("http_req_failed", "rate<0.01", true))
        assertThat(K6RunResults.notes(result(ending = "stopped", thresholds = crossed)).map { it.text })
            .contains("Arrêté par l'utilisateur après 1m29s : résultats partiels.")
    }

    @Test
    fun `failures come first, then errors concentrated on one request, the slowest page and the small samples`() {
        val r = result(
            ending = "failed", error = "exit status 99", errorRate = 0.02,
            transactions = listOf(tx("A › /p1", 2, 9778.0), tx("A › /p2", 40, 400.0), tx("B › /p3", 50, 300.0), tx("B › /p4", 60, 350.0)),
            errors = listOf(K6ScenarioRunner.ErrorStat("POST /x", 500, null, 7), K6ScenarioRunner.ErrorStat("GET /y", 0, "timeout", 1)),
            thresholds = listOf(K6ScenarioRunner.ThresholdStat("http_req_failed", "rate<0.01", true)),
        )
        val notes = K6RunResults.notes(r)
        assertThat(notes.map { it.level }).containsExactly("ko", "ko", "warn", "info", "info")
        assertThat(notes[0].text).isEqualTo("k6 a échoué : exit status 99.")
        assertThat(notes[1].tab).isEqualTo("Seuils (SLA)")
        assertThat(notes[2].text).isEqualTo("87 % des erreurs viennent de POST /x (statut 500).")
        assertThat(notes[3].text).contains("« /p1 » est la page la plus lente").contains("9 778 ms").contains("28× la médiane des pages (350 ms)")
        assertThat(notes[4].text).isEqualTo("1 page(s) sur 4 ont moins de 20 mesures : leur p95 est indicatif.")
    }

    @Test
    fun `can the run be trusted - the answer and its three axes`() {
        val stopped = K6RunResults.trust(result(ending = "stopped", iterations = 0, requests = 60, transactions = listOf(tx("A › /p", 3, 900.0))))
        assertThat(stopped.answer).isEqualTo("Pas encore")
        assertThat(stopped.reason).isEqualTo("les mesures ne couvrent que le début du parcours.")
        assertThat(stopped.axes.map { it.level }).containsExactly("warn", "warn", "none")
        assertThat(stopped.axes[0].text).isEqualTo("arrêté par l'utilisateur après 1m29s · aucune itération terminée")
        assertThat(stopped.axes[2].text).isEqualTo("aucun seuil SLA dans le scénario · aucune erreur sur 60 requêtes")

        val pages = listOf(tx("A › /p1", 30, 500.0), tx("A › /p2", 40, 600.0))
        val respected = listOf(K6ScenarioRunner.ThresholdStat("http_req_duration", "p(95)<2000", false))
        val good = K6RunResults.trust(result(transactions = pages, thresholds = respected))
        assertThat(good.answer).isEqualTo("Oui")
        assertThat(good.axes.map { it.level }).containsExactly("ok", "ok", "ok")
        assertThat(good.reason).isEqualTo("scénario joué jusqu'au bout, mesures suffisantes, seuils SLA respectés.")

        val crossed = listOf(K6ScenarioRunner.ThresholdStat("http_req_failed", "rate<0.01", true))
        assertThat(K6RunResults.trust(result(transactions = pages, thresholds = crossed)).answer).isEqualTo("Oui, et il signale un problème")
        val cut = K6RunResults.trust(result(ending = "max-duration", iterations = 3, transactions = pages))
        assertThat(cut.answer).isEqualTo("Oui, avec réserves")
        assertThat(cut.reason).isEqualTo("exécution : coupé à la durée max (10m) · 3 itération(s) terminée(s).")
        assertThat(K6RunResults.trust(result(ending = "failed", error = "x")).answer).isEqualTo("Non")
    }

    @Test
    fun `the measured value of a threshold comes from the saved statistics when it can`() {
        val r = result(transactions = listOf(tx("01 - Home", 30, 800.0)))
        fun m(metric: String, conditions: String) = K6RunResults.measured(r, K6ScenarioRunner.ThresholdStat(metric, conditions, null))
        assertThat(m("http_req_duration", "p(95)<2000")).isEqualTo("1 183 ms")
        assertThat(m("http_req_duration", "avg<200, p(95)<2000")).isEqualTo("avg 361 ms, p(95) 1 183 ms")
        assertThat(m("http_req_duration{group:::01 - Home}", "p(90)<1000")).isEqualTo("720 ms")
        assertThat(m("http_req_failed", "rate<0.01")).isEqualTo("0 %")
        assertThat(m("http_reqs", "rate>1")).isEqualTo("0,7 req/s")
        assertThat(m("http_req_duration", "p(99)<3000")).isNull()
        assertThat(m("http_req_duration{group:::Inconnue}", "p(95)<1000")).isNull()
    }

    @Test
    fun `the reference run is the previous comparable one, and only real changes are highlighted`() {
        val old = result().copy(id = "a", startedAt = 1000, p95Ms = 800.0, avgMs = 300.0)
        val otherLoad = result().copy(id = "b", startedAt = 2000, loadPercent = 20)
        val noIteration = result(iterations = 0).copy(id = "c", startedAt = 3000)
        val cur = result().copy(id = "d", startedAt = 4000)
        assertThat(K6RunResults.reference(cur, listOf(cur, noIteration, otherLoad, old))).isEqualTo(old)
        assertThat(K6RunResults.reference(old, listOf(cur, noIteration, otherLoad, old))).isNull()
        val deltas = K6RunResults.compare(cur, old)
        assertThat(deltas[0]).isEqualTo(K6RunResults.Delta("p95", "800 ms", "1 183 ms", "+48 %", true, true))
        assertThat(deltas[1].change).isEqualTo("+20 %")
        assertThat(deltas[1].significant).isFalse()  // +61 ms: under 100 ms
        val text = K6RunResults.summaryText(cur, old)
        assertThat(text).contains("Peut-on se fier à ce run ? Oui").contains("Par rapport au run du").contains("p95 800 ms → 1 183 ms (+48 %)")
        assertThat(K6RunResults.summaryText(result(ending = "stopped", iterations = 0))).contains("Pas encore").contains("Que faire : Relancer")
    }

    @Test
    fun `verdict texts follow the data - no iteration, no HTTP, errors outside the SLA, empty reference, report`() {
        val noIteration = result(ending = "finished", iterations = 0)
        assertThat(K6RunResults.statusTitle(noIteration)).isEqualTo("⚠ Aucune itération terminée — résultats partiels")
        assertThat(noIteration.reason).isEqualTo("Scénario terminé sans itération complète")
        assertThat(K6RunResults.statusTitle(result(ending = "stopped", iterations = 0))).isEqualTo("⚠ Interrompu — résultats partiels")

        val sap = K6RunResults.trust(result(requests = 0, iterations = 12))
        assertThat(sap.answer).isEqualTo("Oui")
        assertThat(sap.reason).contains("actions non HTTP").doesNotContain("mesures suffisantes")

        val pagesWithErrors = listOf(tx("A › /p1", 30, 500.0, errors = 3), tx("A › /p2", 40, 600.0))
        val p95Only = listOf(K6ScenarioRunner.ThresholdStat("http_req_duration", "p(95)<2000", false))
        val withErrors = K6RunResults.trust(result(transactions = pagesWithErrors, thresholds = p95Only))
        assertThat(withErrors.axes[2].level).isEqualTo("warn")
        assertThat(withErrors.answer).isEqualTo("Oui, avec réserves")
        val failedOk = listOf(K6ScenarioRunner.ThresholdStat("http_req_failed", "rate<0.10", false))
        assertThat(K6RunResults.trust(result(transactions = pagesWithErrors, thresholds = failedOk)).axes[2].level).isEqualTo("ok")

        val emptyRef = result().copy(id = "a", startedAt = 1, rps = 0.0, avgMs = 0.0, p95Ms = 0.0)
        val deltas = K6RunResults.compare(result().copy(id = "b", startedAt = 2), emptyRef)
        assertThat(deltas.filter { it.label != "erreurs" }.map { it.change }).containsOnly("n/d")
        assertThat(deltas.none { it.significant }).isTrue()

        val r = result(transactions = pagesWithErrors).copy(command = listOf("k6", "run", "C:\\Mes scripts\\s.js"),
            points = listOf(K6ScenarioRunner.Point(1, 1, 1.0, 1.0, 1.0, 0)), maxVus = 3)
        assertThat(K6RunResults.loadText(r)).isEqualTo("3 VU prévus (10 % des 2 VU NeoLoad) · pic atteint 1 VU")
        assertThat(K6RunResults.html(r)).contains(K6RunResults.loadText(r)).contains("k6 run &quot;C:\\Mes scripts\\s.js&quot;".replace("&quot;", "\""))
            .contains(K6RunResults.fmtPct(r.failedRate))
    }

    @Test
    fun `a successful run has nothing to report, page names are split for display`() {
        assertThat(K6RunResults.notes(result(transactions = listOf(tx("A › /p1", 30, 500.0), tx("A › /p2", 30, 520.0))))).isEmpty()
        assertThat(K6RunResults.pageOf("A › B › /page")).isEqualTo("/page")
        assertThat(K6RunResults.parentOf("A › B › /page")).isEqualTo("A › B")
        assertThat(K6RunResults.parentOf("(hors transaction)")).isEmpty()
        assertThat(K6RunResults.html(result(ending = "stopped", iterations = 0))).contains("Interrompu").contains("Aucune itération terminée")
    }
}

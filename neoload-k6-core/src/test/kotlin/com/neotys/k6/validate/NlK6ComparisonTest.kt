package com.neotys.k6.validate

import com.neotys.k6.model.*
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test

/** "Compare validation NL vs K6": pairing of NeoLoad and k6 requests, medians, flags, groups. */
class NlK6ComparisonTest {

    private fun req(uid: String?, path: String, method: HttpMethod = HttpMethod.GET, rec: Int? = 200) =
        RequestStep(Request(name = path, url = path, method = method, uid = uid, recordedStatus = rec))

    private val userPath = UserPath(
        name = "P",
        init = Container(steps = listOf(req("u0", "/login", HttpMethod.POST))),
        actions = Container(steps = listOf(
            TransactionStep(Transaction("01 Home", steps = listOf(
                req("u1", "/home"),
                TransactionStep(Transaction("/api", steps = listOf(req("u2", "/api/sessions?x=1")))),
                req("u3", "/styles/app.css"),
            ))),
            req(null, "/no-uid"),
        )),
    )

    private fun nl(uid: String?, url: String, ms: Double, status: Int = 200, method: String = "GET") =
        NlK6Comparison.NlSample(uid, method, url, status, ms, ms, false, 100)

    private fun tr(id: Int, ms: Double, status: Int = 200, skipped: Boolean = false, timings: List<Double> = listOf(5.0, 20.0, 30.0, 1.0, ms - 2, 1.0)) =
        K6Validator.Trace(id, 0, skipped, 200, "GET", "https://h/x", emptyMap(), "", status, "HTTP/2.0", "https://h/x",
            emptyMap(), "", 10, ms, null, 0, emptyList(), 0L, timings)

    @Test
    fun `pairs by uid, falls back on method and path, compares medians`() {
        val nlRounds = listOf(
            listOf(nl("u0", "https://h/login", 100.0, method = "POST"), nl("u1", "https://h/home", 300.0), nl("u2", "https://h/api/sessions?x=1", 600.0),
                nl("u3", "https://h/styles/app.css", 50.0), nl(null, "https://h/no-uid", 80.0), nl("zz", "https://other/unknown", 10.0)),
            listOf(nl("u0", "https://h/login", 120.0, method = "POST"), nl("u1", "https://h/home", 310.0), nl("u2", "https://h/api/sessions?x=1", 700.0),
                nl("u3", "https://h/styles/app.css", 55.0), nl(null, "https://h/no-uid", 90.0)),
            listOf(nl("u0", "https://h/login", 110.0, method = "POST"), nl("u1", "https://h/home", 305.0), nl("u2", "https://h/api/sessions?x=1", 650.0, status = 500),
                nl("u3", "https://h/styles/app.css", 60.0), nl(null, "https://h/no-uid", 85.0)),
        )
        val k6Round = listOf(tr(0, 105.0), tr(1, 290.0), tr(2, 1300.0), tr(3, 0.0, skipped = true), tr(4, 88.0))
        val r = NlK6Comparison.compare(userPath, nlRounds, listOf(k6Round, k6Round, k6Round))

        assertThat(r.items.map { it.label }).containsExactly("POST /login", "GET /home", "GET /api/sessions", "GET /styles/app.css", "GET /no-uid")
        assertThat(r.items.map { it.group }).containsExactly("Init", "01 Home", "01 Home", "01 Home", "Actions")
        assertThat(r.items[2].location).isEqualTo("/api")
        assertThat(r.items[0].nlMedian).isEqualTo(110.0)
        assertThat(r.items[4].nl).containsExactly(80.0, 90.0, 85.0) // paired without uid
        assertThat(r.unmatchedNl.map { it.url }).containsExactly("https://other/unknown")

        val api = r.items[2]
        assertThat(api.nlMedian).isEqualTo(650.0)
        assertThat(api.k6Median).isEqualTo(1300.0)
        assertThat(api.deltaPercent!!).isCloseTo(100.0, within(0.01))
        assertThat(api.flagged(r.options)).isTrue()
        assertThat(api.statusDiffers).isTrue() // last NeoLoad round got a 500
        assertThat(r.items[1].flagged(r.options)).isFalse() // 290 vs 305: -5 %

        val css = r.items[3]
        assertThat(css.k6Skipped).isTrue()
        assertThat(css.compared).isFalse()
        assertThat(r.k6Ignored).isEqualTo(1)

        assertThat(r.compared).hasSize(4)
        assertThat(r.nlTotal).isEqualTo(110.0 + 305.0 + 650.0 + 85.0)
        assertThat(r.k6Total).isEqualTo(105.0 + 290.0 + 1300.0 + 88.0)
        assertThat(r.groups.map { it.name }).containsExactly("Init", "01 Home", "Actions")
        assertThat(r.groups[1].nl).isEqualTo(305.0 + 650.0)
        assertThat(r.flagged.map { it.path }).containsExactly("/api/sessions")
        assertThat(r.csv().lines()[3]).startsWith("Actions;01 Home;/api;GET;/api/sessions;650;1300;650;100;500;200;200;oui")
    }

    @Test
    fun `adds the connection set-up to k6 on demand and sums repeated requests`() {
        val loop = UserPath(name = "L", actions = Container(steps = listOf(LoopStep(Loop(count = 2, steps = listOf(req("a", "/a")))))))
        val nlRound = listOf(nl("a", "https://h/a", 100.0), nl("a", "https://h/a", 120.0))
        val k6Round = listOf(tr(0, 90.0), tr(0, 100.0))
        val plain = NlK6Comparison.compare(loop, listOf(nlRound), listOf(k6Round))
        assertThat(plain.items.single().nl).containsExactly(220.0)
        assertThat(plain.items.single().k6).containsExactly(190.0)
        val withConnect = NlK6Comparison.compare(loop, listOf(nlRound), listOf(k6Round), NlK6Comparison.Options(includeK6Connect = true))
        assertThat(withConnect.items.single().k6).containsExactly(190.0 + 2 * 55.0)
        assertThat(withConnect.items.single().k6TimingMedians[2]).isEqualTo(30.0)
    }

    @Test
    fun `reads NeoLoad's request line`() {
        assertThat(NlK6Comparison.parseRequestLine("GET https://h/x?y=1 HTTP/2.0\r\naccept: */*")).isEqualTo("GET" to "https://h/x?y=1")
        assertThat(NlK6Comparison.pathOf("https://h:8443/a/b?c=d")).isEqualTo("/a/b")
        assertThat(NlK6Comparison.pathOf("https://h")).isEqualTo("/")
    }
}

package com.neotys.k6.generator

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ScriptOptimizerTest {

    @Test
    fun `should extract repeated string literals into constants`() {
        val script = buildString {
            appendLine("import http from 'k6/http';")
            appendLine()
            repeat(4) {
                appendLine("const res$it = http.get(url, { headers: { 'Accept': 'application/json; charset=utf-8' } });")
            }
        }

        val result = ScriptOptimizer.optimize(script)

        assertThat(result).contains("const CONTENT_TYPE_JSON_UTF8 = 'application/json; charset=utf-8';")
        assertThat(result).contains("'Accept': CONTENT_TYPE_JSON_UTF8")
    }

    @Test
    fun `should never replace quoted object keys`() {
        // Replacing a quoted key with an identifier would change the actual key name
        val script = buildString {
            appendLine("import http from 'k6/http';")
            repeat(4) {
                appendLine("http.get(url, { headers: { 'Sec-Fetch-Dest-Extra': 'Sec-Fetch-Dest-Extra' } });")
            }
        }

        val result = ScriptOptimizer.optimize(script)

        // The key must stay a quoted literal even if the same string was extracted as a value
        assertThat(result).contains("'Sec-Fetch-Dest-Extra':")
    }

    @Test
    fun `should not be confused by apostrophes inside template literals`() {
        // Apostrophes in French text inside backticks used to shift quote pairing and
        // corrupt the surrounding code (phantom literals spanning code segments)
        val script = buildString {
            appendLine("import http from 'k6/http';")
            repeat(4) {
                appendLine("const res$it = http.post(url, `l'adresse de l'utilisateur`, { redirects: 0, tags: { name: '/page-$it' } });")
                appendLine("check(res$it, { 'status is 200 verification': (r) => r.status === 200 });")
            }
        }

        val result = ScriptOptimizer.optimize(script)

        // Code around the template literals must remain intact
        assertThat(result).contains("redirects: 0, tags: {")
        assertThat(result).contains("`l'adresse de l'utilisateur`")
    }

    @Test
    fun `should not overflow on very long single-line strings`() {
        // The old regex-based scanner blew the stack on large single-line bodies
        val hugeBody = "x".repeat(500_000)
        val script = "const body = '$hugeBody';\nconst other = 'small';\n"

        // Must not throw StackOverflowError
        val result = ScriptOptimizer.optimize(script)

        assertThat(result).contains(hugeBody)
    }

    @Test
    fun `should skip comments and regex literals`() {
        val script = buildString {
            appendLine("// comment with 'quoted text here' inside")
            appendLine("let m = body.match(/pattern with 'quote' inside/);")
            repeat(4) {
                appendLine("doSomething('repeated-literal-value');")
            }
        }

        val result = ScriptOptimizer.optimize(script)

        // Comment and regex must be untouched
        assertThat(result).contains("// comment with 'quoted text here' inside")
        assertThat(result).contains("/pattern with 'quote' inside/")
        // The real literal is still extracted
        assertThat(result).contains("const REPEATED_LITERAL_VALUE = 'repeated-literal-value';")
    }
}

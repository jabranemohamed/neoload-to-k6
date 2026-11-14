package com.neotys.k6.playwright

import com.neotys.k6.converter.LiveConverter
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.writeText

/** NeoLoad User Path → Playwright (API and browser modes), export, and a real run against a local site. */
class PlaywrightGeneratorTest {

    @TempDir
    lateinit var tempDir: Path

    private val home = """<html><head><link rel="stylesheet" href="/style.css"></head><body><h1>Accueil</h1><a href="/login">Se connecter</a></body></html>"""
    private val login = """<html><body><form id="f" action="/session" method="post">
        <label for="user">Identifiant</label><input id="user" name="user"><input type="password" name="pwd">
        <input type="hidden" name="csrf" value="abc"><button type="submit">Valider</button></form></body></html>"""
    private val space = """<html><body><p>Bienvenue</p><button onclick="fetch('/api/orders').then(r => r.json()).then(j => document.getElementById('n').textContent = j.count)">Commandes</button><span id="n"></span>
        <script>fetch('/api/profile')</script></body></html>"""

    /** A NeoLoad project recorded on [port]: home page, link to /login, form POST /session (302 → /space), API calls. */
    private fun project(port: Int): Path {
        val dir = tempDir.resolve("Shop")
        Files.createDirectories(dir.resolve("recorded-responses"))
        dir.resolve("Shop.nlp").writeText("project.name=Shop\nproject.config.path=repository.xml\n")
        dir.resolve("recorded-responses/res_home").writeText(home)
        dir.resolve("recorded-responses/res_login").writeText(login)
        dir.resolve("recorded-responses/res_space").writeText(space)
        dir.resolve("recorded-responses/res_profile").writeText("""{"name":"Alice","token":"tok-REC"}""")
        val nav = """<header name="sec-fetch-dest" value="document"/><header name="sec-fetch-mode" value="navigate"/>"""
        val xhr = """<header name="sec-fetch-dest" value="empty"/><header name="sec-fetch-mode" value="cors"/>"""
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="127.0.0.1" port="$port" ssl="false" uid="local"/>
              <variable-constant name="User" constantValue="alice" uid="v1"/>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="P">
                <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="t1"/>
                  <weighted-embedded-action uid="t2"/>
                  <weighted-embedded-action uid="t3"/>
                </actions-container>
              </virtual-user>
              <http-page name="01 Accueil" uid="t1"><embedded-action>r1</embedded-action><embedded-action>r1b</embedded-action><embedded-action>r2</embedded-action></http-page>
              <http-page name="02 Connexion" uid="t2"><embedded-action>r3</embedded-action><embedded-action>r4</embedded-action><embedded-action>r5</embedded-action><embedded-action>r6</embedded-action></http-page>
              <http-page name="03_Cliquer sur Commandes" uid="t3"><embedded-action>r7</embedded-action></http-page>
              <http-action actionType="1" method="GET" name="/" path="/" serverUid="local" uid="r1" recordedResponseCode="200">$nav
                <responsePageFileDescription>recorded-responses/res_home</responsePageFileDescription>
                <responseHeaders>HTTP/1.1 200 OK&#xd;
            content-type: text/html</responseHeaders>
              </http-action>
              <http-action actionType="1" method="GET" name="/style.css" path="/style.css" serverUid="local" uid="r1b" recordedResponseCode="200"/>
              <http-action actionType="1" method="GET" name="/login" path="/login" serverUid="local" uid="r2" recordedResponseCode="200">$nav
                <responsePageFileDescription>recorded-responses/res_login</responsePageFileDescription>
                <responseHeaders>HTTP/1.1 200 OK&#xd;
            content-type: text/html</responseHeaders>
              </http-action>
              <http-action actionType="1" method="POST" name="/session" path="/session" serverUid="local" uid="r3" recordedResponseCode="302">$nav
                <header name="Content-Type" value="application/x-www-form-urlencoded"/>
                <textPostContent><![CDATA[user=${'$'}{User}&pwd=S3cret&csrf=abc]]></textPostContent>
              </http-action>
              <http-action actionType="2" method="GET" name="/space" path="/space" serverUid="local" uid="r4" recordedResponseCode="200">$nav
                <responsePageFileDescription>recorded-responses/res_space</responsePageFileDescription>
                <responseHeaders>HTTP/1.1 200 OK&#xd;
            content-type: text/html</responseHeaders>
              </http-action>
              <http-action actionType="1" method="GET" name="/api/profile" path="/api/profile" serverUid="local" uid="r5" recordedResponseCode="200">$xhr
                <variable-extractor name="Tok" uid="e1" extractType="4" jsonpath="${'$'}.token" defaultValue="NONE"/>
                <responsePageFileDescription>recorded-responses/res_profile</responsePageFileDescription>
              </http-action>
              <http-action actionType="1" method="GET" name="/api/check" path="/api/check" serverUid="local" uid="r6" recordedResponseCode="200">$xhr
                <header name="X-Token" value="${'$'}{Tok}"/>
              </http-action>
              <http-action actionType="1" method="GET" name="/api/orders" path="/api/orders" serverUid="local" uid="r7" recordedResponseCode="200">$xhr</http-action>
            </repository>
        """.trimIndent())
        return dir
    }

    private fun server(): HttpServer {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun html(path: String, body: String) = s.createContext(path) { ex ->
            val b = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        fun json(path: String, body: () -> String) = s.createContext(path) { ex ->
            val b = body().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        html("/login", login)
        html("/space", space)
        s.createContext("/session") { ex ->
            val form = ex.requestBody.readAllBytes().toString(Charsets.UTF_8)
            ex.responseHeaders.add("Location", if (form.contains("user=alice")) "/space" else "/login")
            ex.sendResponseHeaders(302, -1); ex.close()
        }
        json("/api/profile") { """{"name":"Alice","token":"tok-42"}""" }
        s.createContext("/api/check") { ex -> ex.sendResponseHeaders(if (ex.requestHeaders.getFirst("X-Token") == "tok-42") 200 else 401, -1); ex.close() }
        json("/api/orders") { """{"count":3}""" }
        s.createContext("/style.css") { ex -> val b = "h1{}".toByteArray(); ex.responseHeaders.add("Content-Type", "text/css"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        html("/", home)
        s.start()
        return s
    }

    private fun load(dir: Path) = LiveConverter().load(dir)

    @Test
    fun `generates the API replay with extractors, variables and redirects`() {
        val lp = load(project(8080))
        val s = LiveConverter().convertPlaywright(lp, "P", PlaywrightMode.API)
        assertThat(s.fileName).isEqualTo("p.api.spec.ts")
        assertThat(s.content)
            .contains("const BASE_URL_127_0_0_1 = process.env.BASE_URL_127_0_0_1 ?? 'http://127.0.0.1:8080';")
            .contains("'User': () => process.env.NL_USER ?? 'alice',")
            .contains("'Content-Type': 'application/x-www-form-urlencoded' }, data: `user=\${v('User')}&pwd=S3cret&csrf=abc` });")
            .contains("r = await nlFetch(request, 'GET', `\${BASE_URL_127_0_0_1}/space`, { headers: { 'sec-fetch-dest': 'document', 'sec-fetch-mode': 'navigate' }, redirect: true });")
            .contains("nlExtract('Tok', r, { jsonpath: '\$.token', def: 'NONE' });")
            .contains("headers: { 'sec-fetch-dest': 'empty', 'sec-fetch-mode': 'cors', 'X-Token': `\${v('Tok')}` }")
            .contains("await nlStep('02 Connexion', async () => {")
        assertThat(s.nodes.map { it.kind }).contains("actions")
        assertThat(s.playwrightStats!!.extractors).isEqualTo(1)
    }

    @Test
    fun `deduces pages, links, forms and clicks in browser mode`() {
        val lp = load(project(8080))
        val s = LiveConverter().convertPlaywright(lp, "P", PlaywrightMode.BROWSER)
        assertThat(s.content)
            .contains("await page.goto(`\${BASE_URL_127_0_0_1}/`);")
            .contains("// GET /style.css : ressource chargée par le navigateur")
            .contains("await nlClickLink(page, '/login', `\${BASE_URL_127_0_0_1}/login`);  // lien de la page enregistrée")
            .contains("const form = page.locator('form#f').first();")
            .contains("await form.locator('[name=\"user\"]').fill(`\${v('User')}`);")
            .contains("await form.locator('[name=\"pwd\"]').fill(process.env.NL_PASSWORD ?? '');  // mot de passe jamais copié")
            .doesNotContain("[name=\"csrf\"]")
            .contains("await nlSubmit(form);")
            .contains("// GET /space : redirection suivie par le navigateur")
            .contains("['GET', /^https?:\\/\\/[^/]+\\/api\\/profile(?:[?#]|$)/],")
            .contains("await nlClick(page, 'Commandes');")
        val st = s.playwrightStats!!
        assertThat(st.pages).isEqualTo(3)
        assertThat(st.staticSkipped).isEqualTo(1)
        assertThat(st.automatic).isEqualTo(1)
        assertThat(st.apiCalls).isEqualTo(3)
        assertThat(st.toConfirm).isEqualTo(1)
        assertThat(s.warnings).anyMatch { it.contains("clic sur « Commandes »") }
    }

    @Test
    fun `deduces actions from transaction names`() {
        assertThat(PlaywrightGenerator.deduceAction("10_Cliquer sur Envoyer")).isEqualTo("click" to "Envoyer")
        assertThat(PlaywrightGenerator.deduceAction("05_Filtrer «National - SM360»")).isEqualTo("click" to "National - SM360")
        assertThat(PlaywrightGenerator.deduceAction("04_Saisir les identifiants")?.first).isEqualTo("fill")
        assertThat(PlaywrightGenerator.deduceAction("12_Deconnexion")).isEqualTo("click" to "Déconnexion")
        assertThat(PlaywrightGenerator.deduceAction("01- Home")).isNull()
    }

    @Test
    fun `plays both scripts with Playwright against the recorded site`() {
        val npm = PlaywrightRunner.findNpm()
        assumeTrue(npm != null, "npm is not installed")
        val server = server()
        try {
            val dir = project(server.address.port)
            val lp = load(dir)
            val runner = PlaywrightRunner()
            val log = StringBuilder()
            val api = runner.validate(lp.projectDir, lp.project, "P", PlaywrightRunner.Options(PlaywrightMode.API)) { log.append(it).append('\n') }
            val info = { r: PlaywrightRunner.Result -> "passed=${r.passed} status=${r.status} error=${r.error} coverage=${r.covered}/${r.coverage.size} network=${r.network} steps=${r.steps}\n" + r.log }
            assertThat(api.passed).withFailMessage(info(api)).isTrue()
            assertThat(api.covered to api.coverage.size).withFailMessage(info(api)).isEqualTo(8 to 8)
            assertThat(api.steps.map { it.title }).contains("Actions")

            val ui = runner.validate(lp.projectDir, lp.project, "P", PlaywrightRunner.Options(PlaywrightMode.BROWSER, env = mapOf("NL_PASSWORD" to "x"), waitSeconds = 4))
            // /api/check is never made by the page (only by the recorded scenario): reported, the rest is played
            assertThat(ui.passed).withFailMessage(info(ui)).isFalse()
            assertThat(ui.error).contains("Requêtes NeoLoad non observées").contains("api\\/check")
            assertThat(ui.coverage.filter { !it.ok }.map { it.path }).withFailMessage(info(ui)).containsExactly("/api/check")
            assertThat(ui.network.filter { it.url.endsWith("/api/orders") }).withFailMessage(info(ui)).allMatch { it.status == 200 && it.ms >= 0 }
            // NL_WAIT_MS: the missing request is awaited 4 s, not the default 10 minutes
            assertThat(ui.durationMs).isLessThan(120_000)
            val actions = ui.steps.single { it.title == "Actions" }
            assertThat(actions.children.map { it.title to it.failed }).withFailMessage(info(ui))
                .containsExactly("01 Accueil" to false, "02 Connexion" to true, "03_Cliquer sur Commandes" to false)
            assertThat(actions.children.mapNotNull { it.shot }).hasSize(3).allMatch { Files.isRegularFile(it) }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `exports a Playwright project`() {
        val dir = project(8080)
        val lp = load(dir)
        val out = tempDir.resolve("pw")
        val e = PlaywrightRunner().export(lp.projectDir, lp.project, listOf("P"), out)
        assertThat(e.files.map { out.relativize(it).toString().replace('\\', '/') }).contains("tests/p.spec.ts", "tests/p.api.spec.ts", "tests/nl-runtime.ts", "package.json", "playwright.config.ts", "README.md")
        assertThat(Files.readString(out.resolve("tests/p.spec.ts"))).doesNotContain("@nl:begin")
    }
}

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

    /**
     * A NeoLoad project recorded on [port]: home page, link to /login, form POST /session (302 → /space), API calls.
     * [goToNext]: a NeoLoad GoToNext after the first transaction.
     */
    private fun project(port: Int, goToNext: Boolean = false): Path {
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
                  <weighted-embedded-action uid="t1"/>${if (goToNext) "\n                  <weighted-embedded-action uid=\"g1\"/>" else ""}
                  <weighted-embedded-action uid="t2"/>
                  <weighted-embedded-action uid="t3"/>
                </actions-container>
              </virtual-user>
              <http-page name="01 Accueil" uid="t1"><embedded-action>r1</embedded-action><embedded-action>r1b</embedded-action><embedded-action>r2</embedded-action></http-page>
              <http-page name="02 Connexion" uid="t2"><embedded-action>r3</embedded-action><embedded-action>r4</embedded-action><embedded-action>r5</embedded-action><embedded-action>r6</embedded-action></http-page>
              <http-page name="03_Cliquer sur Commandes" uid="t3"><embedded-action>r7</embedded-action></http-page>
              ${if (goToNext) """<gotonext-action name="Fin du tour" uid="g1"/>""" else ""}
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

    /**
     * Okta SSO as recorded on the GRDF portals: technical transactions named after their request ("/auth/services/…"),
     * the identifier and the password sent by the sign-in widget (JSON API calls), SAML forms posted by the page itself,
     * and a NeoLoad JavaScript that decodes the state token for the next request.
     */
    @Test
    fun `Okta sign-in screens, automatic SAML forms and NeoLoad JavaScript`() {
        val dir = tempDir.resolve("Sso")
        Files.createDirectories(dir.resolve("variables"))
        Files.createDirectories(dir.resolve("scripts"))
        dir.resolve("variables").resolve("users.csv").writeText("user;pwd\nalice;secret\n")
        dir.resolve("scripts").resolve("jsAction_1.js").writeText("""
            var tokenEnc = context.variableManager.getValue("Var_StateToken");
            var tokenDec = tokenEnc.replace(/\\x([0-9A-Fa-f]{2})/g, function(_, h) { return String.fromCharCode(parseInt(h, 16)); });
            context.variableManager.setValue("Var_StateToken_Decode", tokenDec);
        """.trimIndent())
        dir.resolve("Sso.nlp").writeText("project.name=Sso\nproject.config.path=repository.xml\n")
        val xhr = """<header name="sec-fetch-dest" value="empty"/><header name="sec-fetch-mode" value="cors"/>"""
        val nav = """<header name="sec-fetch-dest" value="document"/><header name="sec-fetch-mode" value="navigate"/>"""
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="idp.example.com" port="443" ssl="true" uid="idp"/>
              <variable-file delimiters=";" filename="variables/users.csv" name="users" offset="1" order="1" policy="4" range="1" uid="v1" useFirstLine="true" whenOutOfValues="CYCLE_VALUES">
                <column name="user" number="0"/><column name="pwd" number="1"/>
              </variable-file>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="P">
                <init-container element-number="1" execution-type="0" weightsEnabled="false"><weighted-embedded-action uid="login"/></init-container>
                <actions-container element-number="1" execution-type="0" weightsEnabled="false"/>
              </virtual-user>
              <basic-logical-action-container name="ET00_LOGIN" uid="login" element-number="1" execution-type="0" weightsEnabled="false">
                <weighted-embedded-action uid="p0"/><weighted-embedded-action uid="js"/><weighted-embedded-action uid="p1"/>
                <weighted-embedded-action uid="p2"/><weighted-embedded-action uid="if1"/>
              </basic-logical-action-container>
              <http-page name="/" uid="p0"><embedded-action>r0</embedded-action></http-page>
              <js-action enabled="true" filename="scripts/jsAction_1.js" name="StateToken_Decode" uid="js"/>
              <http-page name="/auth/services/devicefingerprint" uid="p1"><embedded-action>r1</embedded-action></http-page>
              <http-page name="/app/sso/saml" uid="p2"><embedded-action>r2</embedded-action></http-page>
              <http-page name="/idp/idx/challenge/answer" uid="p3"><embedded-action>r3</embedded-action></http-page>
              <http-action actionType="1" method="GET" name="/" path="/" serverUid="idp" uid="r0" recordedResponseCode="200">$nav
                <variable-extractor name="Var_StateToken" uid="e1" extractType="5" regExp="stateToken=(\w+)" matchNumber="1" defaultValue="NONE"/>
                <variable-extractor name="var_nombre_total" uid="e2" extractType="5" regExp="total=(\d+)" matchNumber="1" defaultValue="0"/>
              </http-action>
              <if-action name="condition" uid="if1">
                <conditions><condition operand1="var_nombre_total" operator="GREATER" operand2="0"/></conditions>
                <then-container><weighted-embedded-action uid="p3"/></then-container>
              </if-action>
              <http-action actionType="1" method="POST" name="/idp/idx/identify" path="/idp/idx/identify" postType="4" serverUid="idp" uid="r1" recordedResponseCode="200">$xhr
                <header name="Content-Type" value="application/json"/>
                <textPostContent><![CDATA[{"identifier":"${'$'}{users.user}","rememberMe":false,"stateHandle":"${'$'}{Var_StateToken_Decode}"}]]></textPostContent>
              </http-action>
              <http-action actionType="1" method="POST" name="/app/sso/saml" path="/app/sso/saml" postType="1" serverUid="idp" uid="r2" recordedResponseCode="200">$nav
                <parameter name="SAMLRequest" value="${'$'}{Var_SAMLRequest}"/><parameter name="RelayState" value="${'$'}{Var_RelayState}"/>
                <parameter name="LoginHint" value="${'$'}{users.user}"/>
              </http-action>
              <http-action actionType="1" method="POST" name="/idp/idx/challenge/answer" path="/idp/idx/challenge/answer" postType="4" serverUid="idp" uid="r3" recordedResponseCode="200">$xhr
                <header name="Content-Type" value="application/json"/>
                <textPostContent><![CDATA[{"credentials":{"passcode":"${'$'}{users.pwd}"},"stateHandle":"${'$'}{Var_StateToken_Decode}"}]]></textPostContent>
              </http-action>
            </repository>
        """.trimIndent())
        val lp = load(dir)

        // API mode: the NeoLoad JavaScript reads and writes the variables under their NeoLoad names
        val api = LiveConverter().convertPlaywright(lp, "P", PlaywrightMode.API).content
        assertThat(api)
            .contains("var tokenEnc = v('Var_StateToken');")
            .contains("ctx['Var_StateToken_Decode'] = String(tokenDec);")
            .contains("\"stateHandle\":\"\${v('Var_StateToken_Decode')}\"")
            .doesNotContain("ctx.varStateTokenDecode")
            // a condition on the bare name of a variable compares its value, not the name
            .contains("if (Number(v('var_nombre_total')) > Number('0'))")
            .doesNotContain("Number('var_nombre_total')")

        // browser mode: the login and the password are typed, the SAML form is left to the page
        val ui = LiveConverter().convertPlaywright(lp, "P", PlaywrightMode.BROWSER).content
        assertThat(ui)
            .contains("await nlFill(page, 'identifier', `\${v('users.user')}`);")
            .doesNotContain("nlFill(page, 'rememberMe'")
            .contains("await nlFill(page, 'passcode', process.env.NL_PASSWORD ?? `\${v('users.pwd')}`);  // mot de passe jamais copié")
            .contains("// POST /app/sso/saml : formulaire envoyé automatiquement par la page (SAMLRequest, RelayState)")
            .doesNotContain("nlFill(page, 'LoginHint'")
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
        // without npm: a runtime prepared from NeoLoad (Node of its Playwright driver + its browsers) also works
        val runtime = PlaywrightRunner.defaultRuntimeDir()
        val bare = PlaywrightRunner.findNode(runtime) != null && Files.isRegularFile(runtime.resolve(PlaywrightRunner.PLAYWRIGHT_CLI))
        assumeTrue(npm != null || bare, "neither npm nor a Playwright runtime prepared without npm")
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

    /** NeoLoad GoToNext in browser mode: the round ends there, the following transactions are not played (nor awaited). */
    @Test
    fun `a GoToNext ends the round in browser mode`() {
        val npm = PlaywrightRunner.findNpm()
        val runtime = PlaywrightRunner.defaultRuntimeDir()
        val bare = PlaywrightRunner.findNode(runtime) != null && Files.isRegularFile(runtime.resolve(PlaywrightRunner.PLAYWRIGHT_CLI))
        assumeTrue(npm != null || bare, "neither npm nor a Playwright runtime prepared without npm")
        val server = server()
        try {
            val lp = load(project(server.address.port, goToNext = true))
            val ui = PlaywrightRunner().validate(lp.projectDir, lp.project, "P", PlaywrightRunner.Options(PlaywrightMode.BROWSER, env = mapOf("NL_PASSWORD" to "x"), waitSeconds = 4))
            val info = "passed=${ui.passed} status=${ui.status} error=${ui.error} steps=${ui.steps}\n${ui.scriptContent}\n${ui.log}"
            assertThat(ui.scriptContent).withFailMessage(info).contains("throw nlJump(NL_GOTO_NEXT, 'Fin du tour');")
            // /api/check (never made by the page) belongs to 02 Connexion, which is not played any more: nothing is missing
            assertThat(ui.passed).withFailMessage(info).isTrue()
            val actions = ui.steps.single { it.title == "Actions" }
            assertThat(actions.children.map { it.title to it.failed }).withFailMessage(info).containsExactly("01 Accueil" to false)
            assertThat(ui.network.map { it.url }).withFailMessage(info).noneMatch { it.endsWith("/session") || it.endsWith("/api/orders") }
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

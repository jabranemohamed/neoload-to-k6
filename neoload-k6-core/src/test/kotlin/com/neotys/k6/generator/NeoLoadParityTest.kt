package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.parser.ParserContext
import com.neotys.k6.parser.xml.NeoLoadXmlParser
import com.neotys.k6.validate.K6Validator
import com.neotys.k6.validate.SessionSecrets
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Behaviours of NeoLoad that a converted script must keep: session between iterations, End per virtual
 * user, password variables, pacing, one User Path per virtual user and the last load held to the end.
 */
class NeoLoadParityTest {

    @TempDir
    lateinit var tempDir: Path

    private val generator = K6Generator()

    private fun request(path: String) = RequestStep(Request(name = path, url = path, server = "local", method = HttpMethod.GET))

    private fun loginPath(port: Int = 8080, pacing: Pacing? = null) = NeoLoadProject(
        servers = listOf(Server(name = "local", host = "127.0.0.1", scheme = "http", port = port)),
        userPaths = listOf(UserPath(
            name = "Session",
            init = Container(steps = listOf(request("/login"))),
            actions = Container(steps = listOf(request("/work")), pacing = pacing),
            end = Container(steps = listOf(request("/logout"))),
        )),
    )

    @Test
    fun `cookies are kept between iterations and the End runs in the virtual user`() {
        val project = loginPath()
        val script = generator.generate(project.userPaths[0], project, embedScenario = false).content

        assertThat(script).contains("export const options = { noCookiesReset: true };")
        assertThat(script).contains("function nlEnd(ctx) {")
        assertThat(script).contains("if (nlIsLastIteration()) nlEnd(ctx);")
        assertThat(script).contains("} finally {")
        assertThat(script).contains("if (!nlEndPerVu()) nlEnd({});")
        assertThat(script).contains("import exec from 'k6/execution';")
    }

    @Test
    fun `embedded scenario options keep the cookies too`() {
        val project = loginPath()
        val script = generator.generate(project.userPaths[0], project, embedScenario = true).content
        assertThat(script).contains("noCookiesReset: true,")
    }

    @Test
    fun `a replay of 3 iterations keeps the session of the Init and logs out with it`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun reply(ex: com.sun.net.httpserver.HttpExchange, status: Int) { ex.sendResponseHeaders(status, -1); ex.close() }
        fun authenticated(ex: com.sun.net.httpserver.HttpExchange) = ex.requestHeaders["Cookie"]?.any { it.contains("SESSION=s-42") } == true
        server.createContext("/login") { ex -> ex.responseHeaders.add("Set-Cookie", "SESSION=s-42; Path=/"); reply(ex, 200) }
        server.createContext("/work") { ex -> reply(ex, if (authenticated(ex)) 200 else 401) }
        server.createContext("/logout") { ex -> reply(ex, if (authenticated(ex)) 200 else 401) }
        server.start()
        try {
            val project = loginPath(server.address.port)
            val script = tempDir.resolve("scripts").resolve("session.js")
            Files.createDirectories(script.parent)
            Files.writeString(script, generator.generate(project.userPaths[0], project, embedScenario = false).content)
            val json = tempDir.resolve("points.json")
            val p = ProcessBuilder(k6, "run", "--quiet", "--no-usage-report", "--vus", "1", "--iterations", "3",
                "--out", "json=$json", script.toString()).redirectErrorStream(true).start()
            val log = p.inputStream.bufferedReader().readText()
            assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue()
            assertThat(p.exitValue()).withFailMessage(log).isEqualTo(0)

            val (requests, _, iterations) = Files.newBufferedReader(json).use { K6Validator.parseJsonOutput(it.lineSequence()) }
            assertThat(iterations).isEqualTo(3)
            assertThat(requests.map { it.url.substringAfterLast('/') to it.status }).containsExactly(
                "login" to 200, "work" to 200, "work" to 200, "work" to 200, "logout" to 200,
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `password variables come from the environment and stop the script when missing`() {
        val project = NeoLoadProject(
            servers = listOf(Server(name = "local", host = "127.0.0.1")),
            variables = listOf(PasswordVariable(name = "mypassword")),
            userPaths = listOf(UserPath(name = "Login", actions = Container(steps = listOf(
                RequestStep(Request(name = "identify", url = "/identify", server = "local", method = HttpMethod.POST,
                    body = """{"passcode":"${'$'}{mypassword}"}""", bodyType = BodyType.JSON)),
            )))),
        )
        val result = generator.generate(project.userPaths[0], project, embedScenario = false)

        assertThat(result.content).contains("const password_mypassword = __ENV.MYPASSWORD;")
        assertThat(result.content).contains("if (!password_mypassword) throw new Error('${PasswordVariable.MISSING_MARKER}MYPASSWORD")
        assertThat(result.content).contains("\"passcode\":\"\${password_mypassword}\"")
        assertThat(result.content).doesNotContain("'mypassword'}")
        assertThat(result.issues.filter { it.level == IssueLevel.ERROR }).isEmpty()
        assertThat(result.issues.single { it.level == IssueLevel.WARNING }.message).contains("MYPASSWORD")

        // the K6 tools read the missing variable from the k6 log, and from the scripts of an export
        assertThat(SessionSecrets.missingIn("level=error msg=\"Error: ${PasswordVariable.MISSING_MARKER}MYPASSWORD mypassword : …\""))
            .isEqualTo("MYPASSWORD")
        val scripts = tempDir.resolve("export").resolve("scripts")
        Files.createDirectories(scripts)
        Files.writeString(scripts.resolve("login.js"), result.content)
        assertThat(SessionSecrets.requiredIn(tempDir.resolve("export"))).containsExactly("MYPASSWORD")
    }

    @Test
    fun `a password typed in NeoLoad reaches the script in k6 inspect and k6 run, never on the command line`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")
        val env = "NL_PARITY_SECRET_" + System.nanoTime()
        val script = tempDir.resolve("scripts").resolve("secret.js")
        Files.createDirectories(script.parent)
        Files.writeString(script, """
            const password_x = __ENV.$env;
            if (!password_x) throw new Error('${PasswordVariable.MISSING_MARKER}$env x');
            export default function () { if (password_x !== 's3cr3t-value') throw new Error('wrong value'); }
        """.trimIndent())

        val missing = K6Validator().checkScript(script, k6!!, workDir = tempDir.resolve("w1"))
        assertThat(SessionSecrets.missingIn(missing.log)).isEqualTo(env)

        SessionSecrets.put(env, "s3cr3t-value")
        try {
            val r = K6Validator().checkScript(script, k6, workDir = tempDir.resolve("w2"))
            assertThat(r.loads).withFailMessage(r.log).isTrue()
            assertThat(r.exitCode).withFailMessage(r.log).isEqualTo(0)
            assertThat(SessionSecrets.missingIn(r.log)).isNull()
            assertThat(r.log).doesNotContain("s3cr3t-value")
            assertThat(r.command.joinToString(" ")).doesNotContain("s3cr3t-value")
        } finally {
            SessionSecrets.forget(env)
        }
    }

    @Test
    fun `the pacing of the Actions makes each iteration last at least that long`() {
        val project = loginPath(pacing = Pacing(120.0))
        val script = generator.generate(project.userPaths[0], project, embedScenario = false).content
        assertThat(script).contains("const __nlIterationStart = Date.now();")
        assertThat(script).contains("else nlPacing(__nlIterationStart, 120);")
        assertThat(script).contains("function nlPacing(start, min, max) {")
        assertThat(script).contains("import { sleep } from 'k6';")

        val random = NeoLoadProject(
            servers = listOf(Server(name = "local", host = "127.0.0.1")),
            userPaths = listOf(UserPath(name = "Random", actions = Container(steps = listOf(request("/a")), pacing = Pacing(1.5, 3.0)))),
        )
        assertThat(generator.generate(random.userPaths[0], random, embedScenario = false).content)
            .contains("nlPacing(__nlIterationStart, 1.5, 3);")
    }

    @Test
    fun `pacing modes are read from the actions container`() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument()
        fun container(vararg attrs: Pair<String, String>) = doc.createElement("actions-container").apply { attrs.forEach { (k, v) -> setAttribute(k, v) } }
        val parser = NeoLoadXmlParser()
        val ctx = ParserContext(tempDir)
        assertThat(parser.parsePacing(container("pacingMode" to "MODE_NO_PACING", "pacingValue" to "30"), ctx)).isNull()
        assertThat(parser.parsePacing(container("pacingMode" to "MODE_PACING_SIMPLE", "pacingValue" to "120"), ctx)).isEqualTo(Pacing(120.0))
        assertThat(parser.parsePacing(container("pacingMode" to "MODE_PACING_RANGE", "pacingStart" to "10", "pacingEnd" to "20"), ctx))
            .isEqualTo(Pacing(10.0, 20.0))
    }

    @Test
    fun `a population of several User Paths gives one path per virtual user and holds the last load`() {
        val scenario = Scenario(name = "Tir", populations = listOf(PopulationPolicy(
            name = "Mix",
            loadPolicy = CustomLoad(nodes = listOf(LoadNode(900, 10), LoadNode(6900, 30)), maxUsers = 30, totalLengthSeconds = 7200),
            durationPolicy = ByTime("2h"),
        )))
        val populations = listOf(Population(name = "Mix", userPaths = listOf(
            PopulationUserPath("A", 95.0), PopulationUserPath("B", 5.0),
        )))
        val js = ScenarioGenerator.generateScenarioFile(scenario, emptyList(), populations)

        assertThat(js).contains("import exec from 'k6/execution';")
        assertThat(js).contains("noCookiesReset: true,")
        assertThat(js).contains("const mix_mix = [[95, path_a], [5, path_b]];")
        assertThat(js).contains("if (up_mix === null) up_mix = nlPathOfVu(mix_mix, exec.vu.idInTest);")
        assertThat(js).contains("function nlPathOfVu(mix, vu) {")
        assertThat(js).doesNotContain("Math.random()")
        // nodes at 15m and 1h55m, NeoLoad runs 2h: the 30 VU are held for the last 5 minutes
        assertThat(js).contains("{ duration: '5m', target: 30 }, // t=2h")
    }

    /** Init /login sets INIT, each iteration visits /app/visit (sets VISIT on / and DEEP on /app only), End /logout. */
    private fun sessionPath(port: Int, session: UserSession, withInit: Boolean) = NeoLoadProject(
        servers = listOf(Server(name = "local", host = "127.0.0.1", scheme = "http", port = port)),
        userPaths = listOf(UserPath(
            name = "Session",
            userSession = session,
            init = if (withInit) Container(steps = listOf(request("/login"))) else null,
            actions = Container(steps = listOf(request("/app/visit"))),
            end = Container(steps = listOf(request("/logout"))),
        )),
    )

    /** Replays the path 3 times with k6 (1 VU): "path: names of the cookies received", one line per request. */
    private fun cookiesReceived(session: UserSession, withInit: Boolean = true): List<String> {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")
        val received = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val names = ex.requestHeaders["Cookie"].orEmpty().flatMap { it.split(';') }
                .map { it.trim().substringBefore('=') }.filter { it.isNotEmpty() }.sorted()
            received.add("${ex.requestURI.path}: ${names.joinToString(",")}")
            when (ex.requestURI.path) {
                "/login" -> ex.responseHeaders.add("Set-Cookie", "INIT=i; Path=/")
                "/app/visit" -> {
                    ex.responseHeaders.add("Set-Cookie", "VISIT=v; Path=/")
                    ex.responseHeaders.add("Set-Cookie", "DEEP=d; Path=/app") // cookieJar().clear(BASE_URL) would miss it
                }
            }
            ex.sendResponseHeaders(200, -1); ex.close()
        }
        server.start()
        try {
            val project = sessionPath(server.address.port, session, withInit)
            val script = tempDir.resolve("scripts").resolve("session-${session.name.lowercase()}-$withInit.js")
            Files.createDirectories(script.parent)
            Files.writeString(script, generator.generate(project.userPaths[0], project, embedScenario = false).content)
            val p = ProcessBuilder(k6, "run", "--quiet", "--no-usage-report", "--vus", "1", "--iterations", "3", script.toString())
                .redirectErrorStream(true).start()
            val log = p.inputStream.bufferedReader().readText()
            assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue()
            assertThat(p.exitValue()).withFailMessage(log).isEqualTo(0)
            return received.toList()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `Reset user session gives each iteration a new cookie jar passed to every request`() {
        val project = sessionPath(8080, UserSession.RESET_ON, withInit = true)
        val script = generator.generate(project.userPaths[0], project, embedScenario = false).content
        assertThat(script).contains("let __nlJar = null;")
        assertThat(script).contains("__nlJar = new http.CookieJar(); // Session reset ON")
        assertThat(script).contains("/app/visit`, { jar: __nlJar, ")
        assertThat(script).doesNotContain(".clear(")

        val kept = sessionPath(8080, UserSession.RESET_AUTO, withInit = true)
        assertThat(generator.generate(kept.userPaths[0], kept, embedScenario = false).content).doesNotContain("__nlJar")
    }

    @Test
    fun `with Reset user session a cookie of an iteration is not sent by the next one`() {
        // the Init cookies are kept on the first iteration only; the End uses the jar of the last iteration
        assertThat(cookiesReceived(UserSession.RESET_ON)).containsExactly(
            "/login: ", "/app/visit: INIT", "/app/visit: ", "/app/visit: ", "/logout: VISIT",
        )
        assertThat(cookiesReceived(UserSession.RESET_ON, withInit = false)).containsExactly(
            "/app/visit: ", "/app/visit: ", "/app/visit: ", "/logout: VISIT",
        )
        // without it, the session of the virtual user (Init login included) goes on, like NeoLoad
        assertThat(cookiesReceived(UserSession.RESET_AUTO)).containsExactly(
            "/login: ", "/app/visit: INIT", "/app/visit: DEEP,INIT,VISIT", "/app/visit: DEEP,INIT,VISIT", "/logout: INIT,VISIT",
        )
    }
}

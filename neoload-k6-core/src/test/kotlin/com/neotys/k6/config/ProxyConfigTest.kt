package com.neotys.k6.config

import com.neotys.k6.converter.ConversionConfig
import com.neotys.k6.converter.ConversionPipeline
import com.neotys.k6.output.Launchers
import com.neotys.k6.validate.K6Validator
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.writeText

class ProxyConfigTest {

    @TempDir
    lateinit var tempDir: Path

    private val grdf = ProxyConfig("GRDF Zscaler", "proxy.grdf.net", 8080, "u@dom", "p:w#1", listOf("*.grdf.net", "localhost", "10.0.0.0/8", "a.*.b"), true)

    @Test
    fun `the env file holds the URL, the user and the exclusions but never the password`() {
        val text = grdf.envFile()
        assertThat(text).contains("PROXY_NAME=GRDF Zscaler", "PROXY_URL=http://proxy.grdf.net:8080", "PROXY_USER=u@dom",
            "NO_PROXY=localhost,127.0.0.1,::1,.grdf.net,10.0.0.0/8", "K6_INSECURE_SKIP_TLS_VERIFY=true")
        assertThat(text).doesNotContain("p:w#1")
        // comments on their own lines only: the launchers do not strip trailing comments
        text.lines().filter { it.contains('=') && !it.trimStart().startsWith("#") }.forEach { assertThat(it).doesNotContain(" #") }
        // the wildcard that Go cannot express is dropped, "*.x" becomes ".x"
        assertThat(ProxyConfig.convertExclusion("a.*.b")).isNull()
        assertThat(ProxyConfig.convertExclusion("*.grdf.net")).isEqualTo(".grdf.net")

        val none = ProxyConfig.envFile(null)
        assertThat(none).contains("PROXY_URL=\n", "PROXY_USER=\n", "K6_INSECURE_SKIP_TLS_VERIFY=false")
        assertThat(EnvFile.proxyEnvironment(EnvFile.parse(none), null)).containsOnlyKeys("NO_PROXY", "no_proxy")
    }

    @Test
    fun `the environment is derived from the file like the launchers, credentials encoded`() {
        val env = grdf.environment()
        assertThat(env["HTTPS_PROXY"]).isEqualTo("http://u%40dom:p%3Aw%231@proxy.grdf.net:8080")
        assertThat(env["HTTP_PROXY"]).isEqualTo(env["HTTPS_PROXY"])
        assertThat(env["https_proxy"]).isEqualTo(env["HTTPS_PROXY"])
        assertThat(env["NO_PROXY"]).isEqualTo("localhost,127.0.0.1,::1,.grdf.net,10.0.0.0/8")
        assertThat(env["K6_INSECURE_SKIP_TLS_VERIFY"]).isEqualTo("true")
        assertThat(EnvFile.mask(env)["HTTPS_PROXY"]).isEqualTo("http://u%40dom:******@proxy.grdf.net:8080")

        // without user: no credentials; the password alone is ignored
        val plain = ProxyConfig("p", "10.146.229.176", 80, null, "ignored")
        assertThat(plain.environment()["HTTPS_PROXY"]).isEqualTo("http://10.146.229.176:80")
        assertThat(plain.describe()).isEqualTo("p : 10.146.229.176:80")

        // read back from the file (another environment file written by hand)
        val back = ProxyConfig.fromEnvFile(EnvFile.parse("PROXY_URL=\"http://h:3128\"\nPROXY_USER='bob'\nNO_PROXY=localhost,.x.fr\n# c\nK6_INSECURE_SKIP_TLS_VERIFY=true\n"), "pw")!!
        assertThat(back).isEqualTo(ProxyConfig("h:3128", "h", 3128, "bob", "pw", listOf(".x.fr"), true))
        assertThat(ProxyConfig.fromEnvFile(mapOf("PROXY_URL" to ""))).isNull()
    }

    @Test
    fun `NeoLoad proxies are read from the Proxy section whatever the exact key names`() {
        val props = """
            [HTTP]
            proxy.total.count=99
            [Proxy]
            proxy.total.count=2
            proxy.0.name=Zscaler
            proxy.0.manualConfig=true
            proxy.0.httpHost=10.146.229.176
            proxy.0.httpPort=80
            proxy.0.httpsHost=10.146.229.176
            proxy.0.httpsPort=80
            proxy.0.login=jdoe
            proxy.0.passwordEncrypted=AbC\=\=${'$'}3
            proxy.0.exclustionList=*.grdf.net,localhost
            proxy.1.name=PAC
            proxy.1.manualConfig=false
            proxy.1.autoConfigScript=http://pac/proxy.pac
            proxy.application.name=Zscaler
            [Other]
            proxy.2.name=ignored
        """.trimIndent()
        val r = NeoLoadProxies.parse(props)
        assertThat(r.proxies).hasSize(2)
        val z = r.proxies[0]
        assertThat(z.name).isEqualTo("Zscaler")
        assertThat(z.host).isEqualTo("10.146.229.176")
        assertThat(z.port).isEqualTo(80)
        assertThat(z.login).isEqualTo("jdoe")
        assertThat(z.password).isNull()
        assertThat(z.encryptedPassword).isEqualTo("AbC==$3")
        assertThat(z.exclusions).containsExactly("*.grdf.net", "localhost")
        assertThat(z.source).isEqualTo(ProxyConfig.Source.NEOLOAD)
        assertThat(z.unsupported).isNull()
        assertThat(r.proxies[1].unsupported).contains("PAC")
        assertThat(r.applicationProxy).isEqualTo("Zscaler")
        assertThat(NeoLoadProxies.parse("[Proxy]\nproxy.total.count=0\n").proxies).isEmpty()
    }

    @Test
    fun `the export writes config proxy env and the launchers, and run sh applies them before k6`() {
        val project = tempDir.resolve("project")
        Files.createDirectories(project)
        Files.copy(Path.of("src/test/kotlin/com/neotys/k6/fixtures/login-dashboard.yaml"), project.resolve("default.yaml"))
        val out = tempDir.resolve("export")
        ConversionPipeline().execute(ConversionConfig(projectDir = project, outputDir = out, proxy = grdf))
        val envFile = out.resolve("config/proxy.env")
        assertThat(envFile).exists()
        assertThat(Files.readString(envFile)).contains("PROXY_URL=http://proxy.grdf.net:8080").doesNotContain("p:w#1")
        assertThat(out.resolve("run.sh")).exists()
        assertThat(out.resolve("run.ps1")).exists()
        assertThat(Files.readString(out.resolve("run.ps1"))).contains("\r\n", "Read-Host -AsSecureString")
        assertThat(Files.readString(out.resolve("README.md"))).contains("config/proxy.env", "GRDF Zscaler", "never written", "error.log")
        // error.log: header with the counts, one section per level, grouped by NeoLoad element
        val errorLog = Files.readString(out.resolve("error.log"))
        assertThat(errorLog).startsWith("# error.log — conversion NeoLoad → k6").contains("# Bilan    :", "# Sortie   : $out")
        assertThat(errorLog).containsAnyOf("AVERTISSEMENTS — à revoir", "INFORMATIONS", "ERREURS — non converti", "Aucune erreur ni avertissement")
        Files.list(out.resolve("scripts")).use { s -> s.forEach { assertThat(Files.readString(it)).doesNotContain("proxy.grdf.net", "PROXY") } }

        assumeTrue(!System.getProperty("os.name").lowercase().contains("win"), "run.sh needs sh")
        // a fake k6 that records its environment and arguments
        val fake = tempDir.resolve("fake-k6")
        val record = tempDir.resolve("k6-call.txt")
        fake.writeText("#!/bin/sh\nenv | sort > '$record'\necho \"ARGS: \$*\" >> '$record'\n")
        fake.toFile().setExecutable(true)
        val pb = ProcessBuilder("sh", "run.sh", "scripts/x.js", "--vus", "2").directory(out.toFile()).redirectErrorStream(true)
        pb.environment()["K6_BINARY"] = fake.toString()
        pb.environment()["PROXY_PASSWORD"] = "p:w#1"
        pb.environment().remove("HTTPS_PROXY"); pb.environment().remove("NO_PROXY")
        val p = pb.start()
        val output = p.inputStream.bufferedReader().readText()
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue()
        assertThat(p.exitValue()).withFailMessage(output).isEqualTo(0)
        val recorded = Files.readString(record)
        assertThat(recorded).contains("HTTPS_PROXY=http://u%40dom:p%3Aw%231@proxy.grdf.net:8080", "HTTP_PROXY=http://u%40dom:p%3Aw%231@proxy.grdf.net:8080",
            "NO_PROXY=localhost,127.0.0.1,::1,.grdf.net,10.0.0.0/8", "K6_INSECURE_SKIP_TLS_VERIFY=true", "ARGS: run scripts/x.js --vus 2")
        assertThat(output).contains("Proxy : http://proxy.grdf.net:8080 (u@dom)")

        // another environment file without proxy: k6 runs directly
        out.resolve("config/direct.env").writeText(ProxyConfig.envFile(null))
        val p2 = ProcessBuilder("sh", "run.sh", "--env-file", "config/direct.env", "scripts/y.js").directory(out.toFile()).redirectErrorStream(true)
            .also { it.environment()["K6_BINARY"] = fake.toString(); it.environment().remove("HTTPS_PROXY") }.start()
        assertThat(p2.waitFor(30, TimeUnit.SECONDS)).isTrue()
        assertThat(Files.readString(record)).doesNotContain("HTTPS_PROXY=").contains("ARGS: run scripts/y.js")
    }

    @Test
    fun `without a proxy in the options, the exclusions of the proxy set in Windows are kept`() {
        // Windows: HTTPS_PROXY = Zscaler, NO_PROXY = internal domains. k6 keeps that proxy: replacing NO_PROXY by
        // "localhost" only sent h2-portaildistributeur.grdf.net to Zscaler ("Bad Gateway", Vega 29/11/2026)
        val inherited = mapOf("HTTPS_PROXY" to "http://10.146.229.176:80", "NO_PROXY" to "localhost,.grdf.net,.infra-grdf.com")
        val env = EnvFile.proxyEnvironment(EnvFile.parse(ProxyConfig.envFile(null)), null, inherited)
        assertThat(env["NO_PROXY"]).isEqualTo("localhost,127.0.0.1,::1,.grdf.net,.infra-grdf.com")
        assertThat(env["no_proxy"]).isEqualTo(env["NO_PROXY"])
        assertThat(env).doesNotContainKey("HTTPS_PROXY")
        assertThat(EnvFile.proxyEnvironment(EnvFile.parse(ProxyConfig.envFile(null)), null, mapOf("no_proxy" to ".grdf.net"))["NO_PROXY"])
            .isEqualTo("localhost,127.0.0.1,::1,.grdf.net")
        // a proxy chosen in the options keeps its own exclusions only
        val chosen = EnvFile.parse("PROXY_URL=http://p:8080\nNO_PROXY=localhost\n")
        assertThat(EnvFile.proxyEnvironment(chosen, null, inherited)["NO_PROXY"]).isEqualTo("localhost")
    }

    @Test
    fun `run ps1 passes every argument to k6 and keeps the exclusions of the Windows proxy`() {
        assumeTrue(System.getProperty("os.name").lowercase().contains("win"), "run.ps1 needs Windows PowerShell")
        val out = tempDir.resolve("ps1")
        Files.createDirectories(out.resolve("config"))
        out.resolve("run.ps1").writeText(Launchers.ps1())
        out.resolve("config/proxy.env").writeText(ProxyConfig.envFile(null))
        out.resolve("config/autre.env").writeText(ProxyConfig.envFile(null))
        val record = tempDir.resolve("k6-call.txt")
        val fake = tempDir.resolve("fake-k6.cmd")
        // redirections first: "echo ARGS=… 1>> file" would read the last argument "1" as the stream number
        fake.writeText("@echo off\r\n> \"$record\" echo NO_PROXY=%NO_PROXY%\r\n>> \"$record\" echo ARGS=%*\r\n")
        fun run(vararg args: String): String {
            val pb = ProcessBuilder(listOf("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "run.ps1") + args)
                .directory(out.toFile()).redirectErrorStream(true)
            pb.environment()["K6_BINARY"] = fake.toString()
            pb.environment()["NO_PROXY"] = "localhost,.grdf.net"
            val p = pb.start()
            val output = p.inputStream.bufferedReader().readText()
            assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue()
            assertThat(p.exitValue()).withFailMessage(output).isEqualTo(0)
            return Files.readString(record)
        }
        // the script path, --env and -e reach k6 (they were taken for -EnvFile); NO_PROXY of Windows is kept
        assertThat(run("scripts/x.js", "--env", "MYPASSWORD=x", "-e", "A=1", "--vus", "1"))
            .contains("NO_PROXY=localhost,127.0.0.1,::1,.grdf.net", "ARGS=run scripts/x.js --env MYPASSWORD=x -e A=1 --vus 1")
        assertThat(run("-EnvFile", "config/autre.env", "scripts/y.js", "--iterations", "3")).contains("ARGS=run scripts/y.js --iterations 3")
    }

    @Test
    fun `k6 goes through the proxy of the options with its credentials`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")

        // a minimal HTTP proxy: answers every proxied request itself, demands Basic authentication
        val hits = AtomicInteger()
        val unauthorized = AtomicInteger()
        val socket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val expected = "Basic " + Base64.getEncoder().encodeToString("tester:s3cret".toByteArray())
        val proxyThread = Thread {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                Thread {
                    client.use { c ->
                        val reader = BufferedReader(InputStreamReader(c.getInputStream(), StandardCharsets.ISO_8859_1))
                        val first = reader.readLine() ?: return@use
                        var auth: String? = null
                        while (true) { val l = reader.readLine() ?: break; if (l.isEmpty()) break; if (l.startsWith("Proxy-Authorization:", true)) auth = l.substringAfter(':').trim() }
                        val ok = first.startsWith("GET http://proxy-test.invalid/") && auth == expected
                        if (ok) hits.incrementAndGet() else unauthorized.incrementAndGet()
                        val body = if (ok) "via-proxy" else "no"
                        val status = if (ok) "200 OK" else "407 Proxy Authentication Required"
                        c.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray())
                        c.getOutputStream().flush()
                    }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }
        try {
            val dir = tempDir.resolve("k6"); Files.createDirectories(dir.resolve("scripts"))
            val script = dir.resolve("scripts").resolve("p.js")
            script.writeText("""
                import http from 'k6/http';
                import { check } from 'k6';
                export default function () {
                  const res = http.get('http://proxy-test.invalid/x');
                  check(res, { 'via proxy': r => r.status === 200 && r.body === 'via-proxy' });
                }
            """.trimIndent())
            val proxy = ProxyConfig("local", "127.0.0.1", socket.localPort, "tester", "s3cret")
            val log = StringBuilder()
            val r = K6Validator().checkScript(script, k6!!, emptyMap(), 60, tempDir.resolve("work"), 65_536, { log.appendLine(it) }, proxy)
            assertThat(r.loads).withFailMessage(log.toString()).isTrue()
            assertThat(r.checks.single().passes).withFailMessage(log.toString()).isEqualTo(1)
            assertThat(hits.get()).isEqualTo(1)
            assertThat(unauthorized.get()).isEqualTo(0)
            // the export of the check holds the file, the log the proxy without its password
            assertThat(Files.readString(dir.resolve("config/proxy.env"))).contains("PROXY_URL=http://127.0.0.1:${socket.localPort}", "PROXY_USER=tester").doesNotContain("s3cret")
            assertThat(log.toString()).contains("# Proxy : local : 127.0.0.1:${socket.localPort} (login : tester)").doesNotContain("s3cret")

            // without proxy the host does not resolve
            val r2 = K6Validator().checkScript(script, k6, emptyMap(), 60, tempDir.resolve("work2"))
            assertThat(r2.checks.single().passes).isEqualTo(0)
            assertThat(hits.get()).isEqualTo(1)
        } finally {
            socket.close()
            proxyThread.join(2000)
        }
    }

    @Test
    fun `the launchers exist for Playwright too`() {
        assertThat(Launchers.sh(Launchers.Tool.PLAYWRIGHT)).contains("exec npx playwright test \"\$@\"")
        assertThat(Launchers.ps1(Launchers.Tool.PLAYWRIGHT)).contains("& npx playwright test @ToolArgs")
        assertThat(Launchers.sh()).startsWith("#!/bin/sh").contains("exec \"\${K6_BINARY:-k6}\" run \"\$@\"")
    }
}

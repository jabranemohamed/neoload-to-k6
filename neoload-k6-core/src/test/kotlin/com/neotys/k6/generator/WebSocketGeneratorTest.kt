package com.neotys.k6.generator

import com.neotys.k6.converter.LiveConverter
import com.neotys.k6.validate.K6Validator
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import kotlin.io.path.writeText

/** NeoLoad WebSocket channel / message actions → k6/websockets, played with the real k6 against a local server. */
class WebSocketGeneratorTest {

    @TempDir
    lateinit var tempDir: Path

    /** Minimal WebSocket server: handshake, welcome push, text frames recorded, close answered. */
    private class WsServer : AutoCloseable {
        val socket = ServerSocket(0)
        val messages: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val cookies: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val connections = java.util.concurrent.atomic.AtomicInteger()
        private val thread = Thread {
            while (!socket.isClosed) {
                val s = runCatching { socket.accept() }.getOrNull() ?: break
                Thread { handle(s) }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }

        private fun handle(s: Socket) = s.use {
            val input = DataInputStream(s.getInputStream())
            val out = s.getOutputStream()
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
            val headers = head.lines().mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase() to l.substring(it + 1).trim() } }.toMap()
            cookies += headers["cookie"] ?: ""
            connections.incrementAndGet()
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((headers["sec-websocket-key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
            val welcome = """{"event":"INFO","message":"Welcome"}""".toByteArray()
            out.write(byteArrayOf(0x81.toByte(), welcome.size.toByte())); out.write(welcome); out.flush()
            while (true) {
                val b0 = input.read(); if (b0 < 0) return
                val b1 = input.read()
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) len = input.readUnsignedShort().toLong() else if (len == 127L) len = input.readLong()
                val mask = ByteArray(4).also { input.readFully(it) }
                val payload = ByteArray(len.toInt()).also { input.readFully(it) }
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (b0 and 0x0f) {
                    1 -> messages += String(payload)
                    8 -> { out.write(byteArrayOf(0x88.toByte(), 2, 0x03, 0xe8.toByte())); out.flush(); return }
                }
            }
        }

        override fun close() { socket.close(); thread.join(500) }
    }

    private fun project(httpPort: Int, wsPort: Int): Path {
        val dir = tempDir.resolve("Ws")
        Files.createDirectories(dir)
        dir.resolve("Ws.nlp").writeText("project.name=Ws\nproject.config.path=repository.xml\n")
        val body = Base64.getEncoder().encodeToString("""{"type":"location","value":"/lists/${'$'}{List}"}""".toByteArray())
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="127.0.0.1" port="$httpPort" ssl="false" uid="web"/>
              <http-server hostname="127.0.0.1" port="$wsPort" ssl="false" uid="ws"/>
              <variable-constant name="List" constantValue="42" uid="v1"/>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="P">
                <init-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="login"/>
                  <weighted-embedded-action uid="chan"/>
                </init-container>
                <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="msg"/>
                </actions-container>
              </virtual-user>
              <http-action actionType="1" method="GET" name="/login" path="/login" serverUid="web" uid="login" recordedResponseCode="200"/>
              <websocket-channel-action actionType="1" method="GET" name="websocket_channel" path="/ws" pushType="WEBSOCKET" recordedResponseCode="101" serverUid="ws" uid="chan">
                <header name="Origin" value="http://127.0.0.1:$httpPort"/>
                <header name="Cookie" value="session=RECORDED"/>
                <header name="Sec-WebSocket-Key" value="QsfaruLzYt9JThP932U3GQ=="/>
                <header name="Connection" value="Upgrade"/>
              </websocket-channel-action>
              <websocket-action name="websocket_request" status-code="1000" synchronous-type="ASYNCHRONOUS" uid="msg" websocket-body-type="TEXT" websocket-channel-uid="chan">
                <binaryPostContentBase64><![CDATA[$body]]></binaryPostContentBase64>
              </websocket-action>
            </repository>
        """.trimIndent())
        return dir
    }

    @Test
    fun `generates k6 websockets code for channels and messages`() {
        val lp = LiveConverter().load(project(8080, 8081))
        val s = LiveConverter().convert(lp, "P")
        assertThat(s.content)
            .contains("import { WebSocket } from 'k6/websockets';")
            .contains("nlWsOpen('chan', 'websocket_channel', nlWsUrl(")
            .contains("jar: http.cookieJar(),")
            .contains("'Origin': 'http://127.0.0.1:8080',")
            .doesNotContain("RECORDED").doesNotContain("Sec-WebSocket-Key")
            .contains("nlWsSend('chan', `{\"type\":\"location\",\"value\":\"/lists/\${")
            .contains("nlWsCloseAll();")
        assertThat(s.warnings).noneMatch { it.contains("not converted") || it.contains("not supported") }

        // NeoLoad « Reset user session »: the channel uses the cookie jar of the iteration
        val reset = lp.project.copy(userPaths = lp.project.userPaths.map { it.copy(userSession = com.neotys.k6.model.UserSession.RESET_ON) })
        assertThat(K6Generator().generate(reset.userPaths.single { it.name == "P" }, reset, embedScenario = false).content)
            .contains("jar: __nlJar || http.cookieJar(),")
    }

    @Test
    fun `plays the channel with the session cookie and sends the messages`() {
        val k6 = K6Validator.findK6()
        assumeTrue(k6 != null, "k6 is not installed")
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/login") { ex -> ex.responseHeaders.add("Set-Cookie", "session=s3ss10n; Path=/"); ex.sendResponseHeaders(200, -1); ex.close() }
        http.start()
        WsServer().use { ws ->
            try {
                val lp = LiveConverter().load(project(http.address.port, ws.socket.localPort))
                val r = K6Validator().validate(lp.projectDir, "P", k6!!, iterations = 2, workDir = tempDir.resolve("run"))
                assertThat(r.loads && r.ran).withFailMessage(r.log).isTrue()
                assertThat(r.exitCode).withFailMessage(r.log).isEqualTo(0)
                // one connection per iteration (the Init channel is reopened), each with the VU's session cookie
                assertThat(ws.connections.get()).withFailMessage(r.log).isEqualTo(2)
                assertThat(ws.cookies).allMatch { it.contains("session=s3ss10n") }
                assertThat(ws.messages).containsExactly("""{"type":"location","value":"/lists/42"}""", """{"type":"location","value":"/lists/42"}""")
            } finally {
                http.stop(0)
            }
        }
    }
}

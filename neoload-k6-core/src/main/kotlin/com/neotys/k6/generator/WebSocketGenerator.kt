package com.neotys.k6.generator

import com.neotys.k6.model.*

/**
 * NeoLoad WebSocket actions → k6/websockets.
 *
 * - "WebSocket channel" (websocket-channel-action): `nlWsOpen(uid, name, url, params)` opens the connection with the
 *   recorded handshake headers (Cookie, Host, Sec-WebSocket-*… left to k6) and the VU's cookie jar (session of the
 *   HTTP requests);
 * - "WebSocket message" (websocket-action): `nlWsSend(channelUid, body)` sends the text on the channel; until the
 *   channel is open, messages are queued and sent on `onopen`.
 *
 * The generated User Paths are synchronous: k6 runs the WebSocket events (open, messages, close) once the default
 * function has returned, and ends the iteration when the sockets are closed. `nlWsCloseAll()` at the end of the
 * iteration (and of teardown) closes every channel once its queued messages are sent; a channel opened in the Init is
 * reopened at the next message of a later iteration. Push messages received are counted by k6 (ws_msgs_received).
 */
object WebSocketGenerator {

    const val CHANNEL = "WebSocket channel"
    const val MESSAGE = "WebSocket message"

    private val SKIPPED_HEADERS = setOf("host", "connection", "upgrade", "cookie", "content-length", "accept-encoding")

    fun isWebSocket(step: Step): Boolean = step is CustomActionStep && (step.type == CHANNEL || step.type == MESSAGE)

    fun usesWebSocket(userPath: UserPath): Boolean {
        fun scan(steps: List<Step>): Boolean = steps.any { s ->
            when (s) {
                is CustomActionStep -> isWebSocket(s)
                is TransactionStep -> scan(s.transaction.steps)
                is LoopStep -> scan(s.loop.steps)
                is WhileStep -> scan(s.whileLoop.steps)
                is IfStep -> scan(s.ifThenElse.then.steps) || (s.ifThenElse.elseContainer?.let { scan(it.steps) } ?: false)
                is SwitchStep -> s.switch.cases.any { scan(it.steps) } || (s.switch.defaultCase?.let { scan(it.steps) } ?: false)
                is TryStep -> scan(s.steps) || scan(s.catchSteps)
                else -> false
            }
        }
        return (userPath.init?.let { scan(it.steps) } ?: false) || scan(userPath.actions.steps) || (userPath.end?.let { scan(it.steps) } ?: false)
    }

    /** Module-level helpers (once per script). */
    fun generateHelpers(builder: K6ScriptBuilder, context: GeneratorContext) {
        context.imports.addImport("k6/websockets", "WebSocket")
        context.imports.needHttp()
        builder.emptyLine()
        builder.comment("=== WebSocket (NeoLoad channels → k6/websockets) ===")
        builder.comment("Messages are sent once the channel is open (after the synchronous part of the iteration);")
        builder.comment("nlWsCloseAll() closes the channels at the end of the iteration, k6 then ends it.")
        builder.line("const NL_WS = {};")
        builder.openBlock("function nlWsUrl(url)")
        builder.line("return String(url).replace(/^http(s?):/, 'ws$1:');")
        builder.closeBlock()
        builder.openBlock("function nlWsOpen(uid, name, url, params)")
        builder.line("const old = NL_WS[uid];")
        builder.line("if (old && old.ws.readyState <= 1) return old; // already open or opening")
        builder.line("const ch = { uid: uid, name: name, url: url, params: params, queue: [], closeWhenSent: false, ws: null };")
        builder.line("ch.ws = new WebSocket(url, null, params);")
        builder.openBlock("ch.ws.onopen = () =>")
        builder.line("for (const m of ch.queue) ch.ws.send(m);")
        builder.line("ch.queue = [];")
        builder.line("if (ch.closeWhenSent) ch.ws.close();")
        builder.closeBlock(";")
        builder.line("ch.ws.onerror = (e) => console.warn('WebSocket « ' + name + ' » : ' + (e && e.error ? e.error : e));")
        builder.line("NL_WS[uid] = ch;")
        builder.line("return ch;")
        builder.closeBlock()
        builder.openBlock("function nlWsSend(uid, data)")
        builder.line("let ch = NL_WS[uid];")
        builder.openBlock("if (!ch)")
        builder.line("console.warn('WebSocket : canal ' + uid + ' non ouvert, message ignoré');")
        builder.line("return;")
        builder.closeBlock()
        builder.line("if (ch.ws.readyState > 1) ch = nlWsOpen(ch.uid, ch.name, ch.url, ch.params); // channel of a previous iteration")
        builder.line("if (ch.ws.readyState === 1) ch.ws.send(data); else ch.queue.push(data);")
        builder.closeBlock()
        builder.openBlock("function nlWsCloseAll()")
        builder.openBlock("for (const uid of Object.keys(NL_WS))")
        builder.line("const ch = NL_WS[uid];")
        builder.line("if (ch.ws.readyState === 1) ch.ws.close(); else if (ch.ws.readyState === 0) ch.closeWhenSent = true;")
        builder.closeBlock()
        builder.closeBlock()
    }

    fun generate(step: CustomActionStep, builder: K6ScriptBuilder, context: GeneratorContext) {
        val p = step.parameters
        val name = step.name ?: step.type
        when (step.type) {
            CHANNEL -> {
                val uid = p["uid"] ?: name
                val path = p["path"] ?: "/"
                val url = urlExpression(p["server"], path, context)
                val headers = p["headers"].orEmpty().lines().mapNotNull { line ->
                    val i = line.indexOf(':')
                    if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
                }.filter { (n, _) -> n.lowercase() !in SKIPPED_HEADERS && !n.lowercase().startsWith("sec-websocket") }
                builder.comment("WebSocket channel « $name » (${p["path"] ?: "/"})")
                builder.openBlock("nlWsOpen('${esc(uid)}', '${esc(name)}', nlWsUrl($url),")
                // « Reset user session »: the jar of the iteration (null in teardown(): the default jar)
                builder.line("jar: ${context.cookieJar?.let { "$it || http.cookieJar()" } ?: "http.cookieJar()"},")
                if (headers.isNotEmpty()) {
                    builder.openBlock("headers:")
                    for ((n, v) in headers) builder.line("'${esc(n)}': ${value(v, context)},")
                    builder.closeBlock(",")
                }
                builder.closeBlock(");")
            }
            MESSAGE -> {
                val channel = p["channel"]
                if (channel == null) {
                    builder.comment("WebSocket message « $name » : canal inconnu, non envoyé")
                    context.warnings.add("WebSocket message '$name': no channel")
                    return
                }
                val body = p["body"] ?: ""
                if (p["bodyType"] == "BINARY") context.warnings.add("WebSocket message '$name': binary body sent as text")
                builder.line("nlWsSend('${esc(channel)}', ${value(body, context)}); // WebSocket message « ${name.replace("*/", "")} »")
            }
        }
    }

    private fun urlExpression(serverUid: String?, path: String, context: GeneratorContext): String {
        val p = if (path.startsWith("/")) path else "/$path"
        val pathExpr = value(p, context)
        val const = serverUid?.let { context.serverConstantMap[it] }
        if (const != null) return "$const + $pathExpr"
        val server = context.serverResolver.serverNamed(serverUid)
        return if (server != null) "'${esc(server.toBaseUrl())}' + $pathExpr" else pathExpr
    }

    private fun value(s: String, context: GeneratorContext): String {
        val resolved = context.variableInliner.resolveString(s)
        return if (resolved.hasVariables) resolved.toJsLiteral() else "'${esc(s)}'"
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("'", "\\'").replace("\r", "\\r").replace("\n", "\\n")
}

package com.neotys.k6.generator

import com.neotys.k6.model.*

/**
 * Check User Path K6 events written by the validation script (`ConversionConfig.validationTags`), one
 * `@@NLTRACE@@{json}` console line each, read live by `K6Validator` and turned into NeoLoad-like rows by
 * `CheckTimeline`:
 *
 * - `start` (first iteration: User Path name, number of steps), `iter` (start of an iteration), `fin` (end of an
 *   iteration: waits computed and not played, message of the exception that stopped it);
 * - `b` / `e`: begin and end of every element (`n` = rank of the step in `UserPath.allSteps()` order, -1 Init,
 *   -2 Actions, -3 End; `e.st` ok / ko / abort / stop / skip);
 * - `req` / `sap`: the request (or SAP action) trace, with `n` and the result of each named assertion (`asr`);
 * - `tour` (loop round), `br` (branch taken by an If / Switch / Try), `x` (exception: element, open path, catcher).
 *
 * Every line written for the validation either ends with [MARK], starts with `nlTrace(` or is inside the
 * `@nltrace:begin` / `@nltrace:end` block, so that `ClaudeCorrelation.cleanForExport` can remove them all.
 * Exported scripts (validationTags = false) never contain any of them.
 */
object ValidationTrace {

    /** End-of-line mark of the instrumentation lines (removed with the line by cleanForExport). */
    const val MARK = "// @nlv"

    const val NODE_INIT = -1
    const val NODE_ACTIONS = -2
    const val NODE_END = -3

    /** Placeholder of the number of steps, replaced once all the steps are generated. */
    const val NODES_PLACEHOLDER = "/*@nlnodes*/"

    /** Options of `nlB(n, {...})`: request trace id and recorded status, planned wait of a delay. */
    fun beginOptions(step: Step, context: GeneratorContext): String = when (step) {
        is RequestStep -> ", { id: ${context.traceIndex}, rec: ${step.request.recordedStatus ?: 0} }"
        is DelayStep -> ", { pw: ${plannedMs(step.duration)} }"
        is ThinkTimeStep -> ", { pw: ${plannedMs(step.duration)} }"
        else -> ""
    }

    /**
     * `nlE(n…);` closing the element (non-converted elements are closed as skipped). Literals of the instrumentation
     * lines are double-quoted: the [ScriptOptimizer] only turns repeated single-quoted literals into constants, which
     * would stay in the script after cleanForExport removes these lines. Null for a GoToNext / Stop Virtual User:
     * K6Generator closes it before the jump.
     */
    fun endCall(step: Step, node: Int): String? = when {
        step is JavaScriptStep && step.flow != null -> null
        step is CustomActionStep && !WebSocketGenerator.isWebSocket(step) -> "nlE($node, \"skip\", \"non converti en k6\");"
        step is SapStep && SapGenerator.METHODS[step.action] == null -> "nlE($node, \"skip\", \"action SAP inconnue de xk6-sapgui : non convertie\");"
        step is SqlConnectionStep -> "nlE($node, \"ok\", \"connexion ouverte au chargement du script\");"
        step is SqlDisconnectionStep -> "nlE($node, \"ok\", \"connexion fermée dans teardown()\");"
        else -> "nlE($node);"
    }

    private fun plannedMs(duration: String): Long =
        Math.round(ThinkTimeGenerator.parseDuration(duration) * 1000.0)

    /** JSON string literal (double quotes: the [ScriptOptimizer] only rewrites single-quoted literals). */
    fun jsonString(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c < ' ' || c == ' ' || c == ' ' -> sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    /**
     * The trace helpers, written once in the validation script. [userPathName] is shown by the window; the number
     * of steps is written as [NODES_PLACEHOLDER] and replaced by K6Generator once every step is generated.
     */
    fun helpers(builder: K6ScriptBuilder, userPathName: String) {
        builder.emptyLine()
        builder.comment("@nltrace:begin")
        builder.comment("Check User Path K6: one @@NLTRACE@@ line per event (validation only, never in exported scripts)")
        builder.line("const NL_BODY_LIMIT = parseInt(__ENV.NL_BODY_LIMIT || '262144', 10);")
        builder.line("const NL_UP = ${jsonString(userPathName)};")
        builder.line("const NL_NODES = $NODES_PLACEHOLDER;")
        builder.line("let __nlStack = []; let __nlLastErr; let __nlAbort = null; let __nlWaitTotal = 0; let __nlStarted = false;")
        // End played by the virtual user (nlEnd) or by teardown(): iteration -1
        builder.line("function nlIt() { return (typeof __nlInEnd !== 'undefined' && __nlInEnd) || typeof __ITER !== 'number' ? -1 : __ITER; }")
        builder.line("function nlKey() { let k = ''; for (const f of __nlStack) if (f.tour !== undefined) k += (k ? ',' : '') + f.n + ':' + f.tour; return k; }")
        builder.line("function nlTop() { return __nlStack.length ? __nlStack[__nlStack.length - 1] : undefined; }")
        builder.line("function nlMsg(e) { return String(e && e.message ? e.message : e); }")
        builder.line("function nlEmit(o) { try { o.it = nlIt(); o.at = Date.now(); const k = nlKey(); if (k) o.k = k; console.log(\"@@NLTRACE@@\" + JSON.stringify(o)); } catch (e) {} }")
        builder.line("function nlIdx(n) { for (let i = __nlStack.length - 1; i >= 0; i--) if (__nlStack[i].n === n) return i; return -1; }")
        builder.line("function nlB(n, o) { nlEmit({ ev: 'b', n: n, pw: o ? o.pw : undefined }); __nlStack.push({ n: n, t0: Date.now(), w: 0, req: o ? o.id : undefined, rec: o ? o.rec : undefined, last: __nlLast }); }")
        builder.openBlock("function nlClose(f, st, msg)")
        builder.line("const o = { ev: 'e', n: f.n, d: Date.now() - f.t0, st: f.err ? 'ko' : f.abort ? 'abort' : st };")
        builder.line("if (f.err || msg) o.msg = f.err || msg;")
        builder.line("if (f.w) o.w = f.w;")
        builder.line("if (f.tours !== undefined) o.tours = f.tours;")
        builder.line("if (f.br !== undefined) o.br = f.br;")
        builder.line("nlEmit(o);")
        builder.closeBlock()
        builder.line("function nlPopTo(i, st, msg) { while (__nlStack.length > i + 1) nlClose(__nlStack.pop(), st, msg); }")
        builder.line("function nlE(n, st, msg) { const i = nlIdx(n); if (i < 0) return; nlPopTo(i, 'stop', 'interrompu (return)'); nlClose(__nlStack.pop(), st || 'ok', msg); }")
        builder.line("function nlTour(n, i) { const j = nlIdx(n); if (j < 0) return; nlPopTo(j, 'stop', 'tour interrompu'); const f = __nlStack[j]; f.tour = undefined; nlEmit({ ev: 'tour', n: n, i: i }); f.tour = i; f.tours = i + 1; }")
        builder.line("function nlBr(n, br) { const j = nlIdx(n); if (j >= 0) __nlStack[j].br = br; nlEmit({ ev: 'br', n: n, br: br }); }")
        builder.line("function nlFail(m) { const f = nlTop(); if (f && !f.err) f.err = String(m); }")
        builder.line("function nlWait(s) { const ms = Math.round((Number(s) || 0) * 1000); __nlWaitTotal += ms; const f = nlTop(); if (f) f.w += ms; }")
        builder.openBlock("function nlX(e, upTo, caught)")
        builder.line("const f = nlTop();")
        builder.openBlock("if (e !== __nlLastErr)")
        builder.line("__nlLastErr = e;")
        // request interrupted between its call and its nlTrace (extractor, decoder): traced anyway
        builder.line("if (f && f.req !== undefined && !f.traced) nlTrace(f.req, __nlLast !== f.last ? __nlLast : null, null, [], false, f.rec, { n: f.n, exc: nlMsg(e) });")
        builder.line("nlEmit({ ev: 'x', n: f ? f.n : null, path: __nlStack.map((x) => x.n), by: upTo === undefined ? null : upTo, msg: nlMsg(e), stack: e && e.stack ? String(e.stack).slice(0, 2000) : undefined });")
        builder.line("if (f && !f.err) f.err = nlMsg(e);")
        builder.closeBlock()
        builder.line("const i = upTo === undefined ? -1 : nlIdx(upTo);")
        builder.line("nlPopTo(i, 'abort', 'interrompu par une exception');")
        builder.line("if (i >= 0 && !caught) __nlStack[i].abort = true;")
        builder.closeBlock()
        // the exception caught here must not erase the memory of an exception still in flight (End played in a finally)
        builder.line("function nlCatch(n, e) { const p = __nlLastErr; nlX(e, n, true); __nlLastErr = p; nlBr(n, 'catch'); }")
        builder.line("function nlIter() { if (!__nlStarted) { __nlStarted = true; nlEmit({ ev: 'start', v: 2, up: NL_UP, nodes: NL_NODES }); } __nlStack = []; __nlAbort = null; __nlWaitTotal = 0; __nlLastErr = undefined; nlEmit({ ev: 'iter' }); }")
        // GoToNext / Stop Virtual User (`{ nl: … }`, see K6Generator): not an exception, the elements left are stopped
        builder.line("function nlJump(n, e) { const i = nlIdx(n); if (i >= 0) nlPopTo(i, 'stop', e && e.nl === 'goto' ? 'interrompu par GoToNext' : 'interrompu par Stop VU'); }")
        builder.line("function nlAbort(e) { if (e && e.nl) { nlJump(${NODE_ACTIONS}, e); return false; } nlX(e); __nlAbort = nlMsg(e); return true; }")
        builder.line("function nlIterEnd() { nlPopTo(-1, 'stop', 'itération terminée (return)'); nlEmit({ ev: 'fin', w: __nlWaitTotal, abort: __nlAbort || undefined }); }")
        builder.openBlock("function nlTrace(id, res, ctx, vars, skipped, rec, o)")
        builder.line("const cut = (s) => { s = s == null ? '' : String(s); return s.length > NL_BODY_LIMIT ? s.slice(0, NL_BODY_LIMIT) : s; };")
        builder.line("const t = { ev: 'req', id: id, it: nlIt(), at: Date.now() };")
        builder.line("if (skipped) t.skipped = true;")
        builder.line("if (rec) t.rec = rec;")
        builder.openBlock("if (o)")
        builder.line("t.n = o.n;")
        builder.line("const f = nlTop(); if (f && f.n === o.n) f.traced = true;")
        builder.line("if (o.exc) t.exc = o.exc;")
        // each named assertion evaluated again (side-effect free predicates), protected
        builder.line("if (o.a && res) t.asr = o.a.map((a) => { try { return [a[0], !!a[1](res)]; } catch (e) { return [a[0], false, nlMsg(e)]; } });")
        builder.closeBlock()
        builder.line("const k = nlKey(); if (k) t.k = k;")
        builder.openBlock("if (res)")
        builder.line("const rq = res.request || {};")
        builder.line("const size = res.body == null ? 0 : (typeof res.body === 'string' ? res.body.length : res.body.byteLength || 0);")
        builder.line("t.req = { method: rq.method, url: rq.url, headers: rq.headers, body: cut(rq.body) };")
        builder.line("t.res = { status: res.status, proto: res.proto, url: res.url, headers: res.headers, body: typeof res.body === 'string' ? cut(res.body) : '', size: size,")
        builder.line("  duration: res.timings ? res.timings.duration : 0, error: res.error || '', errorCode: res.error_code || 0,")
        builder.line("  tm: res.timings ? [res.timings.blocked, res.timings.connecting, res.timings.tls_handshaking, res.timings.sending, res.timings.waiting, res.timings.receiving] : [] };")
        builder.closeBlock()
        // a variable left null / undefined by a failed extractor without default value is "not found" (not "null")
        builder.line("t.vars = (vars || []).map((v) => { const x = ctx ? ctx[v[1]] : undefined; return [v[0], v[1], x == null ? null : typeof x === 'object' ? JSON.stringify(x) : String(x), v[2]]; });")
        builder.line("console.log(\"@@NLTRACE@@\" + JSON.stringify(t));")
        builder.closeBlock()
        builder.comment("@nltrace:end")
    }
}

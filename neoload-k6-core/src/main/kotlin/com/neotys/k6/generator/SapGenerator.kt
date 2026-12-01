package com.neotys.k6.generator

import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName

/**
 * Generates xk6-sapgui code for the NeoLoad SAP GUI advanced actions (SapConnect, SapSetText,
 * SapPress, SapClick…).
 *
 * The extension (folder `xk6-sapgui/` of this repository) drives SAP GUI for Windows through the
 * SAP GUI Scripting API, like NeoLoad's SAP load generator: `sapgui.connect()` opens a connection
 * (SAP Logon connection string or entry name) and returns the session of the virtual user; every
 * NeoLoad action becomes one call on that session, with the NeoLoad parameters as options:
 *
 *     sap = sapgui.connect(SAP_CONNECTION);
 *     sap.setText('wnd[0]/usr/txtRSYST-BNAME', `${get_Credentials()['username']}`);
 *     sap.press('wnd[0]', 'Enter');
 *     sap.select('wnd[0]/usr/cntlGRID1/shellcont/shell', { rows: '0' });
 *
 * Encrypted NeoLoad values (passwords) are never copied: they come from `__ENV` (SAP_PASSWORD…),
 * or from a "password" column of the file variable that already gives the user name.
 */
object SapGenerator {

    /** Go module of the extension (local folder, built with `xk6 build --with <module>=<folder>`). */
    const val MODULE = "github.com/jabranemohamed/neoload-to-k6/xk6-sapgui"
    const val JS_MODULE = "k6/x/sapgui"

    /** xk6 command building a Windows k6 binary with the extension (run from the repository root). */
    const val BUILD_COMMAND = "xk6 build v2.3.0 --with $MODULE=./xk6-sapgui --output k6-sapgui.exe"

    /** NeoLoad action type (without "Sap") → session method of xk6-sapgui. */
    val METHODS: Map<String, String> = linkedMapOf(
        "Connect" to "connect",
        "SetText" to "setText",
        "Focus" to "focus",
        "Press" to "press",
        "Click" to "click",
        "DoubleClick" to "doubleClick",
        "RightClick" to "rightClick",
        "Select" to "select",
        "Unselect" to "unselect",
        "Expand" to "expand",
        "Collapse" to "collapse",
        "Event" to "event",
        "Resize" to "resize",
        "Read" to "read",
        "IsAvailable" to "isAvailable",
        "IsChangeable" to "isChangeable",
        "IsSelected" to "isSelected",
        "Close" to "close",
        "CloseAllSessions" to "closeAllSessions",
    )

    /** Parameters that are not passed as options (they are the call arguments or only descriptive). */
    private val NOT_OPTIONS = setOf("objectId", "objectName", "objectType")

    /** Parameters of SapConnect passed as options of sapgui.connect(). */
    private val CONNECT_OPTIONS = listOf("connectionName", "overrideLogonFolder", "noGuiMode", "sapBusinessClient")

    fun collect(userPath: UserPath): List<SapStep> = userPath.allSteps().filterIsInstance<SapStep>().toList()

    fun usesSap(userPath: UserPath): Boolean = userPath.allSteps().any { it is SapStep }

    /** Object id relative to the session: "ses[0]/wnd[0]/usr/txtX" → "wnd[0]/usr/txtX". */
    fun relativeId(objectId: String?): String =
        (objectId ?: "").trim().replace(Regex("^/?(app/con\\[\\d+]/)?ses\\[\\d+]/?"), "")

    /** Environment variable giving an encrypted NeoLoad value (password fields → SAP_PASSWORD). */
    fun secretEnv(step: SapStep, parameter: String): String {
        if (step.objectType == "GuiPasswordField" && parameter == "value") return "SAP_PASSWORD"
        val base = step.parameters["objectName"]?.takeIf { it.isNotBlank() } ?: step.objectId?.substringAfterLast('/') ?: parameter
        val id = base.uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_')
        return if (parameter == "value") "SAP_$id" else "SAP_${id}_${parameter.uppercase()}"
    }

    /** Connection parameters of a SapConnect step: connection string (or empty) and connect() options. */
    private fun connectionString(step: SapStep): String = step.parameters["connectionString"]?.trim().orEmpty()

    /**
     * "password" column of the file/list variable used by the SAP actions of the path (the NeoLoad
     * Users file usually holds user name and password): `${Credentials.password}`, or null.
     */
    fun passwordColumnRef(userPath: UserPath, variables: List<Variable>): String? {
        val used = collect(userPath).flatMap { s -> s.parameters.values }
            .flatMap { Regex("\\$\\{([^}.]+)\\.[^}]+}").findAll(it).map { m -> m.groupValues[1] }.toList() }
            .toSet()
        val pattern = Regex("(?i)^(password|passwd|pwd|mdp|mot[ _-]?de[ _-]?passe|motdepasse)$")
        for (v in variables) {
            if (v.name !in used) continue
            val columns = when (v) {
                is FileVariable -> v.columnNames
                is ListVariable -> v.columnNames
                else -> emptyList()
            }
            columns.firstOrNull { pattern.matches(it.trim()) }?.let { return "\${${v.name}.$it}" }
        }
        return null
    }

    /**
     * Module-scope declarations: import, connection constant(s), encrypted values from __ENV and the
     * SAP session of the virtual user. Fills [GeneratorContext.sapConnections].
     */
    fun generateDeclarations(steps: List<SapStep>, builder: K6ScriptBuilder, context: GeneratorContext) {
        if (steps.isEmpty()) return
        context.imports.addDefaultImport(JS_MODULE, "sapgui")
        builder.emptyLine()
        mark(builder, context, "sap-config", "Configuration SAP GUI", "xk6-sapgui")
        builder.comment("=== SAP GUI (xk6-sapgui: SAP GUI Scripting API, Windows) ===")
        builder.comment("Requires a k6 binary built with the extension: $BUILD_COMMAND")

        val connects = steps.filter { it.action == "Connect" }
        val distinct = connects.map { connectionString(it) }.distinct()
        if (distinct.isEmpty()) {
            context.warnings.add("SAP: no SapConnect action in this User Path — the session must be opened by another path (sap stays null)")
        }
        distinct.forEachIndexed { i, cs ->
            val const = if (i == 0) "SAP_CONNECTION" else "SAP_CONNECTION_${i + 1}"
            context.sapConnections[cs] = const
            mark(builder, context, "sap-connection", if (i == 0) "Connexion SAP Logon" else "Connexion SAP Logon ${i + 1}", cs.ifEmpty { null })
            builder.comment(if (cs.isEmpty()) "NeoLoad SapConnect by SAP Logon entry name (see connectionName)" else "NeoLoad SapConnect connection string (SAP Logon) — override with $const")
            builder.line("const $const = __ENV.$const || '${escapeJs(cs)}';")
            endMark(builder, context)
        }

        // Encrypted values: one environment variable each, never copied from NeoLoad
        val secrets = linkedMapOf<String, SapStep>()
        for (s in steps) for (p in s.encrypted) secrets.putIfAbsent(secretEnv(s, p), s)
        if (secrets.isNotEmpty()) {
            mark(builder, context, "sap-credentials", "Champs chiffrés", secrets.keys.joinToString(", "))
            for ((env, s) in secrets) {
                builder.line("const $env = __ENV.$env || ''; // encrypted in NeoLoad (${s.name}): set $env")
            }
            endMark(builder, context)
            context.warnings.add("SAP: ${secrets.size} encrypted NeoLoad value(s) not copied — set ${secrets.keys.joinToString(", ")} at run time")
        }

        mark(builder, context, "sap-session", "Session SAP du VU", "sapgui.connect()")
        builder.comment("SAP session of the virtual user (NeoLoad: the connection is contextual to the User Path)")
        builder.line("let sap = null;")
        endMark(builder, context)
        endMark(builder, context)
        if (context.validationTags) generateTraceHelper(builder)
    }

    /**
     * Check User Path K6: one `@@NLTRACE@@` line per SAP action (id = K6Validator.SAP_TRACE_BASE + rank of the action),
     * read like the HTTP traces: method "SAP", url "SapSetText wnd[0]/…", status 200 or 0 + error, duration, session info.
     */
    private fun generateTraceHelper(builder: K6ScriptBuilder) {
        builder.emptyLine()
        builder.comment("@nltrace:begin")
        builder.comment("Check User Path K6: trace of every SAP action (validation only, never in exported scripts)")
        builder.openBlock("function nlSapInfo(s)")
        builder.line("try { const i = s && typeof s.info === 'function' ? s.info() : null; return i ? { Transaction: String(i.transaction), Programme: String(i.program), 'Écran': String(i.screen), 'Temps serveur (ms)': String(i.responseTime), 'Allers-retours': String(i.roundTrips) } : {}; } catch (e) { return {}; }")
        builder.closeBlock()
        builder.openBlock("function nlSapTrace(id, action, objectId, params, fn)")
        builder.line("const t0 = Date.now();")
        // node = the element begun just before (nlB), iteration -1 in the End like the requests (nlIt)
        builder.line("const f = typeof nlTop === 'function' ? nlTop() : undefined; if (f) f.traced = true;")
        builder.line("const t = { ev: 'sap', id: id, n: f ? f.n : undefined, it: typeof nlIt === 'function' ? nlIt() : typeof __ITER === 'number' ? __ITER : -1, req: { method: 'SAP', url: action + (objectId ? ' ' + objectId : ''), headers: {}, body: params }, vars: [] };")
        builder.line("const k = typeof nlKey === 'function' ? nlKey() : ''; if (k) t.k = k;")
        builder.openBlock("try")
        builder.line("const r = fn();")
        builder.line("const text = r && typeof r.text === 'string' ? (r.type ? r.type + ' : ' : '') + r.text : (typeof r === 'boolean' ? String(r) : '');")
        builder.line("t.res = { status: 200, proto: 'SAP GUI', url: '', headers: nlSapInfo(r && typeof r.info === 'function' ? r : sap), body: text, size: text.length, duration: Date.now() - t0, error: '', errorCode: 0, tm: [] };")
        builder.line("return r;")
        builder.closeBlock()
        builder.openBlock("catch (e)")
        builder.line("const msg = String(e && e.message ? e.message : e);")
        builder.line("t.res = { status: 0, proto: 'SAP GUI', url: '', headers: nlSapInfo(sap), body: '', size: 0, duration: Date.now() - t0, error: msg, errorCode: 1, tm: [] };")
        builder.line("throw e;")
        builder.closeBlock()
        builder.openBlock("finally")
        builder.line("t.at = Date.now();")
        builder.line("console.log(\"@@NLTRACE@@\" + JSON.stringify(t));")
        builder.closeBlock()
        builder.closeBlock()
        builder.comment("@nltrace:end")
    }

    /** Validation mode: wraps a SAP call in nlSapTrace(); otherwise returns it unchanged. */
    private fun traced(step: SapStep, call: String, context: GeneratorContext): String {
        if (!context.validationTags) return call
        val n = context.nameCounters.merge("sapTrace", 1, Int::plus)!! - 1
        val params = step.parameters.filterKeys { it !in NOT_OPTIONS && it != "connectionString" }
            .map { (k, v) -> "$k=$v" } + step.encrypted.map { "$it=****** (${secretEnv(step, it)})" }
        return "nlSapTrace(${com.neotys.k6.validate.K6Validator.SAP_TRACE_BASE + n}, 'Sap${step.action}', '${escapeJs(relativeId(step.objectId))}', " +
            "'${escapeJs(params.joinToString("\n"))}', () => $call)"
    }

    /** One NeoLoad SAP action → one call on the session. */
    fun generate(step: SapStep, builder: K6ScriptBuilder, context: GeneratorContext) {
        val method = METHODS[step.action]
        if (method == null) {
            // the rank is consumed anyway: the ids of the next SAP actions stay those of the i-th "sap" node
            if (context.validationTags) context.nameCounters.merge("sapTrace", 1, Int::plus)
            builder.comment("WARNING: SAP action '${step.action}' unknown to xk6-sapgui — not converted")
            context.issues.add(ConversionIssue(IssueLevel.WARNING, "Action SAP « ${step.name} » (Sap${step.action}) inconnue : non convertie", "sap", step.name))
            return
        }
        builder.comment(step.name)
        if (step.action == "Connect") {
            val cs = connectionString(step)
            val const = context.sapConnections[cs] ?: "SAP_CONNECTION"
            val opts = CONNECT_OPTIONS.mapNotNull { k -> step.parameters[k]?.takeIf { it.isNotBlank() }?.let { k to it } }
            builder.line("sap = ${traced(step, "sapgui.connect($const${optionsLiteral(opts, step, context)})", context)};")
            return
        }
        if (step.action == "CloseAllSessions") {
            builder.line("${traced(step, "sapgui.closeAllSessions()", context)};")
            builder.line("sap = null;")
            return
        }
        val id = jsString(relativeId(step.objectId), step, "objectId", context)
        val args = mutableListOf(id)
        val skip = NOT_OPTIONS.toMutableSet()
        when (step.action) {
            "SetText" -> { args += valueExpr(step, "value", context); skip += "value" }
            "Press" -> { args += jsString(step.parameters["key"] ?: "Enter", step, "key", context); skip += "key" }
            "Read" -> { skip += "textVariable"; skip += "typeVariable" }
        }
        val opts = step.parameters.filterKeys { it !in skip && it !in step.encrypted }.toList() +
            step.encrypted.filter { it !in skip }.map { it to "\u0000secret" }
        val call = traced(step, "sap.$method(${args.joinToString(", ")}${optionsLiteral(opts, step, context)})", context)
        if (step.action == "Read") {
            val textVar = step.parameters["textVariable"]?.takeIf { it.isNotBlank() }
            val typeVar = step.parameters["typeVariable"]?.takeIf { it.isNotBlank() }
            if (textVar != null || typeVar != null) {
                val n = context.nameCounters.merge("sapRead", 1, Int::plus)!!
                val r = if (n == 1) "sapRead" else "sapRead$n"
                builder.line("const $r = $call;")
                textVar?.let { builder.line("ctx.${SanitizeName.toJsIdentifier(it)} = $r.text;") }
                typeVar?.let { builder.line("ctx.${SanitizeName.toJsIdentifier(it)} = $r.type;") }
                return
            }
        }
        builder.line("$call;")
    }

    /** `, { key: 'value', … }` or "" when there is no option. Secret options come from __ENV. */
    private fun optionsLiteral(opts: List<Pair<String, String>>, step: SapStep, context: GeneratorContext): String {
        if (opts.isEmpty()) return ""
        val body = opts.joinToString(", ") { (k, v) ->
            val key = if (Regex("[A-Za-z_$][A-Za-z0-9_$]*").matches(k)) k else "'${escapeJs(k)}'"
            val value = if (v == "\u0000secret") secretEnv(step, k) else jsString(v, step, k, context)
            "$key: $value"
        }
        return ", { $body }"
    }

    /** Value of a SetText: NeoLoad variables resolved, encrypted value from __ENV (or the password column). */
    private fun valueExpr(step: SapStep, parameter: String, context: GeneratorContext): String {
        if (parameter in step.encrypted) {
            val env = secretEnv(step, parameter)
            val column = if (env == "SAP_PASSWORD") context.sapPasswordRef else null
            if (column != null) {
                val resolved = context.variableInliner.resolveString(column)
                return "$env || `${resolved.value}`"
            }
            return env
        }
        return jsString(step.parameters[parameter] ?: "", step, parameter, context)
    }

    /** JS string literal of a NeoLoad value: template literal when it references variables. */
    private fun jsString(raw: String, step: SapStep, parameter: String, context: GeneratorContext): String {
        val resolved = context.variableInliner.resolveString(raw)
        return if (resolved.hasVariables) "`${resolved.value}`" else "'${escapeJs(raw)}'"
    }

    private fun mark(builder: K6ScriptBuilder, context: GeneratorContext, kind: String, name: String, detail: String? = null) {
        if (context.sourceMap) builder.line(SourceMapMarkers.begin(kind, name, detail))
    }

    private fun endMark(builder: K6ScriptBuilder, context: GeneratorContext) {
        if (context.sourceMap) builder.line(SourceMapMarkers.end())
    }

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
}

package com.neotys.k6.converter

import com.neotys.k6.generator.IssueLevel
import com.neotys.k6.generator.K6Generator
import com.neotys.k6.generator.SourceNode
import com.neotys.k6.model.*
import com.neotys.k6.transform.SanitizeName
import kotlin.io.path.exists
import kotlin.io.path.extension

/**
 * "Vérifier la conversion": every variable a User Path defines or uses in NeoLoad, next to what
 * the generated k6 script does with it, and whether anything went wrong.
 *
 * Rows come, in this order, from the project variables the path references (constant, file, list,
 * counter, random, JavaScript, date), the extractors of its requests, the variables set by its
 * JavaScript steps (`setValue`), its SQL result variables, and finally the references that nothing
 * defines. A row is OK only when its k6 code was found in the script and no problem was detected.
 */
object VariableCheck {

    data class Row(
        /** NeoLoad name, e.g. `Okta_Token`, `pce`. */
        val neoloadName: String,
        /** Kind shown to the user, e.g. "Extracteur (regexp)", "Variable fichier". */
        val kind: String,
        /** How NeoLoad defines it (multi-line, plain text). */
        val neoloadExpression: String,
        /** Element where it is defined ("Actions › 01 - Login › /api/login"), null for project variables. */
        val location: String?,
        /** k6 name, e.g. `ctx.oktaToken`, `get_pce()`. */
        val k6Name: String,
        /** Generated k6 code (multi-line), empty when nothing was generated. */
        val k6Expression: String,
        /** 1-based line of the k6 definition in the script, null when not found. */
        val k6Line: Int?,
        /** Problems found; empty = converted. */
        val problems: List<String>,
        /** 1-based last line of the k6 code (same as [k6Line] for a one-line definition). */
        val k6EndLine: Int? = k6Line,
    ) {
        val ok: Boolean get() = problems.isEmpty()
    }

    private val generator = K6Generator()

    fun check(loaded: LiveConverter.LoadedProject, live: LiveConverter.LiveScript): List<Row> {
        val project = loaded.project
        val userPath = project.userPaths.find { it.name == live.userPathName } ?: return emptyList()
        val lines = live.content.split("\n")
        val rows = mutableListOf<Row>()
        val errors = live.issues.filter { it.level == IssueLevel.ERROR }

        // --- project variables referenced by the path ---
        val refs = generator.collectReferencedVariables(userPath)
        val projectDir = loaded.projectDir.let { if (it.extension.equals("nlp", true)) it.parent ?: it else it }
        for (variable in project.variables.filter { it.name in refs }) {
            rows += projectVariableRow(variable, refs, lines, live.warnings, projectDir)
        }

        // --- elements of the path: extractors, JavaScript setValue, SQL results ---
        val requestNodes = flatten(live.nodes)
        val notConverted = mutableListOf<CustomActionStep>()
        val occurrences = mutableMapOf<String, Int>()
        fun nodeOf(step: Step): SourceNode? {
            val (kind, name, _) = generator.describeStep(step)
            val n = occurrences.merge("$kind\u0000$name", 1, Int::plus)!! - 1
            return requestNodes.filter { it.kind == kind && it.name == name }.getOrNull(n)
        }

        fun walk(steps: List<Step>, path: List<String>) {
            for (step in steps) {
                val node = nodeOf(step)
                val (_, stepName, _) = generator.describeStep(step)
                val here = (path + stepName).joinToString(" › ")
                when (step) {
                    is RequestStep -> for (ext in step.request.extractors) {
                        rows += extractorRow(ext, step.request, here, node, lines, errors, stepName)
                    }
                    is JavaScriptStep -> for (name in step.definedVariables) {
                        rows += javascriptRow(name, step, here, node, lines)
                    }
                    is CustomActionStep -> notConverted += step
                    is SqlStatementStep -> step.variableName?.takeIf { step.type == SqlStatementType.QUERY }?.let {
                        rows += sqlRow(it, step, here, node, lines)
                    }
                    is TransactionStep -> walk(step.transaction.steps, path + stepName)
                    is LoopStep -> walk(step.loop.steps, path + stepName)
                    is WhileStep -> walk(step.whileLoop.steps, path + stepName)
                    is IfStep -> {
                        walk(step.ifThenElse.then.steps, path + stepName + "Then")
                        step.ifThenElse.elseContainer?.let { walk(it.steps, path + stepName + "Else") }
                    }
                    is SwitchStep -> {
                        step.switch.cases.forEach { walk(it.steps, path + stepName) }
                        step.switch.defaultCase?.let { walk(it.steps, path + stepName + "Default") }
                    }
                    is TryStep -> { walk(step.steps, path + stepName); walk(step.catchSteps, path + stepName + "Catch") }
                    else -> {}
                }
            }
        }
        userPath.init?.let { walk(it.steps, listOf("Init")) }
        walk(userPath.actions.steps, listOf("Actions"))
        userPath.end?.let { walk(it.steps, listOf("End")) }

        // --- references nothing defines (one row per variable, every place listed) ---
        val defined = rows.map { it.neoloadName }.toSet()
        errors.filter { it.variable != null && it.message.contains("non résolue") }
            .groupBy { it.variable!! }
            .filterKeys { it !in defined && it.substringBefore('.') !in defined }
            .forEach { (variable, issues) ->
                val env = variable.uppercase().replace(Regex("[^A-Z0-9]"), "_")
                val places = issues.mapNotNull { it.stepName }.distinct()
                val k6 = "__ENV.$env || '$variable'"
                val line = lines.indexOfFirst { it.contains("__ENV.$env ||") }.takeIf { it >= 0 }
                rows += Row(
                    neoloadName = variable,
                    kind = "Référence non définie",
                    neoloadExpression = "\${$variable} est utilisée mais n'est définie nulle part dans ce parcours.\n" +
                        "Utilisée dans : " + places.joinToString(", "),
                    location = places.firstOrNull(),
                    k6Name = k6,
                    k6Expression = line?.let { lines[it].trim() } ?: k6,
                    k6Line = line?.plus(1),
                    problems = issues.map { it.message }.distinct() + notConverted
                        .filter { a -> a.parameters.values.any { it.contains(variable) } }
                        .map { "Elle est définie par l'action « ${it.name ?: it.type} » (${it.type}), non convertie en k6" }
                        .distinct(),
                )
            }
        return rows
    }

    // ------------------------------------------------------------------ project variables

    private fun projectVariableRow(
        v: Variable, refs: Set<String>, lines: List<String>, warnings: List<String>, projectDir: java.nio.file.Path,
    ): Row {
        val id = SanitizeName.toJsIdentifier(v.name)
        val problems = mutableListOf<String>()
        val used = refs.filter { it == v.name || it.startsWith(v.name + ".") }.sorted()
        val usedText = "Références : " + used.joinToString(", ") { "\${$it}" }
        val policy = "Changement : " + policyText(v.changePolicy)

        fun find(prefix: String): Int? = lines.indexOfFirst { it.trimStart().startsWith(prefix) }.takeIf { it >= 0 }
        var end: Int? = null
        fun block(from: Int?, max: Int = 8): String {
            if (from == null) return ""
            val out = mutableListOf<String>()
            var depth = 0
            for (i in from until minOf(lines.size, from + 40)) {
                out += lines[i]
                end = i
                depth += lines[i].count { it == '{' || it == '(' || it == '[' } - lines[i].count { it == '}' || it == ')' || it == ']' }
                if (depth <= 0) break
            }
            return if (out.size > max) (out.take(max - 1) + "  … (${out.size - max + 1} ligne(s) de plus)" + out.last()).joinToString("\n")
            else out.joinToString("\n")
        }

        val kind: String
        val expr: String
        val k6Name: String
        val k6Code: String
        val line: Int?
        when (v) {
            is ConstantVariable -> {
                kind = "Variable constante"
                expr = "Valeur : ${v.value}"
                k6Name = id
                line = find("const $id =")
                k6Code = block(line)
            }
            is FileVariable -> {
                kind = "Variable fichier"
                expr = "Fichier : ${v.path}\nSéparateur : ${v.delimiter} · 1re ligne = en-tête : ${if (v.isFirstLineHeader) "oui" else "non"}\n" +
                    "Colonnes : ${v.columnNames.joinToString(", ").ifEmpty { "(aucune)" }}\nOrdre : ${orderText(v.order)}"
                k6Name = "get_$id()"
                line = find("const data_$id =")
                val getter = find("function get_$id(")
                k6Code = listOf(block(line), getter?.let { lines[it] }).filterNotNull().filter { it.isNotEmpty() }.joinToString("\n")
                if (getter != null) end = getter
                if (v.columnNames.isEmpty()) problems += "Aucune colonne déclarée pour ce fichier"
                val unknown = used.mapNotNull { it.substringAfter('.', "").ifEmpty { null } }.filter { it !in v.columnNames }
                if (unknown.isNotEmpty()) problems += "Colonne(s) utilisée(s) mais absente(s) de la variable : ${unknown.joinToString(", ")} " +
                    "(colonnes déclarées : ${v.columnNames.joinToString(", ")}) : k6 obtiendra undefined"
                val candidates = listOf(projectDir.resolve(v.path), projectDir.resolve("variables").resolve(v.path.substringAfterLast('/').substringAfterLast('\\')))
                if (v.path.isNotEmpty() && candidates.none { it.exists() }) problems += "Fichier ${v.path} introuvable dans le projet (à copier dans data/)"
                if (getter == null) problems += "Fonction get_$id() absente du script"
            }
            is ListVariable -> {
                kind = "Variable liste"
                expr = "Colonnes : ${v.columnNames.joinToString(", ")}\n${v.rows.size} ligne(s) · Ordre : ${orderText(v.order)}"
                k6Name = "get_$id()"
                line = find("const data_$id =")
                val getter = find("function get_$id(")
                k6Code = listOf(block(line), getter?.let { lines[it] }).filterNotNull().filter { it.isNotEmpty() }.joinToString("\n")
                if (getter != null) end = getter
                if (v.rows.isEmpty()) problems += "Liste vide"
                val unknown = used.mapNotNull { it.substringAfter('.', "").ifEmpty { null } }.filter { it !in v.columnNames }
                if (unknown.isNotEmpty()) problems += "Colonne(s) utilisée(s) mais absente(s) de la variable : ${unknown.joinToString(", ")} " +
                    "(colonnes déclarées : ${v.columnNames.joinToString(", ")}) : k6 obtiendra undefined"
            }
            is CounterVariable -> {
                kind = "Variable compteur"
                expr = "De ${v.start} à ${if (v.end == Int.MAX_VALUE) "∞" else v.end}, pas de ${v.increment}"
                k6Name = "counter_$id()"
                line = find("const counter_$id =")
                k6Code = block(line)
            }
            is RandomNumberVariable -> {
                kind = "Variable aléatoire"
                expr = "Entier entre ${v.min} et ${v.max}"
                k6Name = "random_$id()"
                line = find("function random_$id(")
                k6Code = block(line)
            }
            is PasswordVariable -> {
                kind = "Variable mot de passe"
                expr = "Valeur chiffrée dans NeoLoad (non exportée) : variable d'environnement ${v.envName} au lancement"
                k6Name = "password_$id"
                line = find("const password_$id =")
                k6Code = block(line)
            }
            is JavaScriptVariable -> {
                val isDate = v.description?.startsWith("Date variable") == true
                kind = if (isDate) "Variable date" else "Variable JavaScript"
                expr = if (isDate) v.description!!.removePrefix("Date variable: ").let { "Motif : $it" } else "Script :\n${v.script}"
                k6Name = "js_$id()"
                line = find("function js_$id(")
                k6Code = block(line)
                if (!isDate) {
                    val apis = neoloadApis(v.script)
                    if (apis.isNotEmpty()) problems += "Le script utilise des API NeoLoad absentes de k6 : ${apis.joinToString(", ")}"
                }
            }
        }
        if (line == null) problems.add(0, "Aucune déclaration k6 trouvée dans le script")
        warnings.filter { w -> w.contains("'${v.name}'") && !w.startsWith("JavaScript variable") }
            .forEach { problems += it }
        return Row(v.name, kind, "$expr\n$policy\n$usedText", null, k6Name, k6Code, line?.plus(1), problems,
            (end ?: line)?.plus(1))
    }

    // ------------------------------------------------------------------ extractors

    private fun extractorRow(
        ext: Extractor, request: Request, location: String, node: SourceNode?, lines: List<String>,
        errors: List<com.neotys.k6.generator.ConversionIssue>, stepName: String,
    ): Row {
        val id = SanitizeName.toJsIdentifier(ext.name)
        val problems = mutableListOf<String>()
        val (kind, how) = when (ext.strategy) {
            ExtractionStrategy.JSONPATH -> "Extracteur JSONPath" to "JSONPath : ${ext.jsonpath}"
            ExtractionStrategy.REGEXP -> "Extracteur regexp" to "Expression régulière : ${ext.regexp}"
            ExtractionStrategy.XPATH -> "Extracteur XPath" to "XPath : ${ext.xpath}"
            ExtractionStrategy.HEADER -> "Extracteur en-tête" to "En-tête : ${ext.headerName}"
            ExtractionStrategy.COOKIE -> "Extracteur cookie" to "Cookie : ${ext.cookieName}"
            ExtractionStrategy.UNKNOWN -> "Extracteur" to "(aucune expression)"
        }
        val details = buildList {
            add(how)
            add("Occurrence : " + if (ext.matchNumber == 0) "aléatoire (0)" else ext.matchNumber.toString())
            ext.template?.let { add("Gabarit : $it") }
            ext.fromVariable?.let { add("Extrait depuis la variable : \${$it}") }
            ext.decode?.let { add("Décodage : " + when (it) { DecodeType.HTML -> "HTML"; DecodeType.URL -> "URL"; DecodeType.CUSTOM -> "JavaScript (decode)" }) }
            ext.jsDecoder?.let { add("Décodeur :\n" + it.trim()) }
            ext.defaultValue?.let { add("Valeur par défaut : $it") }
            add("Requête : ${request.method} ${request.url}")
        }

        val range = node?.let { (it.startLine - 1) until minOf(it.endLine, lines.size) }
        val assign = range?.firstOrNull { lines[it].trimStart().startsWith("ctx.$id = ") }
        // Contiguous extraction block: from the first line naming the extractor to the last one
        // (multi-line decoders included), inside the code of its request
        val mentions = range?.filter { i -> lines[i].contains("ctx.$id") || lines[i].contains("${id}_res") }.orEmpty()
        val code = if (mentions.isEmpty()) "" else (mentions.first()..mentions.last()).joinToString("\n") { lines[it].trim() }

        if (node == null) problems += "Requête « $stepName » absente du script k6"
        else if (assign == null) problems += "Aucune affectation ctx.$id dans le code de la requête"
        errors.filter { it.variable == ext.name && it.stepName == stepName && !it.message.contains("non résolue") }
            .forEach { problems += it.message }
        when (ext.strategy) {
            ExtractionStrategy.XPATH -> problems += "XPath n'existe pas dans k6 : converti en sélecteur k6/html approximatif, à vérifier"
            ExtractionStrategy.UNKNOWN -> if (problems.none { it.contains("expression") }) problems += "Extracteur sans expression exploitable : valeur par défaut utilisée"
            else -> {}
        }
        ext.fromVariable?.let { from ->
            if (code.isNotEmpty() && !code.contains(SanitizeName.toJsIdentifier(from)) && !code.contains("get_"))
                problems += "La variable source \${$from} n'apparaît pas dans le code k6"
        }
        return Row(ext.name, kind, details.joinToString("\n"), location, "ctx.$id", code,
            mentions.firstOrNull()?.plus(1), problems, mentions.lastOrNull()?.plus(1))
    }

    // ------------------------------------------------------------------ JavaScript setValue / SQL

    private fun javascriptRow(name: String, step: JavaScriptStep, location: String, node: SourceNode?, lines: List<String>): Row {
        val id = SanitizeName.toJsIdentifier(name)
        val problems = mutableListOf<String>()
        val source = step.originalScript ?: step.script
        val setLines = source.lines().filter { it.contains("setValue") && it.contains("\"$name\"") }.map { it.trim() }
        val range = node?.let { (it.startLine - 1) until minOf(it.endLine, lines.size) }
        val assigns = range?.filter { lines[it].trimStart().startsWith("ctx.$id = ") }.orEmpty()
        if (node == null) problems += "Script JavaScript absent du script k6"
        else if (assigns.isEmpty()) problems += "setValue(\"$name\") non converti en ctx.$id"
        val apis = neoloadApis(step.script)
        if (apis.isNotEmpty()) problems += "Le script converti utilise encore des API NeoLoad absentes de k6 : ${apis.joinToString(", ")}"
        return Row(
            name, "Script JavaScript (setValue)",
            "Script « ${step.name ?: "JavaScript"} »\n" + setLines.joinToString("\n").ifEmpty { "context.variableManager.setValue(\"$name\", …)" },
            location, "ctx.$id", assigns.joinToString("\n") { lines[it].trim() }, assigns.firstOrNull()?.plus(1), problems,
        )
    }

    private fun sqlRow(name: String, step: SqlStatementStep, location: String, node: SourceNode?, lines: List<String>): Row {
        val range = node?.let { (it.startLine - 1) until minOf(it.endLine, lines.size) }
        val line = range?.firstOrNull { lines[it].contains("sqlVariables(ctx, '") && lines[it].contains("'$name'") }
        val problems = if (line == null) listOf("Résultat de la requête SQL non exposé (sqlVariables absent)") else emptyList()
        return Row(
            name, "Résultat SQL",
            "Requête ${step.type} sur « ${step.connectionName} » :\n${step.statement.trim()}\n" +
                "Variables NeoLoad : \${$name}, \${${name}_<colonne>}, \${${name}_<colonne>_<n>}, \${${name}_<colonne>_count}",
            location, "ctx['$name…']", line?.let { lines[it].trim() }.orEmpty(), line?.plus(1), problems,
        )
    }

    // ------------------------------------------------------------------ helpers

    private fun flatten(nodes: List<SourceNode>): List<SourceNode> =
        nodes.flatMap { listOf(it) + flatten(it.children) }

    /** NeoLoad-only APIs left in a script (they would fail in k6). */
    private fun neoloadApis(script: String): List<String> = buildList {
        if (Regex("""\bcontext\.""").containsMatchIn(script)) add("context")
        if (Regex("""\blogger\.""").containsMatchIn(script)) add("logger")
        if (Regex("""\b(java|javax|Packages)\.""").containsMatchIn(script)) add("Java")
    }

    private fun policyText(p: ChangePolicy) = when (p) {
        ChangePolicy.EACH_USE -> "à chaque utilisation"
        ChangePolicy.EACH_REQUEST -> "à chaque requête"
        ChangePolicy.EACH_PAGE -> "à chaque page"
        ChangePolicy.EACH_ITERATION -> "à chaque itération"
        ChangePolicy.EACH_USER -> "par utilisateur virtuel"
    }

    private fun orderText(o: FileOrder) = when (o) {
        FileOrder.SEQUENTIAL -> "séquentiel"
        FileOrder.RANDOM -> "aléatoire"
        FileOrder.ANY -> "quelconque"
    }
}

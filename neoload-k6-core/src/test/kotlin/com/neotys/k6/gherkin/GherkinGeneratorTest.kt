package com.neotys.k6.gherkin

import com.neotys.k6.converter.LiveConverter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/** NeoLoad web User Path → Gherkin feature (readable specification): pages, links, forms, API calls, data table. */
class GherkinGeneratorTest {

    @TempDir
    lateinit var tempDir: Path

    private val home = """<html><head><title>Boutique</title><link rel="stylesheet" href="/style.css"></head><body><h1>Accueil</h1><a href="/login">Se connecter</a></body></html>"""
    private val login = """<html><head><title>Connexion</title></head><body><form id="f" action="/session" method="post">
        <label for="user">Identifiant</label><input id="user" name="user"><input type="password" name="pwd" placeholder="Mot de passe">
        <select name="lang"><option value="fr">Français</option></select><input type="checkbox" name="remember" value="1">
        <input type="hidden" name="csrf" value="abc"><button type="submit">Valider</button></form></body></html>"""
    private val space = """<html><head><title>Mon espace</title></head><body><p>Bienvenue</p><button>Commandes</button></body></html>"""
    private val seeOther = """<html><body><a href="/orders/list">See Other</a></body></html>"""
    private val orders = """<html><head><title>Commandes</title></head><body><table></table></body></html>"""

    /** Recorded project: home → link to /login → form POST /session (302 → /space) → API calls; users from a CSV. */
    private fun project(): Path {
        val dir = tempDir.resolve("Shop")
        Files.createDirectories(dir.resolve("recorded-responses"))
        Files.createDirectories(dir.resolve("variables"))
        dir.resolve("Shop.nlp").writeText("project.name=Shop\nproject.config.path=repository.xml\n")
        dir.resolve("recorded-responses/res_home").writeText(home)
        dir.resolve("recorded-responses/res_login").writeText(login)
        dir.resolve("recorded-responses/res_space").writeText(space)
        dir.resolve("recorded-responses/res_orders303").writeText(seeOther)
        dir.resolve("recorded-responses/res_orders").writeText(orders)
        dir.resolve("variables/users.csv").writeText("login;password;lang\nalice;S3cret;fr\nbob;Pa55;en\ncarol;Zz;fr\ndave;Qq;fr\n")
        val nav = """<header name="sec-fetch-dest" value="document"/><header name="sec-fetch-mode" value="navigate"/>"""
        val xhr = """<header name="sec-fetch-dest" value="empty"/><header name="sec-fetch-mode" value="cors"/>"""
        dir.resolve("repository.xml").writeText("""
            <?xml version="1.0" encoding="UTF-8"?>
            <repository>
              <http-server hostname="shop.example.com" port="443" ssl="true" uid="shop"/>
              <http-server hostname="sentry.example.io" port="443" ssl="true" uid="sentry"/>
              <variable-file delimiters=";" filename="variables/users.csv" name="Users" offset="1" order="1" policy="5" range="1" uid="v-users" useFirstLine="true" whenOutOfValues="CYCLE_VALUES">
                <column name="login" number="0"/>
                <column name="password" number="1"/>
                <column name="lang" number="2"/>
              </variable-file>
              <virtual-user errorPolicy="DO_NOTHING" failedAssertionPolicy="DO_NOTHING" type="LEGACY" uid="Achat">
                <init-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="t1"/>
                </init-container>
                <actions-container element-number="1" execution-type="0" weightsEnabled="false">
                  <weighted-embedded-action uid="t2"/>
                  <weighted-embedded-action uid="t3"/>
                  <weighted-embedded-action uid="d1"/>
                </actions-container>
              </virtual-user>
              <http-page name="01 Accueil" uid="t1"><embedded-action>r1</embedded-action><embedded-action>r1b</embedded-action><embedded-action>r2</embedded-action></http-page>
              <http-page name="02 Connexion" uid="t2"><embedded-action>r3</embedded-action><embedded-action>r4</embedded-action><embedded-action>r5</embedded-action><embedded-action>r6</embedded-action></http-page>
              <http-page name="03_Cliquer sur Commandes " uid="t3"><embedded-action>p1</embedded-action><embedded-action>r7</embedded-action></http-page>
              <http-page name="/orders" uid="p1"><embedded-action>r8</embedded-action><embedded-action>r9</embedded-action></http-page>
              <delay-action name="ThinkTime" duration="2000" uid="d1"/>
              <http-action actionType="1" method="GET" name="/" path="/" serverUid="shop" uid="r1" recordedResponseCode="200">$nav
                <responsePageFileDescription>recorded-responses/res_home</responsePageFileDescription>
                <responseHeaders>HTTP/1.1 200 OK&#xd;
            content-type: text/html</responseHeaders>
              </http-action>
              <http-action actionType="1" method="GET" name="/style.css" path="/style.css" serverUid="shop" uid="r1b" recordedResponseCode="200"/>
              <http-action actionType="1" method="GET" name="/login" path="/login" serverUid="shop" uid="r2" recordedResponseCode="200">$nav
                <responsePageFileDescription>recorded-responses/res_login</responsePageFileDescription>
                <responseHeaders>HTTP/1.1 200 OK&#xd;
            content-type: text/html</responseHeaders>
              </http-action>
              <http-action actionType="1" method="POST" name="/session" path="/session" serverUid="shop" uid="r3" recordedResponseCode="302">$nav
                <header name="Content-Type" value="application/x-www-form-urlencoded"/>
                <textPostContent><![CDATA[user=${'$'}{Users.login}&pwd=${'$'}{Users.password}&lang=${'$'}{Users.lang}&remember=1&csrf=abc]]></textPostContent>
              </http-action>
              <http-action actionType="2" method="GET" name="/space" path="/space" serverUid="shop" uid="r4" recordedResponseCode="200">$nav
                <responsePageFileDescription>recorded-responses/res_space</responsePageFileDescription>
                <responseHeaders>HTTP/1.1 200 OK&#xd;
            content-type: text/html</responseHeaders>
                <assertions><assertion-content name="Bienvenue affiché" notType="false" pattern="Bienvenue"/></assertions>
              </http-action>
              <http-action actionType="1" method="GET" name="/api/profile" path="/api/profile" serverUid="shop" uid="r5" recordedResponseCode="200">$xhr</http-action>
              <http-action actionType="1" method="POST" name="/api/1/envelope/" path="/api/1/envelope/" serverUid="sentry" uid="r6" recordedResponseCode="200">$xhr
                <textPostContent><![CDATA[{"event_id":"abc"}]]></textPostContent>
              </http-action>
              <http-action actionType="1" method="GET" name="/orders" path="/orders" serverUid="shop" uid="r8" recordedResponseCode="303">$nav
                <responsePageFileDescription>recorded-responses/res_orders303</responsePageFileDescription>
                <responseHeaders>HTTP/1.1 303 See Other&#xd;
            content-type: text/html&#xd;
            location: /orders/list</responseHeaders>
              </http-action>
              <http-action actionType="2" method="GET" name="/orders/list" path="/orders/list" serverUid="shop" uid="r9" recordedResponseCode="200">$nav
                <responsePageFileDescription>recorded-responses/res_orders</responsePageFileDescription>
                <responseHeaders>HTTP/1.1 200 OK&#xd;
            content-type: text/html</responseHeaders>
              </http-action>
              <http-action actionType="1" method="GET" name="/api/orders" path="/api/orders" serverUid="shop" uid="r7" recordedResponseCode="200">$xhr</http-action>
            </repository>
        """.trimIndent().trimStart())
        return dir
    }

    @Test
    fun `writes a French feature with background, outline, examples and deduced actions`() {
        val lp = LiveConverter().load(project())
        val s = LiveConverter().convertGherkin(lp, "Achat")
        assertThat(s.fileName).isEqualTo("achat.feature")
        assertThat(s.content)
            .startsWith("# language: fr\n")
            .contains("Fonctionnalité: Achat")
            .contains("  En tant qu'utilisateur de shop.example.com\n") // the application's host, not the monitoring one
            .contains("  Contexte: Init")
            .contains("    Étant donné que j'ouvre la page \"https://shop.example.com/\"")
            .contains("    Et que la page « Boutique » s'affiche")
            .contains("    Et que je clique sur le lien « Se connecter »")
            .contains("    Et que la page « Connexion » s'affiche")
            .contains("  Plan du scénario: Achat")
            .contains("    # ── 02 Connexion\n")
            .contains("    Quand je saisis \"<Users.login>\" dans « Identifiant »")
            .contains("    Et je saisis mon mot de passe dans « Mot de passe »")
            .contains("    Et je choisis \"<Users.lang>\" dans « lang »")
            .contains("    Et je coche « remember »")
            .contains("    Et je clique sur « Valider »")
            .contains("    # POST /session : redirection (302)")
            .contains("    Alors la page « Mon espace » s'affiche")
            .contains("    Et la page contient \"Bienvenue\"   # Bienvenue affiché")
            .contains("    Et l'application charge ses données (GET /api/profile)")
            .contains("    # ── 03_Cliquer sur Commandes\n") // trimmed
            .contains("    Quand je clique sur « Commandes »   # ⚠ à confirmer")
            .contains("    # GET /orders : redirection (303)")
            .contains("    Alors la page « Commandes » s'affiche")
            .contains("    Et l'application charge ses données (GET /api/orders)")
            .contains("    Exemples: données « Users »")
            .contains("| Users.login | Users.lang |")
            .contains("| alice       | fr         |")
            .contains("| carol       | fr         |")
            .doesNotContain("Users.password") // the password is never written: no column for it
            .doesNotContain("S3cret").doesNotContain("Pa55").doesNotContain("dave")
            .doesNotContain("style.css") // static resources are not part of the specification
            .doesNotContain("envelope") // monitoring calls of the page (Sentry) neither
            .doesNotContain("See Other") // the body of a redirect is not a page the user saw
            .doesNotContain("# ── page") // NeoLoad pages are not headings
        // one « s'affiche » per page, after the action that opened it
        assertThat(s.content).containsSubsequence("je clique sur le lien « Se connecter »", "# GET /login", "la page « Connexion » s'affiche", "Plan du scénario")
        assertThat(s.gherkinStats!!.pages).isEqualTo(6) // /, /login, POST /session, /space, /orders (303), /orders/list
        assertThat(s.gherkinStats!!.toConfirm).isEqualTo(1)
        assertThat(s.warnings).anyMatch { it.contains("Commandes") }
        // source map: every user-visible request has a node, static ones and think times none
        fun all(nodes: List<com.neotys.k6.generator.SourceNode>): List<com.neotys.k6.generator.SourceNode> = nodes.flatMap { listOf(it) + all(it.children) }
        val nodes = all(s.nodes)
        assertThat(nodes.map { it.kind }).contains("init", "actions", "transaction", "request").doesNotContain("delay")
        assertThat(nodes.filter { it.kind == "request" }.map { it.name }).containsExactly("/", "/login", "/session", "/space", "/api/profile", "/orders", "/orders/list", "/api/orders")
        val form = nodes.first { it.name == "/session" }
        assertThat(s.content.lines().subList(form.startLine - 1, form.endLine)).anyMatch { it.contains("je clique sur « Valider »") }
    }
}

# NeoLoad → k6

Convertit un projet **NeoLoad** (parcours utilisateur, scénarios, actions Kafka, SQL et SAP GUI) en scripts **k6**, et le montre **en direct dans l'interface NeoLoad** : des onglets « K6 » s'ajoutent aux vues Design et Runtime, l'arbre NeoLoad et le code k6 se répondent par surlignage, et chaque variable qui ne serait pas extraite est signalée en rouge.

Le projet contient aussi un **CLI** (export complet d'un projet) et un **analyseur de résultats NeoLoad** par Claude Code.

> Vérifié avec NeoLoad 2025.3 / 2026.2, k6 2.3, xk6-kafka 2.1.0 et xk6-sql, sur un projet réel de 51 parcours et 1 900 requêtes.

## Sommaire

- [Aperçu](#aperçu)
- [Installation](#installation)
  - [Installation sous Windows](#installation-sous-windows) — guide complet : [docs/INSTALLATION-WINDOWS.md](docs/INSTALLATION-WINDOWS.md)
- [Onglets K6 dans NeoLoad](#onglets-k6-dans-neoload)
- [Onglet Playwright](#onglet-playwright)
- [Onglet Gherkin](#onglet-gherkin)
- [Export en ligne de commande](#export-en-ligne-de-commande)
- [Ce qui est converti](#ce-qui-est-converti)
- [Kafka et SQL](#kafka-et-sql)
- [SAP GUI](#sap-gui)
- [Audit des variables et remarques en rouge](#audit-des-variables-et-remarques-en-rouge)
- [Analyse des résultats avec un LLM](#analyse-des-résultats-avec-un-llm)
- [Projet de démonstration](#projet-de-démonstration)
- [Développement](#développement)
- [Limites connues](#limites-connues)

## Aperçu

**Design → K6** : le parcours choisi est converti en mémoire ; cliquer une transaction surligne son `group`, cliquer une requête surligne son appel `http.*` avec ses extracteurs. La sélection faite dans l'arbre NeoLoad est reprise.

![Onglet K6](docs/images/onglet-k6.png)

**Design → K6 Kafka** : seuls les parcours publiant sur Kafka sont listés ; la configuration (brokers, SASL, TLS, schema registry, producteurs) est teintée en vert, les identifiants à fournir au lancement en ambre.

![Onglet K6 Kafka](docs/images/onglet-k6-kafka.png)

**Design → K6 SQL** : parcours utilisant les actions avancées SQL, convertis en xk6-sql, avec la commande `xk6 build` à utiliser.

![Onglet K6 SQL](docs/images/onglet-k6-sql.png)

**Runtime → K6** : le scénario NeoLoad (populations, durée, montée en charge, pics, délais) devient un fichier de scénario k6 exécutable, avec un scénario k6 par population. Le bouton **Lancer** le joue avec k6 sur la machine, avec une charge réduite (10 % des VU NeoLoad par défaut) et une durée maximale : VU, requêtes/s, temps de réponse, erreurs, populations, transactions et seuils SLA s'affichent en direct. Chaque run est ensuite disponible dans **Results → K6**, comme un résultat NeoLoad : résumé, valeurs par transaction (percentiles exacts, export CSV), graphiques, erreurs, seuils SLA, journal, comparaison de deux runs, rapport HTML et analyse IA. Les résultats sont rangés dans `~/.neotys/k6-results/`, hors du projet.

![Onglet Runtime K6](docs/images/onglet-runtime-k6.png)

## Installation

### Prérequis

| Outil | Rôle |
|---|---|
| JDK 21 | build et exécution des plugins |
| NeoLoad 2025.3 ou 2026.x | hôte des onglets K6 |
| k6 ≥ 2.3 | exécution des scripts générés |
| Go + xk6 | uniquement pour Kafka (`xk6-kafka`) ; k6 télécharge xk6-sql tout seul |
| Claude Code (optionnel) | corrélation et analyse des résultats |

### Build

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  ./gradlew -Dorg.gradle.java.home=$JAVA_HOME :neoload-k6-gui:shadowJar :neoload-k6-cli:shadowJar
```

| Artefact | Chemin |
|---|---|
| Plugin NeoLoad (Java Agent) | `neoload-k6-gui/build/libs/neoload-k6-gui-1.0.0.jar` |
| CLI | `neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar` |

### Installer le plugin dans NeoLoad

1. Copier le JAR dans `extlib/` de NeoLoad :
   ```bash
   cp neoload-k6-gui/build/libs/neoload-k6-gui-1.0.0.jar "/Applications/NeoLoad 2026.2/extlib/neoload-k6-gui.jar"
   ```
2. Ajouter à la fin de `<NeoLoad>/bin/NeoLoadGUI.vmoptions` (chemin absolu) :
   ```
   -javaagent:/Applications/NeoLoad 2026.2/extlib/neoload-k6-gui.jar
   ```
3. Redémarrer NeoLoad. Les onglets **K6**, **K6 Kafka**, **K6 SQL** apparaissent dans Design après « Monitors & Connectors », un onglet **K6** dans Runtime après « Runtime Users », et le menu **Outils** gagne « Exporter vers K6… » et « Analyser les résultats avec Claude… ».

Le journal du plugin est dans `~/.neotys/neoload-k6-plugin.log`.

### Installation sous Windows

Guide complet : **[docs/INSTALLATION-WINDOWS.md](docs/INSTALLATION-WINDOWS.md)** (prérequis, plugin, variables
d'environnement, k6, SAP GUI, Kafka / SQL, Playwright, Claude Code, CLI, compilation, mise à jour, désinstallation,
dépannage). Les fichiers prêts à l'emploi sont dans [`dist/`](dist/) : un `git clone` / `git pull` suffit, pas besoin
de compiler.

| Fichier | Rôle |
|---|---|
| `dist/neoload-k6-gui.jar` | plugin NeoLoad (Java Agent) |
| `dist/neoload-k6-cli.jar` | conversion en ligne de commande |
| `dist/neoload-k6-action.jar` | Custom Action : ne pas installer en l'état (incompatible avec l'API NeoLoad réelle) |
| `dist/k6-sapgui.exe`, `dist/k6-sapgui-x86.exe` | k6 + extension SAP GUI, 64 et 32 bits (selon le SAP GUI installé) |

En bref (PowerShell administrateur pour les deux premières étapes) :

1. Fermer NeoLoad, copier `dist\neoload-k6-gui.jar` dans `C:\Program Files\NeoLoad 2026.2\extlib\`.
2. Ajouter à la fin de `bin\NeoLoadGUI.vmoptions`, sur une ligne seule et sans guillemets :
   ```
   -javaagent:C:\Program Files\NeoLoad 2026.2\extlib\neoload-k6-gui.jar
   ```
3. Relancer NeoLoad ; journal : `Get-Content "$env:USERPROFILE\.neotys\neoload-k6-plugin.log" -Encoding UTF8 -Tail 40`.
4. k6 : `winget install k6 --source winget`, puis relancer NeoLoad.

Le plugin et les programmes qu'il lance ne voient que les variables d'environnement **Windows persistantes** (pas
celles d'une console) : `K6_BINARY`, `CLAUDE_CODE_PATH`… Le proxy, lui, se règle dans **Check User Path K6 → Options…**
(proxy NeoLoad ou proxy k6) : il est appliqué à chaque rejeu et exporté dans `config/proxy.env`. Le plugin a été
développé et vérifié sur macOS ; ce qui reste à vérifier sous Windows est listé à la fin du guide.

## Onglets K6 dans NeoLoad

- Le projet est lu sur disque : enregistrer dans NeoLoad (⌘S) rafraîchit l'aperçu ; **Actualiser** force la relecture.
- **Exporter…** ouvre le dialogue d'export classique, **Copier** et **Enregistrer…** sortent le script affiché.

Le menu **Actions K6 ▾** de la barre des onglets K6 regroupe les actions suivantes.

- **Créer le script k6 avec Claude (corrélation)** (clic droit sur un parcours, ou menu **Actions K6 ▾**) : Claude Code part du script sans corrélation (ou des extracteurs NeoLoad), lit les requêtes et réponses enregistrées (secrets masqués), pose les extracteurs, rejoue le script avec k6 jusqu'à ce qu'il soit conforme et rend un rapport ; le plugin rejoue lui-même le script final pour le confirmer. Nécessite Claude Code installé et connecté.
- **Vérifier la conversion** liste chaque variable du parcours (variables du projet, extracteurs, `setValue` JS, résultats SQL, références non définies) : variable NeoLoad, variable k6, état ✔ vert ou ✖ rouge. L'infobulle donne l'expression NeoLoad, le code k6 généré ou le problème ; double-clic pour surligner le code.
- **Check User Path K6** joue le script k6 du parcours avec 1 VU, comme le « Check User Path » de NeoLoad : arbre du parcours avec ✔/✖ par requête, tableau des requêtes jouées, et pour chacune la requête envoyée, la réponse (corps, rendu HTML, réponse enregistrée par NeoLoad), les variables extraites, son code k6 et le journal. **Options…** : nombre d'itérations, think times, ressources statiques ignorées (`.css`, images, icônes…), binaire k6, variables `--env` et **proxy** (un proxy des Préférences de NeoLoad, ou un proxy défini dans le plugin par **Gérer…** : hôte, port, utilisateur, exclusions, bouton Tester). Le proxy choisi sert à tous les rejeux (Check User Path K6, Compare, Lancer, corrélation Claude, Playwright) et part dans `config/proxy.env` des exports.
- **Compare validation NL vs K6** joue le parcours N tours avec le Check User Path de NeoLoad (piloté par le plugin) puis avec k6, sans think times, et compare les temps de réponse requête par requête et par transaction (médiane des tours, appariement par uid) : écarts au-delà de ±30 % et 100 ms, statuts différents, graphique, CSV. Option « k6 : inclure connexion/TLS », car NeoLoad compte l'établissement de la connexion et `http_req_duration` de k6 non. Chaque tour joue réellement le parcours deux fois.
- L'arbre de gauche reprend Init / Actions / End, transactions, pages, requêtes, délais, boucles, conditions, scripts JS, actions Kafka et SQL, avec les numéros de lignes k6 ; cliquer dans le code sélectionne l'élément correspondant.
- La zone « Avertissements de conversion » ne montre que ce qui concerne le parcours affiché.
- Dans Runtime, sélectionner un scénario ou une population dans NeoLoad sélectionne le bloc k6 correspondant ; chaque population est teintée dans le code, et le panneau « Explication k6 » décrit le concept surligné (executor, stages, durée, délais, exec, teardown…) avec des liens vers la documentation k6.

## Onglet Playwright

Un onglet **Playwright** suit « K6 SAP » : pour chaque parcours, l'arbre NeoLoad et le script Playwright (TypeScript)
avec le même surlignage que l'onglet K6, en deux modes :

- **API** : les requêtes enregistrées rejouées avec `request.fetch` (extracteurs, variables, redirections), aussi fidèle
  que le script k6 ;
- **Navigateur** : un vrai script d'interface déduit de l'enregistrement (pages, liens et formulaires trouvés dans les
  pages enregistrées, appels API attendus, clics déduits du nom des transactions marqués « ⚠ à confirmer »).

**Actions Playwright ▾ → Check User Path Playwright** joue le script avec Chromium (`npx playwright test` ; Node.js requis,
`@playwright/test` et Chromium sont installés une fois dans `~/.neotys/playwright-runtime`) : étapes ✔/✖, capture par
étape, réseau, **couverture** des requêtes NeoLoad retrouvées pendant le rejeu, trace et rapport HTML Playwright.
**Exporter…** écrit un projet Playwright complet (`package.json`, `playwright.config.ts`, `tests/`, `data/`). Les mots
de passe ne sont jamais copiés (`NL_PASSWORD`) ; une variable NeoLoad `X` se surcharge par `NL_X`. En mode navigateur,
l'attente d'une requête, d'un élément ou d'une navigation est de **10 minutes par défaut**, réglable par `NL_WAIT_MS`
(millisecondes) ou dans les options de la fenêtre.

## Onglet Gherkin

Un onglet **Gherkin** suit « Playwright » : pour chaque parcours **web**, un fichier `.feature` Cucumber en français
(`# language: fr`) qui raconte le parcours comme l'utilisateur l'a joué — pages ouvertes, liens cliqués, formulaires
remplis (libellés des champs lus dans les pages enregistrées), données chargées par l'application, assertions — avec un
`Plan du scénario` et une table `Exemples` tirée des fichiers de données (mots de passe jamais écrits). Les redirections,
ressources statiques et appels de télémétrie (Sentry, analytics) n'apparaissent pas ; les actions que l'enregistrement ne
montre pas (menus d'une application à page unique) sont déduites du nom des transactions et marquées « ⚠ à confirmer ».
C'est une spécification lisible pour l'équipe (métier, recette), pas un test exécutable. Même arbre et même surlignage que
l'onglet K6 ; **Exporter…** écrit le `.feature` du parcours ou de tous les parcours web. SAP, Kafka et SQL sont hors
périmètre (en commentaire).

```gherkin
# language: fr
Fonctionnalité: CDT01 - Connexion
  En tant qu'utilisateur de grdf-preprod.sendingly.numberly.com
  Je veux me connecter à l'application

  Plan du scénario: CDT01 - Connexion
    # ── 01- Home
    Quand j'ouvre la page "https://grdf-preprod.sendingly.numberly.com/"
    Alors la page « Sendingly » s'affiche
    # ── 02- Email
    Quand je saisis "<Users.Email>" dans « Adresse email »
    Et je clique sur « Suivant »
    Alors la page « Numberly » s'affiche
    # ── 04 - Connexion
    Quand je saisis "<Users.MAIA>" dans « identifier »   # ⚠ à confirmer
    Et je saisis mon mot de passe dans « passcode »   # ⚠ à confirmer
    Et je valide   # ⚠ à confirmer
    Alors la page « Sendingly » s'affiche
    Et l'application charge ses données (GET /api_v2/sessions, GET /api_v2/users et 7 autre(s))

    Exemples: données « Users »
      | Users.Email        | Users.MAIA |
      | …@grdf.fr          | BB6099     |
```

## Export en ligne de commande

```bash
# Tout le projet
java -jar neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar \
  --project /chemin/MonProjet --output ./k6-export

# Un seul parcours, avec le détail des avertissements
java -jar neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar \
  --project /chemin/MonProjet --output ./k6-export \
  --user-path "Parcours_Commande_Pizza" --verbose
```

Formats acceptés : projet natif (`.nlp` + `config.zip`, ou `config/` et `repository.xml` des anciennes versions), projet en mode **collaboration** (dossier `team/` du team server / git, sans `config.zip`) et projet « as-code » YAML.

```
k6-export/
├── scripts/<parcours>.js      # un script par parcours utilisateur
├── scenarios/<scenario>.js    # options k6 + exec par population (importe les scripts)
├── lib/helpers.js
├── data/                      # CSV des variables fichier
├── config/proxy.env           # proxy des scripts (PROXY_URL, PROXY_USER, NO_PROXY, TLS) — jamais le mot de passe
├── run.sh / run.ps1           # lanceurs : chargent config/proxy.env puis k6 run
├── README.md                  # comment lancer, variables d'environnement
├── error.log                  # toutes les erreurs et avertissements de la conversion, par élément NeoLoad
└── conversion-report.json     # statistiques, avertissements, erreurs (JSON)
```

```bash
cd k6-export
./run.sh scripts/parcours-commande-pizza.js          # macOS / Linux / Git Bash ; .\run.ps1 sous Windows
./run.sh --env-file config/recette.env scenarios/all-scenarios.js
k6 run scripts/parcours-commande-pizza.js            # sans proxy : k6 directement
```

**Proxy** : k6 ne connaît que `HTTP_PROXY` / `HTTPS_PROXY` / `NO_PROXY` dans son environnement (pas de PAC, pas de proxy
système, authentification Basic). La configuration est donc un fichier à part, `config/proxy.env`, que `run.sh` /
`run.ps1` appliquent avant `k6 run` ; `--proxy http://hote:port [--proxy-user u] [--no-proxy liste] [--insecure-tls]` le
remplit depuis la CLI, le dialogue d'export depuis la GUI. Le mot de passe n'est jamais écrit : `PROXY_PASSWORD` dans
l'environnement, sinon le lanceur le demande. Un fichier par environnement (`config/recette.env`) se choisit par
`--env-file`.

Le rapport console commence par la section « Errors: variables not extracted / not resolved » si des références ne peuvent pas être converties.

## Ce qui est converti

| NeoLoad | k6 |
|---|---|
| Init / Actions / End | `nlInit()` au premier tour de chaque VU (session partagée avec les Actions) / `default function` / `teardown()` |
| Requête de redirection NeoLoad | URL lue dans le `Location` de la réponse précédente |
| Transaction, page | `group(...)` |
| Requête HTTP, SOAP | `http.get/post/request`, en-têtes communs factorisés, `BASE_URL` surchargeable par `__ENV` |
| Extracteur regexp / JSONPath / XPath | `body.match(...)`, `res.json(...)`, `k6/html` ; occurrence n, aléatoire |
| Assertions | `check(...)` |
| Délai, think time | `sleep(...)` |
| Boucle, while, if, switch, GoToNext, fork | `for`, `while` sécurisé, `if/else`, `switch`, `return`, séquentiel |
| Variables constante, compteur, aléatoire, date, JavaScript | constantes et fonctions JS |
| Variable fichier CSV, variable liste | `SharedArray` + `get_<var>()` (ligne partagée entre VU comme NeoLoad) |
| Script JavaScript NeoLoad | inline, `getValue`/`setValue` traduits, `logger` → `console` |
| Élément désactivé | ignoré, compté dans les avertissements |
| Population d'un scénario | un scénario k6 avec `exec`, `executor`, `startTime`, `gracefulStop` |
| Charge constante / par itération / sans limite | `constant-vus`, `per-vu-iterations`, durée `DURATION` surchargeable |
| Ramp-up, pics, charge personnalisée | `ramping-vus` avec `stages` calculées |
| Kafka (`KafkaSendAction`) | `Producer.produce()` xk6-kafka avec SASL/TLS, headers, Avro via schema registry |
| SQL Connection / SQL / SQL Disconnection | `sql.open()`, `db.exec()`, `db.query()` xk6-sql, métriques `sql_duration` / `sql_errors` |
| WebSocket (canal, message) | `k6/websockets` : `new WebSocket(...)` avec les cookies de la session HTTP, messages envoyés à l'ouverture du canal, fermeture en fin d'itération (métriques `ws_sessions`, `ws_msgs_sent`, `ws_msgs_received`) |

Les mots de passe ne sont **jamais copiés** dans les scripts : ils se passent par variables d'environnement (`KAFKA_SASL_PASSWORD`, `SCHEMA_REGISTRY_PASSWORD`, `DB_<CONNEXION>_PASSWORD`).

## Kafka et SQL

```bash
# Kafka : binaire k6 construit avec xk6-kafka (CGO requis)
go install go.k6.io/xk6/cmd/xk6@latest
CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0
./k6 run --env KAFKA_BROKERS=broker:9093 --env KAFKA_SASL_PASSWORD=... scripts/mon-parcours.js

# SQL : k6 ≥ 1.x provisionne xk6-sql et le driver automatiquement
k6 run --env DB_MAC_PASSWORD=... scripts/mon-parcours.js
# ou un binaire explicite
xk6 build --with github.com/grafana/xk6-sql@latest --with github.com/grafana/xk6-sql-driver-postgres@latest
```

Les résultats d'une requête SQL sont exposés à la manière de NeoLoad : `${nom}`, `${nom_colonne}`, `${nom_colonne_2}`, `${nom_colonne_count}`.

## SAP GUI

Les actions avancées SAP GUI de NeoLoad (`SapConnect`, `SapSetText`, `SapPress`, `SapClick`, `SapSelect`, `SapRead`…)
sont converties en appels de l'extension **xk6-sapgui** (dossier `xk6-sapgui/` du dépôt), qui pilote SAP GUI pour Windows
par l'API SAP GUI Scripting, comme le générateur de charge SAP de NeoLoad. L'onglet **K6 SAP** de la vue Design montre
l'arbre du parcours, le script k6 et, pour l'action sélectionnée, l'écran SAP enregistré par NeoLoad.

```powershell
# Windows, poste avec SAP GUI (scripting activé côté serveur et client) : binaire fourni dans dist/
.\k6-sapgui.exe run --env SAP_PASSWORD=... scripts\mon-parcours.js

# n'importe quel système : vérifier le déroulé du script sans SAP (actions écrites dans le journal)
k6-sapgui run --env SAPGUI_MODE=simulate scripts/mon-parcours.js
```

Les valeurs chiffrées dans NeoLoad ne sont jamais copiées : `SAP_PASSWORD` pour les champs mot de passe,
`SAP_<CHAMP>` pour les autres ; la chaîne de connexion SAP Logon se surcharge par `SAP_CONNECTION`. Le Try…Catch NeoLoad
devient un `try { } catch (e) { }` (déconnexion SAP jouée quand une action échoue). Construction, variables et métriques
(`sap_action_duration`, `sap_server_time`…) : voir [xk6-sapgui/README.md](xk6-sapgui/README.md).

## Audit des variables et remarques en rouge

À chaque conversion, les références `${x}` sont vérifiées : variable du projet, extracteur d'une requête, variable posée par un script JS, résultat SQL. Une référence que rien ne définit dans le parcours, ou un extracteur sans expression exploitable, devient une **erreur** :

- l'élément est en rouge dans l'arbre, avec ✖ et le nom de la variable ;
- ses lignes de code portent une bande rouge, le message en infobulle ;
- la zone d'avertissements commence par « ERREURS (N) » et la barre d'état passe en rouge ;
- le message indique les autres parcours qui extraient bien cette variable (extracteur oublié ?).

Le script reste exécutable : la référence devient `__ENV.X || 'x'`. En CLI, les erreurs sont listées en tête du rapport et dans `conversion-report.json`.

## Analyse des résultats avec un LLM

Menu **Outils → Analyser les résultats avec Claude…** : choisir un résultat de test (avec rapports HTML générés dans NeoLoad), puis lancer. L'analyse utilise **Claude Code** (abonnement de l'utilisateur, aucune clé d'API). Une page web s'ouvre sur `http://127.0.0.1:8686` (port suivant s'il est pris) : rapport HTML du résultat, puis question libre à Claude.

```bash
brew install ollama && ollama serve
ollama pull llama3.1:8b
```

## Projet de démonstration

[`example/neoload-native-project/K6_Demo`](example/neoload-native-project/README.md) s'ouvre tel quel dans NeoLoad et cible l'API publique QuickPizza. Il contient trois parcours (HTTP, Kafka en SASL_SSL, SQL PostgreSQL) et deux scénarios (charge constante ; ramp-up, pics et itérations), de quoi essayer chaque onglet.

```bash
java -jar neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar \
  --project example/neoload-native-project/K6_Demo --output /tmp/k6-demo
k6 run /tmp/k6-demo/scripts/parcours-commande-pizza.js
```

## Développement

```
neoload-k6-core/        moteur de conversion (Kotlin) : parsers XML/YAML, générateurs, source map, LiveConverter
neoload-k6-cli/         ligne de commande
neoload-k6-gui/         plugin NeoLoad : Java Agent, injection Swing, onglets K6 et Runtime
neoload-k6-action/      Custom Action NeoLoad
neoload-results-analyzer/  analyse des résultats (Jsoup + LLM + serveur HTTP)
example/                projets de démonstration
```

```bash
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  ./gradlew -Dorg.gradle.java.home=$JAVA_HOME :neoload-k6-core:test
```

Le plugin lit un canal de debug (`~/.neotys/neoload-k6-cmd.request`) pour piloter les onglets et prendre des captures sans toucher l'écran ; le détail des commandes, des mécanismes internes et des conventions est dans [CLAUDE.md](CLAUDE.md).

## Limites connues

- Kafka : seul l'envoi est converti ; le binaire xk6-kafka doit être construit à la main et le truststore JKS exporté en PEM.
- SQL : `autoCommit=false` et `batchSize` n'ont pas d'équivalent ; Oracle et DB2 n'ont pas de driver xk6-sql officiel.
- SAP GUI : Windows uniquement (SAP GUI installé, scripting autorisé) ; vérifié en simulation, pas encore contre un vrai SAP.
- Les scripts JavaScript NeoLoad sont traduits mais à relire : le runtime k6 n'offre pas toutes les API de NeoLoad.
- Les profils SLA ne sont pas lus au format natif.
- Les onglets lisent le projet sur disque : les modifications non enregistrées n'apparaissent qu'après ⌘S.

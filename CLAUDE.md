# NeoLoad Plugins — Guide complet

## Vue d'ensemble

Ce projet contient **2 plugins NeoLoad** intégrés dans l'interface graphique via un Java Agent :

1. **Export vers K6** — Convertit les Parcours Utilisateur NeoLoad en scripts K6, avec un onglet
   **Design → K6** d'aperçu en direct (arbre NeoLoad ↔ code K6 surligné)
2. **Analyse des résultats avec IA** — Analyse les résultats de test avec Claude Code

---

## Architecture

```
neoload-to-k6/
├── neoload-k6-core/            # Moteur de conversion NeoLoad → K6 (Kotlin)
├── neoload-k6-cli/             # CLI standalone (fat JAR)
├── neoload-k6-gui/             # Plugin GUI NeoLoad (Java Agent Swing)
├── neoload-k6-action/          # Custom Action NeoLoad (palette d'actions)
├── neoload-results-analyzer/   # Analyse des résultats avec LLM
├── xk6-sapgui/                 # Extension k6 (Go) k6/x/sapgui : SAP GUI Scripting (Windows) + mode simulation
└── example/                    # Projets NeoLoad de démonstration
    ├── neoload-project/        #   as-code YAML (default.yaml) + sortie K6 attendue (k6-output/)
    └── neoload-native-project/ #   natif (.nlp + config.zip) : K6_Demo, cible https://quickpizza.grafana.com
```

### Modules

| Module | Rôle | Langage |
|---|---|---|
| `neoload-k6-core` | Parsing XML/YAML NeoLoad + génération K6 | Kotlin |
| `neoload-k6-cli` | Interface ligne de commande | Kotlin |
| `neoload-k6-gui` | Injection GUI dans NeoLoad (menus + dialogs) | Java |
| `neoload-k6-action` | Custom Action pour la palette NeoLoad | Java |
| `neoload-results-analyzer` | Parsing HTML résultats + appel LLM + serveur web | Java |

---

## Prérequis

- **JDK 21** (NeoLoad 2025.x)
- **NeoLoad 2025.3 ou 2026.x** installé (ex. `/Applications/NeoLoad 2026.2/` ou `~/Applications/NeoLoad 2025.3/`)
- **Gradle 8.10** (wrapper inclus dans le projet)
- **k6 v2.3+** pour exécuter les scripts générés
- **xk6-kafka v2.1.0** si les parcours contiennent des actions Kafka (binaire k6 custom, voir section Kafka)
- **xk6-sql** + driver (`xk6-sql-driver-postgres`, `-mysql`, `-sqlserver`…) si les parcours contiennent des actions avancées SQL (k6 ≥ 1.x le provisionne automatiquement, voir section SQL)
- **Claude Code** (optionnel : corrélation et analyse des résultats)

---

## Build

```bash
cd neoload-to-k6

# Build complet (tous les modules)
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  ./gradlew -Dorg.gradle.java.home=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  build

# Build uniquement le plugin GUI (le plus courant)
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  ./gradlew -Dorg.gradle.java.home=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  :neoload-k6-gui:shadowJar

# Build le CLI
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  ./gradlew -Dorg.gradle.java.home=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  :neoload-k6-cli:shadowJar
```

### Artefacts produits

| Artefact | Chemin |
|---|---|
| Plugin GUI (pour NeoLoad) | `neoload-k6-gui/build/libs/neoload-k6-gui-1.0.0.jar` |
| CLI standalone | `neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar` |
| Custom Action | `neoload-k6-action/build/libs/neoload-k6-action-1.0.0-all.jar` |

---

## Installation dans NeoLoad

### 1. Copier le JAR

```bash
# adapter le chemin à votre installation (ex. /Applications/NeoLoad 2026.2/)
cp neoload-k6-gui/build/libs/neoload-k6-gui-1.0.0.jar \
   "/Applications/NeoLoad 2026.2/extlib/neoload-k6-gui.jar"
```

### 2. Ajouter le Java Agent

Éditer `<NeoLoad>/bin/NeoLoadGUI.vmoptions` et ajouter à la fin (chemin absolu du JAR) :

```
-javaagent:/Applications/NeoLoad 2026.2/extlib/neoload-k6-gui.jar
```

### 3. Redémarrer NeoLoad

Fermer complètement NeoLoad et le relancer (macOS : `osascript -e 'tell application "NeoLoadGUI" to quit'`
puis `open -a "/Applications/NeoLoad 2026.2/bin/NeoLoadGUI.app" --args -project <projet>.nlp`).
Deux nouvelles entrées apparaissent dans le menu **Outils** (ou **Tools**) :
- **Exporter vers K6...**
- **Analyser les résultats avec Claude...**

et les onglets **K6**, **K6 Kafka**, **K6 SQL**, **K6 SAP**, **Playwright** et **Gherkin** apparaissent dans **Design**, après **Monitors & Connectors**.

### Vérification

Consulter le log du plugin :
```bash
cat ~/.neotys/neoload-k6-plugin.log
```

Vous devez voir :
```
[NeoLoad-K6] Agent premain() called. Starting injection thread...
[NeoLoad-K6] ✅ Injection successful on attempt X
[NeoLoad-K6] ✅ K6 tabs inserted at index 3 of [User Paths, Populations, Monitors & Connectors, K6, K6 Kafka, K6 SQL, K6 SAP, Playwright, Gherkin]
```

---

## Plugin 1 : Export vers K6

### Depuis la GUI NeoLoad

1. **Outils → "Exporter vers K6..."** ou **clic droit sur un User Path**
2. Le projet est auto-détecté
3. Sélectionner un parcours ou laisser vide pour tout exporter
4. Cliquer **Exporter**

### Onglet « K6 » (aperçu en direct)

Le plugin ajoute un onglet **K6** après **Monitors & Connectors** dans la vue **Design**
(c'est un vrai onglet du `JTabbedPane` de NeoLoad, inséré par `K6DesignTabInjector`).

- Le parcours sélectionné dans la liste est converti **en mémoire** (`LiveConverter`, rien n'est écrit
  sur disque) et affiché avec coloration syntaxique (`JsCodeView`).
- À gauche, l'arbre des éléments NeoLoad (Init/Actions/End, transactions, requêtes, délais, boucles,
  conditions, JS…) avec les numéros de lignes K6 correspondants.
- **Cliquer un élément surligne son code K6** : transaction → `group(...)`, requête → appel `http.*` +
  extracteurs + `check`, boucle → `for`, etc. Cliquer dans le code sélectionne l'élément.
- **La sélection faite dans l'arbre NeoLoad (onglet User Paths) est reprise** à l'ouverture de l'onglet K6 :
  sélectionner une requête dans NeoLoad puis cliquer K6 montre directement son code.
- La zone « Avertissements de conversion » ne montre que ce qui concerne le parcours affiché : erreurs et
  avertissements du script, puis « Projet (ce parcours) » = avertissements du parser localisés dans ce parcours
  (`UserPath[nom]`) et avertissements globaux du projet. Ceux des autres parcours sont masqués.
- L'aperçu se recharge quand le projet est **enregistré** (⌘S : NeoLoad réécrit `config.zip`), ou via
  **Actualiser**. Boutons **Exporter…** (dialogue d'export classique), **Copier**, **Enregistrer…**.

Le mapping élément → lignes vient de marqueurs `// @nl:begin:<kind>:<name>` / `// @nl:end` émis par
`K6Generator` quand `sourceMap = true`, puis extraits et supprimés par `SourceMapExtractor` (voir
`generator/SourceMap.kt`). Les scripts exportés en fichiers ne contiennent jamais ces marqueurs.

#### Bouton « Check User Path K6 » (équivalent du « Check User Path » NeoLoad)

L'entrée **Check User Path K6** du menu **Actions K6 ▾** (barre des onglets K6 / K6 Kafka / K6 SQL, qui regroupe
Check User Path K6, Vérifier la conversion et Créer le script k6 avec Claude) ouvre `K6CheckUserPathDialog` (non modal),
calqué sur le Check User Path de NeoLoad ; le moteur est `validate/K6Validator.kt` (core) :

1. le parcours est exporté dans un dossier temporaire en **mode vérification**
   (`ConversionConfig.validationTags = true`) : chaque requête porte le tag `nl_recorded` (statut enregistré,
   `recordedResponseCode`) et est suivie de `nlTrace(id, res, ctx, vars, skipped, rec)`, qui écrit sur la console
   `@@NLTRACE@@{json}` (requête envoyée : méthode, URL, en-têtes, corps ; réponse : statut, en-têtes, corps coupé à
   `__ENV.NL_BODY_LIMIT`, durée, erreur ; variables extraites : nom NeoLoad, clé `ctx`, valeur, valeur par défaut).
   `id` = rang de la requête dans le parcours, même ordre que les nœuds `request` du source map
   (`K6Validator.requestsOf`). Les scripts exportés normalement ne contiennent jamais cette trace ;
2. `k6 inspect`, puis `k6 run --vus 1 --iterations N --console-output k6-console.log --out json=…` ; les lignes
   logfmt de la console sont décodées (`goUnquote`, y compris `\U00xxxxxx`) puis lues avec Jackson (`parseTraces`).

**Affichage en temps réel, comme « Valider un Parcours Utilisateur » de NeoLoad** : pendant que k6 joue, le fichier
`--console-output` est suivi par `validate/ConsoleTail.kt` (k6 l'écrit ligne par ligne ; fichier ouvert et refermé à chaque
passage pour Windows, découpe sur `\n` avant le décodage UTF-8) et chaque ligne est donnée à `K6Validator.onTrace` /
`onEvent` (propriétés d'instance : la signature de `validate` ne change pas ; `liveIntervalMs`, `stop()`). Le script de
vérification émet un événement par élément (`generator/ValidationTrace.kt`, champ `ev`) : `start` (nom, nombre d'étapes),
`iter`, `b` / `e` (début / fin de **chaque** élément, `n` = rang de l'étape en pré-ordre, Init -1, Actions -2, End -3 ;
`e.st` ok / ko / abort / stop / skip, `w` = attente calculée non jouée), `req` / `sap` (la trace, avec `n`, la clé de tour
`k` et le résultat de chaque assertion nommée `asr`), `tour`, `br` (branche If / Switch / Try), `x` (exception : élément,
chemin, attrapeur), `fin` (exception qui a arrêté l'itération). Toutes les lignes d'instrumentation finissent par
`// @nlv` (ou commencent par `nlTrace(`, ou sont dans le bloc `@nltrace`) : `ClaudeCorrelation.cleanForExport` les retire.
Les littéraux de ces lignes sont entre guillemets doubles (le `ScriptOptimizer` ne remonte que les littéraux entre
apostrophes). `validate/CheckTimeline.kt` (Kotlin pur, testé sans Swing) en fait les lignes du tableau : parcours,
sections, transactions, **pages** (transaction de requêtes), boucles et **une ligne par tour**, conditions (branche jouée),
requêtes, actions SAP, scripts (JS-OK / JS-KO), délais (« non joué »), avec leur état (en cours, ✔, ✖, ignorée, interrompu,
arrêté) ; `notPlayed` dit pourquoi un élément de l'arbre n'a pas été joué (branche non prise = neutre ; après une
exception, le délai max ou une erreur k6 = **erreur** ; arrêt utilisateur). La fenêtre ne lit aucun fichier : les fils k6
déposent les événements dans une file, un `javax.swing.Timer` (option **Rafraîchir toutes les X ms**, 250 par défaut)
les applique, insère les nouvelles lignes, repeint les lignes et les nœuds de l'arbre qui changent ; « Suivre » fait
défiler jusqu'au dernier élément tant qu'aucune ligne n'est sélectionnée ; **Arrêter** tue k6 (les éléments joués
restent) ; fermer la fenêtre pendant un run demande confirmation et arrête k6 (l'onglet K6 ne remplace jamais une
fenêtre dont la vérification tourne). Verdict : compte les éléments non joués après une erreur et une itération
interrompue par une exception (k6 sort pourtant avec 0) ; une assertion en échec rend sa requête rouge (les checks k6
de la sortie JSON ne sont comptés à part que si aucune assertion de trace n'a échoué). Colonne **Différence** (option) :
`ResponseDiff` = part des caractères qui diffèrent entre la réponse rejouée et la réponse enregistrée (sacs de jetons
pondérés, approximation du calcul de NeoLoad), hors verdict, en orange au-delà de 30 %.

Fenêtre : barre (parcours, **Lancer**, **Arrêter**, **Options…**, verdict / compteur provisoire « ● En cours : 12 / 44 »),
**arbre** du parcours comme l'onglet K6 (Init / Actions, ou « Actions · itération k » si N > 1 / End ; ✔ vert, ✖ rouge
remonté aux conteneurs, ● en cours, horloge = en attente, « – ignorée », ○ non jouée, ! interrompue, ■ arrêtée),
**tableau chronologique** façon NeoLoad (Date, Action avec retrait et icône, Code de réponse, Enregistré, Assertions,
Différence, Durée, Itération ; « Erreur suivante », « Suivre »), synchronisé avec l'arbre (la ligne choisie donne
l'occurrence exacte d'une requête jouée dans une boucle), et onglets **Détails** (résumé du parcours façon NeoLoad :
pages, requêtes, données reçues, temps d'exécution avec les attentes non jouées, erreurs, exceptions ; pour une requête :
verdict, statut k6/enregistré, URL jouée, redirection NeoLoad,
variables trouvées, lignes k6), **Requête** (envoyée, JSON indenté), **Réponse** (statut + en-têtes ; sous-onglets
Corps, Rendu HTML simplifié sans scripts/images, **Enregistré (NeoLoad)** = `recorded-responses/res_…` +
en-têtes `responseHeaders` du projet), **Variables** (NeoLoad / `ctx.x` / valeur / ✔✖, infobulles de
`VariableCheck`), **Code k6** (lignes surlignées) et **Journal k6**. Double-clic ou « Voir dans l'onglet K6 » →
surlignage dans l'onglet K6 (le parcours y est sélectionné si besoin). Une requête est ✖ si erreur k6, statut ≠
enregistré (sauf deux statuts < 400) ou variable non trouvée (valeur par défaut / `<NOT FOUND>`).

**Options…** (`K6CheckOptionsDialog`, mémorisées par `Preferences`) : binaire k6, variables `--env`, **proxy** (section
« Proxy des rejeux et de l'export » ci-dessous), délai max,
**Jouer N itération(s) des Actions** (Init au 1er tour, End une fois par le VU après le dernier tour, avec sa session),
think times, comparaison aux statuts
enregistrés, corps conservés (Ko), **ressources statiques ignorées** par extension (`.css`, images
`.jpg .jpeg .png .gif .webp .svg .bmp`, icônes `.ico` cochés par défaut ; polices, `.js`, autres extensions au choix),
avec le décompte pour le parcours. Une requête statique qui porte un extracteur est toujours jouée. Vérifié sur SMK :
CDT01 – Navigation 103 requêtes conformes + 21 ignorées (124) ; CDT04 « Liste vide » montre `/contact-lists/undefined`
(variable `Contact_List_ID.ID`).

#### Proxy des rejeux et de l'export (`config/proxy.env`, `run.sh`, `run.ps1`)

k6 n'a aucune notion de proxy dans ses `options` ni dans `--config` : il lit seulement `HTTP_PROXY` / `HTTPS_PROXY` /
`NO_PROXY` dans l'environnement du processus (Go), et ses options peuvent venir de variables `K6_…`
(`K6_INSECURE_SKIP_TLS_VERIFY`). Pas de script PAC, pas de proxy système, authentification Basic seulement. Le proxy
vit donc dans un **fichier à part du projet exporté**, `config/proxy.env` (`PROXY_NAME`, `PROXY_URL`, `PROXY_USER`,
`NO_PROXY`, `K6_INSECURE_SKIP_TLS_VERIFY` ; **jamais le mot de passe**), appliqué par les lanceurs `run.sh` / `run.ps1`
avant `k6 run` (`./run.sh [--env-file config/recette.env] scripts/x.js …` ; `PROXY_PASSWORD` dans l'environnement,
sinon demandé en saisie masquée si `PROXY_USER` est renseigné ; `K6_BINARY` pour un autre binaire). Le fichier et les
lanceurs sont toujours écrits (export GUI, onglet K6, CLI `--proxy http://hote:port [--proxy-user u] [--no-proxy liste]
[--insecure-tls]`, export Playwright avec `npx playwright test`). Moteur : `config/ProxyConfig.kt` (`envFile()`,
`environment()`, `noProxy()` : `localhost,127.0.0.1,::1` + exclusions NeoLoad converties, `*.grdf.net` → `.grdf.net`),
`EnvFile` (lecture du fichier et composition de l'environnement, **la même logique que les lanceurs**),
`output/Launchers.kt`, `config/NeoLoadProxies.kt` (section `[Proxy]` de
`~/.neotys/neoload/v<version>/conf/controller_user.properties`, `proxy.total.count` + `proxy.<i>.<clé>`, clés reconnues
par leur sens : name/host/port/login/password/exclu/type ; PAC ou auto-détection → `unsupported`).

Le plugin joue ses rejeux **par le même mécanisme** : `K6Validator`, `K6ScenarioRunner`, `ClaudeCorrelation` et
`PlaywrightRunner` reçoivent un `ProxyConfig?` (dernier paramètre, `null` par défaut), écrivent `config/proxy.env`
dans l'export de travail et appliquent `EnvFile` à l'environnement du processus (`# Proxy : …` dans le journal, mot de
passe masqué ; Claude Code hérite des variables, donc `sh verify.sh` → k6 aussi). Options du Check User Path K6, section
**Proxy** : `○ Aucun ○ Proxy NeoLoad [liste de NeoLoad, bouton Relire] ○ Proxy k6 [liste du plugin, Gérer…]`, case
« Ignorer la vérification TLS », aperçu du `config/proxy.env` ; `Options.proxy(parent)` / `proxyBlocking(parent)`
résolvent le proxy avec son mot de passe : déchiffré par réflexion sur `com.neotys.proxy.ProxyConfig` de NeoLoad
(`setPasswordEncrypted` / `setPrefixedEncryptedPassword` puis `getPassword`, `NeoLoadProxyAccess`), sinon demandé une
fois par session (jamais enregistré). « Proxys k6 » (`K6ProxyDialog`, `ProxyStore`, nœud Preferences
`com/neotys/k6/gui/proxies`) : nom, hôte, port, utilisateur, mot de passe mémorisé (encodé dans les Preferences) ou
demandé au lancement, exclusions, TLS, bouton **Tester** (client HTTP Java via le proxy). Le dialogue « Exporter vers
K6 » a une ligne **Proxy** préremplie avec ce choix. Tests : `ProxyConfigTest` (fichier, environnement, lecture
NeoLoad, `run.sh` joué avec un faux k6, vrai k6 à travers un mini proxy HTTP local authentifié).

**Format exact des clés `[Proxy]` de NeoLoad : à relever** en créant un proxy dans Préférences → Proxy (le lecteur est
tolérant aux noms de clés, mais `exclustionList` / `passwordEncrypted` sont ceux du XML `proxy-config`, pas forcément
ceux du fichier de préférences).

#### Bouton « Vérifier la conversion » (variables NeoLoad → k6)

L'entrée **Vérifier la conversion** du menu **Actions K6 ▾** ouvre `K6ConversionCheckDialog` (non modal, rafraîchi quand on change
de parcours) ; le moteur est `converter/VariableCheck.kt` (core). Une ligne par variable définie ou utilisée
par le parcours, dans cet ordre : variables du projet référencées (constante, fichier, liste, compteur,
aléatoire, JavaScript, date), extracteurs des requêtes, variables posées par les scripts JS (`setValue`),
résultats SQL, puis références que rien ne définit. Trois colonnes :

| Colonne | Contenu | Infobulle |
|---|---|---|
| Variable NeoLoad | nom + type | définition NeoLoad : regexp/JSONPath/XPath, occurrence, gabarit, décodeur, valeur par défaut, requête ; fichier, colonnes, ordre, politique ; script… et l'élément où elle est définie |
| Variable k6 | `ctx.x`, `get_x()`, `CONST`, `counter_x()`, `js_x()`, `__ENV.X \|\| 'x'` | code k6 généré (bloc d'extraction, déclaration SharedArray…) et sa ligne |
| État | ✔ vert / ✖ rouge | liste des problèmes |

Est ✖ toute variable dont le code k6 est introuvable dans l'élément attendu, qui porte une erreur de conversion,
une référence non résolue (avec l'action WebSocket non convertie qui la définit, le cas échéant), une colonne
utilisée mais non déclarée (`${Fichier.Colonne}` → `undefined` en k6), un fichier CSV introuvable, un extracteur
XPath ou sans expression, un script JS qui garde des API NeoLoad (`context`, `logger`, Java). Un panneau
« Détail » reprend tout pour la ligne sélectionnée ; double-clic → sélection de l'élément et surlignage du
code k6 dans l'onglet ; « Copier le rapport » copie le tableau en texte. Sur SMK, la vérification a révélé
`${Contact_List_ID.ID}` (35 usages) alors que la variable ne déclare que `List_Name`.

#### « Créer le script k6 avec Claude (corrélation) »

Clic droit sur un parcours (arbre User Paths) ou menu **Actions K6 ▾ → Créer le script k6 avec Claude (corrélation)…** de l'onglet K6 → `K6ClaudeCorrelationDialog`
(réglages, progression en direct, rapport). Moteur : `ai/ClaudeCorrelation.kt` (core), recherche de la commande :
`ai/ClaudeCodeLocator.kt` (chemin réglable, `CLAUDE_CODE_PATH`, PATH, shell de connexion, emplacements macOS/Windows/npm,
puis le **Claude Code de l'application Claude** : `%APPDATA%\Claude\claude-code\<version>\<hash>\claude.exe`, version la plus
récente, ou le dossier `LocalCache` du paquet `Claude_*` ; c'est le seul Claude Code du poste GRDF, où l'application est
déployée par le Portail d'Entreprise sans la ligne de commande). **Connexion** : l'application connecte seulement le Claude
Code qu'elle lance ; lancé par NeoLoad, il utilise sa propre connexion (`~/.claude/.credentials.json`), absente ou expirée
sur le poste GRDF (« Failed to authenticate: OAuth session expired »). « Tester » lit `claude auth status --json` (sans
requête à Claude) et, si `loggedIn` est faux, affiche **Se connecter…** (`ClaudeCodeLocator.loginCommand` : console
`claude auth login`, connexion dans le navigateur, une seule fois) ; « Lancer » et l'analyse des résultats le proposent aussi.
**Modèle** : liste modifiable remplie par `ai/ClaudeCodeModels.kt` avec les modèles **autorisés au compte**, lus dans
`~/.claude.json` (seulement `modelAccessCache` `entitled`, `orgModelDefaultCache`, `additionalModelOptionsCache` ; les
variantes `-claude-ai` sont écartées), restreints par un `availableModels` des réglages gérés ou de `~/.claude/settings.json`,
le défaut de l'organisation en premier (GRDF, 01/12/2026 : Sonnet 5.5 par défaut, Opus 5.5, Haiku 5.5, Haiku 4.5 ; Fable
refusé) ; sans cache, les alias `sonnet` / `opus` / `haiku`. Vide = défaut de Claude Code.

1. **Espace de travail** (`<tmp>/neoload-k6-claude/<parcours>/`) : export k6 du parcours en mode vérification (`nlTrace`),
   **sans corrélation** (`stripExtractors` retire tous les extracteurs) ou en gardant ceux de NeoLoad ; `script-initial.js`
   (copie, pour les différences) ; `enregistrement/index.tsv` + `enregistrement/NNN.txt` (requête et réponse enregistrées,
   URL absolue, statut, corps de `recorded-responses/` tronqué à 60 000 caractères, binaires exclus ; mots de passe de
   formulaire/JSON, `Cookie`, `Set-Cookie`, `Authorization` masqués par défaut) ; `verify.sh` (lance `VerifyMain` avec le
   Java de NeoLoad et le JAR du plugin : le script est joué une fois et `ClaudeCorrelation.summarize` imprime
   « REQUÊTES CONFORMES : x / n », les écarts et les variables extraites) ; `verification-initiale.txt` ; `CONSIGNES.md`.
2. **Claude Code** : `claude -p --output-format stream-json --verbose --permission-mode acceptEdits` avec seulement
   `Read Write Edit MultiEdit Glob Grep Bash(sh verify.sh:*)` (refus : `Read(./k6/data/**)`, WebFetch, WebSearch), modèle
   optionnel (`--model`, sinon celui de Claude Code). Les événements (texte, outils, résultats de `verify.sh`) remontent
   dans la fenêtre ; arrêt et durée max (défaut 30 min). Claude écrit `rapport-correlation.json`
   (verdict, résumé, corrélations : variable, valeur enregistrée, source, extracteur, utilisée dans, valeur au rejeu ;
   valeurs non corrélées et raison).
3. **Contrôle par le plugin** : le script final est rejoué (`K6Validator.checkScript`) ; « Après » et l'état ✔/✖ de chaque
   variable viennent de ce rejeu (variable trouvée dans les `nlTrace`), pas seulement de Claude.

Rapport : avant/après, variables corrélées, à revoir, table avec infobulles, résumé de Claude + vérification finale ;
boutons Différences du script (diff LCS), Voir le script, Rapport HTML, **Enregistrer le script** (copie `scripts/`,
`lib/`, `data/` ; le script est nettoyé de la trace par `ClaudeCorrelation.cleanForExport`), Dossier de travail.
Préférences de la fenêtre préfixées `ai.` (le nœud est partagé avec les options du Check User Path K6).
Prérequis sur un autre poste (GRDF) : Claude Code installé et connecté au compte de l'entreprise ; proxy ou
Bedrock/Vertex/Foundry configurés dans `~/.claude/settings.json` (section `env`), car NeoLoad ne voit pas les variables
du terminal ; k6. Les données envoyées sont celles du dossier de travail : vérifier qu'elles sont autorisées.

**État des tests** : la chaîne complète est couverte par `ClaudeCorrelationTest` avec un faux `claude` (script shell qui
émet des événements stream-json, lance `verify.sh` avec le vrai k6 et écrit un rapport) : espace de travail, masquage,
vérification initiale, événements, contrôle final, rapport. Dans NeoLoad sur SMK (« CDT01 - Navigation_IA », départ sans
corrélation : 92 / 124 conformes), la fenêtre, la détection de Claude Code et le traitement d'erreur sont vérifiés, mais le
run réel s'est arrêté au bout de 1 min 26 : « You're out of usage credits » (quota Claude Code épuisé sur le poste de dev ;
2,31 $ indiqués). **Le premier vrai run de corrélation reste à faire**, par exemple sur le poste GRDF avec le Claude de
l'entreprise. Le champ « Modèle » permet de choisir un autre modèle si le modèle par défaut n'a plus de quota.

#### « Compare validation NL vs K6 » (temps de réponse NeoLoad ↔ k6)

Menu **Actions K6 ▾ → Compare validation NL vs K6…** → `K6CompareDialog` (non modal). Le parcours est joué **N tours**
(1 à 10, 3 par défaut) avec le **Check User Path de NeoLoad** puis avec le **Check User Path K6**, sans think times, et les
temps sont comparés requête par requête sur la **médiane des tours** ; moteur `validate/NlK6Comparison.kt` (core).

- **Piloter NeoLoad** (`NeoLoadCheckDriver`) : NeoLoad n'a pas d'API pour son Check User Path, le plugin le manipule comme
  un utilisateur, en cherchant les composants **par nom** (insensible à la langue) : bouton `checkAction` de la barre
  d'outils → fenêtre `CheckDialog` (un `JFrame`), combo `virtualUserCombo`, premier `JButton` sans nom de `topPanel`
  (« Start checking »). Pendant la vérification la barre `progressbar` est affichée et le bouton change ; la fin = barre
  cachée, bouton revenu, nombre de lignes de `checkTable` stable. Les résultats sont les objets
  `com.neotys.nl.controller.data.result.CheckEntry` derrière le tableau (liste trouvée par réflexion, noms de champs non
  obfusqués) : `type` (ACTION), `actionUID` (= attribut `uid` de la `http-action`, donc `Request.uid`), `requestDataHeader`
  (« GET https://… HTTP/2.0 »), `responseCode`, `duration`, `ttfb` (Optional Guava), `error`, `size`.
- **Appariement** par `uid` (repli : même méthode et même chemin, dans l'ordre) ; une requête répétée (boucle) est sommée
  dans le tour ; groupes = transaction de premier niveau de Init / Actions / End ; « à regarder » = |écart| ≥ 30 % **et**
  ≥ 100 ms ; statuts différents (deux statuts < 400 = identiques). Les ressources statiques ignorées par les options du
  Check User Path K6 sont jouées par NeoLoad mais non comparées.
- **Mesure** : `http_req_duration` de k6 exclut la connexion ; `nlTrace` transmet désormais `res.timings` (bloqué,
  connexion, TLS, envoi, attente, réception → `Trace.timings`). Sur SMK, `GET /` : NeoLoad 186 ms, k6 50 ms seul,
  208 ms avec connexion + TLS : **NeoLoad compte l'établissement de la connexion**, d'où l'option « k6 : inclure
  connexion/TLS » (recalcul sans rejouer). « Alterner l'ordre » joue k6 d'abord aux tours pairs.
- Fenêtre : barre (parcours, tours, alterner, connexion/TLS, Lancer, Arrêter, Options… = celles du Check User Path K6),
  étapes, indicateurs (médiane NeoLoad, médiane k6, écart global, à regarder, statuts différents), onglets **Comparaison**
  (groupes + requêtes, barres NeoLoad violet / k6 vert, détail par tour, TTFB NeoLoad, décomposition k6 ; double-clic →
  code k6 dans l'onglet K6 ; « Écarts seulement », CSV), **Graphique** (par transaction), **Statuts** (statuts différents,
  erreurs, requêtes NeoLoad sans équivalent, ressources ignorées), **Journal**. Préférences préfixées `cmp.`.
- Vérifié sur SMK, CDT01 – Navigation, 2 tours : 103 requêtes appariées en 1 min 12 s, aucun statut différent, NeoLoad
  13,3 s / k6 10,5 s (−21 %) sans la connexion, 11,7 s (−12 %) avec. **Chaque tour joue réellement le parcours deux fois**
  (CDT01 – Navigation va jusqu'à « Envoyer un test » / « Envoyer ») ; après un Check User Path, NeoLoad marque le projet
  modifié (`SMK*`) : ne pas l'enregistrer. La fenêtre Check User Path de NeoLoad s'est parfois fermée seule une à deux
  minutes après la fin d'une vérification (rien dans le journal du plugin) : le pilote la rouvre si besoin.

#### Remarques en rouge : variables non extraites / non résolues

Le générateur audite les variables de chaque parcours. Une référence `${x}` qu'aucune variable du projet,
aucun extracteur et aucun script JS (`setValue`) ne définit, ou un extracteur sans expression exploitable,
produit une **erreur** (`ConversionIssue` de niveau `ERROR`, attachée à l'élément NeoLoad). Dans l'onglet :
l'élément est en **rouge** dans l'arbre avec un ✖ et le nom de la variable, ses lignes de code ont une bande
rouge (infobulle = message), la zone d'avertissements commence par « ERREURS (N) », la barre d'état passe en
rouge. Le message indique les autres parcours qui extraient bien cette variable (extracteur oublié ici ?).
Le script reste exécutable : la référence devient `__ENV.X || 'x'`. En CLI, le rapport commence par la section
« Errors: variables not extracted / not resolved » avec le parcours et l'élément.

Les appels `context.variableManager.getValue("x")` des scripts JS deviennent des références `${x}` résolues
comme partout (valeur extraite, variable, colonne de fichier) ; `setValue("x", …)` rend `${x}` disponible pour la
suite du parcours. L'occurrence 0 d'un extracteur NeoLoad = occurrence aléatoire.

#### Onglets « K6 Kafka » et « K6 SQL »

Deux onglets supplémentaires suivent « K6 » et reposent sur le même panneau (`K6LivePanel.Flavor`) :

| Onglet | Parcours listés | Code généré | Bandeau « Binaire k6 requis » |
|---|---|---|---|
| **K6 Kafka** | Parcours contenant au moins une action `KafkaSendAction` | `Producer`/`produce()` xk6-kafka v2.1.0 avec SASL/TLS, schema registry (Avro) et headers | `CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0` |
| **K6 SQL** | Parcours contenant une action avancée `SQL Connection` / `SQL` / `SQL Disconnection` | `sql.open()` + `db.exec()`/`db.query()` xk6-sql, métriques `sql_duration`/`sql_errors`, variables résultat NeoLoad | `xk6 build --with github.com/grafana/xk6-sql@latest --with github.com/grafana/xk6-sql-driver-<driver>@latest` (drivers déduits des URL JDBC) |

Le script affiché est le même que dans l'onglet K6 (un parcours mixte HTTP + Kafka apparaît dans les deux) ;
la première action Kafka / SQL est surlignée à l'ouverture, le bouton « Copier la commande » copie la commande xk6.
Si aucun parcours du projet n'utilise le protocole, l'onglet l'indique dans sa barre d'état.

Couleurs : l'icône de l'onglet et le surlignage de sélection sont **verts** pour Kafka et **bleus** pour SQL
(`K6LivePanel.Flavor.accent`, icône K6 recolorée par `NeoLoadGuiInjector.loadK6Icon(Color)`). Les blocs de
configuration du script sont des nœuds du source map (`kafka-config` → brokers, identifiants SASL, TLS,
schema registry, producteurs ; `sql-config` → connexion, identifiants, DSN/ouverture, helpers) : ils sont
affichés dans l'arbre et teintés en permanence dans le code (`JsCodeView.Region`), les lignes d'identifiants
(`kafka-credentials`, `sql-credentials`) en ambre avec une clé dans la gouttière, car leur valeur n'est jamais
copiée depuis NeoLoad et doit être fournie par `__ENV` au lancement.

#### Onglet « K6 SAP » (SAP GUI, xk6-sapgui)

Troisième onglet protocole (`K6LivePanel.Flavor.SAP`, violet) : parcours contenant une action avancée SAP GUI
(`SapConnect`, `SapSetText`, `SapPress`, `SapClick`, `SapFocus`, `SapSelect`, `SapRead`, `SapClose`… : les 19 actions de
`extlib/neotys-sap-gui-actions-*.jar`). Le parser en fait des `SapStep` (action sans le préfixe `Sap`, paramètres NeoLoad
`objectId`, `value`, `key`, `caretPosition`, `rows`, `optionValue`…, noms des paramètres chiffrés, capture
`screenshotFileDescription`, réponse `responsePageFileDescription` des `SapRead`) ; `generator/SapGenerator.kt` écrit :

- `import sapgui from 'k6/x/sapgui'`, `const SAP_CONNECTION = __ENV.SAP_CONNECTION || '<connectionString>'`, `let sap = null`
  (session du VU) — nœuds `sap-config` › `sap-connection`, `sap-credentials`, `sap-session` ;
- une ligne par action : `sap = sapgui.connect(SAP_CONNECTION)`, `sap.setText('wnd[0]/usr/txtX', valeur)`,
  `sap.press('wnd[0]', 'Enter')`, `sap.click(id)`, `sap.select(id, { rows: '0' })`, `sap.read(id)`… (identifiant sans
  `ses[0]/`, autres paramètres NeoLoad en options ; `textVariable`/`typeVariable` d'un `SapRead` → `ctx.x = sapRead.text`) ;
- **valeurs chiffrées jamais copiées** : `GuiPasswordField` → `SAP_PASSWORD`, autre champ → `SAP_<NOM_OBJET>` (ex.
  `SAP_BTCH2170_USERNAME`) ; si la variable fichier qui donne l'utilisateur a une colonne `password`/`mdp`/`mot de passe`,
  le script prend `SAP_PASSWORD` et, à défaut, cette colonne (`get_credentials()['password']`, lue dans le CSV au rejeu).

Sous l'arbre, **« Écran enregistré par NeoLoad »** montre la capture (`recorded-screenshots/sc_….jpg`) de l'action SAP
sélectionnée (double-clic : ouverture), son identifiant, les variables d'environnement attendues et, pour un `SapRead`, le
texte lu à l'enregistrement (`<Message prettyType="Success">…` de `recorded-responses/`). Le i-ème nœud `sap` du source map
est la i-ème action de `LoadedProject.sapStepsOf()` (même ordre de parcours). Une sélection NeoLoad qui traverse un
Try…Catch (`…|try|Try|05 - …|Select GuiShell`) est reprise : les niveaux sans nœud k6 (« Try », « Catch ») sont sautés.

Binaire : extension Go `xk6-sapgui/` du dépôt (voir son README) ; `dist/k6-sapgui.exe` = k6 v2.3.0 + extension, compilé
depuis macOS (`GOOS=windows`). Sous Windows elle pilote SAP GUI par COM (SAP Logon via `SapROTWr.SapROTWrapper`, ou
`SapGui.ScriptingCtrl.1` avec `SAPGUI_ENGINE=control`), un fil système par connexion ; ailleurs, ou avec
`SAPGUI_MODE=simulate`, elle simule (journal `sapgui[simulate] …`, `SAPGUI_SIM_FAIL=<texte>` pour faire échouer une action).
Métriques `sap_action_duration`, `sap_actions`, `sap_action_failed`, `sap_server_time`, `sap_round_trips`.

**Check User Path K6 d'un parcours SAP** : en mode vérification, chaque action est enveloppée dans
`nlSapTrace(id, 'SapSetText', 'wnd[0]/…', paramètres, () => sap.setText(…))` (id = `K6Validator.SAP_TRACE_BASE` 100 000 +
rang de l'action parmi les nœuds `sap`) : trace `@@NLTRACE@@` avec méthode `SAP`, statut 200 ou 0 + erreur, durée,
transaction / programme / écran / temps serveur (`sap.info()`), texte lu par un `SapRead` ; valeurs chiffrées affichées
`****** (SAP_PASSWORD)`. Le dialogue les montre dans l'arbre et le tableau (statut OK / erreur, « ✔ Action SAP jouée sans
erreur »). Le binaire est choisi par `K6Validator.binaryFor` : si le script importe `k6/x/sapgui` et que le binaire
configuré ne contient pas l'extension (`k6 version`), `findSapK6` cherche `K6_SAPGUI`, `~/.neotys/k6-sapgui[.exe]`,
`k6-sapgui[.exe]` à côté du JAR du plugin (`extlib/`), puis le PATH (idem pour « Lancer » de l'onglet Runtime) ; sinon
message `SAP_BINARY_HINT`. Sur le poste de dev, `~/.neotys/k6-sapgui` (build macOS, simulation) est installé ; vérifié
dans NeoLoad sur RAPSODIE : CDT_Geneartion_JDD_SE16 20 actions, CDT_VF05 24 actions conformes (simulation).
Vérifié : les 14 parcours du projet **RAPSODIE** (`~/Downloads/Rapsodie/Script/RAPSODIE_v1`, 418 actions SAP, SNC,
`Users_SAP.csv` avec mot de passe en clair : jamais commité) convertis et joués en simulation (0 erreur ; catch joué avec
`SAPGUI_SIM_FAIL`), onglet vérifié dans NeoLoad. **Pas encore joué contre un vrai SAP** : à faire sur le poste GRDF
(SAP GUI + scripting activé côté serveur `sapgui/user_scripting` et côté client, notifications de scripting désactivées).

#### Onglet « Playwright » (scripts Playwright des parcours)

4ᵉ onglet de la vue Design, après « K6 SQL » : c'est le même panneau (`K6LivePanel.Flavor.PLAYWRIGHT`, icône deux
masques), donc même arbre NeoLoad, même surlignage, même synchronisation avec la sélection NeoLoad et même rechargement
à l'enregistrement ; le code vient de `playwright/PlaywrightGenerator.kt` (core) via `LiveConverter.convertPlaywright`.
Les scripts importent `./nl-runtime` (`src/main/resources/playwright/nl-runtime.ts` : variables, extracteurs, actions
déduites, journal réseau). Deux modes (boutons **Navigateur** / **API**, mémorisés `pw.mode`) :

| Mode | Script | Fidélité |
|---|---|---|
| **API** (`*.api.spec.ts`) | requêtes NeoLoad rejouées avec `request.fetch` (`nlFetch`, sans redirection automatique, redirections `actionType="2"` par `Location`), extracteurs (`nlExtract` : JSONPath, regexp sur corps + en-têtes, gabarit `$1$`, décodeurs HTML/URL/JS), assertions, If/While/Switch/boucles, JS NeoLoad converti | exacte, comme le k6 ; vérifié sur SMK « CDT01 – Connexion » : SSO Okta complet, 64 / 64 requêtes (seuls écarts : CSS renommés en 404) |
| **Navigateur** (`*.spec.ts`) | `page.goto` (1ʳᵉ page), clic sur le lien trouvé dans la page enregistrée précédente (`nlClickLink`), formulaire de la page enregistrée rempli et envoyé (`form.locator('[name=…]').fill`, `nlSubmit`), ressources statiques / redirections / iframes laissées au navigateur, appels API attendus (`nlExpectResponses`), pages sans lien = « ouvertes par l'application » (attendues) ; transaction métier sans action explicite : action déduite de son nom (« Cliquer sur X » → `nlClick(page,'X')`, « Saisir… » ou corps POST → `nlFill` des champs saisis par l'utilisateur, `nlSubmitActive`), sinon `nlTodo` | partielle : lignes « ⚠ à confirmer » ; sur SMK CDT01 – Navigation : 6 pages, 17 actions, 11 à confirmer |

Règles du mode Navigateur : une requête est une page si `sec-fetch-dest: document` / `sec-fetch-mode: navigate` (ou HTML
demandé et reçu ; sans en-têtes navigateur, la 1ʳᵉ requête GET qui ressemble à une page) ; `sec-fetch-dest: iframe` =
chargée par la page ; les champs déduits excluent les valeurs techniques (jetons, `state`, `handle`, ids, URL, valeurs
opaques ≥ 24 caractères, valeurs extraites) ; mots de passe jamais copiés (`process.env.NL_PASSWORD`). Une variable NeoLoad
`X` se surcharge par `NL_X` (préfixe obligatoire : sans lui, une constante `User` lisait la variable système `USER`).
`Extractor.from` n'est pas une source de recherche (c'est le type d'extracteur) : corps + en-têtes, comme le k6.

**Actions Playwright ▾ → Check User Path Playwright** (`PlaywrightCheckDialog`, moteur `playwright/PlaywrightRunner.kt`) :
le script est joué par `npx playwright test` (Chromium, 1 worker) dans un runtime partagé `~/.neotys/playwright-runtime`
(`@playwright/test` et Chromium installés une fois ; `npm` trouvé dans le PATH, Homebrew, nvm, `C:\Program Files\nodejs`,
shell de connexion). Env : `NL_NET_FILE` (chaque requête : méthode, URL, statut, ms, étape), `NL_SHOT_DIR` (capture à la
fin de chaque étape en mode navigateur, associées aux étapes dans l'ordre), rapports JSON + HTML, trace. Fenêtre :
étapes ✔/✖ (erreurs `expect.soft`), Détails (erreur, requêtes NeoLoad de l'étape ✔ / ⚠ autre statut / ✖ non faite),
Capture, Réseau, **Couverture** (requêtes NeoLoad retrouvées dans le rejeu : méthode + chemin, requête ignorée),
Code, Journal ; Ouvrir la trace (`playwright show-trace`), Rapport HTML, Dossier. Options (`pw.*`) : headed, think times,
tours des Actions, **attente max** (`pw.wait` → `NL_WAIT_MS`, **10 min par défaut** : requête attendue, élément à
cliquer/remplir, navigation ; une requête qui n'arrive jamais coûte donc cette durée), durée max du test (`pw.timeout2` →
`NL_TIMEOUT_MS`, 4 h), `--env` (`NL_PASSWORD`, `BASE_URL_*`, `NL_<VAR>`), chemin de npm. En mode API, les ressources
statiques sans extracteur sont ignorées selon les options du Check User Path K6 (`NL_SKIP_EXT`), « ignorées » dans la couverture. Une requête en échec réseau
n'arrête pas le test (comme NeoLoad). **Exporter… / Exporter le projet Playwright…** : `package.json`,
`playwright.config.ts`, `tests/*.spec.ts` + `*.api.spec.ts` + `nl-runtime.ts`, `data/`, README.

**GoToNext / Stop Virtual User** (01/12/2026) : chaque transaction est le rappel d'un `nlStep`, donc l'ancien `return;`
ne quittait que l'étape et les transactions suivantes étaient jouées. Le saut est levé (`throw nlJump(NL_GOTO_NEXT, '…')`),
traverse les étapes (`nlStep` ferme son étape **sans erreur** puis relance) et les Try…Catch (`if (nlFlow(e)) throw e;`),
et `nlVirtualUser({ init: nlInit, actions: nlActions, end: nlEnd })` (structure générée seulement si le parcours a un
saut joué ; sinon le script ne change pas) joue l'End et les tours comme le k6 : GoToNext = suite de la section sautée
(dans l'Init : les Actions sont jouées), End après le dernier tour ; Stop VU = End puis plus aucun tour (dans l'Init :
pas d'Actions) ; nouveau VU = End, variables `ctx` remises à zéro, Init au tour suivant (cookies gardés, comme le k6).
Mode navigateur : un saut sous un If / Switch / While (condition non évaluée) n'est pas joué (commentaire +
avertissement) ; avant un saut joué, les requêtes attendues des étapes englobantes sont attendues. La couverture du
Check User Path Playwright compte encore « non faites » les requêtes sautées.

**Sans npm** (poste GRDF : pas de Node.js, `nodejs.org` et le CDN des navigateurs Playwright bloqués par Zscaler) :
`tools/playwright-runtime/setup-from-neoload.ps1` prépare `~/.neotys/playwright-runtime` avec le `node.exe` et
`playwright-core` du pilote Playwright de NeoLoad (`lib/driver-bundle-<v>.jar`) plus `@playwright/test` / `playwright` de
même version pris sur `registry.npmjs.org` (autorisé). `PlaywrightRunner` lance alors `node <runtime>/node_modules/@playwright/test/cli.js`
(`findNode`, `PLAYWRIGHT_CLI`) et pointe `PLAYWRIGHT_BROWSERS_PATH` sur `<NeoLoad>/browsers` si sa révision de Chromium
est celle du runtime (`installedBrowsers`). `playwright.config.ts` reprend `HTTPS_PROXY` / `NO_PROXY` (ou `NL_PROXY` /
`NL_NO_PROXY`) pour le navigateur et les requêtes API (Playwright ne lit pas ces variables seul).

Corrections du 15/11/2026 (campagne Vega TR01–TR51) : JavaScript NeoLoad converti **avec les noms NeoLoad** en mode
API (`v('X')`, `ctx['X'] = …`, `PlaywrightGenerator.playwrightJs`, au lieu du code k6 `ctx.varX` qui ne posait jamais la
variable), condition sur un **nom de variable nu** (`var_nombre_total > 0` → `v('var_nombre_total')`), mêmes règles que le
k6 pour le formulaire `postType=1`, l'en-tête `Cookie` variabilisé (`cookie: { recorded, injected }` dans `nlFetch`), la
redirection par `refererUid` (`redirect: '<uid>'`, `keep`) et la ligne de départ des fichiers (`nlCsv(…, start)`). Mode
navigateur : écran de connexion déduit des appels API de connexion (`identifier`, `passcode` d'Okta `/idp/idx/identify` et
`/challenge/answer`, même dans une transaction technique « /… »), formulaires SAML / OpenID envoyés **par la page**
(`SAMLRequest`, `SAMLResponse`, `RelayState`…) laissés au navigateur, `nlFill` n'appuie sur Entrée que sur un écran de
connexion, une étape « à compléter » n'attend plus `NL_WAIT_MS` ses requêtes (`NL_TODO_WAIT_MS`, 3 s) ; couverture : les
fichiers statiques non demandés par la page (renommés par un nouveau build) et les redirections rejouées à l'URL du
serveur sont « ignorés », pas « non faits ».

Campagne Playwright du 15/11/2026 sur Vega TR01–TR51 (30 parcours, une itération, `tools/playwright-check/PwCheck.java`,
même moteur que la fenêtre) : **mode API** au niveau du k6 — 21 parcours réussis, 7 dont les seuls écarts sont des 200
là où NeoLoad avait enregistré une erreur (400, 403, 404, 413, 502, 503), 2 dépendant des données ou du projet (TR14 :
403 à la prise de rendez-vous, probablement déjà pris par un rejeu précédent ; TR43 : `${Var_TR43_PCE_ID}` défini nulle
part, vide en Playwright) ; TR02, 03, 04, 06, 15 et 17 sautent leur branche principale car les rejeux précédents ont
déjà créé la demande sur le même PCE (« non recevable »). **Mode navigateur** : connexion SSO Okta réussie et portail
atteint sur les 30 parcours (PFO : identifiant puis mot de passe, SAML ; PDI : identifiant + mot de passe sur un écran),
puis les écrans métier restent « à compléter » : les noms de transactions (`BP001_Changer_CAD`, `ET02_Liste_Demandes`)
ne disent pas quoi cliquer et le portail a été redéployé depuis l'enregistrement (`chunk-*.js` au lieu de `277.*.js`),
donc les champs déduits des corps JSON (`code_postal`…) n'existent pas à l'écran. Écart Node ↔ Go : une connexion
keep-alive fermée par le portail PDI pendant l'échange Okta donnait `socket hang up` en Playwright (k6 renvoie la
requête) : `nlFetch` renvoie une fois une requête idempotente interrompue.

Vérifié : tests de bout en bout (`PlaywrightGeneratorTest`, site local : lien, formulaire, redirection, API ; les deux
modes joués avec le vrai Playwright), K6_Demo (API fidèle au projet : la connexion de la démo n'a pas de corps), SMK
« CDT01 – Connexion » (API 64/64 ; navigateur : accueil, saisie de l'email, écran « GRDF Preprod » puis « 03- Environement »
à compléter car son nom ne dit pas quoi cliquer). **Étape suivante possible** : compléter les actions « à confirmer » avec
Claude (pages enregistrées + captures du rejeu), comme la corrélation k6.

#### Onglet « Gherkin » (spécification lisible des parcours web)

5ᵉ onglet de la vue Design, après « Playwright » (`K6LivePanel.Flavor.GHERKIN`, icône feuille verte) : pour chaque parcours
**web** (au moins une requête HTTP ; SAP, Kafka et SQL sont hors périmètre et apparaissent en commentaire), un fichier
`.feature` Cucumber en français (`# language: fr`) qui décrit le parcours tel que l'utilisateur l'a joué. C'est une
**spécification lisible, non exécutable** (pas de step definitions) ; moteur `gherkin/GherkinGenerator.kt` (core) via
`LiveConverter.convertGherkin`, même arbre NeoLoad, même surlignage (marqueurs du source map), même synchronisation avec
la sélection NeoLoad, coloration Gherkin (`JsCodeView.buildDocument(code, true)` : mots-clés, `"textes"`, `<paramètres>`,
`@tags`, tableaux, commentaires).

La lecture de l'enregistrement est partagée avec le mode navigateur de Playwright (`playwright/RecordingAnalyzer.kt` :
pages `sec-fetch-dest: document`, liens et formulaires des pages enregistrées, champs saisis par l'utilisateur, appels API) :

| NeoLoad | Gherkin |
|---|---|
| Init / Actions / End | `Contexte: Init` (Étant donné que / Et que) ; `Scénario:` ou `Plan du scénario:` (Quand / Alors / Et) si des variables fichier ou liste sont utilisées ; `# ── End` |
| Transaction métier (`02_Saisir Email`) | `# ── 02_Saisir Email` ; une page NeoLoad (`/login`) n'est pas un titre, ce qu'elle charge est rapporté avec la transaction |
| 1ʳᵉ page, lien trouvé dans la page enregistrée précédente | `Quand j'ouvre la page "https://…"`, `Quand je clique sur le lien « Se connecter »` |
| Formulaire trouvé dans la page enregistrée | `je saisis "<Users.login>" dans « Identifiant »` (libellé `label[for]`, label englobant, `aria-label`, `placeholder`), `je saisis mon mot de passe dans « … »`, `je choisis`, `je coche`, `je sélectionne`, `je clique sur « Valider »` (bouton du formulaire) |
| Pages et appels API (`sec-fetch-dest: empty`) | `Alors la page « Mon espace » s'affiche` (titre de la page enregistrée, sinon chemin), `Et l'application charge ses données (GET /api/profile, … et N autre(s))` : une fois par action et par transaction (dédoublonné) |
| Réponse 3xx | `# GET /login : redirection (302)` : jamais « s'affiche », son corps (« See Other ») n'est pas une page, la page suivante est sa cible (pas une action de l'utilisateur) |
| Transaction sans action visible | déduite du nom (`Cliquer sur X` → `je clique sur « X »   # ⚠ à confirmer`), des champs d'un corps envoyé (`identifier` / `passcode` Okta = écran de connexion, écrits une seule fois), de l'URL atteinte (`j'accède à la page "…"`, si elle est courte et sans valeur corrélée) ou `je réalise l'étape « X »` |
| Assertions | `Et la page contient "Bienvenue"   # nom de l'assertion`, statut, en-tête, regexp |
| Ressources statiques, iframes, formulaires SAML/OpenID envoyés par la page, télémétrie (`GherkinGenerator.TELEMETRY` : sentry, `/envelope/`, analytics…) | ignorés (ni ligne ni nœud, comptés « ressources non décrites ») |
| Variables fichier / liste | `<Fichier.Colonne>` + `Exemples:` (3 premières lignes des CSV, ligne de départ respectée, colonnes mot de passe jamais écrites) ; constantes substituées ; `${x}` extraite → `<x>` |
| Boucles, conditions, Try…Catch, JS, délais, actions non web | commentaires `# répété N fois`, `# si …`, `# script NeoLoad …`, `# <nom> : action SAP GUI (hors périmètre web)` ; délais sans ligne |

Barre d'état : lignes, étapes, pages, appels API, ressources non décrites, actions non web, ⚠ à confirmer ; la zone du bas
liste les étapes à confirmer. **Exporter…** écrit le `.feature` du parcours ou de tous les parcours web + `README.md` ;
Copier / Enregistrer… comme les autres onglets ; canal de debug `tab-gherkin`. Vérifié sur SMK (10 parcours) : CDT01 –
Connexion = 17 étapes (5 à confirmer) pour 64 requêtes, Navigation = 30 étapes pour 124 ; mots de passe jamais écrits.
Test : `GherkinGeneratorTest` (site fictif : lien, formulaire avec libellés, redirections 302 et 303 « See Other »,
télémétrie Sentry, API, CSV, source map). Non fait : Gherkin exécutable (step definitions Playwright / k6).

#### Onglet « K6 » de la vue Runtime (scénarios)

La vue **Runtime** reçoit aussi un onglet **K6**, après **Runtime Users** (`K6RuntimeTabInjector`,
`K6ScenarioPanel`). Il convertit le scénario NeoLoad choisi en **fichier de scénario k6 exécutable**
(`scenarios/<scenario>.js`, aussi produit par l'export CLI) :

- `import * as path_x from '../scripts/<parcours>.js'` pour chaque parcours des populations ;
- `export const options = { scenarios: { <population>: { exec, executor, … } } }` : une population =
  un scénario k6 (voir le tableau « Ce qui est converti ») ;
- `export function <population>(data)` qui appelle le parcours (un parcours fixé par VU, `nlPathOfVu`, si la
  population répartit plusieurs parcours), `teardown()` qui enchaîne les End des parcours quand les VU n'ont pas pu
  les jouer eux-mêmes (test à la durée ; l'Init est joué par chaque VU dans la fonction `default` du parcours).

L'arbre de gauche reprend le scénario : populations (charge, durée, délais de démarrage/arrêt), imports,
fonctions, cycle de vie ; cliquer une population ou une politique surligne ses lignes, chaque bloc de
population est teinté. Le panneau **« Explication k6 de l'élément surligné »** (`K6Docs`) décrit en termes
génériques le concept k6 du nœud sélectionné (scénario, `options`, executor `constant-vus` / `ramping-vus` /
`per-vu-iterations` et ses stages, `duration`/`iterations`, `startTime`/`gracefulStop`, `exec`,
`teardown()`, thresholds) avec des liens cliquables vers la documentation k6 ; l'executor est lu
dans le code généré de la population englobante. La sélection d'une population dans la table **Populations** de NeoLoad (ou d'un
scénario dans la liste) est reprise dans l'onglet.

#### Bouton « Lancer » de l'onglet K6 Runtime (exécution locale en direct)

**Lancer** joue le scénario affiché avec k6 sur la machine et ouvre `K6LiveRunDialog` (non modal) ; le moteur est
`validate/K6ScenarioRunner.kt` (core) :

1. `prepare` : les parcours des populations sont exportés (`ConversionPipeline`, dossier temporaire
   `neoload-k6-run/<scénario>`), puis un fichier `scenarios/<scénario>-local-run.js` est généré à partir du scénario
   **réduit** (`K6ScenarioRunner.scale` : chaque nombre de VU × `loadPercent` %, au moins 1 VU), avec ou sans les SLA
   (thresholds) et les think times. Une confirmation liste la charge, la durée et les hôtes réellement visés ;
2. `start` : `k6 run --address localhost:<port libre> --out json=k6-run.json --summary-export k6-summary.json`
   (+ `K6_WEB_DASHBOARD=true` en option).
   Chaque seconde, l'API REST de k6 donne VU, `http_reqs` (nombre, débit), `http_req_duration` (moyenne, p95),
   `http_req_failed`, `iterations` et l'état des seuils (`tainted`, par métrique : voir « États des seuils » dans la
   section Results) ; la sortie JSON, lue au fil de l'eau, donne la
   série par seconde (VU, requêtes/s, p95), les stats par transaction (`group`, réservoir de 5 000 valeurs pour le p95),
   par population (tag `scenario` = clé de la population) et les erreurs (`expected_response=false`) ;
3. la **durée maximale** (option, 10 min par défaut) arrête le test via `PATCH /v1/status {stopped:true}` ; k6 termine
   alors les itérations en cours dans la limite du `gracefulStop` du scénario (1 min sur SMK) puis joue `teardown()`.
   « Arrêter » fait de même. Un échec affiche la cause (`K6Validator.missingExtension`, ex. binaire xk6-kafka requis).

Fenêtre : état + progression + chrono (figé à la fin), indicateurs (VU actifs, requêtes/s, temps moyen, p95, erreurs,
itérations terminées), courbe Swing (VU et requêtes/s à gauche, p95 à droite), onglets Populations (double-clic →
surlignage dans le scénario), Transactions, Erreurs, Seuils (SLA), Journal k6 (sortie et résumé final de k6).
**Options…** (mémorisées) : charge en % des VU NeoLoad (10 % par défaut), durée max (`90s`, `10m`, `0` = durée du
scénario), think times, SLA, tableau de bord web k6 ; binaire k6 et `--env` viennent des options du Check User Path K6.
Vérifié sur SMK, scénario **TU** à 10 % (5 VU sur 15), 60 s : courbes, populations et transactions en direct, arrêt
automatique ; aucune itération n'est terminée en 1 min car l'Init SSO avec think times dure plus longtemps.

#### Onglet « K6 » de la vue Results (résultats des runs k6)

Chaque run lancé par « Lancer » est enregistré à la fin (`K6RunResults.save`, appelé par `K6ScenarioRunner.Run` quand
un dossier de résultats lui est passé) dans `~/.neotys/k6-results/<dossier du projet>/<yyyyMMdd-HHmmss>_<scénario>/` —
**hors du projet NeoLoad**, rien n'arrive dans son dépôt : `result.json` (métadonnées, totaux, statistiques **exactes**
par transaction min/moy/p50/p90/p95/p99/max recalculées sur toutes les mesures de `--out json`, erreurs, seuils,
populations, série par seconde, cibles, commande), `k6.log` et `k6-run.json.gz` (sortie brute, relue pour les courbes
d'une transaction : `K6RunResults.transactionSeries`). La fenêtre d'exécution propose « Voir dans Results ».

`K6ResultsTabInjector` ajoute l'onglet **K6** après « Details » (onglets de NeoLoad repérés par Values/Graphs/Summary) ;
`K6ResultsPanel` : liste « Résultat k6 » (rafraîchie toutes les 2 s si un run est ajouté ou supprimé), Actualiser,
Comparer…, HTML… (rapport autonome `K6RunResults.html` avec courbe SVG), Analyse IA (résultat converti en
`ResultsData` et envoyé au plugin d'analyse via `AnalyzerLauncher.launchWithClaudeCode(ResultsData, …)`), Renommer…,
Supprimer (confirmation, efface le dossier), Dossier ; onglets **Résumé**, **Valeurs** (table triable + export CSV),
**Graphiques** (`K6LineChart` : VU, requêtes/s, p95, moyenne, erreurs/s, tout le test ou une transaction),
**Erreurs**, **Seuils (SLA)**, **Journal k6**, **Comparaison** (run de référence : par défaut le run précédent du même
scénario ; Δ moyenne, p95, erreurs, débit ; écart de p95 par transaction, « nouvelle » / « absente »).

**Résumé** (`K6ResultsPanel.summaryHtml`, HTML 3.2 d'un `JEditorPane` : tableaux colorés, pas de mise en page CSS) :
1. bandeau de **verdict à trois états** (`Result.status`, titre `statusTitle`) : « ✔ Test réussi », « ⚠ Interrompu — résultats
   partiels » (arrêt par l'utilisateur, ou aucune itération terminée : les temps ne couvrent que le début des parcours ;
   « ⚠ Aucune itération terminée — résultats partiels » si le scénario a fini sans itération complète ; durée max atteinte
   avec des itérations terminées = réussi), « ✖ Test en échec » (k6 en échec, seuil SLA dépassé ou code de sortie 99 ;
   des erreurs HTTP sans SLA ne font pas échouer le test, comme dans NeoLoad) ; raison, horaires, scénario et charge (pic de
   VU réellement atteint, lu dans la série par seconde, s'il est inférieur au prévu). Les compteurs de l'API REST de k6
   (itérations, requêtes, taux d'erreur) sont lus une fois par seconde et ratent la dernière seconde avant la sortie de k6
   (End dans `teardown()`, itération unique par VU) : `save` et les propriétés `finishedIterations`, `playedRequests`,
   `failedRate`, `failedRequests` (qui corrigent aussi les anciens `result.json`) prennent les comptes de la sortie JSON
   complète. Sous le titre, **« Peut-on se fier à ce run ? »** (`K6RunResults.trust`, notion distincte du statut) : Oui /
   Oui, avec réserves / Pas encore (arrêté, ou aucune itération terminée) / Oui, et il signale un problème (seuil dépassé) /
   Non (k6 en échec), avec sa raison, puis ses **trois axes** Exécution, Fiabilité des mesures (pages sous 20 mesures),
   Performance (SLA) (seuils, erreurs « aucune erreur sur N requêtes ») ;
2. six indicateurs (requêtes et débit, temps moyen, p95 et son seuil SLA, erreurs « N sur M », itérations terminées et
   par VU, durée et durée max), colorés seulement quand la couleur a un sens ; puis, s'il existe un **run de référence**
   comparable (`K6RunResults.reference` : run antérieur du même scénario, même % de charge, même nombre de VU, même option
   think times, au moins une itération terminée, ni échec de k6 ni arrêt par l'utilisateur ; aussi le choix par défaut de
   l'onglet Comparaison), une case par écart (`compare` : p95, temps moyen, erreurs, débit ; en couleur seulement si
   |Δ| ≥ 30 % et ≥ 100 ms, ou ≥ 1 point d'erreurs, la règle de « Compare validation NL vs K6 » ; « n/d » si une valeur vaut
   0 d'un seul côté) ;
3. **constats** (`K6RunResults.notes`, testés par `K6RunResultsTest`), gravité Bloquant / À vérifier / Info, 3 visibles
   puis « N autre(s) constat(s) — afficher » (lien `notes:all`), chacun avec un « Que faire » et un lien vers l'onglet qui le
   montre : échec de k6, seuils dépassés (avec la **valeur mesurée**, `K6RunResults.measured` : avg / p(95) globaux,
   `http_req_failed` rate, `http_reqs`, `iterations`, percentiles d'un seuil de groupe pris dans les stats de la page ;
   aussi colonne « Valeur mesurée » de l'onglet Seuils), code 99, aucune requête, aucune itération terminée (explication
   selon la fin du run), durée max atteinte, erreurs concentrées sur une requête (≥ 50 %), page beaucoup plus lente que les
   autres (`isOutlier` : p95 ≥ 3 × la médiane des pages et ≥ 1 s), pages avec moins de `LOW_SAMPLES` (20) mesures ;
4. mini-courbe VU + p95 (+ erreurs/s) : `K6LineChart` dessiné dans une image 2× (nette sur écran mis à l'échelle), servie
   au `JEditorPane` par la propriété `imageCache` du document sous une URL `file:/k6-summary-chart-N.png` (pas d'hôte :
   `URL.hashCode` ne fait pas de résolution DNS), redessinée quand l'onglet change de largeur ;
5. **pages les plus lentes** (ce sont des p95 de `http_req_duration` par groupe k6 = page NeoLoad, pas des durées de
   transaction) : « transaction › **fichier de la page** » puis, en gris, les transactions au-dessus et le dossier de l'URL
   (coupé sur le dernier « / » : Swing coupe sinon les chemins sur « - » et « . »), Nb, moyenne, barre proportionnelle
   (orange si page hors norme), « = max (n < 20) » sous le p95 quand il y a moins de 20 mesures (le p95 au rang le plus
   proche est alors la valeur maximale), note « _1, _2 : NeoLoad numérote les pages de même nom » ; 6. erreurs principales
   (3) ; 7. populations et conditions du run (cibles en étiquettes, seuils SLA avec valeur mesurée) ; 8. commande k6
   (`commandLine`) et dossier du résultat ; 9. liens. Liens du HTML : `tab:<index>` ouvre un sous-onglet, `tx:<index>` les
   courbes d'une transaction dans Graphiques, `notes:all` / `notes:less`.
Barre du Résumé : **Copier le résumé** (HTML, tous les constats, sans liens, courbe écrite en PNG dans
`%TEMP%\neoload-k6-summary\<id>.png`, plus le texte : `HtmlSelection`, **uniquement `fragmentHtmlFlavor` + `stringFlavor`** :
avec `allHtmlFlavor` / `selectionHtmlFlavor`, Java sous Windows écrit le HTML sans l'en-tête CF_HTML et Outlook / Word /
Teams l'ignorent), **Copier en texte** (`K6RunResults.summaryText`), **Imprimer…** (`printableFor` : page refaite hors écran
à `PRINT_WIDTH` = 700 px, tous les constats, sans liens, courbe dans le cache d'images de ce panneau, imprimée par le
`Printable` texte de Swing sur une page logique de cette largeur puis réduite au papier ; `JEditorPane.print` du panneau
affiché coupait la courbe). « Pic atteint » (`loadText`) n'est pas un échec : `maxVus` est la somme des populations, qui
peuvent ne pas se chevaucher ; les itérations par VU ne se divisent par le pic que si le run a été arrêté ou coupé.
Le rapport HTML exporté (`html(r, ref)`) reprend le verdict, la confiance et ses axes, les constats, les valeurs mesurées,
la comparaison au run de référence, les mêmes formats de nombres, la charge (`loadText`) et la commande (`commandLine`). Vérifier un rendu
sans NeoLoad : `K6ResultsPanel.debugShow(dossier, résultats)` puis `printAll` du `JEditorPane` (fait avec le Java de
NeoLoad, `jre\bin\java.exe`, pour ses polices).

**États des seuils** (`ThresholdStat`, onglet Seuils (SLA), Résumé, fenêtre d'exécution) : **une ligne par seuil**
(`'http_req_duration': ['p(95)<500', 'avg<200']` = deux lignes ; `K6ScenarioRunner.thresholdsOf` lit aussi les
sous-métriques `http_req_duration{group:::01 - Home}`, et une clé écrite deux fois garde son dernier tableau comme k6).
k6 2.4 ne donne l'état d'un seuil précis qu'**à la fin**, dans `--summary-export` (`metrics[m].thresholds`,
`"avg<200": true` = dépassé, sous-métriques comprises ; le « new machine-readable summary » n'en a pas, d'où
`K6_NEW_MACHINE_READABLE_SUMMARY` retiré de l'environnement) ; l'API REST (`/v1/metrics`) ne donne que `tainted` **par
métrique** (une sous-métrique a le sien) : vrai dès qu'un seuil de la métrique est dépassé. `K6ScenarioRunner.thresholdState`
prend donc, dans l'ordre : le résultat du seuil dans `k6-summary.json` (lu avant `K6RunResults.save`) ; `tainted` de la
métrique exacte s'il tranche (faux = tous ses seuils respectés, vrai = l'état du seuil s'il est seul) ; pendant le run, la
condition évaluée sur les dernières valeurs REST de la métrique (`evaluate` : `p(95)`, `avg`, `rate`, `count`…) ;
`tainted` de la métrique ; enfin, si la métrique est absente de l'API, celui de la métrique de base. Les `result.json`
enregistrés avant cette correction ont une ligne par métrique (conditions séparées par des virgules) avec l'état de la
métrique de base : ils se relisent tels quels. Test : `K6ScenarioRunnerTest` (vrai k6, serveur local : deux seuils sur
`http_req_duration` dont un dépassé, deux sous-métriques de transaction, `http_req_failed`).

#### Canal de debug (sans piloter l'écran)

Le plugin lit toutes les 2 s le fichier `~/.neotys/neoload-k6-cmd.request` (une commande par ligne, le
fichier est supprimé après exécution) :

```
tab | tab-kafka | tab-sql             # sélectionne l'onglet K6, K6 Kafka ou K6 SQL
tab-userpaths                         # revient sur User Paths
select Parcours|Actions|Tx|/api/x     # sélectionne un nœud de l'arbre NeoLoad (libellés séparés par |)
k6select Configuration Kafka|TLS      # sélectionne un nœud de l'arbre du panneau K6 affiché
k6validate                            # ouvre « Check User Path K6 » dans le panneau K6 affiché
cuprun | cuprow 15 | cuptab Réponse   # lance la vérification, sélectionne la 15e requête jouée, choisit un onglet (Détails, Requête, Réponse, Rendu HTML, Variables, Code k6…)
cupstop | cupstate | cupwait          # arrête la vérification ; écrit son état dans le journal ; écrit « cupwait done » à la fin du run
cuprefresh 250                        # période de rafraîchissement de la fenêtre (ms, pour la session)
cupclose | rtclose                    # ferme la fenêtre Check User Path K6 / la fenêtre d'exécution terminée
aicorr CDT01 - Navigation_IA ; aimodel opus ; airun   # ouvre « Corrélation k6 avec Claude », règle le modèle, lance ; aistop arrête
k6check                               # ouvre « Vérifier la conversion » dans le panneau K6 affiché
cupproxy none | nl:<nom> | k6:<nom>   # proxy des options du Check User Path K6 (enregistré) ; k6proxies ouvre « Proxys k6 »
k6proxyadd name=local;host=127.0.0.1;port=3128;login=u;password=p;exclusions=*.x.fr;tls=true   # crée/remplace un proxy k6
k6menu                                # ouvre le menu « Actions K6 ▾ » (NeoLoad doit être au premier plan, sinon le menu se referme)
tab-sap                               # onglet K6 SAP (aperçu de l'écran enregistré sous l'arbre)
tab-playwright ; pwmode api|browser   # onglet Playwright, mode du script
tab-gherkin                           # onglet Gherkin (fichier .feature du parcours web sélectionné)
pwvalidate ; pwrun ; pwrow 2 ; pwtab Capture ; pwclose   # « Check User Path Playwright » : ouvre, lance, étape, onglet, ferme
cmpopen ; cmpset rounds=2 alt=true connect=false ; cmprun   # « Compare validation NL vs K6 » : ouvre, règle, lance
cmptab Graphique | cmprow 1 | cmpclose                      # onglet, ligne du tableau, fermeture
dumpwin [filtre]                      # arbre Swing de toutes les fenêtres (+ modèles de tables/arbres) → ~/.neotys/neoload-k6-dump.txt
nlclick <texte ou infobulle>          # clique un bouton NeoLoad (ex. nlclick Check a User Path ; nlclick =Open = texte exact)
nlrow checkTable 4                    # sélectionne une ligne d'une table NeoLoad et écrit ses objets (réflexion) dans le journal
nlwatch Check                         # journalise (avec la pile) la fermeture d'une fenêtre NeoLoad
view-design | view-runtime            # clique Design / Runtime dans la navigation principale
tab-runtime                           # sélectionne l'onglet K6 de la vue Runtime
rtscenario Scenario_Charge            # sélectionne un scénario dans la liste NeoLoad de la vue Runtime
rtpop Pop_Clients                     # sélectionne une population dans la table NeoLoad de la vue Runtime
rtselect Pop_Clients|Charge constante # sélectionne un nœud de l'arbre de l'onglet K6 Runtime
rtset load=10 max=60s think=true      # options du lancement local (en mémoire seulement, non enregistrées)
rtrun | rtrun-confirm                 # « Lancer » sans / avec la confirmation (rtrun : canal de debug uniquement)
rtstop | rttab Transactions           # arrête le run, choisit un onglet de la fenêtre d'exécution
view-results ; tab-results            # vue Results puis son onglet K6
rsselect 0 | rsref 1 | rstab Valeurs  # choisit un résultat, le run de référence, un onglet
rsscope "01_Page login › /login"      # périmètre de l'onglet Graphiques (une transaction)
capture                               # écrit ~/.neotys/neoload-k6-capture.png (fenêtre + boîtes de dialogue et menus ouverts)
```

Exemple de vérification complète :
```bash
echo "select Parcours_Commande_Pizza|Actions|03 - Commande|/api/pizza" > ~/.neotys/neoload-k6-cmd.request; sleep 3
echo "tab" > ~/.neotys/neoload-k6-cmd.request; sleep 6
echo "capture" > ~/.neotys/neoload-k6-cmd.request; sleep 3; open ~/.neotys/neoload-k6-capture.png
```

### Depuis le CLI

```bash
# Exporter un seul parcours
java -jar neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar \
  --project /chemin/projet/neoload \
  --output ./k6-export \
  --user-path "TR01_BP001_GDD_PFO_MES_FINAL"

# Exporter tous les parcours
java -jar neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar \
  --project /chemin/projet/neoload \
  --output ./k6-export

# Options
  --verbose           Afficher les warnings détaillés
  --scenario NAME     Utiliser un scénario spécifique pour les options K6
  --base-url URL      Forcer une base URL
  --no-helpers        Ne pas générer le module helpers.js
  --no-readme         Ne pas générer le README
  --proxy URL         Proxy écrit dans config/proxy.env (http://hote:port), lu par run.sh / run.ps1
  --proxy-user U      Utilisateur du proxy (mot de passe jamais écrit : PROXY_PASSWORD au lancement)
  --no-proxy LISTE    Hôtes joints sans proxy (*.grdf.net,10.0.0.0/8) ; --insecure-tls : K6_INSECURE_SKIP_TLS_VERIFY=true
```

### Formats NeoLoad supportés

| Format | Détection | Fichiers lus |
|---|---|---|
| **Natif GUI** (.nlp + config.zip) | `config.zip` présent, ou chemin `project.config.path` du `.nlp` | `repository.xml` + `scenario.xml` dans le ZIP |
| **Natif, dossier** (anciennes versions) | `config/repository.xml` ou `repository.xml` à la racine | `repository.xml` + `scenario.xml` du dossier |
| **Collaboration** (team server / git, `team.server.enabled=true`) | dossier `team/` sans `config.zip` | tous les fragments XML de `team/` (`vus/<parcours>.xml` et ses sous-dossiers, `populations/`, `servers/`, `variables/`) fusionnés en un seul document ; un fragment peut contenir plusieurs éléments racine (une `http-page` suivie de ses `http-action`), lus par `parseFragment` ; scénarios dans `team/scenarios/*.xml` |
| **YAML as-code** | Fichiers `.yaml`/`.yml` | Tous les YAML du répertoire |

L'ordre de détection est dans `NeoLoadXmlParser.candidateStorages` : `team/` d'abord si le `.nlp` contient
`team.server.enabled=true` (NeoLoad réécrit alors un `config.zip` partiel, simple cache, en ouvrant le projet),
puis le chemin déclaré, `config.zip`, `config/`, `repository.xml`, et `team/` en dernier recours ; un candidat
illisible ou sans `virtual-user` est ignoré avec un avertissement et le suivant est essayé. Au format collaboration, les noms de fichiers
encodent les caractères spéciaux (`@` = majuscule suivante, `#E9` = « é ») mais seuls les contenus XML sont lus.
Les dossiers `%resources%`, `project-settings`, `monitoring-agents`, `zones`, `js-libraries` sont ignorés.

### Ce qui est converti

| NeoLoad | K6 |
|---|---|
| User Path `init` | `function nlInit()` appelée par `default function()` au **premier tour de chaque VU** (comme NeoLoad : même cookie jar et mêmes variables que les Actions ; `setup()` k6 tournerait une seule fois dans un cookie jar séparé et perdrait la session) |
| User Path `actions` | `default function()` (`ctx` part des variables de l'Init) |
| User Path `actions` : pacing (`pacingMode` `MODE_PACING_SIMPLE` / plage, en secondes) | `nlPacing(__nlIterationStart, min[, max])` en fin d'itération : l'itération dure au moins le pacing (comme NeoLoad ; non joué par le Check User Path K6, qui neutralise `sleep`) |
| Session entre itérations | `noCookiesReset: true` (options du script ou du scénario) : k6 vide le cookie jar après chaque itération par défaut, NeoLoad garde la session du VU (login de l'Init compris) |
| Parcours « reset de session » (`UserSession.RESET_ON`, `user-session: reset_on` en YAML) | un cookie jar neuf par itération : `let __nlJar = null;` puis `__nlJar = new http.CookieJar();` en tête de `default`, passé à chaque requête (`jar: __nlJar`), à `nlCookie` et aux WebSocket (`GeneratorContext.cookieJar`). L'Init, jouée au 1er tour, partage le jar des Actions de ce tour (ses cookies ne valent que pour lui) ; l'End joué par le VU prend le jar de son dernier tour, celui de `teardown()` le jar par défaut (`jar: null`). k6 ne sait pas vider le jar du VU : `http.cookieJar().clear()` sans URL ne fait rien (k6 2.4) et `clear(url)` oublie les cookies de domaine et ceux d'un autre chemin ; `noCookiesReset` est global au test |
| User Path `end` | `function nlEnd(ctx)` jouée **par le VU après sa dernière itération** (même session, mêmes variables) quand k6 la connaît (`per-vu-iterations`, ou `shared-iterations` à 1 VU : `k6 run --iterations N`, Check User Path K6) ; sinon (test à la durée) une fois dans `teardown()` (`if (!nlEndPerVu()) nlEnd({})`), sans la session des VU. Les traces de validation de l'End gardent l'itération -1 |
| Transaction / Container | `group('name', () => { ... })` |
| HTTP Request | `http.get()` / `http.post()` / `http.request()` |
| Headers | `COMMON_HEADERS` + `Object.assign()` |
| Extracteur JSONPath | `response.json('path')` |
| Extracteur Regexp | `match()` sur le corps + les en-têtes de réponse (ou sur une variable si « extraire depuis une variable »), gabarit `$1$-$2$`, décodeurs HTML (entités nommées **et numériques** `&#x2b;` / `&#61;`, `&amp;` en dernier) / URL / JavaScript (`jsDecoder`, fonction `decode()` intégrée) |
| Requête de redirection (`actionType="2"`) | URL prise dans l'en-tête `Location` de la réponse précédente (`nlRedirectUrl(__nlLast, <URL enregistrée>)`) : les `code`/`state` OAuth ne sont pas rejoués figés. Si `refererUid` désigne une requête qui n'est pas celle juste avant (le navigateur en a intercalé d'autres à l'enregistrement), sa réponse est gardée dans `__nlRef['<uid>']` et c'est elle qui est suivie |
| Paramètres de requête | `parameter` = paramètres d'URL (GET, OPTIONS…) ou corps de formulaire (POST/PUT/PATCH) ; `urlPostParameter` = paramètres d'URL d'une requête avec corps (ex. `?sentry_key=`, URL S3 présignées) |
| Requête de formulaire (`postType="1"`) | Corps construit depuis les `<parameter>` (`Request.formParams`), noms et valeurs encodés en URL comme NeoLoad (`encodeName` / `encodeValue`) : littéraux à la génération, variables par `encodeURIComponent` à l'exécution. Le `<binaryPostContentBase64>` voisin n'est que le formulaire brut **enregistré** : il n'est pas rejoué (sinon `SAMLRequest`, `LoginHint`… gardent les valeurs de l'enregistrement) |
| En-têtes `Cookie`, `Host`, `Content-Length` enregistrés | Non rejoués (sauf s'ils contiennent une variable) : le cookie jar k6 gère la session comme NeoLoad, `Host`/`Content-Length` sont recalculés depuis l'URL et le corps (indispensable quand une redirection change d'hôte). Un en-tête `Cookie` gardé pour ses variables passe par `nlCookie(url, enregistrés, injectés)` : ses cookies dont la valeur est restée celle de l'enregistrement ne sont pas renvoyés si le cookie jar les a déjà pour cette URL (**le jar l'emporte**), sinon k6 envoie les deux et le serveur lit d'abord la valeur périmée (cookie d'état OpenID `mod_auth_openidc_state_${state}=<valeur enregistrée>`) ; un cookie dont la **valeur** est une variable est une injection voulue, toujours envoyée. L'URL est évaluée une seule fois (`__nlUrl`) |
| Extracteur XPath | TODO commenté + `k6/html` |
| Assertion contains | `check(res, { 'name': r => r.body.includes('x') })` |
| Assertion status | `check(res, { 'name': r => r.status === 200 })` |
| Delay / Think time | `sleep(seconds)` |
| Variable constante | `const VAR = __ENV.VAR \|\| 'default'` |
| Variable date (`variable-date`, `variable-currentdate`) | fonction JS construite depuis le motif `SimpleDateFormat` (`yyyy-MM-dd'T'HH:mm:ss.SSS'Z'`, littéraux entre quotes, millisecondes, AM/PM, fuseau) avec l'incrément (secondes → années via `setDate`/`setMonth`…) |
| Variable compteur | Closure avec incrément |
| Variable mot de passe (`variable-password`) | Valeur chiffrée dans NeoLoad, **jamais lue ni exportée** : `const password_x = __ENV.X;` + arrêt au chargement avec `NL_SECRET_MISSING:X` si elle manque (au lieu d'envoyer le nom de la variable). WARNING dans `error.log`. Les outils K6 de NeoLoad demandent la valeur (`SecretPrompt`, champ masqué) et la gardent en mémoire pour la session (`SessionSecrets`), passée à k6 par l'**environnement du processus** (ni ligne de commande, ni journal, ni préférences) |
| Variable random | `Math.random()` |
| Variable JavaScript | Inline converti (`context.variableManager` → `ctx.`) |
| Variable date courante | Fonction JS avec `Date` |
| Loop | `for (let i = 0; i < count; i++)` |
| While | `while (condition)` + compteur de sécurité |
| If/Then/Else | `if/else` |
| Switch | `switch/case` |
| GoToNext (`gotonext-action`) | `throw NL_GOTO_NEXT;` attrapé par `default` (un `return` ne sortait que du `group()` de la transaction) : la suite de l'itération n'est pas jouée, le pacing et l'End (dernière itération) le sont. Dans l'Init : la suite de l'Init est sautée, les Actions sont jouées ; dans l'End : la suite de l'End est sautée |
| Stop Virtual User (`stopvu-action`) | `__nlVuStopped = true; throw NL_STOP_VU;` : l'End est joué une fois (même dans l'Init, sans Actions), puis `default` ne joue plus rien (`nlVuIdle()` : itérations vides, une par seconde dans un test à la durée, k6 ne sait pas arrêter un seul VU). `startNewVu="true"` : `NL_NEW_VU`, l'End puis l'Init sont rejoués à l'itération suivante (nouveau VU, mais avec les cookies du VU k6) |
| Fork (parallèle) | Séquentiel (K6 n'a pas de threads) |
| Try…Catch (`try-action`) | `try { … } catch (e) { console.error(…); <étapes du catch> }` : le catch est joué quand une étape lève une exception (action SAP, Kafka, SQL, JS : le script JS et `sqlExec` / `sqlQuery` relancent leur erreur quand ils sont dans un Try, `GeneratorContext.tryDepth`) ; un statut HTTP en erreur ne lève pas d'exception en k6 ; GoToNext / Stop VU traversent le catch (`if (nlFlow(e)) throw e;`) |
| Actions SAP GUI (`SapConnect`, `SapSetText`, `SapPress`, `SapClick`…) | `sap = sapgui.connect(SAP_CONNECTION)` puis `sap.setText/press/click/focus/select/doubleClick/read/close(id, …)` (`k6/x/sapgui`, extension `xk6-sapgui/`) ; valeurs chiffrées → `SAP_PASSWORD` / `SAP_<CHAMP>` |
| Kafka (KafkaSendAction) | Code exécutable `xk6-kafka` v2.1.0 : `Producer` + `produce()` (import `k6/x/kafka`), `sasl`/`tls` depuis `security.protocol`/`sasl.mechanism`/`sasl.jaas.config`, `SchemaRegistry` + `SCHEMA_TYPE_AVRO` si `value.serializer` est Avro, `headers`, `acks`, `compression.type` |
| SQL Connection (action avancée) | `const db_<conn> = sql.open(driver_<id>, DB_<CONN>_DSN)` au scope module (`k6/x/sql` + `k6/x/sql/driver/<id>`), DSN dérivée de l'URL JDBC, identifiants via `__ENV.DB_<CONN>_USER/_PASSWORD` |
| SQL (UPDATE / QUERY) | `sqlExec(db, name, statement)` / `const rowsN = sqlQuery(...)` (wrappers chronométrés → métriques `sql_duration`, `sql_errors` ; une erreur est journalisée et avalée, sauf dans un Try…Catch NeoLoad : `sqlExec(…, true)` la relance) ; `variableName` → `sqlVariables(ctx, name, rows)` qui expose `${name}`, `${name_col}`, `${name_col_N}`, `${name_col_count}` comme NeoLoad |
| SQL Disconnection | `db_<conn>.close()` dans `teardown()` |
| WebSocket channel (`websocket-channel-action`) | `nlWsOpen(uid, nom, nlWsUrl(BASE_URL + chemin), { jar: http.cookieJar(), headers })` (`jar: __nlJar || http.cookieJar()` pour un parcours « reset de session ») (`k6/websockets`) : en-têtes de la poignée de main enregistrés sauf `Cookie`/`Host`/`Connection`/`Upgrade`/`Sec-WebSocket-*` (cookies de la session HTTP via le cookie jar) |
| WebSocket message (`websocket-action`) | `nlWsSend(uidCanal, corps)` (texte, variables résolues) ; messages mis en file jusqu'à l'ouverture du canal ; `nlWsCloseAll()` en fin d'itération et de `teardown()` ; un canal de l'Init est rouvert à l'itération suivante |
| Custom Action | Commenté avec warning |
| Server | `const BASE_URL_* = __ENV.BASE_URL_* \|\| 'https://...'` |
| Variable fichier CSV | `SharedArray` + `get_<var>()` (ligne courante), CSV copié dans `data/` |
| Variable liste (valeurs inline) | `SharedArray` avec les lignes embarquées (valeurs Java sérialisées décodées) + `get_<var>()` |
| Ligne courante d'une variable fichier/liste | ordre aléatoire → ligne aléatoire ; politique « par VU » (`policy="4"`, fichiers d'utilisateurs) → une ligne par VU ; sinon (`policy="5"`, chaque itération : fichiers de données) ligne suivante à chaque itération du test (`exec.scenario.iterationInTest`, partagé entre VU comme NeoLoad), utilisable aussi dans l'Init et `teardown()` ; colonnes placées selon leur attribut `number`. **« Commencer à la ligne N »** (`offset`) : les N−1 premières lignes de données sont sautées (`data[(i + N-1) % data.length]`) — les testeurs avancent ce réglage quand les premières lignes sont consommées |
| Élément désactivé (`enabled="false"`) | Ignoré (NeoLoad ne l'exécute pas) ; un avertissement donne le nombre d'éléments ignorés |
| Population (Runtime) | un scénario k6 `<population>: { exec: '<population>', … }` + `export function <population>(data)` appelant le(s) parcours. Plusieurs parcours : **un parcours par VU pour tout le test** comme NeoLoad (`nlPathOfVu(mix, exec.vu.idInTest)` : le VU n prend le parcours le plus en retard sur son pourcentage, donc le mix est respecté à chaque palier), pas un tirage à chaque itération |
| Charge constante + durée « par temps » | `executor: 'constant-vus'`, `vus`, `duration` |
| Charge constante + durée « par itération » | `executor: 'per-vu-iterations'`, `vus`, `iterations` |
| Durée « sans limite » | `duration: __ENV.DURATION \|\| '1h'` + avertissement |
| Ramp-up | `executor: 'ramping-vus'`, `startVUs`, `stages` (montée calculée depuis +N VU toutes les X, puis palier jusqu'à la fin de la durée) |
| Pics | `ramping-vus` avec un cycle de `stages` min/max répété sur la durée |
| Charge personnalisée | `ramping-vus` avec une stage par point, puis une stage qui garde la dernière charge jusqu'à la fin (durée « par temps » ou `totalLength` de la politique) |
| Délai de démarrage / d'arrêt | `startTime` / `gracefulStop` |
| SLA Profile | `options.thresholds` |

### Optimisations appliquées

0. **Robustesse à l'exécution** — les extracteurs tolèrent une réponse vide ou non JSON (`(res.body || '')`, `try { res.json() }`) : comme dans NeoLoad, une requête en échec donne la valeur par défaut au lieu d'interrompre l'itération ; les nombres générés (`sleep(1.5)`) ne dépendent pas de la locale de la machine
1. **BASE_URL constants** — Les URLs de serveurs sont extraites en constantes avec override `__ENV`
2. **COMMON_HEADERS** — Les headers répétés dans >50% des requêtes sont extraits dans un objet partagé
3. **Filtrage des variables** — Seules les variables réellement référencées par le parcours sont incluses
4. **Conversion JS NeoLoad** — `context.variableManager.getValue/setValue` → `ctx.varName`
5. **Fichiers JS externes** — Les scripts JS (`scripts/jsAction_*.js`) sont lus et convertis

### Sortie générée

```
k6-export/
├── scripts/
│   └── tr01-bp001-gdd-pfo-mes-final.js   # Script K6 principal
├── lib/
│   └── helpers.js                          # Fonctions utilitaires
├── data/                                   # Fichiers CSV référencés
├── config/proxy.env                        # Proxy (PROXY_URL, PROXY_USER, NO_PROXY, TLS), jamais le mot de passe
├── run.sh / run.ps1                        # Lanceurs : chargent config/proxy.env puis k6 run
├── README.md                               # Instructions d'exécution
├── error.log                               # Toutes les erreurs / avertissements / infos de la conversion (ERROR, WARNING, INFO), groupés par élément NeoLoad
└── conversion-report.json                  # Rapport de conversion (JSON)
```

`error.log` (`ReportGenerator.generateErrorLog`, écrit avec `conversion-report.json` quand `generateReport` est vrai : export
GUI, onglet K6, CLI ; pas pour les exports de vérification) : en-tête (projet, sortie, date, bilan), puis sections
« ERREURS — non converti », « AVERTISSEMENTS — à revoir », « INFORMATIONS », chaque section groupée par `source`
(`[UserPath[x] > …]`, `[Projet]` pour les remarques globales), puis « PARCOURS NON EXPORTÉS ». Le journal d'export GUI
et la CLI renvoient vers ce fichier (`[ERREUR] N erreur(s) de conversion — …error.log`).

### Exécuter un script K6 généré

Les scripts générés ciblent **k6 v2.3**.

```bash
# Run basique
k6 run k6-export/scripts/tr01-bp001-gdd-pfo-mes-final.js

# Avec variables d'environnement
k6 run \
  --env BASE_URL_H2_PORTAILFOURNISSEUR_GRDF_NET=https://h2-portailfournisseur.grdf.net \
  k6-export/scripts/tr01-bp001-gdd-pfo-mes-final.js

# Avec debug HTTP
k6 run --http-debug=full k6-export/scripts/tr01-bp001-gdd-pfo-mes-final.js
```

### Scripts avec Kafka (xk6-kafka v2.1.0)

Les actions `KafkaSendAction` sont converties en code exécutable (`Producer` déclaré au scope module,
`produce()` dans le parcours, `close()` dans `teardown()`). Ces scripts nécessitent un binaire k6
buildé avec l'extension :

```bash
# Installer xk6 (nécessite Go)
go install go.k6.io/xk6/cmd/xk6@latest

# Builder k6 avec xk6-kafka v2.1.0 (CGO requis par confluent-kafka-go)
CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0

# Exécuter avec le binaire buildé (./k6)
./k6 run --env KAFKA_BROKERS=broker1:9092,broker2:9092 k6-export/scripts/mon-parcours.js
```

Les brokers sont surchargeables via `__ENV.KAFKA_BROKERS` (liste séparée par des virgules).
Sécurité : `KAFKA_SASL_USERNAME` (préremplie depuis `sasl.jaas.config`), `KAFKA_SASL_PASSWORD` (**jamais copié**
dans le script), `KAFKA_CA_PEM` (CA au format PEM, à exporter du truststore JKS NeoLoad avec
`keytool -exportcert -rfc`), `KAFKA_TLS_INSECURE=true` pour ignorer la vérification TLS, `SCHEMA_REGISTRY_URL`.
Les messages Avro sont sérialisés avec le schéma `<topic>-value` (ou `value.schema`) récupéré dans le registry.
Si l'action définit `basic.auth.user.info` (`user:password` du registry Confluent), l'utilisateur est repris dans
`SCHEMA_REGISTRY_USERNAME` et le mot de passe attendu dans `SCHEMA_REGISTRY_PASSWORD` (jamais copié).

### Scripts avec SQL (xk6-sql)

Les actions avancées `SQL Connection` / `SQL` / `SQL Disconnection` deviennent du code xk6-sql :

```bash
# k6 ≥ 1.x : le "binary provisioning" télécharge xk6-sql et le driver tout seul (k6 run suffit)
k6 run --env DB_MAC_PASSWORD=secret k6-export/scripts/mon-parcours.js

# Sinon, builder un k6 avec l'extension et le driver (postgres, mysql, sqlserver, azuresql, clickhouse, sqlite3)
xk6 build --with github.com/grafana/xk6-sql@latest --with github.com/grafana/xk6-sql-driver-postgres@latest
./k6 run --env DB_MAC_PASSWORD=secret k6-export/scripts/mon-parcours.js
```

Par connexion NeoLoad `<conn>` : `DB_<CONN>_USER`, `DB_<CONN>_PASSWORD` (jamais copié depuis NeoLoad, même en
clair), `DB_<CONN>_DSN` (dérivée de l'URL JDBC, ex. `jdbc:postgresql://h:5432/db?sslmode=require` →
`postgres://user:pwd@h:5432/db?sslmode=require`). Oracle/DB2 n'ont pas de driver xk6-sql officiel : le script
contient un `TODO` et attend `DB_<CONN>_DSN`.

---

## Plugin 2 : Analyse des résultats avec IA

**Outils → « Analyser les résultats avec Claude... »** (et le bouton **Analyse IA** de l'onglet K6 de Results) :
le seul moteur proposé est **Claude Code** (abonnement de l'utilisateur, aucune clé d'API). Claude Code est cherché
par `ClaudeCodeLocator.find(null)` (`CLAUDE_CODE_PATH`, PATH, emplacements standard ; pas le chemin saisi dans la
fenêtre de corrélation) et lancé en `claude --print --output-format text`, le prompt sur l'entrée standard.

1. Générer les rapports HTML du résultat dans NeoLoad ;
2. **Outils → « Analyser les résultats avec Claude... »**, choisir le résultat, **Lancer l'analyse** ;
3. une page s'ouvre sur `http://127.0.0.1:8686` (8687… si le port est pris) : rapport HTML local, puis question libre
   et bouton **Analyser** (la page charge `marked` depuis `cdn.jsdelivr.net`).

Le code contient encore des chemins Ollama (`http://127.0.0.1:11434`), Claude API (`x-api-key`) et Gemini
(`ClaudeAnalyzer`, `NeoLoadGuiInjector.launchAnalyzerOllama/Gemini`), mais l'interface ne les appelle plus.

### Format des résultats NeoLoad

Le plugin lit les rapports HTML dans `results/result_<uuid>/summary/index_files/` :
- `summary.html` — métriques globales (requêtes, erreurs, throughput, temps de réponse)
- `transactions.html` — stats par transaction (Min, Avg, Max, P50, P95, P99, StdDev)
- `pages.html` — temps de chargement des pages
- `settings.html` — contexte d'exécution

**Important** : Seuls les résultats avec des rapports HTML générés sont listés.

---

## Développement

### Structure du code source

```
neoload-k6-core/src/main/kotlin/com/neotys/k6/
├── model/          # Data classes (UserPath, Request, Extractor, Variable, etc.)
├── parser/         # Parsing YAML NeoLoad
│   └── xml/        # Parsing XML natif (repository.xml)
├── transform/      # Résolution serveurs, variables, corrélations
├── generator/      # Génération code K6 (RequestGenerator, ExtractorGenerator, SourceMap, SapGenerator, etc.)
├── converter/      # Pipeline de conversion + rapport ; LiveConverter (conversion en mémoire + source map)
├── playwright/     # PlaywrightGenerator (modes API / navigateur), PlaywrightRunner (export, rejeu, couverture), RecordingAnalyzer (lecture de l'enregistrement)
├── gherkin/        # GherkinGenerator : fichier .feature (fr) d'un parcours web
└── output/         # Écriture fichiers (scripts, helpers, README, data/)

neoload-k6-gui/src/main/java/com/neotys/k6/gui/
├── NeoLoadK6Agent.java         # Java Agent (premain)
├── NeoLoadGuiInjector.java     # Injection Swing (menus, dialogs, tree popup)
├── K6DesignTabInjector.java    # Onglets K6 / K6 Kafka / K6 SQL / K6 SAP / Playwright / Gherkin dans le JTabbedPane Design + sync sélection + canal de debug
├── K6RuntimeTabInjector.java   # Onglet K6 dans le JTabbedPane Runtime + sync liste scénarios / table populations
├── K6ScenarioPanel.java        # Panneau Runtime : combo scénario, arbre populations/politiques, fichier de scénario k6, « Lancer »
├── K6LiveRunDialog.java        # Exécution k6 locale en direct : indicateurs, courbe, populations, transactions, erreurs, seuils
├── K6LineChart.java            # Courbe Swing (VU, req/s, p95, moyenne, erreurs/s) partagée par l'exécution et les résultats
├── K6ResultsTabInjector.java   # Onglet K6 dans la vue Results
├── K6ResultsPanel.java         # Résultats k6 : Résumé, Valeurs, Graphiques, Erreurs, Seuils, Journal, Comparaison
├── K6LivePanel.java            # Panneau : combo parcours, arbre NeoLoad, code K6, avertissements
├── K6CheckUserPathDialog.java  # « Check User Path K6 » : arbre, requêtes jouées, requête/réponse/variables/code
├── K6CheckOptionsDialog.java   # Options : binaire, --env, itérations, think times, ressources statiques ignorées
├── K6ClaudeCorrelationDialog.java # « Créer le script k6 avec Claude » : réglages, progression, rapport de corrélation
├── K6ConversionCheckDialog.java # « Vérifier la conversion » : variable NeoLoad / variable k6 / état
├── K6CompareDialog.java        # « Compare validation NL vs K6 » : tours, appariement, écarts, graphique, statuts
├── NeoLoadCheckDriver.java     # pilote le Check User Path de NeoLoad et lit ses CheckEntry
├── SwingProbe.java             # inspection des fenêtres NeoLoad (dumpwin, nlclick, nlrow, nlwatch)
├── PlaywrightCheckDialog.java  # « Check User Path Playwright » : étapes, captures, réseau, couverture, trace
└── JsCodeView.java             # Vue code JS (coloration, numéros de ligne, surlignage de plage)

neoload-results-analyzer/src/main/java/com/neotys/k6/analyzer/
├── ResultsData.java            # Modèle de données résultats
├── NeoLoadResultsParser.java   # Parser HTML Jsoup
├── ClaudeAnalyzer.java         # Appel de Claude Code (chemins Ollama / Claude API / Gemini inutilisés)
├── LocalWebServer.java         # Serveur HTTP JDK
└── AnalyzerLauncher.java       # Orchestrateur
```

### Tests

```bash
# Lancer tous les tests
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  ./gradlew -Dorg.gradle.java.home=/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home \
  :neoload-k6-core:test

# 109 tests couvrent : Check User Path K6 en temps réel (CheckTimelineTest : lecture de la console, chronologie, non-joués, différence ; CheckUserPathLiveTest : instrumentation, export propre, événements reçus pendant un vrai run k6, Arrêter), proxy (config/proxy.env, lanceurs, lecture des proxys NeoLoad, vrai k6 via un mini proxy authentifié), conditions (littéral / nom de variable nu), parsers (YAML, XML natif, format collaboration team/, actions avancées SQL/Kafka/SAP, Try…Catch, scenario.xml, motifs de date),
# Gherkin (feature française : Contexte, Plan du scénario, formulaires, redirections, télémétrie, Exemples, source map),
# connexion SSO SAML (formulaire postType 1 rejoué depuis ses paramètres, entités HTML numériques, en-tête Cookie variabilisé, redirection par refererUid ; vrai k6 + serveur local),
# GoToNext / Stop VU / nouveau VU et catch des Try après une erreur JS ou SQL (FlowJumpTest : vrai k6 + serveur local, xk6-sql remplacé par un faux module, chronologie du Check User Path K6 ; en Playwright : PlaywrightFlowJumpTest, vrai Playwright),
# session du VU (NeoLoadParityTest : cookies gardés d'une itération à l'autre, ou cookie jar neuf à chaque itération pour un parcours « reset de session » ; vrai k6 + serveur local),
# générateurs (HTTP, Kafka SASL/Avro, SQL, SAP GUI, scénarios Runtime), audit des variables, optimiseur, pipeline, LiveConverter/source map/protocoles,
# comparaison NeoLoad ↔ k6 (appariement par uid, médianes, connexion/TLS), Playwright (génération + rejeu réel), WebSocket (serveur WS local + vrai k6)
# SapGeneratorTest rejoue un script SAP en simulation et fait un Check User Path K6 SAP si K6_SAPGUI=<k6 construit avec xk6-sapgui>
# (ex. ~/.neotys/k6-sapgui) ; tests Go : cd xk6-sapgui && go test ./...
```

### Ajouter un nouveau type d'extracteur

1. Ajouter le type dans `model/Extractor.kt` → `ExtractionStrategy`
2. Implémenter dans `generator/ExtractorGenerator.kt`
3. Parser depuis XML dans `parser/xml/NeoLoadXmlParser.kt`

### Ajouter un nouveau protocole (WebSocket, gRPC, etc.)

1. Implémenter l'interface `generator/ProtocolGenerator.kt`
2. Enregistrer via `META-INF/services/com.neotys.k6.generator.ProtocolGenerator`

---

## Contexte de développement (à lire avant de modifier le projet)

### Environnement et cycle de vérification

- Poste de dev : **NeoLoad 2026.2** dans `/Applications/NeoLoad 2026.2/` (la ligne `-javaagent` est déjà dans
  `bin/NeoLoadGUI.vmoptions`), JDK 21 (`/Library/Java/JavaVirtualMachines/jdk-21.jdk`, un JDK 25 est aussi installé),
  k6 2.3 (`/opt/homebrew/bin/k6`, le provisioning automatique télécharge xk6-sql mais pas xk6-kafka), PostgreSQL 18 local
  (Postgres.app, `psql -h localhost`, utilisateur courant superuser : tester le SQL dans une base temporaire
  `createdb` / `dropdb`), Ollama (`qwen2.5:14b`, plus utilisé par l'interface), Node 26 / npm dans `/usr/local/bin`
  (runtime Playwright `~/.neotys/playwright-runtime` déjà installé, `@playwright/test` 1.65 + Chromium), Go
  (`brew install go`) et xk6 (`~/go/bin/xk6`), `~/.neotys/k6-sapgui` (k6 macOS + xk6-sapgui, simulation, utilisé par le
  Check User Path K6 et par `SapGeneratorTest` avec `K6_SAPGUI=$HOME/.neotys/k6-sapgui`).
- Les informations propres à ce poste viennent de la mémoire locale de Claude Code (`~/.claude/projects/…/memory/`) :
  les reporter ici quand elles servent sur un autre poste. Copies dans le dépôt : `.claude/memory/` (mémoire du projet) et
  `.claude/transcripts/` (transcripts des sessions sur ce projet, `.jsonl.gz`, sous-agents et workflows compris,
  instantané du 15/11/2026). Claude Code ne les charge pas tout seul : sur un autre poste, copier `.claude/memory/*` dans
  le dossier `memory` que Claude Code crée pour le dépôt sous `~/.claude/projects/`. Les transcripts sont **expurgés**
  (mot de passe et identifiant SAP de RAPSODIE, JWT, jetons Bearer, cookies, valeurs `password=` / `token=` /
  `secret=`… remplacés par des marqueurs) mais contiennent encore des données des projets clients (hôtes GRDF, contenus
  SMK, noms) : le dépôt doit rester privé. Avant d'en ajouter d'autres, refaire l'expurgation et la vérification.
- `.claude/settings.json` (committé, partagé par tous les postes) : permissions de Claude Code pour les commandes sans
  risque (`./gradlew`, `./gradlew.bat`, `go test` / `go vet`, `k6 version` / `k6 inspect`, la CLI, `git` en lecture) et
  refus de lire `Users_SAP.csv`. Volontairement absents : `k6 run` (vraies actions en préprod sur SMK), `git commit` /
  `push`. Réglages personnels dans `.claude/settings.local.json` (ignoré par git).
- Gradle : ne jamais lancer deux builds en parallèle (verrou) ; `--offline` échoue (plugin Kotlin non caché).
  Tout valider par `:neoload-k6-core:test :neoload-k6-cli:shadowJar :neoload-k6-gui:shadowJar :neoload-k6-action:shadowJar`.
- Cycle GUI : copier le JAR dans `extlib/`, `osascript -e 'tell application "NeoLoadGUI" to quit'`, attendre que
  `pgrep -f "NeoLoad 2026.2/bin/NeoLoadGUI.app/Contents"` ne renvoie plus rien (un `open` pendant la fermeture échoue,
  erreur -600), puis `open -a ".../NeoLoadGUI.app" --args -project <projet>.nlp`. L'injection est terminée quand le log
  contient « K6 runtime tab inserted » **après** la dernière ligne « Agent premain() called » (un simple `tail` peut
  retrouver la ligne de la session précédente).
- Canal de debug : attendre que l'onglet K6 ait fini de convertir avant `k6validate` / `k6check` (sinon la commande ne
  fait rien) ; `capture` inclut les boîtes de dialogue ouvertes et se lit comme une image.
- NeoLoad restaure la dernière vue et le dernier onglet, parcourt lui-même ses arbres au chargement (les onglets K6 suivent
  ces sélections) et réécrit le `.nlp` à l'ouverture : `git checkout -- example/neoload-native-project/K6_Demo/K6_Demo.nlp`
  avant de committer. Il crée aussi des sauvegardes `config.zip.<date>.bak` dans les projets ouverts.
- Mac capot fermé : les runs k6 réseau se figent (veille, « connection reset by peer ») et la fenêtre NeoLoad n'est pas
  visible pour `capture` ; vérifier `ioreg -r -k AppleClamshellState -d 4`.

### Développer sous Windows (poste GRDF)

Installation et usage sous Windows : **`docs/INSTALLATION-WINDOWS.md`** (guide complet, chemins et ordres de recherche
relevés dans le code, avec la liste de ce qui n'a pas encore été vérifié sur un vrai poste Windows). **À corriger au
premier passage sur le poste GRDF.** `dist/README-WINDOWS.md` n'en est que le démarrage rapide. Après une modification,
reconstruire les JAR et les recopier dans `dist/` avant de committer.

- **Outils** : JDK 21 complet (le Java de NeoLoad ne compile pas), Git for Windows (Git Bash : requis par l'outil Bash
  de Claude Code, qui lance `sh verify.sh`), k6 (`winget install k6 --source winget`), Node.js LTS pour Playwright.
- **Gradle** : `gradle.properties` ne fixe plus `org.gradle.java.home` (il pointait vers le JDK macOS et cassait le build
  Windows). Sous Windows, le mettre dans `%USERPROFILE%\.gradle\gradle.properties` avec des `/`
  (`org.gradle.java.home=C:/Program Files/Eclipse Adoptium/jdk-21…`), ou passer
  `"-Dorg.gradle.java.home=C:\…"` **entre guillemets** (PowerShell coupe l'argument au premier point). Proxy :
  `systemProp.http(s).proxyHost/Port` dans le même fichier (Gradle ignore `HTTPS_PROXY`).
- **Build** (PowerShell, racine du dépôt) :
  ```powershell
  .\gradlew.bat :neoload-k6-core:test :neoload-k6-cli:shadowJar :neoload-k6-gui:shadowJar :neoload-k6-action:shadowJar
  Copy-Item neoload-k6-gui\build\libs\neoload-k6-gui-1.0.0.jar dist\neoload-k6-gui.jar   # idem cli (-all) et action (-all)
  ```
  Tests : `ClaudeCorrelationTest` sauté sous Windows ; tests k6 sautés sans k6 ; `PlaywrightGeneratorTest` installe
  vraiment Playwright + Chromium si npm est trouvé (proxy npm nécessaire) ; `SapGeneratorTest` passe
  `SAPGUI_MODE=simulate` (sinon, sous Windows, l'extension piloterait le vrai SAP GUI).
- **Vérifié le 15/11/2026 sur le poste GRDF** (Windows 11, pas de droits administrateur) : le build et les tests
  passent avec le **JDK 21 embarqué par PhpStorm** (`C:/Program Files/JetBrains/PhpStorm 2025.3.3/jbr`, il a
  `jdk.compiler` ; le `jre` de NeoLoad non, et le JBR d'IntelliJ 2026.2 est un Java 25) et, dans
  `%USERPROFILE%\.gradle\gradle.properties` : `org.gradle.java.home`, le proxy Zscaler (`systemProp.http(s).proxyHost=10.146.229.176`,
  port 80) et `systemProp.javax.net.ssl.trustStoreType=Windows-ROOT` (Zscaler inspecte le TLS : sans cela, « PKIX path
  building failed »). Le poste définit `NoDefaultCurrentDirectoryInExePath=1` : depuis `cmd`, appeler
  `.\gradlew.bat` ou son chemin complet (`gradlew.bat` seul « n'est pas reconnu »). Le dépôt étant sous OneDrive, le
  build a été fait sur une copie (`robocopy /MIR` vers `%TEMP%\neoload-k6-build\repo`, sans `build`, `.gradle`, `dist`).
- **Fins de ligne** : `.gitattributes` force LF pour les sources ; `gradlew.bat` reste en CRLF ; `*.exe` binaire.
- **Cycle GUI** (NeoLoad dans `C:\Program Files\NeoLoad 2026.2\`, ligne `-javaagent:<chemin absolu du JAR>` à la fin
  de `bin\NeoLoadGUI.vmoptions`) : fermer NeoLoad (`taskkill /IM NeoLoadGUI.exe` sans `/F`, nom du processus à
  confirmer), attendre qu'il ne soit plus dans `tasklist`, copier le JAR dans `extlib\` (droits administrateur ; le JAR
  est verrouillé tant que NeoLoad tourne), relancer (option `-project` à confirmer).
- **Fichiers du plugin** : `%USERPROFILE%\.neotys\` (créé par le plugin s'il manque : journal en UTF-8, à lire avec
  `Get-Content -Encoding UTF8`), préférences dans le registre `HKCU\Software\JavaSoft\Prefs\com\neotys\k6\gui`.
- **Canal de debug** depuis PowerShell : `Set-Content -Encoding utf8 "$env:USERPROFILE\.neotys\neoload-k6-cmd.request" "tab"`
  (sans `-Encoding utf8`, PowerShell 5.1 écrit en ANSI et les commandes accentuées sont abîmées ; `>` écrit en UTF-16,
  aussi décodé).
- **Variables d'environnement** : NeoLoad (et donc k6, npm, Claude Code qu'il lance) ne voit que les variables Windows
  persistantes présentes à son lancement ; les `--env` des options ne vont que dans `__ENV` du script (valeurs sans
  espace). Le **proxy** se règle dans les options (section Proxy : proxy NeoLoad ou proxy k6) et part dans
  `config/proxy.env` : plus besoin de `HTTPS_PROXY` en variable Windows pour k6 et Playwright.
- **SAP GUI** : `dist/k6-sapgui-x86.exe` (32 bits, compilé sans xk6 qui refuse `windows/386`, voir
  `xk6-sapgui/README.md`) pour un SAP GUI 32 bits, `dist/k6-sapgui.exe` pour un SAP GUI 64 bits : `SapROTWr` est un
  composant COM chargé dans le processus. Les deux noms sont cherchés par `findSapK6` et en dernier recours par
  `findK6`.
- **Premiers essais à faire sur ce poste** : rejeu SAP réel (1 VU, SAP de recette), corrélation Claude Code, Playwright,
  analyse des résultats.

### Projets de référence (locaux, jamais committés : ils contiennent des secrets)

MADC, VEGA_ODP, Vega_26_1_globale (`Vega_26_1_globale/Vega_26_1_globale`), vega-osn-release-V26_2, VEGA_OSH et les
autres VEGA_* (REST pur) sont dans `~/Desktop/Formation/Performance/K6/exemples_projet_Neoload/` ; d'autres projets
NeoLoad réels dans `~/Desktop/Formation/Projects/Audit/` (RATP_FR_20240620, Formadist_2024, HORA_2024_v1). Le
visualiseur d'EBV VTOM (contexte GRDF / VEGA MS SAP) n'est plus dans ce dépôt : `../vtom-ebv-viewer`, dépôt GitHub
privé `jabranemohamed/vtom-ebv-viewer`.

| Projet | Intérêt |
|---|---|
| `example/neoload-native-project/K6_Demo` | démo commitée, cible quickpizza.grafana.com : parcours HTTP, `Parcours_Kafka_Commandes`, `Parcours_SQL_Inventaire` ; NeoLoad 2026.2 peut proposer une mise à jour de version puis rouvrir le dernier projet (SMK) |
| `MADC` | actions avancées SQL (PostgreSQL) |
| `VEGA_ODP` | `KafkaSendAction` SASL_SSL + Avro |
| `Vega_26_1_globale` | gros projet : 51 parcours, 1 900 requêtes (575 désactivées), CSV de 268 Mo ; hôtes `*.grdf.net` injoignables |
| `vega-osn-release-V26_2`, `VEGA_OSH` | format collaboration `team/` |
| RAPSODIE (`~/Downloads/Rapsodie/Script/RAPSODIE_v1/RAPSODIE.nlp`) | SAP GUI : 14 parcours, 418 actions Sap*, connexion SNC, Try…Catch dans chaque parcours, `recorded-screenshots/` ; projet NeoLoad 2026.1.1 : NeoLoad 2026.2 propose une mise à jour, donc tester sur la copie `RAPSODIE_k6test` (`nlclick =Open`), jamais sur l'original. `variables/Users_SAP.csv` contient un mot de passe SAP en clair : ne jamais l'afficher ni le recopier |
| SMK (`~/Downloads/smk-release-26_4/SMK.nlp`, 9 parcours, préprod `grdf-preprod.*.numberly.com`) | `team/` avec fragments multi-racines, SSO Okta + OAuth (redirections `actionType="2"`, décodeur JS), WebSocket, réponses enregistrées ; référence du Check User Path K6 et de « Vérifier la conversion » |

Sur SMK, écarts **attendus** (dus au projet, pas à la conversion) : `${Segments.ID}` jamais défini (CDT02 Estimation,
passer `SEGMENTS_ID` en `--env`), `${Contact_List_ID.ID}` alors que la variable ne déclare que `List_Name` (k6 obtient
`undefined`), CDT04 « List déja importer » sans aucun extracteur (jeton OAuth figé), listes de contacts et URL S3
présignées figées, CDT05 « Missing required tag family », CSS hashés renommés (404). Le Check User Path K6 joue de
**vraies actions en préprod** (envoi d'un test, création de campagnes) : ne pas le lancer en boucle. Scénarios SMK :
**TU** et **TU Séquentiel** (3 VU par population, 30 / 20 min), **TC** (jusqu'à 125 VU, 2 h) ; pour tester « Lancer »,
utiliser TU à 10 % et une durée max courte. Un projet copié sous `/private/tmp` ne s'ouvre pas dans NeoLoad (la fenêtre
reste sur le projet précédent) : tester sur SMK ou sur le K6_Demo du dépôt, dont les deux scénarios contiennent une
population Kafka (échec attendu sans binaire xk6-kafka).

Repères de non-régression : sur SMK, **CDT01 - Navigation doit être entièrement conforme** au Check User Path K6 :
103 requêtes conformes + 21 statiques ignorées avec les options par défaut, 124 / 124 si rien n'est ignoré. Sur Vega_26_1_globale, l'audit des variables
donne **32 erreurs attendues** (16 parcours PFO × `var_redirect_code` / `var_redirect_state`, extracteur présent dans
14 autres parcours : incohérence du projet NeoLoad) ; `k6 run --vus 1 --iterations 1` de chaque script généré sert de
test de fumée (hôtes `*.grdf.net` injoignables hors réseau GRDF, donc `http_req_failed` attendu sur le poste macOS).

Authentification seule sur Vega_26_1_globale (poste GRDF, 15/11/2026, recette `h2-portail*.grdf.net` + Okta
`grdfrecette.okta-emea.com` / `mon-compte-conception.grdf.fr`) : les **30 parcours TR01 à TR51 qui ont une connexion**
(16 PFO, conteneur partagé `ET00_LOGIN`, 25 requêtes ; 14 PDI, `ET00_LOGIN_PDI`, 20 ou 21 requêtes) sont conformes,
**689 requêtes sur 689**, toutes les variables de connexion extraites. Outil : `tools\auth-check\` (export en mode
vérification, `default` coupé après `nlInit()`, `K6Validator.checkScript` ; arrêt de la série si Okta répond 401 sur
`/idp/idx/`). Avant les corrections du 15/11/2026 : 18 / 25 sur PFO (Okta refusait le mot de passe, `errors.E0000004`,
car le corps SAML enregistré portait le `LoginHint` de l'enregistrement) et 20 / 21 sur PDI. Écart attendu, dû à la
recette : `/v3/assets/version.json` et `liens-utils.json` répondent 301 (déplacés vers `/assets/`). Les deux erreurs
`var_redirect_code` / `var_redirect_state` des parcours PFO sont sans effet au rejeu : la requête qui les porte est une
redirection (`actionType="2"`), son URL vient de l'en-tête `Location`. Ces parcours font de **vraies connexions** avec
la première ligne de `jdd_users_pfo.csv` / `jdd_users_pdi.csv`.

Validation complète (Init + Actions, une itération, `tools\auth-check\ … full`) des mêmes 30 parcours, le 15/11/2026 :
**22 parcours entièrement conformes** ; 6 parcours (TR11, TR36, TR41, TR48, TR50, TR51) n'ont que des requêtes qui
répondent 200 là où l'enregistrement NeoLoad avait une erreur (502, 503, 400, 403, 404, 413 : 9 requêtes) ; 2 parcours
dépendent de l'état des données : TR17 (la demande lue n'est plus annulable, `action_annuler_demande` non trouvée) et
TR47 (aucune tâche à programmer pour le PCE lu, `var_id_tache` non trouvée). Au total 1 485 requêtes jouées, aucune
erreur de conversion restante. Deux défauts trouvés et corrigés à cette occasion : la ligne de départ des fichiers de
données (`offset`) était ignorée (TR47 : 4 écarts → 1 une fois corrigée) et les codes `policy` 4 / 5 étaient inversés.
Les 26 autres parcours ont été validés **avant** ces deux corrections, donc avec la première ligne de leurs fichiers
de données. Ces rejeux créent de **vraies demandes** en recette (MES, MHS, coupure, réclamation…) : une seule itération
par parcours, ne pas relancer la série sans demande.
**Réserve sur cette validation k6** : elle a été faite avant la correction des conditions (même jour, démo TR01) : une
condition comparée à un mot (`${var_est_recevable} == true`, `contains interlocuteur`) devenait `ctx.true` /
`ctx.interlocuteur` (indéfinis), donc k6 sautait une branche de TR01 à TR07, TR14 et TR15 (souvent la création de la
demande) sans aucun écart visible. Depuis la correction, TR01 joue 58 requêtes (dont `POST /demandes/externe` → 201)
au lieu de 38 ; les 8 autres n'ont pas été rejoués en k6.

Campagne complète du 14/11/2026 sur les 10 parcours SMK (un rejeu par moteur) : k6 et Playwright API donnent les mêmes
résultats, sans écart dû à la conversion (CDT01 Navigation / Navigation_IA 100 %, Connexion et CDT03 100 % hors CSS
renommés, CDT02 Estimation : `Segments.ID`, CDT04 : jeton OAuth figé / URL S3 présignées, CDT05 : « Missing required tag
family », 409 si k6 et Playwright lancent la même simulation coup sur coup) ; Playwright navigateur : connexion SSO Okta en
deux écrans OK (`credentials.passcode`), puis arrêt sur les actions métier non déductibles du nom (« National – SM360 »
est une valeur de la liste « Groupe »).

Codes de `scenario.xml` (vérifiés dans la GUI) : `duration-policy-entry type` 0 = sans limite, 1 = par itération,
2 = par temps (`timeUnit` 0 = s, 1 = min, 2 = h) ; `delayTypeIncrement` / `*DelayType` 1 = s, 2 = min (0 = ancien
format, traité en s). Interface NeoLoad : la barre « User Paths / Populations / Monitors & Connectors » est un
`JTabbedPane` ; l'arbre User Paths est `com.neotys.nl.gui.b.g.i` (nom obfusqué, peut changer d'une version à l'autre),
ses nœuds requête rendent `[name=…;path=…;uid=…]` par `convertValueToText`.

### Invariants du code

- **Ordre des requêtes** : `K6Generator` (marqueurs du source map), les ids `nlTrace`, `K6Validator.requestsOf` et le
  parcours de `VariableCheck` parcourent les étapes dans le même ordre : Init, Actions, End ; dans un If, Then puis Else ;
  dans un Switch, les cas puis Default ; dans un Try…Catch, Try puis Catch (`Step.children`, `UserPath.allSteps()`).
  Tout nouveau type de conteneur doit être ajouté partout, sinon l'arbre du Check
  User Path K6 associe les traces aux mauvaises requêtes.
- **Mode vérification** (`validationTags`) : tags `nl_recorded`, `nlTrace`, événements `nlB` / `nlE` / `nlX`…, `__nlLast`
  et requêtes statiques sautées n'existent que pour le Check User Path K6 ; un export normal ne doit jamais les contenir
  (test `CheckUserPathLiveTest`). Toute ligne d'instrumentation ajoutée finit par `// @nlv` (sauf `nlTrace(` et le bloc
  `@nltrace`). Le numéro `n` des événements est compté par `K6Generator.generateStep` dans **tous** les modes
  (`GeneratorContext.nodeIndex`) : il doit rester égal au rang de l'étape dans le source map (`CheckTimeline.idOf`) ; un
  nouveau générateur qui émettrait des marqueurs du source map **à l'intérieur** d'une étape casserait cette
  correspondance (`start.nodes` ≠ nombre de nœuds : la fenêtre le signale).
- **Init par VU** : l'Init est `nlInit()`, appelé par `default` au premier tour (même cookie jar et mêmes variables que
  les Actions) ; ne pas revenir à `setup()`, qui tourne une seule fois dans un cookie jar séparé et perd la session.
- **Sauts GoToNext / Stop VU** (`FlowJump`, `JavaScriptStep.flow`) : jamais un `return` (il ne quitte que le rappel du
  `group()` de la transaction) mais un `throw` des sentinelles `NL_GOTO_NEXT` / `NL_STOP_VU` / `NL_NEW_VU`, avalées par
  le `catch` de l'Init, des Actions et de l'End (`nlFlow`), relancées par tout autre `catch` qu'elles traversent (Try…Catch
  NeoLoad ; un futur `catch` généré doit faire de même). Check User Path K6 : l'élément est fermé `stop` avant le saut,
  les conteneurs quittés par `nlJump` (`stop`, jamais une exception), un Stop VU émet l'événement `vu` (`CheckTimeline` :
  les itérations suivantes non jouées sont normales).
- **Appelants Java** de classes Kotlin : `ConversionConfig` a `@JvmOverloads` ; ajouter les nouveaux paramètres **à la
  fin** avec une valeur par défaut. Les fonctions Kotlin à paramètres par défaut appelées depuis Java (`K6Validator.validate`)
  reçoivent tous leurs arguments.
- **Proxy** : le mot de passe du proxy n'est jamais écrit (ni `config/proxy.env`, ni script, ni ligne de commande, ni
  journal : `EnvFile.mask`) ; il ne passe que par l'environnement du processus (`PROXY_PASSWORD` composé dans
  `HTTPS_PROXY`). Le plugin et les lanceurs `run.sh` / `run.ps1` doivent produire le même environnement à partir du même
  fichier (`EnvFile.proxyEnvironment`, test `run.sh` avec un faux k6). `NO_PROXY` contient toujours `localhost,127.0.0.1`
  (API REST de k6 pour « Lancer », serveurs locaux des tests).
- Nombres générés avec `Locale.ROOT` (la locale FR donne `0,50`) ; `__ITER` n'existe pas dans `teardown()` ; `res.body`
  peut être `null` sur une requête en échec ; les éléments `enabled="false"` sont ignorés.
- Swing : un `JDialog` jamais affiché n'est pas `isDisplayable()` — tester `isVisible()` pour savoir s'il faut le remplir.
  Une exception dans l'action d'un `javax.swing.Timer` (coalescent) bloque ses déclenchements suivants : toujours
  l'attraper ; ne jamais envoyer `fireTableRowsUpdated` sur un tableau vide trié (`IndexOutOfBoundsException`).
- NeoLoad peut remplacer sa fenêtre principale pendant le chargement du projet : `K6DesignTabInjector.ensure()` suit la
  fenêtre « NeoLoad » visible et réinstalle les onglets. Une capture « figée » sur un ancien écran vient de là ou d'une
  boîte de dialogue native en attente (projet copié sous /private/tmp, demande d'enregistrement à la fermeture).
- Lancement local : la durée max passe par l'API REST (`PATCH /v1/status`) et non par `--duration` (qui remplacerait
  tous les scénarios k6) ; la charge est réduite dans le modèle (`K6ScenarioRunner.scale`) avant génération.
- Sortie console de k6 : `--console-output` écrit du logfmt dont `msg="…"` est une chaîne Go échappée (y compris
  `\U00xxxxxx` pour les polices et binaires) : décoder avec `K6Validator.goUnquote` avant Jackson.

### Sémantique NeoLoad à respecter

- `team/` : un fichier XML peut contenir **plusieurs éléments racine** (une `http-page` suivie de ses `http-action`) ;
  noms de fichiers encodés (`@` = majuscule suivante, `#E9` = « é »), seuls les contenus comptent.
- `http-action actionType="2"` = requête de redirection (URL = `Location` de la réponse précédente) ; `followRedirects="false"`
  partout : NeoLoad enregistre chaque redirection comme une requête.
- `recordedResponseCode` = statut enregistré ; `responsePageFileDescription` = corps enregistré
  (`recorded-responses/res_…`) ; `responseHeaders` = ligne de statut + en-têtes enregistrés.
- `parameter` = paramètres d'URL, sauf POST/PUT/PATCH avec corps de formulaire ; `urlPostParameter` = paramètres
  d'URL d'une requête avec corps.
- `postType` : 1 = formulaire (corps = les `<parameter>`, valeurs **décodées** dans le XML et encodées à l'envoi ;
  `recordRawValue` = valeur brute enregistrée, `binaryPostContentBase64` = formulaire brut enregistré, à ne pas
  rejouer), 3 = binaire, 4 = texte (`textPostContent`), 6 = sans corps.
- `refererUid` d'une requête `actionType="2"` = uid de la requête dont elle suit la redirection (pas toujours la
  précédente).
- En-têtes `Cookie`, `Host`, `Content-Length` enregistrés : jamais rejoués (NeoLoad les recalcule) ; un `Cookie`
  variabilisé garde les **valeurs enregistrées** de ses autres cookies : le cookie jar doit l'emporter.
- Décodeur HTML d'un extracteur (`valueHtmlEncoded`) : toutes les entités, y compris numériques (Okta écrit
  `&#x2b;`, `&#x3d;`, `&#x25;` dans les champs cachés de ses formulaires SAML).
- `Request.body` d'une requête de formulaire = `nom=valeur&…` **non encodé** (audit des variables) ; le k6
  (`RequestGenerator.buildFormBody`) et Playwright (`PlaywrightGenerator.formData`, `postedFields`) partent de
  `Request.formParams` ; `Request.recordedBody` = formulaire brut enregistré, montré à Claude dans
  `enregistrement/NNN.txt` et repris par `stripExtractors` (départ « sans corrélation »). Limite connue : les littéraux
  sont encodés en UTF-8 quel que soit `postCharset`.
- Opérandes de condition (If, While) : `${x}` = variable ; un nom nu n'est une variable que s'il est connu (extracteur,
  `setValue` JS, variable du projet ou `Fichier.Colonne`, résultat SQL : `VariableInliner.isKnown`), sinon c'est un
  littéral (`true`, `OK`, `MES`). k6 (`FlowControlGenerator.resolveOperand`) et Playwright (`operand`) suivent la même règle.
- Extracteurs : `matchNumber="0"` = occurrence aléatoire, `template` `$1$-$2$`, `valueCustomEncoded` + `<jsDecoder>`,
  `extractFromVarName`, recherche dans le corps **et** les en-têtes ; colonnes de variable fichier placées selon `number`.
- Variables : codes lus dans la bibliothèque que NeoLoad embarque (`lib/neoload-writer-*.jar`, `VariableWriter`,
  `FileVariableWriter` ; `javap -p -c` les montre) : `policy` 1 = chaque utilisation, 2 = chaque requête, 3 = chaque page,
  **4 = chaque utilisateur virtuel, 5 = chaque itération** ; `range` 1 = global, 2 = local, 4 = unique ; `order` 1 =
  séquentiel, 2 = aléatoire ; `whenOutOfValues` `CYCLE_VALUES` / `STOP_TEST` / `DEFAULT_VALUE` ; `offset` d'une
  variable fichier = numéro de la première ligne de **données** à lire (`getNumOfFirstRowData`, 1 = première ligne
  après l'en-tête). Quand un code NeoLoad est incertain, le lire dans ces JAR plutôt que le déduire.
- Session et cycle de vie d'un VU (vérifié sur OLOTEC, 29/11/2026 ; `NeoLoadParityTest`) : la session (cookies) d'un VU
  survit d'une itération à l'autre, l'End est joué par le VU avec sa session, un VU d'une population reste sur un seul
  parcours, la dernière charge d'une politique est tenue jusqu'à la fin. Sans `noCookiesReset`, k6 perdait la session
  du login de l'Init dès la 2ᵉ itération, et l'End joué dans `teardown()` partait sans session (déconnexion en erreur).
  Un parcours `RESET_ON` repart d'un cookie jar neuf à chaque itération (`NeoLoadParityTest`, vrai k6). Attention : le
  parseur XML déduit `RESET_ON` de `virtual-user type` (tout sauf `LEGACY`), alors que le réglage de NeoLoad est
  `actions-container clearUserIterationDataMode` (`AUTO`, `OFF`, `ON`), qu'il ne lit pas ; tous les projets réels vus
  (SMK, Vega, AEDG, eO2, APIM) sont `type="LEGACY"`, donc `RESET_AUTO` (session gardée).
- `pacingValue` / `pacingStart` / `pacingEnd` sont en secondes ; une valeur reste dans le XML quand le pacing est
  désactivé (`MODE_NO_PACING`) : ne la lire que selon `pacingMode`.
- Proxy « aucun » dans les options : k6 garde le proxy hérité de Windows (`HTTPS_PROXY` Zscaler sur le poste GRDF) ;
  son `NO_PROXY` (`.grdf.net`, `.infra-grdf.com`) doit être **fusionné** avec celui de `config/proxy.env`, pas remplacé,
  sinon les serveurs internes partent vers Zscaler (« Bad Gateway », statut 0 : Vega TR35, 29/11/2026).
  `EnvFile.proxyEnvironment(…, inherited)`, `run.ps1` et `run.sh` le font ; avec un proxy choisi, son `NO_PROXY` seul vaut.
  `run.ps1` n'a pas de bloc `param()` : PowerShell prenait le chemin du script, `--env` ou `-e` pour `-EnvFile`.
- CLI hors NeoLoad : le parseur XML du JDK refuse certains `repository.xml` en XML 1.1 que NeoLoad lit (OLOTEC :
  corps JSON se terminant par `]` dans un CDATA, « `]]]>` »). Contournement : mettre le `xercesImpl` de NeoLoad
  devant (`java -cp "neoload-k6-cli.jar;<NeoLoad>\lib\xercesImpl-2.12.2.jar" com.neotys.k6.cli.MainKt …`).
- Le Check User Path de NeoLoad ne joue pas les think times et compare au statut enregistré : le Check User Path K6 fait
  de même par défaut.

### Vidéo de démonstration

`demo/smk-k6-demo.mp4` (2 min, 1920×1080) : Check User Path K6 de CDT01 – Navigation, scénario TU lancé avec k6,
rapport dans Results → K6, sur SMK. Elle a été produite sans enregistreur d'écran : le canal de debug pilote NeoLoad,
`capture` fournit les images (fenêtre NeoLoad et dialogues seulement), PIL ajoute titres et légendes, et un petit
encodeur Swift AVFoundation écrit le MP4 H.264.

## Logs et debug

```bash
# Log du plugin NeoLoad
cat ~/.neotys/neoload-k6-plugin.log

# Log NeoLoad
cat ~/.neotys/neoload/v2025.3/logs/neoload-out.log

# Tester le parser sur un projet
java -jar neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar \
  --project /chemin/projet --output /tmp/test --verbose
```

---

## Limites connues

| Limitation | Détail |
|---|---|
| **Clic droit User Path** | Fonctionne via AWTEventListener (ajout au popup natif NeoLoad) |
| **XPath extractors** | K6 n'a pas de support XPath natif → TODO commenté |
| **NeoLoad JS runtime** | Le JS NeoLoad utilise `context.variableManager` — converti automatiquement mais revue manuelle recommandée |
| **Variables fichier (changePolicy)** | Le `changePolicy` NeoLoad n'a pas d'équivalent exact en K6 |
| **Protocoles non-HTTP** | Citrix et autres actions personnalisées → signalés comme non convertibles (SAP GUI : voir ligne SAP) |
| **Custom Action** (`neoload-k6-action`) | Compilée contre une API minimale du projet (`neoload-k6-action/stubs`), incompatible avec la vraie API des actions personnalisées de NeoLoad 2026.2 (`api/Custom Action API/Java/neotys-custom-action-api-2.17.0.jar` : versions min/max en `Optional`, pas de `Context.getProjectPath()`) : ne pas l'installer en l'état |
| **SAP GUI** | Converti en `k6/x/sapgui` (extension `xk6-sapgui/`, binaire `dist/k6-sapgui.exe`) : Windows uniquement, SAP GUI installé avec le scripting autorisé côté serveur et client ; une application graphique par machine → quelques dizaines de VU par poste. Vérifié en simulation seulement (RAPSODIE) : premier rejeu réel à faire sur le poste GRDF. Check User Path K6 : actions SAP tracées (`nlSapTrace`), binaire `k6-sapgui` choisi automatiquement |
| **Kafka** | Converti en code xk6-kafka v2.1.0 — nécessite un binaire k6 buildé avec `CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0` (le k6 standard ne connaît pas `k6/x/kafka`, et le provisioning automatique ne couvre pas cette extension communautaire). Truststore JKS à exporter en PEM. Seule l'action d'envoi (`KafkaSendAction`) est convertie |
| **SQL** | `autoCommit=false` / `batchSize` NeoLoad sans équivalent (xk6-sql est en auto-commit) ; plusieurs ordres dans un même `sqlStatement` peuvent être refusés par certains drivers ; Oracle et DB2 sans driver xk6-sql officiel |
| **Variables non résolues** | Signalées en rouge mais non corrigées : vérifier dans NeoLoad l'extracteur manquant (souvent présent dans un autre parcours) ou l'élément désactivé |
| **Gros projets** | Vérifié sur un projet réel de 51 parcours / 1 900 requêtes / 15 actions Kafka (conversion CLI en 2 s, onglets K6 en moins d'une seconde par parcours). Les gros CSV (plusieurs centaines de Mo) sont copiés tels quels dans `data/` et chargés par `open()` : prévoir la mémoire côté k6 |
| **Résultats .db** | Format binaire propriétaire NeoLoad, non lisible directement → on utilise les rapports HTML |
| **End (par VU)** | k6 n'a pas de fin de VU : le conteneur End est joué une fois dans `teardown()`, sans la session des VU |
| **WebSocket** | Canaux et messages convertis en `k6/websockets`. Les scripts étant synchrones, k6 traite les événements WebSocket après la partie synchrone de l'itération : les messages partent à l'ouverture du canal, en fin d'itération, pas au moment exact de NeoLoad ; les messages reçus sont comptés (`ws_msgs_received`) mais les extracteurs sur messages poussés et les actions `push-message` ne sont pas convertis. Playwright : la page ouvre son WebSocket elle-même (mode navigateur), non rejoué en mode API. Vérifié sur SMK CDT01 – Connexion : 2 canaux, 3 messages (`ws_sessions`, `ws_msgs_sent`) |
| **Onglet K6** | Lit le projet sur disque : les modifications non enregistrées dans NeoLoad ne sont pas visibles tant que le projet n'est pas sauvegardé (⌘S) |
| **Onglet Gherkin** | Spécification lisible seulement (pas de step definitions) ; parcours web uniquement (SAP, Kafka, SQL en commentaire) ; les actions d'une application à page unique (menus dessinés par script) ne sont pas dans les pages enregistrées : déduites du nom des transactions, « ⚠ à confirmer » |
| **Analyse des résultats** | Claude Code seulement ; pas de délai max ni de bouton Arrêter ; la page a besoin de `cdn.jsdelivr.net` |

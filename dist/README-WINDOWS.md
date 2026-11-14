# Installation sur Windows

JAR compilés avec le JDK 21 (bytecode Java 21, NeoLoad 2025.3 / 2026.x). Ils sont identiques pour macOS et Windows.

| Fichier | Rôle |
|---|---|
| `neoload-k6-gui.jar` | Plugin NeoLoad (Java Agent) : menus Outils, onglets K6 et Playwright dans Design, K6 dans Runtime / Results |
| `neoload-k6-cli.jar` | Conversion en ligne de commande, sans NeoLoad ouvert |
| `neoload-k6-action.jar` | Custom Action pour la palette NeoLoad (optionnel) |
| `k6-sapgui.exe` | k6 v2.3.0 + extension `xk6-sapgui` : joue les scripts SAP GUI (onglet « K6 SAP ») sous Windows, 48 Mo |

## 1. Plugin NeoLoad

1. Fermer NeoLoad.
2. Copier `neoload-k6-gui.jar` dans le dossier `extlib` de NeoLoad, par exemple :
   `C:\Program Files\NeoLoad 2026.2\extlib\neoload-k6-gui.jar`
   (droits administrateur nécessaires sous `Program Files`).
3. Ouvrir `C:\Program Files\NeoLoad 2026.2\bin\NeoLoadGUI.vmoptions` avec un éditeur lancé en administrateur
   et ajouter **à la fin**, sur une ligne seule, le chemin absolu du JAR (sans guillemets, même avec des espaces) :

   ```
   -javaagent:C:\Program Files\NeoLoad 2026.2\extlib\neoload-k6-gui.jar
   ```

4. Relancer NeoLoad et ouvrir un projet. On doit voir dans **Outils** « Exporter vers K6... » et
   « Analyser les résultats avec Claude... », et un onglet **K6** dans Design, Runtime et Results.
5. En cas de problème, lire le journal du plugin :

   ```
   type "%USERPROFILE%\.neotys\neoload-k6-plugin.log"
   ```

   Il doit contenir `Agent premain() called` puis `Injection successful` et `K6 tab inserted`.

Pour mettre à jour : fermer NeoLoad, remplacer le JAR dans `extlib`, relancer (la ligne `-javaagent` ne change pas).

## 2. k6

Nécessaire pour « Check User Path K6 », « Lancer » (Runtime) et la corrélation avec Claude :

```
winget install k6 --source winget
```

Si k6 n'est pas trouvé, indiquer son chemin (ex. `C:\Program Files\k6\k6.exe`) dans
**Check User Path K6 → Options… → Binaire k6**. Derrière un proxy d'entreprise, passer `HTTPS_PROXY` dans les
variables `--env` des options si les cibles en ont besoin.

## 3. Claude Code (corrélation « Créer le script k6 avec Claude »)

- Installer Claude Code et le connecter au compte de l'entreprise (`claude` doit marcher dans un terminal).
- NeoLoad ne voit pas les variables du terminal : mettre le proxy ou la configuration Bedrock / Vertex / Foundry
  dans `%USERPROFILE%\.claude\settings.json`, section `env`.
- Si la commande n'est pas détectée, renseigner son chemin dans la fenêtre (ex. `%APPDATA%\npm\claude.cmd`)
  ou la variable `CLAUDE_CODE_PATH`.
- Le script de vérification `verify.sh` est lancé par `sh` : installer **Git for Windows** (Git Bash) pour que
  `sh` soit disponible, ce dont Claude Code a de toute façon besoin sous Windows.
- Les données envoyées à Claude sont celles du dossier de travail (requêtes et réponses enregistrées, secrets
  masqués par défaut) : vérifier qu'elles sont autorisées.

## 3 bis. Playwright (onglet Playwright, « Check User Path Playwright »)

- Installer Node.js LTS : `winget install OpenJS.NodeJS.LTS` (npm est cherché dans le PATH et
  `C:\Program Files\nodejs\npm.cmd`, sinon l'indiquer dans les options de la fenêtre).
- Au premier lancement, `@playwright/test` et Chromium (environ 300 Mo) sont installés dans
  `%USERPROFILE%\.neotys\playwright-runtime`. Derrière le proxy d'entreprise : `npm config set proxy http://…` et
  `npm config set https-proxy http://…`, et `HTTPS_PROXY` pour le téléchargement de Chromium.
- Mot de passe des champs « mot de passe » du mode navigateur : `NL_PASSWORD=…` dans les variables d'environnement des
  options (jamais copié depuis NeoLoad).

## 3 ter. SAP GUI (onglet « K6 SAP »)

`k6-sapgui.exe` est un k6 v2.3.0 qui contient l'extension `k6/x/sapgui` (dossier `xk6-sapgui/` du dépôt) : il joue les
scripts des parcours SAP GUI en pilotant SAP GUI pour Windows par l'API SAP GUI Scripting.

- Poste : SAP GUI 7.70 / 8.x installé, SAP Logon accessible, session Windows ouverte.
- Scripting autorisé côté serveur (`sapgui/user_scripting = TRUE`, transaction RZ11) et côté client (Options SAP GUI →
  Accessibilité et scripting → Scripting : activer ; décocher les notifications « un script s'attache / ouvre une
  connexion », sinon chaque VU attend un clic).
- Lancement : `.\k6-sapgui.exe run --env SAP_PASSWORD=… scripts\mon-parcours.js` (le mot de passe chiffré dans NeoLoad
  n'est jamais copié ; `SAP_CONNECTION` remplace la chaîne de connexion SAP Logon ; `SAPGUI_SCREENSHOT_DIR=C:\temp\sap`
  enregistre une capture à chaque action en erreur).
- Vérifier d'abord le déroulé sans SAP : `.\k6-sapgui.exe run --env SAPGUI_MODE=simulate scripts\mon-parcours.js`.
- Copier `k6-sapgui.exe` dans `%USERPROFILE%\.neotys\` (ou dans `extlib\` de NeoLoad) : le Check User Path K6 et
  « Lancer » l'utilisent automatiquement pour les parcours SAP (chaque action SAP y apparaît avec ✔/✖, durée,
  transaction et erreur) ; un autre emplacement s'indique dans **Options…** (binaire k6).
- **Non encore vérifié contre un vrai SAP** : premier rejeu à faire sur ce poste, avec un SAP de recette et 1 VU.

## 4. CLI

```
java -jar neoload-k6-cli.jar --project "C:\chemin\projet" --output .\k6-export
java -jar neoload-k6-cli.jar --project "C:\chemin\projet" --output .\k6-export --user-path "Mon parcours" --verbose
```

Java 21 requis (`java -version`) ; le JRE fourni avec NeoLoad convient :
`"C:\Program Files\NeoLoad 2026.2\jre\bin\java.exe" -jar neoload-k6-cli.jar ...`

## Points non encore vérifiés sous Windows

- **SAP GUI** : `k6-sapgui.exe` compilé depuis macOS, jamais lancé sur Windows ni contre SAP (voir 3 ter).

Le plugin a été développé et testé sur macOS. Sous Windows :

- **Détection du projet ouvert** : titre de la fenêtre NeoLoad puis liste des projets récents
  (`%USERPROFILE%\.neotys\neoload\<version>\conf\controller_user.properties` ou `%APPDATA%\Neotys\NeoLoad\<version>\...`).
  Si le projet n'est pas trouvé, le choisir dans le dialogue d'export.
- **Analyse des résultats avec Claude Code** (plugin 2) : `claude` est lancé directement (sans shell, `cmd /c` pour
  `claude.cmd`), le prompt passe par l'entrée standard ; la commande est cherchée comme pour la corrélation
  (`CLAUDE_CODE_PATH`, PATH, `%USERPROFILE%\.local\bin\claude.exe`, `%APPDATA%\npm\claude.cmd`…).
  Vérifié sur macOS avec un faux `claude`, pas encore sous Windows.
- **Corrélation avec Claude** : `verify.sh` demande `sh` (Git Bash).
- Le canal de debug (`%USERPROFILE%\.neotys\neoload-k6-cmd.request`) fonctionne de la même façon.

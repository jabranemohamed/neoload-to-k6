# Installation sous Windows

Guide complet pour installer et utiliser le plugin NeoLoad → k6 sur un poste Windows 10 ou 11 (64 bits) : plugin
NeoLoad, k6, SAP GUI, Kafka / SQL, Playwright, Claude Code, ligne de commande, compilation depuis les sources,
mise à jour, désinstallation et dépannage.

> **Seule l'installation du plugin (section 4) a été vérifiée sur un vrai poste Windows** (15/11/2026, Windows 11,
> NeoLoad 2026.2 en français installé dans le profil). Le reste a été développé et vérifié sur macOS ; les
> chemins, variables, messages et ordres de recherche de ce guide ont été relevés dans le code, puis relus contre le
> code. Les points les plus incertains sont marqués « à vérifier » et listés à la
> [fin du guide](#16-points-non-encore-vérifiés-sous-windows) : corriger ce guide au fil des essais sur un poste Windows.

Les commandes sont écrites pour **PowerShell**. Dans ce guide NeoLoad est installé dans
`C:\Program Files\NeoLoad 2026.2` et le dépôt cloné dans `C:\outils\neoload-to-k6` : adapter les chemins.

## Sommaire

1. [Ce qu'il faut installer selon les fonctions](#1-ce-quil-faut-installer-selon-les-fonctions)
2. [Prérequis](#2-prérequis)
3. [Récupérer les fichiers](#3-récupérer-les-fichiers)
4. [Installer le plugin dans NeoLoad](#4-installer-le-plugin-dans-neoload)
5. [Variables d'environnement : ce que NeoLoad voit](#5-variables-denvironnement--ce-que-neoload-voit)
6. [k6](#6-k6)
7. [SAP GUI (onglet K6 SAP)](#7-sap-gui-onglet-k6-sap)
8. [Kafka et SQL](#8-kafka-et-sql)
9. [Playwright](#9-playwright)
10. [Claude Code : corrélation et analyse des résultats](#10-claude-code--corrélation-et-analyse-des-résultats)
11. [Ligne de commande (CLI)](#11-ligne-de-commande-cli)
12. [Compiler depuis les sources](#12-compiler-depuis-les-sources)
13. [Mettre à jour, désinstaller](#13-mettre-à-jour-désinstaller)
14. [Emplacements des fichiers](#14-emplacements-des-fichiers)
15. [Dépannage](#15-dépannage)
16. [Points non encore vérifiés sous Windows](#16-points-non-encore-vérifiés-sous-windows)

---

## 1. Ce qu'il faut installer selon les fonctions

| Fonction | Nécessite |
|---|---|
| Onglets **K6**, **K6 Kafka**, **K6 SQL**, **K6 SAP**, **Playwright**, **Gherkin** (aperçu du code), **Outils → Exporter vers K6...**, **Vérifier la conversion** | le plugin seul (section 4) |
| **Check User Path K6**, **Compare validation NL vs K6**, **Lancer** (vue Runtime), résultats k6 (vue Results) | + k6 (section 6) |
| Parcours **SAP GUI** joués | + `k6-sapgui-x86.exe` ou `k6-sapgui.exe` selon SAP GUI, scripting autorisé (section 7) |
| Parcours **Kafka** joués | + un k6 construit avec xk6-kafka (section 8) |
| Parcours **SQL** joués | + k6 qui provisionne xk6-sql (accès à `ingest.k6.io`), ou un k6 construit avec xk6-sql (section 8) |
| **Check User Path Playwright**, projet Playwright exporté | + Node.js LTS (section 9) |
| **Créer le script k6 avec Claude (corrélation)** | + k6 (section 6), Claude Code connecté et Git for Windows (section 10) |
| **Outils → Analyser les résultats avec Claude...**, bouton **Analyse IA** (Results → K6) | + Claude Code connecté (section 10) |
| Conversion sans NeoLoad | Java 21 + `neoload-k6-cli.jar` (section 11) |
| Modifier le plugin | JDK 21, Git, accès Gradle (section 12) |

## 2. Prérequis

- **Windows 10 ou 11, 64 bits**, avec une session ouverte : le plugin et SAP GUI sont des applications graphiques.
- **NeoLoad 2025.3 ou 2026.x** : les JAR sont compilés pour Java 21 (bytecode 65), NeoLoad doit donc tourner sur un
  Java 21 ou plus récent. NeoLoad 2026.2 embarque un Java 21.
- **NeoLoad en français ou en anglais** : le plugin repère le menu **Outils** / **Tools** et les onglets de NeoLoad
  par leur libellé dans l'une de ces deux langues.
- **Droits administrateur** pour :
  - écrire dans `C:\Program Files\NeoLoad 2026.2\` (copie du JAR, modification de `NeoLoadGUI.vmoptions`) ;
  - installer les outils par `winget` : k6, Node.js, Temurin (JDK / JRE), Go et MSYS2 sont des installateurs « machine »
    qui écrivent dans `C:\Program Files` et demandent une élévation (UAC). Git peut s'installer sans droits
    (`winget install Git.Git --scope user`) et Claude Code (installateur natif) s'installe dans le profil. Sans droits
    administrateur, faire installer ces outils par le support du poste.

  Les fichiers du plugin, eux, s'écrivent dans votre profil.
- **NeoLoad lancé avec votre compte, sans « Exécuter en tant qu'administrateur »** : le plugin lit et écrit dans le
  profil du compte qui lance NeoLoad (`%USERPROFILE%\.neotys`, `%USERPROFILE%\.claude`, registre `HKCU`), et un
  NeoLoad élevé ne voit pas toujours un SAP Logon lancé normalement.
- **Après chaque `winget install`, fermer et rouvrir PowerShell** avant d'utiliser l'outil : winget ne met pas à jour
  le `PATH` de la console en cours (« … n'est pas reconnu »). Ou recharger le `PATH` dans la console :

  ```powershell
  $env:PATH = [Environment]::GetEnvironmentVariable('PATH','Machine') + ';' + [Environment]::GetEnvironmentVariable('PATH','User')
  ```

  NeoLoad doit lui aussi être relancé pour voir un nouvel outil (section 5).

## 3. Récupérer les fichiers

Les fichiers prêts à l'emploi sont dans le dossier `dist\` du dépôt :

| Fichier | Rôle |
|---|---|
| `neoload-k6-gui.jar` | Plugin NeoLoad (Java Agent) : menus, onglets Design / Runtime / Results, analyse des résultats |
| `neoload-k6-cli.jar` | Conversion en ligne de commande, sans NeoLoad |
| `neoload-k6-action.jar` | Custom Action « Export to K6 » : **ne pas l'installer** (section 11) |
| `k6-sapgui-x86.exe` | k6 v2.3.0 + extension `xk6-sapgui`, **32 bits** : pour un SAP GUI 32 bits (cas le plus courant, section 7) |
| `k6-sapgui.exe` | Même binaire en **64 bits** : pour un SAP GUI 64 bits |
| `README-WINDOWS.md` | Démarrage rapide (renvoie à ce guide) |

Avec Git (recommandé : mise à jour par `git pull`) :

```powershell
winget install Git.Git --scope user
# fermer et rouvrir PowerShell
git clone https://github.com/jabranemohamed/neoload-to-k6.git C:\outils\neoload-to-k6
```

Le dépôt est privé : il faut un compte GitHub qui y a accès. Les JAR de `dist\` sont reconstruits à chaque
modification du code et viennent du même commit que les sources : après un `git pull`, toujours recopier le JAR
(section 13).

Si vous récupérez une archive ZIP depuis le navigateur, débloquer les fichiers téléchargés, sinon Windows peut refuser
de lancer les `.exe` :

```powershell
Get-ChildItem C:\outils\neoload-to-k6\dist | Unblock-File
```

Les `.exe` ne sont pas signés : un antivirus, SmartScreen, AppLocker ou WDAC d'entreprise peut les bloquer. Les faire
autoriser par le support du poste si besoin.

## 4. Installer le plugin dans NeoLoad

### 4.1 Copier le JAR

1. **Fermer complètement NeoLoad** : tant qu'il tourne, Windows verrouille le JAR et le journal du plugin.
2. Dans un PowerShell **administrateur**, copier le JAR dans le dossier `extlib` de NeoLoad :

   ```powershell
   Copy-Item C:\outils\neoload-to-k6\dist\neoload-k6-gui.jar "C:\Program Files\NeoLoad 2026.2\extlib\neoload-k6-gui.jar"
   ```

Si NeoLoad est installé **dans le profil** (`%LOCALAPPDATA%\Programs\NeoLoad 2026.2`, installation « pour moi
uniquement »), aucun droit administrateur n'est nécessaire, ni pour la copie ni pour `NeoLoadGUI.vmoptions` : adapter
le chemin dans les commandes de cette section. Si le JAR vient d'une archive ZIP téléchargée, le débloquer après la
copie (`Unblock-File`).

Le plugin ne dépend pas de `extlib` : un autre dossier convient, à condition d'indiquer ce chemin dans la ligne
`-javaagent` ci-dessous. Le dossier du JAR sert aussi, après `%USERPROFILE%\.neotys\`, à chercher `k6-sapgui.exe` puis
`k6-sapgui-x86.exe`, et de dernier recours si k6 n'est pas installé. **Ne pas faire pointer `-javaagent` vers le
`dist\` du clone** : `git pull` y échouerait tant que NeoLoad tourne (JAR verrouillé), et les deux binaires SAP y sont
côte à côte (le 64 bits serait toujours pris, voir section 7).

### 4.2 Déclarer le Java Agent

Ouvrir `C:\Program Files\NeoLoad 2026.2\bin\NeoLoadGUI.vmoptions` avec le Bloc-notes lancé **en administrateur** et
ajouter **à la fin, sur une ligne seule**, le chemin absolu du JAR, sans guillemets même s'il contient des espaces
(vérifié sous Windows ; le fichier est en fins de ligne LF, sans saut de ligne final : ajouter d'abord un saut de ligne) :

```
-javaagent:C:\Program Files\NeoLoad 2026.2\extlib\neoload-k6-gui.jar
```

Vérifier :

```powershell
Select-String -Path "C:\Program Files\NeoLoad 2026.2\bin\NeoLoadGUI.vmoptions" -Pattern javaagent
```

Si `NeoLoadGUI.vmoptions` n'est pas dans `bin\`, le chercher :
`Get-ChildItem "C:\Program Files\NeoLoad 2026.2" -Recurse -Filter *.vmoptions`.

**Attention** : une ligne `-javaagent` qui désigne un fichier absent (faute de frappe, JAR supprimé) **empêche NeoLoad
de démarrer**. Corriger ou retirer la ligne dans ce cas.

### 4.3 Relancer NeoLoad et vérifier

Relancer NeoLoad depuis le menu Démarrer et ouvrir un projet (ou en ligne de commande, vérifié :
`& "<NeoLoad>\bin\NeoLoadGUI.exe" -project "C:\chemin\MonProjet.nlp"`). On doit voir :

- dans **Outils** (ou **Tools**) : « Exporter vers K6... » et « Analyser les résultats avec Claude... » ;
- dans le menu du clic droit d'un parcours : « Exporter vers K6... » et « Créer le script k6 avec Claude (corrélation)… » ;
- dans **Design**, après **Monitors & Connectors** : les onglets **K6**, **K6 Kafka**, **K6 SQL**, **K6 SAP**, **Playwright**, **Gherkin** ;
- dans **Runtime** et dans **Results** : un onglet **K6** en dernière position, ajouté dès le démarrage en même temps que
  ceux de Design (s'il manque, le plugin réessaie toutes les 2 s).

Le journal du plugin est `%USERPROFILE%\.neotys\neoload-k6-plugin.log` (le dossier est créé par le plugin s'il
n'existe pas). Il est écrit en UTF-8 et n'est jamais vidé : chaque démarrage y ajoute plusieurs dizaines de lignes.
Plutôt que `type` (qui affiche mal les accents et les ✅), filtrer avec PowerShell :

```powershell
Select-String -Path "$env:USERPROFILE\.neotys\neoload-k6-plugin.log" -Encoding UTF8 -Pattern 'premain','added to','Injection successful','inserted','All injection' | Select-Object -Last 8
```

Lignes attendues, **après** la dernière ligne `Agent premain() called` :

```
[...] [NeoLoad-K6] Agent premain() called. Starting injection thread...
[...] [NeoLoad-K6] ✅ 'Exporter vers K6...' added to Outils menu
[...] [NeoLoad-K6] ✅ Injection successful on attempt 3
[...] [NeoLoad-K6] ✅ K6 tabs inserted at index 3 of [User Paths, Populations, Monitors & Connectors, K6, K6 Kafka, K6 SQL, K6 SAP, Playwright, Gherkin]
[...] [NeoLoad-K6] ✅ K6 runtime tab inserted: [...]
[...] [NeoLoad-K6] ✅ K6 results tab inserted: [...]
```

Le numéro de tentative varie (souvent 3) : la première a lieu 3 s après le lancement, avant que la fenêtre NeoLoad
soit affichée. Le plugin essaie pendant environ une minute (20 tentatives toutes les 3 s) ; au-delà, le journal finit
par « ❌ All injection attempts failed » (voir le dépannage).

### 4.4 Le projet ouvert

Les onglets lisent le projet **sur disque** : enregistrer dans NeoLoad (**Ctrl+S**) pour actualiser l'aperçu, ou
cliquer **Actualiser**. Le plugin trouve le projet ouvert ainsi :

1. il lit le nom entre crochets dans le titre de la fenêtre (`NeoLoad - [MonProjet]`) ;
2. il cherche ce nom (nom du fichier `.nlp` sans extension) dans la liste des projets récents de NeoLoad :
   `conf\controller_user.properties` (entrées `project.recent.0` à `project.recent.19`), sous
   `%USERPROFILE%\.neotys\neoload\<version>\` ou `%APPDATA%\Neotys\NeoLoad\<version>\` ;
3. si le nom ne correspond à aucune entrée, il prend **le premier projet de la liste qui existe encore sur disque,
   même si c'est un autre projet**. Cela arrive avec un projet modifié non enregistré (le titre affiche
   `MonProjet*`) ou un `.nlp` nommé autrement que le projet ; le journal indique alors
   « Project '…' not in recent list, falling back to: … » ;
4. seulement si aucun projet récent n'existe sur disque : un dossier contenant `config.zip` dans
   `%USERPROFILE%\neoload_projects\<nom>`, `Desktop\<nom>`, `Documents\<nom>` ou `Downloads\<nom>` (les trois derniers
   aussi en `<nom>\<nom>`). Un Bureau ou des Documents redirigés vers OneDrive ne sont pas examinés.

Si les onglets montrent un autre projet que celui ouvert : enregistrer (**Ctrl+S**, l'astérisque disparaît du titre)
puis cliquer **Actualiser**. Si aucun projet n'est trouvé, les onglets de Design et Runtime affichent « Aucun projet
NeoLoad détecté », l'onglet K6 de Results « Projet NeoLoad non détecté. », et seul le dialogue
**Exporter vers K6...** permet de choisir le dossier à la main. Ouvrir le projet par **Fichier → Ouvrir** le fait
entrer dans les projets récents.

## 5. Variables d'environnement : ce que NeoLoad voit

Plusieurs réglages passent par des variables d'environnement (`K6_BINARY`, `K6_SAPGUI`, `CLAUDE_CODE_PATH`,
`HTTPS_PROXY`…). Le plugin et les programmes qu'il lance (k6, npm, Claude Code) **héritent de l'environnement du
processus NeoLoad**. Une variable n'est donc vue que si :

- c'est une **variable Windows persistante** (utilisateur ou système), pas une variable posée dans une console
  (`$env:X = …` ou `set X=…` ne concernent que cette console) ;
- NeoLoad a été **relancé après** sa création, depuis le menu Démarrer ou l'Explorateur.

Créer une variable utilisateur persistante, sans droits administrateur :

```powershell
[Environment]::SetEnvironmentVariable("HTTPS_PROXY", "http://proxy.entreprise.fr:8080", "User")
```

ou par le menu Démarrer : **« Modifier les variables d'environnement pour votre compte »**
(`rundll32 sysdm.cpl,EditEnvironmentVariables`). Éviter « Paramètres avancés du système », qui demande une élévation
et peut modifier les variables d'un autre compte.

Ne pas confondre avec le champ **Variables (--env)** de **Check User Path K6 → Options…** : ces valeurs sont passées à
k6 en `--env NOM=valeur`, donc lisibles **seulement par le script** (`__ENV.NOM`), pas comme variables du processus
k6. Elles servent pour `SAP_PASSWORD`, `BASE_URL_*`, `SAPGUI_MODE`… mais **pas pour le proxy** de k6, qui a sa propre
section **Proxy** dans les mêmes options (voir « Proxy d'entreprise », section 6). Elles valent pour
le Check User Path K6, Compare, **Lancer** et la corrélation. Le champ est découpé sur les espaces, sans guillemets
possibles : une valeur ne peut pas contenir d'espace.

Ces valeurs restent **en clair** à plusieurs endroits : dans le registre
(`HKEY_CURRENT_USER\Software\JavaSoft\Prefs\com\neotys\k6\gui`), dans l'onglet **Journal k6**, dans `result.json`
(champ `command`) et `k6.log` de chaque run « Lancer » (`%USERPROFILE%\.neotys\k6-results\…`), et dans `verify.sh` du
dossier de travail de la corrélation, que Claude Code peut lire. Ne pas y mettre de mot de passe de production ; vider
le champ après usage.

## 6. k6

Nécessaire pour Check User Path K6, Compare validation NL vs K6, **Lancer** (vue Runtime) et la corrélation avec
Claude. Les scripts générés ciblent **k6 v2.3** ou plus récent.

```powershell
winget install k6 --source winget      # PowerShell administrateur ; installe C:\Program Files\k6\k6.exe
# fermer et rouvrir PowerShell, puis :
k6 version
```

**Sans droits administrateur** (vérifié le 15/11/2026 avec k6 v2.4.0 ; le paquet winget est un MSI qui demande une
élévation, et winget n'utilise pas `HTTPS_PROXY`) : télécharger `k6-v<version>-windows-amd64.zip` depuis
<https://github.com/grafana/k6/releases>, contrôler son empreinte avec `k6-v<version>-checksums.txt`, extraire `k6.exe`
dans `%LOCALAPPDATA%\Programs\k6\` et ajouter ce dossier au `PATH` **utilisateur** :

```powershell
curl.exe -L --ssl-revoke-best-effort -x http://proxy:port -o k6.zip https://github.com/grafana/k6/releases/download/v2.4.0/k6-v2.4.0-windows-amd64.zip
(Get-FileHash k6.zip -Algorithm SHA256).Hash      # à comparer à k6-v2.4.0-checksums.txt
```

(`--ssl-revoke-best-effort` : derrière un proxy qui inspecte le TLS, curl échoue sinon avec `CRYPT_E_REVOCATION_OFFLINE`.)

Relancer ensuite NeoLoad. Ordre de recherche du binaire par le plugin :

1. le champ **Binaire k6** de **Check User Path K6 → Options…** (utilisé tel quel s'il est rempli, sans vérification) ;
2. la variable `K6_BINARY` (chemin complet de `k6.exe`) ;
3. `k6.exe` dans chaque dossier du `PATH` de NeoLoad ;
4. `C:\Program Files\k6\k6.exe`, `%USERPROFILE%\scoop\shims\k6.exe`, `%LOCALAPPDATA%\Microsoft\WinGet\Links\k6.exe` ;
5. en dernier recours `%USERPROFILE%\.neotys\k6-sapgui.exe`, puis `k6-sapgui-x86.exe`, puis les mêmes noms à côté du
   JAR du plugin (ce sont des k6 v2.3.0 complets). `k6-sapgui-x86.exe` est un binaire **32 bits**, à mémoire limitée :
   il ne convient pas à un tir HTTP chargé (Lancer). Sur un poste SAP, installer aussi k6 standard.

Quand le champ **Binaire k6** est vide, le chemin trouvé y est affiché ; il n'est enregistré qu'en cliquant **OK**, et
n'est plus recherché ensuite. Si k6 est déplacé, vider ou corriger le champ.

**Proxy d'entreprise** : k6 lit uniquement `HTTPS_PROXY`, `HTTP_PROXY` et `NO_PROXY` dans son environnement ; le proxy
système de Windows et les scripts PAC / WPAD ne sont pas utilisés. Demander l'adresse explicite du proxy
(`http://hote:port`). Un proxy authentifié n'est possible qu'en Basic ; un proxy NTLM / Kerberos demande un relais local
(Px, CNTLM…). Le proxy se règle dans **Check User Path K6 → Options… → Proxy** : soit un proxy des **Préférences de
NeoLoad** (Préférences → Proxy → Proxies list ; le mot de passe enregistré par NeoLoad est déchiffré par le plugin, sinon
demandé une fois par session), soit un **proxy k6** créé par **Gérer…** (hôte, port, utilisateur, mot de passe mémorisé
ou demandé, hôtes sans proxy comme `*.grdf.net`, case TLS pour Zscaler, bouton **Tester**). Ce choix vaut pour tous les
rejeux (Check User Path K6, Compare, Lancer, corrélation Claude, Playwright) et il est **exporté** dans
`config/proxy.env` (jamais le mot de passe) : les lanceurs `run.ps1` / `run.sh` du dossier exporté l'appliquent avant
`k6 run` (`.\run.ps1 scripts\x.js`, `$env:PROXY_PASSWORD` ou saisie masquée). Plus besoin de `HTTPS_PROXY` en variable
Windows pour k6 ; elle reste utile pour `winget`, `npm` et Claude Code (section 5).

**Lancer** (vue Runtime) démarre `k6 run` avec son API REST sur `localhost` (port libre choisi au hasard). « Arrêter »
et la durée max passent par cette API ; si k6 n'a pas fini 60 s après la demande, le plugin le tue (`teardown()` et
résumé perdus). Sous Windows, si l'appel à l'API échoue, k6 est tué immédiatement. Le tableau de bord web optionnel de
k6 est sur `http://localhost:5665` (port fixe) et k6 l'ouvre sur toutes les interfaces réseau (à vérifier) : au premier
lancement, Windows peut afficher l'alerte du Pare-feu pour `k6.exe` (refuser n'empêche pas l'accès local). Pour le
limiter à la machine, variable utilisateur persistante `K6_WEB_DASHBOARD_HOST=127.0.0.1`. Les résultats de chaque run
sont enregistrés dans `%USERPROFILE%\.neotys\k6-results\`.

Les commandes affichées dans l'onglet **Journal k6** commencent par `$ ` (à retirer) ; seuls les arguments contenant
une espace y sont entre apostrophes. Pour les rejouer dans PowerShell, préfixer par `&`
(`& 'C:\Program Files\k6\k6.exe' run …`) et mettre entre apostrophes toute valeur qui contient `$`, une virgule, `;`,
`&`, `@`, `(`, `{` ou un accent grave, par exemple `--env 'KAFKA_BROKERS=b1:9092,b2:9092'`.

## 7. SAP GUI (onglet K6 SAP)

Les parcours SAP GUI (actions `SapConnect`, `SapSetText`, `SapPress`…) se jouent avec un k6 qui contient l'extension
`xk6-sapgui` : elle pilote SAP GUI pour Windows par l'API **SAP GUI Scripting**, comme le générateur SAP de NeoLoad.

### 7.1 Choisir le bon binaire (32 ou 64 bits)

L'extension charge le composant COM `SapROTWr.SapROTWrapper` de SAP GUI dans son processus : le binaire doit avoir
le **même nombre de bits** que SAP GUI. Il n'y a qu'une édition de SAP GUI par poste :

| SAP GUI installé | `saplogon.exe` dans | Binaire à utiliser |
|---|---|---|
| 32 bits (SAP GUI 8.00 ou 8.10 édition 32 bits, ou l'ancien 7.70) | `C:\Program Files (x86)\SAP\FrontEnd\SAPgui\` | `dist\k6-sapgui-x86.exe` |
| 64 bits (SAP GUI 8.00 ou 8.10 édition 64 bits) | `C:\Program Files\SAP\FrontEnd\SAPGUI\` | `dist\k6-sapgui.exe` |

Test (à vérifier) : `New-Object -ComObject SapROTWr.SapROTWrapper` doit réussir dans un PowerShell **32 bits**
(`C:\Windows\SysWOW64\WindowsPowerShell\v1.0\powershell.exe`) pour `k6-sapgui-x86.exe`, ou dans le PowerShell
habituel (64 bits) pour `k6-sapgui.exe`.

### 7.2 Installer

Copier **un seul** des deux binaires, celui qui convient :

```powershell
New-Item -ItemType Directory -Force "$env:USERPROFILE\.neotys" | Out-Null
Copy-Item C:\outils\neoload-to-k6\dist\k6-sapgui-x86.exe "$env:USERPROFILE\.neotys\"   # ou k6-sapgui.exe (64 bits)
& "$env:USERPROFILE\.neotys\k6-sapgui-x86.exe" version    # doit lister k6/x/sapgui
```

Pour un script qui importe `k6/x/sapgui`, si le **Binaire k6** configuré ne contient pas l'extension, le plugin cherche
dans l'ordre : la variable Windows `K6_SAPGUI` (chemin complet, prioritaire : c'est le moyen d'imposer un binaire),
`%USERPROFILE%\.neotys\`, le dossier du JAR du plugin (`extlib\`), puis le `PATH` ; dans chaque dossier, `k6-sapgui.exe`
puis `k6-sapgui-x86.exe`. Chaque candidat est validé par `<exe> version`, qui vérifie l'extension mais **pas le nombre
de bits** : si les deux binaires sont dans le même dossier, le 64 bits est toujours pris. Quand ce binaire remplace le
Binaire k6, le **Journal k6** l'indique (« # Parcours SAP GUI : binaire k6 avec xk6-sapgui utilisé : … »).

Sur un poste sans k6 standard, ce binaire sert aussi de k6 pour tous les parcours, **à condition d'être dans
`%USERPROFILE%\.neotys\` ou à côté du JAR du plugin** (`K6_SAPGUI` et le `PATH` ne suffisent pas) ; sinon, indiquer
son chemin dans **Options… → Binaire k6**.

### 7.3 Préparer SAP GUI

- **Côté serveur SAP** (à demander à l'équipe Basis, pour le système de recette) : `sapgui/user_scripting = TRUE`
  (RZ11 pour l'effet immédiat **et** profil d'instance par RZ10, sinon le réglage est perdu au redémarrage ; se
  reconnecter ensuite). Vérifier aussi que `sapgui/user_scripting_force_notification` n'est pas à TRUE (la
  notification s'afficherait malgré les options du poste), que `sapgui/user_scripting_set_readonly` n'est pas à TRUE
  (scripting en lecture seule) et, si `sapgui/user_scripting_per_user = TRUE`, que l'utilisateur de test a
  l'autorisation S_SCR.
- **Côté poste** : Options SAP GUI → Accessibilité et scripting → Scripting : cocher **Activer le scripting**
  (*Enable scripting*), décocher **Notifier quand un script s'attache à SAP GUI** (*Notify when a script attaches to
  SAP GUI*) et **Notifier quand un script ouvre une connexion** (*Notify when a script opens a connection*), puis fermer
  et relancer SAP Logon. Si ces cases sont grisées, elles sont imposées par l'administrateur du poste.
- **SAP Logon** démarré, ou lancé par l'extension : elle prend la variable `SAPGUI_LOGON_EXE` si elle est définie (sans
  repli si le chemin est faux), sinon `C:\Program Files\SAP\FrontEnd\SAPGUI\saplogon.exe`, puis
  `C:\Program Files (x86)\SAP\FrontEnd\SAPgui\saplogon.exe`, et attend jusqu'à 90 s qu'il soit prêt. Avec
  `SAPGUI_ENGINE=control`, SAP Logon n'est pas utilisé.
- NeoLoad et SAP Logon dans **la même session Windows, au même niveau de droits** (pas d'administrateur d'un seul côté).

### 7.4 Jouer un parcours SAP

Dans NeoLoad : onglet **K6 SAP**, choisir le parcours, **Actions K6 ▾ → Check User Path K6**. Chaque action SAP
apparaît avec ✔/✖, sa durée, la transaction en cours et l'erreur éventuelle.

**Sous Windows, le Check User Path K6 pilote réellement SAP.** Pour vérifier d'abord le déroulé sans rien envoyer,
mettre `SAPGUI_MODE=simulate` dans **Options… → Variables (--env)**, puis l'enlever pour le vrai rejeu. Pour le premier
rejeu réel : un SAP de recette, 1 utilisateur virtuel.

Variables utiles, dans **Options… → Variables (--env)** (sans espace dans les valeurs) :

| Variable | Rôle |
|---|---|
| `SAP_PASSWORD=…` | Mot de passe de **tous** les champs `GuiPasswordField` (chiffré dans NeoLoad, jamais copié dans le script). S'il est vide, le script lit la colonne mot de passe (`password`, `passwd`, `pwd`, `mdp`, `mot de passe`) de la variable fichier dont une autre colonne est déjà utilisée par les actions SAP (ex. `${Credentials.username}`). S'il est renseigné, il remplace cette colonne pour **tous** les utilisateurs virtuels : le retirer avant un tir avec plusieurs comptes (**Lancer** utilise les mêmes variables). |
| `SAP_<CHAMP>=…` | Autres valeurs chiffrées dans NeoLoad (nom indiqué sous l'arbre de l'onglet K6 SAP, ex. `SAP_BTCH2170_USERNAME`) |
| `SAP_CONNECTION=…` | Remplace la chaîne de connexion SAP Logon enregistrée (`SAP_CONNECTION_2`, `_3`… si le parcours ouvre plusieurs connexions distinctes) |
| `SAPGUI_MODE=simulate` | Simulation : aucune action envoyée à SAP |
| `SAPGUI_SCREENSHOT_DIR=C:\temp\sap` | Capture PNG de la fenêtre SAP à chaque action en erreur |
| `SAPGUI_ENGINE=control` | Moteur de scripting dans le processus (`SapGui.ScriptingCtrl.1`) au lieu du SAP Logon en cours |
| `SAPGUI_LOGON_EXE=…` | Chemin de `saplogon.exe` s'il n'est pas à l'emplacement standard (chemin sans espace dans ce champ, sinon en variable Windows) |

En ligne de commande, mettre les valeurs entre apostrophes (PowerShell interprète `$`, `;`, `&`… d'un mot de passe) :

```powershell
& "$env:USERPROFILE\.neotys\k6-sapgui-x86.exe" run --env SAPGUI_MODE=simulate scripts\mon-parcours.js
& "$env:USERPROFILE\.neotys\k6-sapgui-x86.exe" run --env 'SAP_PASSWORD=…' scripts\mon-parcours.js
```

SAP GUI est une application graphique gourmande : comme pour un générateur NeoLoad SAP, prévoir quelques dizaines
d'utilisateurs virtuels par poste au plus.

## 8. Kafka et SQL

### Kafka

Les parcours Kafka importent `k6/x/kafka`, qui n'existe que dans un k6 construit avec xk6-kafka. Ce binaire n'est
**pas** recherché automatiquement : l'indiquer dans **Options… → Binaire k6**. Deux possibilités, à vérifier sous
Windows :

- binaire prêt à l'emploi publié par le projet xk6-kafka (<https://github.com/mostafa/xk6-kafka/releases>, archive
  `windows_amd64`, construite sur k6 v2) : l'extraire (`tar -xzf …`) ;
- le construire : Go, xk6 et un compilateur C pour CGO :

  ```powershell
  winget install GoLang.Go
  winget install MSYS2.MSYS2      # puis, dans le terminal MSYS2 UCRT64 : pacman -S mingw-w64-ucrt-x86_64-gcc
  # fermer et rouvrir PowerShell
  go install go.k6.io/xk6/cmd/xk6@latest
  $env:PATH = "C:\msys64\ucrt64\bin;$env:USERPROFILE\go\bin;$env:PATH"
  $env:CGO_ENABLED = "1"
  xk6 build v2.3.0 --with github.com/mostafa/xk6-kafka/v2@v2.2.0 --output C:\outils\k6-kafka.exe
  ```

  `xk6-kafka v2.1.0` (cité ailleurs dans la documentation du projet) dépend de k6 v1 : construit sans version, il donne
  un k6 v1.x et non le k6 v2.3 visé par les scripts.

Variables du script : `KAFKA_BROKERS` (liste `hôte:port` séparée par des virgules), `KAFKA_SASL_USERNAME`,
`KAFKA_SASL_PASSWORD` (jamais copié), `KAFKA_CA_PEM` (**chemin** du fichier PEM de l'autorité, exporté du truststore
JKS avec `keytool -exportcert -rfc -keystore <truststore.jks> -alias <alias> -file C:\outils\kafka-ca.pem`),
`KAFKA_TLS_INSECURE=true`, `SCHEMA_REGISTRY_URL`, `SCHEMA_REGISTRY_USERNAME`, `SCHEMA_REGISTRY_PASSWORD`. Avec
plusieurs listes de brokers ou plusieurs schema registries, les variables sont suffixées (`KAFKA_BROKERS_1`,
`KAFKA_BROKERS_2`, `SCHEMA_REGISTRY_URL_2`…) : les noms exacts figurent dans le nœud « Configuration Kafka » de l'onglet
K6 Kafka.

Limite Windows : la librdkafka embarquée par xk6-kafka n'a pas le support GSSAPI / Kerberos sous Windows. Les actions
en `SASL_SSL` + `PLAIN` / `SCRAM` fonctionnent ; `GSSAPI` demande un k6 Kafka sous Linux (WSL ou machine Linux).

### SQL

Au premier lancement, k6 v2 fait construire et télécharge un binaire qui contient xk6-sql et le driver
(« Automatic extension resolution is enabled… »), par le service de Grafana `https://ingest.k6.io`. Ce domaine doit
être joignable directement ou par le proxy (`HTTPS_PROXY` en variable Windows, section 6). En cas d'échec, k6 affiche
« Failed to provision a k6 binary with required dependencies » : construire alors un binaire avec
`xk6 build v2.3.0 --with github.com/grafana/xk6-sql@latest --with github.com/grafana/xk6-sql-driver-postgres@latest` et
l'indiquer dans **Options… → Binaire k6**.

Identifiants, par connexion NeoLoad : `DB_<CONNEXION>_USER` (prérempli depuis NeoLoad), `DB_<CONNEXION>_PASSWORD`
(jamais copié) et `DB_<CONNEXION>_DSN` (déduite de l'URL JDBC). `<CONNEXION>` est le nom de la connexion en majuscules,
chaque suite de caractères autres que A-Z et 0-9 remplacée par `_` (ex. « mac-db » → `DB_MAC_DB_PASSWORD`) ; le nom
exact figure dans le nœud « Identifiants » de l'onglet K6 SQL. Drivers reconnus : PostgreSQL, MySQL / MariaDB, SQL
Server, ClickHouse, SQLite. Oracle et DB2 n'ont pas de driver xk6-sql : ces parcours ne sont pas jouables tels quels.

Le `README.md` généré à côté des scripts donne des commandes en syntaxe Linux / macOS (`./k6`, `\` en fin de ligne,
`VAR=… commande`) : sous PowerShell, utiliser `.\k6.exe`, une seule ligne (ou l'accent grave `` ` ``) et
`$env:VAR = "…"`.

## 9. Playwright

Nécessaire pour **Actions Playwright ▾ → Check User Path Playwright** et pour jouer un projet Playwright exporté.

```powershell
winget install OpenJS.NodeJS.LTS      # PowerShell administrateur
```

Puis **relancer NeoLoad** pour qu'il voie le nouveau `PATH`.

### 9.1 Sans Node.js ni droits administrateur (vérifié sur le poste GRDF, 15/11/2026)

Sur le poste GRDF, Node.js n'est pas installé et le proxy Zscaler bloque `nodejs.org` et le serveur de navigateurs de
Playwright (« bloqué conformément à la politique de sécurité GRDF »). NeoLoad 2026.2 embarque déjà ce qu'il faut : son
pilote Playwright (`lib\driver-bundle-1.60.0.jar`) contient `node.exe` (Node 24, signé OpenJS Foundation) et
`playwright-core`, et `browsers\` contient Chromium. Le script suivant prépare le runtime du plugin à partir de NeoLoad ;
seuls `@playwright/test` et `playwright` (même version, environ 1 Mo) sont téléchargés depuis `registry.npmjs.org`, que
le proxy autorise, avec contrôle de leur empreinte :

```powershell
powershell -ExecutionPolicy Bypass -File tools\playwright-runtime\setup-from-neoload.ps1 -Proxy http://10.146.229.176:80
```

Le plugin trouve ensuite seul ce runtime : sans npm, il lance `<runtime>\node\node.exe node_modules\@playwright\test\cli.js`
et pointe `PLAYWRIGHT_BROWSERS_PATH` vers `<NeoLoad>\browsers` (si la révision de Chromium correspond à la version du
runtime). Le proxy passe par `HTTPS_PROXY` / `NO_PROXY` (variables Windows, section 5), repris par le navigateur et par
les requêtes du mode API (`NL_PROXY` / `NL_NO_PROXY` pour les surcharger). Les options affichent « Node sans npm ».
Après une mise à jour de NeoLoad (autre version du pilote), relancer le script.

**npm** : si le champ **npm** des options de la fenêtre est rempli, le rejeu l'utilise tel quel, sans vérification ni
repli : y saisir le chemin complet de **`npm.cmd`** (ex. `C:\Program Files\nodejs\npm.cmd`, sans `%APPDATA%`, ni `npm`
sans extension, ni `npm.ps1`), ou le laisser vide. S'il est vide, le plugin cherche `npm.cmd` / `npm.exe` dans chaque
dossier du `PATH`, puis `C:\Program Files\nodejs\npm.cmd`, puis `%APPDATA%\npm\npm.cmd`. La ligne « npm détecté » des
options donne le résultat de cette recherche automatique. nvm-windows, Volta, fnm ou scoop ne sont pas détectés hors
`PATH`.

Au premier rejeu, le plugin installe `@playwright/test` (^1.56) dans `%USERPROFILE%\.neotys\playwright-runtime` et
Chromium dans `%LOCALAPPDATA%\ms-playwright` (environ 300 Mo ; délais 10 et 15 min). Derrière un proxy :

```powershell
npm config set proxy http://proxy.entreprise.fr:8080
npm config set https-proxy http://proxy.entreprise.fr:8080
[Environment]::SetEnvironmentVariable("HTTPS_PROXY", "http://proxy.entreprise.fr:8080", "User")   # téléchargement de Chromium
```

Si le proxy inspecte le TLS (certificat d'entreprise), npm et le téléchargement de Chromium échouent avec
« self-signed certificate in certificate chain » : exporter l'autorité de l'entreprise en PEM, puis

```powershell
npm config set cafile C:\certs\ca-entreprise.pem
[Environment]::SetEnvironmentVariable("NODE_EXTRA_CA_CERTS", "C:\certs\ca-entreprise.pem", "User")
```

et relancer NeoLoad. Si Chromium a été supprimé de `%LOCALAPPDATA%\ms-playwright`, supprimer aussi
`%USERPROFILE%\.neotys\playwright-runtime\.chromium-installed` pour qu'il soit réinstallé.

Les variables de la fenêtre (`NL_PASSWORD`, `BASE_URL_*`, `NL_<VARIABLE>`) ne servent qu'au rejeu, pas à
l'installation. Le champ est découpé sur les espaces (pas d'espace dans une valeur) et mémorisé **en clair** dans le
registre (clé `pw.env`) : ne pas y laisser de mot de passe de production.

La fenêtre n'a pas de bouton Arrêter et la fermer n'arrête pas le rejeu : en mode navigateur, une attente peut durer
10 min (option **Attente max**) et le test 4 h. Pour interrompre un rejeu :

```powershell
Get-CimInstance Win32_Process -Filter "Name='node.exe'" | Where-Object CommandLine -like '*playwright*' | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
```

Ne pas relancer un rejeu du même parcours avant la fin du précédent. Chaque rejeu ajoute un dossier dans
`%USERPROFILE%\.neotys\playwright-runtime\runs\` : le purger de temps en temps.

Projet exporté, dans PowerShell :

```powershell
cd C:\chemin\projet-playwright
npm.cmd install
npx.cmd playwright install chromium
$env:NL_PASSWORD = "…"; npx.cmd playwright test
```

(`npm.cmd` / `npx.cmd` évitent le refus de `npm.ps1` / `npx.ps1` par la stratégie d'exécution de PowerShell ; sinon
`Set-ExecutionPolicy -Scope CurrentUser RemoteSigned`.)

## 10. Claude Code : corrélation et analyse des résultats

Utilisé par **Créer le script k6 avec Claude (corrélation)** (clic droit sur un parcours ou menu **Actions K6 ▾**),
**Outils → Analyser les résultats avec Claude...** et le bouton **Analyse IA** de l'onglet K6 de Results. L'analyse
des résultats n'utilise que Claude Code (pas d'Ollama ni de clé d'API).

1. Installer **Git for Windows** (`winget install Git.Git --scope user`) : l'outil Bash de Claude Code en a besoin, et
   c'est lui qui exécute `sh verify.sh` pendant la corrélation. Définir aussi, en variable persistante, le chemin de
   Git Bash (Claude Code le demande si Git n'est pas à l'emplacement standard) :

   ```powershell
   [Environment]::SetEnvironmentVariable("CLAUDE_CODE_GIT_BASH_PATH", "$env:LOCALAPPDATA\Programs\Git\bin\bash.exe", "User")   # installation --scope user ; sinon C:\Program Files\Git\bin\bash.exe
   ```

2. Installer Claude Code avec l'**installateur natif** (recommandé : `claude.exe`, lancé sans `cmd /c`) :

   ```powershell
   irm https://claude.ai/install.ps1 | iex
   ```

   Il installe `%USERPROFILE%\.local\bin\claude.exe` mais ne modifie pas le `PATH`. Le plugin le trouve à cet endroit
   même sans `PATH` ; pour l'utiliser dans un terminal :

   ```powershell
   [Environment]::SetEnvironmentVariable('PATH', [Environment]::GetEnvironmentVariable('PATH','User') + ";$env:USERPROFILE\.local\bin", 'User')
   ```

3. Rouvrir PowerShell, lancer `claude` une fois et se connecter au compte de l'entreprise.
4. Proxy, Bedrock, Vertex ou Foundry : les mettre dans la section `env` de `%USERPROFILE%\.claude\settings.json`, que
   Claude Code lit lui-même, ou en variables Windows persistantes (section 5). Relancer NeoLoad.

Le plugin cherche `claude` dans cet ordre et retient **le premier fichier trouvé**, même s'il ne répond pas :

1. le chemin saisi dans le champ **Claude Code** de la fenêtre de corrélation (chemin complet : `%APPDATA%` n'y est pas
   développé) — **seulement pour la corrélation**, l'analyse des résultats ne le lit pas ;
2. la variable `CLAUDE_CODE_PATH` (chemin complet du fichier) ;
3. `claude.exe` puis `claude.cmd` dans chaque dossier du `PATH` ;
4. `%USERPROFILE%\.local\bin\claude.exe`, `%APPDATA%\npm\claude.cmd`, `%LOCALAPPDATA%\Programs\claude\claude.exe`.

Pièges :

- si Claude Code a d'abord été installé par npm, le `claude.cmd` de `%APPDATA%\npm` (dans le `PATH`) passe avant le
  `claude.exe` natif : désinstaller l'ancien (`npm uninstall -g @anthropic-ai/claude-code`) ou définir
  `CLAUDE_CODE_PATH` sur `claude.exe` ;
- l'application **Claude Desktop** peut installer un `Claude.exe` dans `%LOCALAPPDATA%\Microsoft\WindowsApps` (dans le
  `PATH`) : si elle est installée, définir `CLAUDE_CODE_PATH` sur le `claude.exe` de Claude Code pour que le plugin ne
  lance pas l'application de bureau ;
- avec un `claude.cmd` dont le chemin contient un espace (profil « Jean Dupont »…), la corrélation échoue dès son
  lancement (« 'C:\Users\Jean' n'est pas reconnu… »), alors que **Tester** affiche ✔ et que l'analyse fonctionne :
  `cmd /c` retire les guillemets du chemin quand d'autres arguments sont aussi entre guillemets. Utiliser `claude.exe` ;
- un fichier qui ne répond pas à `--version` donne « ✖ <chemin> ne répond pas à --version » dans la fenêtre de
  corrélation.

**Corrélation** : elle travaille dans `%TEMP%\neoload-k6-claude\<parcours>\` (chaque suite de caractères autres que
lettres, chiffres, `.`, `_` et `-` y devient `_`). Ce dossier est **vidé** à chaque nouvelle corrélation du même
parcours : enregistrer le script corrélé (**Enregistrer le script…**) avant de relancer. `verify.sh` y appelle le Java
de NeoLoad et le JAR du plugin : après une mise à jour, relancer une corrélation plutôt que réutiliser un ancien
dossier. Les données envoyées à Claude sont celles de ce dossier. Le masquage (case cochée par défaut) ne porte que sur
`enregistrement\` : le script k6 contient les corps de requête enregistrés **en clair**, et `verify.sh` les variables
**--env** des options. Seul `k6\data\` est interdit en lecture. Avant de lancer, retirer les mots de passe des
**--env**, vérifier le script, et vérifier que ces données peuvent être envoyées.

**Analyse des résultats** : **Outils → Analyser les résultats avec Claude...** propose les dossiers
`<projet>\results\result_<uuid>\` qui contiennent `summary\index_files\summary.html` (rapports HTML à générer dans
NeoLoad). Le bouton **Analyse IA** de l'onglet K6 de Results envoie le run k6 sélectionné (`%USERPROFILE%\.neotys\k6-results\`)
et n'a pas besoin de ces rapports. Les deux ouvrent une page sur `http://127.0.0.1:8686` (8687 à 8695 si le port est
pris). La page charge des bibliothèques depuis `cdn.jsdelivr.net` : le navigateur doit pouvoir y accéder. Si le
navigateur ne s'ouvre pas tout seul, ouvrir l'adresse à la main. L'analyse envoie à Claude Code les statistiques, URL
et messages d'erreur du test.

## 11. Ligne de commande (CLI)

La CLI convertit un projet sans NeoLoad. Elle demande un Java 21 ou plus récent :

```powershell
winget install EclipseAdoptium.Temurin.21.JRE      # PowerShell administrateur, puis rouvrir PowerShell
java -jar C:\outils\neoload-to-k6\dist\neoload-k6-cli.jar --project "C:\projets\SMK" --output C:\k6-export
java -jar C:\outils\neoload-to-k6\dist\neoload-k6-cli.jar --project "C:\projets\SMK\SMK.nlp" --output C:\k6-export --user-path "CDT01 - Navigation" --verbose
```

Le Java embarqué par NeoLoad convient aussi ; son emplacement exact sous Windows est à vérifier :
`Get-ChildItem "C:\Program Files\NeoLoad 2026.2" -Recurse -Filter java.exe`.

Options :

- `-p/--project` : dossier du projet, fichier `.nlp`, dossier YAML as-code, ou dossier parent (le premier sous-dossier
  projet par ordre alphabétique est alors pris) ; pas `config.zip` lui-même ; défaut : dossier courant ;
- `-o/--output` (défaut `.\k6-export`) ;
- `-u/--user-path` (répétable ; nom exact, sensible à la casse ; absent = tous) ;
- `-s/--scenario` (inconnu = premier scénario, sans avertissement) ;
- `--no-helpers` (`lib\helpers.js` est quand même écrit si un script en a besoin), `--no-readme`, `-v/--verbose` ;
- `--base-url` est accepté mais **sans effet** pour l'instant : surcharger les serveurs au lancement avec
  `k6 run --env BASE_URL_<SERVEUR>=https://…`.

Code de retour 1 si aucun parcours n'est converti (nom mal tapé, par exemple un tiret « – » au lieu de « - ») ou en
cas d'erreur. Avec plusieurs `-u`, un nom mal tapé est ignoré sans message et le code reste 0 : vérifier
« User Paths converted: N » dans le résumé. Ne pas terminer un chemin entre guillemets par `\`
(`"C:\projets\SMK\"` absorbe les arguments suivants).

**Custom Action** (`neoload-k6-action.jar`) : **ne pas l'installer en l'état.** Elle est compilée contre une API
minimale propre au projet (`neoload-k6-action\stubs`), incompatible avec la vraie API des actions personnalisées de
NeoLoad 2026.2 (`AbstractMethodError` au chargement). Pour convertir un projet, utiliser la CLI ou
**Outils → Exporter vers K6...**.

## 12. Compiler depuis les sources

Seulement pour modifier le plugin ; sinon les JAR de `dist\` suffisent.

1. Outils : **JDK 21 complet** (le Java de NeoLoad n'a pas de compilateur), Git :

   ```powershell
   winget install EclipseAdoptium.Temurin.21.JDK      # PowerShell administrateur
   winget install Git.Git --scope user
   ```

2. Configuration Gradle de l'utilisateur, `%USERPROFILE%\.gradle\gradle.properties` (barres obliques, ou antislashs
   doublés : un antislash simple est supprimé dans un fichier `.properties`) :

   ```properties
   org.gradle.java.home=C:/Program Files/Eclipse Adoptium/jdk-21.0.x.y-hotspot
   # Proxy : Gradle n'utilise pas HTTPS_PROXY
   systemProp.http.proxyHost=proxy.entreprise.fr
   systemProp.http.proxyPort=8080
   systemProp.https.proxyHost=proxy.entreprise.fr
   systemProp.https.proxyPort=8080
   systemProp.http.nonProxyHosts=localhost|127.0.0.1
   ```

   Derrière un proxy qui inspecte le TLS (Zscaler), ajouter `systemProp.javax.net.ssl.trustStoreType=Windows-ROOT` :
   Gradle utilise alors les autorités de confiance de Windows, sans toucher au `cacerts` du JDK (vérifié). Si un
   IDE JetBrains est installé, son dossier `jbr` peut servir de JDK 21 à condition d'être un Java 21 (lire son
   fichier `release`).

   Hôtes à autoriser : `services.gradle.org`, puis `github.com` et `release-assets.githubusercontent.com` (la
   distribution Gradle 8.10 y est redirigée ; téléchargée une fois), `plugins.gradle.org` et
   `plugins-artifacts.gradle.org` (plugins Kotlin et Shadow), `repo.maven.apache.org`, `oss.sonatype.org` (dépôt déclaré
   dans `build.gradle.kts`). Si le proxy inspecte le TLS (« PKIX path building failed »), importer l'autorité de
   l'entreprise dans le `cacerts` du JDK (`keytool -importcert`). Si `%USERPROFILE%` est sur un lecteur réseau, définir
   `GRADLE_USER_HOME` sur un disque local.

3. Compiler et tester, à la racine du dépôt :

   ```powershell
   .\gradlew.bat :neoload-k6-core:test :neoload-k6-cli:shadowJar :neoload-k6-gui:shadowJar :neoload-k6-action:shadowJar
   ```

   Ne copier les JAR dans `dist\` qu'après « BUILD SUCCESSFUL » :

   ```powershell
   Copy-Item neoload-k6-gui\build\libs\neoload-k6-gui-1.0.0.jar dist\neoload-k6-gui.jar
   Copy-Item neoload-k6-cli\build\libs\neoload-k6-cli-1.0.0-all.jar dist\neoload-k6-cli.jar
   Copy-Item neoload-k6-action\build\libs\neoload-k6-action-1.0.0-all.jar dist\neoload-k6-action.jar
   ```

   Sans fichier utilisateur, passer le JDK en argument, **entre guillemets** (PowerShell coupe sinon l'argument au
   premier point) : `.\gradlew.bat "-Dorg.gradle.java.home=C:\Program Files\Eclipse Adoptium\jdk-21…" …`.

   Tests : `ClaudeCorrelationTest` est sauté sous Windows ; les tests qui jouent k6 sont sautés si aucun k6 n'est
   trouvé (un `k6-sapgui*.exe` dans `%USERPROFILE%\.neotys\` compte comme k6). Si npm est trouvé,
   `PlaywrightGeneratorTest` installe réellement `@playwright/test` et Chromium dans
   `%USERPROFILE%\.neotys\playwright-runtime` (proxy npm nécessaire). Si `K6_SAPGUI` est défini, `SapGeneratorTest`
   joue un parcours SAP avec ce binaire, en simulation. Pour voir tous les échecs : `.\gradlew.bat :neoload-k6-core:test --continue`.

4. Fins de ligne : `.gitattributes` impose LF pour les sources (les tests comparent des chaînes multilignes) ;
   `gradlew.bat` reste en CRLF. Ne pas forcer `core.autocrlf` sur ce dépôt.

5. NeoLoad réécrit le `.nlp` des projets qu'il ouvre : avant de committer,
   `git checkout -- example/neoload-native-project/K6_Demo/K6_Demo.nlp`.

**Reconstruire k6-sapgui** (Go ≥ 1.26 ; hôtes `proxy.golang.org`, `sum.golang.org`) :

```powershell
winget install GoLang.Go
# fermer et rouvrir PowerShell
go install go.k6.io/xk6/cmd/xk6@latest
xk6 build v2.3.0 --with github.com/jabranemohamed/neoload-to-k6/xk6-sapgui=./xk6-sapgui --output dist\k6-sapgui.exe
```

xk6 refuse la cible 32 bits ; pour `k6-sapgui-x86.exe`, voir `xk6-sapgui\README.md` (programme `main` de quelques
lignes compilé avec `GOARCH=386`).

## 13. Mettre à jour, désinstaller

**Mettre à jour** :

1. Fermer NeoLoad.
2. `git pull` (si NeoLoad a ouvert le projet de démonstration du dépôt, d'abord
   `git checkout -- example/neoload-native-project/K6_Demo/K6_Demo.nlp`), ou nouvelle archive + `Unblock-File`.
3. Recopier `dist\neoload-k6-gui.jar` dans `extlib\` (PowerShell administrateur).
4. Pour SAP, recopier **uniquement** le binaire choisi en 7.1, là où il était (`%USERPROFILE%\.neotys\` ou à côté du JAR).
5. Relancer NeoLoad. La ligne `-javaagent` ne change pas.

**Désinstaller** :

1. Fermer NeoLoad ; retirer la ligne `-javaagent:…neoload-k6-gui.jar` de `NeoLoadGUI.vmoptions` (Bloc-notes
   administrateur) **avant** de supprimer `extlib\neoload-k6-gui.jar` (sinon NeoLoad ne démarre plus).
2. Données du plugin, si on ne les garde pas :

   ```powershell
   Remove-Item -Recurse -Force "$env:USERPROFILE\.neotys\neoload-k6-*", "$env:USERPROFILE\.neotys\k6-results", "$env:USERPROFILE\.neotys\playwright-runtime", "$env:USERPROFILE\.neotys\k6-sapgui*.exe"
   Remove-Item -Recurse -Force "$env:TEMP\neoload-k6-*"
   Remove-Item -Recurse -Force "HKCU:\Software\JavaSoft\Prefs\com\neotys\k6"
   Remove-Item -Recurse -Force "$env:LOCALAPPDATA\ms-playwright"      # Chromium de Playwright, s'il ne sert pas ailleurs
   ```

   `%USERPROFILE%\.neotys\` peut contenir d'autres fichiers NeoLoad : ne supprimer que ceux listés.

## 14. Emplacements des fichiers

| Élément | Emplacement |
|---|---|
| Plugin | `<NeoLoad>\extlib\neoload-k6-gui.jar` + ligne `-javaagent` de `<NeoLoad>\bin\NeoLoadGUI.vmoptions` |
| Journal du plugin | `%USERPROFILE%\.neotys\neoload-k6-plugin.log` (UTF-8, jamais vidé) |
| Binaire k6 SAP | `%USERPROFILE%\.neotys\k6-sapgui-x86.exe` ou `k6-sapgui.exe` (ou à côté du JAR, ou `K6_SAPGUI`) |
| Résultats des runs « Lancer » | `%USERPROFILE%\.neotys\k6-results\<dossier du projet>\<date>_<scénario>\` |
| Runtime Playwright | `%USERPROFILE%\.neotys\playwright-runtime\` (rejeux dans `runs\`) ; Chromium dans `%LOCALAPPDATA%\ms-playwright\` |
| Dossiers de travail | `%TEMP%\neoload-k6-check\`, `neoload-k6-compare\`, `neoload-k6-run\`, `neoload-k6-claude\` |
| Préférences (options, chemins) | Registre `HKEY_CURRENT_USER\Software\JavaSoft\Prefs\com\neotys\k6\gui` ; Java y encode les noms (majuscule précédée de `/` : `k6Binary` apparaît comme `k6/Binary`) : modifier les options par **Options…** plutôt que dans regedit |
| Canal de debug | `%USERPROFILE%\.neotys\neoload-k6-cmd.request` → `neoload-k6-capture.png`, `neoload-k6-dump.txt` |
| Exports par défaut (Results) | `%USERPROFILE%\k6-<id>.html`, `%USERPROFILE%\k6-<id>-valeurs.csv` |

## 15. Dépannage

| Symptôme | Cause probable | Solution |
|---|---|---|
| Aucun menu ni onglet K6, pas de nouvelle ligne « Agent premain() called » dans le journal | Ligne `-javaagent` absente ou ajoutée dans un autre `.vmoptions` | Vérifier avec `Select-String` (4.2) ; chemin absolu, sur une ligne seule, en fin de fichier |
| NeoLoad ne s'ouvre plus du tout après l'ajout de la ligne (ou après suppression du JAR) | Chemin du JAR faux, JAR absent, guillemets, faute dans `-javaagent:` : la JVM refuse de démarrer | Corriger le chemin dans `NeoLoadGUI.vmoptions` (Bloc-notes administrateur) ou retirer la ligne |
| NeoLoad ne s'ouvre plus, `UnsupportedClassVersionError` | NeoLoad tourne sur un Java plus ancien que 21 | NeoLoad 2025.3 ou 2026.x ; sinon retirer la ligne `-javaagent` |
| Journal avec « ❌ All injection attempts failed » | Fenêtre NeoLoad affichée après plus d'une minute (journal : « NeoLoad frame not found yet »), ou menu Outils / Tools introuvable (journal : « 'Outils' menu not found », NeoLoad dans une autre langue) | Relancer NeoLoad ; dans le second cas, passer NeoLoad en français ou en anglais |
| Copie du JAR refusée | NeoLoad ouvert (fichier verrouillé) ou pas de droits administrateur | Fermer NeoLoad ; PowerShell administrateur |
| Les onglets montrent un autre projet | Titre `MonProjet*` (non enregistré) ou `.nlp` nommé autrement : repli sur le premier projet récent | Ctrl+S puis **Actualiser** (section 4.4) |
| « Aucun projet NeoLoad détecté » | Projet absent des projets récents de NeoLoad | Ouvrir le projet par Fichier → Ouvrir ; l'export permet de choisir le dossier |
| L'aperçu ne change pas | Projet non enregistré | Ctrl+S dans NeoLoad, ou **Actualiser** |
| « Binaire k6 introuvable » | k6 absent du `PATH` vu par NeoLoad | `winget install k6 --source winget`, relancer NeoLoad, ou renseigner **Options… → Binaire k6** |
| `CreateProcess error=2` au lancement de k6 | Chemin **Binaire k6** mémorisé qui n'existe plus | Vider ou corriger le champ |
| « Ce parcours pilote SAP GUI : il faut le binaire k6-sapgui » | Binaire SAP absent, ou présent mais qui ne démarre pas (antivirus, SmartScreen, AppLocker / WDAC, fichier non débloqué) : il est écarté si `<exe> version` échoue | Section 7.2 ; tester `& "$env:USERPROFILE\.neotys\k6-sapgui-x86.exe" version`, `Unblock-File`, faire autoriser le binaire |
| SAP : « SapROTWr.SapROTWrapper: … (SAP GUI for Windows installed?) » | Binaire 64 bits avec SAP GUI 32 bits (ou l'inverse), ou SAP GUI absent | Prendre `k6-sapgui-x86.exe` ou `k6-sapgui.exe` selon 7.1 (un seul des deux) |
| SAP : « GetScriptingEngine: … (scripting disabled in SAP GUI options?) » | Scripting désactivé dans les options de SAP GUI | Autoriser le scripting (7.3) |
| SAP : « SAP Logon is not running and saplogon.exe was not found (set SAPGUI_LOGON_EXE) » ou « start … » | SAP Logon fermé et installé ailleurs, ou `SAPGUI_LOGON_EXE` faux | Lancer SAP Logon avant, ou définir `SAPGUI_LOGON_EXE` |
| SAP : « SAP Logon did not register in the ROT within 90 s » | SAP Logon pas visible du processus k6 : NeoLoad lancé en administrateur et SAP Logon non (ou l'inverse), démarrage très lent | Même niveau de droits ; ouvrir SAP Logon avant de lancer |
| SAP : chaque utilisateur virtuel attend | Notification de scripting de SAP GUI (option du poste, ou `sapgui/user_scripting_force_notification` côté serveur) | Décocher les notifications (7.3) |
| k6 ne passe pas le proxy | `HTTPS_PROXY` mis dans **--env**, ou proxy PAC / NTLM | Variable Windows persistante, proxy explicite (section 6), relancer NeoLoad |
| « Failed to provision a k6 binary with required dependencies » | `ingest.k6.io` inaccessible (parcours SQL) ou extension non officielle (Kafka, SAP) | Section 8 ; pour SAP, section 7.2 |
| « Node.js / npm introuvable » | Node installé après le lancement de NeoLoad, ou hors `PATH` | Relancer NeoLoad ; renseigner `npm.cmd` dans les options Playwright |
| « n'est pas une application Win32 valide » (error=193) | Fichier `npm` sans extension (ou `npm.ps1`) choisi dans le champ npm | Choisir `npm.cmd` |
| « self-signed certificate in certificate chain » | Proxy qui inspecte le TLS | `npm config set cafile`, `NODE_EXTRA_CA_CERTS` (section 9) |
| Corrélation : « 'C:\Users\Jean' n'est pas reconnu… » | `claude.cmd` dans un chemin avec espace | Installateur natif (`claude.exe`) |
| Claude Code introuvable pour l'analyse des résultats | Chemin saisi seulement dans la fenêtre de corrélation | Variable persistante `CLAUDE_CODE_PATH` (chemin du fichier) |
| L'application Claude Desktop s'ouvre au lieu de Claude Code | `Claude.exe` de Claude Desktop trouvé dans le `PATH` | `CLAUDE_CODE_PATH` sur le `claude.exe` de Claude Code |
| Page d'analyse : aucune réponse, puis « Erreur : marked is not defined » | `cdn.jsdelivr.net` bloqué | Autoriser ce domaine (navigateur, proxy) : la page n'a pas d'affichage de secours |
| Accents illisibles dans le CSV « Valeurs » ouvert par Excel | CSV en UTF-8 sans BOM | Excel → Données → À partir d'un fichier texte/CSV → UTF-8 |
| Valeur `--env` tronquée | Espace dans la valeur | Pas d'espace ; chemins courts ou variables Windows |
| Commande du canal de debug sans effet ou accents abîmés | Fichier écrit en ANSI | `Set-Content -Encoding utf8 "$env:USERPROFILE\.neotys\neoload-k6-cmd.request" "tab-sap"` |

Le canal de debug (`%USERPROFILE%\.neotys\neoload-k6-cmd.request`, une commande par ligne, relu toutes les 2 s) et la
commande `capture` (image de la fenêtre NeoLoad dans `neoload-k6-capture.png`) aident à diagnostiquer sans piloter
l'écran ; la liste des commandes est dans `CLAUDE.md`. Fermer le fichier dans l'éditeur après l'avoir écrit : s'il
ne peut pas être supprimé, la commande est rejouée toutes les 2 s.

## 16. Points non encore vérifiés sous Windows

**Vérifié le 15/11/2026** (Windows 11, NeoLoad 2026.2 en français dans `%LOCALAPPDATA%\Programs\NeoLoad 2026.2`) :
ligne `-javaagent` sans guillemets avec un chemin contenant des espaces ; `bin\NeoLoadGUI.vmoptions` ; Java embarqué
`jre\bin\java.exe` (OpenJDK 21.0.11 ; son `javac.exe` ne fonctionne pas, module `jdk.compiler` absent) ; menu Outils ;
onglets de Conception, d'Exécution et de Résultats (les deux derniers après correction : en français, les onglets de
NeoLoad s'appellent « Surveillance globale / utilisateurs » et « Synthèse du test ») ; détection du projet ouvert
(projets récents dans `%APPDATA%\Neotys\NeoLoad\v2026.2\conf\`) ; canal de debug (`capture`, `dumpwin`, `nlclick`) ;
fermeture propre par `CloseMainWindow()` ; relance avec `-project`.

Le reste vient du code. Points les plus incertains :

- Commandes de debug `view-design` / `view-runtime` / `view-results` : corrigées pour NeoLoad en français (boutons
  `viewButton-design` / `-runtime` / `-analysis`) mais pas rejouées projet ouvert ; `nlclick Exécution` fonctionne.
- SAP GUI : `k6-sapgui.exe` (64 bits) et `k6-sapgui-x86.exe` (32 bits) ont été compilés de façon croisée sur macOS et
  **jamais exécutés** ; seul le binaire macOS équivalent (même code, même k6 v2.3.0) a joué des scripts SAP, en
  simulation. Aucun rejeu contre un vrai SAP. Le binaire 32 bits est compilé sans xk6.
- Claude Code : lancement par `cmd /c claude.cmd`, `verify.sh` dans Git Bash avec des chemins Windows.
- Playwright : le lancement **sans npm** (Node et Chromium de NeoLoad, section 9.1) est vérifié, fenêtre « Check User
  Path Playwright » comprise ; restent à vérifier le lancement de `npm.cmd` / `npx.cmd` par `cmd /c` (Node.js installé)
  et le bouton « Ouvrir la trace ».
- k6 : la recherche par le `PATH` est vérifiée (`findK6` trouve `%LOCALAPPDATA%\Programs\k6\k6.exe`), ainsi que la
  CLI avec le Java de NeoLoad et `k6 inspect` (v2.4.0) d'un script HTTP exporté ; restent à vérifier : les emplacements
  `C:\Program Files\k6` et WinGet Links, le Check User Path K6 dans NeoLoad, l'arrêt de « Lancer », le tableau de bord web.
- Kafka : binaire xk6-kafka sous Windows (téléchargé ou construit avec CGO et MSYS2).
- Compilation depuis les sources : **vérifiée le 15/11/2026** (`gradlew.bat`, 76 tests, 0 échec, 4 sautés : corrélation
  Claude, 2 tests SAP sans `K6_SAPGUI`, Playwright sans npm). Particularités du poste GRDF : JDK 21 pris dans PhpStorm
  (`C:/Program Files/JetBrains/PhpStorm …/jbr`), `systemProp.javax.net.ssl.trustStoreType=Windows-ROOT` dans
  `%USERPROFILE%\.gradle\gradle.properties` (le proxy Zscaler inspecte le TLS), `gradlew.bat` appelé par son chemin
  complet depuis `cmd` (`NoDefaultCurrentDirectoryInExePath=1`), build fait sur une copie hors OneDrive.
- Compare validation NL vs K6 : pilotage du Check User Path de NeoLoad (noms de composants internes vérifiés sur
  NeoLoad 2026.2 macOS).

Corriger ce guide au premier passage sur un poste Windows.

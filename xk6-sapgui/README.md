# xk6-sapgui

Extension k6 (`k6/x/sapgui`) qui rejoue les parcours **SAP GUI pour Windows** convertis depuis NeoLoad
(actions avancées `SapConnect`, `SapSetText`, `SapPress`, `SapClick`… du plugin `neotys-sap-gui-actions`).
Comme le générateur de charge SAP de NeoLoad, elle pilote SAP GUI par l'**API SAP GUI Scripting** (COM).

```js
import sapgui from 'k6/x/sapgui';

const SAP_CONNECTION = __ENV.SAP_CONNECTION || '/H/sap.example.com/S/3200';
let sap = null;

export default function () {
  sap = sapgui.connect(SAP_CONNECTION);                       // SapConnect
  sap.setText('wnd[0]/usr/txtRSYST-BNAME', 'USER');           // SapSetText
  sap.setText('wnd[0]/usr/pwdRSYST-BCODE', __ENV.SAP_PASSWORD);
  sap.press('wnd[0]', 'Enter');                               // SapPress (sendVKey)
  sap.setText('wnd[0]/tbar[0]/okcd', 'VF05');
  sap.press('wnd[0]', 'Enter');
  sap.select('wnd[0]/usr/cntlGRID1/shellcont/shell', { rows: '0' });   // SapSelect
  const status = sap.read('wnd[0]/sbar');                     // SapRead → { text, type }
  sap.click('wnd[0]/tbar[0]/btn[15]');                        // SapClick
}
```

Le script est généré par neoload-to-k6 (onglet **K6 SAP** de NeoLoad, ou CLI) : on n'écrit pas ce code à la main.

## Construire le binaire k6

Go ≥ 1.26 (voir `go.mod` ; GOTOOLCHAIN peut télécharger la bonne version) et [xk6](https://github.com/grafana/xk6), depuis la racine du dépôt :

```bash
# Windows (sur le poste Windows, ou en compilation croisée depuis macOS/Linux : GOOS=windows GOARCH=amd64)
xk6 build v2.3.0 --with github.com/jabranemohamed/neoload-to-k6/xk6-sapgui=./xk6-sapgui --output k6-sapgui.exe

# macOS / Linux : mode simulation seulement (vérifier un script sans SAP)
xk6 build v2.3.0 --with github.com/jabranemohamed/neoload-to-k6/xk6-sapgui=./xk6-sapgui --output k6-sapgui
```

### Binaire 32 bits (SAP GUI 32 bits)

Le composant COM `SapROTWr.SapROTWrapper` de SAP GUI est chargé dans le processus k6 : il faut un k6 **32 bits** pour
un SAP GUI 32 bits (SAP GUI 7.70, édition 32 bits de SAP GUI 8.0) et un k6 64 bits pour un SAP GUI 64 bits.
xk6 refuse la cible `windows/386` (« invalid platform ») ; le binaire se compile sans xk6, avec le même k6 v2.3.0 :

```bash
mkdir build386 && cd build386
go mod init k6sapgui
cat > main.go <<'GO'
package main

import (
	k6cmd "go.k6.io/k6/v2/cmd"

	_ "github.com/jabranemohamed/neoload-to-k6/xk6-sapgui"
)

func main() { k6cmd.Execute() }
GO
go mod edit -replace github.com/jabranemohamed/neoload-to-k6/xk6-sapgui=../xk6-sapgui
go get go.k6.io/k6/v2@v2.3.0 && go mod tidy
GOOS=windows GOARCH=386 CGO_ENABLED=0 go build -trimpath -ldflags "-s -w" -o ../dist/k6-sapgui-x86.exe .
```

(Sous PowerShell : `$env:GOOS="windows"; $env:GOARCH="386"; $env:CGO_ENABLED="0"; go build …`.) `k6 version` liste
bien `k6/x/sapgui` avec ce montage, et le binaire macOS équivalent joue les scripts SAP en simulation.

Un `k6-sapgui.exe` (64 bits) et un `k6-sapgui-x86.exe` (32 bits) prêts à l'emploi sont fournis dans `dist/`. L'extension est en Go pur (go-ole, sans CGO).
Placé dans `~/.neotys/` (`%USERPROFILE%\.neotys\`), à côté du JAR du plugin ou dans le PATH (sous le nom
`k6-sapgui.exe` ou `k6-sapgui-x86.exe`), il est utilisé
automatiquement par le Check User Path K6 et par « Lancer » pour les scripts qui importent `k6/x/sapgui`.

## Prérequis sur le poste qui joue les scripts (Windows)

- **SAP GUI pour Windows** 7.70 ou 8.x installé avec le composant *Scripting* (installé par défaut) ;
- scripting **autorisé côté serveur** (paramètre `sapgui/user_scripting = TRUE`, transaction RZ11) et **côté client**
  (Options SAP GUI → Accessibilité et scripting → Scripting : « Activer le scripting ») ; décocher « Notifier quand un
  script s'attache / ouvre une connexion » pour ne pas bloquer les VU sur une boîte de dialogue ;
- SAP Logon démarré, ou trouvé par l'extension pour le lancer (`saplogon.exe` dans `C:\Program Files\SAP\FrontEnd\SAPGUI\`
  ou `C:\Program Files (x86)\SAP\FrontEnd\SAPgui\`, sinon `SAPGUI_LOGON_EXE`) ;
- une session Windows ouverte (SAP GUI est une application graphique : pas de service sans bureau).

## Variables (k6 `--env` ou environnement du processus)

| Variable | Rôle |
|---|---|
| `SAPGUI_MODE=simulate` | Ne pilote pas SAP : chaque action est vérifiée et écrite dans le journal (mode par défaut hors Windows) |
| `SAPGUI_SIM_FAIL=<texte>` | Simulation : les actions dont l'identifiant contient `<texte>` échouent (`connect` : échec de la connexion) — pour tester le Try…Catch |
| `SAPGUI_SIM_DELAY_MS` | Simulation : délai ajouté à chaque action |
| `SAPGUI_ENGINE=control` | Moteur de scripting dans le processus (`SapGui.ScriptingCtrl.1`, sans fenêtre SAP Logon) au lieu du SAP Logon en cours |
| `SAPGUI_LOGON_EXE` | Chemin de `saplogon.exe` s'il n'est pas à l'emplacement standard |
| `SAPGUI_SCREENSHOT_DIR` | Capture `wnd[0]` (PNG) à chaque action en erreur, comme NeoLoad ; le fichier est cité dans l'erreur |
| `SAP_CONNECTION`, `SAP_PASSWORD`, `SAP_<CHAMP>` | Lues par le script généré : chaîne de connexion SAP Logon, valeurs chiffrées dans NeoLoad (jamais copiées) |

## API

`sapgui.connect(connectionString, options?)` ouvre une connexion (`OpenConnectionByConnectionString`, ou
`OpenConnection(options.connectionName)`) et rend la session du VU ; une connexion encore ouverte par le même VU est
fermée d'abord. `sapgui.closeAllSessions()` ferme les connexions du VU. `sapgui.mode` vaut `com` ou `simulate`.

Méthodes de la session (premier argument : identifiant SAP GUI, `ses[0]/` facultatif ; `options` = paramètres NeoLoad
de l'action) : `setText(id, value, {row, column})`, `focus(id, {caretPosition, row, column})`, `press(id, key)` (`Enter`,
`F1`…`F12`, `Shift+F3`/`Maj+F3`, `Ctrl+F9`… ou numéro de touche virtuelle), `click(id, {toolbarButton, contextButton,
contextMenuItem, nodeKey, itemName, row, column, buttonPress, clickLink…})`, `doubleClick`, `rightClick`,
`select(id, {optionValue, rows, currentCellRow, currentCellColumn, selectionInterval, all, absoluteRow, nodeKey…})`,
`unselect`, `expand` / `collapse` (`nodeKey`), `event(id, {method, args})`, `resize(id, {width, height})`,
`read(id, {row, column, nodeKey, itemName})` → `{ text, type }` (barre d'état : `Success`, `Warning`, `Error`…),
`isAvailable`, `isChangeable`, `isSelected` → booléen, `close(id)`, `info()` (transaction, programme, écran, temps de
réponse). Toutes acceptent `ignoreErrors: 'true'`. Une action en erreur lève une exception JavaScript (le Try…Catch
NeoLoad converti en `try { } catch (e) { }` la rattrape).

L'action est choisie selon le type de l'objet lu à l'exécution (`Type`, `SubType` des `GuiShell`) : bouton → `press()`,
onglet / bouton radio / menu → `select()`, case à cocher → `selected`, grille → `setCurrentCell` / `selectedRows` /
`doubleClickCurrentCell`, arbre → `selectNode` / `expandNode`, calendrier → `selectionInterval`, combo → `key`…

## Métriques

| Métrique | Type | Contenu |
|---|---|---|
| `sap_action_duration` | Trend (temps) | durée de chaque action (tags `action`, `object_type`, `group`) |
| `sap_actions` | Counter | actions jouées |
| `sap_action_failed` | Rate | actions en erreur |
| `sap_server_time` | Trend (temps) | `GuiSessionInfo.ResponseTime` après une action qui a dialogué avec le serveur |
| `sap_round_trips` | Counter | `GuiSessionInfo.RoundTrips` |

## Parallélisme

Chaque connexion a son propre fil système (appartement COM multithread) : les VU d'un même k6 travaillent en parallèle
sur le même SAP GUI. SAP GUI reste une application graphique gourmande : comme pour un générateur NeoLoad SAP, prévoir
quelques dizaines de VU par machine au plus et répartir la charge sur plusieurs postes Windows.

## État

Testé en simulation (tests Go, et les 14 parcours du projet RAPSODIE convertis puis joués par le k6 construit avec
l'extension). **Le pilotage COM réel n'a pas encore été joué contre un SAP** : à vérifier sur un poste Windows avec SAP GUI
et un système SAP de recette. `sap_server_time` / `sap_round_trips` reprennent `GuiSessionInfo` tel quel : leur sens
exact (dernier aller-retour ou cumul) reste à confirmer à ce moment-là.

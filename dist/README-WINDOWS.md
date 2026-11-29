# Démarrage rapide sous Windows

Guide complet : **[docs/INSTALLATION-WINDOWS.md](../docs/INSTALLATION-WINDOWS.md)** (prérequis, variables
d'environnement, k6, SAP GUI, Kafka / SQL, Playwright, Claude Code, CLI, compilation, mise à jour, désinstallation,
dépannage, points non encore vérifiés sous Windows).

Fichiers de ce dossier (Java 21, identiques pour macOS et Windows ; les `.exe` ne sont pas signés) :

| Fichier | Rôle |
|---|---|
| `neoload-k6-gui.jar` | Plugin NeoLoad (Java Agent) : menus Outils, onglets K6 / K6 Kafka / K6 SQL / K6 SAP / Playwright / Gherkin dans Design, K6 dans Runtime et Results |
| `neoload-k6-cli.jar` | Conversion en ligne de commande, sans NeoLoad (Java 21) |
| `neoload-k6-action.jar` | Custom Action « Export to K6 » : ne pas installer en l'état (incompatible avec l'API NeoLoad réelle) |
| `k6-sapgui.exe` | k6 v2.3.0 + extension SAP GUI, **64 bits** : pour un SAP GUI 64 bits |
| `k6-sapgui-x86.exe` | Même binaire en **32 bits** : pour un SAP GUI 32 bits (SAP GUI 7.70, édition 32 bits de 8.0) |

## En cinq étapes

1. **Fermer NeoLoad**, puis dans un PowerShell **administrateur** :

   ```powershell
   Copy-Item .\neoload-k6-gui.jar "C:\Program Files\NeoLoad 2026.2\extlib\neoload-k6-gui.jar"
   ```

2. Ouvrir `C:\Program Files\NeoLoad 2026.2\bin\NeoLoadGUI.vmoptions` avec le Bloc-notes lancé en administrateur et
   ajouter **à la fin, sur une ligne seule, sans guillemets** :

   ```
   -javaagent:C:\Program Files\NeoLoad 2026.2\extlib\neoload-k6-gui.jar
   ```

3. Relancer NeoLoad (sans « Exécuter en tant qu'administrateur ») et ouvrir un projet. Vérifier le journal :

   ```powershell
   Get-Content "$env:USERPROFILE\.neotys\neoload-k6-plugin.log" -Encoding UTF8 -Tail 40
   ```

   Il doit contenir `Agent premain() called`, `Injection successful` et `K6 tabs inserted`.

4. Installer k6, puis **relancer NeoLoad** pour qu'il voie le nouveau `PATH` :

   ```powershell
   winget install k6 --source winget
   ```

5. Parcours SAP GUI : copier dans `%USERPROFILE%\.neotys\` le binaire qui a le même nombre de bits que SAP GUI
   (`saplogon.exe` dans `C:\Program Files (x86)\…` = 32 bits → `k6-sapgui-x86.exe` ; dans `C:\Program Files\…` =
   64 bits → `k6-sapgui.exe`). Sous Windows, le Check User Path K6 d'un parcours SAP **pilote réellement SAP** :
   mettre d'abord `SAPGUI_MODE=simulate` dans **Options… → Variables (--env)**.

À savoir :

- `K6_BINARY`, `CLAUDE_CODE_PATH`… : variables **Windows persistantes** (pas celles d'une console), NeoLoad
  relancé ensuite. Le champ **Variables (--env)** des options ne règle pas le proxy de k6.
- **Proxy** : **Check User Path K6 → Options… → Proxy** (un proxy des Préférences de NeoLoad, ou un proxy k6 créé par
  **Gérer…**). Il sert à tous les rejeux et part dans `config\proxy.env` des exports, appliqué par `run.ps1` / `run.sh`
  avant `k6 run` (mot de passe jamais écrit : `PROXY_PASSWORD` ou saisie masquée).
- Playwright : Node.js LTS (`winget install OpenJS.NodeJS.LTS`). Claude Code : installé, connecté, et Git for Windows.
- Mise à jour : NeoLoad fermé, `git pull`, recopier `neoload-k6-gui.jar` dans `extlib` (la ligne `-javaagent` ne change pas).

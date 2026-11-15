---
name: sap-gui-plugin
description: "Support SAP GUI implémenté le 14/11/2026 (onglet K6 SAP, SapGenerator, extension Go xk6-sapgui, k6-sapgui.exe) ; projet de référence RAPSODIE ; reste le premier rejeu contre un vrai SAP sur le poste GRDF"
metadata:
  type: project
---

Implémenté le 14/11/2026 à partir du projet **RAPSODIE** fourni par l'utilisateur (`~/Downloads/Rapsodie/Script/RAPSODIE_v1`, NeoLoad 2026.1.1, 14 parcours, 418 actions Sap*, connexion SNC vers rap-ci-pil.grdf.net, try/catch dans chaque parcours). `variables/Users_SAP.csv` contient un mot de passe SAP en clair : ne jamais commiter ni recopier. Copie de test `RAPSODIE_k6test` créée à côté pour NeoLoad (le vrai projet n'est pas ouvert dans NeoLoad, qui proposerait la migration 2026.2).

Pour vérifier sans SAP : construire `k6-sapgui` sur Mac (xk6 build v2.3.0 avec l'extension locale `./xk6-sapgui`), puis `-e SAPGUI_MODE=simulate`. Go et xk6 sont installés sur le Mac (brew go, ~/go/bin/xk6). Les réglages de l'extension se lisent dans k6 `--env` (RuntimeOptions.Env), pas seulement dans l'environnement du processus.

**Why:** le pilotage COM réel n'est vérifié contre aucun SAP ; c'est l'étape suivante, sur le poste GRDF.
**How to apply:** à la reprise, partir du premier rejeu 1 VU sur le poste GRDF (scripting activé côté serveur et client), puis envisager un « Check User Path SAP » (trace des actions SAP, captures). Voir [[project-env-state]].

---
name: vtom-ebv-viewer
description: "Visualiseur EBV VTOM (xlsm → onglets par application, chaîne de jobs, heure courante) dans son propre dépôt ~/Desktop/Formation/Performance/K6/vtom-ebv-viewer (GitHub privé), plus dans neoload-to-k6"
metadata:
  node_type: memory
  type: project
  originSessionId: 21d99a2b-27df-4696-8516-e11a67a34fb3
  modified: 2026-11-06T08:16:11.803Z
---

Le visualiseur d'EBV VTOM vit dans son **propre dépôt** depuis le 2026-11-06 :
`/Users/mohamedjabrane/Desktop/Formation/Performance/K6/vtom-ebv-viewer`, poussé sur
https://github.com/jabranemohamed/vtom-ebv-viewer (privé, branche main). Il n'est plus dans neoload-to-k6 :
l'utilisateur a demandé à le sortir de ce dépôt. Artifact privé de la même page :
https://claude.ai/artifact/Rdz7JBindm5n4RxPAJaAVa (variante sans doctype/html/head/body générée depuis index.html).

Contenu : `index.html` autonome (SheetJS 0.18.5 via cdnjs) qui lit les onglets `APP` et `JOB` de l'EBV
(en-têtes ligne 2, heures = fractions de jour Excel ; `!ref` de `Histo` commence en B2, donc forcer l'origine
A1 dans `sheet_to_json`), `README.md`, `.gitignore` (exclut les .xlsm/.xlsx), `.claude/launch.json`
(sert le dossier sur le port 8765 ; le navigateur intégré met index.html en cache, ajouter `?v=N`).

**Why:** contexte métier GRDF/OSA (projet VEGA MS SAP) : l'EBV décrit l'ordonnancement VTOM ; aucune durée de
job n'est renseignée, donc le statut d'une étape = fenêtre de lancement de son application.
**How to apply:** pour toute évolution, travailler dans ce dépôt (pas dans neoload-to-k6), republier l'artifact
avec son URL ; tester avec l'EBV `~/Downloads/11024-EBV-OSA-V26.1.16R01_20261008 (1).xlsm`
(33 applications / 94 jobs hors suppressions). Voir aussi [[project-env-state]].

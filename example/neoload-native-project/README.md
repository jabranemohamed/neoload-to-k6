# Projet NeoLoad de démonstration : K6_Demo

Projet NeoLoad **au format natif** (`.nlp` + `config.zip`) pour tester le convertisseur
NeoLoad → K6 et l'onglet K6 de l'interface NeoLoad.

Il cible l'application de démo publique de k6, **https://quickpizza.grafana.com**
(compte de test `default` / `12345678`).

## Contenu

```
neoload-native-project/
├── K6_Demo/                    # le projet NeoLoad à ouvrir
│   ├── K6_Demo.nlp             # descripteur (format projet 8.9, NeoLoad 2024.1+)
│   ├── config.zip              # repository.xml + scenario.xml + settings.xml
│   ├── variables/ingredients.csv
│   └── scripts/jsAction_orderId.js
├── config-src/                 # sources XML lisibles de config.zip
├── build-config.sh             # régénère K6_Demo/config.zip depuis config-src/
└── README.md
```

### Parcours utilisateur `Parcours_Commande_Pizza`

| Transaction | Éléments NeoLoad | Équivalent K6 attendu |
|---|---|---|
| 01 - Accueil | `GET /` + assertion `QuickPizza`, délai 1,5 s (think time) | `group` + `http.get` + `check` + `sleep` |
| 02 - Connexion | `POST /api/users/token/login` (JSON), extracteur JSONPath `token` | `http.post` + `res.json('token')` |
| 03 - Commande | `POST /api/pizza` (Authorization `Token ${token}`), extracteurs `pizzaName`/`pizzaId`, **If** « Pizza trouvée ? » contenant une **action JavaScript** | `http.post` + `if (...)` + JS converti (`ctx.orderId`) |
| 04 - Notation | **Loop** « Noter 2 fois » : `POST /api/ratings` + délai 500 ms | `for (let i = 0; i < 2; i++)` |
| 05 - Outils | `GET /api/tools`, `GET /api/quotes` | `http.get` |

### Parcours utilisateur `Parcours_Kafka_Commandes` (onglet **K6 Kafka**)

| Transaction | Éléments NeoLoad | Équivalent K6 attendu |
|---|---|---|
| 01 - Connexion | `POST /api/users/token/login`, extracteur `token` | `http.post` |
| 02 - Commande | `POST /api/pizza`, extracteurs `pizzaName`/`pizzaId` | `http.post` |
| 03 - Publication Kafka | **KafkaSendAction** « Publier la commande » (topic `pizza-orders`, clé `${pizzaId}`, valeur JSON, headers, `acks=all`, `SASL_SSL` / `PLAIN` avec `sasl.jaas.config` et truststore JKS) + « Publier l'audit » (topic `pizza-audit`) | `kafkaProducer_pizzaOrders.produce({...})` (xk6-kafka) avec `sasl: KAFKA_SASL` / `tls: KAFKA_TLS` (mot de passe jamais copié → `KAFKA_SASL_PASSWORD`), `close()` dans `teardown()` |

### Parcours utilisateur `Parcours_SQL_Inventaire` (onglet **K6 SQL**)

| Conteneur / transaction | Éléments NeoLoad | Équivalent K6 attendu |
|---|---|---|
| Init | **SQL Connection** `pizzadb` (`jdbc:postgresql://localhost:5432/pizzadb`, utilisateur `pizza`) | `const db_pizzadb = sql.open(driver_postgres, DB_PIZZADB_DSN)` |
| 01 - Préparation | **SQL** UPDATE `CREATE TABLE IF NOT EXISTS commandes …` | `sqlExec(db_pizzadb, …)` |
| 02 - Insertion | **SQL** UPDATE `INSERT … ('${ingredients.name}', ${stars})` | `sqlExec(...)` avec les variables inlinées |
| 03 - Vérification | **SQL** QUERY « Compter les commandes » → variable `inventaire`, puis QUERY utilisant `${inventaire_meilleure_note}` → variable `dernieres` | `sqlQuery(...)` + `sqlVariables(ctx, 'inventaire', rows)` ; `${ctx['inventaire_meilleure_note']}` |
| End | **SQL Disconnection** `pizzadb` | `db_pizzadb.close()` dans `teardown()` |

Pour exécuter le script SQL généré, une base PostgreSQL locale suffit (k6 ≥ 1.x télécharge xk6-sql tout seul) :

```bash
createdb pizzadb   # ou n'importe quelle base : surcharger DB_PIZZADB_DSN
k6 run --env DB_PIZZADB_DSN="postgres://$(whoami)@localhost:5432/pizzadb?sslmode=disable" \
  /tmp/k6-demo/scripts/parcours-sql-inventaire.js
```

Variables : constantes `login`, `password` ; nombres aléatoires `maxCalories` (600–1200),
`stars` (1–5) ; fichier `ingredients` (colonne `name`, `variables/ingredients.csv`).
Populations `Pop_Clients`, `Pop_Kafka`, `Pop_SQL` (une par parcours). Deux scénarios (vue **Runtime**,
onglet **K6** de cette vue pour la conversion en `options` k6) :

| Scénario | Population | Politique NeoLoad | Équivalent k6 |
|---|---|---|---|
| `Scenario_Charge` | les trois | charge constante (10 / 2 / 2 VU), 5 min, délai d'arrêt 1 min | `constant-vus` + `duration: '5m'` + `gracefulStop: '1m'` |
| `Scenario_Montee_En_Charge` | `Pop_Clients` | ramp-up 2 → 20 VU, +2 toutes les 30 s, 10 min | `ramping-vus`, `stages` (montée 270 s puis palier) |
| | `Pop_Kafka` | pics : 1 VU pendant 60 s puis 5 VU pendant 1 min, 4 min | `ramping-vus`, cycles de `stages` |
| | `Pop_SQL` | 3 VU, 20 itérations par VU, démarrage différé 30 s | `per-vu-iterations` + `iterations: 20` + `startTime: '30s'` |

## Ouvrir dans NeoLoad

1. NeoLoad → **File → Open** → sélectionner `K6_Demo/K6_Demo.nlp`.
2. NeoLoad propose éventuellement de migrer le projet vers la version courante : accepter
   (un `config.zip.bak` est créé à côté).
3. Onglet **Design → User Paths** : le parcours et ses transactions apparaissent.

## Convertir vers K6

**Depuis l'interface NeoLoad** (plugin installé) : onglet **Design → K6**, choisir le parcours ;
cliquer une transaction ou une requête dans l'arbre met en surbrillance le code K6 correspondant.
Les onglets **K6 Kafka** et **K6 SQL** ne listent que les parcours Kafka / SQL et affichent la commande
`xk6 build` à utiliser.
Sinon **Outils → Exporter vers K6…**.

**Depuis le CLI** :

```bash
java -jar neoload-k6-cli/build/libs/neoload-k6-cli-1.0.0-all.jar \
  --project example/neoload-native-project/K6_Demo \
  --output /tmp/k6-demo --verbose
```

Puis :

```bash
k6 run --vus 1 --iterations 1 /tmp/k6-demo/scripts/parcours-commande-pizza.js
```

## Modifier le projet

Éditer les fichiers de `config-src/`, puis :

```bash
./example/neoload-native-project/build-config.sh
```

Le `repository.xml` est un dépôt **plat** : chaque élément (requête, délai, conteneur…) est déclaré
une fois avec un `uid`, et les conteneurs référencent leurs enfants par `weighted-embedded-action uid`
(transactions, conteneurs init/actions/end, then/else) ou `embedded-action` (loops).
Le préambule `<!DOCTYPE repository [...]>` est la DTD écrite par NeoLoad lui-même ; la conserver telle quelle.

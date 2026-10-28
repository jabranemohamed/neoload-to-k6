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

Variables : constantes `login`, `password` ; nombres aléatoires `maxCalories` (600–1200),
`stars` (1–5) ; fichier `ingredients` (colonne `name`, `variables/ingredients.csv`).
Population `Pop_Clients` (100 % du parcours), scénario `Scenario_Charge` (10 VU constants, 5 min).

## Ouvrir dans NeoLoad

1. NeoLoad → **File → Open** → sélectionner `K6_Demo/K6_Demo.nlp`.
2. NeoLoad propose éventuellement de migrer le projet vers la version courante : accepter
   (un `config.zip.bak` est créé à côté).
3. Onglet **Design → User Paths** : le parcours et ses transactions apparaissent.

## Convertir vers K6

**Depuis l'interface NeoLoad** (plugin installé) : onglet **Design → K6**, choisir le parcours ;
cliquer une transaction ou une requête dans l'arbre met en surbrillance le code K6 correspondant.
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

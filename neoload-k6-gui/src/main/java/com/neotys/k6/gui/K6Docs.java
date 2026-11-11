package com.neotys.k6.gui;

import com.neotys.k6.generator.SourceNode;

/**
 * Generic explanation of the k6 concept behind a source-map node of a scenario file
 * (Runtime view), with a link to the k6 documentation.
 */
final class K6Docs {

    static final String DOCS = "https://grafana.com/docs/k6/latest/";

    /** One explanation: title, HTML body and documentation link(s). */
    static final class Entry {
        final String title;
        final String html;
        final String[][] links; // {label, url}

        Entry(String title, String html, String[]... links) {
            this.title = title;
            this.html = html;
            this.links = links;
        }
    }

    private K6Docs() {}

    /** Explanation shown when nothing is selected. */
    static Entry defaultEntry() {
        return new Entry("Fichier de scénario k6",
                "Ce fichier traduit la vue <b>Runtime</b> de NeoLoad : chaque <b>population</b> devient un <b>scénario k6</b> "
                        + "avec son <i>executor</i> (profil de charge), sa durée et la fonction <code>exec</code> qui appelle le parcours. "
                        + "Sélectionnez une population, une politique de charge ou de durée dans l'arbre pour voir l'explication du code surligné.",
                new String[]{"Scenarios", DOCS + "using-k6/scenarios/"},
                new String[]{"Executors", DOCS + "using-k6/scenarios/executors/"},
                new String[]{"Lancer un test (k6 run)", DOCS + "using-k6/k6-options/how-to/"});
    }

    /**
     * @param executor executor name found in the code of the enclosing population
     *                 (constant-vus, ramping-vus, per-vu-iterations...), or null
     */
    static Entry explain(SourceNode node, String executor) {
        switch (node.getKind()) {
            case "scenario":
                return new Entry("Scénario NeoLoad « " + node.getName() + " » → fichier de scénario k6",
                        "Un seul fichier regroupe les <code>import</code> des scripts de parcours, le bloc <code>export const options</code> "
                                + "(un scénario k6 par population) et les fonctions appelées par chaque scénario. "
                                + "Il se lance avec <code>k6 run scenarios/&lt;fichier&gt;.js</code> : k6 démarre toutes les populations en parallèle, comme NeoLoad.",
                        new String[]{"Scenarios", DOCS + "using-k6/scenarios/"},
                        new String[]{"Options", DOCS + "using-k6/k6-options/"});
            case "imports":
                return new Entry("Imports des scripts de parcours",
                        "k6 exécute des modules JavaScript ES. Chaque parcours exporté dans <code>scripts/</code> est importé en entier "
                                + "(<code>import * as …</code>) : sa fonction <code>default</code> joue le conteneur Init "
                                + "au premier tour de chaque VU puis le conteneur Actions, <code>teardown</code> son conteneur End. Les chemins sont relatifs au fichier de scénario.",
                        new String[]{"Modules", DOCS + "using-k6/modules/"});
            case "options":
                return new Entry("export const options",
                        "L'objet <code>options</code> configure le test : <code>scenarios</code> (une entrée par population NeoLoad), "
                                + "<code>thresholds</code> (SLA), et toute option globale. Les options peuvent aussi être surchargées en ligne de commande ou par variable d'environnement.",
                        new String[]{"Options k6", DOCS + "using-k6/k6-options/"},
                        new String[]{"Référence des options", DOCS + "using-k6/k6-options/reference/"});
            case "population":
                return new Entry("Population « " + node.getName() + " » → scénario k6" + (executor != null ? " (" + executor + ")" : ""),
                        "Un scénario k6 décrit <b>qui</b> s'exécute (<code>exec</code> : la fonction de la population, qui appelle le parcours), "
                                + "<b>comment</b> la charge évolue (<code>executor</code> + ses paramètres) et <b>quand</b> (<code>startTime</code>, <code>gracefulStop</code>). "
                                + "Tous les scénarios d'un fichier démarrent ensemble, comme les populations d'un scénario NeoLoad."
                                + executorHint(executor),
                        executorLinks(executor, new String[]{"Scenarios", DOCS + "using-k6/scenarios/"}));
            case "load-policy":
                return new Entry("Politique de charge NeoLoad « " + node.getName() + " » → executor " + (executor != null ? executor : "k6"),
                        executorExplanation(executor),
                        executorLinks(executor, new String[]{"Executors", DOCS + "using-k6/scenarios/executors/"}));
            case "duration-policy":
                return new Entry("Politique de durée → " + durationField(executor),
                        durationExplanation(executor),
                        executorLinks(executor, new String[]{"Scenarios", DOCS + "using-k6/scenarios/"}));
            case "start-stop":
                return new Entry("Délais de démarrage et d'arrêt → startTime / gracefulStop",
                        "<code>startTime</code> retarde le démarrage du scénario par rapport au début du test (délai de démarrage NeoLoad). "
                                + "<code>gracefulStop</code> laisse les itérations en cours se terminer pendant ce laps de temps quand le scénario s'arrête "
                                + "(délai d'arrêt NeoLoad) ; passé ce délai, les VU sont interrompus.",
                        new String[]{"Graceful stop", DOCS + "using-k6/scenarios/concepts/graceful-stop/"},
                        new String[]{"Options des scénarios", DOCS + "using-k6/scenarios/#options"});
            case "thresholds":
                return new Entry("SLA NeoLoad → thresholds",
                        "Les <code>thresholds</code> sont les critères de réussite du test : des conditions sur les métriques "
                                + "(<code>http_req_duration</code>, <code>http_req_failed</code>…). Si un seuil est dépassé, k6 termine en erreur, ce qui équivaut au SLA NeoLoad.",
                        new String[]{"Thresholds", DOCS + "using-k6/thresholds/"});
            case "exec-functions":
                return new Entry("Fonctions des populations (exec)",
                        "Chaque scénario k6 désigne par <code>exec</code> la fonction exportée qu'exécutent ses VU, à chaque itération. "
                                + "Ici une fonction par population : elle appelle le parcours (ou tire un parcours au hasard selon la répartition NeoLoad).",
                        new String[]{"Option exec", DOCS + "using-k6/scenarios/#options"},
                        new String[]{"Cycle de vie d'un test", DOCS + "using-k6/test-lifecycle/"});
            case "exec":
                return new Entry("Fonction de la population « " + node.getName() + " »",
                        "Fonction appelée par le scénario k6 de cette population (<code>exec: '…'</code>). Elle appelle la fonction "
                                + "<code>default</code> du script du parcours (Init au premier tour du VU, puis Actions) ; avec plusieurs parcours, "
                                + "un tirage pondéré reproduit la répartition de la population NeoLoad.",
                        new String[]{"Option exec", DOCS + "using-k6/scenarios/#options"});
            case "lifecycle":
                return new Entry("teardown()",
                        "k6 exécute <code>teardown()</code> une seule fois, à la fin du test : il enchaîne ici les conteneurs End des parcours importés. "
                                + "Le conteneur Init, lui, est joué par chaque utilisateur virtuel avant sa première itération (dans la fonction "
                                + "<code>default</code> du parcours), comme dans NeoLoad : la session (cookies) et les variables extraites sont "
                                + "partagées avec les Actions. k6 n'a pas d'équivalent « par VU » pour End.",
                        new String[]{"Cycle de vie d'un test", DOCS + "using-k6/test-lifecycle/"});
            default:
                return defaultEntry();
        }
    }

    private static String executorHint(String executor) {
        if (executor == null) return "";
        return "<br><br><b>" + executor + "</b> : " + shortExecutor(executor);
    }

    private static String shortExecutor(String executor) {
        switch (executor) {
            case "constant-vus": return "un nombre fixe de VU (<code>vus</code>) bouclent pendant <code>duration</code>.";
            case "ramping-vus": return "le nombre de VU suit des paliers (<code>stages</code>) : chaque stage amène le nombre de VU à <code>target</code> en <code>duration</code>.";
            case "per-vu-iterations": return "chaque VU exécute <code>iterations</code> itérations puis s'arrête ; <code>maxDuration</code> borne le temps.";
            case "shared-iterations": return "un total d'itérations réparti entre les VU.";
            case "constant-arrival-rate": return "un débit fixe d'itérations par unité de temps, k6 ajuste les VU.";
            case "ramping-arrival-rate": return "un débit d'itérations qui varie par paliers.";
            default: return "voir la documentation des executors.";
        }
    }

    private static String executorExplanation(String executor) {
        if (executor == null) {
            return "L'<i>executor</i> définit comment k6 fait évoluer la charge dans le temps : c'est l'équivalent de la politique de charge NeoLoad "
                    + "(constante, montée en charge, pics, personnalisée).";
        }
        switch (executor) {
            case "constant-vus":
                return "<b>constant-vus</b> : charge constante NeoLoad. <code>vus</code> utilisateurs virtuels démarrent ensemble et enchaînent les itérations "
                        + "du parcours pendant <code>duration</code>. Équivalent de « Constant » dans NeoLoad.";
            case "ramping-vus":
                return "<b>ramping-vus</b> : la montée en charge, les pics et la charge personnalisée NeoLoad deviennent une liste de <code>stages</code>. "
                        + "Chaque stage fait passer <i>linéairement</i> le nombre de VU de la valeur précédente à <code>target</code> en <code>duration</code> ; "
                        + "<code>startVUs</code> est le point de départ. Un stage dont la cible est égale à la précédente maintient un palier. "
                        + "Les commentaires <code>t=…</code> donnent le temps cumulé, pour comparer avec la courbe NeoLoad.";
            case "per-vu-iterations":
                return "<b>per-vu-iterations</b> : charge constante avec une durée « par itération » dans NeoLoad. Chaque VU exécute "
                        + "<code>iterations</code> itérations du parcours puis s'arrête ; <code>maxDuration</code> est un garde-fou.";
            default:
                return "<b>" + executor + "</b> : " + shortExecutor(executor);
        }
    }

    private static String durationField(String executor) {
        if ("per-vu-iterations".equals(executor)) return "iterations / maxDuration";
        if ("ramping-vus".equals(executor)) return "durée totale des stages";
        return "duration";
    }

    private static String durationExplanation(String executor) {
        if ("per-vu-iterations".equals(executor)) {
            return "NeoLoad « par itération » : chaque VU joue le parcours <code>iterations</code> fois. <code>maxDuration</code> arrête le scénario "
                    + "si ce nombre n'est pas atteint à temps (1 h par défaut, à ajuster).";
        }
        if ("ramping-vus".equals(executor)) {
            return "Avec <code>ramping-vus</code>, la durée du scénario est la somme des <code>duration</code> des stages : le convertisseur ajoute "
                    + "un palier final pour couvrir la durée « par temps » de NeoLoad. Une durée « sans limite » (arrêt manuel) n'existe pas en k6 : "
                    + "ajustez le dernier stage ou arrêtez avec Ctrl+C.";
        }
        return "<code>duration</code> est la durée « par temps » de NeoLoad (format <code>1h30m15s</code>). Une durée « sans limite » (arrêt manuel) "
                + "est remplacée par <code>__ENV.DURATION || '1h'</code> : lancez avec <code>k6 run --env DURATION=2h …</code> ou arrêtez avec Ctrl+C.";
    }

    private static String[][] executorLinks(String executor, String[] first) {
        if (executor == null) return new String[][]{first};
        return new String[][]{
                {"Executor " + executor, DOCS + "using-k6/scenarios/executors/" + executor + "/"},
                first,
        };
    }

    /** Renders an entry as the HTML of the explanation pane. */
    static String toHtml(Entry e) {
        StringBuilder sb = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px;color:#333;margin:4px 8px'>");
        sb.append("<b style='color:#444'>").append(e.title).append("</b><br>").append(e.html);
        sb.append("<br><br><span style='color:#777'>Documentation k6 :</span> ");
        for (int i = 0; i < e.links.length; i++) {
            if (i > 0) sb.append(" &middot; ");
            sb.append("<a href='").append(e.links[i][1]).append("'>").append(e.links[i][0]).append("</a>");
        }
        return sb.append("</body></html>").toString();
    }
}

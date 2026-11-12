package com.neotys.k6.gui;

import com.neotys.k6.validate.K6RunResults;
import com.neotys.k6.validate.K6ScenarioRunner;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.List;

/**
 * "K6" tab of NeoLoad's Results view: the k6 runs started with "Lancer" (Runtime K6 tab), saved by
 * {@link K6RunResults}, shown like NeoLoad results — Résumé, Valeurs, Graphiques, Erreurs,
 * Seuils (SLA), Journal k6 and Comparaison with another run.
 */
class K6ResultsPanel extends JPanel {

    private static final Color OK = new Color(46, 150, 80);
    private static final Color KO = new Color(198, 40, 40);
    private static final Color MUTED = new Color(110, 110, 110);
    private static final String ALL = "Tout le test";

    private volatile String projectDir;
    private Path root;
    private List<K6RunResults.Result> results = Collections.emptyList();
    private boolean syncing;
    private String pendingId;

    private final JComboBox<String> resultCombo = new JComboBox<>();
    private final JButton refreshButton = new JButton("Actualiser");
    private final JButton compareButton = new JButton("Comparer…");
    private final JButton htmlButton = new JButton("HTML…");
    private final JButton aiButton = new JButton("Analyse IA");
    private final JButton renameButton = new JButton("Renommer…");
    private final JButton deleteButton = new JButton("Supprimer");
    private final JButton folderButton = new JButton("Dossier");
    private long signature = -1;
    private final JLabel statusLabel = new JLabel(" ");
    private final JTabbedPane tabs = new JTabbedPane();

    private final JEditorPane summary = html();
    private final Model valuesModel = new Model("Transaction", "Nb", "Min", "Moy", "p50", "p90", "p95", "p99", "Max", "Erreurs");
    private final K6LineChart chart = new K6LineChart();
    private final JCheckBox cVus = new JCheckBox("VU actifs", true), cRps = new JCheckBox("Requêtes/s", true),
            cP95 = new JCheckBox("p95 (ms)", true), cAvg = new JCheckBox("Moyenne (ms)"), cErr = new JCheckBox("Erreurs/s");
    private final JComboBox<String> graphScope = new JComboBox<>();
    private final Model errorsModel = new Model("Requête", "Statut", "Erreur k6", "Nombre");
    private final Model slaModel = new Model("Seuil k6 (profil SLA NeoLoad)", "Condition", "État");
    private final JTextArea logArea = new JTextArea();
    private final JComboBox<String> referenceCombo = new JComboBox<>();
    private final JEditorPane compareHead = html();
    private final Model compareModel = new Model("Transaction", "p95 réf. (ms)", "p95 (ms)", "Écart", "Moy. réf.", "Moy.", "Erreurs réf.", "Erreurs");

    K6ResultsPanel() {
        super(new BorderLayout());
        setBackground(Color.WHITE);

        JPanel toolbar = new JPanel(new BorderLayout());
        toolbar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(220, 220, 220)),
                BorderFactory.createEmptyBorder(6, 8, 6, 8)));
        toolbar.setBackground(new Color(250, 250, 250));
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        left.setOpaque(false);
        JLabel title = new JLabel("Résultats K6", NeoLoadGuiInjector.loadK6Icon(), SwingConstants.LEFT);
        title.setFont(title.getFont().deriveFont(Font.BOLD, 13f));
        left.add(title);
        left.add(Box.createHorizontalStrut(10));
        left.add(new JLabel("Résultat k6 :"));
        resultCombo.setPrototypeDisplayValue("12/11 11:59 · Un scénario long · 10 % · 1h30m");
        resultCombo.addActionListener(e -> { if (!syncing) showSelected(); });
        left.add(resultCombo);
        for (JButton b : new JButton[]{refreshButton, compareButton, htmlButton, aiButton, renameButton, deleteButton, folderButton}) left.add(b);
        refreshButton.setToolTipText("Relire les résultats enregistrés");
        refreshButton.addActionListener(e -> reload(null));
        compareButton.setToolTipText("Comparer ce run à un run de référence");
        compareButton.addActionListener(e -> tabs.setSelectedIndex(tabs.indexOfTab("Comparaison")));
        htmlButton.setToolTipText("Enregistrer un rapport HTML autonome de ce run");
        htmlButton.addActionListener(e -> exportHtml());
        aiButton.setToolTipText("Analyser ce run avec Claude (plugin d'analyse des résultats, page web locale)");
        aiButton.addActionListener(e -> analyze());
        renameButton.addActionListener(e -> rename());
        deleteButton.setForeground(KO);
        deleteButton.addActionListener(e -> delete());
        folderButton.setToolTipText("Ouvrir le dossier des résultats k6 de ce projet");
        folderButton.addActionListener(e -> { try { if (root != null) { Files.createDirectories(root); Desktop.getDesktop().open(root.toFile()); } } catch (Exception ignored) { } });
        toolbar.add(left, BorderLayout.WEST);
        statusLabel.setForeground(MUTED);
        statusLabel.setFont(statusLabel.getFont().deriveFont(11f));
        statusLabel.setBorder(BorderFactory.createEmptyBorder(4, 2, 0, 2));
        toolbar.add(statusLabel, BorderLayout.SOUTH);
        add(toolbar, BorderLayout.NORTH);

        tabs.addTab("Résumé", new JScrollPane(summary));
        tabs.addTab("Valeurs", valuesTab());
        tabs.addTab("Graphiques", graphsTab());
        tabs.addTab("Erreurs", new JScrollPane(table(errorsModel)));
        tabs.addTab("Seuils (SLA)", new JScrollPane(table(slaModel)));
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        tabs.addTab("Journal k6", new JScrollPane(logArea));
        tabs.addTab("Comparaison", compareTab());
        add(tabs, BorderLayout.CENTER);
        setButtonsEnabled(false);
    }

    /** Results of a NeoLoad project: `~/.neotys/k6-results/<project folder name>/` (also used to save runs). */
    static Path resultsRoot(String projectDir) {
        Path p = Paths.get(projectDir);
        String name = p.getFileName() == null ? "projet" : p.getFileName().toString();
        if (name.toLowerCase(Locale.ROOT).endsWith(".nlp")) name = p.getParent() == null ? name : p.getParent().getFileName().toString();
        return K6RunResults.defaultRoot(name);
    }

    void onShown(String detectedProjectDir) {
        if (detectedProjectDir != null) projectDir = detectedProjectDir;
        reload(pendingId);
    }

    /** Reloads the list when a run was added or removed (called every 2 s while the tab is showing). */
    void refreshIfChanged() {
        if (root == null) return;
        long sig = signatureOf(root);
        if (signature != -1 && sig != signature) reload(null);
        signature = sig;
    }

    private static long signatureOf(Path dir) {
        File[] subs = dir.toFile().listFiles(f -> new File(f, "result.json").isFile());
        if (subs == null) return 0;
        long sig = subs.length;
        for (File f : subs) sig = 31 * sig + new File(f, "result.json").lastModified();
        return sig;
    }

    /** Selects the run [id] (reloading the list first). */
    void select(String id) {
        pendingId = id;
        reload(id);
    }

    // =====================================================================
    // Layout helpers
    // =====================================================================

    private static JEditorPane html() {
        JEditorPane p = new JEditorPane("text/html", "");
        p.setEditable(false);
        p.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
        return p;
    }

    private JTable table(Model model) {
        JTable t = new JTable(model);
        t.setRowHeight(22);
        t.setAutoCreateRowSorter(true);
        t.setDefaultRenderer(Object.class, new Renderer());
        t.setDefaultRenderer(Long.class, new Renderer());
        t.setDefaultRenderer(Double.class, new Renderer());
        t.setDefaultRenderer(Integer.class, new Renderer());
        if (model.getColumnCount() > 0) t.getColumnModel().getColumn(0).setPreferredWidth(360);
        return t;
    }

    private JComponent valuesTab() {
        JPanel p = new JPanel(new BorderLayout(0, 4));
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        JButton csv = new JButton("Exporter CSV…");
        csv.addActionListener(e -> exportCsv());
        bar.add(new JLabel("<html><font color='#6e6e6e'>Temps en ms, calculés sur toutes les mesures du run (percentiles exacts).</font></html>"));
        bar.add(csv);
        p.add(bar, BorderLayout.NORTH);
        p.add(new JScrollPane(table(valuesModel)), BorderLayout.CENTER);
        return p;
    }

    private JComponent graphsTab() {
        JPanel p = new JPanel(new BorderLayout(0, 4));
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        for (JCheckBox c : new JCheckBox[]{cVus, cRps, cP95, cAvg, cErr}) {
            c.addActionListener(e -> applySeries());
            bar.add(c);
        }
        bar.add(new JLabel("  Périmètre :"));
        graphScope.addActionListener(e -> { if (!syncing) loadGraph(); });
        bar.add(graphScope);
        p.add(bar, BorderLayout.NORTH);
        chart.setEmptyText("Aucune mesure");
        p.add(chart, BorderLayout.CENTER);
        return p;
    }

    private JComponent compareTab() {
        JPanel p = new JPanel(new BorderLayout(0, 4));
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        bar.add(new JLabel("Run de référence :"));
        referenceCombo.setPrototypeDisplayValue("12/11 11:59 · Un scénario assez long · 10 % · 1h30m00s");
        referenceCombo.addActionListener(e -> { if (!syncing) showComparison(); });
        bar.add(referenceCombo);
        p.add(bar, BorderLayout.NORTH);
        JPanel center = new JPanel(new BorderLayout(0, 4));
        compareHead.setPreferredSize(new Dimension(400, 120));
        center.add(compareHead, BorderLayout.NORTH);
        center.add(new JScrollPane(table(compareModel)), BorderLayout.CENTER);
        p.add(center, BorderLayout.CENTER);
        return p;
    }

    private void setButtonsEnabled(boolean on) {
        for (JButton b : new JButton[]{compareButton, htmlButton, aiButton, renameButton, deleteButton}) b.setEnabled(on);
    }

    // =====================================================================
    // Loading
    // =====================================================================

    private void reload(String selectId) {
        if (projectDir == null) projectDir = NeoLoadGuiInjector.detectProjectDir();
        if (projectDir == null) {
            statusLabel.setText("Projet NeoLoad non détecté.");
            return;
        }
        root = resultsRoot(projectDir);
        String keep = selectId != null ? selectId : selectedId();
        new Thread(() -> {
            List<K6RunResults.Result> list;
            try { list = K6RunResults.list(root); } catch (Throwable ex) { list = Collections.emptyList(); NeoLoadK6Agent.log("K6 results: list failed: " + ex); }
            final List<K6RunResults.Result> l = list;
            SwingUtilities.invokeLater(() -> {
                results = l;
                signature = signatureOf(root);
                syncing = true;
                try {
                    resultCombo.removeAllItems();
                    referenceCombo.removeAllItems();
                    for (K6RunResults.Result r : l) { resultCombo.addItem(r.getLabel()); referenceCombo.addItem(r.getLabel()); }
                    int idx = 0;
                    for (int i = 0; i < l.size(); i++) if (l.get(i).getId().equals(keep)) idx = i;
                    if (!l.isEmpty()) resultCombo.setSelectedIndex(idx);
                } finally { syncing = false; }
                if (keep != null && keep.equals(pendingId)) pendingId = null;
                statusLabel.setText(l.isEmpty()
                        ? "Aucun résultat k6 pour ce projet : lancez un scénario depuis Runtime → K6 → « Lancer ». Dossier : " + root
                        : l.size() + " résultat(s) k6 · " + root);
                setButtonsEnabled(!l.isEmpty());
                showSelected();
            });
        }, "K6-Results-Load").start();
    }

    private K6RunResults.Result selected() {
        int i = resultCombo.getSelectedIndex();
        return i < 0 || i >= results.size() ? null : results.get(i);
    }

    private String selectedId() {
        K6RunResults.Result r = selected();
        return r == null ? null : r.getId();
    }

    private void showSelected() {
        K6RunResults.Result r = selected();
        if (r == null) {
            summary.setText("<html><body style='font-family:sans-serif;margin:12px'><font color='#6e6e6e'>Aucun résultat k6. "
                    + "Lancez un scénario depuis <b>Runtime → K6 → Lancer</b> : chaque run est enregistré ici.</font></body></html>");
            valuesModel.set(Collections.emptyList());
            errorsModel.set(Collections.emptyList());
            slaModel.set(Collections.emptyList());
            chart.setPoints(Collections.emptyList());
            logArea.setText("");
            compareHead.setText("");
            compareModel.set(Collections.emptyList());
            return;
        }
        summary.setText(summaryHtml(r));
        summary.setCaretPosition(0);
        List<Object[]> v = new ArrayList<>();
        for (K6RunResults.TxStats t : r.getTransactions()) v.add(new Object[]{t.getName(), t.getCount(), ms(t.getMinMs()), ms(t.getAvgMs()), ms(t.getP50Ms()),
                ms(t.getP90Ms()), ms(t.getP95Ms()), ms(t.getP99Ms()), ms(t.getMaxMs()), t.getErrors()});
        valuesModel.set(v);
        List<Object[]> e = new ArrayList<>();
        for (K6ScenarioRunner.ErrorStat x : r.getErrors()) e.add(new Object[]{x.getRequest(), x.getStatus(), x.getError() == null ? "" : x.getError(), x.getCount()});
        errorsModel.set(e);
        tabs.setTitleAt(3, e.isEmpty() ? "Erreurs" : "Erreurs (" + e.size() + ")");
        List<Object[]> s = new ArrayList<>();
        for (K6ScenarioRunner.ThresholdStat t : r.getThresholds()) s.add(new Object[]{t.getMetric(), t.getConditions(),
                t.getFailed() == null ? "—" : t.getFailed() ? "✖ dépassé" : "✔ respecté"});
        slaModel.set(s);
        syncing = true;
        try {
            graphScope.removeAllItems();
            graphScope.addItem(ALL);
            for (K6RunResults.TxStats t : r.getTransactions()) graphScope.addItem(t.getName());
        } finally { syncing = false; }
        loadGraph();
        final String id = r.getId();
        new Thread(() -> {
            String log = K6RunResults.log(root, id);
            SwingUtilities.invokeLater(() -> { if (id.equals(selectedId())) { logArea.setText(log); logArea.setCaretPosition(0); } });
        }, "K6-Results-Log").start();
        syncing = true;
        try {
            // default reference: the previous run of the same scenario, else the next one in the list
            int cur = resultCombo.getSelectedIndex(), ref = -1;
            for (int i = cur + 1; i < results.size() && ref < 0; i++) if (results.get(i).getScenario().equals(r.getScenario())) ref = i;
            if (ref < 0) ref = cur + 1 < results.size() ? cur + 1 : (cur > 0 ? 0 : cur);
            if (ref >= 0 && ref < referenceCombo.getItemCount()) referenceCombo.setSelectedIndex(ref);
        } finally { syncing = false; }
        showComparison();
    }

    private void applySeries() {
        boolean tx = !ALL.equals(graphScope.getSelectedItem());
        chart.setSeries(cVus.isSelected() && !tx, cRps.isSelected(), cP95.isSelected(), cAvg.isSelected(), cErr.isSelected());
    }

    private void loadGraph() {
        K6RunResults.Result r = selected();
        if (r == null) return;
        Object scope = graphScope.getSelectedItem();
        applySeries();
        if (scope == null || ALL.equals(scope)) { chart.setPoints(r.getPoints()); return; }
        chart.setPoints(Collections.emptyList());
        chart.setEmptyText("Calcul des courbes de « " + scope + " »…");
        final String id = r.getId(), tx = scope.toString();
        new Thread(() -> {
            List<K6ScenarioRunner.Point> pts;
            try { pts = K6RunResults.transactionSeries(root, id, tx); } catch (Throwable ex) { pts = Collections.emptyList(); }
            final List<K6ScenarioRunner.Point> p = pts;
            SwingUtilities.invokeLater(() -> {
                if (!id.equals(selectedId()) || !tx.equals(graphScope.getSelectedItem())) return;
                chart.setEmptyText("Aucune mesure pour cette transaction");
                chart.setPoints(p);
            });
        }, "K6-Results-Series").start();
    }

    // =====================================================================
    // Summary and comparison
    // =====================================================================

    private String summaryHtml(K6RunResults.Result r) {
        String date = new SimpleDateFormat("dd/MM/yyyy HH:mm:ss").format(new Date(r.getStartedAt()));
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:12px;margin:10px'>");
        h.append("<p style='font-size:14px'><b><font color='").append(r.getSuccess() ? "#2e9650" : "#c62828").append("'>")
                .append(r.getSuccess() ? "✔ Test réussi" : "✖ Test en échec").append("</font></b> <font color='#6e6e6e'>· ")
                .append(esc(r.getReason())).append("</font></p>");
        h.append("<table cellpadding='3'>");
        row(h, "Nom", esc(r.getLabel()));
        row(h, "Scénario NeoLoad", esc(r.getScenario()) + " · exécuté par k6 en local");
        row(h, "Début / durée", date + " · " + K6RunResults.fmtDuration(r.getDurationSeconds()));
        row(h, "Charge", r.getMaxVus() + " VU max (" + r.getLoadPercent() + " % des " + r.getNeoloadMaxVus() + " VU NeoLoad)");
        row(h, "Options", "durée max " + (r.getMaxDurationSeconds() > 0 ? K6RunResults.fmtDuration(r.getMaxDurationSeconds()) : "scénario")
                + " · think times " + (r.getThinkTimes() ? "joués" : "non joués") + " · SLA " + (r.getApplySla() ? "appliqués" : "ignorés"));
        row(h, "Cibles", esc(String.join(", ", r.getTargets())));
        h.append("</table>");
        h.append("<table cellpadding='6' cellspacing='4'><tr>");
        kpi(h, "Requêtes", String.valueOf(r.getRequests()), false);
        kpi(h, "Débit moyen", String.format(Locale.ROOT, "%.1f req/s", r.getRps()), false);
        kpi(h, "Temps moyen", ms(r.getAvgMs()) + " ms", false);
        kpi(h, "p95", ms(r.getP95Ms()) + " ms", false);
        kpi(h, "Erreurs", String.format(Locale.ROOT, "%.2f %%", r.getErrorRate() * 100), r.getErrorRate() > 0);
        kpi(h, "Itérations", String.valueOf(r.getIterations()), false);
        h.append("</tr></table>");
        List<K6RunResults.TxStats> slow = new ArrayList<>(r.getTransactions());
        slow.sort((a, b) -> Double.compare(b.getP95Ms(), a.getP95Ms()));
        if (!slow.isEmpty()) {
            h.append("<p><b>Transactions les plus lentes (p95)</b></p><table cellpadding='3'>");
            for (K6RunResults.TxStats t : slow.subList(0, Math.min(5, slow.size()))) {
                h.append("<tr><td>").append(esc(t.getName())).append("</td><td align='right'>").append(ms(t.getP95Ms())).append(" ms</td><td>")
                        .append(t.getErrors() > 0 ? "<font color='#c62828'>" + t.getErrors() + " erreur(s)</font>" : "").append("</td></tr>");
            }
            h.append("</table>");
        }
        if (!r.getPopulations().isEmpty()) {
            h.append("<p><b>Populations</b></p><table cellpadding='3'><tr><td><font color='#6e6e6e'>Population</font></td><td><font color='#6e6e6e'>Itérations</font></td>"
                    + "<td><font color='#6e6e6e'>Requêtes</font></td><td><font color='#6e6e6e'>Erreurs</font></td></tr>");
            for (K6ScenarioRunner.PopulationStat p : r.getPopulations()) h.append("<tr><td>").append(esc(p.getPopulation())).append("</td><td align='right'>")
                    .append(p.getIterations()).append("</td><td align='right'>").append(p.getRequests()).append("</td><td align='right'>")
                    .append(p.getErrors() > 0 ? "<font color='#c62828'>" + p.getErrors() + "</font>" : "0").append("</td></tr>");
            h.append("</table>");
        }
        h.append("<p><b>Seuils SLA</b> ");
        if (r.getThresholds().isEmpty()) h.append("<font color='#6e6e6e'>aucun</font>");
        for (K6ScenarioRunner.ThresholdStat t : r.getThresholds()) h.append("&nbsp; <font color='").append(Boolean.TRUE.equals(t.getFailed()) ? "#c62828'>✖" : "#2e9650'>✔")
                .append(" ").append(esc(t.getMetric())).append(" ").append(esc(t.getConditions())).append("</font>");
        h.append("</p>");
        if (r.getError() != null) h.append("<p><font color='#c62828'>").append(esc(r.getError())).append("</font></p>");
        return h.append("</body></html>").toString();
    }

    private void showComparison() {
        K6RunResults.Result cur = selected();
        int ri = referenceCombo.getSelectedIndex();
        K6RunResults.Result ref = ri < 0 || ri >= results.size() ? null : results.get(ri);
        if (cur == null || ref == null || ref.getId().equals(cur.getId())) {
            compareHead.setText("<html><body style='font-family:sans-serif;margin:8px'><font color='#6e6e6e'>"
                    + (results.size() < 2 ? "Il faut au moins deux runs pour comparer." : "Choisissez un run de référence différent du run affiché.") + "</font></body></html>");
            compareModel.set(Collections.emptyList());
            return;
        }
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:12px;margin:8px'>");
        h.append("<font color='#6e6e6e'>Référence :</font> <b>").append(esc(ref.getLabel())).append("</b> &nbsp;→&nbsp; <font color='#6e6e6e'>comparé :</font> <b>")
                .append(esc(cur.getLabel())).append("</b><table cellpadding='6' cellspacing='4'><tr>");
        delta(h, "Δ Temps moyen", cur.getAvgMs() - ref.getAvgMs(), " ms", true);
        delta(h, "Δ p95", cur.getP95Ms() - ref.getP95Ms(), " ms", true);
        delta(h, "Δ Erreurs", (cur.getErrorRate() - ref.getErrorRate()) * 100, " pts", true);
        delta(h, "Δ Débit", cur.getRps() - ref.getRps(), " req/s", false);
        h.append("</tr></table></body></html>");
        compareHead.setText(h.toString());
        Map<String, K6RunResults.TxStats> refTx = new LinkedHashMap<>();
        for (K6RunResults.TxStats t : ref.getTransactions()) refTx.put(t.getName(), t);
        List<Object[]> rows = new ArrayList<>();
        for (K6RunResults.TxStats t : cur.getTransactions()) {
            K6RunResults.TxStats o = refTx.remove(t.getName());
            long pct = o == null || o.getP95Ms() == 0 ? 0 : Math.round((t.getP95Ms() - o.getP95Ms()) * 100 / o.getP95Ms());
            String gap = o == null || o.getP95Ms() == 0 ? "nouvelle" : pct == 0 ? "0 %" : String.format(Locale.ROOT, "%+d %%", pct);
            rows.add(new Object[]{t.getName(), o == null ? null : ms(o.getP95Ms()), ms(t.getP95Ms()), gap,
                    o == null ? null : ms(o.getAvgMs()), ms(t.getAvgMs()), o == null ? null : o.getErrors(), t.getErrors()});
        }
        for (K6RunResults.TxStats o : refTx.values()) rows.add(new Object[]{o.getName(), ms(o.getP95Ms()), null, "absente", ms(o.getAvgMs()), null, o.getErrors(), null});
        compareModel.set(rows);
    }

    private static void delta(StringBuilder h, String label, double v, String unit, boolean lowerIsBetter) {
        String color = Math.abs(v) < 0.005 ? "#222222" : (v < 0) == lowerIsBetter ? "#2e9650" : "#c62828";
        h.append("<td bgcolor='#f4f4f2'><font color='#6e6e6e'>").append(label).append("</font><br><b><font size='+1' color='").append(color).append("'>")
                .append(String.format(Locale.ROOT, "%+.1f", v)).append(unit).append("</font></b></td>");
    }

    private static void kpi(StringBuilder h, String label, String value, boolean bad) {
        h.append("<td bgcolor='#f4f4f2'><font color='#6e6e6e'>").append(label).append("</font><br><b><font size='+1'")
                .append(bad ? " color='#c62828'" : "").append(">").append(value).append("</font></b></td>");
    }

    private static void row(StringBuilder h, String k, String v) {
        h.append("<tr valign='top'><td><font color='#6e6e6e'>").append(k).append("</font></td><td>").append(v).append("</td></tr>");
    }

    private static long ms(double v) { return Math.round(v); }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // =====================================================================
    // Actions
    // =====================================================================

    private void exportHtml() {
        K6RunResults.Result r = selected();
        if (r == null) return;
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new File(System.getProperty("user.home"), "k6-" + r.getId() + ".html"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        try {
            Files.write(fc.getSelectedFile().toPath(), K6RunResults.html(r).getBytes(StandardCharsets.UTF_8));
            Desktop.getDesktop().browse(fc.getSelectedFile().toURI());
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Export impossible : " + ex.getMessage(), "Exporter HTML", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void exportCsv() {
        K6RunResults.Result r = selected();
        if (r == null) return;
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new File(System.getProperty("user.home"), "k6-" + r.getId() + "-valeurs.csv"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        StringBuilder sb = new StringBuilder("Transaction;Nb;Min;Moy;p50;p90;p95;p99;Max;Erreurs\n");
        for (K6RunResults.TxStats t : r.getTransactions()) {
            sb.append('"').append(t.getName().replace("\"", "\"\"")).append('"').append(';').append(t.getCount()).append(';')
                    .append(ms(t.getMinMs())).append(';').append(ms(t.getAvgMs())).append(';').append(ms(t.getP50Ms())).append(';')
                    .append(ms(t.getP90Ms())).append(';').append(ms(t.getP95Ms())).append(';').append(ms(t.getP99Ms())).append(';')
                    .append(ms(t.getMaxMs())).append(';').append(t.getErrors()).append('\n');
        }
        try {
            Files.write(fc.getSelectedFile().toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Export impossible : " + ex.getMessage(), "Exporter CSV", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void rename() {
        K6RunResults.Result r = selected();
        if (r == null) return;
        Object name = JOptionPane.showInputDialog(this, "Nom du résultat (vide = nom automatique) :", "Renommer", JOptionPane.PLAIN_MESSAGE, null, null, r.getName());
        if (name == null) return;
        try {
            K6RunResults.rename(root, r.getId(), name.toString());
            reload(r.getId());
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Renommage impossible : " + ex.getMessage(), "Renommer", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void delete() {
        K6RunResults.Result r = selected();
        if (r == null) return;
        int ok = JOptionPane.showConfirmDialog(this, "<html>Supprimer définitivement le résultat <b>" + esc(r.getLabel()) + "</b> ?<br>"
                + "Son dossier (mesures, journal) est effacé, sans retour possible.</html>", "Supprimer", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (ok != JOptionPane.YES_OPTION) return;
        try {
            K6RunResults.delete(root, r.getId());
            reload(null);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Suppression impossible : " + ex.getMessage(), "Supprimer", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** Sends the run to the results analyzer (Claude Code, local web page) as NeoLoad-like results data. */
    private void analyze() {
        K6RunResults.Result r = selected();
        if (r == null) return;
        String claude = NeoLoadGuiInjector.detectClaudeCode();
        if (claude == null) {
            JOptionPane.showMessageDialog(this, "Claude Code est introuvable : l'analyse IA utilise la commande « claude » installée sur ce poste.",
                    "Analyser avec l'IA", JOptionPane.WARNING_MESSAGE);
            return;
        }
        com.neotys.k6.analyzer.ResultsData d = new com.neotys.k6.analyzer.ResultsData();
        d.testName = "k6 — " + r.getLabel();
        d.scenarioName = r.getScenario();
        d.testDate = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(r.getStartedAt()));
        d.duration = K6RunResults.fmtDuration(r.getDurationSeconds());
        d.neoloadVersion = "k6 (exécution locale du scénario NeoLoad converti)";
        d.resultId = r.getId();
        d.totalUsers = r.getMaxVus();
        d.totalRequests = (int) r.getRequests();
        d.totalIterations = (int) r.getIterations();
        d.errorRate = r.getErrorRate() * 100;
        d.totalErrors = (int) Math.round(r.getRequests() * r.getErrorRate());
        d.avgRequestResponseTime = r.getAvgMs() / 1000.0;
        d.avgRequestsPerSec = r.getRps();
        for (K6RunResults.TxStats t : r.getTransactions()) {
            com.neotys.k6.analyzer.ResultsData.TransactionStat s = new com.neotys.k6.analyzer.ResultsData.TransactionStat();
            s.name = t.getName();
            s.userPath = r.getScenario();
            s.count = (int) t.getCount();
            s.errors = (int) t.getErrors();
            s.errorPercent = t.getCount() == 0 ? 0 : t.getErrors() * 100.0 / t.getCount();
            s.min = sec(t.getMinMs()); s.avg = sec(t.getAvgMs()); s.max = sec(t.getMaxMs());
            s.p50 = sec(t.getP50Ms()); s.p95 = sec(t.getP95Ms()); s.p99 = sec(t.getP99Ms());
            s.avg90 = sec(t.getP90Ms()); s.stdDev = "";
            d.transactions.add(s);
        }
        for (K6ScenarioRunner.ErrorStat e : r.getErrors()) {
            com.neotys.k6.analyzer.ResultsData.ErrorEntry x = new com.neotys.k6.analyzer.ResultsData.ErrorEntry();
            x.message = e.getRequest() + " → " + e.getStatus() + (e.getError() == null ? "" : " (" + e.getError() + ")");
            x.count = (int) e.getCount();
            x.userPath = r.getScenario();
            x.transaction = "";
            d.topErrors.add(x);
        }
        for (K6ScenarioRunner.ThresholdStat t : r.getThresholds()) {
            if (Boolean.TRUE.equals(t.getFailed())) d.alerts.add("Seuil SLA dépassé : " + t.getMetric() + " " + t.getConditions());
        }
        d.rawSummaryText = K6RunResults.log(root, r.getId());
        aiButton.setEnabled(false);
        new Thread(() -> {
            try {
                com.neotys.k6.analyzer.AnalyzerLauncher.launchWithClaudeCode(d, claude);
            } catch (Exception ex) {
                NeoLoadK6Agent.log("K6 results: analyzer failed: " + ex);
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, "Analyse impossible : " + ex.getMessage(),
                        "Analyser avec l'IA", JOptionPane.ERROR_MESSAGE));
            } finally {
                SwingUtilities.invokeLater(() -> aiButton.setEnabled(true));
            }
        }, "K6-Results-AI").start();
    }

    private static String sec(double ms) { return String.format(Locale.ROOT, "%.3f", ms / 1000.0); }

    // =====================================================================
    // Debug channel
    // =====================================================================

    void debugSelect(int index) { if (index >= 0 && index < resultCombo.getItemCount()) resultCombo.setSelectedIndex(index); }

    void debugTab(String name) { int i = tabs.indexOfTab(name); if (i >= 0) tabs.setSelectedIndex(i); }

    void debugReference(int index) { if (index >= 0 && index < referenceCombo.getItemCount()) referenceCombo.setSelectedIndex(index); }

    void debugScope(String tx) { graphScope.setSelectedItem(tx); }

    // =====================================================================
    // Tables
    // =====================================================================

    private static final class Model extends AbstractTableModel {
        private final String[] cols;
        private final List<Object[]> rows = new ArrayList<>();

        Model(String... cols) { this.cols = cols; }

        void set(List<Object[]> r) { rows.clear(); rows.addAll(r); fireTableDataChanged(); }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) { return rows.get(r)[c]; }
        @Override public Class<?> getColumnClass(int c) {
            for (Object[] row : rows) if (row[c] != null) return row[c].getClass();
            return Object.class;
        }
    }

    private static final class Renderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean f, int row, int col) {
            super.getTableCellRendererComponent(t, v == null ? "—" : v, sel, f, row, col);
            setHorizontalAlignment(v instanceof Number || (v instanceof String && ((String) v).matches("[+-]\\d+ %")) ? RIGHT : LEFT);
            if (!sel) {
                String text = v == null ? "" : v.toString();
                String header = t.getColumnName(col);
                boolean bad = text.startsWith("✖") || text.startsWith("+") && text.endsWith("%")
                        || (header.startsWith("Erreur") && v instanceof Number && ((Number) v).longValue() > 0)
                        || (header.equals("Statut") && v instanceof Number);
                boolean good = text.startsWith("✔") || text.startsWith("-") && text.endsWith("%");
                setForeground(bad ? KO : good ? OK : new Color(30, 30, 30));
            }
            return this;
        }
    }
}

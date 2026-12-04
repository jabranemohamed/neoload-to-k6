package com.neotys.k6.gui;

import com.neotys.k6.validate.K6RunResults;
import com.neotys.k6.validate.K6ScenarioRunner;

import javax.swing.*;
import javax.swing.event.HyperlinkEvent;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.text.html.HTMLDocument;
import java.awt.*;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.URL;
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
    private final JScrollPane summaryScroll = new JScrollPane(summary);
    /** Draws the summary's small chart into an image (the HTML of a JEditorPane cannot hold a component). */
    private final K6LineChart miniChart = new K6LineChart();
    /** "imageCache" of the summary document: the chart image, served under a fake file: URL (no DNS lookup). */
    private final Hashtable<URL, Image> summaryImages = new Hashtable<>();
    private int chartSeq;
    private int renderedWidth;
    /** True while the summary is generated for the clipboard or a printout: every observation, no navigation link. */
    private boolean exporting;
    /** While printing: the off-screen pane that receives the chart image; null = the summary (or a PNG file when exporting). */
    private JEditorPane chartTarget;
    /** All the observations of the summary, not only the first 3 (reset when another run is shown). */
    private boolean showAllNotes;
    private final JButton copyButton = new JButton("Copier le résumé");
    private final JButton copyTextButton = new JButton("Copier en texte");
    private final JButton printButton = new JButton("Imprimer…");
    private final JLabel copiedLabel = new JLabel(" ");
    private final javax.swing.Timer copiedTimer = new javax.swing.Timer(2500, e -> copiedLabel.setText(" "));
    private final javax.swing.Timer resizeTimer = new javax.swing.Timer(250, e -> {
        try {
            K6RunResults.Result r = selected();
            if (r != null) renderSummary(r, true);
        } catch (Throwable ex) { NeoLoadK6Agent.log("K6 results: summary resize failed: " + ex); }
    });
    private final Model valuesModel = new Model("Transaction", "Nb", "Min", "Moy", "p50", "p90", "p95", "p99", "Max", "Erreurs");
    private final K6LineChart chart = new K6LineChart();
    private final JCheckBox cVus = new JCheckBox("VU actifs", true), cRps = new JCheckBox("Requêtes/s", true),
            cP95 = new JCheckBox("p95 (ms)", true), cAvg = new JCheckBox("Moyenne (ms)"), cErr = new JCheckBox("Erreurs/s");
    private final JComboBox<String> graphScope = new JComboBox<>();
    private final Model errorsModel = new Model("Requête", "Statut", "Erreur k6", "Nombre");
    private final Model slaModel = new Model("Seuil k6 (profil SLA NeoLoad)", "Condition", "Valeur mesurée", "État");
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

        JPanel summaryTab = new JPanel(new BorderLayout());
        JPanel summaryBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 3));
        copiedLabel.setForeground(OK);
        copiedTimer.setRepeats(false);
        summaryBar.add(copiedLabel);
        copyButton.setToolTipText("Copier le résumé avec sa mise en forme et sa courbe (à coller dans un mail, Word, Teams…)");
        copyButton.addActionListener(e -> copySummary(true));
        copyTextButton.setToolTipText("Copier le résumé en texte brut");
        copyTextButton.addActionListener(e -> copySummary(false));
        printButton.addActionListener(e -> printSummary());
        for (JButton b : new JButton[]{copyButton, copyTextButton, printButton}) summaryBar.add(b);
        summaryTab.add(summaryBar, BorderLayout.NORTH);
        summaryTab.add(summaryScroll, BorderLayout.CENTER);
        tabs.addTab("Résumé", summaryTab);
        summaryScroll.setBorder(BorderFactory.createEmptyBorder());
        // a fixed width: the scrollbar appearing after a render would otherwise make the page wider than the tab
        summaryScroll.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS);
        summaryScroll.getVerticalScrollBar().setUnitIncrement(16);
        ((HTMLDocument) summary.getDocument()).getStyleSheet().addRule("a { color: #1a5fb4; text-decoration: none; }");
        summary.addHyperlinkListener(this::onSummaryLink);
        resizeTimer.setRepeats(false);
        // the chart image is drawn at the width of the tab: redraw it when the tab is resized
        summaryScroll.getViewport().addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) {
                int w = e.getComponent().getWidth();
                // narrower: redraw at once (the chart would overflow); wider: only when it is worth it
                if (w > 200 && (w < renderedWidth || w - renderedWidth > 30)) resizeTimer.restart();
            }
        });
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
        for (JButton b : new JButton[]{compareButton, htmlButton, aiButton, renameButton, deleteButton, copyButton, copyTextButton, printButton}) b.setEnabled(on);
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
        showAllNotes = false;
        renderSummary(r, false);
        List<Object[]> v = new ArrayList<>();
        for (K6RunResults.TxStats t : r.getTransactions()) v.add(new Object[]{t.getName(), t.getCount(), ms(t.getMinMs()), ms(t.getAvgMs()), ms(t.getP50Ms()),
                ms(t.getP90Ms()), ms(t.getP95Ms()), ms(t.getP99Ms()), ms(t.getMaxMs()), t.getErrors()});
        valuesModel.set(v);
        List<Object[]> e = new ArrayList<>();
        for (K6ScenarioRunner.ErrorStat x : r.getErrors()) e.add(new Object[]{x.getRequest(), x.getStatus(), x.getError() == null ? "" : x.getError(), x.getCount()});
        errorsModel.set(e);
        tabs.setTitleAt(3, e.isEmpty() ? "Erreurs" : "Erreurs (" + e.size() + ")");
        List<Object[]> s = new ArrayList<>();
        for (K6ScenarioRunner.ThresholdStat t : r.getThresholds()) {
            String measured = K6RunResults.measured(r, t);
            s.add(new Object[]{t.getMetric(), t.getConditions(), measured == null ? "—" : measured,
                    t.getFailed() == null ? "—" : t.getFailed() ? "✖ dépassé" : "✔ respecté"});
        }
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
            // default reference: the previous comparable run (same scenario and load, one finished iteration at least),
            // else the previous run of the same scenario, else the next one in the list
            int cur = resultCombo.getSelectedIndex(), ref = results.indexOf(K6RunResults.reference(r, results));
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

    private static final String RED = "#c62828", GREEN = "#2e9650", AMBER = "#b26a00", GREY = "#6e6e6e";

    /** Fills the summary for the current width of the tab ([keepScroll]: after a resize, stay where the user was). */
    private void renderSummary(K6RunResults.Result r, boolean keepScroll) {
        JScrollBar bar = summaryScroll.getVerticalScrollBar();
        int at = bar.getValue();
        int w = summaryScroll.getViewport().getWidth();
        renderedWidth = w > 200 ? w : 0;
        summary.setText(summaryHtml(r, w > 200 ? w : 1000));
        summary.setCaretPosition(0);
        if (keepScroll) SwingUtilities.invokeLater(() -> bar.setValue(at));
    }

    /**
     * Links of the summary: "tab:<index>" opens a sub-tab, "tx:<index>" the curves of a transaction in Graphiques,
     * "notes:all" / "notes:less" shows all the observations or only the first 3.
     */
    private void onSummaryLink(HyperlinkEvent e) {
        if (e.getEventType() != HyperlinkEvent.EventType.ACTIVATED || e.getDescription() == null) return;
        String d = e.getDescription();
        try {
            if (d.startsWith("notes:")) {
                showAllNotes = d.equals("notes:all");
                K6RunResults.Result r = selected();
                if (r != null) renderSummary(r, true);
            } else if (d.startsWith("tab:")) {
                tabs.setSelectedIndex(Integer.parseInt(d.substring(4)));
            } else if (d.startsWith("tx:")) {
                K6RunResults.Result r = selected();
                int i = Integer.parseInt(d.substring(3));
                if (r == null || i < 0 || i >= r.getTransactions().size()) return;
                graphScope.setSelectedItem(r.getTransactions().get(i).getName());
                tabs.setSelectedIndex(tabOf("Graphiques"));
            }
        } catch (RuntimeException ex) {
            NeoLoadK6Agent.log("K6 results: summary link " + d + " failed: " + ex);
        }
    }

    /** Index of the sub-tab whose title starts with [name] ("Erreurs" also matches "Erreurs (3)"). */
    private int tabOf(String name) {
        for (int i = 0; i < tabs.getTabCount(); i++) if (tabs.getTitleAt(i).startsWith(name)) return i;
        return 0;
    }

    /**
     * Summary of a run, in the HTML a JEditorPane can show (HTML 3.2, tables, no CSS layout): verdict banner with
     * « Peut-on se fier à ce run ? » and its three axes, key figures, comparison with the reference run, observations,
     * small chart (an image), slowest pages, main errors, populations, run conditions and SLA thresholds, command, links.
     * While {@link #exporting} (copy to the clipboard), no navigation link and the chart is a PNG file.
     */
    private String summaryHtml(K6RunResults.Result r, int width) {
        String status = r.getStatus();
        boolean failed = "failed".equals(status), partial = "partial".equals(status);
        String accent = failed ? RED : partial ? "#d98a00" : GREEN;
        String light = failed ? "#fbeaea" : partial ? "#fdf3e1" : "#eaf5ec";
        String dark = failed ? "#8e1c1c" : partial ? "#8a5200" : "#1f6e3a";
        String duration = K6RunResults.fmtDuration(r.getDurationSeconds());
        long iterations = r.getFinishedIterations(), requests = r.getPlayedRequests();
        double failedRate = r.getFailedRate();
        K6RunResults.Trust trust = K6RunResults.trust(r);
        long start = r.getStartedAt();
        String when = new SimpleDateFormat("dd/MM/yyyy HH:mm:ss").format(new Date(start)) + " → "
                + new SimpleDateFormat("HH:mm:ss").format(new Date(start + r.getDurationSeconds() * 1000));

        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:12px;margin:10px'>");
        // 1. verdict (how k6 ended) and « Peut-on se fier à ce run ? »
        String answerColor = trustColor(trust.getLevel());
        h.append("<table width='100%' cellspacing='0' cellpadding='0'><tr><td width='6' bgcolor='").append(accent).append("'><font size='1'>&nbsp;</font></td>")
                .append("<td bgcolor='").append(light).append("'><table width='100%' cellspacing='0' cellpadding='8'><tr><td valign='middle'>")
                .append("<font color='").append(dark).append("'><b><span style='font-size:15px'>").append(K6RunResults.statusTitle(r)).append("</span></b></font><br>")
                .append("Peut-on se fier à ce run ? <b><font color='").append(answerColor).append("'>").append(esc(trust.getAnswer())).append("</font></b>")
                .append(" <font color='#555555'>— ").append(esc(trust.getReason())).append("</font></td>")
                .append("<td align='right' valign='middle'><font color='#555555'>").append(when)
                .append("<br>Scénario <b>").append(esc(r.getScenario())).append("</b> · ").append(esc(K6RunResults.loadText(r)))
                .append("</font></td></tr></table></td></tr></table>");
        // the three axes of the answer
        h.append("<table width='100%' cellspacing='6' cellpadding='5'><tr>");
        for (K6RunResults.Axis a : trust.getAxes()) {
            h.append("<td width='33%' valign='top' bgcolor='#f7f7f5'><b><font color='").append(axisColor(a.getLevel())).append("'>")
                    .append(axisMark(a.getLevel())).append("</font> ").append(esc(a.getName())).append("</b><br><span style='font-size:11px;color:#555555'>")
                    .append(esc(a.getText())).append("</span></td>");
        }
        h.append("</tr></table>");
        // 2. key figures
        K6ScenarioRunner.ThresholdStat durationSla = null;
        for (K6ScenarioRunner.ThresholdStat t : r.getThresholds()) if (durationSla == null && t.getMetric().startsWith("http_req_duration")) durationSla = t;
        boolean durationSlaFailed = durationSla != null && Boolean.TRUE.equals(durationSla.getFailed());
        String p95Sub = durationSla != null ? "seuil " + esc(durationSla.getConditions()) + (durationSlaFailed ? " ✖" : Boolean.FALSE.equals(durationSla.getFailed()) ? " ✔" : "")
                : r.getApplySla() ? "aucun seuil SLA" : "SLA ignorés";
        long errorCount = r.getFailedRequests();
        int peak = K6RunResults.peakVus(r);
        // run cut short before all the VUs started: divide by the VUs that ran (the peak); otherwise every VU of the
        // populations ran at some point, even when populations do not overlap (maxVus is their sum)
        boolean belowPlan = peak > 0 && peak < r.getMaxVus() && ("stopped".equals(r.getEnding()) || "max-duration".equals(r.getEnding()));
        int perVuDivisor = belowPlan ? peak : Math.max(1, r.getMaxVus());
        String iterSub = iterations > 0 ? "≈ " + perVu((double) iterations / perVuDivisor) + (belowPlan ? " par VU actif" : " par VU")
                : requests > 0 ? "1ère itération non finie" : "aucune requête";
        h.append("<table width='100%' cellspacing='6' cellpadding='6'><tr>");
        kpi(h, "Requêtes", K6RunResults.group(requests), K6RunResults.fmtRate(r.getRps()) + " en moyenne", null);
        kpi(h, "Temps moyen", K6RunResults.fmtMs(r.getAvgMs()), "par requête", null);
        kpi(h, "p95", K6RunResults.fmtMs(r.getP95Ms()), p95Sub, durationSlaFailed ? RED : null);
        kpi(h, "Erreurs", K6RunResults.fmtPct(failedRate), failedRate == 0 && requests > 0 ? "aucune sur " + K6RunResults.group(requests) + " requêtes"
                : K6RunResults.group(errorCount) + " sur " + K6RunResults.group(requests) + " requêtes", failedRate > 0 ? RED : requests > 0 ? GREEN : null);
        kpi(h, "Itérations terminées", K6RunResults.group(iterations), iterSub, iterations == 0 ? AMBER : null);
        kpi(h, "Durée", duration, r.getMaxDurationSeconds() > 0 ? "max autorisée " + K6RunResults.fmtDuration(r.getMaxDurationSeconds()) : "durée du scénario", null);
        h.append("</tr></table>");
        // comparison with the previous comparable run (same scenario, same load, at least one finished iteration)
        K6RunResults.Result ref = iterations > 0 ? K6RunResults.reference(r, results) : null;
        if (ref != null) {
            // one cell per figure: label and change on the first line, values below (no line break inside "+1,18 pt")
            h.append("<table width='100%' cellspacing='6' cellpadding='4'><tr><td width='20%' valign='top'><font color='").append(GREY)
                    .append("'>Par rapport au run du ").append(new SimpleDateFormat("dd/MM").format(new Date(ref.getStartedAt())))
                    .append("&nbsp;à&nbsp;").append(new SimpleDateFormat("HH'h'mm").format(new Date(ref.getStartedAt())))
                    .append("<br>(même scénario, même charge)</font>").append(link("<br>", "tab:" + tabOf("Comparaison"), "Comparaison →")).append("</td>");
            for (K6RunResults.Delta d : K6RunResults.compare(r, ref)) {
                String c = !d.getSignificant() ? GREY : d.getWorse() ? RED : GREEN;
                h.append("<td width='20%' valign='top' bgcolor='#f7f7f5'>").append(esc(d.getLabel())).append(" &nbsp;<font color='").append(c).append("'>")
                        .append(d.getSignificant() ? "<b>" : "").append(d.getChange()).append(d.getSignificant() ? "</b>" : "")
                        .append("</font><br><span style='font-size:11px;color:#555555'>").append(d.getBefore()).append(" → ").append(d.getAfter()).append("</span></td>");
            }
            h.append("</tr></table>");
        }
        // 3. observations: at most 3 unless the user asked for all of them
        List<K6RunResults.Note> notes = K6RunResults.notes(r);
        if (!notes.isEmpty()) {
            section(h, "Constats", null, null, null);
            int shownNotes = showAllNotes || exporting ? notes.size() : Math.min(3, notes.size());
            h.append("<table width='100%' cellspacing='2' cellpadding='5'>");
            for (K6RunResults.Note n : notes.subList(0, shownNotes)) {
                String lv = n.getLevel();
                String bg = "ko".equals(lv) ? "#fbeaea" : "warn".equals(lv) ? "#fdf3e1" : "#eef3fb";
                String fg = "ko".equals(lv) ? "#8e1c1c" : "warn".equals(lv) ? "#8a5200" : "#1d4f8a";
                h.append("<tr><td width='78' valign='top' bgcolor='").append(bg).append("'><font color='").append(fg).append("'><b>")
                        .append(K6RunResults.levelLabel(lv).replace(" ", "&nbsp;")).append("</b></font></td><td bgcolor='").append(bg).append("'><font color='").append(fg).append("'>")
                        .append(esc(n.getText())).append("</font>");
                int tx = n.getTransaction() == null ? -1 : indexOfTransaction(r, n.getTransaction());
                if (tx >= 0) h.append(link(" &nbsp;", "tx:" + tx, "Voir sa courbe →"));
                else if (n.getTab() != null) h.append(link(" &nbsp;", "tab:" + tabOf(n.getTab()), esc(n.getTab()) + " →"));
                if (n.getAction() != null) h.append("<br><span style='font-size:11px;color:#555555'>Que faire : ").append(esc(n.getAction())).append("</span>");
                h.append("</td></tr>");
            }
            h.append("</table>");
            if (notes.size() > 3 && !exporting) {
                h.append(showAllNotes ? link("", "notes:less", "Afficher seulement les 3 premiers")
                        : link("", "notes:all", (notes.size() - 3) + " autre(s) constat(s) — afficher"));
            }
        }
        // 4. small chart
        if (!r.getPoints().isEmpty()) {
            section(h, "Déroulement", "VU actifs et p95 par seconde", "tab:" + tabOf("Graphiques"), "Ouvrir dans Graphiques →");
            // margins: body 10px each side (×1.3 in Swing CSS) + editor insets, with some slack
            h.append(chartImage(r, width - 50));
        }
        // 5. slowest pages
        List<K6RunResults.TxStats> all = r.getTransactions();
        List<K6RunResults.TxStats> slow = new ArrayList<>(all);
        slow.removeIf(t -> t.getCount() == 0);
        slow.sort((a, b) -> Double.compare(b.getP95Ms(), a.getP95Ms()));
        if (!slow.isEmpty()) {
            section(h, "Pages les plus lentes", "p95 des requêtes de chaque page", "tab:" + tabOf("Valeurs"), "Toutes les valeurs →");
            double max = Math.max(1, slow.get(0).getP95Ms()), median = K6RunResults.medianP95(r);
            int shown = Math.min(5, slow.size());
            boolean numbered = false;
            h.append("<table width='100%' cellspacing='0' cellpadding='4'><tr>").append(th("Transaction › page", "left")).append(th("Nb", "right"))
                    .append(th("Moy.", "right")).append("<td colspan='2'><font color='").append(GREY).append("'>p95</font></td>").append(th("Erreurs", "right")).append("</tr>");
            for (int i = 0; i < shown; i++) {
                K6RunResults.TxStats t = slow.get(i);
                String bg = i % 2 == 0 ? "#ffffff" : "#f6f6f4";
                boolean few = t.getCount() < K6RunResults.LOW_SAMPLES;
                boolean hot = K6RunResults.isOutlier(t.getP95Ms(), median);
                int pct = (int) Math.max(1, Math.min(100, Math.round(t.getP95Ms() * 100 / max)));
                // "A › B › /dir/sub/page.xhtml_1": B › page.xhtml_1 on the first line, then "A · /dir/sub/" in grey
                String page = K6RunResults.pageOf(t.getName()), parent = K6RunResults.parentOf(t.getName());
                int slash = page.startsWith("/") ? page.lastIndexOf('/') : -1; // only a URL path is split, not a transaction name
                String file = slash >= 0 && slash < page.length() - 1 ? page.substring(slash + 1) : page;
                String dir = slash > 0 && slash < page.length() - 1 ? page.substring(0, slash + 1) : "";
                String tx = parent.contains(" › ") ? parent.substring(parent.lastIndexOf(" › ") + 3) : parent;
                String above = parent.contains(" › ") ? parent.substring(0, parent.lastIndexOf(" › ")) : "";
                numbered |= file.matches(".*_\\d+$");
                String second = above.isEmpty() ? dir : dir.isEmpty() ? above : above + " · " + dir;
                h.append("<tr><td width='46%' bgcolor='").append(bg).append("'>")
                        .append(tx.isEmpty() ? "" : "<font color='#777777'>" + esc(shorten(tx, 60)) + " › </font>")
                        .append(exporting ? "<b>" + esc(shorten(file, 70)) + "</b>" : "<a href='tx:" + all.indexOf(t) + "'><b>" + esc(shorten(file, 70)) + "</b></a>")
                        .append(second.isEmpty() ? "" : "<br><span style='font-size:11px;color:#888888'>" + esc(shorten(second, 110)) + "</span>").append("</td>")
                        .append(td(bg, "right", K6RunResults.group(t.getCount())))
                        .append(td(bg, "right", K6RunResults.fmtMs(t.getAvgMs())))
                        .append("<td width='22%' bgcolor='").append(bg).append("'>").append(bar(pct, hot ? "#e07b39" : "#a6a6a2")).append("</td>")
                        .append(td(bg, "right", (hot ? "<b><font color='#b4531c'>" + K6RunResults.fmtMs(t.getP95Ms()) + "</font></b>" : K6RunResults.fmtMs(t.getP95Ms()))
                                + (few ? "<br><span style='font-size:11px;color:" + AMBER + "'>= max (n&nbsp;&lt;&nbsp;" + K6RunResults.LOW_SAMPLES + ")</span>" : "")))
                        .append(td(bg, "right", t.getErrors() > 0 ? "<b><font color='" + RED + "'>" + K6RunResults.group(t.getErrors()) + "</font></b>" : "0"))
                        .append("</tr>");
            }
            h.append("</table><span style='font-size:11px;color:#888888'>")
                    .append(slow.size() > shown ? shown + " pages sur " + slow.size() + " · " : "")
                    .append(numbered ? "« _1 », « _2 » : NeoLoad numérote les pages de même nom · " : "")
                    .append("p95 = max : moins de " + K6RunResults.LOW_SAMPLES + " mesures, le p95 est la valeur la plus haute")
                    .append(exporting ? "" : " · cliquer une page affiche sa courbe dans Graphiques").append("</span>");
        }
        // 6. main errors
        if (!r.getErrors().isEmpty()) {
            List<K6ScenarioRunner.ErrorStat> errs = new ArrayList<>(r.getErrors());
            errs.sort((a, b) -> Long.compare(b.getCount(), a.getCount()));
            section(h, "Erreurs principales", null, "tab:" + tabOf("Erreurs"), "Toutes les erreurs (" + errs.size() + ") →");
            h.append("<table width='100%' cellspacing='0' cellpadding='4'><tr>").append(th("Requête", "left")).append(th("Statut", "left"))
                    .append(th("Erreur k6", "left")).append(th("Nombre", "right")).append("</tr>");
            for (int i = 0; i < Math.min(3, errs.size()); i++) {
                K6ScenarioRunner.ErrorStat x = errs.get(i);
                String bg = i % 2 == 0 ? "#ffffff" : "#f6f6f4";
                h.append("<tr>").append(td(bg, "left", esc(shorten(x.getRequest(), 110)))).append(td(bg, "left", String.valueOf(x.getStatus())))
                        .append(td(bg, "left", "<font color='" + GREY + "'>" + esc(x.getError() == null ? "" : x.getError()) + "</font>"))
                        .append(td(bg, "right", "<b><font color='" + RED + "'>" + K6RunResults.group(x.getCount()) + "</font></b>")).append("</tr>");
            }
            h.append("</table>");
        }
        // 7. populations | run conditions and SLA thresholds
        h.append("<table width='100%' cellspacing='0' cellpadding='0'><tr><td width='50%' valign='top'>");
        if (!r.getPopulations().isEmpty()) {
            section(h, "Populations", null, null, null);
            h.append("<table width='100%' cellspacing='0' cellpadding='3'><tr>").append(th("Population", "left")).append(th("Itérations", "right"))
                    .append(th("Requêtes", "right")).append(th("Erreurs", "right")).append("</tr>");
            for (K6ScenarioRunner.PopulationStat p : r.getPopulations()) {
                h.append("<tr><td>").append(esc(p.getPopulation())).append("</td><td align='right'>")
                        .append(p.getIterations() == 0 ? "<font color='" + AMBER + "'>0</font>" : K6RunResults.group(p.getIterations()))
                        .append("</td><td align='right'>").append(K6RunResults.group(p.getRequests())).append("</td><td align='right'>")
                        .append(p.getErrors() > 0 ? "<b><font color='" + RED + "'>" + K6RunResults.group(p.getErrors()) + "</font></b>" : "0").append("</td></tr>");
            }
            h.append("</table>");
        }
        h.append("</td><td width='3%'>&nbsp;</td><td width='47%' valign='top'>");
        section(h, "Conditions du run", null, null, null);
        h.append("Think times <b>").append(r.getThinkTimes() ? "joués" : "non joués").append("</b> · SLA <b>").append(r.getApplySla() ? "appliqués" : "ignorés")
                .append("</b> · durée max&nbsp;<b>").append(r.getMaxDurationSeconds() > 0 ? K6RunResults.fmtDuration(r.getMaxDurationSeconds()) : "celle du scénario")
                .append("</b><br>Exécuté par k6 sur ce poste");
        if (!r.getTargets().isEmpty()) {
            h.append("<br><font color='").append(GREY).append("'>Cibles :</font> ");
            for (String t : r.getTargets()) {
                String host = t.replaceFirst("^[A-Za-z][A-Za-z0-9+.-]*://", "").replaceAll("/+$", "");
                h.append("<span style='background-color:#e8edf4;color:#33475b'>&nbsp;").append(esc(host)).append("&nbsp;</span> ");
            }
        }
        h.append("<br><font color='").append(GREY).append("'>Seuils SLA :</font> ");
        if (r.getThresholds().isEmpty()) h.append(r.getApplySla() ? "aucun dans le scénario" : "non appliqués pour ce run (option SLA désactivée)");
        for (K6ScenarioRunner.ThresholdStat t : r.getThresholds()) {
            String measured = K6RunResults.measured(r, t);
            h.append("<br>&nbsp;&nbsp;<font color='").append(Boolean.TRUE.equals(t.getFailed()) ? RED : Boolean.FALSE.equals(t.getFailed()) ? GREEN : GREY).append("'>")
                    .append(Boolean.TRUE.equals(t.getFailed()) ? "✖" : Boolean.FALSE.equals(t.getFailed()) ? "✔" : "–").append("</font> ")
                    .append(esc(t.getMetric())).append(" ").append(esc(t.getConditions()))
                    .append(measured == null ? "" : " <font color='" + GREY + "'>— mesuré " + esc(measured) + "</font>");
        }
        h.append("</td></tr></table>");
        // 8. command and folder (full width: long paths)
        if (!r.getCommand().isEmpty() || root != null) {
            h.append("<p style='margin-top:12px;margin-bottom:0'>");
            if (!r.getCommand().isEmpty()) h.append("<font color='").append(GREY).append("'>Commande k6 :</font> <span style='font-family:monospace;font-size:11px'>")
                    .append(esc(K6RunResults.commandLine(r.getCommand()))).append("</span>");
            if (root != null) h.append(r.getCommand().isEmpty() ? "" : "<br>").append("<font color='").append(GREY).append("'>Dossier du résultat :</font> ")
                    .append("<span style='font-size:11px'>").append(esc(root.resolve(r.getId()).toString())).append("</span>");
            h.append("</p>");
        }
        // 9. links to the other tabs
        if (!exporting) {
            h.append("<p style='margin-top:14px'><font color='").append(GREY).append("'>Voir aussi :</font>");
            String[][] links = {{"Graphiques", "Graphiques"}, {"Valeurs", "Valeurs"},
                    {"Erreurs", r.getErrors().isEmpty() ? "Erreurs (0)" : "Erreurs (" + r.getErrors().size() + ")"},
                    {"Seuils (SLA)", "Seuils SLA"}, {"Journal k6", "Journal k6"}, {"Comparaison", "Comparer à un autre run"}};
            for (String[] l : links) h.append(" &nbsp; <a href='tab:").append(tabOf(l[0])).append("'>").append(l[1]).append(" →</a>");
            h.append("</p>");
        }
        return h.append("</body></html>").toString();
    }

    /** A navigation link of the summary, after [before]; nothing while exporting (the copied summary has no tabs). */
    private String link(String before, String href, String label) {
        return exporting ? "" : before + "<a href='" + href + "'>" + label + "</a>";
    }

    private static String trustColor(String level) {
        switch (level) {
            case "ok": return GREEN;
            case "reserve": case "no": return AMBER;
            default: return RED;
        }
    }

    private static String axisColor(String level) {
        switch (level) {
            case "ok": return GREEN;
            case "warn": return AMBER;
            case "ko": return RED;
            default: return "#999999";
        }
    }

    private static String axisMark(String level) {
        switch (level) {
            case "ok": return "✔";
            case "warn": return "⚠";
            case "ko": return "✖";
            default: return "–";
        }
    }

    /** The small chart of the summary (VU and p95, errors if any), drawn into an image at twice the size (sharp on scaled screens). */
    private String chartImage(K6RunResults.Result r, int width) {
        int w = Math.max(360, width), hgt = 130;
        miniChart.setSeries(true, false, true, false, r.getFailedRate() > 0);
        miniChart.setEmptyText("Aucune mesure");
        miniChart.setPoints(r.getPoints());
        miniChart.setSize(w, hgt);
        BufferedImage img = new BufferedImage(w * 2, hgt * 2, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.scale(2, 2);
            miniChart.printAll(g);
        } finally {
            g.dispose();
        }
        if (exporting && chartTarget == null) {
            // copied summary: a real file, which mail clients and Word can load
            try {
                File png = new File(new File(System.getProperty("java.io.tmpdir"), "neoload-k6-summary"), r.getId().replaceAll("[^A-Za-z0-9._-]", "_") + ".png");
                Files.createDirectories(png.getParentFile().toPath());
                javax.imageio.ImageIO.write(img, "png", png); // twice the size, shown at w × hgt: sharp once pasted
                String src = png.toPath().toUri().toString().replace("'", "%27").replace("&", "%26");
                return "<img src='" + src + "' width='" + w + "' height='" + hgt + "' border='0'>";
            } catch (Exception ex) {
                NeoLoadK6Agent.log("K6 results: chart file for the copy failed: " + ex);
                return "";
            }
        }
        try {
            // the pane that will show the page: the summary, or the off-screen pane of a printout (its own image cache)
            JEditorPane target = chartTarget != null ? chartTarget : summary;
            Hashtable<URL, Image> cache = target == summary ? summaryImages : new Hashtable<>();
            URL url = new URL("file:/k6-summary-chart-" + (++chartSeq) + ".png");
            cache.clear();
            cache.put(url, img);
            target.getDocument().putProperty("imageCache", cache);
            return "<img src='" + url + "' width='" + w + "' height='" + hgt + "' border='0'>";
        } catch (Exception ex) {
            NeoLoadK6Agent.log("K6 results: summary chart failed: " + ex);
            return "";
        }
    }

    private static int indexOfTransaction(K6RunResults.Result r, String name) {
        List<K6RunResults.TxStats> all = r.getTransactions();
        for (int i = 0; i < all.size(); i++) if (all.get(i).getName().equals(name)) return i;
        return -1;
    }

    private void section(StringBuilder h, String title, String subtitle, String href, String label) {
        h.append("<p style='margin-top:14px;margin-bottom:4px'><b>").append(title).append("</b>");
        if (subtitle != null) h.append(" &nbsp;<font color='").append(GREY).append("'>").append(subtitle).append("</font>");
        if (href != null) h.append(link(" &nbsp;&nbsp; ", href, label)); // nothing while exporting
        h.append("</p>");
    }

    private static String bar(int pct, String color) {
        StringBuilder b = new StringBuilder("<table width='100%' cellspacing='0' cellpadding='0'><tr><td width='").append(pct)
                .append("%' bgcolor='").append(color).append("'><span style='font-size:6px'>&nbsp;</span></td>");
        if (pct < 100) b.append("<td width='").append(100 - pct).append("%' bgcolor='#e9e9e6'><span style='font-size:6px'>&nbsp;</span></td>");
        return b.append("</tr></table>").toString();
    }

    private static String th(String label, String align) {
        return "<td align='" + align + "'><font color='" + GREY + "'>" + label + "</font></td>";
    }

    private static String td(String bg, String align, String html) {
        return "<td bgcolor='" + bg + "' align='" + align + "'>" + html + "</td>";
    }

    /** "/MAG-web/views/very/long/path/page.xhtml" → "/MAG-web/views/…/page.xhtml" when longer than [max]. */
    private static String shorten(String s, int max) {
        if (s == null || s.length() <= max) return s;
        int keep = (max - 1) / 2;
        return s.substring(0, keep) + "…" + s.substring(s.length() - keep);
    }

    private static String dec1(double v) { return String.format(Locale.ROOT, "%.1f", v).replace('.', ','); }

    private static String perVu(double v) { return v == Math.rint(v) ? K6RunResults.group((long) v) : dec1(v); }

    /**
     * Copies the summary of the run shown: [html] = formatted summary (chart as a PNG file) plus its plain text, for a mail,
     * Word or Teams; otherwise plain text only ({@link K6RunResults#summaryText}).
     */
    private void copySummary(boolean html) {
        K6RunResults.Result r = selected();
        if (r == null) return;
        try {
            String text = K6RunResults.summaryText(r, r.getFinishedIterations() > 0 ? K6RunResults.reference(r, results) : null);
            java.awt.datatransfer.Transferable content;
            if (html) {
                String page;
                exporting = true;
                try { page = summaryHtml(r, 900); } finally { exporting = false; }
                content = new HtmlSelection(page, text);
            } else {
                content = new java.awt.datatransfer.StringSelection(text);
            }
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(content, null);
            copiedLabel.setText(html ? "✔ Résumé copié" : "✔ Texte copié");
            copiedTimer.restart();
        } catch (Exception ex) {
            NeoLoadK6Agent.log("K6 results: copy failed: " + ex);
            JOptionPane.showMessageDialog(this, "Copie impossible : " + ex.getMessage(), "Copier le résumé", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** Logical width of a printout: the page is laid out at this width, then scaled down to the paper (≈ 7.5 pt text on A4). */
    static final int PRINT_WIDTH = 700;

    /** Prints the summary of the run shown, laid out for paper (every observation, no link), after Java's print dialog. */
    private void printSummary() {
        K6RunResults.Result r = selected();
        if (r == null) return;
        try {
            java.awt.print.PrinterJob job = java.awt.print.PrinterJob.getPrinterJob();
            job.setJobName("Résultat k6 — " + r.getLabel());
            java.awt.print.PageFormat pf = job.defaultPage();
            job.setPrintable(printableFor(r, pf), pf);
            if (!job.printDialog()) return;
            new Thread(() -> {
                try {
                    job.print();
                } catch (Exception ex) {
                    NeoLoadK6Agent.log("K6 results: print failed: " + ex);
                    SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, "Impression impossible : " + ex.getMessage(),
                            "Imprimer le résumé", JOptionPane.ERROR_MESSAGE));
                }
            }, "K6-Results-Print").start();
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Impression impossible : " + ex.getMessage(), "Imprimer le résumé", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * Printable of the summary of [r] for the page format [pf]: an off-screen pane filled at {@link #PRINT_WIDTH} (chart
     * included, in that pane's own image cache), printed by the text printable of Swing (no line cut between two pages)
     * on a logical page of that width, scaled down to the paper. Must be called on the EDT.
     */
    java.awt.print.Printable printableFor(K6RunResults.Result r, java.awt.print.PageFormat pf) {
        JEditorPane pane = html();
        ((HTMLDocument) pane.getDocument()).getStyleSheet().addRule("a { color: #1a5fb4; text-decoration: none; }");
        String page;
        exporting = true;
        chartTarget = pane;
        try { page = summaryHtml(r, PRINT_WIDTH); } finally { exporting = false; chartTarget = null; }
        pane.setText(page);
        double scale = Math.min(1.0, pf.getImageableWidth() / PRINT_WIDTH);
        java.awt.print.Paper paper = new java.awt.print.Paper();
        double width = pf.getImageableWidth() / scale, height = pf.getImageableHeight() / scale;
        paper.setSize(width, height);
        paper.setImageableArea(0, 0, width, height);
        java.awt.print.PageFormat logical = new java.awt.print.PageFormat();
        logical.setOrientation(java.awt.print.PageFormat.PORTRAIT);
        logical.setPaper(paper);
        java.awt.print.Printable inner = pane.getPrintable(null, null);
        return (g, f, index) -> {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.translate(f.getImageableX(), f.getImageableY());
                g2.scale(scale, scale);
                return inner.print(g2, logical, index);
            } finally {
                g2.dispose();
            }
        };
    }

    /**
     * Clipboard content with an HTML version and a plain-text version. Only fragmentHtmlFlavor for the HTML: with
     * allHtmlFlavor / selectionHtmlFlavor, Java on Windows writes the markup without the CF_HTML header (StartHTML,
     * StartFragment…) and Outlook, Word or Teams then ignore it.
     */
    private static final class HtmlSelection implements java.awt.datatransfer.Transferable {
        private static final java.awt.datatransfer.DataFlavor[] FLAVORS = {java.awt.datatransfer.DataFlavor.fragmentHtmlFlavor,
                java.awt.datatransfer.DataFlavor.stringFlavor};
        private final String html, text;

        HtmlSelection(String html, String text) { this.html = html; this.text = text; }

        @Override public java.awt.datatransfer.DataFlavor[] getTransferDataFlavors() { return FLAVORS.clone(); }

        @Override public boolean isDataFlavorSupported(java.awt.datatransfer.DataFlavor f) {
            for (java.awt.datatransfer.DataFlavor x : FLAVORS) if (x.equals(f)) return true;
            return false;
        }

        @Override public Object getTransferData(java.awt.datatransfer.DataFlavor f) throws java.awt.datatransfer.UnsupportedFlavorException {
            if (java.awt.datatransfer.DataFlavor.stringFlavor.equals(f)) return text;
            if (isDataFlavorSupported(f)) return html;
            throw new java.awt.datatransfer.UnsupportedFlavorException(f);
        }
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
        delta(h, "Δ Erreurs", (cur.getFailedRate() - ref.getFailedRate()) * 100, " pts", true);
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

    /** A key figure: grey label, big value (coloured only when the colour means something), short precision below. */
    private static void kpi(StringBuilder h, String label, String value, String sub, String color) {
        h.append("<td width='16%' valign='top' bgcolor='#f4f4f2'><font color='").append(GREY).append("'>").append(label)
                .append("</font><br><b><span style='font-size:17px").append(color != null ? ";color:" + color : "").append("'>").append(value)
                .append("</span></b><br><span style='font-size:11px;color:#888888'>").append(sub).append("</span></td>");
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
            K6RunResults.Result ref = r.getFinishedIterations() > 0 ? K6RunResults.reference(r, results) : null;
            Files.write(fc.getSelectedFile().toPath(), K6RunResults.html(r, ref).getBytes(StandardCharsets.UTF_8));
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
        d.totalRequests = (int) r.getPlayedRequests();
        d.totalIterations = (int) r.getFinishedIterations();
        d.errorRate = r.getFailedRate() * 100;
        d.totalErrors = (int) Math.round(r.getPlayedRequests() * r.getFailedRate());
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

    /** Shows [list] as the results of [dir] without reading the disk (image of the summary, tests). */
    void debugShow(Path dir, List<K6RunResults.Result> list) {
        root = dir;
        results = list;
        syncing = true;
        try {
            resultCombo.removeAllItems();
            referenceCombo.removeAllItems();
            for (K6RunResults.Result r : list) { resultCombo.addItem(r.getLabel()); referenceCombo.addItem(r.getLabel()); }
            if (!list.isEmpty()) resultCombo.setSelectedIndex(0);
        } finally { syncing = false; }
        setButtonsEnabled(!list.isEmpty());
        showSelected();
    }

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

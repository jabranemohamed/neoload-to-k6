package com.neotys.k6.gui;

import com.neotys.k6.converter.LiveConverter;
import com.neotys.k6.generator.SourceNode;
import com.neotys.k6.model.UserPath;
import com.neotys.k6.validate.K6Validator;
import com.neotys.k6.validate.NlK6Comparison;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.prefs.Preferences;

/**
 * "Compare validation NL vs K6": plays the User Path N times with NeoLoad's Check User Path ({@link NeoLoadCheckDriver})
 * and N times with the Check User Path K6 ({@link K6Validator}), then compares the response times per request and per
 * transaction ({@link NlK6Comparison}).
 */
class K6CompareDialog extends JDialog {

    private static final Preferences PREFS = Preferences.userNodeForPackage(K6CompareDialog.class);
    private static final Color NL = new Color(127, 119, 221);
    private static final Color K6 = new Color(29, 158, 117);
    private static final Color OK = new Color(46, 150, 80);
    private static final Color WARN = new Color(186, 117, 23);
    private static final Color KO = new Color(198, 40, 40);
    private static final Color MUTED = new Color(110, 110, 110);

    private static K6CompareDialog current;

    private final K6CheckUserPathDialog.Host host;
    private final JComboBox<String> pathCombo;
    private final JSpinner roundsSpinner = new JSpinner(new SpinnerNumberModel(3, 1, 10, 1));
    private final JCheckBox alternateBox = new JCheckBox("Alterner l'ordre");
    private final JCheckBox connectBox = new JCheckBox("k6 : inclure connexion/TLS");
    private final JButton runButton = new JButton("Lancer");
    private final JButton stopButton = new JButton("Arrêter");
    private final JButton optionsButton = new JButton("Options…");
    private final JLabel statusLabel = new JLabel(" ");
    private final JLabel step1 = new JLabel(), step2 = new JLabel(), step3 = new JLabel();
    private final JLabel nlValue = new JLabel("–"), k6Value = new JLabel("–"), deltaValue = new JLabel("–"),
            flaggedValue = new JLabel("–"), statusValue = new JLabel("–");
    private final JTabbedPane tabs = new JTabbedPane();
    private final JCheckBox onlyFlagged = new JCheckBox("Écarts seulement");
    private final RowsModel rowsModel = new RowsModel();
    private final JTable table = new JTable(rowsModel);
    private final JEditorPane detail = new JEditorPane("text/html", "");
    private final ChartPanel chart = new ChartPanel();
    private final StatusModel statusModel = new StatusModel();
    private final JTextArea logArea = new JTextArea();

    private final List<NeoLoadCheckDriver.CheckRun> nlRuns = new ArrayList<>();
    private final List<List<K6Validator.Trace>> k6Runs = new ArrayList<>();
    private UserPath userPath;
    private NlK6Comparison.Report report;
    private volatile boolean running, cancelled;

    K6CompareDialog(Window owner, K6CheckUserPathDialog.Host host, List<String> userPaths, String selected) {
        super(owner, "Compare validation NL vs K6", ModalityType.MODELESS);
        this.host = host;
        current = this;
        pathCombo = new JComboBox<>(userPaths.toArray(new String[0]));
        if (selected != null) pathCombo.setSelectedItem(selected);
        roundsSpinner.setValue(Math.max(1, Math.min(10, PREFS.getInt("cmp.rounds", 3))));
        alternateBox.setSelected(PREFS.getBoolean("cmp.alternate", true));
        connectBox.setSelected(PREFS.getBoolean("cmp.connect", false));

        JPanel root = new JPanel(new BorderLayout());
        root.add(header(), BorderLayout.NORTH);
        root.add(body(), BorderLayout.CENTER);
        setContentPane(root);
        setSize(1180, 800);
        setLocationRelativeTo(owner);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        reset();
    }

    static K6CompareDialog current() {
        return current != null && current.isDisplayable() ? current : null;
    }

    // ------------------------------------------------------------------ layout

    private JComponent header() {
        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
        bar.add(new JLabel("Parcours"));
        pathCombo.addActionListener(e -> { if (!running) reset(); });
        bar.add(pathCombo);
        bar.add(new JLabel("Tours"));
        bar.add(roundsSpinner);
        alternateBox.setToolTipText("Tour pair : k6 d'abord puis NeoLoad, pour ne pas toujours avantager le second (caches serveur chauds)");
        bar.add(alternateBox);
        connectBox.setToolTipText("http_req_duration de k6 n'inclut pas la connexion ni le TLS ; cochez pour les ajouter (blocked + connecting + TLS)");
        connectBox.addActionListener(e -> { PREFS.putBoolean("cmp.connect", connectBox.isSelected()); recompute(); });
        bar.add(connectBox);
        runButton.setFont(runButton.getFont().deriveFont(Font.BOLD));
        runButton.addActionListener(e -> startRun());
        bar.add(runButton);
        stopButton.setEnabled(false);
        stopButton.addActionListener(e -> { cancelled = true; statusLabel.setText("Arrêt après l'étape en cours…"); });
        bar.add(stopButton);
        optionsButton.setToolTipText("Binaire k6, variables --env, délai, ressources statiques ignorées (options du Check User Path K6)");
        optionsButton.addActionListener(e -> openOptions());
        bar.add(optionsButton);

        JPanel steps = new JPanel(new FlowLayout(FlowLayout.LEFT, 18, 2));
        steps.add(step1);
        steps.add(step2);
        steps.add(step3);
        steps.add(statusLabel);

        JPanel cards = new JPanel(new GridLayout(1, 5, 8, 0));
        cards.setBorder(BorderFactory.createEmptyBorder(6, 10, 6, 10));
        cards.add(card("NeoLoad (médiane)", nlValue));
        cards.add(card("k6 (médiane)", k6Value));
        cards.add(card("Écart global", deltaValue));
        cards.add(card("À regarder", flaggedValue));
        cards.add(card("Statuts différents", statusValue));

        JPanel north = new JPanel();
        north.setLayout(new BoxLayout(north, BoxLayout.Y_AXIS));
        north.add(bar);
        north.add(steps);
        north.add(cards);
        return north;
    }

    private static JComponent card(String title, JLabel value) {
        JPanel p = new JPanel(new BorderLayout());
        p.setBackground(new Color(245, 245, 247));
        p.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(new Color(225, 225, 230)),
                BorderFactory.createEmptyBorder(6, 10, 6, 10)));
        JLabel t = new JLabel(title);
        t.setForeground(MUTED);
        t.setFont(t.getFont().deriveFont(11f));
        value.setFont(value.getFont().deriveFont(Font.BOLD, 18f));
        p.add(t, BorderLayout.NORTH);
        p.add(value, BorderLayout.CENTER);
        return p;
    }

    private JComponent body() {
        // Comparaison
        table.setRowHeight(22);
        table.setFillsViewportHeight(true);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        int[] widths = {360, 80, 80, 80, 70, 190, 60, 60};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.setDefaultRenderer(Object.class, new RowRenderer());
        table.getColumnModel().getColumn(5).setCellRenderer(new BarsRenderer());
        table.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) showDetail(); });
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) showInK6Tab();
            }
        });
        detail.setEditable(false);
        JPanel tools = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        onlyFlagged.addActionListener(e -> fillTable());
        tools.add(onlyFlagged);
        JButton show = new JButton("Voir dans l'onglet K6");
        show.addActionListener(e -> showInK6Tab());
        tools.add(show);
        JButton copy = new JButton("Copier (CSV)");
        copy.addActionListener(e -> {
            if (report != null) Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(report.csv()), null);
        });
        tools.add(copy);
        JButton save = new JButton("Enregistrer CSV…");
        save.addActionListener(e -> saveCsv());
        tools.add(save);
        JPanel legend = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        legend.add(swatch(NL, "NeoLoad"));
        legend.add(swatch(K6, "k6"));
        tools.add(legend);

        JPanel top = new JPanel(new BorderLayout());
        top.add(tools, BorderLayout.NORTH);
        top.add(new JScrollPane(table), BorderLayout.CENTER);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, top, new JScrollPane(detail));
        split.setResizeWeight(0.72);
        tabs.addTab("Comparaison", split);

        tabs.addTab("Graphique", new JScrollPane(chart));
        JTable statusTable = new JTable(statusModel);
        statusTable.setRowHeight(22);
        tabs.addTab("Statuts", new JScrollPane(statusTable));
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        tabs.addTab("Journal", new JScrollPane(logArea));
        return tabs;
    }

    private static JComponent swatch(Color c, String label) {
        JLabel l = new JLabel(label, new Icon() {
            public void paintIcon(Component comp, Graphics g, int x, int y) { g.setColor(c); g.fillRect(x, y + 2, 10, 10); }
            public int getIconWidth() { return 10; }
            public int getIconHeight() { return 14; }
        }, SwingConstants.LEFT);
        l.setForeground(MUTED);
        return l;
    }

    // ------------------------------------------------------------------ run

    private void reset() {
        nlRuns.clear();
        k6Runs.clear();
        report = null;
        userPath = findUserPath(selectedPath());
        steps(0, 0, false);
        fillAll();
    }

    private String selectedPath() {
        Object o = pathCombo.getSelectedItem();
        return o == null ? null : o.toString();
    }

    private UserPath findUserPath(String name) {
        LiveConverter.LoadedProject lp = host.project();
        if (lp == null || name == null) return null;
        for (UserPath up : lp.getProject().getUserPaths()) if (up.getName().equals(name)) return up;
        return null;
    }

    private void steps(int nlDone, int k6Done, boolean paired) {
        int n = (Integer) roundsSpinner.getValue();
        step1.setText(mark(nlDone, n) + " 1. Check User Path NeoLoad " + nlDone + "/" + n);
        step2.setText(mark(k6Done, n) + " 2. Check User Path K6 " + k6Done + "/" + n);
        step3.setText((paired ? "✔" : "○") + " 3. Appariement" + (report != null ? " : " + report.getCompared().size() + " requêtes" : ""));
    }

    private static String mark(int done, int n) {
        return done >= n ? "✔" : done > 0 ? "◐" : "○";
    }

    void startRun() {
        if (running) return;
        String name = selectedPath();
        userPath = findUserPath(name);
        if (userPath == null) {
            statusLabel.setForeground(KO);
            statusLabel.setText("Parcours introuvable dans le projet.");
            return;
        }
        K6CheckOptionsDialog.Options o = K6CheckOptionsDialog.Options.load();
        String k6 = o.k6Binary.isEmpty() ? K6Validator.Companion.findK6(null) : o.k6Binary;
        if (k6 == null) {
            statusLabel.setForeground(KO);
            statusLabel.setText("Binaire k6 introuvable : indiquez son chemin dans Options…");
            return;
        }
        int n = (Integer) roundsSpinner.getValue();
        PREFS.putInt("cmp.rounds", n);
        PREFS.putBoolean("cmp.alternate", alternateBox.isSelected());
        nlRuns.clear();
        k6Runs.clear();
        report = null;
        logArea.setText("");
        fillAll();
        running = true;
        cancelled = false;
        setControls(false);
        statusLabel.setForeground(MUTED);
        statusLabel.setText("En cours…");
        final boolean alternate = alternateBox.isSelected();
        log("Options : " + n + " tour(s), ordre " + (alternateBox.isSelected() ? "alterné" : "NeoLoad puis k6")
                + ", k6 " + (connectBox.isSelected() ? "avec" : "sans") + " connexion/TLS, ressources statiques ignorées par k6 : " + o.ignoredExtensions());
        final Path dir = host.project().getProjectDir();
        new Thread(() -> {
            String error = null;
            long t0 = System.currentTimeMillis();
            try {
                for (int r = 0; r < n && !cancelled; r++) {
                    boolean k6First = alternate && r % 2 == 1;
                    for (int s = 0; s < 2 && !cancelled; s++) {
                        boolean doK6 = (s == 0) == k6First;
                        final int round = r + 1;
                        if (doK6) runK6(dir, name, k6, o, round, n);
                        else runNeoLoad(name, o, round, n);
                        SwingUtilities.invokeLater(() -> { steps(nlRuns.size(), k6Runs.size(), false); recompute(); });
                    }
                }
            } catch (InterruptedException ex) {
                error = null;
            } catch (Throwable ex) {
                error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                NeoLoadK6Agent.log("Compare NL vs K6 failed: " + ex);
            }
            final String err = error;
            final long secs = (System.currentTimeMillis() - t0) / 1000;
            SwingUtilities.invokeLater(() -> {
                running = false;
                setControls(true);
                recompute();
                steps(nlRuns.size(), k6Runs.size(), report != null);
                NeoLoadK6Agent.log("Compare NL vs K6 ended: " + (err != null ? "error " + err : cancelled ? "stopped" : "done") + " in " + secs + " s, "
                        + nlRuns.size() + " NeoLoad / " + k6Runs.size() + " k6 rounds, " + (report == null ? 0 : report.getCompared().size()) + " requests compared");
                if (err != null) {
                    statusLabel.setForeground(KO);
                    statusLabel.setText("✖ " + err);
                    log("ERREUR : " + err);
                } else {
                    statusLabel.setForeground(cancelled ? WARN : OK);
                    statusLabel.setText((cancelled ? "Arrêté" : "Terminé") + " · " + (secs / 60) + " min " + (secs % 60) + " s");
                }
            });
        }, "K6-Compare-NL").start();
    }

    private void runNeoLoad(String name, K6CheckOptionsDialog.Options o, int round, int n) throws Exception {
        log("— Tour " + round + "/" + n + " : Check User Path NeoLoad");
        NeoLoadCheckDriver.CheckRun run = NeoLoadCheckDriver.run(name, Math.max(60, o.timeoutSeconds) * 1000L, this::log, () -> cancelled);
        log("NeoLoad : " + run.samples.size() + " requêtes, durée " + run.duration + ", erreurs " + run.errors);
        if (run.samples.isEmpty()) throw new IllegalStateException("NeoLoad n'a joué aucune requête (voir sa fenêtre Check User Path).");
        synchronized (nlRuns) { nlRuns.add(run); }
    }

    private void runK6(Path dir, String name, String k6, K6CheckOptionsDialog.Options o, int round, int n) throws Exception {
        log("— Tour " + round + "/" + n + " : Check User Path K6");
        Path work = Paths.get(System.getProperty("java.io.tmpdir"), "neoload-k6-compare", name.replaceAll("[^A-Za-z0-9._-]+", "_"));
        Files.createDirectories(work);
        K6Validator.Result r = new K6Validator().validate(dir, name, k6, o.envMap(), o.timeoutSeconds, work, true, 1,
                o.ignoredExtensions(), 2048, phase -> kotlin.Unit.INSTANCE, line -> kotlin.Unit.INSTANCE, o.proxyBlocking(this));
        if (!r.getLoads() || !r.getRan()) throw new IllegalStateException("k6 : " + (r.getError() != null ? r.getError() : "le script n'a pas été joué"));
        long played = r.getTraces().stream().filter(t -> !t.getSkipped()).count();
        log("k6 : " + played + " requêtes jouées en " + r.getDurationMs() / 1000 + " s" + (r.getTimedOut() ? " (délai dépassé)" : ""));
        synchronized (k6Runs) { k6Runs.add(r.getTraces()); }
    }

    private void log(String line) {
        SwingUtilities.invokeLater(() -> {
            logArea.append(line + "\n");
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }

    private void setControls(boolean enabled) {
        runButton.setEnabled(enabled);
        optionsButton.setEnabled(enabled);
        pathCombo.setEnabled(enabled);
        roundsSpinner.setEnabled(enabled);
        alternateBox.setEnabled(enabled);
        stopButton.setEnabled(!enabled);
    }

    private void openOptions() {
        UserPath up = findUserPath(selectedPath());
        K6CheckOptionsDialog d = new K6CheckOptionsDialog(this, K6CheckOptionsDialog.Options.load(), selectedPath(),
                up == null ? new ArrayList<>() : K6Validator.Companion.requestsOf(up));
        d.showDialog();
    }

    // ------------------------------------------------------------------ results

    private void recompute() {
        if (userPath == null || (nlRuns.isEmpty() && k6Runs.isEmpty())) {
            report = null;
        } else {
            List<List<NlK6Comparison.NlSample>> nl = new ArrayList<>();
            synchronized (nlRuns) { for (NeoLoadCheckDriver.CheckRun r : nlRuns) nl.add(r.samples); }
            List<List<K6Validator.Trace>> k6;
            synchronized (k6Runs) { k6 = new ArrayList<>(k6Runs); }
            report = NlK6Comparison.INSTANCE.compare(userPath, nl, k6,
                    new NlK6Comparison.Options(connectBox.isSelected(), 30.0, 100.0));
        }
        fillAll();
    }

    private void fillAll() {
        NlK6Comparison.Report r = report;
        if (r == null || r.getCompared().isEmpty()) {
            nlValue.setText("–");
            k6Value.setText("–");
            deltaValue.setText("–");
            deltaValue.setForeground(Color.DARK_GRAY);
            flaggedValue.setText("–");
            statusValue.setText("–");
        } else {
            nlValue.setText(seconds(r.getNlTotal()));
            k6Value.setText(seconds(r.getK6Total()));
            Double d = r.getDeltaPercent();
            deltaValue.setText(d == null ? "–" : percent(d));
            deltaValue.setForeground(d == null ? Color.DARK_GRAY : Math.abs(d) < 10 ? OK : Math.abs(d) < 30 ? WARN : KO);
            flaggedValue.setText(String.valueOf(r.getFlagged().size()));
            flaggedValue.setForeground(r.getFlagged().isEmpty() ? OK : WARN);
            statusValue.setText(String.valueOf(r.getStatusDiffs().size()));
            statusValue.setForeground(r.getStatusDiffs().isEmpty() ? OK : KO);
        }
        steps(nlRuns.size(), k6Runs.size(), r != null && !running);
        fillTable();
        chart.setReport(r);
        statusModel.setReport(r);
    }

    private void fillTable() {
        int sel = table.getSelectedRow();
        Object keep = sel >= 0 && sel < rowsModel.rows.size() ? rowsModel.rows.get(sel).item : null;
        rowsModel.fill(report, onlyFlagged.isSelected());
        if (keep != null) {
            for (int i = 0; i < rowsModel.rows.size(); i++) {
                NlK6Comparison.Item it = rowsModel.rows.get(i).item;
                if (it != null && it.getIndex() == ((NlK6Comparison.Item) keep).getIndex()) { table.setRowSelectionInterval(i, i); break; }
            }
        }
        showDetail();
    }

    private void showDetail() {
        int i = table.getSelectedRow();
        if (report == null || i < 0 || i >= rowsModel.rows.size()) {
            detail.setText("<html><body style='font-family:sans-serif;font-size:11px;color:#666'>"
                    + (report == null ? "Choisissez le nombre de tours puis <b>Lancer</b> : le parcours est joué par NeoLoad (son Check User Path) "
                    + "puis par k6, sans think times, et les temps de réponse sont comparés requête par requête (médiane des tours)."
                    + "<br><br>Attention : chaque tour joue réellement le parcours deux fois sur l'application testée."
                    : "Sélectionnez une ligne.") + "</body></html>");
            return;
        }
        Row row = rowsModel.rows.get(i);
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px'>");
        if (row.item == null) {
            NlK6Comparison.Group g = row.group;
            h.append("<b>").append(esc(g.getName())).append("</b> (").append(g.getPhase()).append(")<br>")
                    .append("Somme des médianes des requêtes comparées : NeoLoad ").append(ms(g.getNl())).append(", k6 ").append(ms(g.getK6()))
                    .append(g.getDeltaPercent() == null ? "" : ", écart " + percent(g.getDeltaPercent())).append("<br>")
                    .append(g.getItems().size()).append(" requêtes, ").append(g.flagged(report.getOptions())).append(" à regarder.");
        } else {
            NlK6Comparison.Item it = row.item;
            h.append("<b>").append(esc(it.getLabel())).append("</b> &nbsp; <span style='color:#777'>").append(esc(it.getPhase()))
                    .append(" › ").append(esc(it.getGroup())).append(it.getLocation().isEmpty() ? "" : " › " + esc(it.getLocation()))
                    .append(" · uid ").append(it.getUid() == null ? "–" : it.getUid()).append("</span><br><br>");
            h.append("<table cellspacing=0 cellpadding=2><tr><td valign=top width=360>");
            h.append("<b style='color:#5b54b3'>NeoLoad</b> · ").append(it.getNl().size()).append(" tour(s)<br>");
            h.append("Temps : ").append(list(it.getNl())).append("<br>");
            if (!it.getNlTtfb().isEmpty()) h.append("Premier octet : ").append(list(it.getNlTtfb())).append("<br>");
            h.append("Statuts : ").append(it.getNlStatus()).append(it.getNlError() ? " <span style='color:#c62828'>erreur</span>" : "");
            h.append("</td><td valign=top>");
            h.append("<b style='color:#0f6e56'>k6</b> · ").append(it.getK6().size()).append(" tour(s)");
            if (it.getK6Skipped()) h.append(" <span style='color:#777'>ressource statique ignorée (options)</span>");
            h.append("<br>Temps : ").append(list(it.getK6())).append(report.getOptions().getIncludeK6Connect() ? " (avec connexion/TLS)" : "").append("<br>");
            List<Double> tm = it.getK6TimingMedians();
            if (tm.size() >= 6) {
                h.append("Médianes : bloqué ").append(ms(tm.get(0))).append(" · connexion ").append(ms(tm.get(1))).append(" · TLS ").append(ms(tm.get(2)))
                        .append("<br>envoi ").append(ms(tm.get(3))).append(" · attente (TTFB) ").append(ms(tm.get(4))).append(" · réception ").append(ms(tm.get(5))).append("<br>");
            }
            h.append("Statuts : ").append(it.getK6Status()).append(it.getK6Error() != null ? " <span style='color:#c62828'>" + esc(it.getK6Error()) + "</span>" : "");
            h.append("</td></tr></table><br>");
            h.append("Statut enregistré : ").append(it.getRecordedStatus() == null ? "–" : it.getRecordedStatus());
            if (it.getDeltaMs() != null) {
                h.append(" &nbsp;·&nbsp; Écart des médianes : <b>").append(signed(it.getDeltaMs())).append(" ms</b>")
                        .append(it.getDeltaPercent() == null ? "" : " (" + percent(it.getDeltaPercent()) + ")");
                if (it.flagged(report.getOptions())) h.append(" <span style='color:#ba7517'>⚠ au-delà de ±30 % et 100 ms</span>");
            }
            if (it.getStatusDiffers()) h.append("<br><span style='color:#c62828'>Statuts différents entre NeoLoad et k6.</span>");
            h.append("<br><span style='color:#777'>Double-clic : voir le code k6 de la requête dans l'onglet K6.</span>");
        }
        detail.setText(h.append("</body></html>").toString());
        detail.setCaretPosition(0);
    }

    private void showInK6Tab() {
        int i = table.getSelectedRow();
        if (i < 0 || i >= rowsModel.rows.size() || rowsModel.rows.get(i).item == null) return;
        int index = rowsModel.rows.get(i).item.getIndex();
        String name = selectedPath();
        new Thread(() -> {
            LiveConverter.LiveScript script = host.script(name);
            if (script == null) return;
            List<SourceNode> requests = new ArrayList<>();
            collectRequests(script.getNodes(), requests);
            if (index < requests.size()) {
                SourceNode n = requests.get(index);
                SwingUtilities.invokeLater(() -> host.showInK6Tab(name, n.getStartLine(), n.getEndLine()));
            }
        }, "K6-Compare-Show").start();
    }

    private static void collectRequests(List<SourceNode> nodes, List<SourceNode> out) {
        for (SourceNode n : nodes) {
            if ("request".equals(n.getKind())) out.add(n);
            collectRequests(n.getChildren(), out);
        }
    }

    private void saveCsv() {
        if (report == null) return;
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new java.io.File("comparaison-nl-k6-" + report.getUserPath().replaceAll("[^A-Za-z0-9._-]+", "_") + ".csv"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        try {
            Files.writeString(fc.getSelectedFile().toPath(), "﻿" + report.csv(), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Enregistrement impossible : " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ debug channel

    void setRun(int rounds, Boolean alternate, Boolean connect) {
        if (rounds > 0) roundsSpinner.setValue(Math.min(10, rounds));
        if (alternate != null) alternateBox.setSelected(alternate);
        if (connect != null && connect != connectBox.isSelected()) { connectBox.setSelected(connect); recompute(); }
    }

    void selectTab(String title) {
        for (int i = 0; i < tabs.getTabCount(); i++) if (tabs.getTitleAt(i).equalsIgnoreCase(title)) tabs.setSelectedIndex(i);
    }

    void selectRow(int row) {
        if (row >= 0 && row < table.getRowCount()) {
            table.setRowSelectionInterval(row, row);
            table.scrollRectToVisible(table.getCellRect(row, 0, true));
        }
    }

    // ------------------------------------------------------------------ formatting

    private static String ms(double v) {
        return String.format(Locale.FRANCE, "%,.0f ms", v);
    }

    private static String seconds(double ms) {
        return ms >= 10_000 ? String.format(Locale.FRANCE, "%.1f s", ms / 1000) : String.format(Locale.FRANCE, "%,.0f ms", ms);
    }

    private static String percent(double p) {
        return String.format(Locale.FRANCE, "%+.1f %%", p);
    }

    private static String signed(double v) {
        return String.format(Locale.FRANCE, "%+,.0f", v);
    }

    private static String list(List<Double> values) {
        if (values.isEmpty()) return "–";
        StringBuilder sb = new StringBuilder();
        for (Double v : values) sb.append(sb.length() == 0 ? "" : " · ").append(String.format(Locale.FRANCE, "%,.0f", v));
        Double m = NlK6Comparison.INSTANCE.median(values);
        return sb + " ms" + (values.size() > 1 && m != null ? " → médiane <b>" + ms(m) + "</b>" : "");
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ------------------------------------------------------------------ table

    private static final class Row {
        final NlK6Comparison.Group group;
        final NlK6Comparison.Item item;

        Row(NlK6Comparison.Group group, NlK6Comparison.Item item) {
            this.group = group;
            this.item = item;
        }
    }

    private final class RowsModel extends AbstractTableModel {
        final List<Row> rows = new ArrayList<>();
        final String[] cols = {"Élément", "NeoLoad (ms)", "k6 (ms)", "Écart (ms)", "Écart", "NeoLoad / k6", "Statut NL", "Statut k6"};
        double maxGroup = 1, maxItem = 1;

        void fill(NlK6Comparison.Report r, boolean flaggedOnly) {
            rows.clear();
            maxGroup = 1;
            maxItem = 1;
            if (r != null) {
                for (NlK6Comparison.Group g : r.getGroups()) {
                    List<NlK6Comparison.Item> items = new ArrayList<>();
                    for (NlK6Comparison.Item it : g.getItems()) {
                        if (flaggedOnly && !it.flagged(r.getOptions()) && !it.getStatusDiffers()) continue;
                        items.add(it);
                        if (it.getNlMedian() != null) maxItem = Math.max(maxItem, it.getNlMedian());
                        if (it.getK6Median() != null) maxItem = Math.max(maxItem, it.getK6Median());
                    }
                    if (flaggedOnly && items.isEmpty()) continue;
                    rows.add(new Row(g, null));
                    maxGroup = Math.max(maxGroup, Math.max(g.getNl(), g.getK6()));
                    for (NlK6Comparison.Item it : items) rows.add(new Row(g, it));
                }
            }
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }

        @Override public Object getValueAt(int r, int c) {
            Row row = rows.get(r);
            if (row.item == null) {
                NlK6Comparison.Group g = row.group;
                switch (c) {
                    case 0: return g.getPhase().equals(g.getName()) ? g.getName() : g.getName() + "  (" + g.getPhase() + ")";
                    case 1: return g.getNl() > 0 ? String.format(Locale.FRANCE, "%,.0f", g.getNl()) : "";
                    case 2: return g.getK6() > 0 ? String.format(Locale.FRANCE, "%,.0f", g.getK6()) : "";
                    case 3: return g.getNl() > 0 && g.getK6() > 0 ? signed(g.getK6() - g.getNl()) : "";
                    case 4: return g.getDeltaPercent() == null ? "" : percent(g.getDeltaPercent());
                    case 5: return row;
                    default: return "";
                }
            }
            NlK6Comparison.Item it = row.item;
            switch (c) {
                case 0: return (it.getLocation().isEmpty() ? "" : it.getLocation() + " › ") + it.getLabel();
                case 1: return it.getNlMedian() == null ? "–" : String.format(Locale.FRANCE, "%,.0f", it.getNlMedian());
                case 2: return it.getK6Skipped() ? "ignorée" : it.getK6Median() == null ? "–" : String.format(Locale.FRANCE, "%,.0f", it.getK6Median());
                case 3: return it.getDeltaMs() == null ? "" : signed(it.getDeltaMs());
                case 4: return it.getDeltaPercent() == null ? "" : percent(it.getDeltaPercent());
                case 5: return row;
                case 6: return it.getLastNlStatus() == null ? "" : String.valueOf(it.getLastNlStatus());
                case 7: return it.getK6Skipped() ? "–" : it.getLastK6Status() == null ? "" : String.valueOf(it.getLastK6Status());
                default: return "";
            }
        }
    }

    private final class RowRenderer extends DefaultTableCellRenderer {
        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean focus, int r, int c) {
            super.getTableCellRendererComponent(t, v, sel, focus, r, c);
            Row row = rowsModel.rows.get(r);
            setHorizontalAlignment(c >= 1 && c <= 4 ? RIGHT : c >= 6 ? CENTER : LEFT);
            setFont(getFont().deriveFont(row.item == null ? Font.BOLD : Font.PLAIN));
            setIcon(null);
            if (!sel) {
                setBackground(row.item == null ? new Color(243, 243, 246) : Color.WHITE);
                setForeground(Color.BLACK);
            }
            if (row.item == null) {
                if (c == 0) setText("▾ " + getText());
                return this;
            }
            NlK6Comparison.Item it = row.item;
            boolean flagged = report != null && it.flagged(report.getOptions());
            if (c == 0) setText("      " + (flagged ? "⚠ " : "") + (it.getStatusDiffers() ? "✖ " : "") + getText());
            if (!sel) {
                if (c == 0 && it.getStatusDiffers()) setForeground(KO);
                else if ((c == 3 || c == 4 || c == 0) && flagged) setForeground(Math.abs(it.getDeltaPercent() == null ? 0 : it.getDeltaPercent()) >= 50 ? KO : WARN);
                else if (it.getK6Skipped() || !it.getCompared()) setForeground(MUTED);
                if ((c == 6 || c == 7) && it.getStatusDiffers()) setForeground(KO);
            }
            setToolTipText(c == 0 ? it.getName() : null);
            return this;
        }
    }

    private final class BarsRenderer extends JComponent implements javax.swing.table.TableCellRenderer {
        private Double nl, k6;
        private double max;
        private boolean selected;

        @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean focus, int r, int c) {
            Row row = (Row) v;
            selected = sel;
            if (row.item == null) { nl = row.group.getNl(); k6 = row.group.getK6(); max = rowsModel.maxGroup; }
            else { nl = row.item.getNlMedian(); k6 = row.item.getK6Median(); max = rowsModel.maxItem; }
            return this;
        }

        @Override protected void paintComponent(Graphics g) {
            g.setColor(selected ? table.getSelectionBackground() : Color.WHITE);
            g.fillRect(0, 0, getWidth(), getHeight());
            int w = getWidth() - 8, h = 5;
            int y = getHeight() / 2 - h - 1;
            if (nl != null && nl > 0) { g.setColor(NL); g.fillRect(4, y, Math.max(1, (int) (w * nl / max)), h); }
            if (k6 != null && k6 > 0) { g.setColor(K6); g.fillRect(4, y + h + 2, Math.max(1, (int) (w * k6 / max)), h); }
        }
    }

    private static final class StatusModel extends AbstractTableModel {
        private final List<String[]> rows = new ArrayList<>();
        private final String[] cols = {"Requête", "Statut NeoLoad", "Statut k6", "Enregistré", "Remarque"};

        void setReport(NlK6Comparison.Report r) {
            rows.clear();
            if (r != null) {
                for (NlK6Comparison.Item it : r.getItems()) {
                    String note = it.getStatusDiffers() ? "statuts différents" : it.getNlError() ? "erreur NeoLoad" : it.getK6Error() != null ? "erreur k6 : " + it.getK6Error()
                            : !it.getCompared() && !it.getK6Skipped() ? (it.getNl().isEmpty() ? "non jouée par NeoLoad" : "non jouée par k6") : null;
                    if (note == null) continue;
                    rows.add(new String[]{it.getLabel(), String.valueOf(it.getNlStatus()), String.valueOf(it.getK6Status()),
                            it.getRecordedStatus() == null ? "–" : String.valueOf(it.getRecordedStatus()), note});
                }
                for (NlK6Comparison.NlSample s : r.getUnmatchedNl()) {
                    rows.add(new String[]{s.getMethod() + " " + s.getUrl(), String.valueOf(s.getStatus()), "", "", "requête NeoLoad sans équivalent dans le script k6"});
                }
                if (r.getK6Ignored() > 0) rows.add(new String[]{r.getK6Ignored() + " ressource(s) statique(s)", "jouées", "ignorées", "", "non comparées (options du Check User Path K6)"});
            }
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) { return rows.get(r)[c]; }
    }

    /** Paired horizontal bars per transaction (sum of the medians of the compared requests). */
    private static final class ChartPanel extends JPanel {
        private NlK6Comparison.Report report;

        ChartPanel() {
            setBackground(Color.WHITE);
        }

        void setReport(NlK6Comparison.Report r) {
            report = r;
            int n = r == null ? 0 : r.getGroups().size();
            setPreferredSize(new Dimension(900, 60 + n * 46));
            revalidate();
            repaint();
        }

        @Override protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0;
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (report == null || report.getGroups().isEmpty()) {
                g.setColor(MUTED);
                g.drawString("Lancez une comparaison pour voir les temps par transaction.", 20, 30);
                return;
            }
            double max = 1;
            for (NlK6Comparison.Group gr : report.getGroups()) max = Math.max(max, Math.max(gr.getNl(), gr.getK6()));
            int labelW = 300, x0 = labelW + 20, w = Math.max(100, getWidth() - x0 - 170);
            g.setColor(MUTED);
            g.drawString("Somme des médianes des requêtes comparées, par transaction (ms)", 20, 22);
            int y = 44;
            FontMetrics fm = g.getFontMetrics();
            for (NlK6Comparison.Group gr : report.getGroups()) {
                g.setColor(Color.DARK_GRAY);
                String label = gr.getName();
                while (fm.stringWidth(label) > labelW && label.length() > 4) label = label.substring(0, label.length() - 2);
                if (!label.equals(gr.getName())) label += "…";
                g.drawString(label, 20, y + 13);
                int wn = (int) (w * gr.getNl() / max), wk = (int) (w * gr.getK6() / max);
                g.setColor(NL);
                g.fillRect(x0, y, Math.max(1, wn), 10);
                g.setColor(K6);
                g.fillRect(x0, y + 13, Math.max(1, wk), 10);
                g.setColor(Color.DARK_GRAY);
                g.drawString(String.format(Locale.FRANCE, "%,.0f", gr.getNl()), x0 + wn + 6, y + 9);
                String k6 = String.format(Locale.FRANCE, "%,.0f", gr.getK6());
                if (gr.getDeltaPercent() != null) k6 += "  (" + percent(gr.getDeltaPercent()) + ")";
                Double d = gr.getDeltaPercent();
                g.setColor(d == null ? Color.DARK_GRAY : Math.abs(d) < 10 ? OK : Math.abs(d) < 30 ? WARN : KO);
                g.drawString(k6, x0 + wk + 6, y + 22);
                y += 46;
            }
        }
    }
}

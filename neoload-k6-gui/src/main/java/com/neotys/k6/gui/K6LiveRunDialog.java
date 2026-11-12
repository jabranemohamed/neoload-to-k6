package com.neotys.k6.gui;

import com.neotys.k6.validate.K6ScenarioRunner;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.geom.Path2D;
import java.net.URI;
import java.util.*;
import java.util.List;
import java.util.function.Consumer;
import java.util.prefs.Preferences;

/**
 * Live view of a NeoLoad scenario played by k6 on this machine ("Lancer" in the Runtime K6 tab):
 * state, progress and stop button, live indicators, chart (VUs, requests/s, p95), and tabs
 * Populations / Transactions / Erreurs / Seuils (SLA) / Journal k6. Refreshed every second from
 * [K6ScenarioRunner.Run.snapshot].
 */
class K6LiveRunDialog extends JDialog {

    /** Options of a local run (remembered); k6 binary and --env come from the Check User Path K6 options. */
    static final class RunOptions {
        private static final Preferences PREFS = Preferences.userNodeForPackage(K6LiveRunDialog.class);
        int loadPercent = 10;
        String maxDuration = "10m";
        boolean thinkTimes = true;
        boolean applySla = true;
        boolean webDashboard = false;

        static RunOptions load() {
            RunOptions o = new RunOptions();
            o.loadPercent = Math.max(1, Math.min(100, PREFS.getInt("loadPercent", 10)));
            o.maxDuration = PREFS.get("maxDuration", "10m");
            o.thinkTimes = PREFS.getBoolean("thinkTimes", true);
            o.applySla = PREFS.getBoolean("applySla", true);
            o.webDashboard = PREFS.getBoolean("webDashboard", false);
            return o;
        }

        void save() {
            PREFS.putInt("loadPercent", loadPercent);
            PREFS.put("maxDuration", maxDuration);
            PREFS.putBoolean("thinkTimes", thinkTimes);
            PREFS.putBoolean("applySla", applySla);
            PREFS.putBoolean("webDashboard", webDashboard);
        }

        /** Seconds of [maxDuration] ("10m", "1h30m", "90s", "0" = no limit), -1 if invalid. */
        long maxDurationSeconds() {
            String d = maxDuration.trim();
            if (d.isEmpty() || d.equals("0")) return 0;
            if (d.matches("\\d+")) return Long.parseLong(d);
            Long s = com.neotys.k6.generator.ScenarioGenerator.INSTANCE.durationSeconds(d);
            return s == null ? -1 : s;
        }

        K6ScenarioRunner.Options toRunner() {
            K6CheckOptionsDialog.Options check = K6CheckOptionsDialog.Options.load();
            String k6 = check.k6Binary.isEmpty() ? com.neotys.k6.validate.K6Validator.Companion.findK6(null) : check.k6Binary;
            return new K6ScenarioRunner.Options(k6 == null ? "" : k6, check.envMap(), loadPercent, Math.max(0, maxDurationSeconds()),
                    thinkTimes, applySla, webDashboard);
        }

        /** Shows the options dialog; true when OK was pressed (the options are then saved). */
        boolean edit(Component parent, int neoloadMaxVus, String scenarioDuration) {
            JSpinner percent = new JSpinner(new SpinnerNumberModel(loadPercent, 1, 100, 5));
            JLabel vus = new JLabel();
            Runnable updateVus = () -> {
                int p = (Integer) percent.getValue();
                vus.setText(neoloadMaxVus > 0 ? "% des VU NeoLoad (" + neoloadMaxVus + " → " + Math.max(1, Math.round(neoloadMaxVus * p / 100f)) + ")" : "% des VU NeoLoad");
            };
            percent.addChangeListener(e -> updateVus.run());
            updateVus.run();
            JTextField duration = new JTextField(maxDuration, 6);
            duration.setToolTipText("Durée k6 : 90s, 10m, 1h30m ; 0 = durée du scénario");
            JCheckBox think = new JCheckBox("Jouer les think times", thinkTimes);
            JCheckBox sla = new JCheckBox("Appliquer les SLA du scénario (thresholds k6)", applySla);
            JCheckBox web = new JCheckBox("Tableau de bord web k6 (http://localhost:5665)", webDashboard);

            JPanel p = new JPanel(new GridBagLayout());
            GridBagConstraints c = new GridBagConstraints();
            c.anchor = GridBagConstraints.WEST;
            c.insets = new Insets(4, 4, 4, 4);
            c.gridx = 0; c.gridy = 0; p.add(new JLabel("Charge :"), c);
            JPanel load = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
            load.add(percent); load.add(vus);
            c.gridx = 1; p.add(load, c);
            c.gridx = 0; c.gridy = 1; p.add(new JLabel("Durée max :"), c);
            JPanel dur = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
            dur.add(duration);
            dur.add(new JLabel("<html><font color='#6e6e6e'>(scénario : " + (scenarioDuration == null ? "durée inconnue" : scenarioDuration) + ")</font></html>"));
            c.gridx = 1; p.add(dur, c);
            c.gridx = 1; c.gridy = 2; p.add(think, c);
            c.gridy = 3; p.add(sla, c);
            c.gridy = 4; p.add(web, c);
            c.gridy = 5; p.add(new JLabel("<html><font color='#6e6e6e'>Binaire k6 et variables --env : ceux des options du Check User Path K6.</font></html>"), c);
            while (true) {
                int r = JOptionPane.showConfirmDialog(parent, p, "Options du lancement local", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
                if (r != JOptionPane.OK_OPTION) return false;
                String old = maxDuration;
                maxDuration = duration.getText().trim();
                if (maxDurationSeconds() < 0) {
                    JOptionPane.showMessageDialog(parent, "Durée invalide : « " + maxDuration + " » (exemples : 90s, 10m, 1h30m, 0).");
                    maxDuration = old;
                    continue;
                }
                break;
            }
            loadPercent = (Integer) percent.getValue();
            thinkTimes = think.isSelected();
            applySla = sla.isSelected();
            webDashboard = web.isSelected();
            save();
            return true;
        }
    }

    private static final Color OK = new Color(46, 150, 80);
    private static final Color KO = new Color(198, 40, 40);
    private static final Color ACCENT = new Color(30, 110, 200);
    private static final Color MUTED = new Color(110, 110, 110);
    private static final Color C_VUS = new Color(55, 138, 221);
    private static final Color C_RPS = new Color(29, 158, 117);
    private static final Color C_P95 = new Color(216, 90, 48);

    private final K6ScenarioRunner.Run run;
    private final K6ScenarioRunner.Prepared prepared;
    private final boolean webDashboard;
    private final Consumer<String> selectPopulation;

    private final JLabel state = new JLabel(" ");
    private final JProgressBar progress = new JProgressBar(0, 1000);
    private final JLabel clock = new JLabel(" ");
    private final JButton stopButton = new JButton("Arrêter");
    private final JLabel kVus = kpiValue(), kRps = kpiValue(), kAvg = kpiValue(), kP95 = kpiValue(), kErr = kpiValue(), kIt = kpiValue();
    private final Chart chart = new Chart();
    private final JTabbedPane tabs = new JTabbedPane();
    private final RowsModel popModel = new RowsModel("Population", "Parcours", "Itérations", "Requêtes", "Erreurs");
    private final RowsModel txModel = new RowsModel("Transaction (group)", "Nombre", "Moy. (ms)", "p95 (ms)", "Max (ms)", "Erreurs");
    private final RowsModel errModel = new RowsModel("Requête", "Statut", "Erreur", "Occurrences");
    private final RowsModel slaModel = new RowsModel("Seuil k6 (profil SLA NeoLoad)", "Condition", "État");
    private final JTextArea logArea = new JTextArea();
    private final javax.swing.Timer timer;
    private int logLines;

    K6LiveRunDialog(Window owner, K6ScenarioRunner.Run run, K6ScenarioRunner.Prepared prepared, boolean webDashboard,
                    List<String> initialLog, Consumer<String> selectPopulation) {
        super(owner, "Exécution k6 — " + prepared.getScenarioName(), ModalityType.MODELESS);
        this.run = run;
        this.prepared = prepared;
        this.webDashboard = webDashboard;
        this.selectPopulation = selectPopulation;
        for (String l : initialLog) appendLog(l);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));

        JPanel north = new JPanel();
        north.setLayout(new BoxLayout(north, BoxLayout.Y_AXIS));
        JLabel title = new JLabel("<html><b style='font-size:13px'>Exécution k6 en local — " + esc(prepared.getScenarioName()) + "</b><br>"
                + "<font color='#6e6e6e'>" + prepared.getMaxVus() + " VU max (" + prepared.getNeoloadMaxVus() + " dans NeoLoad) · cibles : "
                + esc(String.join(", ", prepared.getTargets())) + "</font></html>", NeoLoadGuiInjector.loadK6Icon(), SwingConstants.LEFT);
        title.setAlignmentX(LEFT_ALIGNMENT);
        north.add(title);
        north.add(Box.createVerticalStrut(8));
        JPanel stateRow = new JPanel(new BorderLayout(10, 0));
        stateRow.setAlignmentX(LEFT_ALIGNMENT);
        state.setFont(state.getFont().deriveFont(Font.BOLD));
        stateRow.add(state, BorderLayout.WEST);
        progress.setPreferredSize(new Dimension(200, 10));
        stateRow.add(progress, BorderLayout.CENTER);
        JPanel stateRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        clock.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        stateRight.add(clock);
        if (webDashboard) {
            JButton web = new JButton("Tableau de bord web");
            web.setToolTipText("Ouvrir le tableau de bord intégré de k6 (http://localhost:5665)");
            web.addActionListener(e -> { try { Desktop.getDesktop().browse(new URI("http://localhost:5665")); } catch (Exception ignored) { } });
            stateRight.add(web);
        }
        stopButton.setToolTipText("Arrêter le test : k6 termine les itérations en cours puis joue teardown()");
        stopButton.addActionListener(e -> run.stop());
        stateRight.add(stopButton);
        stateRow.add(stateRight, BorderLayout.EAST);
        north.add(stateRow);
        north.add(Box.createVerticalStrut(8));
        JPanel kpis = new JPanel(new GridLayout(1, 6, 8, 0));
        kpis.setAlignmentX(LEFT_ALIGNMENT);
        kpis.add(kpi("VU actifs", kVus));
        kpis.add(kpi("Requêtes/s", kRps));
        kpis.add(kpi("Temps moyen", kAvg));
        kpis.add(kpi("p95", kP95));
        kpis.add(kpi("Erreurs", kErr));
        kpis.add(kpi("Itérations", kIt));
        north.add(kpis);
        content.add(north, BorderLayout.NORTH);

        chart.setPreferredSize(new Dimension(800, 190));
        JPanel center = new JPanel(new BorderLayout(0, 6));
        center.add(chart, BorderLayout.NORTH);
        tabs.addTab("Populations", table(popModel, new int[]{240, 260, 80, 80, 70}, true));
        tabs.addTab("Transactions", table(txModel, new int[]{380, 70, 70, 70, 70, 60}, false));
        tabs.addTab("Erreurs", table(errModel, new int[]{420, 60, 260, 80}, false));
        tabs.addTab("Seuils (SLA)", table(slaModel, new int[]{260, 200, 120}, false));
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        tabs.addTab("Journal k6", new JScrollPane(logArea));
        center.add(tabs, BorderLayout.CENTER);
        content.add(center, BorderLayout.CENTER);

        JButton close = new JButton("Fermer");
        close.addActionListener(e -> closeWindow());
        JPanel south = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        south.add(close);
        content.add(south, BorderLayout.SOUTH);

        setContentPane(content);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { closeWindow(); }
        });
        setSize(1100, 760);
        setLocationRelativeTo(owner);

        timer = new javax.swing.Timer(1000, e -> {
            // an exception would leave the coalescing Swing timer stuck: never let it escape
            try { refresh(); } catch (Throwable ex) { NeoLoadK6Agent.log("K6 live run: refresh failed: " + ex); }
        });
        timer.setInitialDelay(0);
        timer.start();
    }

    /** Lines of the k6 output (called from the runner's output thread). */
    void appendLog(String line) {
        SwingUtilities.invokeLater(() -> {
            logArea.append(line + "\n");
            if (++logLines > 20_000) {
                try { logArea.replaceRange("", 0, logArea.getLineEndOffset(5_000)); logLines -= 5_000; } catch (Exception ignored) { }
            }
        });
    }

    boolean isRunning() { return !run.getFinished(); }

    void stopRun() { run.stop(); }

    void selectTab(String name) {
        int i = tabs.indexOfTab(name);
        if (i >= 0) tabs.setSelectedIndex(i);
    }

    private void closeWindow() {
        if (!run.getFinished()) {
            int r = JOptionPane.showConfirmDialog(this, "Le test k6 est en cours. L'arrêter et fermer la fenêtre ?",
                    "Exécution k6", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (r != JOptionPane.YES_OPTION) return;
            run.stop();
        }
        timer.stop();
        dispose();
    }

    // =====================================================================
    // Refresh
    // =====================================================================

    private void refresh() {
        K6ScenarioRunner.Snapshot s = run.snapshot();
        long planned = s.getPlannedSeconds() == null ? 0 : s.getPlannedSeconds();
        clock.setText(fmt(s.getElapsedSeconds()) + " / " + (planned > 0 ? fmt(planned) : "?"));
        progress.setValue(planned > 0 ? (int) Math.min(1000, s.getElapsedSeconds() * 1000 / planned) : 0);
        progress.setIndeterminate(planned == 0 && s.getState() == K6ScenarioRunner.State.RUNNING);
        boolean slaFailed = s.getThresholds().stream().anyMatch(t -> Boolean.TRUE.equals(t.getFailed()));
        switch (s.getState()) {
            case PREPARING: state.setForeground(MUTED); state.setText("Préparation…"); break;
            case RUNNING: state.setForeground(ACCENT); state.setText("● En cours"); break;
            case STOPPING: state.setForeground(ACCENT); state.setText("Arrêt en cours (fin des itérations, teardown)…"); break;
            case FINISHED: {
                progress.setValue(1000);
                String why = s.getStoppedByUser() ? "Arrêté" : s.getStoppedAtMaxDuration() ? "Durée maximale atteinte" : "Terminé";
                boolean ok = !slaFailed && (s.getExitCode() == null || s.getExitCode() == 0 || s.getStoppedByUser() || s.getStoppedAtMaxDuration());
                state.setForeground(ok ? OK : KO);
                state.setText((ok ? "✔ " : "✖ ") + why + (s.getThresholds().isEmpty() ? "" : slaFailed ? " · seuils SLA dépassés" : " · seuils respectés"));
                break;
            }
            default: state.setForeground(KO); state.setText("✖ " + (s.getError() == null ? "Échec" : s.getError())); break;
        }
        stopButton.setEnabled(s.getState() == K6ScenarioRunner.State.RUNNING);

        kVus.setText(s.getVus() + " / " + s.getMaxVus());
        kRps.setText(String.format(Locale.ROOT, "%.1f", s.getRps()));
        kAvg.setText(s.getRequests() == 0 ? "—" : String.format(Locale.ROOT, "%.0f ms", s.getAvgMs()));
        kP95.setText(s.getRequests() == 0 ? "—" : String.format(Locale.ROOT, "%.0f ms", s.getP95Ms()));
        kErr.setText(String.format(Locale.ROOT, "%.2f %%", s.getErrorRate() * 100));
        kErr.setForeground(s.getErrorRate() > 0 ? KO : new Color(30, 30, 30));
        kIt.setText(String.valueOf(s.getIterations()));
        chart.setPoints(s.getPoints());

        List<Object[]> pops = new ArrayList<>();
        for (K6ScenarioRunner.PopulationStat p : s.getPopulations()) {
            List<String> paths = prepared.getPopulationPaths().get(p.getPopulation());
            pops.add(new Object[]{p.getPopulation(), paths == null ? "" : String.join(", ", paths), p.getIterations(), p.getRequests(), p.getErrors()});
        }
        popModel.set(pops);
        List<Object[]> tx = new ArrayList<>();
        for (K6ScenarioRunner.GroupStat g : s.getGroups()) {
            tx.add(new Object[]{g.getName(), g.getCount(), Math.round(g.getAvgMs()), Math.round(g.getP95Ms()), Math.round(g.getMaxMs()), g.getErrors()});
        }
        txModel.set(tx);
        List<Object[]> errs = new ArrayList<>();
        for (K6ScenarioRunner.ErrorStat e : s.getErrors()) errs.add(new Object[]{e.getRequest(), e.getStatus(), e.getError() == null ? "" : e.getError(), e.getCount()});
        errModel.set(errs);
        tabs.setTitleAt(2, errs.isEmpty() ? "Erreurs" : "Erreurs (" + errs.size() + ")");
        List<Object[]> sla = new ArrayList<>();
        for (K6ScenarioRunner.ThresholdStat t : s.getThresholds()) {
            sla.add(new Object[]{t.getMetric(), t.getConditions(),
                    t.getFailed() == null ? "—" : t.getFailed() ? "✖ dépassé" : "✔ respecté"});
        }
        slaModel.set(sla);

        if (run.getFinished() && timer.isRunning()) {
            // last refresh: the k6 summary is in the log
            timer.stop();
        }
    }

    // =====================================================================
    // Components
    // =====================================================================

    private static JLabel kpiValue() {
        JLabel l = new JLabel("—");
        l.setFont(l.getFont().deriveFont(Font.BOLD, 17f));
        return l;
    }

    private static JPanel kpi(String label, JLabel value) {
        JPanel p = new JPanel(new BorderLayout());
        p.setBackground(new Color(244, 244, 242));
        p.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        JLabel l = new JLabel(label);
        l.setForeground(MUTED);
        l.setFont(l.getFont().deriveFont(11f));
        p.add(l, BorderLayout.NORTH);
        p.add(value, BorderLayout.CENTER);
        return p;
    }

    private JScrollPane table(RowsModel model, int[] widths, boolean populations) {
        JTable t = new JTable(model);
        t.setRowHeight(22);
        t.setAutoCreateRowSorter(true);
        for (int i = 0; i < widths.length && i < t.getColumnCount(); i++) t.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        t.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable tb, Object v, boolean sel, boolean f, int row, int col) {
                super.getTableCellRendererComponent(tb, v, sel, f, row, col);
                setHorizontalAlignment(v instanceof Number ? RIGHT : LEFT);
                String text = v == null ? "" : v.toString();
                if (!sel) {
                    boolean bad = text.startsWith("✖") || (model == errModel) || (col == tb.getColumnCount() - 1 && v instanceof Long && (Long) v > 0 && model != errModel);
                    setForeground(bad ? KO : text.startsWith("✔") ? OK : new Color(30, 30, 30));
                }
                return this;
            }
        });
        if (populations) {
            t.setToolTipText("Double-clic : surligner la population dans le fichier de scénario");
            t.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) {
                    if (e.getClickCount() != 2) return;
                    int r = t.getSelectedRow();
                    if (r >= 0) selectPopulation.accept(String.valueOf(model.getValueAt(t.convertRowIndexToModel(r), 0)));
                }
            });
        }
        return new JScrollPane(t);
    }

    private static final class RowsModel extends AbstractTableModel {
        private final String[] cols;
        private final List<Object[]> rows = new ArrayList<>();

        RowsModel(String... cols) { this.cols = cols; }

        void set(List<Object[]> r) {
            boolean same = r.size() == rows.size();
            rows.clear();
            rows.addAll(r);
            // same rows: update in place (keeps the selection); an empty table must not get a rows-updated event
            if (same && !rows.isEmpty()) fireTableRowsUpdated(0, rows.size() - 1);
            else if (!same) fireTableDataChanged();
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) { return rows.get(r)[c]; }
        @Override public Class<?> getColumnClass(int c) {
            for (Object[] row : rows) if (row[c] != null) return row[c].getClass();
            return Object.class;
        }
    }

    /** VUs and requests/s (left axis) and p95 in ms (right axis), one point per second. */
    private static final class Chart extends JPanel {
        private List<K6ScenarioRunner.Point> points = Collections.emptyList();

        Chart() { setBackground(Color.WHITE); setBorder(BorderFactory.createLineBorder(new Color(225, 225, 225))); }

        void setPoints(List<K6ScenarioRunner.Point> p) { points = p; repaint(); }

        @Override
        protected void paintComponent(Graphics g0) {
            super.paintComponent(g0);
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int left = 44, right = 56, top = 22, bottom = 22;
            int w = getWidth() - left - right, h = getHeight() - top - bottom;
            g.setFont(getFont().deriveFont(10f));
            legend(g, left, 14);
            if (w <= 10 || h <= 10) { g.dispose(); return; }
            double maxL = 1, maxR = 1;
            long maxT = 10;
            for (K6ScenarioRunner.Point p : points) {
                maxL = Math.max(maxL, Math.max(p.getVus(), p.getRps()));
                maxR = Math.max(maxR, p.getP95Ms());
                maxT = Math.max(maxT, p.getSecond());
            }
            maxL = nice(maxL);
            maxR = nice(maxR);
            g.setColor(new Color(235, 235, 235));
            for (int i = 0; i <= 4; i++) {
                int y = top + h - h * i / 4;
                g.drawLine(left, y, left + w, y);
                g.setColor(MUTED);
                g.drawString(fmtNum(maxL * i / 4), 4, y + 4);
                g.drawString(fmtNum(maxR * i / 4) + " ms", left + w + 4, y + 4);
                g.setColor(new Color(235, 235, 235));
            }
            g.setColor(MUTED);
            for (int i = 0; i <= 5; i++) {
                long t = maxT * i / 5;
                g.drawString(fmt(t), left + (int) (w * i / 5.0) - 14, top + h + 15);
            }
            if (points.isEmpty()) {
                g.drawString("En attente des premières mesures…", left + w / 2 - 80, top + h / 2);
                g.dispose();
                return;
            }
            line(g, C_VUS, left, top, w, h, maxT, maxL, 0);
            line(g, C_RPS, left, top, w, h, maxT, maxL, 1);
            line(g, C_P95, left, top, w, h, maxT, maxR, 2);
            g.dispose();
        }

        private void line(Graphics2D g, Color c, int left, int top, int w, int h, long maxT, double max, int which) {
            Path2D path = new Path2D.Double();
            boolean first = true;
            for (K6ScenarioRunner.Point p : points) {
                double v = which == 0 ? p.getVus() : which == 1 ? p.getRps() : p.getP95Ms();
                if (which == 2 && v <= 0) continue;
                double x = left + w * (double) p.getSecond() / maxT;
                double y = top + h - h * Math.min(1, v / max);
                if (first) { path.moveTo(x, y); first = false; } else path.lineTo(x, y);
            }
            g.setColor(c);
            g.setStroke(new BasicStroke(1.8f));
            g.draw(path);
        }

        private void legend(Graphics2D g, int x, int y) {
            Object[][] items = {{C_VUS, "VU actifs"}, {C_RPS, "Requêtes/s"}, {C_P95, "p95 (ms, axe de droite)"}};
            for (Object[] it : items) {
                g.setColor((Color) it[0]);
                g.fillRect(x, y - 4, 12, 3);
                g.setColor(MUTED);
                g.drawString((String) it[1], x + 16, y);
                x += 30 + g.getFontMetrics().stringWidth((String) it[1]);
            }
        }

        private static double nice(double v) {
            double p = Math.pow(10, Math.floor(Math.log10(v)));
            for (double m : new double[]{1, 2, 2.5, 5, 10}) if (v <= m * p) return m * p;
            return 10 * p;
        }

        private static String fmtNum(double v) {
            return v == Math.floor(v) ? String.valueOf((long) v) : String.format(Locale.ROOT, "%.1f", v);
        }
    }

    static String fmt(long seconds) {
        long h = seconds / 3600, m = (seconds / 60) % 60, s = seconds % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) : String.format(Locale.ROOT, "%02d:%02d", m, s);
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}

package com.neotys.k6.gui;

import com.neotys.k6.validate.K6Validator;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.List;
import java.util.function.Consumer;
import java.util.prefs.Preferences;

/**
 * "Valider k6" window: the k6 counterpart of NeoLoad's "Check User Path". The User Path is
 * exported, loaded by `k6 inspect`, then played once (1 VU, 1 iteration); every request, check and
 * error is listed. Double-clicking a request selects its transaction in the K6 panel.
 */
class K6ValidationDialog extends JDialog {

    private static final Color OK = new Color(46, 150, 80);
    private static final Color KO = new Color(198, 40, 40);
    private static final Preferences PREFS = Preferences.userNodeForPackage(K6ValidationDialog.class);

    private final String projectDir;
    private final Consumer<String> selectGroup;
    private final JComboBox<String> pathCombo;
    private final JTextField k6Field = new JTextField(28);
    private final JTextField envField = new JTextField(28);
    private final JSpinner timeoutSpinner = new JSpinner(new SpinnerNumberModel(180, 10, 3600, 10));
    private final JCheckBox skipThink = new JCheckBox("Ignorer les temps de réflexion (comme NeoLoad)", true);
    private final JButton runButton = new JButton("Lancer la validation");
    private final JLabel verdict = new JLabel(" ");
    private final JLabel phaseLabel = new JLabel(" ");
    private final RequestsModel requestsModel = new RequestsModel();
    private final ChecksModel checksModel = new ChecksModel();
    private final JTable requestsTable = new JTable(requestsModel);
    private final JTextArea logArea = new JTextArea();
    private final JTabbedPane tabs = new JTabbedPane();
    private volatile boolean running;

    K6ValidationDialog(Window owner, String projectDir, List<String> userPaths, String selected, Consumer<String> selectGroup) {
        super(owner, "Valider le script k6", ModalityType.MODELESS);
        this.projectDir = projectDir;
        this.selectGroup = selectGroup;
        pathCombo = new JComboBox<>(userPaths.toArray(new String[0]));
        if (selected != null) pathCombo.setSelectedItem(selected);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        // --- header: what is validated, with which binary
        JPanel header = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(3, 4, 3, 4);
        c.anchor = GridBagConstraints.WEST;
        JLabel title = new JLabel("Valider le script k6 du parcours", NeoLoadGuiInjector.loadK6Icon(), SwingConstants.LEFT);
        title.setFont(title.getFont().deriveFont(Font.BOLD, 14f));
        c.gridx = 0; c.gridy = 0; c.gridwidth = 4; header.add(title, c);
        JLabel hint = new JLabel("Le script est exporté, chargé par « k6 inspect » puis joué une fois (1 VU, 1 itération) comme le « Check User Path » de NeoLoad.");
        hint.setForeground(new Color(110, 110, 110));
        hint.setFont(hint.getFont().deriveFont(11f));
        c.gridy = 1; header.add(hint, c);
        c.gridwidth = 1;
        c.gridy = 2; c.gridx = 0; header.add(new JLabel("Parcours :"), c);
        c.gridx = 1; c.fill = GridBagConstraints.HORIZONTAL; c.weightx = 1; header.add(pathCombo, c);
        c.gridx = 2; c.fill = GridBagConstraints.NONE; c.weightx = 0; header.add(new JLabel("Délai max (s) :"), c);
        c.gridx = 3; header.add(timeoutSpinner, c);

        c.gridy = 3; c.gridx = 0; header.add(new JLabel("Binaire k6 :"), c);
        String k6 = PREFS.get("k6Binary", "");
        if (k6.isEmpty()) {
            String found = K6Validator.Companion.findK6(null);
            if (found != null) k6 = found;
        }
        k6Field.setText(k6);
        k6Field.setToolTipText("Chemin du binaire k6 (pour Kafka : un binaire construit avec xk6-kafka)");
        c.gridx = 1; c.fill = GridBagConstraints.HORIZONTAL; header.add(k6Field, c);
        JButton choose = new JButton("Choisir…");
        choose.addActionListener(e -> chooseK6());
        c.gridx = 2; c.fill = GridBagConstraints.NONE; c.gridwidth = 2; header.add(choose, c);
        c.gridwidth = 1;

        skipThink.setSelected(PREFS.getBoolean("skipThink", true));
        skipThink.setToolTipText("Les sleep() du script ne sont pas joués pendant la validation ; décochez pour jouer l'itération en temps réel");
        c.gridy = 5; c.gridx = 1; header.add(skipThink, c);
        c.gridy = 4; c.gridx = 0; header.add(new JLabel("Variables (--env) :"), c);
        envField.setText(PREFS.get("env", ""));
        envField.setToolTipText("NOM=valeur séparés par des espaces, ex. KAFKA_SASL_PASSWORD=… DB_MAC_PASSWORD=… BASE_URL=https://…");
        c.gridx = 1; c.fill = GridBagConstraints.HORIZONTAL; header.add(envField, c);
        runButton.setFont(runButton.getFont().deriveFont(Font.BOLD));
        runButton.addActionListener(e -> run());
        c.gridx = 2; c.fill = GridBagConstraints.NONE; c.gridwidth = 2; header.add(runButton, c);
        content.add(header, BorderLayout.NORTH);

        // --- results
        JPanel results = new JPanel(new BorderLayout(0, 6));
        JPanel status = new JPanel(new BorderLayout());
        verdict.setFont(verdict.getFont().deriveFont(Font.BOLD, 13f));
        status.add(verdict, BorderLayout.CENTER);
        phaseLabel.setForeground(new Color(110, 110, 110));
        status.add(phaseLabel, BorderLayout.EAST);
        results.add(status, BorderLayout.NORTH);

        requestsTable.setRowHeight(22);
        requestsTable.setAutoCreateRowSorter(true);
        requestsTable.setDefaultRenderer(Object.class, new StatusRenderer());
        requestsTable.getColumnModel().getColumn(0).setPreferredWidth(30);
        requestsTable.getColumnModel().getColumn(1).setPreferredWidth(220);
        requestsTable.getColumnModel().getColumn(2).setPreferredWidth(60);
        requestsTable.getColumnModel().getColumn(3).setPreferredWidth(380);
        requestsTable.getColumnModel().getColumn(4).setPreferredWidth(60);
        requestsTable.getColumnModel().getColumn(5).setPreferredWidth(70);
        requestsTable.getColumnModel().getColumn(6).setPreferredWidth(80);
        requestsTable.getColumnModel().getColumn(7).setPreferredWidth(260);
        requestsTable.setToolTipText("Double-cliquez une requête pour sélectionner sa transaction dans l'onglet K6");
        requestsTable.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() != 2) return;
                int row = requestsTable.getSelectedRow();
                if (row < 0) return;
                K6Validator.RequestResult r = requestsModel.rows.get(requestsTable.convertRowIndexToModel(row));
                String g = lastGroup(r.getGroup());
                if (!g.isEmpty()) selectGroup.accept(g);
            }
        });
        JTable checksTable = new JTable(checksModel);
        checksTable.setRowHeight(22);
        checksTable.setDefaultRenderer(Object.class, new StatusRenderer());
        logArea.setEditable(false);
        logArea.setFont(JsCodeView.monoFont().deriveFont(11f));
        tabs.addTab("Requêtes", new JScrollPane(requestsTable));
        tabs.addTab("Checks", new JScrollPane(checksTable));
        tabs.addTab("Journal k6", new JScrollPane(logArea));
        results.add(tabs, BorderLayout.CENTER);
        content.add(results, BorderLayout.CENTER);

        JPanel footer = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton close = new JButton("Fermer");
        close.addActionListener(e -> dispose());
        footer.add(close);
        content.add(footer, BorderLayout.SOUTH);

        setContentPane(content);
        setSize(1100, 680);
        setLocationRelativeTo(owner);
    }

    private void chooseK6() {
        JFileChooser fc = new JFileChooser(k6Field.getText().isEmpty() ? null : new File(k6Field.getText()).getParentFile());
        fc.setDialogTitle("Binaire k6");
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) k6Field.setText(fc.getSelectedFile().getAbsolutePath());
    }

    private static Map<String, String> parseEnv(String text) {
        Map<String, String> env = new LinkedHashMap<>();
        for (String part : text.trim().split("\\s+")) {
            int eq = part.indexOf('=');
            if (eq > 0) env.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return env;
    }

    private static String lastGroup(String group) {
        if (group == null) return "";
        String[] parts = group.split("::");
        for (int i = parts.length - 1; i >= 0; i--) if (!parts[i].isEmpty()) return parts[i];
        return "";
    }

    void run() {
        if (running) return;
        String userPath = (String) pathCombo.getSelectedItem();
        String k6 = k6Field.getText().trim();
        if (userPath == null || projectDir == null) return;
        if (k6.isEmpty() || !new File(k6).canExecute()) {
            verdict.setForeground(KO);
            verdict.setText("✖ Binaire k6 introuvable : installez k6 (brew install k6) ou choisissez son chemin.");
            return;
        }
        PREFS.put("k6Binary", k6);
        PREFS.put("env", envField.getText().trim());
        PREFS.putBoolean("skipThink", skipThink.isSelected());
        boolean noThink = skipThink.isSelected();
        running = true;
        runButton.setEnabled(false);
        requestsModel.set(Collections.emptyList());
        checksModel.set(Collections.emptyList());
        logArea.setText("");
        verdict.setForeground(new Color(60, 60, 60));
        verdict.setText("Validation de « " + userPath + " » en cours…");
        int timeout = (Integer) timeoutSpinner.getValue();
        Map<String, String> env = parseEnv(envField.getText());
        Path work = Paths.get(System.getProperty("java.io.tmpdir"), "neoload-k6-validate",
                userPath.replaceAll("[^A-Za-z0-9._-]+", "_"));

        new Thread(() -> {
            K6Validator.Result result;
            try {
                deleteRecursively(work);
                Files.createDirectories(work);
                result = new K6Validator().validate(Paths.get(projectDir), userPath, k6, env, timeout, work, noThink,
                        phase -> { SwingUtilities.invokeLater(() -> phaseLabel.setText(phaseText(phase))); return kotlin.Unit.INSTANCE; },
                        line -> { SwingUtilities.invokeLater(() -> logArea.append(line + "\n")); return kotlin.Unit.INSTANCE; });
            } catch (Throwable t) {
                NeoLoadK6Agent.log("K6 validation failed: " + t);
                SwingUtilities.invokeLater(() -> {
                    verdict.setForeground(KO);
                    verdict.setText("✖ Erreur : " + t);
                    running = false;
                    runButton.setEnabled(true);
                    phaseLabel.setText(" ");
                });
                return;
            }
            K6Validator.Result r = result;
            SwingUtilities.invokeLater(() -> show(r));
        }, "K6-Validate").start();
    }

    private static String phaseText(K6Validator.Phase phase) {
        switch (phase) {
            case EXPORT: return "Export du parcours…";
            case INSPECT: return "Chargement par k6 inspect…";
            case RUN: return "Exécution d'une itération…";
            default: return "Terminé";
        }
    }

    private void show(K6Validator.Result r) {
        running = false;
        runButton.setEnabled(true);
        requestsModel.set(r.getRequests());
        checksModel.set(r.getChecks());
        tabs.setTitleAt(0, "Requêtes (" + r.getRequests().size() + ")");
        tabs.setTitleAt(1, "Checks (" + r.getChecks().size() + ")");
        long secs = r.getDurationMs() / 1000;
        if (!r.getLoads()) {
            verdict.setForeground(KO);
            verdict.setText("<html>✖ k6 ne peut pas charger le script : " + esc(String.valueOf(r.getError()))
                    + (r.getMissingExtension() != null ? "<br>" + esc(r.getMissingExtension()) : "") + "</html>");
            tabs.setSelectedIndex(2);
        } else if (r.getTimedOut()) {
            verdict.setForeground(KO);
            verdict.setText("✖ Itération interrompue après le délai maximal (" + secs + " s) — " + r.getRequests().size() + " requête(s) jouée(s)");
        } else if (r.getSuccess()) {
            verdict.setForeground(OK);
            verdict.setText("✔ Le script k6 de « " + r.getUserPath() + " » est valide : " + r.getRequests().size()
                    + " requête(s) OK, " + r.getChecks().size() + " check(s) OK (" + secs + " s)");
        } else {
            verdict.setForeground(KO);
            StringBuilder sb = new StringBuilder("<html>✖ ");
            sb.append(r.getRequests().size()).append(" requête(s) dont ").append(r.getFailedRequests()).append(" en échec, ")
              .append(r.getFailedChecks()).append(" check(s) en échec");
            if (r.getIterations() == 0) sb.append(", itération non terminée");
            if (r.getExitCode() != 0) sb.append(" — code de sortie k6 ").append(r.getExitCode());
            if (r.getError() != null) sb.append("<br>").append(esc(r.getError()));
            sb.append("</html>");
            verdict.setText(sb.toString());
        }
        phaseLabel.setText("Script : " + (r.getScriptFile() != null ? r.getScriptFile().toString() : "-"));
        phaseLabel.setToolTipText(phaseLabel.getText());
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static void deleteRecursively(Path p) {
        if (!Files.exists(p)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(x -> { try { Files.delete(x); } catch (Exception ignored) { } });
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- tables

    private static final class RequestsModel extends AbstractTableModel {
        final List<K6Validator.RequestResult> rows = new ArrayList<>();
        private final String[] cols = {"#", "Transaction", "Méthode", "Requête", "Statut", "Enregistré", "Durée (ms)", "Erreur"};

        void set(List<K6Validator.RequestResult> r) { rows.clear(); rows.addAll(r); fireTableDataChanged(); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Class<?> getColumnClass(int c) { return c == 0 || c == 4 || c == 5 ? Integer.class : c == 6 ? Double.class : String.class; }
        @Override public Object getValueAt(int r, int c) {
            K6Validator.RequestResult x = rows.get(r);
            switch (c) {
                case 0: return r + 1;
                case 1: return lastGroup(x.getGroup());
                case 2: return x.getMethod();
                case 3: return x.getUrl();
                case 4: return x.getStatus();
                case 5: return x.getRecordedStatus();
                case 6: return Math.round(x.getDurationMs() * 10) / 10.0;
                default: return x.getError() == null ? "" : x.getError();
            }
        }
        boolean ok(int r) { return rows.get(r).getOk(); }
    }

    private static final class ChecksModel extends AbstractTableModel {
        final List<K6Validator.CheckResult> rows = new ArrayList<>();
        private final String[] cols = {"Transaction", "Check", "Réussis", "Échecs"};

        void set(List<K6Validator.CheckResult> r) { rows.clear(); rows.addAll(r); fireTableDataChanged(); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) {
            K6Validator.CheckResult x = rows.get(r);
            switch (c) {
                case 0: return lastGroup(x.getGroup());
                case 1: return x.getName();
                case 2: return x.getPasses();
                default: return x.getFails();
            }
        }
        boolean ok(int r) { return rows.get(r).getFails() == 0; }
    }

    /** Green text for successful rows, red for failed ones (status 0/4xx/5xx, failed checks). */
    private static final class StatusRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean sel, boolean focus, int row, int col) {
            super.getTableCellRendererComponent(table, value, sel, focus, row, col);
            int modelRow = table.convertRowIndexToModel(row);
            boolean ok = table.getModel() instanceof RequestsModel
                    ? ((RequestsModel) table.getModel()).ok(modelRow)
                    : ((ChecksModel) table.getModel()).ok(modelRow);
            if (!sel) {
                setForeground(ok ? new Color(40, 40, 40) : KO);
                setBackground(ok ? Color.WHITE : new Color(255, 238, 238));
            }
            if (col == 0 && table.getModel() instanceof RequestsModel) {
                setIcon(icon(ok));
            } else {
                setIcon(null);
            }
            setHorizontalAlignment(value instanceof Number ? SwingConstants.RIGHT : SwingConstants.LEFT);
            return this;
        }

        private static final Map<Boolean, Icon> ICONS = new HashMap<>();

        private static Icon icon(boolean ok) {
            return ICONS.computeIfAbsent(ok, k -> {
                java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(14, 14, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = img.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(k ? OK : KO);
                g.setStroke(new BasicStroke(2.2f));
                if (k) { g.drawLine(2, 7, 6, 11); g.drawLine(6, 11, 12, 3); }
                else { g.drawLine(3, 3, 11, 11); g.drawLine(11, 3, 3, 11); }
                g.dispose();
                return new ImageIcon(img);
            });
        }
    }
}

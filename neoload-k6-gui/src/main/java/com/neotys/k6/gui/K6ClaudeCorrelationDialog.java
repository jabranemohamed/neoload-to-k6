package com.neotys.k6.gui;

import com.neotys.k6.ai.ClaudeCodeLocator;
import com.neotys.k6.ai.ClaudeCorrelation;
import com.neotys.k6.converter.LiveConverter;
import com.neotys.k6.validate.K6Validator;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import java.awt.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.prefs.Preferences;
import java.util.stream.Stream;

/**
 * "Créer le script k6 avec Claude (corrélation)": settings, live progress of Claude Code, and the
 * correlation report (before/after, correlated variables cross-checked by the plugin's own replay).
 */
class K6ClaudeCorrelationDialog extends JDialog {

    private static final Preferences PREFS = Preferences.userNodeForPackage(K6ClaudeCorrelationDialog.class);
    private static final Color OK = new Color(46, 150, 80);
    private static final Color KO = new Color(198, 40, 40);
    private static final Color MUTED = new Color(110, 110, 110);
    private static K6ClaudeCorrelationDialog open;

    private final String projectDir;
    private final CardLayout cards = new CardLayout();
    private final JPanel body = new JPanel(cards);

    // settings
    private final JComboBox<String> pathCombo = new JComboBox<>();
    private final JTextField claudeField = new JTextField(28);
    private final JLabel claudeStatus = new JLabel(" ");
    /** Models of the signed-in account (ClaudeCodeModels), editable: "" = the default model of Claude Code. */
    private final JComboBox<String> modelCombo = new JComboBox<>(new String[]{""});
    private final JLabel modelHint = new JLabel(" ");
    private final JButton loginButton = new JButton("Se connecter…");
    private final Map<String, String> modelLabels = new HashMap<>();
    private String orgDefaultModel;
    private final JRadioButton fromScratch = new JRadioButton("Parcours sans corrélation", true);
    private final JRadioButton keepNeoLoad = new JRadioButton("Garder les extracteurs NeoLoad et compléter");
    private final JSpinner iterations = new JSpinner(new SpinnerNumberModel(5, 1, 20, 1));
    private final JSpinner timeout = new JSpinner(new SpinnerNumberModel(30, 5, 240, 5));
    private final JCheckBox mask = new JCheckBox("Masquer mots de passe, cookies et en-têtes Authorization avant l'envoi", true);
    private final JLabel sentLabel = new JLabel(" ");

    // progress
    private final JLabel state = new JLabel(" ");
    private final JLabel clock = new JLabel(" ");
    private final JLabel kIter = kpi(), kConform = kpi(), kActions = kpi(), kBefore = kpi();
    private final EventsModel events = new EventsModel();
    private final JTable eventsTable;
    private final JButton stopButton = new JButton("Arrêter");

    // report
    private final JLabel verdict = new JLabel(" ");
    private final JLabel rBefore = kpi(), rAfter = kpi(), rCorrelated = kpi(), rReview = kpi();
    private final CorrModel corrModel = new CorrModel();
    private final JTable corrTable;
    private final JTextArea summaryArea = new JTextArea(4, 60);

    private volatile ClaudeCorrelation running;
    private ClaudeCorrelation.Report report;
    private long started;
    private int actions;
    private final javax.swing.Timer clockTimer;

    private K6ClaudeCorrelationDialog(Window owner, String projectDir, String userPath) {
        super(owner, "Corrélation k6 avec Claude", ModalityType.MODELESS);
        this.projectDir = projectDir;
        eventsTable = new JTable(events) {
            @Override public String getToolTipText(java.awt.event.MouseEvent e) {
                int r = rowAtPoint(e.getPoint());
                if (r < 0) return null;
                ClaudeCorrelation.Event ev = events.rows.get(r);
                String d = ev.getDetail() == null ? ev.getText() : ev.getDetail();
                return "<html><pre style='font-size:10px'>" + esc(cut(d, 60)) + "</pre></html>";
            }
        };
        corrTable = new JTable(corrModel) {
            @Override public String getToolTipText(java.awt.event.MouseEvent e) {
                int r = rowAtPoint(e.getPoint());
                return r < 0 ? null : corrModel.tooltip(convertRowIndexToModel(r));
            }
        };
        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
        JLabel title = new JLabel("<html><b style='font-size:13px'>Corrélation k6 avec Claude</b><br><font color='#6e6e6e'>"
                + "Claude lit le parcours et ses réponses enregistrées, ajoute les extracteurs, rejoue le script avec k6 et corrige "
                + "jusqu'à ce qu'il soit conforme ; le plugin vérifie ensuite le résultat lui-même.</font></html>",
                NeoLoadGuiInjector.loadK6Icon(new Color(204, 120, 92)), SwingConstants.LEFT);
        content.add(title, BorderLayout.NORTH);
        body.add(settingsCard(), "settings");
        body.add(progressCard(), "progress");
        body.add(reportCard(), "report");
        content.add(body, BorderLayout.CENTER);
        setContentPane(content);
        setSize(1060, 720);
        setLocationRelativeTo(owner);
        clockTimer = new javax.swing.Timer(1000, e -> clock.setText(K6LiveRunDialog.fmt((System.currentTimeMillis() - started) / 1000)));
        loadSettings();
        loadUserPaths(userPath);
    }

    /** Opens the window on [userPath] (or brings back the running one). */
    static void open(Window owner, String userPath) {
        if (open != null && open.isDisplayable()) {
            open.toFront();
            if (open.running == null && userPath != null) open.pathCombo.setSelectedItem(userPath);
            return;
        }
        String dir = NeoLoadGuiInjector.detectProjectDir();
        if (dir == null) {
            JOptionPane.showMessageDialog(owner, "Projet NeoLoad non détecté.", "Corrélation k6 avec Claude", JOptionPane.WARNING_MESSAGE);
            return;
        }
        open = new K6ClaudeCorrelationDialog(owner, dir, userPath);
        open.setVisible(true);
    }

    static K6ClaudeCorrelationDialog current() { return open != null && open.isDisplayable() ? open : null; }

    // =====================================================================
    // Settings
    // =====================================================================

    private JComponent settingsCard() {
        JPanel p = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(5, 4, 5, 8);
        int y = 0;
        c.gridx = 0; c.gridy = y; p.add(label("Parcours"), c);
        c.gridx = 1; pathCombo.setPrototypeDisplayValue("Un nom de parcours utilisateur assez long"); p.add(pathCombo, c);
        y++;
        c.gridx = 0; c.gridy = y; p.add(label("Claude Code"), c);
        JPanel cl = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        claudeField.setToolTipText("Chemin de la commande claude (Claude Code). Vide = détection automatique.");
        cl.add(claudeField);
        JButton choose = new JButton("…");
        choose.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) { claudeField.setText(fc.getSelectedFile().getAbsolutePath()); detectClaude(); }
        });
        cl.add(choose);
        JButton detect = new JButton("Tester");
        detect.setToolTipText("Chercher Claude Code, sa version et vérifier qu'il est connecté à votre compte (sans requête à Claude)");
        detect.addActionListener(e -> detectClaude());
        cl.add(detect);
        loginButton.setToolTipText("Ouvre une console « claude auth login » : connexion à votre compte Claude dans le navigateur (une seule fois)");
        loginButton.addActionListener(e -> openLogin());
        loginButton.setVisible(false);
        cl.add(loginButton);
        c.gridx = 1; p.add(cl, c);
        y++;
        c.gridx = 1; c.gridy = y; p.add(claudeStatus, c);
        y++;
        c.gridx = 0; c.gridy = y; p.add(label("Modèle"), c);
        JPanel m = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        modelCombo.setEditable(true);
        modelCombo.setPrototypeDisplayValue("Sonnet 5.5 — claude-sonnet-5-5 (défaut de l'organisation)");
        modelCombo.setToolTipText("Modèles autorisés pour votre compte Claude (lus dans la configuration de Claude Code). "
                + "Vide = le modèle par défaut de Claude Code. Un autre nom ou alias (opus, sonnet…) peut être saisi.");
        modelCombo.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean sel, boolean focus) {
                super.getListCellRendererComponent(list, value, index, sel, focus);
                String id = value == null ? "" : value.toString();
                setText(modelText(id));
                return this;
            }
        });
        m.add(modelCombo);
        m.add(modelHint);
        c.gridx = 1; p.add(m, c);
        y++;
        c.gridx = 0; c.gridy = y; p.add(label("Point de départ"), c);
        ButtonGroup g = new ButtonGroup();
        g.add(fromScratch);
        g.add(keepNeoLoad);
        JPanel start = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        start.add(fromScratch);
        start.add(keepNeoLoad);
        c.gridx = 1; p.add(start, c);
        y++;
        c.gridx = 0; c.gridy = y; p.add(label("Vérification"), c);
        JPanel v = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        v.add(new JLabel("Rejouer avec k6 au plus"));
        v.add(iterations);
        v.add(new JLabel("fois · durée max de Claude"));
        v.add(timeout);
        v.add(new JLabel("min"));
        c.gridx = 1; p.add(v, c);
        y++;
        c.gridx = 0; c.gridy = y; p.add(label("Confidentialité"), c);
        c.gridx = 1; p.add(mask, c);
        y++;
        c.gridx = 0; c.gridy = y; p.add(label("Envoyé à Claude"), c);
        c.gridx = 1; p.add(sentLabel, c);
        y++;
        JButton go = new JButton("Lancer la corrélation");
        go.setFont(go.getFont().deriveFont(Font.BOLD));
        go.addActionListener(e -> start());
        JButton cancel = new JButton("Fermer");
        cancel.addActionListener(e -> dispose());
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        btns.add(go);
        btns.add(cancel);
        c.gridx = 1; c.gridy = y; c.insets = new Insets(16, 4, 4, 8); p.add(btns, c);
        c.gridy = y + 1; c.weighty = 1; p.add(new JLabel(" "), c);
        return p;
    }

    private static JLabel label(String s) {
        JLabel l = new JLabel(s);
        l.setForeground(MUTED);
        return l;
    }

    private void loadSettings() {
        claudeField.setText(PREFS.get("ai.claudePath", ""));
        modelCombo.setSelectedItem(PREFS.get("ai.model", ""));
        keepNeoLoad.setSelected(PREFS.getBoolean("ai.keepNeoLoad", false));
        fromScratch.setSelected(!keepNeoLoad.isSelected());
        iterations.setValue(PREFS.getInt("ai.iterations", 5));
        timeout.setValue(PREFS.getInt("ai.timeout", 30));
        mask.setSelected(PREFS.getBoolean("ai.mask", true));
        detectClaude();
        loadModels();
    }

    private void saveSettings() {
        PREFS.put("ai.claudePath", claudeField.getText().trim());
        PREFS.put("ai.model", selectedModel());
        PREFS.putBoolean("ai.keepNeoLoad", keepNeoLoad.isSelected());
        PREFS.putInt("ai.iterations", (Integer) iterations.getValue());
        PREFS.putInt("ai.timeout", (Integer) timeout.getValue());
        PREFS.putBoolean("ai.mask", mask.isSelected());
    }

    private String claudePath;
    /** Claude Code is signed in (null: unknown, older Claude Code without `auth status`). */
    private Boolean claudeLoggedIn;

    private void detectClaude() {
        claudeStatus.setText("Recherche de Claude Code…");
        loginButton.setVisible(false);
        String configured = claudeField.getText().trim();
        new Thread(() -> {
            String path = ClaudeCodeLocator.find(configured);
            String version = path == null ? null : ClaudeCodeLocator.version(path);
            // launched by NeoLoad, Claude Code needs its own sign-in (the Claude application signs in only the one it runs)
            ClaudeCodeLocator.AuthStatus auth = version == null ? null : ClaudeCodeLocator.authStatus(path);
            SwingUtilities.invokeLater(() -> {
                claudePath = version == null ? null : path;
                claudeLoggedIn = auth == null ? null : auth.getLoggedIn();
                String where = path != null && ClaudeCodeLocator.isDesktopBundled(path) ? " · Claude Code de l'application Claude" : "";
                if (path == null) claudeStatus.setText("<html><font color='#c62828'>✖ Claude Code introuvable : installez l'application Claude "
                        + "(onglet Code) ou Claude Code, ou indiquez le chemin de <code>claude</code>.</font></html>");
                else if (version == null) claudeStatus.setText("<html><font color='#c62828'>✖ " + esc(path) + " ne répond pas à --version</font></html>");
                else if (auth != null && !auth.getLoggedIn()) {
                    claudeStatus.setText("<html><font color='#c62828'>✖ " + esc(version) + esc(where) + " · non connecté à votre compte Claude</font>"
                            + "<br><font color='#6e6e6e'>Lancé par NeoLoad, Claude Code a besoin de sa propre connexion (une seule fois) : "
                            + "cliquez « Se connecter… », connectez-vous dans le navigateur, puis « Tester ».</font></html>");
                    loginButton.setVisible(true);
                } else claudeStatus.setText("<html><font color='#2e9650'>✔ " + esc(version) + esc(where)
                        + (auth != null ? " · connecté" + (auth.getMethod() != null ? " (" + esc(auth.getMethod()) + ")" : "") : "") + "</font>"
                        + " <font color='#6e6e6e'>· " + esc(path) + "</font></html>");
                claudeStatus.setToolTipText(path);
                getContentPane().revalidate();
                getContentPane().repaint();
                // the list of models depends on the account Claude Code is signed in with
                loadModels();
            });
        }, "K6-Claude-Detect").start();
    }

    /** Opens a console where the user signs Claude Code in to their account (`claude auth login`, browser). */
    private void openLogin() {
        if (claudePath == null) return;
        try {
            new ProcessBuilder(ClaudeCodeLocator.loginCommand(claudePath)).start();
            claudeStatus.setText("<html><font color='#1e6ec8'>Connexion en cours dans la console et le navigateur : une fois connecté, "
                    + "cliquez « Tester ».</font></html>");
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Impossible d'ouvrir la console de connexion : " + ex.getMessage()
                    + "\nDans un terminal, lancez : \"" + claudePath + "\" auth login", "Corrélation k6 avec Claude", JOptionPane.WARNING_MESSAGE);
        }
    }

    private void loadUserPaths(String selected) {
        new Thread(() -> {
            try {
                LiveConverter.LoadedProject lp = new LiveConverter().load(Paths.get(projectDir));
                List<String> names = lp.getUserPathNames();
                Map<String, int[]> counts = new HashMap<>();
                lp.getProject().getUserPaths().forEach(u -> counts.put(u.getName(), new int[]{K6Validator.requestsOf(u).size(),
                        (int) K6Validator.requestsOf(u).stream().filter(r -> r.getRecordedResponseFile() != null).count()}));
                SwingUtilities.invokeLater(() -> {
                    for (String n : names) pathCombo.addItem(n);
                    if (selected != null && names.contains(selected)) pathCombo.setSelectedItem(selected);
                    Runnable upd = () -> {
                        int[] c = counts.get((String) pathCombo.getSelectedItem());
                        sentLabel.setText(c == null ? " " : "<html><font color='#6e6e6e'>script k6, " + c[0] + " requêtes et " + c[1]
                                + " réponses enregistrées · jamais les mots de passe des variables ni les fichiers de données</font></html>");
                    };
                    pathCombo.addActionListener(e -> upd.run());
                    upd.run();
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Claude correlation: cannot load project: " + ex);
            }
        }, "K6-Claude-Load").start();
    }

    // =====================================================================
    // Run
    // =====================================================================

    void start() {
        String userPath = (String) pathCombo.getSelectedItem();
        if (userPath == null || running != null) return;
        if (claudePath == null) {
            JOptionPane.showMessageDialog(this, "Claude Code est introuvable. Installez l'application Claude (onglet Code) ou Claude Code, "
                    + "puis cliquez « Tester ».", "Corrélation k6 avec Claude", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (Boolean.FALSE.equals(claudeLoggedIn)) {
            int c = JOptionPane.showConfirmDialog(this, "Claude Code n'est pas connecté à votre compte Claude : la corrélation échouerait "
                    + "(« Failed to authenticate »).\nOuvrir la connexion maintenant ? (une seule fois, dans le navigateur, puis « Tester »)",
                    "Corrélation k6 avec Claude", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (c == JOptionPane.YES_OPTION) openLogin();
            return;
        }
        K6CheckOptionsDialog.Options check = K6CheckOptionsDialog.Options.load();
        String k6 = check.k6Binary.isEmpty() ? K6Validator.Companion.findK6(null) : check.k6Binary;
        if (k6 == null) {
            JOptionPane.showMessageDialog(this, "Binaire k6 introuvable (options du Check User Path K6).", "Corrélation k6 avec Claude", JOptionPane.WARNING_MESSAGE);
            return;
        }
        saveSettings();
        List<String> verify;
        try {
            String java = Paths.get(System.getProperty("java.home"), "bin", System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
            String jar = Paths.get(ClaudeCorrelation.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
            verify = Arrays.asList(java, "-cp", jar, "com.neotys.k6.ai.VerifyMain");
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Commande de vérification introuvable : " + ex.getMessage());
            return;
        }
        String model = selectedModel();
        ClaudeCorrelation.Options o = new ClaudeCorrelation.Options(claudePath, k6, verify, check.envMap(), model.isEmpty() ? null : model,
                keepNeoLoad.isSelected(), (Integer) iterations.getValue(), mask.isSelected(), ((Integer) timeout.getValue()).longValue(),
                check.proxyBlocking(this));
        Path work = Paths.get(System.getProperty("java.io.tmpdir"), "neoload-k6-claude", userPath.replaceAll("[^A-Za-z0-9._-]+", "_"));

        ClaudeCorrelation corr = new ClaudeCorrelation();
        running = corr;
        events.clear();
        actions = 0;
        kIter.setText("0"); kConform.setText("—"); kActions.setText("0"); kBefore.setText("—");
        state.setForeground(new Color(30, 110, 200));
        state.setText("Préparation de « " + userPath + " »…");
        cards.show(body, "progress");
        started = System.currentTimeMillis();
        clockTimer.start();
        stopButton.setEnabled(true);
        setTitle("Corrélation k6 avec Claude — " + userPath);
        new Thread(() -> {
            ClaudeCorrelation.Report r = null;
            String error = null;
            try {
                ClaudeCorrelation.Workspace ws = corr.prepare(Paths.get(projectDir), userPath, o, work, ev -> { onEvent(ev); return kotlin.Unit.INSTANCE; });
                SwingUtilities.invokeLater(() -> {
                    kBefore.setText(ws.getInitial().getConform() + " / " + ws.getInitial().getTotal());
                    state.setText("Claude travaille sur « " + userPath + " »…");
                });
                r = corr.run(ws, userPath, o, ev -> { onEvent(ev); return kotlin.Unit.INSTANCE; });
            } catch (Throwable ex) {
                error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                NeoLoadK6Agent.log("Claude correlation failed: " + ex);
            }
            final ClaudeCorrelation.Report rep = r;
            final String err = error;
            SwingUtilities.invokeLater(() -> finished(rep, err));
        }, "K6-Claude-Run").start();
    }

    private void onEvent(ClaudeCorrelation.Event e) {
        SwingUtilities.invokeLater(() -> {
            events.add(e);
            int last = eventsTable.getRowCount() - 1;
            if (last >= 0) eventsTable.scrollRectToVisible(eventsTable.getCellRect(last, 0, true));
            if (!"Claude".equals(e.getKind()) && !"Export".equals(e.getKind())) kActions.setText(String.valueOf(++actions));
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("Itération (\\d+) : (\\d+) / (\\d+)").matcher(e.getText());
            if (m.find()) { kIter.setText(m.group(1)); kConform.setText(m.group(2) + " / " + m.group(3)); }
            java.util.regex.Matcher a = java.util.regex.Pattern.compile("Après corrélation : (\\d+) / (\\d+)").matcher(e.getText());
            if (a.find()) kConform.setText(a.group(1) + " / " + a.group(2));
        });
    }

    /** Debug channel: model used by Claude Code ("" = the one configured in Claude Code). */
    void setModel(String model) { modelCombo.setSelectedItem(model == null ? "" : model.trim()); }

    /** Model id given to Claude Code ("" = its default): the typed text, or the id of the chosen line. */
    private String selectedModel() {
        Object typed = modelCombo.isEditable() ? modelCombo.getEditor().getItem() : modelCombo.getSelectedItem();
        String s = typed == null ? "" : typed.toString().trim();
        // a label shown in the editor (« Sonnet 5.5 — claude-sonnet-5-5 ») is turned back into its id
        int dash = s.lastIndexOf(" — ");
        if (dash >= 0) s = s.substring(dash + 3).replaceAll("\\s*\\(.*\\)$", "").trim();
        return s;
    }

    /** « Sonnet 5.5 — claude-sonnet-5-5 (défaut de l'organisation) », or « Défaut de Claude Code (…) » for "". */
    private String modelText(String id) {
        if (id.isEmpty()) {
            String def = orgDefaultModel == null ? null : modelLabels.getOrDefault(orgDefaultModel, orgDefaultModel);
            return "Défaut de Claude Code" + (def != null ? " (" + def + ")" : "");
        }
        String label = modelLabels.get(id);
        if (label == null) return id;
        return label + " — " + id + (id.equals(orgDefaultModel) ? " (défaut de l'organisation)" : "");
    }

    /** Fills the model list with the models of the signed-in account (read off the event thread). */
    private void loadModels() {
        new Thread(() -> {
            com.neotys.k6.ai.ClaudeCodeModels.Available a;
            try {
                a = com.neotys.k6.ai.ClaudeCodeModels.available();
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Claude models not read: " + ex);
                return;
            }
            final com.neotys.k6.ai.ClaudeCodeModels.Available av = a;
            SwingUtilities.invokeLater(() -> {
                String current = selectedModel();
                orgDefaultModel = av.getOrgDefault();
                modelLabels.clear();
                DefaultComboBoxModel<String> model = new DefaultComboBoxModel<>();
                model.addElement("");
                for (com.neotys.k6.ai.ClaudeCodeModels.Model x : av.getModels()) {
                    modelLabels.put(x.getId(), x.getLabel());
                    model.addElement(x.getId());
                }
                if (!current.isEmpty() && model.getIndexOf(current) < 0) model.addElement(current);
                modelCombo.setModel(model);
                modelCombo.setSelectedItem(current);
                modelHint.setText("<html><font color='#6e6e6e'>" + av.getModels().size() + " modèle(s) · " + esc(av.getSource())
                        + (orgDefaultModel != null ? " · vide = " + esc(modelLabels.getOrDefault(orgDefaultModel, orgDefaultModel)) : "")
                        + "</font></html>");
            });
        }, "K6-Claude-Models").start();
    }

    void stopRun() {
        ClaudeCorrelation c = running;
        if (c != null) { c.stop(); state.setText("Arrêt de Claude Code…"); }
    }

    private void finished(ClaudeCorrelation.Report r, String error) {
        running = null;
        clockTimer.stop();
        stopButton.setEnabled(false);
        if (r == null) {
            state.setForeground(KO);
            state.setText("✖ " + (error == null ? "Échec" : error));
            return;
        }
        report = r;
        showReport(r);
        cards.show(body, "report");
    }

    private JComponent progressCard() {
        JPanel p = new JPanel(new BorderLayout(0, 8));
        JPanel top = new JPanel(new BorderLayout(10, 0));
        state.setFont(state.getFont().deriveFont(Font.BOLD));
        top.add(state, BorderLayout.CENTER);
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        clock.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        right.add(clock);
        stopButton.addActionListener(e -> stopRun());
        right.add(stopButton);
        top.add(right, BorderLayout.EAST);
        JPanel kpis = new JPanel(new GridLayout(1, 4, 8, 0));
        kpis.add(kpiBox("Conformes avant", kBefore));
        kpis.add(kpiBox("Itérations k6 de Claude", kIter));
        kpis.add(kpiBox("Requêtes conformes", kConform));
        kpis.add(kpiBox("Actions de Claude", kActions));
        JPanel north = new JPanel(new BorderLayout(0, 8));
        north.add(top, BorderLayout.NORTH);
        north.add(kpis, BorderLayout.CENTER);
        p.add(north, BorderLayout.NORTH);
        eventsTable.setRowHeight(22);
        eventsTable.getColumnModel().getColumn(0).setPreferredWidth(70);
        eventsTable.getColumnModel().getColumn(0).setMaxWidth(80);
        eventsTable.getColumnModel().getColumn(1).setPreferredWidth(110);
        eventsTable.getColumnModel().getColumn(1).setMaxWidth(130);
        eventsTable.getColumnModel().getColumn(2).setPreferredWidth(800);
        eventsTable.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean s, boolean f, int row, int col) {
                super.getTableCellRendererComponent(t, v, s, f, row, col);
                ClaudeCorrelation.Event ev = events.rows.get(row);
                if (!s) setForeground("Refus".equals(ev.getKind()) ? KO : "Claude".equals(ev.getKind()) ? new Color(120, 70, 40)
                        : col == 1 ? MUTED : new Color(30, 30, 30));
                return this;
            }
        });
        ToolTipManager.sharedInstance().registerComponent(eventsTable);
        p.add(new JScrollPane(eventsTable), BorderLayout.CENTER);
        return p;
    }

    // =====================================================================
    // Report
    // =====================================================================

    private JComponent reportCard() {
        JPanel p = new JPanel(new BorderLayout(0, 8));
        verdict.setFont(verdict.getFont().deriveFont(Font.BOLD, 14f));
        JPanel kpis = new JPanel(new GridLayout(1, 4, 8, 0));
        kpis.add(kpiBox("Avant (point de départ)", rBefore));
        kpis.add(kpiBox("Après (vérifié par le plugin)", rAfter));
        kpis.add(kpiBox("Variables corrélées", rCorrelated));
        kpis.add(kpiBox("À revoir", rReview));
        JPanel north = new JPanel(new BorderLayout(0, 8));
        north.add(verdict, BorderLayout.NORTH);
        north.add(kpis, BorderLayout.CENTER);
        p.add(north, BorderLayout.NORTH);
        corrTable.setRowHeight(22);
        int[] w = {150, 160, 320, 220, 160, 40};
        for (int i = 0; i < w.length; i++) corrTable.getColumnModel().getColumn(i).setPreferredWidth(w[i]);
        corrTable.getColumnModel().getColumn(5).setMaxWidth(50);
        corrTable.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean s, boolean f, int row, int col) {
                super.getTableCellRendererComponent(t, v, s, f, row, col);
                Boolean ok = corrModel.ok(t.convertRowIndexToModel(row));
                setFont(col == 1 || col == 4 ? new Font(Font.MONOSPACED, Font.PLAIN, 11) : t.getFont());
                setHorizontalAlignment(col == 5 ? CENTER : LEFT);
                if (!s) {
                    setForeground(ok == null ? MUTED : ok ? (col == 5 ? OK : new Color(30, 30, 30)) : KO);
                    setBackground(ok != null && !ok ? new Color(255, 242, 242) : t.getBackground());
                }
                return this;
            }
        });
        ToolTipManager.sharedInstance().registerComponent(corrTable);
        summaryArea.setEditable(false);
        summaryArea.setLineWrap(true);
        summaryArea.setWrapStyleWord(true);
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, new JScrollPane(corrTable), new JScrollPane(summaryArea));
        split.setResizeWeight(0.75);
        split.setBorder(null);
        p.add(split, BorderLayout.CENTER);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        JButton diff = new JButton("Voir les différences du script");
        diff.addActionListener(e -> showDiff());
        JButton script = new JButton("Voir le script");
        script.addActionListener(e -> showText("Script corrélé", read(report.getScript())));
        JButton html = new JButton("Rapport HTML…");
        html.addActionListener(e -> exportHtml());
        JButton save = new JButton("Enregistrer le script…");
        save.setFont(save.getFont().deriveFont(Font.BOLD));
        save.addActionListener(e -> saveScript());
        JButton folder = new JButton("Dossier de travail");
        folder.addActionListener(e -> { try { Desktop.getDesktop().open(report.getWorkspace().toFile()); } catch (Exception ignored) { } });
        JButton again = new JButton("Nouvelle corrélation");
        again.addActionListener(e -> cards.show(body, "settings"));
        JButton close = new JButton("Fermer");
        close.addActionListener(e -> dispose());
        for (JButton b : new JButton[]{diff, script, html, save, folder, again, close}) btns.add(b);
        p.add(btns, BorderLayout.SOUTH);
        return p;
    }

    private void showReport(ClaudeCorrelation.Report r) {
        ClaudeCorrelation.CheckSummary b = r.getBefore(), a = r.getAfter();
        long review = r.getCorrelations().stream().filter(c -> !c.getOk()).count() + r.getNotCorrelated().size();
        String time = K6LiveRunDialog.fmt(r.getDurationMs() / 1000);
        String extra = " · " + r.getUserPath() + " · " + r.getIterations() + " itération(s) · " + time
                + (r.getCostUsd() != null ? String.format(Locale.ROOT, " · coût indiqué par Claude Code : %.2f $", r.getCostUsd()) : "");
        if (r.getError() != null) {
            verdict.setForeground(KO);
            verdict.setText("<html>✖ " + esc(r.getError()) + "<font color='#6e6e6e'>" + esc(extra) + "</font></html>");
        } else if (r.getSuccess()) {
            verdict.setForeground(OK);
            verdict.setText("<html>✔ Corrélation réussie<font color='#6e6e6e'>" + esc(extra) + "</font></html>");
        } else {
            verdict.setForeground(new Color(180, 110, 0));
            verdict.setText("<html>◐ Corrélation partielle<font color='#6e6e6e'>" + esc(extra) + "</font></html>");
        }
        rBefore.setText(b == null ? "—" : b.getConform() + " / " + b.getTotal());
        rAfter.setText(a == null ? "—" : a.getLoads() ? a.getConform() + " / " + a.getTotal() : "ne se charge pas");
        rAfter.setForeground(a != null && a.getLoads() && a.getConform() == a.getTotal() ? OK : KO);
        rCorrelated.setText(String.valueOf(r.getCorrelations().size()));
        rReview.setText(String.valueOf(review));
        rReview.setForeground(review > 0 ? KO : new Color(30, 30, 30));
        corrModel.set(r.getCorrelations(), r.getNotCorrelated());
        StringBuilder sb = new StringBuilder();
        if (!r.getSummary().isBlank()) sb.append("Résumé de Claude : ").append(r.getSummary().trim()).append("\n\n");
        if (a != null) sb.append("Vérification finale par le plugin :\n").append(a.getText());
        summaryArea.setText(sb.toString());
        summaryArea.setCaretPosition(0);
    }

    // =====================================================================
    // Actions
    // =====================================================================

    private static String read(Path p) {
        try { return Files.readString(p); } catch (Exception e) { return "(illisible : " + e.getMessage() + ")"; }
    }

    private void showText(String title, String text) {
        JTextArea a = new JTextArea(text);
        a.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        a.setEditable(false);
        a.setCaretPosition(0);
        JDialog d = new JDialog(this, title, ModalityType.MODELESS);
        d.setContentPane(new JScrollPane(a));
        d.setSize(1000, 700);
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    /** Line diff (LCS) between the starting script and Claude's script, changed lines with 3 lines of context. */
    private void showDiff() {
        List<String> a = Arrays.asList(read(report.getInitialScript()).split("\n", -1));
        List<String> b = Arrays.asList(read(report.getScript()).split("\n", -1));
        JTextPane pane = new JTextPane();
        pane.setEditable(false);
        pane.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        StyledDocument doc = pane.getStyledDocument();
        SimpleAttributeSet add = new SimpleAttributeSet(), del = new SimpleAttributeSet(), ctx = new SimpleAttributeSet(), hdr = new SimpleAttributeSet();
        StyleConstants.setBackground(add, new Color(220, 245, 225));
        StyleConstants.setBackground(del, new Color(255, 225, 225));
        StyleConstants.setForeground(ctx, new Color(120, 120, 120));
        StyleConstants.setForeground(hdr, new Color(30, 110, 200));
        StyleConstants.setBold(hdr, true);
        try {
            if ((long) a.size() * b.size() > 60_000_000L) {
                doc.insertString(0, "Scripts trop longs pour afficher les différences ici : ouvrez le dossier de travail.", null);
            } else {
                List<String[]> ops = diff(a, b);
                int changes = 0;
                for (int i = 0; i < ops.size(); i++) {
                    String op = ops.get(i)[0];
                    if (op.equals(" ")) {
                        boolean near = false;
                        for (int k = Math.max(0, i - 3); k <= Math.min(ops.size() - 1, i + 3); k++) if (!ops.get(k)[0].equals(" ")) near = true;
                        if (!near) continue;
                        if (i > 0 && ops.get(i - 1)[0].equals(" ")) {
                            boolean prevNear = false;
                            for (int k = Math.max(0, i - 4); k <= Math.min(ops.size() - 1, i + 2); k++) if (!ops.get(k)[0].equals(" ")) prevNear = true;
                            if (!prevNear) doc.insertString(doc.getLength(), "@@ ligne " + ops.get(i)[2] + " @@\n", hdr);
                        }
                        doc.insertString(doc.getLength(), "  " + ops.get(i)[1] + "\n", ctx);
                    } else {
                        changes++;
                        doc.insertString(doc.getLength(), op + " " + ops.get(i)[1] + "\n", op.equals("+") ? add : del);
                    }
                }
                if (changes == 0) doc.insertString(0, "Aucune différence : Claude n'a pas modifié le script.\n", hdr);
                else doc.insertString(0, changes + " ligne(s) ajoutée(s) ou supprimée(s) par Claude\n\n", hdr);
            }
        } catch (Exception ignored) { }
        pane.setCaretPosition(0);
        JDialog d = new JDialog(this, "Différences : script de départ → script corrélé par Claude", ModalityType.MODELESS);
        d.setContentPane(new JScrollPane(pane));
        d.setSize(1100, 760);
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    /** {op, line, line number in the new file} with op " ", "-" or "+". */
    static List<String[]> diff(List<String> a, List<String> b) {
        int n = a.size(), m = b.size();
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) for (int j = m - 1; j >= 0; j--)
            lcs[i][j] = a.get(i).equals(b.get(j)) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
        List<String[]> out = new ArrayList<>();
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (a.get(i).equals(b.get(j))) { out.add(new String[]{" ", a.get(i), String.valueOf(j + 1)}); i++; j++; }
            else if (lcs[i + 1][j] >= lcs[i][j + 1]) { out.add(new String[]{"-", a.get(i), String.valueOf(j + 1)}); i++; }
            else { out.add(new String[]{"+", b.get(j), String.valueOf(j + 1)}); j++; }
        }
        while (i < n) out.add(new String[]{"-", a.get(i++), String.valueOf(m)});
        while (j < m) { out.add(new String[]{"+", b.get(j), String.valueOf(j + 1)}); j++; }
        return out;
    }

    /** Copies k6/ (scripts, lib, data) to a chosen folder, the script without the validation trace. */
    private void saveScript() {
        JFileChooser fc = new JFileChooser();
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle("Dossier où enregistrer le script k6 corrélé (scripts/, lib/, data/)");
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path target = fc.getSelectedFile().toPath();
        Path src = report.getWorkspace().resolve("k6");
        try (Stream<Path> files = Files.walk(src)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                Path rel = src.relativize(f);
                if (rel.getFileName() != null && rel.getFileName().toString().startsWith(".check-")) continue;
                Path dst = target.resolve(rel.toString());
                if (Files.isDirectory(f)) { Files.createDirectories(dst); continue; }
                Files.createDirectories(dst.getParent());
                if (f.equals(report.getScript())) Files.writeString(dst, ClaudeCorrelation.cleanForExport(Files.readString(f)));
                else Files.copy(f, dst, StandardCopyOption.REPLACE_EXISTING);
            }
            JOptionPane.showMessageDialog(this, "Script enregistré dans " + target.resolve("scripts"), "Enregistrer le script", JOptionPane.INFORMATION_MESSAGE);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Enregistrement impossible : " + ex.getMessage(), "Enregistrer le script", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void exportHtml() {
        JFileChooser fc = new JFileChooser();
        fc.setSelectedFile(new File(System.getProperty("user.home"), "correlation-claude-" + report.getUserPath().replaceAll("[^A-Za-z0-9._-]+", "_") + ".html"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        ClaudeCorrelation.Report r = report;
        StringBuilder h = new StringBuilder("<!doctype html><html lang='fr'><head><meta charset='utf-8'><title>Corrélation k6 — ")
                .append(esc(r.getUserPath())).append("</title><style>body{font-family:-apple-system,Segoe UI,sans-serif;margin:24px;color:#222}"
                        + "table{border-collapse:collapse;width:100%;font-size:13px}td,th{border-bottom:1px solid #e5e5e5;padding:4px 6px;text-align:left}"
                        + "th{color:#666;font-weight:500}.ok{color:#2e7d32}.ko{color:#c62828}code{font-size:12px}pre{background:#f6f6f6;padding:8px;font-size:12px}</style></head><body>");
        h.append("<h1>Corrélation k6 avec Claude — ").append(esc(r.getUserPath())).append("</h1>");
        h.append("<p class='").append(r.getSuccess() ? "ok" : "ko").append("'><b>").append(r.getSuccess() ? "✔ Corrélation réussie" : r.getError() != null ? "✖ " + esc(r.getError()) : "◐ Corrélation partielle").append("</b></p>");
        if (r.getBefore() != null && r.getAfter() != null) h.append("<p>Requêtes conformes : avant <b>").append(r.getBefore().getConform()).append(" / ").append(r.getBefore().getTotal())
                .append("</b>, après <b>").append(r.getAfter().getConform()).append(" / ").append(r.getAfter().getTotal()).append("</b> (vérifié par le plugin)</p>");
        h.append("<p>").append(esc(r.getSummary())).append("</p><h2>Variables corrélées</h2><table><tr><th>Variable</th><th>Valeur enregistrée</th><th>Source</th><th>Extracteur</th><th>Utilisée dans</th><th>Valeur au rejeu</th><th>État</th></tr>");
        for (ClaudeCorrelation.Correlation c : r.getCorrelations()) {
            h.append("<tr><td>").append(esc(c.getVariable())).append("</td><td><code>").append(esc(cut(c.getRecordedValue(), 1))).append("</code></td><td>")
                    .append(esc(c.getSource())).append("</td><td><code>").append(esc(c.getExtractor())).append("</code></td><td>").append(esc(String.join(", ", c.getUsedIn())))
                    .append("</td><td><code>").append(esc(String.valueOf(c.getCheckValue() != null ? c.getCheckValue() : c.getClaudeReplayValue()))).append("</code></td><td class='")
                    .append(c.getOk() ? "ok'>✔" : "ko'>✖").append("</td></tr>");
        }
        h.append("</table>");
        if (!r.getNotCorrelated().isEmpty()) {
            h.append("<h2>Valeurs non corrélées</h2><table><tr><th>Valeur</th><th>Utilisée dans</th><th>Raison</th></tr>");
            for (ClaudeCorrelation.Suspect s : r.getNotCorrelated()) h.append("<tr><td><code>").append(esc(s.getValue())).append("</code></td><td>")
                    .append(esc(String.join(", ", s.getUsedIn()))).append("</td><td>").append(esc(s.getReason())).append("</td></tr>");
            h.append("</table>");
        }
        if (r.getAfter() != null) h.append("<h2>Vérification finale</h2><pre>").append(esc(r.getAfter().getText())).append("</pre>");
        h.append("</body></html>");
        try {
            Files.writeString(fc.getSelectedFile().toPath(), h.toString(), StandardCharsets.UTF_8);
            Desktop.getDesktop().browse(fc.getSelectedFile().toURI());
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Export impossible : " + ex.getMessage());
        }
    }

    // =====================================================================
    // Models and helpers
    // =====================================================================

    private static JLabel kpi() {
        JLabel l = new JLabel("—");
        l.setFont(l.getFont().deriveFont(Font.BOLD, 17f));
        return l;
    }

    private static JPanel kpiBox(String label, JLabel value) {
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

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String cut(String s, int lines) {
        if (s == null) return "";
        String[] l = s.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(lines, l.length); i++) sb.append(l[i].length() > 180 ? l[i].substring(0, 180) + " …" : l[i]).append('\n');
        return sb.toString().trim();
    }

    private static final class EventsModel extends AbstractTableModel {
        final List<ClaudeCorrelation.Event> rows = new ArrayList<>();
        final List<String> times = new ArrayList<>();
        private long t0;
        private final String[] cols = {"Temps", "Étape", "Détail"};

        void clear() { rows.clear(); times.clear(); t0 = System.currentTimeMillis(); fireTableDataChanged(); }

        void add(ClaudeCorrelation.Event e) {
            rows.add(e);
            times.add(K6LiveRunDialog.fmt((System.currentTimeMillis() - t0) / 1000));
            fireTableRowsInserted(rows.size() - 1, rows.size() - 1);
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return 3; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) {
            ClaudeCorrelation.Event e = rows.get(r);
            return c == 0 ? times.get(r) : c == 1 ? e.getKind() : e.getText().replace('\n', ' ');
        }
    }

    private static final class CorrModel extends AbstractTableModel {
        private final List<Object> rows = new ArrayList<>();
        private final String[] cols = {"Variable", "Valeur enregistrée", "Source → extracteur", "Utilisée dans", "Valeur au rejeu", "État"};

        void set(List<ClaudeCorrelation.Correlation> c, List<ClaudeCorrelation.Suspect> s) {
            rows.clear();
            rows.addAll(c);
            rows.addAll(s);
            fireTableDataChanged();
        }

        Boolean ok(int r) {
            Object o = rows.get(r);
            return o instanceof ClaudeCorrelation.Correlation ? ((ClaudeCorrelation.Correlation) o).getOk() : Boolean.FALSE;
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) {
            Object o = rows.get(r);
            if (o instanceof ClaudeCorrelation.Correlation) {
                ClaudeCorrelation.Correlation x = (ClaudeCorrelation.Correlation) o;
                switch (c) {
                    case 0: return x.getVariable();
                    case 1: return x.getRecordedValue();
                    case 2: return x.getSource() + (x.getExtractor().isEmpty() ? "" : " · " + x.getExtractor());
                    case 3: return x.getUsedIn().size() == 1 ? x.getUsedIn().get(0) : x.getUsedIn().size() + " requêtes";
                    case 4: return x.getCheckValue() != null ? x.getCheckValue() : x.getClaudeReplayValue() == null ? "—" : x.getClaudeReplayValue();
                    default: return x.getOk() ? "✔" : "✖";
                }
            }
            ClaudeCorrelation.Suspect s = (ClaudeCorrelation.Suspect) o;
            switch (c) {
                case 0: return "(non corrélée)";
                case 1: return s.getValue();
                case 2: return s.getReason();
                case 3: return s.getUsedIn().size() == 1 ? s.getUsedIn().get(0) : s.getUsedIn().size() + " requêtes";
                case 4: return "—";
                default: return "✖";
            }
        }

        String tooltip(int r) {
            Object o = rows.get(r);
            if (o instanceof ClaudeCorrelation.Correlation) {
                ClaudeCorrelation.Correlation x = (ClaudeCorrelation.Correlation) o;
                String check = x.getCheckFound() == null ? "non tracée par le rejeu du plugin (variable absente de nlTrace) : état selon Claude"
                        : x.getCheckFound() ? "extraite au rejeu du plugin : " + x.getCheckValue() : "NON extraite au rejeu du plugin (valeur par défaut)";
                return "<html><b>" + esc(x.getVariable()) + "</b><br>Source : " + esc(x.getSource()) + "<br>Extracteur : <code>" + esc(x.getExtractor())
                        + "</code><br>Utilisée dans : " + esc(String.join(", ", x.getUsedIn())) + "<br>Vérification : " + esc(check)
                        + (x.getNote().isEmpty() ? "" : "<br>Remarque : " + esc(x.getNote())) + "</html>";
            }
            ClaudeCorrelation.Suspect s = (ClaudeCorrelation.Suspect) o;
            return "<html>Non corrélée : <code>" + esc(s.getValue()) + "</code><br>Utilisée dans : " + esc(String.join(", ", s.getUsedIn()))
                    + "<br>Raison : " + esc(s.getReason()) + "</html>";
        }
    }
}

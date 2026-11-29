package com.neotys.k6.gui;

import com.neotys.k6.converter.LiveConverter;
import com.neotys.k6.generator.SourceNode;
import com.neotys.k6.playwright.PlaywrightMode;
import com.neotys.k6.playwright.PlaywrightRunner;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeCellRenderer;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.prefs.Preferences;

/**
 * "Check User Path Playwright": plays the Playwright script of a User Path once (Chromium, {@link PlaywrightRunner})
 * and shows its steps (✔/✖), a screenshot per step, the requests made, the coverage of the requests recorded by NeoLoad,
 * the script and the Playwright log; trace and HTML report open from the toolbar.
 */
class PlaywrightCheckDialog extends JDialog {

    interface Host {
        LiveConverter.LoadedProject project();

        /** The Playwright script (with source map) of [userPath] in [mode]; called off the EDT. */
        LiveConverter.LiveScript script(String userPath, PlaywrightMode mode);

        /** Shows lines [start, end] of the [mode] script of [userPath] in the Playwright tab (switching mode if needed). */
        void showInTab(String userPath, PlaywrightMode mode, int start, int end);
    }

    private static final Preferences PREFS = Preferences.userNodeForPackage(PlaywrightCheckDialog.class);
    private static final Color OK = new Color(46, 150, 80);
    private static final Color KO = new Color(198, 40, 40);
    private static final Color WARN = new Color(186, 117, 23);
    private static final Color MUTED = new Color(120, 120, 120);

    private final Host host;
    private String userPath;
    private final JLabel pathLabel = new JLabel();
    private final JComboBox<String> modeCombo = new JComboBox<>(new String[]{"Navigateur", "API"});
    private final JButton runButton = new JButton("Lancer");
    private final JButton optionsButton = new JButton("Options…");
    private final JButton traceButton = new JButton("Ouvrir la trace");
    private final JButton reportButton = new JButton("Rapport HTML");
    private final JButton folderButton = new JButton("Dossier");
    private final JLabel verdict = new JLabel(" ");
    private final JLabel coverageLabel = new JLabel(" ");
    private final DefaultMutableTreeNode root = new DefaultMutableTreeNode("root");
    private final JTree tree = new JTree(new DefaultTreeModel(root));
    private final JTabbedPane tabs = new JTabbedPane();
    private final JEditorPane details = new JEditorPane("text/html", "");
    private final JLabel shot = new JLabel("", SwingConstants.CENTER);
    private final NetModel netModel = new NetModel();
    private final CoverageModel coverageModel = new CoverageModel();
    private final JsCodeView code = new JsCodeView();
    private final JTextArea logArea = new JTextArea();
    private PlaywrightRunner.Result result;
    private LiveConverter.LiveScript script;
    private volatile boolean running;

    PlaywrightCheckDialog(Window owner, Host host, String userPath, PlaywrightMode mode) {
        super(owner, "Check User Path Playwright", ModalityType.MODELESS);
        this.host = host;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 6));
        JLabel icon = new JLabel(K6LivePanel.playwrightIcon());
        bar.add(icon);
        pathLabel.setFont(pathLabel.getFont().deriveFont(Font.BOLD));
        bar.add(pathLabel);
        bar.add(new JLabel("  Mode"));
        bar.add(modeCombo);
        runButton.setFont(runButton.getFont().deriveFont(Font.BOLD));
        runButton.addActionListener(e -> startRun());
        bar.add(runButton);
        optionsButton.addActionListener(e -> options());
        bar.add(optionsButton);
        traceButton.addActionListener(e -> openTrace());
        reportButton.addActionListener(e -> openReport());
        folderButton.addActionListener(e -> openFolder());
        bar.add(traceButton);
        bar.add(reportButton);
        bar.add(folderButton);
        JPanel status = new JPanel(new FlowLayout(FlowLayout.LEFT, 14, 2));
        verdict.setFont(verdict.getFont().deriveFont(Font.BOLD));
        status.add(verdict);
        status.add(coverageLabel);
        JPanel north = new JPanel(new BorderLayout());
        north.add(bar, BorderLayout.NORTH);
        north.add(status, BorderLayout.SOUTH);

        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.setCellRenderer(new StepRenderer());
        tree.addTreeSelectionListener(e -> showStep());
        tree.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) showInTab(); }
        });
        details.setEditable(false);
        tabs.addTab("Détails", new JScrollPane(details));
        tabs.addTab("Capture", new JScrollPane(shot));
        JTable net = new JTable(netModel);
        net.setRowHeight(20);
        net.setAutoCreateRowSorter(true);
        int[] nw = {160, 60, 560, 60, 60, 80};
        for (int i = 0; i < nw.length; i++) net.getColumnModel().getColumn(i).setPreferredWidth(nw[i]);
        tabs.addTab("Réseau", new JScrollPane(net));
        JTable cov = new JTable(coverageModel);
        cov.setRowHeight(20);
        cov.setAutoCreateRowSorter(true);
        int[] cw = {40, 220, 60, 420, 80, 80, 40};
        for (int i = 0; i < cw.length; i++) cov.getColumnModel().getColumn(i).setPreferredWidth(cw[i]);
        cov.getColumnModel().getColumn(6).setCellRenderer(new DefaultTableCellRenderer() {
            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean s, boolean f, int r, int c) {
                super.getTableCellRendererComponent(t, v, s, f, r, c);
                setHorizontalAlignment(CENTER);
                if (!s) setForeground("✔".equals(v) ? OK : "⚠".equals(v) ? WARN : "–".equals(v) ? MUTED : KO);
                return this;
            }
        });
        tabs.addTab("Couverture", new JScrollPane(cov));
        tabs.addTab("Code", code);
        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        tabs.addTab("Journal", new JScrollPane(logArea));

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, new JScrollPane(tree), tabs);
        split.setDividerLocation(330);
        JPanel content = new JPanel(new BorderLayout());
        content.add(north, BorderLayout.NORTH);
        content.add(split, BorderLayout.CENTER);
        setContentPane(content);
        setSize(1200, 780);
        setLocationRelativeTo(owner);
        setUserPath(userPath, mode);
    }

    void setUserPath(String userPath, PlaywrightMode mode) {
        if (running) return;
        this.userPath = userPath;
        pathLabel.setText(userPath);
        modeCombo.setSelectedIndex(mode == PlaywrightMode.API ? 1 : 0);
        result = null;
        root.removeAllChildren();
        ((DefaultTreeModel) tree.getModel()).reload();
        netModel.set(new ArrayList<>());
        coverageModel.set(new ArrayList<>());
        verdict.setForeground(MUTED);
        verdict.setText("Prêt : « Lancer » joue le script une fois avec Chromium" + (mode == PlaywrightMode.API ? " (requêtes rejouées)" : ""));
        coverageLabel.setText(" ");
        details.setText("<html><body style='font-family:sans-serif;font-size:11px;color:#555'>Le script est joué par <b>npx playwright test</b> "
                + "(Node.js requis ; @playwright/test et Chromium sont installés une fois dans ~/.neotys/playwright-runtime).<br><br>"
                + "La <b>couverture</b> compare les requêtes faites pendant le rejeu à celles enregistrées par NeoLoad. "
                + "Attention : le parcours est réellement joué sur l'application.</body></html>");
        setButtons();
        loadScript(mode);
    }

    private PlaywrightMode mode() {
        return modeCombo.getSelectedIndex() == 1 ? PlaywrightMode.API : PlaywrightMode.BROWSER;
    }

    private void loadScript(PlaywrightMode mode) {
        String name = userPath;
        new Thread(() -> {
            try {
                LiveConverter.LiveScript s = host.script(name, mode);
                javax.swing.text.StyledDocument doc = JsCodeView.buildDocument(s.getContent());
                SwingUtilities.invokeLater(() -> { script = s; code.setDocument(doc); });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Playwright check: script failed: " + ex);
            }
        }, "Playwright-Check-Script").start();
    }

    // ------------------------------------------------------------------ run

    void startRun() {
        if (running || userPath == null) return;
        LiveConverter.LoadedProject lp = host.project();
        if (lp == null) return;
        running = true;
        setButtons();
        logArea.setText("");
        verdict.setForeground(MUTED);
        verdict.setText("Rejeu de « " + userPath + " » avec Playwright…");
        coverageLabel.setText(" ");
        final PlaywrightMode mode = mode();
        loadScript(mode);
        final String name = userPath;
        final PlaywrightRunner.Options o = new PlaywrightRunner.Options(mode, PREFS.getBoolean("pw.headed", false),
                Math.max(1, PREFS.getInt("pw.iterations", 1)), PREFS.getBoolean("pw.think", false), envMap(PREFS.get("pw.env", "")),
                Math.max(60, PREFS.getInt("pw.timeout2", (int) PlaywrightRunner.DEFAULT_TIMEOUT_SECONDS)), PlaywrightRunner.defaultRuntimeDir(),
                PREFS.get("pw.npm", "").trim().isEmpty() ? null : PREFS.get("pw.npm", "").trim(),
                K6CheckOptionsDialog.Options.load().ignoredExtensions(),
                Math.max(1, PREFS.getInt("pw.wait", (int) PlaywrightRunner.DEFAULT_WAIT_SECONDS)),
                K6CheckOptionsDialog.Options.load().proxyBlocking(this));
        new Thread(() -> {
            PlaywrightRunner.Result r = null;
            String error = null;
            try {
                r = new PlaywrightRunner().validate(lp.getProjectDir(), lp.getProject(), name, o, line -> {
                    SwingUtilities.invokeLater(() -> logArea.append(line + "\n"));
                    return kotlin.Unit.INSTANCE;
                });
            } catch (Throwable ex) {
                error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                NeoLoadK6Agent.log("Playwright check failed: " + ex);
            }
            final PlaywrightRunner.Result res = r;
            final String err = error;
            SwingUtilities.invokeLater(() -> {
                running = false;
                result = res;
                setButtons();
                if (res == null) {
                    verdict.setForeground(KO);
                    verdict.setText("✖ " + err);
                    tabs.setSelectedIndex(tabs.getTabCount() - 1);
                    return;
                }
                show(res);
            });
        }, "Playwright-Check").start();
    }

    private void show(PlaywrightRunner.Result r) {
        int failed = countFailed(r.getSteps());
        int total = countAll(r.getSteps());
        verdict.setForeground(r.getPassed() ? OK : KO);
        verdict.setText((r.getPassed() ? "✔ " : "✖ ") + (total - failed) + " / " + total + " étapes réussies · "
                + String.format(Locale.FRANCE, "%.1f s", r.getDurationMs() / 1000.0)
                + (r.getTodos().isEmpty() ? "" : " · " + r.getTodos().size() + " action(s) à compléter"));
        int n = r.getCoverage().size();
        int c = r.getCovered();
        coverageLabel.setForeground(n == 0 || c == n ? OK : c * 100 / Math.max(1, n) >= 80 ? WARN : KO);
        long statusOk = r.getCoverage().stream().filter(x -> x.getStatusOk() && !x.getSkipped()).count();
        long skipped = r.getCoverage().stream().filter(PlaywrightRunner.Coverage::getSkipped).count();
        coverageLabel.setText("Couverture : " + c + " / " + n + " requêtes NeoLoad retrouvées, dont " + statusOk + " avec le statut enregistré"
                + (skipped == 0 ? "" : " et " + skipped + " ressource(s) statique(s) ignorée(s)") + " · " + r.getNetwork().size() + " requêtes faites");
        root.removeAllChildren();
        for (PlaywrightRunner.PwStep s : r.getSteps()) root.add(node(s));
        DefaultTreeModel m = (DefaultTreeModel) tree.getModel();
        m.reload();
        for (int i = 0; i < tree.getRowCount(); i++) tree.expandRow(i);
        netModel.set(r.getNetwork());
        coverageModel.set(r.getCoverage());
        DefaultMutableTreeNode firstFailed = firstFailed(root);
        TreePath sel = new TreePath((firstFailed != null ? firstFailed : (root.getChildCount() > 0 ? (DefaultMutableTreeNode) root.getChildAt(0) : root)).getPath());
        tree.setSelectionPath(sel);
        tree.scrollPathToVisible(sel);
        if (r.getError() != null && r.getSteps().isEmpty()) tabs.setSelectedIndex(tabs.getTabCount() - 1);
    }

    private static DefaultMutableTreeNode node(PlaywrightRunner.PwStep s) {
        DefaultMutableTreeNode n = new DefaultMutableTreeNode(s);
        for (PlaywrightRunner.PwStep c : s.getChildren()) n.add(node(c));
        return n;
    }

    private static DefaultMutableTreeNode firstFailed(DefaultMutableTreeNode n) {
        for (int i = 0; i < n.getChildCount(); i++) {
            DefaultMutableTreeNode c = (DefaultMutableTreeNode) n.getChildAt(i);
            Object uo = c.getUserObject();
            if (uo instanceof PlaywrightRunner.PwStep && ((PlaywrightRunner.PwStep) uo).getFailed()) {
                DefaultMutableTreeNode deeper = firstFailed(c);
                return deeper != null ? deeper : c;
            }
        }
        return null;
    }

    private static int countAll(List<PlaywrightRunner.PwStep> steps) {
        int n = 0;
        for (PlaywrightRunner.PwStep s : steps) n += s.getChildren().isEmpty() ? 1 : countAll(s.getChildren());
        return n;
    }

    private static int countFailed(List<PlaywrightRunner.PwStep> steps) {
        int n = 0;
        for (PlaywrightRunner.PwStep s : steps) n += s.getChildren().isEmpty() ? (s.getFailed() ? 1 : 0) : countFailed(s.getChildren());
        return n;
    }

    private PlaywrightRunner.PwStep selectedStep() {
        TreePath p = tree.getSelectionPath();
        if (p == null) return null;
        Object uo = ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
        return uo instanceof PlaywrightRunner.PwStep ? (PlaywrightRunner.PwStep) uo : null;
    }

    private void showStep() {
        PlaywrightRunner.PwStep s = selectedStep();
        if (s == null || result == null) return;
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px'>");
        h.append("<b style='font-size:13px'>").append(esc(s.getTitle())).append("</b> &nbsp; ")
                .append(s.getFailed() ? "<span style='color:#c62828'>✖ en échec</span>" : "<span style='color:#2e9650'>✔ réussie</span>")
                .append(" · ").append(String.format(Locale.FRANCE, "%.1f s", s.getDurationMs() / 1000.0)).append("<br><br>");
        if (s.getError() != null) h.append("<pre style='color:#c62828;white-space:pre-wrap'>").append(esc(s.getError())).append("</pre>");
        // NeoLoad requests of this transaction
        int found = 0, total = 0;
        StringBuilder rows = new StringBuilder();
        for (PlaywrightRunner.Coverage c : result.getCoverage()) {
            if (!c.getContainers().contains(s.getTitle())) continue;
            total++;
            if (c.getOk()) found++;
            rows.append("<tr><td style='color:").append(!c.getOk() ? "#c62828'>✖" : c.getStatusOk() ? "#2e9650'>✔" : "#ba7517'>⚠").append("</td><td>").append(c.getMethod())
                    .append("</td><td>").append(esc(c.getPath())).append("</td><td>").append(c.getRecordedStatus() == null ? "" : c.getRecordedStatus())
                    .append("</td><td>").append(c.getFound() == null ? "non faite" : c.getSkipped() ? "ignorée" : String.valueOf(c.getFound().getStatus())).append("</td></tr>");
        }
        if (total > 0) {
            h.append("Requêtes NeoLoad de cette étape retrouvées : <b>").append(found).append(" / ").append(total).append("</b>")
                    .append("<table cellspacing=0 cellpadding=2><tr style='color:#777'><td></td><td>méthode</td><td>chemin</td><td>enregistré</td><td>rejeu</td></tr>")
                    .append(rows).append("</table><br>");
        }
        if (!result.getTodos().isEmpty() && s.getTitle().equals(result.getSteps().isEmpty() ? "" : result.getSteps().get(0).getTitle())) {
            h.append("<b>À compléter</b><ul>");
            for (String t : result.getTodos()) h.append("<li>").append(esc(t)).append("</li>");
            h.append("</ul>");
        }
        h.append("<span style='color:#777'>Double-clic : voir le code de l'étape dans l'onglet Playwright.</span>");
        details.setText(h.append("</body></html>").toString());
        details.setCaretPosition(0);
        Path img = s.getShot();
        if (img != null) {
            try {
                BufferedImage bi = javax.imageio.ImageIO.read(img.toFile());
                int w = Math.min(bi.getWidth(), Math.max(400, tabs.getWidth() - 40));
                shot.setIcon(new ImageIcon(bi.getScaledInstance(w, bi.getHeight() * w / bi.getWidth(), Image.SCALE_SMOOTH)));
                shot.setText(null);
            } catch (Exception e) {
                shot.setIcon(null);
                shot.setText("Capture illisible");
            }
        } else {
            shot.setIcon(null);
            shot.setText(result.getMode() == PlaywrightMode.API ? "Pas de capture en mode API" : "Pas de capture pour cette étape");
        }
        SourceNode n = nodeOf(s.getTitle());
        if (n != null) code.highlightLines(n.getStartLine(), n.getEndLine());
    }

    private SourceNode nodeOf(String title) {
        if (script == null) return null;
        return find(script.getNodes(), title);
    }

    private static SourceNode find(List<SourceNode> nodes, String name) {
        for (SourceNode n : nodes) {
            if (n.getName().equals(name)) return n;
            SourceNode c = find(n.getChildren(), name);
            if (c != null) return c;
        }
        return null;
    }

    private void showInTab() {
        PlaywrightRunner.PwStep s = selectedStep();
        if (s == null) return;
        SourceNode n = nodeOf(s.getTitle());
        if (n != null) host.showInTab(userPath, mode(), n.getStartLine(), n.getEndLine());
    }

    // ------------------------------------------------------------------ buttons

    private void setButtons() {
        runButton.setEnabled(!running);
        optionsButton.setEnabled(!running);
        modeCombo.setEnabled(!running);
        traceButton.setEnabled(!running && result != null && result.getTrace() != null);
        reportButton.setEnabled(!running && result != null && result.getHtmlReport() != null);
        folderButton.setEnabled(!running && result != null);
    }

    private void openTrace() {
        if (result == null || result.getTrace() == null) return;
        String npm = PlaywrightRunner.findNpm(PREFS.get("pw.npm", ""));
        Path rt = PlaywrightRunner.defaultRuntimeDir();
        // without npm: the Node of a runtime prepared from NeoLoad runs the Playwright CLI directly
        String node = npm == null ? PlaywrightRunner.findNode(rt) : null;
        if (npm == null && node == null) return;
        Path trace = result.getTrace();
        new Thread(() -> {
            try {
                ProcessBuilder pb = npm != null
                        ? new ProcessBuilder(PlaywrightRunner.Companion.npxOf(npm), "playwright", "show-trace", trace.toString())
                        : new ProcessBuilder(node, rt.resolve(PlaywrightRunner.PLAYWRIGHT_CLI).toString(), "show-trace", trace.toString());
                pb.directory(rt.toFile()).redirectErrorStream(true);
                String dir = new java.io.File(npm != null ? npm : node).getParent();
                pb.environment().put("PATH", dir + java.io.File.pathSeparator + pb.environment().getOrDefault("PATH", ""));
                Path browsers = PlaywrightRunner.installedBrowsers(rt);
                if (browsers != null) pb.environment().putIfAbsent("PLAYWRIGHT_BROWSERS_PATH", browsers.toString());
                pb.start();
            } catch (Exception ex) {
                NeoLoadK6Agent.log("show-trace failed: " + ex);
            }
        }, "Playwright-Trace").start();
    }

    private void openReport() {
        if (result == null || result.getHtmlReport() == null) return;
        try {
            Desktop.getDesktop().browse(result.getHtmlReport().toUri());
        } catch (Exception ex) {
            NeoLoadK6Agent.log("open report failed: " + ex);
        }
    }

    private void openFolder() {
        if (result == null) return;
        try {
            Desktop.getDesktop().open(result.getWorkDir().toFile());
        } catch (Exception ex) {
            NeoLoadK6Agent.log("open folder failed: " + ex);
        }
    }

    private void options() {
        JCheckBox headed = new JCheckBox("Afficher le navigateur (headed)", PREFS.getBoolean("pw.headed", false));
        JCheckBox think = new JCheckBox("Jouer les think times", PREFS.getBoolean("pw.think", false));
        JSpinner iterations = new JSpinner(new SpinnerNumberModel(Math.max(1, PREFS.getInt("pw.iterations", 1)), 1, 20, 1));
        JSpinner wait = new JSpinner(new SpinnerNumberModel(Math.max(1, PREFS.getInt("pw.wait", (int) PlaywrightRunner.DEFAULT_WAIT_SECONDS)), 1, 86_400, 30));
        wait.setToolTipText("Mode navigateur : attente maximale d'une requête attendue, d'un élément à cliquer / remplir ou d'une navigation (NL_WAIT_MS)");
        JSpinner timeout = new JSpinner(new SpinnerNumberModel(Math.max(60, PREFS.getInt("pw.timeout2", (int) PlaywrightRunner.DEFAULT_TIMEOUT_SECONDS)), 60, 86_400, 600));
        JTextField env = new JTextField(PREFS.get("pw.env", ""), 40);
        env.setToolTipText("VAR=valeur séparées par des espaces : BASE_URL_*, NL_PASSWORD (champs mot de passe), NL_<VARIABLE>, NL_ROW…");
        JTextField npm = new JTextField(PREFS.get("pw.npm", ""), 40);
        npm.setToolTipText("Chemin de npm (vide = recherche automatique)");
        JPanel p = new JPanel(new GridLayout(0, 1, 4, 4));
        p.add(headed);
        p.add(think);
        p.add(labeled("Tours des Actions", iterations));
        p.add(labeled("Attente max d'une requête / d'un élément (s)", wait));
        p.add(labeled("Durée max du test (s)", timeout));
        p.add(new JLabel("Variables d'environnement (NL_PASSWORD=… BASE_URL_…=…) :"));
        p.add(env);
        p.add(new JLabel("npm :"));
        p.add(npm);
        String found = PlaywrightRunner.findNpm(null);
        String node = found == null ? PlaywrightRunner.findNode(PlaywrightRunner.defaultRuntimeDir()) : null;
        Path browsers = PlaywrightRunner.installedBrowsers(PlaywrightRunner.defaultRuntimeDir());
        p.add(new JLabel("<html><span style='color:#777'>npm détecté : "
                + (found != null ? found : node != null ? "aucun, Node sans npm : " + node : "aucun (installez Node.js)")
                + "<br>Runtime : " + PlaywrightRunner.defaultRuntimeDir()
                + (browsers != null ? "<br>Navigateurs : " + browsers : "") + "</span></html>"));
        if (JOptionPane.showConfirmDialog(this, p, "Options du Check User Path Playwright", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;
        PREFS.putBoolean("pw.headed", headed.isSelected());
        PREFS.putBoolean("pw.think", think.isSelected());
        PREFS.putInt("pw.iterations", (Integer) iterations.getValue());
        PREFS.putInt("pw.wait", (Integer) wait.getValue());
        PREFS.putInt("pw.timeout2", (Integer) timeout.getValue());
        PREFS.put("pw.env", env.getText().trim());
        PREFS.put("pw.npm", npm.getText().trim());
    }

    private static JComponent labeled(String label, JComponent c) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        p.add(new JLabel(label));
        p.add(c);
        return p;
    }

    private static Map<String, String> envMap(String text) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String part : text.trim().split("\\s+")) {
            int eq = part.indexOf('=');
            if (eq > 0) m.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return m;
    }

    // ------------------------------------------------------------------ debug channel

    void selectTab(String title) {
        for (int i = 0; i < tabs.getTabCount(); i++) if (tabs.getTitleAt(i).equalsIgnoreCase(title)) tabs.setSelectedIndex(i);
    }

    void selectStep(int row) {
        if (row >= 0 && row < tree.getRowCount()) tree.setSelectionRow(row);
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ------------------------------------------------------------------ renderers / models

    private static final class StepRenderer extends DefaultTreeCellRenderer {
        @Override public Component getTreeCellRendererComponent(JTree t, Object v, boolean sel, boolean exp, boolean leaf, int row, boolean focus) {
            super.getTreeCellRendererComponent(t, v, sel, exp, leaf, row, focus);
            Object uo = ((DefaultMutableTreeNode) v).getUserObject();
            if (uo instanceof PlaywrightRunner.PwStep) {
                PlaywrightRunner.PwStep s = (PlaywrightRunner.PwStep) uo;
                setText((s.getFailed() ? "✖ " : "✔ ") + s.getTitle() + "  " + String.format(Locale.FRANCE, "%.1f s", s.getDurationMs() / 1000.0));
                if (!sel) setForeground(s.getFailed() ? KO : OK);
                setIcon(null);
            }
            return this;
        }
    }

    private static final class NetModel extends AbstractTableModel {
        private List<PlaywrightRunner.NetEntry> rows = new ArrayList<>();
        private final String[] cols = {"Étape", "Méthode", "URL", "Statut", "ms", "Type"};

        void set(List<PlaywrightRunner.NetEntry> r) { rows = new ArrayList<>(r); fireTableDataChanged(); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) {
            PlaywrightRunner.NetEntry e = rows.get(r);
            switch (c) {
                case 0: return e.getStep();
                case 1: return e.getMethod();
                case 2: return e.getUrl();
                case 3: return e.getStatus();
                case 4: return e.getMs();
                default: return e.getKind();
            }
        }
        @Override public Class<?> getColumnClass(int c) { return c == 3 || c == 4 ? Number.class : String.class; }
    }

    private static final class CoverageModel extends AbstractTableModel {
        private List<PlaywrightRunner.Coverage> rows = new ArrayList<>();
        private final String[] cols = {"#", "Transaction", "Méthode", "Chemin", "Enregistré", "Rejeu", ""};

        void set(List<PlaywrightRunner.Coverage> r) { rows = new ArrayList<>(r); fireTableDataChanged(); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Object getValueAt(int r, int c) {
            PlaywrightRunner.Coverage e = rows.get(r);
            switch (c) {
                case 0: return e.getIndex() + 1;
                case 1: return e.getContainers().size() > 1 ? e.getContainers().get(1) : e.getContainers().isEmpty() ? "" : e.getContainers().get(0);
                case 2: return e.getMethod();
                case 3: return e.getPath();
                case 4: return e.getRecordedStatus() == null ? "" : String.valueOf(e.getRecordedStatus());
                case 5: return e.getFound() == null ? "non faite" : e.getSkipped() ? "ignorée" : String.valueOf(e.getFound().getStatus());
                default: return !e.getOk() ? "✖" : e.getSkipped() ? "–" : e.getStatusOk() ? "✔" : "⚠";
            }
        }
        @Override public Class<?> getColumnClass(int c) { return c == 0 ? Integer.class : String.class; }
    }
}

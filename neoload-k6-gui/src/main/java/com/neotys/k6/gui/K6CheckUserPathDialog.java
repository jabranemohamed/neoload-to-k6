package com.neotys.k6.gui;

import com.neotys.k6.converter.LiveConverter;
import com.neotys.k6.converter.VariableCheck;
import com.neotys.k6.generator.SourceNode;
import com.neotys.k6.model.Request;
import com.neotys.k6.model.UserPath;
import com.neotys.k6.validate.K6Validator;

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
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.List;

/**
 * "Check User Path K6": the k6 counterpart of NeoLoad's Check User Path. The User Path's k6 script
 * is played (1 VU, N iterations of the Actions); the tree of the User Path (as in the K6 tab) gets a
 * status per request, the table lists the requests in execution order, and the tabs show, for the
 * selected request, the request sent, the response (body, HTML rendering, recorded response), the
 * extracted variables, its k6 code and the k6 log.
 */
class K6CheckUserPathDialog extends JDialog {

    /** What the dialog needs from the K6 panel. */
    interface Host {
        LiveConverter.LoadedProject project();

        /** The User Path converted for display (tree + code); called off the EDT. */
        LiveConverter.LiveScript script(String userPath);

        /** Selects lines [start, end] of [userPath]'s code in the K6 tab. */
        void showInK6Tab(String userPath, int start, int end);
    }

    private enum Status { NONE, OK, KO, SKIPPED, NOT_PLAYED }

    /** Tree element: a source-map node, in one iteration (0-based, -1 = End). */
    private static final class TNode {
        final String label;
        final SourceNode src;
        final int iteration;
        final int reqId;

        TNode(String label, SourceNode src, int iteration, int reqId) {
            this.label = label;
            this.src = src;
            this.iteration = iteration;
            this.reqId = reqId;
        }

        @Override public String toString() { return label; }
    }

    private static final Color OK = new Color(46, 150, 80);
    private static final Color KO = new Color(198, 40, 40);
    private static final Color MUTED = new Color(120, 120, 120);
    private static final Font MONO = new Font(Font.MONOSPACED, Font.PLAIN, 12);

    private final Host host;
    private final K6CheckOptionsDialog.Options options = K6CheckOptionsDialog.Options.load();

    private final JComboBox<String> pathCombo;
    private final JButton runButton = new JButton("Lancer");
    private final JButton optionsButton = new JButton("Options…");
    private final JLabel verdict = new JLabel(" ");
    private final JLabel phaseLabel = new JLabel(" ");

    private final DefaultMutableTreeNode root = new DefaultMutableTreeNode(new TNode("", null, 0, -1));
    private final DefaultTreeModel treeModel = new DefaultTreeModel(root);
    private final JTree tree = new JTree(treeModel);
    private final JScrollPane treeScroll = new JScrollPane(tree);
    private final TracesModel tracesModel = new TracesModel();
    private final JTable table = new JTable(tracesModel);

    private final JTabbedPane tabs = new JTabbedPane();
    private final JEditorPane details = html();
    private final JTextArea requestArea = mono();
    private final JTextArea responseHead = mono();
    private final JTextArea responseBody = mono();
    private final JEditorPane responseHtml = html();
    private final JTextArea recordedArea = mono();
    private final JTabbedPane responseTabs = new JTabbedPane(JTabbedPane.BOTTOM);
    private final VarsModel varsModel = new VarsModel();
    private final JTable varsTable;
    private final JsCodeView codeView = new JsCodeView();
    private final JTextArea logArea = mono();

    // state of the displayed User Path
    private volatile boolean running;
    private boolean syncing;
    private String userPath;
    private LiveConverter.LiveScript live;
    private List<Request> requests = Collections.emptyList();
    private final Map<SourceNode, Integer> reqIdOf = new IdentityHashMap<>();
    private final List<SourceNode> reqNodes = new ArrayList<>();
    /** SAP GUI actions of the path ("sap" source-map nodes), trace ids SAP_TRACE_BASE + index. */
    private final List<SourceNode> sapNodes = new ArrayList<>();
    private final Map<Integer, String> containerOf = new HashMap<>();
    private final Map<String, VariableCheck.Row> checkRows = new HashMap<>();
    private K6Validator.Result result;
    private final Map<String, K6Validator.Trace> traceByKey = new HashMap<>();
    private final Map<DefaultMutableTreeNode, Status> statusOf = new IdentityHashMap<>();
    private int shownIterations = 1;

    K6CheckUserPathDialog(Window owner, Host host, List<String> userPaths, String selected) {
        super(owner, "Check User Path K6", ModalityType.MODELESS);
        this.host = host;
        pathCombo = new JComboBox<>(userPaths.toArray(new String[0]));
        if (selected != null) pathCombo.setSelectedItem(selected);

        varsTable = new JTable(varsModel) {
            @Override public String getToolTipText(MouseEvent e) {
                int r = rowAtPoint(e.getPoint()), c = columnAtPoint(e.getPoint());
                return r < 0 ? null : varsModel.tooltip(convertRowIndexToModel(r), convertColumnIndexToModel(c));
            }
        };

        JPanel content = new JPanel(new BorderLayout(0, 6));
        content.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
        content.add(header(), BorderLayout.NORTH);
        content.add(body(), BorderLayout.CENTER);
        content.add(footer(), BorderLayout.SOUTH);
        setContentPane(content);
        setSize(1280, 820);
        setLocationRelativeTo(owner);
        getRootPane().registerKeyboardAction(e -> dispose(), KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);

        pathCombo.addActionListener(e -> { if (!running) loadUserPath((String) pathCombo.getSelectedItem()); });
        loadUserPath((String) pathCombo.getSelectedItem());
    }

    // =====================================================================
    // Layout
    // =====================================================================

    private JComponent header() {
        JPanel p = new JPanel(new BorderLayout(0, 6));
        JLabel title = new JLabel("<html><b style='font-size:13px'>Check User Path K6</b><br><font color='#6e6e6e'>"
                + "Le script k6 du parcours est joué avec 1 VU, comme le « Check User Path » de NeoLoad : statut de chaque requête "
                + "comparé à l'enregistrement, requête envoyée, réponse et variables extraites.</font></html>",
                NeoLoadGuiInjector.loadK6Icon(OK), SwingConstants.LEFT);
        p.add(title, BorderLayout.NORTH);

        JPanel bar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        bar.add(new JLabel("Parcours :"));
        pathCombo.setPrototypeDisplayValue("Un nom de parcours utilisateur assez long");
        bar.add(pathCombo);
        runButton.setFont(runButton.getFont().deriveFont(Font.BOLD));
        runButton.setIcon(playIcon());
        runButton.setToolTipText("Jouer le script k6 du parcours (options : itérations, think times, ressources statiques…)");
        runButton.addActionListener(e -> runCheck());
        bar.add(runButton);
        optionsButton.setToolTipText("Binaire k6, variables --env, nombre d'itérations, think times, ressources statiques ignorées…");
        optionsButton.addActionListener(e -> openOptions());
        bar.add(optionsButton);

        JPanel row = new JPanel(new BorderLayout(10, 0));
        row.add(bar, BorderLayout.WEST);
        JPanel right = new JPanel(new BorderLayout(10, 0));
        verdict.setFont(verdict.getFont().deriveFont(Font.BOLD, 13f));
        phaseLabel.setForeground(MUTED);
        right.add(verdict, BorderLayout.CENTER);
        right.add(phaseLabel, BorderLayout.EAST);
        row.add(right, BorderLayout.CENTER);
        p.add(row, BorderLayout.CENTER);
        return p;
    }

    private JComponent body() {
        // left: the User Path tree with a status per request
        tree.setRootVisible(true);
        tree.setShowsRootHandles(true);
        tree.setCellRenderer(new TreeRenderer());
        tree.setRowHeight(0);
        ToolTipManager.sharedInstance().registerComponent(tree);
        tree.addTreeSelectionListener(e -> { if (!syncing) onTreeSelection(); });
        treeScroll.setMinimumSize(new Dimension(220, 100));

        // right top: requests in execution order
        table.setRowHeight(22);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setAutoCreateRowSorter(false);
        table.setFillsViewportHeight(true);
        int[] widths = {26, 90, 420, 60, 80, 80, 70};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.getColumnModel().getColumn(0).setMaxWidth(30);
        table.setDefaultRenderer(Object.class, new TraceRenderer());
        table.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting() && !syncing) onTableSelection(); });
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) showSelectionInK6Tab(); }
        });
        JScrollPane tableScroll = new JScrollPane(table);

        // right bottom: details of the selected element
        tabs.addTab("Détails", new JScrollPane(details));
        tabs.addTab("Requête", new JScrollPane(requestArea));
        responseHead.setRows(7);
        responseTabs.addTab("Corps", new JScrollPane(responseBody));
        responseTabs.addTab("Rendu HTML", new JScrollPane(responseHtml));
        responseTabs.addTab("Enregistré (NeoLoad)", new JScrollPane(recordedArea));
        JSplitPane resp = new JSplitPane(JSplitPane.VERTICAL_SPLIT, new JScrollPane(responseHead), responseTabs);
        resp.setResizeWeight(0.25);
        resp.setBorder(null);
        tabs.addTab("Réponse", resp);
        varsTable.setRowHeight(22);
        varsTable.getColumnModel().getColumn(3).setMaxWidth(60);
        varsTable.setDefaultRenderer(Object.class, new VarRenderer());
        ToolTipManager.sharedInstance().registerComponent(varsTable);
        tabs.addTab("Variables", new JScrollPane(varsTable));
        tabs.addTab("Code k6", codeView);
        logArea.setLineWrap(false);
        tabs.addTab("Journal k6", new JScrollPane(logArea));

        JSplitPane right = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tableScroll, tabs);
        right.setResizeWeight(0.4);
        right.setBorder(null);
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, treeScroll, right);
        split.setDividerLocation(330);
        split.setBorder(null);
        return split;
    }

    private JComponent footer() {
        JButton showInTab = new JButton("Voir dans l'onglet K6");
        showInTab.setToolTipText("Sélectionner l'élément et surligner son code dans l'onglet K6");
        showInTab.addActionListener(e -> showSelectionInK6Tab());
        JButton close = new JButton("Fermer");
        close.addActionListener(e -> dispose());
        JPanel p = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        p.add(showInTab);
        p.add(close);
        return p;
    }

    private static JEditorPane html() {
        JEditorPane p = new JEditorPane("text/html", "");
        p.setEditable(false);
        p.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
        return p;
    }

    private static JTextArea mono() {
        JTextArea a = new JTextArea();
        a.setEditable(false);
        a.setFont(MONO);
        a.setLineWrap(true);
        a.setWrapStyleWord(false);
        return a;
    }

    // =====================================================================
    // User Path loading (tree, code, request model)
    // =====================================================================

    private void loadUserPath(String name) {
        if (name == null) return;
        userPath = name;
        setTitle("Check User Path K6 — " + name);
        result = null;
        traceByKey.clear();
        tracesModel.set(Collections.emptyList());
        verdict.setText(" ");
        phaseLabel.setText("Conversion du parcours…");
        new Thread(() -> {
            try {
                LiveConverter.LiveScript script = host.script(name);
                LiveConverter.LoadedProject lp = host.project();
                UserPath up = lp.getProject().getUserPaths().stream().filter(u -> u.getName().equals(name)).findFirst().orElse(null);
                List<Request> reqs = up == null ? Collections.emptyList() : K6Validator.requestsOf(up);
                List<VariableCheck.Row> rows = script == null ? Collections.emptyList() : VariableCheck.INSTANCE.check(lp, script);
                SwingUtilities.invokeLater(() -> {
                    if (!name.equals(userPath)) return;
                    live = script;
                    requests = reqs;
                    checkRows.clear();
                    for (VariableCheck.Row r : rows) checkRows.putIfAbsent(r.getNeoloadName(), r);
                    if (script != null) codeView.setDocument(JsCodeView.buildDocument(script.getContent()));
                    shownIterations = options.iterations;
                    rebuildTree();
                    phaseLabel.setText(" ");
                    verdict.setForeground(MUTED);
                    int sap = script == null ? 0 : countSap(script.getNodes());
                    verdict.setText((sap > 0 ? (reqs.isEmpty() ? "" : reqs.size() + " requête(s) et ") + sap + " action(s) SAP GUI" : reqs.size() + " requête(s)")
                            + " : cliquez « Lancer » pour vérifier le script k6");
                    showSelection();
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Check User Path K6: cannot load " + name + ": " + ex);
                SwingUtilities.invokeLater(() -> { phaseLabel.setText(" "); verdict.setForeground(KO); verdict.setText("✖ Conversion impossible : " + ex.getMessage()); });
            }
        }, "K6-Check-Load").start();
    }

    private void rebuildTree() {
        root.removeAllChildren();
        reqIdOf.clear();
        reqNodes.clear();
        sapNodes.clear();
        containerOf.clear();
        statusOf.clear();
        root.setUserObject(new TNode(userPath, null, 0, -1));
        if (live != null) {
            // request ids = preorder index of the "request" nodes (same order as the traces)
            for (SourceNode top : live.getNodes()) indexRequests(top, top.getKind());
            for (SourceNode top : live.getNodes()) {
                switch (top.getKind()) {
                    case "init": root.add(build(top, 0, "Init")); break;
                    case "end": root.add(build(top, -1, "End")); break;
                    case "actions":
                        if (shownIterations <= 1) root.add(build(top, 0, "Actions"));
                        else for (int i = 0; i < shownIterations; i++) root.add(build(top, i, "Actions · itération " + (i + 1)));
                        break;
                    default: break;
                }
            }
        }
        computeStatuses(root);
        treeModel.reload();
        for (int i = 0; i < tree.getRowCount() && i < 400; i++) tree.expandRow(i);
    }

    private void indexRequests(SourceNode n, String container) {
        if ("request".equals(n.getKind())) {
            reqIdOf.put(n, reqNodes.size());
            containerOf.put(reqNodes.size(), container);
            reqNodes.add(n);
        } else if ("sap".equals(n.getKind())) {
            // SAP GUI actions: traced by nlSapTrace with ids SAP_TRACE_BASE + rank
            int id = K6Validator.SAP_TRACE_BASE + sapNodes.size();
            reqIdOf.put(n, id);
            containerOf.put(id, container);
            sapNodes.add(n);
        }
        for (SourceNode c : n.getChildren()) indexRequests(c, container);
    }

    private DefaultMutableTreeNode build(SourceNode n, int iteration, String label) {
        Integer id = reqIdOf.get(n);
        String text = label != null ? label : n.getName();
        DefaultMutableTreeNode t = new DefaultMutableTreeNode(new TNode(text, n, iteration, id == null ? -1 : id));
        for (SourceNode c : n.getChildren()) t.add(build(c, iteration, null));
        return t;
    }

    private static String key(int id, int iteration) { return id + ":" + iteration; }

    private static int countSap(List<SourceNode> nodes) {
        int n = 0;
        for (SourceNode s : nodes) n += ("sap".equals(s.getKind()) ? 1 : 0) + countSap(s.getChildren());
        return n;
    }

    private K6Validator.Trace traceOf(TNode n) {
        return n == null || n.reqId < 0 ? null : traceByKey.get(key(n.reqId, n.iteration));
    }

    private Status computeStatuses(DefaultMutableTreeNode t) {
        TNode n = (TNode) t.getUserObject();
        Status s;
        if (n.reqId >= 0) {
            K6Validator.Trace tr = traceOf(n);
            if (result == null) s = Status.NONE;
            else if (tr == null) s = Status.NOT_PLAYED;
            else if (tr.getSkipped()) s = Status.SKIPPED;
            else s = tr.ok(options.compareRecorded) ? Status.OK : Status.KO;
        } else {
            boolean ko = false, ok = false;
            for (int i = 0; i < t.getChildCount(); i++) {
                Status c = computeStatuses((DefaultMutableTreeNode) t.getChildAt(i));
                if (c == Status.KO) ko = true;
                if (c == Status.OK) ok = true;
            }
            s = ko ? Status.KO : ok ? Status.OK : Status.NONE;
        }
        statusOf.put(t, s);
        return s;
    }

    // =====================================================================
    // Run
    // =====================================================================

    void runCheck() {
        if (running || userPath == null) return;
        String k6 = options.k6Binary.isEmpty() ? K6Validator.Companion.findK6(null) : options.k6Binary;
        if (k6 == null) {
            verdict.setForeground(KO);
            verdict.setText("✖ Binaire k6 introuvable : installez k6 (" + K6LivePanel.K6_INSTALL + ") ou indiquez son chemin dans les options.");
            return;
        }
        running = true;
        runButton.setEnabled(false);
        optionsButton.setEnabled(false);
        pathCombo.setEnabled(false);
        logArea.setText("");
        verdict.setForeground(new Color(60, 60, 60));
        verdict.setText("Vérification de « " + userPath + " » en cours…");
        final String name = userPath;
        final K6CheckOptionsDialog.Options o = options;
        new Thread(() -> {
            K6Validator.Result r;
            try {
                Path dir = host.project().getProjectDir();
                Path work = Paths.get(System.getProperty("java.io.tmpdir"), "neoload-k6-check", name.replaceAll("[^A-Za-z0-9._-]+", "_"));
                Files.createDirectories(work);
                r = new K6Validator().validate(dir, name, k6, o.envMap(), o.timeoutSeconds, work, !o.playThinkTimes,
                        o.iterations, o.ignoredExtensions(), o.bodyLimitChars(),
                        phase -> { SwingUtilities.invokeLater(() -> phaseLabel.setText(phaseText(phase))); return kotlin.Unit.INSTANCE; },
                        line -> { SwingUtilities.invokeLater(() -> logArea.append(line + "\n")); return kotlin.Unit.INSTANCE; },
                        o.proxyBlocking(this));
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Check User Path K6 failed: " + ex);
                SwingUtilities.invokeLater(() -> {
                    running = false;
                    runButton.setEnabled(true);
                    optionsButton.setEnabled(true);
                    pathCombo.setEnabled(true);
                    phaseLabel.setText(" ");
                    verdict.setForeground(KO);
                    verdict.setText("✖ Erreur : " + ex.getMessage());
                });
                return;
            }
            final K6Validator.Result res = r;
            SwingUtilities.invokeLater(() -> showResult(name, res, o.iterations));
        }, "K6-Check-Run").start();
    }

    private static String phaseText(K6Validator.Phase p) {
        switch (p) {
            case EXPORT: return "Export du parcours…";
            case INSPECT: return "Chargement par k6 inspect…";
            case RUN: return "Exécution…";
            default: return "Terminé";
        }
    }

    private void showResult(String name, K6Validator.Result r, int iterations) {
        running = false;
        runButton.setEnabled(true);
        optionsButton.setEnabled(true);
        pathCombo.setEnabled(true);
        if (!name.equals(userPath)) return;
        result = r;
        traceByKey.clear();
        for (K6Validator.Trace t : r.getTraces()) {
            // Init requests are traced in the first iteration, End requests with -1
            traceByKey.put(key(t.getId(), t.getIteration()), t);
        }
        shownIterations = iterations;
        rebuildTree();
        tracesModel.set(r.getTraces());

        long played = r.getTraces().stream().filter(t -> !t.getSkipped()).count();
        long skipped = r.getTraces().size() - played;
        long failed = r.getTraces().stream().filter(t -> !t.ok(options.compareRecorded)).count();
        int failedChecks = r.getFailedChecks();
        String seconds = String.format(Locale.ROOT, "%.1f s", r.getDurationMs() / 1000.0);
        // SAP GUI actions are traced too: "action(s) SAP", or "élément(s)" when the path mixes HTTP and SAP
        long sapTraces = r.getTraces().stream().filter(t -> isSap(t.getId())).count();
        String unit = sapTraces == 0 ? "requête(s)" : sapTraces == r.getTraces().size() ? "action(s) SAP" : "élément(s)";
        if (r.getLog().contains("sapgui[simulate]")) seconds += ", SAP GUI simulé : aucune action envoyée à SAP";
        if (!r.getLoads()) {
            verdict.setForeground(KO);
            verdict.setText("<html>✖ k6 ne peut pas charger le script : " + esc(String.valueOf(r.getError()))
                    + (r.getMissingExtension() != null ? "<br>" + esc(r.getMissingExtension()) : "") + "</html>");
            tabs.setSelectedIndex(tabs.indexOfTab("Journal k6"));
        } else if (r.getTimedOut()) {
            verdict.setForeground(KO);
            verdict.setText("✖ Interrompu après le délai maximal : " + played + " " + unit + " jouée(s)");
        } else if (failed == 0 && failedChecks == 0 && r.getExitCode() == 0) {
            verdict.setForeground(OK);
            verdict.setText("✔ Le parcours « " + name + " » est valide : " + played + " " + unit + " conforme(s)"
                    + (skipped > 0 ? ", " + skipped + " ignorée(s)" : "") + " (" + seconds + ")");
        } else {
            verdict.setForeground(KO);
            verdict.setText("✖ " + failed + " " + unit + " à revoir sur " + played
                    + (failedChecks > 0 ? ", " + failedChecks + " check(s) en échec" : "")
                    + (skipped > 0 ? " · " + skipped + " ignorée(s)" : "") + " (" + seconds + ")");
        }
        phaseLabel.setText(" ");
        // select the first problem (or the first request)
        int row = 0;
        for (int i = 0; i < tracesModel.rows.size(); i++) if (!tracesModel.rows.get(i).ok(options.compareRecorded)) { row = i; break; }
        if (!tracesModel.rows.isEmpty()) selectRow(row);
    }

    private void openOptions() {
        K6CheckOptionsDialog d = new K6CheckOptionsDialog(this, options, userPath, requests);
        if (d.showDialog() && result == null) {
            shownIterations = options.iterations;
            rebuildTree();
        }
    }

    // =====================================================================
    // Selection (tree <-> table) and details
    // =====================================================================

    void selectRow(int row) {
        if (row < 0 || row >= table.getRowCount()) return;
        table.setRowSelectionInterval(row, row);
        table.scrollRectToVisible(table.getCellRect(row, 0, true));
    }

    void selectTab(String title) {
        int i = tabs.indexOfTab(title);
        if (i >= 0) tabs.setSelectedIndex(i);
        else for (int j = 0; j < responseTabs.getTabCount(); j++) {
            if (responseTabs.getTitleAt(j).equalsIgnoreCase(title)) { tabs.setSelectedIndex(tabs.indexOfTab("Réponse")); responseTabs.setSelectedIndex(j); }
        }
    }

    private void onTableSelection() {
        int row = table.getSelectedRow();
        if (row < 0) return;
        K6Validator.Trace t = tracesModel.rows.get(row);
        DefaultMutableTreeNode n = findTreeNode(root, t.getId(), t.getIteration());
        if (n != null) {
            syncing = true;
            try {
                TreePath p = new TreePath(n.getPath());
                tree.setSelectionPath(p);
                tree.scrollPathToVisible(p);
                // scrollPathToVisible also scrolls right to show the whole (wide) label: keep the tree left-aligned
                treeScroll.getHorizontalScrollBar().setValue(0);
            } finally { syncing = false; }
        }
        showSelection();
    }

    private void onTreeSelection() {
        TNode n = selectedNode();
        if (n != null && n.reqId >= 0) {
            K6Validator.Trace t = traceOf(n);
            int row = t == null ? -1 : tracesModel.rows.indexOf(t);
            syncing = true;
            try {
                if (row >= 0) { table.setRowSelectionInterval(row, row); table.scrollRectToVisible(table.getCellRect(row, 0, true)); }
                else table.clearSelection();
            } finally { syncing = false; }
        }
        showSelection();
    }

    private DefaultMutableTreeNode findTreeNode(DefaultMutableTreeNode t, int id, int iteration) {
        TNode n = (TNode) t.getUserObject();
        if (n.reqId == id && n.iteration == iteration) return t;
        for (int i = 0; i < t.getChildCount(); i++) {
            DefaultMutableTreeNode r = findTreeNode((DefaultMutableTreeNode) t.getChildAt(i), id, iteration);
            if (r != null) return r;
        }
        return null;
    }

    private TNode selectedNode() {
        TreePath p = tree.getSelectionPath();
        return p == null ? null : (TNode) ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
    }

    private void showSelectionInK6Tab() {
        TNode n = selectedNode();
        if (n != null && n.src != null) host.showInK6Tab(userPath, n.src.getStartLine(), n.src.getEndLine());
    }

    private void showSelection() {
        TNode n = selectedNode();
        if (n == null) {
            DefaultMutableTreeNode first = root;
            details.setText(summaryHtml(root));
            clearRequestTabs("Sélectionnez une requête dans l'arbre ou le tableau.");
            return;
        }
        if (n.src != null) codeView.highlightLines(n.src.getStartLine(), n.src.getEndLine());
        DefaultMutableTreeNode tn = (DefaultMutableTreeNode) tree.getSelectionPath().getLastPathComponent();
        if (n.reqId < 0) {
            details.setText(summaryHtml(tn));
            details.setCaretPosition(0);
            clearRequestTabs("Sélectionnez une requête pour voir la requête envoyée et la réponse.");
            varsModel.set(Collections.emptyList(), null);
            return;
        }
        Request req = n.reqId < requests.size() ? requests.get(n.reqId) : null;
        K6Validator.Trace t = traceOf(n);
        details.setText(requestHtml(n, req, t));
        details.setCaretPosition(0);
        showRequest(req, t);
        showResponse(req, t);
        varsModel.set(t != null ? t.getVars() : null, req);
    }

    private void clearRequestTabs(String message) {
        requestArea.setText(message);
        responseHead.setText(message);
        responseBody.setText("");
        responseHtml.setText("");
        recordedArea.setText("");
    }

    private void showRequest(Request req, K6Validator.Trace t) {
        if (t == null || t.getSkipped()) {
            requestArea.setText(t != null ? "Requête non jouée : ressource statique ignorée (options)."
                    : result == null ? "Lancez la vérification pour voir la requête envoyée."
                    : "Requête non jouée pendant cette vérification (branche non exécutée, itération non atteinte…).");
            if (req != null) requestArea.append("\n\nEnregistrée dans NeoLoad : " + req.getMethod() + " " + req.getUrl());
            requestArea.setCaretPosition(0);
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(t.getMethod()).append(' ').append(t.getUrl()).append("\n\n");
        t.getRequestHeaders().forEach((k, v) -> sb.append(k).append(": ").append(v).append('\n'));
        if (!t.getRequestBody().isEmpty()) sb.append('\n').append(pretty(t.getRequestBody()));
        requestArea.setText(sb.toString());
        requestArea.setCaretPosition(0);
    }

    private void showResponse(Request req, K6Validator.Trace t) {
        // recorded response (NeoLoad)
        StringBuilder rec = new StringBuilder();
        if (req != null && req.getRecordedResponseHeaders() != null) rec.append(req.getRecordedResponseHeaders().replace("\r", "")).append("\n\n");
        String recordedBody = recordedBody(req);
        if (recordedBody != null) rec.append(pretty(recordedBody));
        if (rec.length() == 0) rec.append("Aucune réponse enregistrée dans le projet NeoLoad pour cette requête.");
        recordedArea.setText(rec.toString());
        recordedArea.setCaretPosition(0);

        if (t == null || t.getSkipped()) {
            responseHead.setText(t != null ? "Requête non jouée (ressource statique ignorée)." : "Pas encore de réponse : lancez la vérification.");
            responseBody.setText("");
            responseHtml.setText("");
            return;
        }
        StringBuilder head = new StringBuilder();
        head.append(t.getProto().isEmpty() ? "HTTP" : t.getProto()).append(' ').append(t.getStatus())
                .append("   ").append(String.format(Locale.ROOT, "%.0f ms", t.getDurationMs()))
                .append("   ").append(t.getResponseSize()).append(" caractère(s)")
                .append(t.getRecordedStatus() != null ? "   (enregistré : " + t.getRecordedStatus() + ")" : "").append('\n');
        if (t.getError() != null) head.append("Erreur k6 : ").append(t.getError()).append(" (code ").append(t.getErrorCode()).append(")\n");
        t.getResponseHeaders().forEach((k, v) -> head.append(k).append(": ").append(v).append('\n'));
        responseHead.setText(head.toString());
        responseHead.setCaretPosition(0);
        String body = t.getResponseBody();
        responseBody.setText(body.isEmpty() ? (t.getResponseSize() > 0 ? "(corps non conservé : voir les options)" : "(corps vide)")
                : pretty(body) + (t.getBodyTruncated() ? "\n\n… (tronqué : " + t.getResponseSize() + " caractères au total)" : ""));
        responseBody.setCaretPosition(0);
        String type = headerValue(t.getResponseHeaders(), "Content-Type");
        if (type != null && type.toLowerCase(Locale.ROOT).contains("html") && !body.isEmpty()) {
            try {
                responseHtml.setText(safeHtml(body));
                responseHtml.setCaretPosition(0);
            } catch (Throwable ex) {
                responseHtml.setText("<html><i>Rendu impossible : " + esc(ex.getMessage()) + "</i></html>");
            }
        } else {
            responseHtml.setText("<html><font color='#6e6e6e'>La réponse n'est pas du HTML (" + esc(type == null ? "type inconnu" : type) + ").</font></html>");
        }
    }

    private String recordedBody(Request req) {
        if (req == null || req.getRecordedResponseFile() == null) return null;
        try {
            Path dir = host.project().getProjectDir();
            if (dir.toString().toLowerCase(Locale.ROOT).endsWith(".nlp")) dir = dir.getParent();
            Path f = dir.resolve(req.getRecordedResponseFile());
            if (!Files.isRegularFile(f)) return null;
            long size = Files.size(f);
            int limit = Math.max(options.bodyLimitChars(), 64 * 1024);
            byte[] bytes;
            try (java.io.InputStream in = Files.newInputStream(f)) { bytes = in.readNBytes(limit); }
            String s = new String(bytes, StandardCharsets.UTF_8);
            return size > limit ? s + "\n\n… (tronqué : " + size + " octets au total)" : s;
        } catch (Exception ex) {
            return null;
        }
    }

    private String summaryHtml(DefaultMutableTreeNode t) {
        TNode n = (TNode) t.getUserObject();
        int[] c = new int[5];
        countStatuses(t, c);
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px;margin:6px'>");
        h.append("<b style='font-size:12px'>").append(esc(n.label)).append("</b>");
        Status s = statusOf.getOrDefault(t, Status.NONE);
        if (s == Status.KO) h.append(" &nbsp;<font color='#c62828'><b>✖ à revoir</b></font>");
        if (s == Status.OK) h.append(" &nbsp;<font color='#2e9650'><b>✔ conforme</b></font>");
        h.append("<table cellpadding='3'>");
        row(h, "Requêtes", String.valueOf(c[0]));
        if (result != null) {
            row(h, "Conformes", String.valueOf(c[1]));
            row(h, "À revoir", c[2] == 0 ? "0" : "<font color='#c62828'><b>" + c[2] + "</b></font>");
            if (c[3] > 0) row(h, "Ignorées (statiques)", String.valueOf(c[3]));
            if (c[4] > 0) row(h, "Non jouées", String.valueOf(c[4]));
        }
        if (n.src != null) row(h, "Code k6", "lignes " + n.src.getStartLine() + "–" + n.src.getEndLine());
        if (t == root && result != null) {
            row(h, "Itérations", String.valueOf(shownIterations));
            row(h, "Durée", String.format(Locale.ROOT, "%.1f s", result.getDurationMs() / 1000.0));
            row(h, "Commande", "<code>" + esc(String.join(" ", result.getCommand())) + "</code>");
        }
        if (result == null) h.append("</table><p><font color='#6e6e6e'>Cliquez « Lancer » pour jouer le script k6 du parcours.</font></p>");
        else h.append("</table>");
        return h.append("</body></html>").toString();
    }

    private void countStatuses(DefaultMutableTreeNode t, int[] c) {
        TNode n = (TNode) t.getUserObject();
        if (n.reqId >= 0) {
            c[0]++;
            switch (statusOf.getOrDefault(t, Status.NONE)) {
                case OK: c[1]++; break;
                case KO: c[2]++; break;
                case SKIPPED: c[3]++; break;
                case NOT_PLAYED: c[4]++; break;
                default: break;
            }
        }
        for (int i = 0; i < t.getChildCount(); i++) countStatuses((DefaultMutableTreeNode) t.getChildAt(i), c);
    }

    private String requestHtml(TNode n, Request req, K6Validator.Trace t) {
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px;margin:6px'>");
        h.append("<b style='font-size:12px'>").append(esc(n.label)).append("</b><br>");
        if (t == null) {
            h.append(result == null ? "<font color='#6e6e6e'>Pas encore vérifiée.</font>"
                    : "<font color='#6e6e6e'>Non jouée pendant cette vérification.</font>");
        } else if (t.getSkipped()) {
            h.append("<font color='#6e6e6e'><b>– Ignorée</b> : ressource statique non jouée (options).</font>");
        } else if (t.ok(options.compareRecorded)) {
            h.append("<font color='#2e9650'><b>" + (isSap(t.getId()) ? "✔ Action SAP jouée sans erreur" : "✔ Conforme à l'enregistrement") + "</b></font>");
        } else {
            h.append("<font color='#c62828'><b>✖ À revoir</b></font><ul style='margin-top:2px;color:#c62828'>");
            if (t.getError() != null) h.append("<li>Erreur k6 : ").append(esc(t.getError())).append("</li>");
            if (!isSap(t.getId()) && (!t.getStatusOk() || (!options.compareRecorded && t.getStatus() >= 400))) h.append("<li>Statut ").append(t.getStatus())
                    .append(t.getRecordedStatus() != null ? " alors que NeoLoad a enregistré " + t.getRecordedStatus() : "").append("</li>");
            for (K6Validator.TraceVar v : t.getVars()) if (!v.getFound()) h.append("<li>Variable ").append(esc(v.getName()))
                    .append(" non trouvée (valeur : ").append(esc(String.valueOf(v.getValue()))).append(")</li>");
            h.append("</ul>");
        }
        h.append("<table cellpadding='3'>");
        if (req != null) row(h, "Requête NeoLoad", esc(req.getMethod() + " " + req.getUrl()));
        if (t != null && !t.getSkipped() && isSap(t.getId())) {
            row(h, "Action SAP jouée", esc(t.getUrl()));
            row(h, "Résultat", t.getError() == null ? "OK" : "<font color='#c62828'>" + esc(t.getError()) + "</font>");
            t.getResponseHeaders().forEach((k, v) -> row(h, k, esc(v)));
            if (!t.getResponseBody().isEmpty()) row(h, "Texte lu", esc(t.getResponseBody()));
            row(h, "Durée", String.format(Locale.ROOT, "%.0f ms", t.getDurationMs()));
            row(h, "Itération", t.getIteration() < 0 ? "End (teardown)" : "init".equals(containerOf.get(t.getId())) ? "Init (1re itération)" : String.valueOf(t.getIteration() + 1));
        } else if (t != null && !t.getSkipped()) {
            row(h, "URL jouée", esc(t.getUrl()));
            row(h, "Statut k6 / enregistré", t.getStatus() + " / " + (t.getRecordedStatus() == null ? "—" : t.getRecordedStatus()));
            row(h, "Durée", String.format(Locale.ROOT, "%.0f ms", t.getDurationMs()));
            row(h, "Taille de la réponse", t.getResponseSize() + " caractère(s)");
            row(h, "Itération", t.getIteration() < 0 ? "End (teardown)" : "init".equals(containerOf.get(t.getId())) ? "Init (1re itération)" : String.valueOf(t.getIteration() + 1));
        } else if (req != null && req.getRecordedStatus() != null) {
            row(h, "Statut enregistré", String.valueOf(req.getRecordedStatus()));
        }
        if (req != null) {
            row(h, "Redirection NeoLoad", req.getFollowsRedirect() ? "oui : URL = Location de la réponse précédente" : "non");
            int found = 0;
            if (t != null) for (K6Validator.TraceVar v : t.getVars()) if (v.getFound()) found++;
            row(h, "Variables extraites", req.getExtractors().isEmpty() ? "aucune"
                    : (t == null || t.getSkipped() ? String.valueOf(req.getExtractors().size()) : found + " / " + req.getExtractors().size()));
        }
        if (n.src != null) row(h, "Code k6", "lignes " + n.src.getStartLine() + "–" + n.src.getEndLine() + " (onglet « Code k6 »)");
        return h.append("</table></body></html>").toString();
    }

    private static void row(StringBuilder h, String k, String v) {
        h.append("<tr valign='top'><td><font color='#6e6e6e'>").append(esc(k)).append("</font></td><td>").append(v).append("</td></tr>");
    }

    // =====================================================================
    // Formatting helpers
    // =====================================================================

    private static String headerValue(Map<String, String> headers, String name) {
        for (Map.Entry<String, String> e : headers.entrySet()) if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
        return null;
    }

    /** Indents JSON (objects/arrays); other text is returned as is. */
    static String pretty(String s) {
        String t = s.trim();
        if (t.length() > 2_000_000 || !(t.startsWith("{") || t.startsWith("["))) return s;
        StringBuilder out = new StringBuilder();
        int indent = 0;
        boolean inString = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < t.length()) out.append(t.charAt(++i));
                else if (c == '"') inString = false;
                continue;
            }
            switch (c) {
                case '"': inString = true; out.append(c); break;
                case '{': case '[':
                    out.append(c);
                    if (i + 1 < t.length() && (t.charAt(i + 1) == '}' || t.charAt(i + 1) == ']')) { out.append(t.charAt(++i)); break; }
                    indent++; newline(out, indent); break;
                case '}': case ']': indent = Math.max(0, indent - 1); newline(out, indent); out.append(c); break;
                case ',': out.append(c); newline(out, indent); break;
                case ':': out.append(": "); break;
                default: if (!Character.isWhitespace(c)) out.append(c);
            }
        }
        return out.toString();
    }

    private static void newline(StringBuilder out, int indent) {
        out.append('\n');
        for (int i = 0; i < indent; i++) out.append("  ");
    }

    /** HTML without scripts, styles, images or frames (Swing renders a simplified page, offline). */
    private static String safeHtml(String body) {
        String s = body.length() > 400_000 ? body.substring(0, 400_000) : body;
        s = s.replaceAll("(?is)<script\\b.*?</script>", "")
                .replaceAll("(?is)<style\\b.*?</style>", "")
                .replaceAll("(?is)<(img|link|meta|iframe|object|embed|source|video|audio|svg)\\b[^>]*>", "")
                .replaceAll("(?is)</(iframe|object|svg|video|audio)>", "");
        return s;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static boolean isSap(int id) { return id >= K6Validator.SAP_TRACE_BASE; }

    private String methodOf(int id) {
        if (isSap(id)) return "SAP";
        if (id >= 0 && id < requests.size()) return String.valueOf(requests.get(id).getMethod());
        return "";
    }

    private String nameOf(int id) {
        if (isSap(id)) { int i = id - K6Validator.SAP_TRACE_BASE; return i < sapNodes.size() ? sapNodes.get(i).getName() : "#" + id; }
        if (id >= 0 && id < reqNodes.size()) return reqNodes.get(id).getName();
        if (id >= 0 && id < requests.size()) return requests.get(id).getUrl();
        return "#" + id;
    }

    // =====================================================================
    // Icons and renderers
    // =====================================================================

    private static final Map<Status, Icon> ICONS = new EnumMap<>(Status.class);

    private static Icon statusIcon(Status s) {
        return ICONS.computeIfAbsent(s, k -> {
            BufferedImage img = new BufferedImage(14, 14, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            switch (k) {
                case OK: g.setColor(OK); g.drawPolyline(new int[]{2, 6, 12}, new int[]{7, 11, 3}, 3); break;
                case KO: g.setColor(KO); g.drawLine(3, 3, 11, 11); g.drawLine(11, 3, 3, 11); break;
                case SKIPPED: g.setColor(new Color(150, 150, 150)); g.drawLine(3, 7, 11, 7); break;
                case NOT_PLAYED: g.setColor(new Color(170, 170, 170)); g.setStroke(new BasicStroke(1.3f)); g.drawOval(3, 3, 8, 8); break;
                default: g.setColor(new Color(190, 190, 190)); g.fillOval(5, 5, 4, 4); break;
            }
            g.dispose();
            return new ImageIcon(img);
        });
    }

    private static Icon playIcon() {
        BufferedImage img = new BufferedImage(14, 14, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(OK);
        g.fillPolygon(new int[]{3, 12, 3}, new int[]{2, 7, 12}, 3);
        g.dispose();
        return new ImageIcon(img);
    }

    private final class TreeRenderer extends DefaultTreeCellRenderer {
        @Override
        public Component getTreeCellRendererComponent(JTree t, Object value, boolean sel, boolean exp, boolean leaf, int row, boolean focus) {
            super.getTreeCellRendererComponent(t, value, sel, exp, leaf, row, focus);
            DefaultMutableTreeNode tn = (DefaultMutableTreeNode) value;
            TNode n = (TNode) tn.getUserObject();
            Status s = statusOf.getOrDefault(tn, Status.NONE);
            setToolTipText(null);
            if (n.reqId >= 0) {
                setIcon(statusIcon(s));
                String method = methodOf(n.reqId);
                String color = s == Status.KO && !sel ? "#c62828" : s == Status.SKIPPED || s == Status.NOT_PLAYED ? "#8a8a8a" : null;
                String suffix = s == Status.SKIPPED ? " <font color='#8a8a8a'>(ignorée)</font>" : "";
                K6Validator.Trace tr = traceOf(n);
                String status = tr != null && !tr.getSkipped() ? " <font color='" + (s == Status.KO ? "#c62828" : "#8a8a8a") + "'>" + (isSap(tr.getId()) ? (tr.getError() == null ? "OK" : "erreur") : String.valueOf(tr.getStatus())) + "</font>" : "";
                setText("<html>" + (color != null ? "<font color='" + color + "'>" : "")
                        + "<font color='#8a8a8a'>" + esc(method) + "</font> " + esc(n.label) + (color != null ? "</font>" : "")
                        + status + suffix + "</html>");
                if (tr != null && !tr.getSkipped() && !tr.ok(options.compareRecorded) && isSap(tr.getId())) setToolTipText(tr.getError());
                else if (tr != null && !tr.getSkipped() && !tr.ok(options.compareRecorded)) setToolTipText("Statut " + tr.getStatus()
                        + (tr.getRecordedStatus() != null ? " (enregistré : " + tr.getRecordedStatus() + ")" : ""));
            } else if (n.src != null && ("delay".equals(n.src.getKind()) || "thinktime".equals(n.src.getKind()))) {
                setIcon(statusIcon(Status.NONE));
                setText("<html><font color='#8a8a8a'>" + esc(n.label) + (n.src.getDetail() != null ? " " + esc(n.src.getDetail()) : "") + "</font></html>");
            } else {
                setText(s == Status.KO && !sel ? "<html><font color='#c62828'>" + esc(n.label) + "</font></html>" : n.label);
                if (s == Status.KO) setIcon(new CompositeIcon(getIcon(), statusIcon(Status.KO)));
            }
            return this;
        }
    }

    /** Folder icon followed by a small status mark. */
    private static final class CompositeIcon implements Icon {
        private final Icon a, b;
        CompositeIcon(Icon a, Icon b) { this.a = a; this.b = b; }
        public void paintIcon(Component c, Graphics g, int x, int y) {
            if (a != null) a.paintIcon(c, g, x, y);
            b.paintIcon(c, g, x + (a == null ? 0 : a.getIconWidth() + 2), y + Math.max(0, (getIconHeight() - b.getIconHeight()) / 2));
        }
        public int getIconWidth() { return (a == null ? 0 : a.getIconWidth() + 2) + b.getIconWidth(); }
        public int getIconHeight() { return Math.max(a == null ? 0 : a.getIconHeight(), b.getIconHeight()); }
    }

    private final class TracesModel extends AbstractTableModel {
        final List<K6Validator.Trace> rows = new ArrayList<>();
        private final String[] cols = {"", "Temps", "Action", "Statut", "Enregistré", "Durée (ms)", "Itération"};
        private long t0;

        void set(List<K6Validator.Trace> r) {
            rows.clear();
            rows.addAll(r);
            t0 = 0;
            for (K6Validator.Trace t : r) if (!t.getSkipped() && t.getAt() > 0) { t0 = t.getAt() - Math.round(t.getDurationMs()); break; }
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }

        @Override public Object getValueAt(int r, int c) {
            K6Validator.Trace t = rows.get(r);
            switch (c) {
                case 0: return "";
                case 1: {
                    if (t.getSkipped() || t0 == 0) return "";
                    long ms = Math.max(0, t.getAt() - t0);
                    return String.format(Locale.ROOT, "%02d:%02d.%03d", ms / 60000, (ms / 1000) % 60, ms % 1000);
                }
                case 2: return (t.getSkipped() ? methodOf(t.getId()) : t.getMethod()) + "  " + nameOf(t.getId());
                case 3: return t.getSkipped() ? "ignorée" : isSap(t.getId()) ? (t.getError() == null ? "OK" : "erreur") : String.valueOf(t.getStatus());
                case 4: return t.getRecordedStatus() == null ? "" : String.valueOf(t.getRecordedStatus());
                case 5: return t.getSkipped() ? "" : String.format(Locale.ROOT, "%.0f", t.getDurationMs());
                default:
                    if (t.getIteration() < 0) return "End";
                    if ("init".equals(containerOf.get(t.getId()))) return "Init";
                    return String.valueOf(t.getIteration() + 1);
            }
        }
    }

    private final class TraceRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean sel, boolean focus, int row, int col) {
            super.getTableCellRendererComponent(t, value, sel, focus, row, col);
            K6Validator.Trace tr = tracesModel.rows.get(row);
            Status s = tr.getSkipped() ? Status.SKIPPED : tr.ok(options.compareRecorded) ? Status.OK : Status.KO;
            setIcon(col == 0 ? statusIcon(s) : null);
            setHorizontalAlignment(col == 0 ? CENTER : col >= 3 && col <= 5 ? RIGHT : LEFT);
            if (!sel) {
                setForeground(s == Status.KO ? KO : s == Status.SKIPPED ? MUTED : new Color(30, 30, 30));
                setBackground(s == Status.KO ? new Color(255, 242, 242) : t.getBackground());
                if (col == 4 && tr.getRecordedStatus() != null && !tr.getSkipped() && tr.getStatus() != tr.getRecordedStatus()) setBackground(new Color(255, 236, 200));
            }
            return this;
        }
    }

    private final class VarsModel extends AbstractTableModel {
        private final List<Object[]> rows = new ArrayList<>(); // {name, k6, value, found(Boolean or null)}
        private final String[] cols = {"Variable NeoLoad", "Variable k6", "Valeur extraite", "État"};

        void set(List<K6Validator.TraceVar> vars, Request req) {
            rows.clear();
            if (vars != null && !vars.isEmpty()) {
                for (K6Validator.TraceVar v : vars) rows.add(new Object[]{v.getName(), "ctx." + v.getK6Key(), v.getValue(), v.getFound()});
            } else if (req != null) {
                req.getExtractors().forEach(e -> rows.add(new Object[]{e.getName(),
                        "ctx." + com.neotys.k6.transform.SanitizeName.INSTANCE.toJsIdentifier(e.getName()), null, null}));
            }
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }

        @Override public Object getValueAt(int r, int c) {
            Object[] x = rows.get(r);
            if (c == 2) return x[3] == null ? "—" : x[2] == null ? "(non définie)" : String.valueOf(x[2]);
            if (c == 3) return "";
            return x[c];
        }

        Boolean found(int r) { return (Boolean) rows.get(r)[3]; }

        String tooltip(int r, int c) {
            Object[] x = rows.get(r);
            VariableCheck.Row cr = checkRows.get(String.valueOf(x[0]));
            if (c == 0 && cr != null) return "<html><b>" + esc(cr.getNeoloadName()) + "</b> · " + esc(cr.getKind())
                    + "<pre style='font-size:10px'>" + esc(cut(cr.getNeoloadExpression())) + "</pre></html>";
            if (c == 1 && cr != null) return "<html><b><code>" + esc(cr.getK6Name()) + "</code></b>"
                    + "<pre style='font-size:10px'>" + esc(cut(cr.getK6Expression())) + "</pre></html>";
            if (c == 2 && x[2] != null) return "<html><pre style='font-size:10px'>" + esc(cut(String.valueOf(x[2]))) + "</pre></html>";
            if (c == 3 && x[3] != null) return (Boolean) x[3] ? "Valeur extraite de la réponse"
                    : "Non trouvée : la variable garde sa valeur par défaut « " + x[2] + " »";
            return null;
        }

        private String cut(String s) {
            StringBuilder sb = new StringBuilder();
            String[] lines = s.split("\n");
            for (int i = 0; i < Math.min(lines.length, 30); i++) sb.append(lines[i].length() > 160 ? lines[i].substring(0, 160) + " …" : lines[i]).append('\n');
            return sb.toString();
        }
    }

    private final class VarRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean sel, boolean focus, int row, int col) {
            super.getTableCellRendererComponent(t, value, sel, focus, row, col);
            Boolean f = varsModel.found(t.convertRowIndexToModel(row));
            setFont(col == 1 || col == 2 ? MONO : t.getFont());
            setIcon(col == 3 ? statusIcon(f == null ? Status.NONE : f ? Status.OK : Status.KO) : null);
            setHorizontalAlignment(col == 3 ? CENTER : LEFT);
            if (!sel) {
                setForeground(f != null && !f ? KO : new Color(30, 30, 30));
                setBackground(f != null && !f ? new Color(255, 242, 242) : t.getBackground());
            }
            return this;
        }
    }
}

package com.neotys.k6.gui;

import com.neotys.k6.converter.LiveConverter;
import com.neotys.k6.converter.VariableCheck;
import com.neotys.k6.generator.SourceNode;
import com.neotys.k6.model.Request;
import com.neotys.k6.model.UserPath;
import com.neotys.k6.validate.CheckTimeline;
import com.neotys.k6.validate.K6Validator;
import com.neotys.k6.validate.ResponseDiff;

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
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * "Check User Path K6": the k6 counterpart of NeoLoad's Check User Path. The User Path's k6 script
 * is played (1 VU, N iterations of the Actions) and, like NeoLoad's « Valider un Parcours Utilisateur »,
 * shown in real time: every X ms (option) the table gets the elements played since the last refresh
 * (User Path, Init / Actions / End, transactions, pages, loop rounds, requests, scripts, delays…) in green
 * or red, and the tree of the User Path (as in the K6 tab) gets their state. The tabs show, for the
 * selected element, the request sent, the response (body, HTML rendering, recorded response), the
 * extracted variables, its k6 code and the k6 log.
 *
 * Threads: the k6 run (K6Validator) and its console reader post events to a queue; a javax.swing.Timer
 * applies them on the event thread to a {@link CheckTimeline} and repaints only what changed.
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

    /**
     * NONE: not run yet; PENDING: waiting to be played (run in progress); RUNNING: being played; NOT_PLAYED: not played,
     * normally (branch not taken…); INTERRUPTED: not played or stopped because of an error; STOPPED: stopped by the user.
     */
    private enum Status { NONE, PENDING, RUNNING, OK, KO, SKIPPED, NOT_PLAYED, INTERRUPTED, STOPPED }

    /** Tree element: a source-map node, in one iteration (0-based, -1 = End). */
    private static final class TNode {
        final String label;
        final SourceNode src;
        final int iteration;
        final int reqId;
        /** Node id of the Check User Path K6 events (rank in pre-order, -1 Init, -2 Actions, -3 End), null if none. */
        final Integer nodeId;

        TNode(String label, SourceNode src, int iteration, int reqId, Integer nodeId) {
            this.label = label;
            this.src = src;
            this.iteration = iteration;
            this.reqId = reqId;
            this.nodeId = nodeId;
        }

        @Override public String toString() { return label; }
    }

    /** Something that happened during the run, posted by the k6 threads and applied by the Timer on the event thread. */
    private static final class Ev {
        enum Kind { RESET, RELOAD, PHASE, LOG, TRACE, EVENT, DONE, ERROR }
        final int gen;
        final Kind kind;
        final Object data;

        Ev(int gen, Kind kind, Object data) { this.gen = gen; this.kind = kind; this.data = data; }
    }

    private static final Color OK = new Color(46, 150, 80);
    private static final Color KO = new Color(198, 40, 40);
    private static final Color MUTED = new Color(120, 120, 120);
    private static final Color RUNNING_BLUE = new Color(30, 110, 200);
    private static final Color STOPPED_ORANGE = new Color(178, 106, 0);
    private static final Font MONO = new Font(Font.MONOSPACED, Font.PLAIN, 12);

    private final Host host;
    private final K6CheckOptionsDialog.Options options = K6CheckOptionsDialog.Options.load();

    private final JComboBox<String> pathCombo;
    private final JButton runButton = new JButton("Lancer");
    private final JButton stopButton = new JButton("Arrêter");
    private final JButton optionsButton = new JButton("Options…");
    private final JCheckBox followBox = new JCheckBox("Suivre", true);
    private final JLabel verdict = new JLabel(" ");
    private final JLabel phaseLabel = new JLabel(" ");

    private final DefaultMutableTreeNode root = new DefaultMutableTreeNode(new TNode("", null, 0, -1, null));
    private final DefaultTreeModel treeModel = new DefaultTreeModel(root);
    private final JTree tree = new JTree(treeModel);
    private final JScrollPane treeScroll = new JScrollPane(tree);
    private final LinesModel linesModel = new LinesModel();
    private final JTable table = new JTable(linesModel) {
        @Override public String getToolTipText(MouseEvent e) {
            int r = rowAtPoint(e.getPoint()), c = columnAtPoint(e.getPoint());
            return r < 0 ? null : linesModel.tooltip(r, c);
        }
    };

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

    // real-time run
    /** Chronology of the current (or last) run; null before the first run. Event thread only. */
    private CheckTimeline timeline;
    private final ConcurrentLinkedQueue<Ev> events = new ConcurrentLinkedQueue<>();
    /** Generation of the run: an event of a previous run (or of a closed window) is ignored. */
    private final AtomicInteger runGen = new AtomicInteger();
    private final javax.swing.Timer refreshTimer;
    private volatile K6Validator active;
    private volatile boolean stopRequested;
    private K6Validator.Phase phase;
    private long runClock;
    /** The last run was stopped by the user (verdict shown again when an option changes). */
    private boolean lastStopped;
    /** Tree node of each (node id, iteration): table → tree. */
    private final Map<String, DefaultMutableTreeNode> treeNodes = new HashMap<>();
    /** « Différence » of each trace (computed by the k6 reader thread, off the event thread). */
    private final Map<K6Validator.Trace, Double> diffs = Collections.synchronizedMap(new IdentityHashMap<>());
    private final Map<Integer, String> recordedCache = new ConcurrentHashMap<>();
    /** Line chosen in the table (its exact occurrence: a request of a loop has one line per round). */
    private CheckTimeline.Line selectedLine;
    private final List<Runnable> whenDone = new ArrayList<>();
    private int spinner;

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

        // a Timer applies the events of the run on the event thread; an exception would block this coalescing Timer
        refreshTimer = new javax.swing.Timer(options.refreshMs, e -> {
            try { drain(); } catch (Throwable ex) { NeoLoadK6Agent.log("Check User Path K6: refresh failed: " + ex); }
        });
        refreshTimer.setInitialDelay(0);

        JPanel content = new JPanel(new BorderLayout(0, 6));
        content.setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
        content.add(header(), BorderLayout.NORTH);
        content.add(body(), BorderLayout.CENTER);
        content.add(footer(), BorderLayout.SOUTH);
        setContentPane(content);
        setSize(1320, 840);
        setLocationRelativeTo(owner);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) { closeWindow(); }
        });
        getRootPane().registerKeyboardAction(e -> closeWindow(), KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);

        pathCombo.addActionListener(e -> { if (!running) loadUserPath((String) pathCombo.getSelectedItem()); });
        loadUserPath((String) pathCombo.getSelectedItem());
    }

    // =====================================================================
    // Layout
    // =====================================================================

    private JComponent header() {
        JPanel p = new JPanel(new BorderLayout(0, 6));
        JLabel title = new JLabel("<html><b style='font-size:13px'>Check User Path K6</b><br><font color='#6e6e6e'>"
                + "Le script k6 du parcours est joué avec 1 VU, comme le « Check User Path » de NeoLoad : chaque élément s'affiche "
                + "en temps réel, en vert ou en rouge (statut comparé à l'enregistrement, assertions, variables extraites).</font></html>",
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
        stopButton.setIcon(stopIcon());
        stopButton.setToolTipText("Arrêter la vérification : k6 est arrêté, les éléments déjà joués restent affichés");
        stopButton.setEnabled(false);
        stopButton.addActionListener(e -> stopRun());
        bar.add(stopButton);
        optionsButton.setToolTipText("Binaire k6, variables --env, itérations, think times, rafraîchissement, ressources statiques ignorées…");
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

        // right top: the elements played, in execution order (like NeoLoad's table: Date, Action, Code de réponse…)
        table.setRowHeight(22);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setAutoCreateRowSorter(false);
        table.setFillsViewportHeight(true);
        // the renderer and the tooltips use the column index of the model: columns cannot be moved
        table.getTableHeader().setReorderingAllowed(false);
        int[] widths = {26, 96, 430, 96, 74, 80, 80, 74, 70};
        for (int i = 0; i < widths.length; i++) table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        table.getColumnModel().getColumn(0).setMaxWidth(30);
        table.setDefaultRenderer(Object.class, new LineRenderer());
        ToolTipManager.sharedInstance().registerComponent(table);
        table.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting() && !syncing) onTableSelection(); });
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) showSelectionInK6Tab(); }
        });
        JScrollPane tableScroll = new JScrollPane(table);
        // « Suivre »: the table shows the last element played; choosing a line stops following
        followBox.setSelected(options.followTail);
        followBox.setToolTipText("Pendant la vérification, faire défiler le tableau jusqu'au dernier élément joué");
        followBox.addActionListener(e -> {
            if (followBox.isSelected()) {
                syncing = true;
                try { table.clearSelection(); } finally { syncing = false; }
                selectedLine = null;
                scrollToLast();
            }
        });
        JButton nextError = new JButton("Erreur suivante");
        nextError.setToolTipText("Sélectionner l'élément en erreur suivant dans le tableau");
        nextError.addActionListener(e -> selectNextProblem());
        JPanel tableBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        tableBar.add(nextError);
        tableBar.add(followBox);
        JPanel tablePanel = new JPanel(new BorderLayout(0, 2));
        tablePanel.add(tableBar, BorderLayout.NORTH);
        tablePanel.add(tableScroll, BorderLayout.CENTER);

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

        JSplitPane right = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tablePanel, tabs);
        right.setResizeWeight(0.5);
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
        close.addActionListener(e -> closeWindow());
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
        timeline = null;
        selectedLine = null;
        // « Lancer » waits for the conversion of this User Path (runCheck needs live)
        live = null;
        nodeIds.clear();
        traceByKey.clear();
        diffs.clear();
        recordedCache.clear();
        linesModel.reset();
        verdict.setText(" ");
        verdict.setToolTipText(null);
        phaseLabel.setText("Conversion du parcours…");
        new Thread(() -> {
            try {
                LiveConverter.LiveScript script = host.script(name);
                LiveConverter.LoadedProject lp = host.project();
                UserPath up = lp.getProject().getUserPaths().stream().filter(u -> u.getName().equals(name)).findFirst().orElse(null);
                List<Request> reqs = up == null ? Collections.emptyList() : K6Validator.requestsOf(up);
                List<VariableCheck.Row> rows = script == null ? Collections.emptyList() : VariableCheck.INSTANCE.check(lp, script);
                SwingUtilities.invokeLater(() -> {
                    if (!name.equals(userPath) || running) return;
                    live = script;
                    nodeIds.clear();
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
        treeNodes.clear();
        root.setUserObject(new TNode(userPath, null, 0, -1, null));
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
        Integer nodeId = nodeIdOf(n);
        DefaultMutableTreeNode t = new DefaultMutableTreeNode(new TNode(text, n, iteration, id == null ? -1 : id, nodeId));
        if (nodeId != null) treeNodes.put(nodeKey(nodeId, iteration), t);
        for (SourceNode c : n.getChildren()) t.add(build(c, iteration, null));
        return t;
    }

    /** Node id of the Check User Path K6 events of a source-map node (pre-order under Init / Actions / End). */
    private final Map<SourceNode, Integer> nodeIds = new IdentityHashMap<>();

    private Integer nodeIdOf(SourceNode n) {
        if (nodeIds.isEmpty() && live != null) {
            CheckTimeline t = new CheckTimeline(live.getNodes(), true, 1);
            indexNodeIds(live.getNodes(), t);
        }
        return nodeIds.get(n);
    }

    private void indexNodeIds(List<SourceNode> nodes, CheckTimeline t) {
        for (SourceNode s : nodes) {
            Integer id = t.idOf(s);
            if (id != null) nodeIds.put(s, id);
            indexNodeIds(s.getChildren(), t);
        }
    }

    private static String nodeKey(int nodeId, int iteration) { return nodeId + "|" + iteration; }

    private static String key(int id, int iteration) { return id + ":" + iteration; }

    private static int countSap(List<SourceNode> nodes) {
        int n = 0;
        for (SourceNode s : nodes) n += ("sap".equals(s.getKind()) ? 1 : 0) + countSap(s.getChildren());
        return n;
    }

    private K6Validator.Trace traceOf(TNode n) {
        return n == null || n.reqId < 0 ? null : traceByKey.get(key(n.reqId, n.iteration));
    }

    /** True while k6 runs or the last events of the run are being applied. */
    private boolean live() { return running || (timeline != null && !timeline.isFinished()); }

    /**
     * Status of every tree node, from the chronology of the run: an element gets the state of its lines (KO if one
     * round is KO), « en attente » while the run goes on, then the reason why it was not played; a container gets
     * the worst state of its children (KO > interrupted > running > OK > ignored > not played > waiting).
     * Changed nodes are repainted (nodeChanged: the expansion and the selection are kept).
     */
    private void refreshTreeStatuses() {
        Map<DefaultMutableTreeNode, Status> before = new IdentityHashMap<>(statusOf);
        computeStatuses(root);
        for (Map.Entry<DefaultMutableTreeNode, Status> e : statusOf.entrySet()) {
            if (before.get(e.getKey()) != e.getValue()) treeModel.nodeChanged(e.getKey());
        }
    }

    private Status computeStatuses(DefaultMutableTreeNode t) {
        TNode n = (TNode) t.getUserObject();
        Status s;
        boolean leaf = t.getChildCount() == 0;
        if (leaf && n.src != null && n.nodeId != null && timeline != null && timeline.getMappingOk()) {
            s = elementStatus(n);
        } else if (leaf && n.reqId >= 0 && timeline != null) {
            // no node id (tree and script differ): the request trace alone
            K6Validator.Trace tr = traceOf(n);
            s = tr == null ? (live() ? Status.PENDING : Status.NOT_PLAYED) : tr.getSkipped() ? Status.SKIPPED
                    : tr.ok(options.compareRecorded) ? Status.OK : Status.KO;
        } else if (leaf) {
            s = timeline == null ? Status.NONE : live() ? Status.PENDING : Status.NONE;
        } else {
            boolean ko = false, intr = false, run = false, ok = false, skip = false, stop = false, notPlayed = false, pending = false;
            for (int i = 0; i < t.getChildCount(); i++) {
                switch (computeStatuses((DefaultMutableTreeNode) t.getChildAt(i))) {
                    case KO: ko = true; break;
                    case INTERRUPTED: intr = true; break;
                    case RUNNING: run = true; break;
                    case OK: ok = true; break;
                    case SKIPPED: skip = true; break;
                    case STOPPED: stop = true; break;
                    case NOT_PLAYED: notPlayed = true; break;
                    case PENDING: pending = true; break;
                    default: break;
                }
            }
            // the container's own line: open (being played) or closed in error
            CheckTimeline.State own = n.nodeId != null && timeline != null && timeline.getMappingOk() ? timeline.stateOf(n.nodeId, n.iteration) : null;
            if (own == CheckTimeline.State.KO) ko = true;
            if (own == CheckTimeline.State.RUNNING) run = true;
            if (own == CheckTimeline.State.INTERRUPTED) intr = true;
            s = ko ? Status.KO : intr ? Status.INTERRUPTED : run ? Status.RUNNING : ok ? Status.OK : stop ? Status.STOPPED
                    : skip ? Status.SKIPPED : pending ? Status.PENDING : notPlayed ? Status.NOT_PLAYED : Status.NONE;
        }
        statusOf.put(t, s);
        return s;
    }

    /** Status of a leaf element of the tree in its iteration. */
    private Status elementStatus(TNode n) {
        CheckTimeline.State st = timeline.stateOf(n.nodeId, n.iteration);
        if (st != null) {
            switch (st) {
                case RUNNING: return Status.RUNNING;
                case OK: return Status.OK;
                case KO: return Status.KO;
                case SKIPPED: return Status.SKIPPED;
                case INTERRUPTED: return Status.INTERRUPTED;
                case STOPPED: return Status.STOPPED;
                default: return Status.NOT_PLAYED; // NOT_CONVERTED
            }
        }
        if (!timeline.isFinished()) return Status.PENDING;
        CheckTimeline.NotPlayed why = timeline.notPlayed(n.nodeId, n.iteration);
        if (why == null || why == CheckTimeline.NotPlayed.NEUTRAL) return Status.NOT_PLAYED;
        if (why == CheckTimeline.NotPlayed.STOPPED) return Status.STOPPED;
        return Status.INTERRUPTED;
    }

    // =====================================================================
    // Run
    // =====================================================================

    void runCheck() {
        if (running || userPath == null || live == null) return;
        String k6 = options.k6Binary.isEmpty() ? K6Validator.Companion.findK6(null) : options.k6Binary;
        if (k6 == null) {
            verdict.setForeground(KO);
            verdict.setText("✖ Binaire k6 introuvable : installez k6 (" + K6LivePanel.K6_INSTALL + ") ou indiquez son chemin dans les options.");
            return;
        }
        final int gen = runGen.incrementAndGet();
        running = true;
        stopRequested = false;
        events.clear();
        setRunControls(true);
        resetLive(false);
        refreshTimer.setDelay(options.refreshMs);
        refreshTimer.start();
        final String name = userPath;
        final K6CheckOptionsDialog.Options o = options;
        @SuppressWarnings("unchecked") final List<Request>[] reqs = new List[]{requests};
        new Thread(() -> {
            K6Validator.Result r = null;
            try {
                Path dir = host.project().getProjectDir();
                // one folder per run: another run (Compare NL vs K6, a run being killed) never shares its files
                Path base = Paths.get(System.getProperty("java.io.tmpdir"), "neoload-k6-check", name.replaceAll("[^A-Za-z0-9._-]+", "_"));
                Path work = base.resolve("run-" + System.currentTimeMillis());
                cleanOldRuns(base);
                Files.createDirectories(work);
                // the run exports the project as it is on disk now: the tree is converted again from the same files,
                // otherwise the elements played would be matched to a tree older than the script (project saved since)
                try {
                    LiveConverter conv = new LiveConverter();
                    LiveConverter.LoadedProject lp = conv.reloadIfChanged(host.project());
                    LiveConverter.LiveScript fresh = conv.convert(lp, name, null);
                    UserPath up = lp.getProject().getUserPaths().stream().filter(u -> u.getName().equals(name)).findFirst().orElse(null);
                    reqs[0] = up == null ? reqs[0] : K6Validator.requestsOf(up);
                    events.add(new Ev(gen, Ev.Kind.RELOAD, new Object[]{fresh, reqs[0]}));
                } catch (Throwable ex) {
                    NeoLoadK6Agent.log("Check User Path K6: tree not refreshed before the run: " + ex);
                }
                java.util.Set<String> asked = new java.util.HashSet<>();
                while (!stopRequested) {
                    // events of k6 (traces, element events, log lines, phases) go to the queue: no Swing call here
                    K6Validator v = new K6Validator();
                    v.setLiveIntervalMs(Math.max(50, Math.min(o.refreshMs, 1000)));
                    v.setOnTrace(t -> {
                        if (o.computeDiff) computeDiff(t, reqs[0]);
                        events.add(new Ev(gen, Ev.Kind.TRACE, t));
                        return kotlin.Unit.INSTANCE;
                    });
                    v.setOnEvent(ev -> { events.add(new Ev(gen, Ev.Kind.EVENT, ev)); return kotlin.Unit.INSTANCE; });
                    active = v;
                    if (stopRequested) break;
                    r = v.validate(dir, name, k6, o.envMap(), o.timeoutSeconds, work, !o.playThinkTimes,
                            o.iterations, o.ignoredExtensions(), o.bodyLimitChars(),
                            ph -> { events.add(new Ev(gen, Ev.Kind.PHASE, ph)); return kotlin.Unit.INSTANCE; },
                            line -> { events.add(new Ev(gen, Ev.Kind.LOG, line)); return kotlin.Unit.INSTANCE; },
                            o.proxyBlocking(this));
                    // NeoLoad password variable not exported: ask for its value (kept in memory) and replay
                    String missing = com.neotys.k6.validate.SessionSecrets.missingIn(r.getLog());
                    if (stopRequested || missing == null || o.envMap().containsKey(missing) || asked.size() >= 10) break;
                    boolean retry = !asked.add(missing);
                    if (retry) com.neotys.k6.validate.SessionSecrets.forget(missing);
                    if (!SecretPrompt.ask(this, missing, retry)) break;
                    events.add(new Ev(gen, Ev.Kind.LOG, "\n# Mot de passe " + missing + " fourni : nouveau rejeu\n"));
                    events.add(new Ev(gen, Ev.Kind.RESET, null));
                }
                events.add(new Ev(gen, Ev.Kind.DONE, r));
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Check User Path K6 failed: " + ex);
                events.add(new Ev(gen, Ev.Kind.ERROR, ex));
            } finally {
                active = null;
            }
        }, "K6-Check-Run").start();
    }

    /** Deletes the folders of the previous runs of this User Path (best effort: a folder in use is kept). */
    private static void cleanOldRuns(Path base) {
        if (!Files.isDirectory(base)) return;
        try (java.util.stream.Stream<Path> dirs = Files.list(base)) {
            dirs.filter(p -> p.getFileName().toString().startsWith("run-")).forEach(p -> {
                try (java.util.stream.Stream<Path> all = Files.walk(p)) {
                    all.sorted(Comparator.reverseOrder()).forEach(f -> { try { Files.deleteIfExists(f); } catch (Exception ignored) { } });
                } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }

    /** Clears the previous result before a run (and before each replay of the password loop). */
    private void resetLive(boolean keepLog) {
        result = null;
        traceByKey.clear();
        diffs.clear();
        selectedLine = null;
        if (!keepLog) logArea.setText("");
        shownIterations = options.iterations;
        timeline = new CheckTimeline(live.getNodes(), options.compareRecorded, shownIterations);
        linesModel.reset();
        rebuildTree();
        syncing = true;
        try { table.clearSelection(); tree.clearSelection(); } finally { syncing = false; }
        followBox.setSelected(options.followTail);
        if (!keepLog) runClock = System.currentTimeMillis();
        phase = null;
        verdict.setForeground(RUNNING_BLUE);
        verdict.setText("● Vérification de « " + userPath + " » en cours…");
        verdict.setToolTipText(null);
        showSelection();
    }

    /** The User Path converted again from the files the run exports (posted by the run thread before k6 starts). */
    @SuppressWarnings("unchecked")
    private void applyReload(Object[] data) {
        LiveConverter.LiveScript fresh = (LiveConverter.LiveScript) data[0];
        if (fresh == null) return;
        live = fresh;
        nodeIds.clear();
        requests = (List<Request>) data[1];
        codeView.setDocument(JsCodeView.buildDocument(fresh.getContent()));
        resetLive(true);
    }

    private void setRunControls(boolean run) {
        runButton.setEnabled(!run);
        optionsButton.setEnabled(!run);
        pathCombo.setEnabled(!run);
        stopButton.setEnabled(run);
    }

    /**
     * One pass of the refresh Timer (event thread): applies the events of the run posted since the last pass (at most
     * ~60 ms of work, the rest at the next pass), inserts the new lines of the table, repaints the lines that changed
     * and the tree nodes whose state changed, follows the last line and updates the counters.
     */
    private void drain() {
        int gen = runGen.get();
        long deadline = System.nanoTime() + 60_000_000L;
        int first = linesModel.getRowCount();
        BitSet changed = new BitSet();
        StringBuilder log = new StringBuilder();
        boolean any = false;
        Ev e;
        while (System.nanoTime() < deadline && (e = events.poll()) != null) {
            if (e.gen != gen) continue;
            any = true;
            switch (e.kind) {
                case RESET:
                    flushLog(log);
                    resetLive(true);
                    first = 0;
                    changed.clear();
                    break;
                case RELOAD:
                    applyReload((Object[]) e.data);
                    first = 0;
                    changed.clear();
                    break;
                case PHASE:
                    phase = (K6Validator.Phase) e.data;
                    // k6 has exited: « Arrêter » would only turn a complete run into a stopped one
                    if (phase == K6Validator.Phase.DONE) stopButton.setEnabled(false);
                    break;
                case LOG:
                    log.append(e.data).append('\n');
                    break;
                case TRACE: {
                    K6Validator.Trace t = (K6Validator.Trace) e.data;
                    // Init requests are traced in the first iteration, End requests with -1
                    traceByKey.put(key(t.getId(), t.getIteration()), t);
                    collect(timeline.onTrace(t), changed);
                    break;
                }
                case EVENT:
                    collect(timeline.onEvent((K6Validator.NodeEvent) e.data), changed);
                    break;
                case DONE:
                    flushLog(log);
                    applyRows(first, changed);
                    first = linesModel.getRowCount();
                    changed.clear();
                    finishRun((K6Validator.Result) e.data);
                    break;
                case ERROR:
                    flushLog(log);
                    applyRows(first, changed);
                    first = linesModel.getRowCount();
                    changed.clear();
                    failRun((Throwable) e.data);
                    break;
            }
        }
        flushLog(log);
        applyRows(first, changed);
        if (any && timeline != null && running) refreshTreeStatuses();
        spinner++;
        if (running) {
            table.repaint(); // durations of the open lines, animated icon
            tree.repaint();
            refreshHeader();
        }
        if (!running && events.isEmpty()) refreshTimer.stop();
    }

    private void collect(CheckTimeline.Delta d, BitSet changed) {
        for (CheckTimeline.Line l : d.getChanged()) changed.set(l.getIndex());
    }

    /** Announces the lines added since [first] and repaints the changed lines already shown. */
    private void applyRows(int first, BitSet changed) {
        int shown = linesModel.getRowCount();
        int total = timeline == null ? 0 : timeline.getLines().size();
        if (total > shown) linesModel.grow(total);
        for (int i = changed.nextSetBit(0); i >= 0; i = changed.nextSetBit(i + 1)) {
            if (i >= first || i >= shown) break;     // new lines are already painted by the insertion
            linesModel.fireTableRowsUpdated(i, i);    // existing lines only: never on an empty table
        }
        if (total > shown && running && followBox.isSelected() && table.getSelectedRow() < 0) scrollToLast();
        if (selectedLine != null && changed.get(selectedLine.getIndex())) showSelection();
    }

    private void scrollToLast() {
        int last = table.getRowCount() - 1;
        if (last >= 0) table.scrollRectToVisible(table.getCellRect(last, 0, true));
    }

    private void flushLog(StringBuilder log) {
        if (log.length() == 0) return;
        logArea.append(log.toString());
        log.setLength(0);
        // keep the log reasonable (k6 may print a lot)
        int lines = logArea.getLineCount();
        if (lines > 20_000) {
            try { logArea.replaceRange("", 0, logArea.getLineStartOffset(lines - 15_000)); } catch (Exception ignored) { }
        }
    }

    /** Phase, elapsed time and provisional counters while k6 runs. */
    private void refreshHeader() {
        long s = (System.currentTimeMillis() - runClock) / 1000;
        String clock = String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60);
        if (phase == null || phase != K6Validator.Phase.RUN || timeline == null) {
            phaseLabel.setText((phase == null ? "Préparation…" : phaseText(phase)) + "  " + clock);
            return;
        }
        CheckTimeline.Summary sum = timeline.summary(shownIterations);
        int ko = sum.getKoRequests() + sum.getSapKo() + sum.getJsKo() + sum.getOtherKo();
        // once per element of the tree and iteration (a request of a loop counts once), like the expected number
        boolean sapOnly = sum.getExpectedRequests() == 0 && sum.getExpectedSap() > 0;
        String unit = sapOnly ? "action(s) SAP" : "requête(s)";
        int played = sapOnly ? sum.getSapActions() : sum.getPlayedRequests() + sum.getSkippedRequests();
        int expected = sapOnly ? sum.getExpectedSap() : sum.getExpectedRequests();
        verdict.setForeground(ko > 0 ? KO : RUNNING_BLUE);
        verdict.setText("● En cours : " + played + " / " + expected + " " + unit
                + (ko > 0 ? " · " + ko + " à revoir" : "") + (sum.getSkippedRequests() > 0 ? " · " + sum.getSkippedRequests() + " ignorée(s)" : ""));
        phaseLabel.setText("Exécution… " + clock + (stopRequested ? " (arrêt demandé)" : ""));
        if (showsSummary()) { details.setText(summaryHtml(root)); }
    }

    /** True when the Détails tab shows the summary of the User Path (nothing selected): refreshed while k6 runs. */
    private boolean showsSummary() {
        return selectedLine == null && tree.getSelectionPath() == null;
    }

    /** End of the run: the lines still open are closed, the tree gets the not-played elements, the verdict is shown. */
    private void finishRun(K6Validator.Result r) {
        running = false;
        setRunControls(false);
        // stopped = k6 was killed by « Arrêter » (the result says so); a click after k6 exited changes nothing
        boolean stopped = r == null ? stopRequested : r.getStopped();
        lastStopped = stopped;
        result = r;
        if (timeline != null) {
            // a trace missed live (should not happen: the file is read until k6 exits): the final list is authoritative
            if (r != null && r.getTraces().size() > timeline.traceCount()) replayFinal(r);
            BitSet changed = new BitSet();
            collect(timeline.finish(stopped, r != null && r.getTimedOut(), r == null ? -1 : r.getExitCode()), changed);
            applyRows(linesModel.getRowCount(), changed);
            repaintAllRows();
            refreshTreeStatuses();
        }
        showVerdict(r, stopped);
        phaseLabel.setText(" ");
        if (table.getSelectedRow() < 0 && tree.getSelectionPath() == null) {
            if (!selectFirstProblem()) showSelection();
        } else {
            showSelection();
        }
        List<Runnable> done = new ArrayList<>(whenDone);
        whenDone.clear();
        done.forEach(Runnable::run);
    }

    private void failRun(Throwable ex) {
        running = false;
        setRunControls(false);
        if (timeline != null) {
            BitSet changed = new BitSet();
            collect(timeline.finish(stopRequested, false, -1), changed);
            applyRows(linesModel.getRowCount(), changed);
            refreshTreeStatuses();
        }
        phaseLabel.setText(" ");
        verdict.setForeground(KO);
        verdict.setText("✖ Erreur : " + ex.getMessage());
        showSelection();
        List<Runnable> done = new ArrayList<>(whenDone);
        whenDone.clear();
        done.forEach(Runnable::run);
    }

    /** States changed everywhere (end of the run, option changed): repaints every row without losing the selection. */
    private void repaintAllRows() {
        int n = linesModel.getRowCount();
        if (n > 0) linesModel.fireTableRowsUpdated(0, n - 1);
    }

    /** Rebuilds the chronology from the final list of the result (traces and events in the order of the console). */
    private void replayFinal(K6Validator.Result r) {
        NeoLoadK6Agent.log("Check User Path K6: " + (r.getTraces().size() - timeline.traceCount()) + " trace(s) missed live, chronology rebuilt");
        timeline = new CheckTimeline(live.getNodes(), options.compareRecorded, shownIterations);
        traceByKey.clear();
        for (Object x : r.getOrdered()) {
            if (x instanceof K6Validator.Trace) {
                K6Validator.Trace t = (K6Validator.Trace) x;
                traceByKey.put(key(t.getId(), t.getIteration()), t);
                timeline.onTrace(t);
            } else if (x instanceof K6Validator.NodeEvent) {
                timeline.onEvent((K6Validator.NodeEvent) x);
            }
        }
        syncing = true;
        try { table.clearSelection(); } finally { syncing = false; }
        selectedLine = null;
        linesModel.reset();
        linesModel.grow(timeline.getLines().size());
    }

    /** Verdict of the run, like NeoLoad's « Le Parcours Utilisateur … est valide ». */
    private void showVerdict(K6Validator.Result r, boolean stopped) {
        verdict.setToolTipText(null);
        CheckTimeline.Summary s = timeline == null ? null : timeline.summary(shownIterations);
        String seconds = r == null ? "" : String.format(Locale.ROOT, "%.1f s", r.getDurationMs() / 1000.0);
        if (r != null && r.getLog().contains("sapgui[simulate]")) seconds += ", SAP GUI simulé : aucune action envoyée à SAP";
        boolean sapOnly = s != null && s.getExpectedRequests() == 0 && s.getExpectedSap() > 0;
        String unit = sapOnly ? "action(s) SAP" : s != null && s.getSapActions() > 0 ? "élément(s)" : "requête(s)";
        int played = s == null ? 0 : s.getPlayedRequests() + s.getSapActions();
        int ok = s == null ? 0 : s.getOkRequests() + (s.getSapActions() - s.getSapKo());
        if (stopped || r == null) {
            int bad = s == null ? 0 : s.getKoRequests() + s.getSapKo() + s.getJsKo() + s.getOtherKo();
            verdict.setForeground(bad > 0 ? KO : STOPPED_ORANGE);
            verdict.setText("■ Vérification arrêtée" + (s == null ? "" : " : " + played + " " + unit + " jouée(s)"
                    + (bad > 0 ? ", " + bad + " à revoir" : "")
                    + (s.getNotPlayedStopped() + s.getNotPlayedError() > 0 ? ", " + (s.getNotPlayedStopped() + s.getNotPlayedError()) + " élément(s) non joué(s)" : ""))
                    + (seconds.isEmpty() ? "" : " (" + seconds + ")"));
            return;
        }
        if (timeline != null && !timeline.getMappingOk()) {
            // the elements played cannot be matched to the tree: no verdict on the elements
            verdict.setForeground(STOPPED_ORANGE);
            verdict.setText("<html>! Le script joué ne correspond pas à l'arbre affiché (projet modifié pendant la vérification ?) : "
                    + "enregistrez le projet et relancez.</html>");
            return;
        }
        if (!r.getLoads()) {
            verdict.setForeground(KO);
            verdict.setText("<html>✖ k6 ne peut pas charger le script : " + esc(String.valueOf(r.getError()))
                    + (r.getMissingExtension() != null ? "<br>" + esc(r.getMissingExtension()) : "") + "</html>");
            tabs.setSelectedIndex(tabs.indexOfTab("Journal k6"));
            return;
        }
        if (s == null) return;
        // assertions are part of each request's state; k6 checks not attached to a request are counted on their own
        int extraChecks = s.getFailedAssertions() == 0 ? r.getFailedChecks() : 0;
        int errors = s.getErrors();
        String notPlayed = s.getNotPlayedNeutral() > 0 ? ", " + s.getNotPlayedNeutral() + " non jouée(s) (branches non exécutées)" : "";
        if (r.getTimedOut()) {
            verdict.setForeground(KO);
            verdict.setText("✖ Interrompu après le délai maximal (" + options.timeoutSeconds + " s) : " + played + " " + unit + " jouée(s)"
                    + (s.getNotPlayedError() > 0 ? ", " + s.getNotPlayedError() + " élément(s) non joué(s)" : ""));
        } else if (errors == 0 && extraChecks == 0 && r.getExitCode() == 0 && s.getAborts().isEmpty()) {
            verdict.setForeground(OK);
            verdict.setText("✔ Le parcours « " + userPath + " » est valide : " + ok + " " + unit + " conforme(s)"
                    + (s.getSkippedRequests() > 0 ? ", " + s.getSkippedRequests() + " ignorée(s)" : "") + notPlayed + " (" + seconds + ")");
        } else {
            verdict.setForeground(KO);
            int bad = s.getKoRequests() + s.getSapKo() + s.getJsKo() + s.getOtherKo();
            StringBuilder v = new StringBuilder("✖ ").append(bad).append(" élément(s) à revoir sur ").append(played);
            if (s.getNotPlayedError() > 0) v.append(" · ").append(s.getNotPlayedError()).append(" non joué(s) après une erreur");
            if (!s.getAborts().isEmpty()) v.append(" · itération interrompue (exception)");
            if (extraChecks > 0) v.append(" · ").append(extraChecks).append(" check(s) en échec");
            if (s.getSkippedRequests() > 0) v.append(" · ").append(s.getSkippedRequests()).append(" ignorée(s)");
            v.append(" (").append(seconds).append(")");
            verdict.setText(v.toString());
            if (!s.getAborts().isEmpty()) verdict.setToolTipText("<html>" + esc(String.join("\n", s.getAborts())).replace("\n", "<br>") + "</html>");
        }
    }

    /** Stops the run (button « Arrêter »): k6 is killed off the event thread, the elements already played stay. */
    void stopRun() {
        if (!running || stopRequested) return;
        stopRequested = true;
        stopButton.setEnabled(false);
        phaseLabel.setText("Arrêt de k6…");
        K6Validator v = active;
        if (v != null) new Thread(v::stop, "K6-Check-Stop").start();
    }

    private void closeWindow() {
        if (running) {
            int c = JOptionPane.showConfirmDialog(this, "La vérification est en cours (k6 envoie de vraies requêtes). L'arrêter et fermer la fenêtre ?",
                    "Check User Path K6", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (c != JOptionPane.YES_OPTION) return;
        }
        dispose();
    }

    /** Never leaves k6 running behind a closed window (also called by cupclose and when the K6 tab replaces the window). */
    @Override public void dispose() {
        stopRun();
        refreshTimer.stop();
        runGen.incrementAndGet();
        super.dispose();
        // the K6 tab keeps a reference to the closed window until the next one: release the run
        events.clear();
        diffs.clear();
        recordedCache.clear();
        traceByKey.clear();
    }

    boolean isRunning() { return running; }

    /** Runs [r] when the current run ends (now if no run is in progress): debug channel « cupwait ». */
    void whenDone(Runnable r) {
        if (running) whenDone.add(r); else r.run();
    }

    /** Refresh period for this window only (debug channel « cuprefresh »). */
    void setRefreshMs(int ms) {
        options.refreshMs = Math.max(50, Math.min(5000, ms));
        refreshTimer.setDelay(options.refreshMs);
    }

    /** One line describing the state of the window (debug channel « cupstate »). */
    String stateLine() {
        CheckTimeline.Summary s = timeline == null ? null : timeline.summary(shownIterations);
        return "running=" + running + " phase=" + phase + " lines=" + linesModel.getRowCount()
                + (s == null ? "" : " played=" + s.getPlayedRequests() + "/" + s.getExpectedRequests() + " ok=" + s.getOkRequests()
                + " ko=" + s.getKoRequests() + " skipped=" + s.getSkippedRequests() + " sap=" + s.getSapActions() + " js=" + s.getJsSteps()
                + " notPlayed=" + s.getNotPlayedNeutral() + " notPlayedError=" + s.getNotPlayedError())
                + " verdict=\"" + verdict.getText().replaceAll("<[^>]+>", " ") + "\"";
    }

    /** « Différence » of a trace (reader thread): replayed response compared to the recorded one. */
    private void computeDiff(K6Validator.Trace t, List<Request> reqs) {
        // no response (network error, exception): nothing to compare, the column stays empty
        if (t.getSkipped() || isSap(t.getId()) || t.getId() < 0 || t.getId() >= reqs.size() || t.getStatus() == 0 || t.getError() != null) return;
        try {
            String rec = recordedCache.computeIfAbsent(t.getId(), id -> {
                String s = recordedRaw(reqs.get(id));
                return s == null ? NO_RECORDING : s;
            });
            double d = ResponseDiff.ratio(NO_RECORDING.equals(rec) ? null : rec, t.getResponseBody(),
                    headerValue(t.getResponseHeaders(), "Content-Type"), t.getBodyTruncated());
            diffs.put(t, d);
        } catch (Throwable ignored) {
            // the column stays empty
        }
    }

    private static final String NO_RECORDING = "\u0000";

    /** Recorded response body of a request (at most 4 MB), null when none. */
    private String recordedRaw(Request req) {
        if (req == null || req.getRecordedResponseFile() == null) return null;
        try {
            Path dir = host.project().getProjectDir();
            if (dir.toString().toLowerCase(Locale.ROOT).endsWith(".nlp")) dir = dir.getParent();
            Path f = dir.resolve(req.getRecordedResponseFile());
            if (!Files.isRegularFile(f) || Files.size(f) > 4L * 1024 * 1024) return null;
            return new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String phaseText(K6Validator.Phase p) {
        switch (p) {
            case EXPORT: return "Export du parcours…";
            case INSPECT: return "Chargement par k6 inspect…";
            case RUN: return "Exécution…";
            default: return "Terminé";
        }
    }

    private void openOptions() {
        K6CheckOptionsDialog d = new K6CheckOptionsDialog(this, options, userPath, requests);
        if (d.showDialog()) {
            refreshTimer.setDelay(options.refreshMs);
            followBox.setSelected(options.followTail);
            if (timeline == null) {
                shownIterations = options.iterations;
                rebuildTree();
            } else if (!running && timeline.getCompareRecorded() != options.compareRecorded) {
                // the states depend on the comparison with the recorded statuses: computed again, verdict included
                timeline.reevaluate(options.compareRecorded);
                repaintAllRows();
                refreshTreeStatuses();
                showVerdict(result, lastStopped);
                showSelection();
            } else {
                table.repaint();
            }
        }
    }

    // =====================================================================
    // Selection (tree <-> table) and details
    // =====================================================================

    /** Selects the [n]-th request / SAP action played (0-based, as before the container lines): debug « cuprow N ». */
    void selectRow(int n) {
        if (timeline == null) return;
        int seen = 0;
        for (CheckTimeline.Line l : timeline.getLines()) {
            if (l.getIndex() >= linesModel.getRowCount()) break;
            if (l.getTrace() == null) continue;
            if (seen++ == n) { selectLine(l.getIndex()); return; }
        }
    }

    /** Selects a line of the table (its index in the chronology). */
    void selectLine(int row) {
        if (row < 0 || row >= table.getRowCount()) return;
        table.setRowSelectionInterval(row, row);
        table.scrollRectToVisible(table.getCellRect(row, 0, true));
    }

    /** Selects the first element in error (or not played after an error); false if there is none. */
    private boolean selectFirstProblem() {
        int row = nextProblem(-1);
        if (row < 0) return false;
        selectLine(row);
        return true;
    }

    private void selectNextProblem() {
        int row = nextProblem(table.getSelectedRow());
        if (row < 0) row = nextProblem(-1);
        if (row >= 0) selectLine(row);
    }

    /** Next line after [from] that is an element in error or interrupted (containers only when nothing else). */
    private int nextProblem(int from) {
        if (timeline == null) return -1;
        List<CheckTimeline.Line> lines = timeline.getLines();
        int n = Math.min(lines.size(), linesModel.getRowCount());
        for (int i = from + 1; i < n; i++) {
            CheckTimeline.Line l = lines.get(i);
            boolean element = l.getKind() != CheckTimeline.Kind.PATH && l.getKind() != CheckTimeline.Kind.SECTION
                    && l.getKind() != CheckTimeline.Kind.CONTAINER && l.getKind() != CheckTimeline.Kind.PAGE
                    && l.getKind() != CheckTimeline.Kind.LOOP && l.getKind() != CheckTimeline.Kind.ROUND && l.getKind() != CheckTimeline.Kind.CONDITION;
            if (element && (l.getState() == CheckTimeline.State.KO || l.getState() == CheckTimeline.State.INTERRUPTED)) return i;
        }
        return -1;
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
        if (row < 0 || timeline == null || row >= timeline.getLines().size()) { selectedLine = null; return; }
        // choosing a line stops following the last element played
        if (running && followBox.isSelected()) followBox.setSelected(false);
        CheckTimeline.Line l = timeline.getLines().get(row);
        selectedLine = l;
        DefaultMutableTreeNode n = treeNodeOf(l);
        syncing = true;
        try {
            if (n != null) {
                TreePath p = new TreePath(n.getPath());
                tree.setSelectionPath(p);
                tree.scrollPathToVisible(p);
                // scrollPathToVisible also scrolls right to show the whole (wide) label: keep the tree left-aligned
                treeScroll.getHorizontalScrollBar().setValue(0);
            } else {
                tree.clearSelection();
            }
        } finally { syncing = false; }
        showSelection();
    }

    /** Tree node of a line of the table (the element, or the container, in its iteration). */
    private DefaultMutableTreeNode treeNodeOf(CheckTimeline.Line l) {
        if (l.getKind() == CheckTimeline.Kind.PATH) return root;
        Integer node = l.getNode();
        if (node != null && timeline.getMappingOk()) {
            DefaultMutableTreeNode n = treeNodes.get(nodeKey(node, l.getIteration()));
            if (n != null) return n;
        }
        K6Validator.Trace t = l.getTrace();
        return t == null ? null : findTreeNode(root, t.getId(), t.getIteration());
    }

    private void onTreeSelection() {
        TNode n = selectedNode();
        selectedLine = null;
        if (running && followBox.isSelected() && n != null) followBox.setSelected(false);
        if (n != null && timeline != null) {
            // last line of this element (or container) in this iteration
            int row = -1;
            if (n.src == null) row = 0;
            else if (n.nodeId != null && timeline.getMappingOk()) {
                List<CheckTimeline.Line> ls = timeline.linesOf(n.nodeId, n.iteration);
                // a loop: the round in error if there is one (the tree shows the worst round), else the last one
                for (CheckTimeline.Line l : ls) if (l.getState() == CheckTimeline.State.KO || l.getState() == CheckTimeline.State.INTERRUPTED) { row = l.getIndex(); break; }
                if (row < 0 && !ls.isEmpty()) row = ls.get(ls.size() - 1).getIndex();
            }
            if (row < 0 && n.reqId >= 0) {
                K6Validator.Trace t = traceOf(n);
                if (t != null) for (CheckTimeline.Line l : timeline.getLines()) if (l.getTrace() == t) row = l.getIndex();
            }
            syncing = true;
            try {
                if (row >= 0 && row < table.getRowCount()) {
                    table.setRowSelectionInterval(row, row);
                    table.scrollRectToVisible(table.getCellRect(row, 0, true));
                    selectedLine = timeline.getLines().get(row);
                } else table.clearSelection();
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

    private DefaultMutableTreeNode selectedTreeNode() {
        TreePath p = tree.getSelectionPath();
        return p == null ? null : (DefaultMutableTreeNode) p.getLastPathComponent();
    }

    /** « 12 % », « ? » (replayed body cut), « — » (binary, nothing recorded). */
    private static String diffText(double d) {
        if (d == ResponseDiff.UNKNOWN) return "?";
        if (d < 0) return "—";
        return String.format(Locale.ROOT, "%.0f %%", d * 100);
    }

    /** « tour 2 » (or « tour 2 de la boucle, tour 1 de la boucle englobante ») from a loop key "n:1,m:0". */
    private String roundText(String loopKey) {
        StringBuilder sb = new StringBuilder();
        String[] parts = loopKey.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            int c = parts[i].indexOf(':');
            if (c < 0) continue;
            String name = null;
            try {
                int node = Integer.parseInt(parts[i].substring(0, c));
                SourceNode src = timeline == null ? null : timeline.sourceOf(node);
                name = src == null ? null : src.getName();
                sb.append(sb.length() == 0 ? "" : ", ").append("tour ").append(Integer.parseInt(parts[i].substring(c + 1)) + 1)
                        .append(name == null ? "" : " de « " + name + " »");
            } catch (NumberFormatException ignored) { }
        }
        return sb.toString();
    }

    private void showSelectionInK6Tab() {
        TNode n = selectedNode();
        if (n != null && n.src != null) host.showInK6Tab(userPath, n.src.getStartLine(), n.src.getEndLine());
    }

    private void showSelection() {
        TNode n = selectedNode();
        if (n == null) {
            details.setText(summaryHtml(root));
            details.setCaretPosition(0);
            clearRequestTabs("Sélectionnez une requête dans l'arbre ou le tableau.");
            varsModel.set(Collections.emptyList(), null);
            return;
        }
        if (n.src != null) codeView.highlightLines(n.src.getStartLine(), n.src.getEndLine());
        DefaultMutableTreeNode tn = (DefaultMutableTreeNode) tree.getSelectionPath().getLastPathComponent();
        if (n.reqId < 0) {
            details.setText(n.src != null && n.src.getChildren().isEmpty() && selectedLine != null ? elementHtml(n, selectedLine) : summaryHtml(tn));
            details.setCaretPosition(0);
            clearRequestTabs("Sélectionnez une requête pour voir la requête envoyée et la réponse.");
            varsModel.set(Collections.emptyList(), null);
            return;
        }
        Request req = isSap(n.reqId) ? null : n.reqId < requests.size() ? requests.get(n.reqId) : null;
        // the exact occurrence chosen in the table (a request of a loop has one line per round), else the last one
        K6Validator.Trace t = selectedLine != null && selectedLine.getTrace() != null && selectedLine.getTrace().getId() == n.reqId
                ? selectedLine.getTrace() : traceOf(n);
        details.setText(requestHtml(n, req, t));
        details.setCaretPosition(0);
        showRequest(req, t);
        showResponse(req, t);
        varsModel.set(t != null ? t.getVars() : null, req);
    }

    /** Details of an element that is not a request (script, delay, SQL, Kafka…), from its line in the chronology. */
    private String elementHtml(TNode n, CheckTimeline.Line l) {
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px;margin:6px'>");
        h.append("<b style='font-size:12px'>").append(esc(n.label)).append("</b><br>");
        switch (l.getState()) {
            case OK: h.append("<font color='#2e9650'><b>✔ Joué sans erreur</b></font>"); break;
            case KO: h.append("<font color='#c62828'><b>✖ En erreur</b></font>"); break;
            case RUNNING: h.append("<font color='#1e6ec8'><b>● En cours</b></font>"); break;
            case INTERRUPTED: h.append("<font color='#b26a00'><b>! Interrompu</b></font>"); break;
            case STOPPED: h.append("<font color='#b26a00'><b>■ Arrêté</b></font>"); break;
            case NOT_CONVERTED: h.append("<font color='#6e6e6e'><b>– Non converti en k6</b></font>"); break;
            default: h.append("<font color='#6e6e6e'>").append(esc(String.valueOf(l.getState()))).append("</font>");
        }
        h.append("<table cellpadding='3'>");
        if (n.src.getDetail() != null) row(h, "Élément", esc(n.src.getKind() + " · " + n.src.getDetail()));
        if (l.getMessage() != null) row(h, "Message", "<font color='#c62828'>" + esc(l.getMessage()) + "</font>");
        if (l.getDurationMs() >= 0) row(h, "Durée", l.getDurationMs() + " ms");
        if (l.getWaitMs() > 0) row(h, "Attente calculée", l.getWaitMs() + " ms (non jouée, comme le Check User Path de NeoLoad)");
        else if (l.getPlannedWaitMs() > 0) row(h, "Attente prévue", l.getPlannedWaitMs() + " ms");
        row(h, "Itération", iterationText(l));
        row(h, "Code k6", "lignes " + n.src.getStartLine() + "–" + n.src.getEndLine() + " (onglet « Code k6 »)");
        return h.append("</table></body></html>").toString();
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
        if (t == root && timeline != null) return pathSummaryHtml();
        TNode n = (TNode) t.getUserObject();
        int[] c = new int[8];
        countStatuses(t, c);
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px;margin:6px'>");
        h.append("<b style='font-size:12px'>").append(esc(n.label)).append("</b>");
        Status s = statusOf.getOrDefault(t, Status.NONE);
        if (s == Status.KO) h.append(" &nbsp;<font color='#c62828'><b>✖ à revoir</b></font>");
        if (s == Status.OK) h.append(" &nbsp;<font color='#2e9650'><b>✔ conforme</b></font>");
        if (s == Status.RUNNING) h.append(" &nbsp;<font color='#1e6ec8'><b>● en cours</b></font>");
        if (s == Status.INTERRUPTED) h.append(" &nbsp;<font color='#b26a00'><b>! interrompu</b></font>");
        h.append("<table cellpadding='3'>");
        row(h, "Requêtes", String.valueOf(c[0]));
        if (timeline != null) {
            row(h, "Conformes", String.valueOf(c[1]));
            row(h, "À revoir", c[2] == 0 ? "0" : "<font color='#c62828'><b>" + c[2] + "</b></font>");
            if (c[3] > 0) row(h, "Ignorées (statiques)", String.valueOf(c[3]));
            if (c[4] > 0) row(h, "Non jouées (branche non exécutée…)", String.valueOf(c[4]));
            if (c[5] > 0) row(h, "Non jouées après une erreur", "<font color='#b26a00'><b>" + c[5] + "</b></font>");
            if (c[7] > 0) row(h, "Non jouées (vérification arrêtée)", String.valueOf(c[7]));
            if (c[6] > 0) row(h, "En attente", String.valueOf(c[6]));
        }
        // the container's own line: duration, branch taken, rounds, message
        if (n.nodeId != null && timeline != null && timeline.getMappingOk()) {
            List<CheckTimeline.Line> ls = timeline.linesOf(n.nodeId, n.iteration);
            if (!ls.isEmpty()) {
                CheckTimeline.Line l = ls.get(ls.size() - 1);
                if (l.getDurationMs() >= 0) row(h, "Durée", l.getDurationMs() + " ms");
                if (l.getRounds() != null) row(h, "Tours joués", String.valueOf(l.getRounds()));
                if (l.getBranch() != null) row(h, "Branche jouée", esc(branchText(l.getBranch())));
                if (l.getMessage() != null) row(h, "Message", "<font color='#c62828'>" + esc(l.getMessage()) + "</font>");
            }
        }
        if (n.src != null) row(h, "Code k6", "lignes " + n.src.getStartLine() + "–" + n.src.getEndLine());
        if (timeline == null) h.append("</table><p><font color='#6e6e6e'>Cliquez « Lancer » pour jouer le script k6 du parcours.</font></p>");
        else h.append("</table>");
        return h.append("</body></html>").toString();
    }

    /** Summary of the User Path, like the « Détails » tab of NeoLoad's « Valider un Parcours Utilisateur ». */
    private String pathSummaryHtml() {
        CheckTimeline.Summary s = timeline.summary(shownIterations);
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px;margin:6px'><table cellpadding='3'>");
        row(h, "Parcours Utilisateur", esc(userPath));
        row(h, "État", running ? "<font color='#1e6ec8'>● en cours (" + esc(phase == null ? "préparation" : phaseText(phase))
                + (s.getIterationsStarted() > 0 ? ", itération " + s.getIterationsStarted() + " / " + shownIterations : "") + ")</font>"
                : "<font color='" + hex(verdict.getForeground()) + "'>" + esc(verdict.getText().replaceAll("<[^>]+>", " ")) + "</font>");
        row(h, "Nombre de Pages", s.getPagesPlayed() + (s.getPages() > 0 ? " jouée(s) sur " + s.getPages() : ""));
        row(h, "Nombre de Requêtes", s.getPlayedRequests() + " jouée(s) sur " + s.getExpectedRequests()
                + (s.getSkippedRequests() > 0 ? " · " + s.getSkippedRequests() + " ignorée(s)" : "")
                + (s.getNotPlayedNeutral() > 0 ? " · " + s.getNotPlayedNeutral() + " élément(s) non joué(s) (branches non exécutées)" : ""));
        if (s.getSapActions() > 0) row(h, "Actions SAP GUI", s.getSapActions() + (s.getSapKo() > 0 ? " · <font color='#c62828'>" + s.getSapKo() + " en erreur</font>" : ""));
        if (s.getJsSteps() > 0) row(h, "Scripts JavaScript", s.getJsSteps() + (s.getJsKo() > 0 ? " · <font color='#c62828'>" + s.getJsKo() + " en erreur</font>" : ""));
        row(h, "Données reçues", String.format(Locale.ROOT, "%.1f Ko", s.getBytes() / 1024.0));
        row(h, "Temps d'exécution", hms(s.getExecutionMs()) + (s.getWaitNotPlayedMs() > 0
                ? " <font color='#6e6e6e'>(inclut " + hms(s.getWaitNotPlayedMs()) + " de temps d'attente calculés, non joués durant la validation)</font>"
                : options.playThinkTimes ? " <font color='#6e6e6e'>(temps d'attente joués)</font>" : ""));
        int errors = s.getErrors() + (s.getFailedAssertions() == 0 && result != null ? result.getFailedChecks() : 0);
        row(h, "Nombre d'erreurs", errors == 0 ? "0" : "<font color='#c62828'><b>" + errors + "</b></font>");
        if (s.getFailedAssertions() > 0) row(h, "Assertions en échec", "<font color='#c62828'>" + s.getFailedAssertions() + "</font>");
        if (result != null && s.getFailedAssertions() == 0 && result.getFailedChecks() > 0) row(h, "Checks k6 en échec", failedChecksHtml(result));
        if (!s.getExceptions().isEmpty()) row(h, "Exceptions", "<font color='#c62828'>" + esc(String.join("\n", s.getExceptions())).replace("\n", "<br>") + "</font>");
        if (timeline != null && !timeline.getMappingOk()) row(h, "Attention", "<font color='#b26a00'>le script joué ne correspond pas à l'arbre affiché "
                + "(projet modifié depuis la conversion ?) : relancez après avoir enregistré le projet.</font>");
        if (result != null) {
            row(h, "Itérations", String.valueOf(shownIterations));
            row(h, "Durée totale", String.format(Locale.ROOT, "%.1f s (export, k6 inspect, k6 run)", result.getDurationMs() / 1000.0));
            if (!result.getCommand().isEmpty()) row(h, "Commande", "<code>" + esc(String.join(" ", result.getCommand())) + "</code>");
        }
        h.append("</table>");
        if (running) h.append("<p><font color='#6e6e6e'>Valeurs provisoires : la vérification est en cours.</font></p>");
        return h.append("</body></html>").toString();
    }

    private static String failedChecksHtml(K6Validator.Result r) {
        StringBuilder sb = new StringBuilder();
        for (K6Validator.CheckResult c : r.getChecks()) {
            if (c.getFails() == 0) continue;
            sb.append(sb.length() == 0 ? "" : "<br>").append("<font color='#c62828'>").append(esc(c.getName())).append("</font>")
                    .append(c.getGroup().isEmpty() ? "" : " <font color='#8a8a8a'>(" + esc(c.getGroup()) + ")</font>")
                    .append(" : ").append(c.getFails()).append(" échec(s)");
        }
        return sb.toString();
    }

    private static String hms(long ms) {
        ms = Math.max(0, ms);
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3_600_000, (ms / 60_000) % 60, (ms / 1000) % 60, ms % 1000);
    }

    private static String hex(Color c) { return String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue()); }

    private static String branchText(String br) {
        switch (br) {
            case "then": return "alors (condition vraie)";
            case "else": return "sinon (condition fausse)";
            case "catch": return "catch (une exception a été attrapée)";
            case "-1": return "défaut (Switch)";
            default:
                try { return "cas " + (Integer.parseInt(br) + 1) + " (Switch)"; } catch (NumberFormatException e) { return br; }
        }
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
                case INTERRUPTED: c[5]++; break;
                case STOPPED: c[7]++; break;
                case PENDING: case RUNNING: c[6]++; break;
                default: break;
            }
        }
        for (int i = 0; i < t.getChildCount(); i++) countStatuses((DefaultMutableTreeNode) t.getChildAt(i), c);
    }

    /** « Init », « End » or the iteration number of a line (from its section). */
    private String iterationText(CheckTimeline.Line l) {
        if (l.getKind() == CheckTimeline.Kind.PATH) return "";
        CheckTimeline.Line p = l;
        while (p != null && p.getKind() != CheckTimeline.Kind.SECTION) p = p.getParent();
        if (p != null && p.getNode() != null && p.getNode() == -1) return "Init";
        if (l.getIteration() < 0) return "End";
        return String.valueOf(l.getIteration() + 1);
    }

    private String requestHtml(TNode n, Request req, K6Validator.Trace t) {
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px;margin:6px'>");
        h.append("<b style='font-size:12px'>").append(esc(n.label)).append("</b><br>");
        if (t == null) {
            Status st = statusOf.getOrDefault(selectedTreeNode(), Status.NONE);
            h.append(timeline == null ? "<font color='#6e6e6e'>Pas encore vérifiée.</font>"
                    : st == Status.PENDING || st == Status.RUNNING ? "<font color='#1e6ec8'>En attente : la vérification est en cours.</font>"
                    : st == Status.INTERRUPTED ? "<font color='#b26a00'><b>! Non jouée</b> : l'itération a été interrompue avant (exception, délai maximal ou erreur k6).</font>"
                    : st == Status.STOPPED ? "<font color='#b26a00'>Non jouée : vérification arrêtée.</font>"
                    : "<font color='#6e6e6e'>Non jouée pendant cette vérification (branche non exécutée, itération non atteinte…).</font>");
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
            for (K6Validator.AssertionResult a : t.getAssertions()) if (!a.getOk()) h.append("<li>Assertion « ").append(esc(a.getName()))
                    .append(" » en échec").append(a.getError() != null ? " : " + esc(a.getError()) : "").append("</li>");
            if (t.getException() != null) h.append("<li>Exception après la réponse (extracteur, décodeur…) : ").append(esc(t.getException()))
                    .append(" — l'itération s'est arrêtée là</li>");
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
            row(h, "Itération", t.getIteration() < 0 ? "End" : "init".equals(containerOf.get(t.getId())) ? "Init (1re itération)" : String.valueOf(t.getIteration() + 1));
        } else if (t != null && !t.getSkipped()) {
            row(h, "URL jouée", esc(t.getUrl()));
            row(h, "Statut k6 / enregistré", t.getStatus() + " / " + (t.getRecordedStatus() == null ? "—" : t.getRecordedStatus()));
            row(h, "Durée", String.format(Locale.ROOT, "%.0f ms", t.getDurationMs())
                    + (t.getTimings().size() >= 3 && t.getTotalWithConnectMs() > t.getDurationMs() + 0.5
                    ? String.format(Locale.ROOT, " (%.0f ms avec connexion et TLS)", t.getTotalWithConnectMs()) : ""));
            row(h, "Taille de la réponse", t.getResponseSize() + " caractère(s)");
            if (!t.getAssertions().isEmpty()) {
                StringBuilder a = new StringBuilder();
                for (K6Validator.AssertionResult x : t.getAssertions()) a.append(a.length() == 0 ? "" : "<br>")
                        .append(x.getOk() ? "<font color='#2e9650'>✔</font> " : "<font color='#c62828'>✖</font> ").append(esc(x.getName()));
                row(h, "Assertions", a.toString());
            }
            Double d = diffs.get(t);
            if (d != null) row(h, "Différence", diffText(d) + " <font color='#6e6e6e'>(réponse rejouée comparée à la réponse enregistrée, hors verdict)</font>");
            if (t.getLoopKey() != null && !t.getLoopKey().isEmpty()) row(h, "Tour de boucle", esc(roundText(t.getLoopKey())));
            row(h, "Itération", t.getIteration() < 0 ? "End" : "init".equals(containerOf.get(t.getId())) ? "Init (1re itération)" : String.valueOf(t.getIteration() + 1));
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
                case PENDING: g.setColor(new Color(185, 185, 185)); g.setStroke(new BasicStroke(1.2f)); g.drawOval(2, 2, 10, 10);
                    g.drawLine(7, 7, 7, 4); g.drawLine(7, 7, 9, 8); break;
                case RUNNING: g.setColor(RUNNING_BLUE); g.fillOval(3, 3, 8, 8); break;
                case INTERRUPTED: g.setColor(STOPPED_ORANGE); g.drawLine(7, 2, 7, 8); g.fillOval(6, 10, 3, 3); break;
                case STOPPED: g.setColor(STOPPED_ORANGE); g.fillRect(3, 3, 8, 8); break;
                default: g.setColor(new Color(190, 190, 190)); g.fillOval(5, 5, 4, 4); break;
            }
            g.dispose();
            return new ImageIcon(img);
        });
    }

    private static final Icon[] SPINNER = new Icon[8];

    /** « En cours » icon: a blue arc turning with the refresh Timer. */
    private Icon runningIcon() {
        int f = Math.floorMod(spinner, SPINNER.length);
        if (SPINNER[f] == null) {
            BufferedImage img = new BufferedImage(14, 14, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(200, 220, 245));
            g.setStroke(new BasicStroke(2.2f));
            g.drawOval(2, 2, 10, 10);
            g.setColor(RUNNING_BLUE);
            g.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.drawArc(2, 2, 10, 10, 90 - f * 45, -120);
            g.dispose();
            SPINNER[f] = new ImageIcon(img);
        }
        return SPINNER[f];
    }

    private static Icon stopIcon() {
        BufferedImage img = new BufferedImage(14, 14, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(KO);
        g.fillRoundRect(3, 3, 9, 9, 2, 2);
        g.dispose();
        return new ImageIcon(img);
    }

    /** Icon of the element of a line (same icons as the K6 tab), cached per source node. */
    private final Map<SourceNode, Icon> nodeIcons = new IdentityHashMap<>();

    private Icon nodeIcon(CheckTimeline.Line l) {
        if (l.getKind() == CheckTimeline.Kind.PATH) return NeoLoadGuiInjector.loadK6Icon(OK);
        SourceNode src = l.getSource();
        if (src == null) return null;
        return nodeIcons.computeIfAbsent(src, K6LivePanel.NodeIcons::create);
    }

    /** Indentation + icon in the « Action » column (the table shows the nesting like NeoLoad's). */
    private static final class IndentIcon implements Icon {
        private final int indent;
        private final Icon icon;
        IndentIcon(int indent, Icon icon) { this.indent = indent; this.icon = icon; }
        public void paintIcon(Component c, Graphics g, int x, int y) { if (icon != null) icon.paintIcon(c, g, x + indent, y); }
        public int getIconWidth() { return indent + (icon == null ? 0 : icon.getIconWidth()); }
        public int getIconHeight() { return icon == null ? 16 : icon.getIconHeight(); }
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
            setToolTipText(statusTip(s));
            if (n.reqId >= 0) {
                setIcon(s == Status.RUNNING ? runningIcon() : statusIcon(s));
                String method = methodOf(n.reqId);
                String color = sel ? null : s == Status.KO ? "#c62828" : s == Status.INTERRUPTED || s == Status.STOPPED ? "#b26a00"
                        : s == Status.RUNNING ? "#1e6ec8" : s == Status.SKIPPED || s == Status.NOT_PLAYED || s == Status.PENDING ? "#8a8a8a" : null;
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
                setIcon(s == Status.RUNNING ? runningIcon() : statusIcon(Status.NONE));
                setText("<html><font color='#8a8a8a'>" + esc(n.label) + (n.src.getDetail() != null ? " " + esc(n.src.getDetail()) : "") + "</font></html>");
            } else if (n.src != null && t.getModel().isLeaf(value)) {
                // script, SQL, Kafka, other element
                setIcon(new CompositeIcon(elementIcon(n.src), s == Status.RUNNING ? runningIcon() : statusIcon(s)));
                String color = sel ? null : s == Status.KO ? "#c62828" : s == Status.INTERRUPTED || s == Status.STOPPED ? "#b26a00"
                        : s == Status.RUNNING ? "#1e6ec8" : s == Status.NOT_PLAYED || s == Status.PENDING ? "#8a8a8a" : null;
                setText(color == null ? n.label : "<html><font color='" + color + "'>" + esc(n.label) + "</font></html>");
            } else {
                String color = sel ? null : s == Status.KO ? "#c62828" : s == Status.INTERRUPTED ? "#b26a00" : s == Status.RUNNING ? "#1e6ec8" : null;
                setText(color == null ? n.label : "<html><font color='" + color + "'>" + esc(n.label) + "</font></html>");
                if (s == Status.KO || s == Status.OK || s == Status.INTERRUPTED || s == Status.STOPPED) setIcon(new CompositeIcon(getIcon(), statusIcon(s)));
                else if (s == Status.RUNNING) setIcon(new CompositeIcon(getIcon(), runningIcon()));
            }
            return this;
        }
    }

    private Icon elementIcon(SourceNode src) {
        return nodeIcons.computeIfAbsent(src, K6LivePanel.NodeIcons::create);
    }

    private static String statusTip(Status s) {
        switch (s) {
            case PENDING: return "En attente : pas encore joué";
            case RUNNING: return "En cours";
            case NOT_PLAYED: return "Non joué (branche non exécutée, boucle sans tour, return…)";
            case INTERRUPTED: return "Non joué ou interrompu à cause d'une erreur (exception, délai maximal, erreur k6)";
            case STOPPED: return "Vérification arrêtée avant cet élément";
            default: return null;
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

    /**
     * The table: one row per line of the chronology (User Path, sections, containers, pages, loop rounds, elements),
     * read from the timeline. Rows are announced as the Timer applies the events ([grow]), never removed during a run.
     */
    private final class LinesModel extends AbstractTableModel {
        private final String[] cols = {"", "Date", "Action", "Code de réponse", "Enregistré", "Assertions", "Différence", "Durée (ms)", "Itération"};
        private int shown;

        void reset() {
            shown = 0;
            fireTableDataChanged();
        }

        void grow(int total) {
            if (total <= shown) return;
            int from = shown;
            shown = total;
            fireTableRowsInserted(from, total - 1);
        }

        CheckTimeline.Line line(int r) { return timeline == null || r >= timeline.getLines().size() ? null : timeline.getLines().get(r); }

        @Override public int getRowCount() { return timeline == null ? 0 : Math.min(shown, timeline.getLines().size()); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }

        @Override public Object getValueAt(int r, int c) {
            CheckTimeline.Line l = line(r);
            if (l == null) return "";
            K6Validator.Trace t = l.getTrace();
            switch (c) {
                case 0: return "";
                case 1: return l.getStart() <= 0 || timeline.getFirstStart() <= 0 ? "" : hms(l.getStart() - timeline.getFirstStart());
                case 2: return actionText(l);
                case 3: return codeText(l);
                case 4: return t == null || t.getRecordedStatus() == null ? "" : String.valueOf(t.getRecordedStatus());
                case 5: {
                    if (t == null || t.getAssertions().isEmpty()) return "";
                    long ko = t.getAssertions().stream().filter(a -> !a.getOk()).count();
                    return ko == 0 ? "✔ " + t.getAssertions().size() : "✖ " + ko + "/" + t.getAssertions().size();
                }
                case 6: {
                    Double d = t == null ? null : diffs.get(t);
                    return d == null ? "" : diffText(d);
                }
                case 7: {
                    if (t != null && !t.getSkipped() && t.getDurationMs() > 0) return String.format(Locale.ROOT, "%.0f", t.getDurationMs());
                    if (t != null && t.getSkipped()) return "";
                    if (l.getState() == CheckTimeline.State.RUNNING && running) return String.valueOf(Math.max(0, System.currentTimeMillis() - l.getStart()));
                    return l.getDurationMs() >= 0 ? String.valueOf(l.getDurationMs()) : "";
                }
                default: return iterationText(l);
            }
        }

        String tooltip(int r, int c) {
            CheckTimeline.Line l = line(r);
            if (l == null) return null;
            K6Validator.Trace t = l.getTrace();
            if (c == 5 && t != null && !t.getAssertions().isEmpty()) {
                StringBuilder sb = new StringBuilder("<html>");
                for (K6Validator.AssertionResult a : t.getAssertions()) sb.append(a.getOk() ? "✔ " : "<font color='#c62828'>✖ ")
                        .append(esc(a.getName())).append(a.getError() != null ? " : " + esc(a.getError()) : "").append(a.getOk() ? "" : "</font>").append("<br>");
                return sb.append("</html>").toString();
            }
            if (c == 6 && t != null && diffs.get(t) != null) {
                double d = diffs.get(t);
                return d == ResponseDiff.UNKNOWN ? "Corps rejoué tronqué (limite des options) : différence inconnue"
                        : d < 0 ? "Pas de comparaison : réponse binaire ou aucune réponse enregistrée"
                        : "Part des caractères qui diffèrent entre la réponse rejouée et la réponse enregistrée (hors verdict)";
            }
            if (c == 4 && t != null && t.getRecordedStatus() != null && !t.getSkipped() && t.getStatus() != t.getRecordedStatus())
                return "Statut " + t.getStatus() + " alors que NeoLoad a enregistré " + t.getRecordedStatus();
            if (l.getMessage() != null) return l.getMessage();
            if (t != null && !t.getSkipped() && !t.ok(options.compareRecorded)) {
                if (t.getError() != null) return "Erreur k6 : " + t.getError();
                for (K6Validator.TraceVar v : t.getVars()) if (!v.getFound()) return "Variable " + v.getName() + " non trouvée";
            }
            return c == 2 && l.getSource() != null && l.getSource().getDetail() != null ? l.getSource().getDetail() : null;
        }
    }

    /** « Action » column: name of the element, with its method for a request and the branch / rounds of a container. */
    private String actionText(CheckTimeline.Line l) {
        K6Validator.Trace t = l.getTrace();
        switch (l.getKind()) {
            case PATH: return userPath;
            case REQUEST: {
                String method = t != null && !t.getSkipped() && !t.getMethod().isEmpty() ? t.getMethod()
                        : l.getSource() != null ? K6LivePanel.NodeIcons.method(l.getSource()) : t != null ? methodOf(t.getId()) : "";
                return method + "  " + l.getLabel();
            }
            case SAP: return "SAP  " + l.getLabel();
            case LOOP: return l.getLabel() + (l.getRounds() != null ? "  (" + l.getRounds() + " tour" + (l.getRounds() > 1 ? "s" : "") + ")" : "");
            case CONDITION: return l.getLabel() + (l.getBranch() != null ? "  → " + branchText(l.getBranch()) : "");
            case DELAY: return l.getLabel() + (l.getSource() != null && l.getSource().getDetail() != null ? "  " + l.getSource().getDetail() : "");
            default: return l.getLabel();
        }
    }

    /** « Code de réponse » column: HTTP status, OK / erreur, JS-OK / JS-KO, ignorée, « … » while running. */
    private String codeText(CheckTimeline.Line l) {
        K6Validator.Trace t = l.getTrace();
        CheckTimeline.State st = l.getState();
        switch (l.getKind()) {
            case REQUEST:
                if (t == null) return st == CheckTimeline.State.RUNNING ? "…" : st == CheckTimeline.State.STOPPED ? "arrêtée" : "—";
                if (t.getSkipped()) return "ignorée";
                return t.getStatus() == 0 ? "erreur" : String.valueOf(t.getStatus());
            case SAP:
                if (t == null) return st == CheckTimeline.State.RUNNING ? "…" : "—";
                return t.getError() == null ? "OK" : "erreur";
            case JS:
                return st == CheckTimeline.State.RUNNING ? "…" : st == CheckTimeline.State.KO ? "JS-KO" : st == CheckTimeline.State.OK ? "JS-OK" : "";
            case DELAY:
                return st == CheckTimeline.State.RUNNING ? "…" : options.playThinkTimes ? "" : "non joué";
            case OTHER:
                return st == CheckTimeline.State.RUNNING ? "…" : st == CheckTimeline.State.KO ? "erreur"
                        : st == CheckTimeline.State.NOT_CONVERTED ? "non converti" : st == CheckTimeline.State.OK ? "OK" : "";
            default:
                return "";
        }
    }

    private static Status toStatus(CheckTimeline.State s, boolean koInside) {
        switch (s) {
            case RUNNING: return koInside ? Status.KO : Status.RUNNING;
            case OK: return Status.OK;
            case KO: return Status.KO;
            case SKIPPED: return Status.SKIPPED;
            case INTERRUPTED: return Status.INTERRUPTED;
            case STOPPED: return Status.STOPPED;
            default: return Status.NOT_PLAYED;
        }
    }

    private static final Color CONTAINER_BG = new Color(247, 247, 247);
    private static final Color KO_BG = new Color(255, 242, 242);
    private static final Color RUNNING_BG = new Color(234, 243, 255);
    private static final Color INTERRUPTED_BG = new Color(255, 246, 230);

    private final class LineRenderer extends DefaultTableCellRenderer {
        private final Font plain = table.getFont();
        private final Font bold = plain.deriveFont(Font.BOLD);

        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean sel, boolean focus, int row, int col) {
            super.getTableCellRendererComponent(t, value, sel, focus, row, col);
            CheckTimeline.Line l = linesModel.line(row);
            if (l == null) return this;
            boolean container = l.getTrace() == null && l.getKind() != CheckTimeline.Kind.JS && l.getKind() != CheckTimeline.Kind.DELAY
                    && l.getKind() != CheckTimeline.Kind.OTHER && l.getKind() != CheckTimeline.Kind.REQUEST && l.getKind() != CheckTimeline.Kind.SAP;
            Status s = toStatus(l.getState(), l.getKoInside() && container);
            setFont(container && col == 2 ? bold : plain);
            setToolTipText(null);
            if (col == 0) setIcon(s == Status.RUNNING ? runningIcon() : statusIcon(s));
            else if (col == 2) setIcon(new IndentIcon(Math.max(0, l.getDepth()) * 14, nodeIcon(l)));
            else setIcon(null);
            setHorizontalAlignment(col == 0 ? CENTER : col == 3 || col == 4 || col == 6 || col == 7 ? RIGHT : col == 5 ? CENTER : LEFT);
            if (!sel) {
                Color fg = s == Status.KO ? KO : s == Status.INTERRUPTED || s == Status.STOPPED ? STOPPED_ORANGE : s == Status.RUNNING ? RUNNING_BLUE
                        : s == Status.SKIPPED || l.getKind() == CheckTimeline.Kind.DELAY ? MUTED : new Color(30, 30, 30);
                Color bg = s == Status.KO && !container ? KO_BG : s == Status.RUNNING && !container ? RUNNING_BG
                        : s == Status.INTERRUPTED && !container ? INTERRUPTED_BG : container ? CONTAINER_BG : t.getBackground();
                K6Validator.Trace tr = l.getTrace();
                if (col == 4 && tr != null && tr.getRecordedStatus() != null && !tr.getSkipped() && tr.getStatus() != tr.getRecordedStatus()) bg = new Color(255, 236, 200);
                if (col == 5 && tr != null && tr.getAssertions().stream().anyMatch(a -> !a.getOk())) fg = KO;
                if (col == 6 && tr != null) {
                    Double d = diffs.get(tr);
                    if (d != null && d >= 0.3) bg = new Color(255, 236, 200);
                }
                setForeground(fg);
                setBackground(bg);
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

package com.neotys.k6.gui;

import com.neotys.k6.converter.LiveConverter;
import com.neotys.k6.generator.SourceNode;

import javax.swing.*;
import javax.swing.text.StyledDocument;
import javax.swing.tree.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.List;

/**
 * The "K6" Runtime tab: converts the selected NeoLoad scenario (populations, duration policy,
 * load variation policy, start/stop delays, SLA) into a runnable k6 scenario file
 * (`options` with one k6 scenario per population + exec functions calling the User Path
 * scripts). Selecting a population or a policy in the tree highlights its k6 code; the
 * scenario / population selected in NeoLoad's Runtime view is mirrored here.
 */
class K6ScenarioPanel extends JPanel {

    private static final Color ACCENT = new Color(255, 103, 29);
    private static final Color POPULATION_TINT = new Color(96, 125, 139);

    private final LiveConverter converter = new LiveConverter();
    private volatile LiveConverter.LoadedProject loaded;
    private volatile String projectDir;
    private volatile LiveConverter.LiveScenario current;
    private int generation;
    private boolean syncing;
    private boolean working;
    private List<String> pendingSelection = Collections.emptyList();
    private String pendingScenario;
    private List<String> pendingNativeNames = Collections.emptyList();

    private final JComboBox<String> scenarioCombo = new JComboBox<>();
    private final JLabel projectLabel = new JLabel();
    private final JLabel statusLabel = new JLabel(" ");
    private final JButton refreshButton = new JButton("Actualiser");
    private final JButton copyButton = new JButton("Copier");
    private final JButton saveButton = new JButton("Enregistrer…");
    private final DefaultMutableTreeNode rootNode = new DefaultMutableTreeNode("root");
    private final DefaultTreeModel treeModel = new DefaultTreeModel(rootNode);
    private final JTree tree = new JTree(treeModel);
    private JScrollPane treeScroll;
    private final JsCodeView code = new JsCodeView();
    private final JTextArea warningsArea = new JTextArea();
    /** Generic explanation of the selected element's k6 concept, with documentation links. */
    private final JEditorPane docPane = new JEditorPane();
    private final javax.swing.Timer watchTimer;

    K6ScenarioPanel() {
        super(new BorderLayout());
        setBackground(Color.WHITE);

        JPanel toolbar = new JPanel(new BorderLayout());
        toolbar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(220, 220, 220)),
                BorderFactory.createEmptyBorder(6, 10, 6, 10)));
        toolbar.setBackground(new Color(250, 250, 250));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        left.setOpaque(false);
        JLabel title = new JLabel("Scénario K6", NeoLoadGuiInjector.loadK6Icon(), SwingConstants.LEFT);
        title.setFont(title.getFont().deriveFont(Font.BOLD, 13f));
        left.add(title);
        left.add(Box.createHorizontalStrut(10));
        left.add(new JLabel("Scénario NeoLoad :"));
        scenarioCombo.setPrototypeDisplayValue("Un nom de scénario assez long pour le combo");
        scenarioCombo.addActionListener(e -> { if (!syncing) convertSelected(); });
        left.add(scenarioCombo);
        refreshButton.setToolTipText("Recharger le projet depuis le disque et reconvertir");
        refreshButton.addActionListener(e -> reload(true));
        left.add(refreshButton);
        copyButton.setToolTipText("Copier le fichier de scénario k6 dans le presse-papiers");
        copyButton.addActionListener(e -> copyScript());
        left.add(copyButton);
        saveButton.setToolTipText("Enregistrer le fichier de scénario k6 (.js) — à placer dans scenarios/ à côté de scripts/");
        saveButton.addActionListener(e -> saveScript());
        left.add(saveButton);
        toolbar.add(left, BorderLayout.WEST);

        JPanel statusRow = new JPanel(new BorderLayout(8, 0));
        statusRow.setOpaque(false);
        statusRow.setBorder(BorderFactory.createEmptyBorder(4, 2, 0, 2));
        statusLabel.setForeground(new Color(90, 90, 90));
        statusLabel.setFont(statusLabel.getFont().deriveFont(11f));
        statusRow.add(statusLabel, BorderLayout.CENTER);
        projectLabel.setForeground(new Color(140, 140, 140));
        projectLabel.setFont(projectLabel.getFont().deriveFont(11f));
        statusRow.add(projectLabel, BorderLayout.EAST);
        toolbar.add(statusRow, BorderLayout.SOUTH);
        add(toolbar, BorderLayout.NORTH);

        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.setCellRenderer(new K6LivePanel.NodeRenderer());
        tree.setRowHeight(0);
        tree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        tree.addTreeSelectionListener(e -> {
            SourceNode node = nodeAt(e.getNewLeadSelectionPath());
            explain(node);
            if (syncing) return;
            if (node != null) code.highlightLines(node.getStartLine(), node.getEndLine());
            else code.clearHighlight();
        });
        ToolTipManager.sharedInstance().registerComponent(tree);
        treeScroll = new JScrollPane(tree);
        treeScroll.setBorder(BorderFactory.createEmptyBorder());
        JPanel treePanel = titled("Scénario NeoLoad (Runtime)", treeScroll);

        code.setLineClickListener(this::selectNodeAtLine);
        warningsArea.setEditable(false);
        warningsArea.setFont(JsCodeView.monoFont().deriveFont(11f));
        warningsArea.setForeground(new Color(120, 70, 0));
        warningsArea.setBackground(new Color(255, 250, 240));
        warningsArea.setLineWrap(true);
        warningsArea.setWrapStyleWord(true);
        JScrollPane warnScroll = new JScrollPane(warningsArea);
        warnScroll.setBorder(BorderFactory.createEmptyBorder());

        docPane.setContentType("text/html");
        docPane.setEditable(false);
        docPane.setBackground(new Color(243, 247, 252));
        docPane.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
        docPane.addHyperlinkListener(ev -> {
            if (ev.getEventType() != javax.swing.event.HyperlinkEvent.EventType.ACTIVATED || ev.getURL() == null) return;
            try {
                Desktop.getDesktop().browse(ev.getURL().toURI());
            } catch (Exception ex) {
                setStatus("Impossible d'ouvrir " + ev.getURL() + " : " + ex.getMessage(), true);
            }
        });
        docPane.setText(K6Docs.toHtml(K6Docs.defaultEntry()));
        JScrollPane docScroll = new JScrollPane(docPane);
        docScroll.setBorder(BorderFactory.createEmptyBorder());
        JSplitPane bottomSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                titled("Explication k6 de l'élément surligné", docScroll), titled("Avertissements de conversion", warnScroll));
        bottomSplit.setResizeWeight(0.6);
        bottomSplit.setBorder(BorderFactory.createEmptyBorder());
        JSplitPane codeSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, titled("Fichier de scénario k6 (scenarios/…)", code), bottomSplit);
        codeSplit.setResizeWeight(0.78);
        codeSplit.setOneTouchExpandable(true);
        codeSplit.setBorder(BorderFactory.createEmptyBorder());

        JSplitPane mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, treePanel, codeSplit);
        mainSplit.setDividerLocation(360);
        mainSplit.setResizeWeight(0.0);
        mainSplit.setBorder(BorderFactory.createEmptyBorder());
        add(mainSplit, BorderLayout.CENTER);

        watchTimer = new javax.swing.Timer(3000, e -> checkProjectChanged());
        watchTimer.setRepeats(true);
        setButtonsEnabled(false);
    }

    private static JPanel titled(String text, JComponent content) {
        JPanel p = new JPanel(new BorderLayout());
        JLabel l = new JLabel(text);
        l.setFont(l.getFont().deriveFont(Font.BOLD, 11f));
        l.setForeground(new Color(100, 100, 100));
        l.setBorder(BorderFactory.createEmptyBorder(5, 8, 4, 8));
        p.add(l, BorderLayout.NORTH);
        p.add(content, BorderLayout.CENTER);
        p.setBackground(Color.WHITE);
        return p;
    }

    // =====================================================================
    // Project loading / conversion
    // =====================================================================

    void onShown(String detectedProjectDir) {
        if (detectedProjectDir != null && !detectedProjectDir.equals(projectDir)) {
            setProjectDir(detectedProjectDir);
        } else if (loaded == null && projectDir != null) {
            reload(false);
        }
        if (!watchTimer.isRunning()) watchTimer.start();
    }

    void onHidden() {
        watchTimer.stop();
    }

    void setProjectDir(String dir) {
        projectDir = dir;
        loaded = null;
        current = null;
        projectLabel.setText(dir == null ? "" : new File(dir).getName());
        projectLabel.setToolTipText(dir);
        if (dir == null) {
            setStatus("Aucun projet NeoLoad détecté", true);
            return;
        }
        reload(false);
    }

    private void reload(boolean userRequested) {
        final String dir = projectDir;
        if (dir == null) {
            setStatus("Aucun projet NeoLoad détecté", true);
            return;
        }
        final String keep = selectedScenario() != null ? selectedScenario() : pendingScenario;
        final List<String> keepSelection = currentSelectionNames();
        final int gen = ++generation;
        working = true;
        setStatus(userRequested ? "Rechargement du projet…" : "Chargement du projet…", false);
        new Thread(null, () -> {
            try {
                LiveConverter.LoadedProject lp = converter.load(Paths.get(dir));
                SwingUtilities.invokeLater(() -> {
                    if (gen != generation) return;
                    loaded = lp;
                    syncing = true;
                    try {
                        scenarioCombo.removeAllItems();
                        for (String n : lp.getScenarioNames()) scenarioCombo.addItem(n);
                        if (keep != null && lp.getScenarioNames().contains(keep)) {
                            scenarioCombo.setSelectedItem(keep);
                        } else if (scenarioCombo.getItemCount() > 0) {
                            scenarioCombo.setSelectedIndex(0);
                        }
                        if (!pendingNativeNames.isEmpty()) {
                            List<String> names = pendingNativeNames;
                            pendingNativeNames = Collections.emptyList();
                            syncFromNative(names);
                        }
                    } finally {
                        syncing = false;
                    }
                    pendingScenario = null;
                    if (!keepSelection.isEmpty() && pendingSelection.isEmpty()) pendingSelection = keepSelection;
                    setButtonsEnabled(scenarioCombo.getItemCount() > 0);
                    if (scenarioCombo.getItemCount() == 0) {
                        working = false;
                        setStatus("Aucun scénario dans ce projet (vue Runtime → Scenarios)", true);
                        showEmpty(lp.getGlobalWarnings());
                    } else {
                        convertSelected();
                    }
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("K6 runtime tab: project load failed: " + ex);
                SwingUtilities.invokeLater(() -> {
                    if (gen != generation) return;
                    working = false;
                    setStatus("Erreur de chargement : " + describe(ex), true);
                });
            }
        }, "K6-Scenario-Load", 256L * 1024 * 1024).start();
    }

    private void convertSelected() {
        final LiveConverter.LoadedProject lp = loaded;
        final String name = selectedScenario();
        if (lp == null || name == null) return;
        final int gen = ++generation;
        working = true;
        setStatus("Conversion du scénario « " + name + " »…", false);
        new Thread(null, () -> {
            try {
                LiveConverter.LiveScenario script = converter.convertScenario(lp, name);
                StyledDocument doc = JsCodeView.buildDocument(script.getContent());
                SwingUtilities.invokeLater(() -> {
                    if (gen != generation) return;
                    current = script;
                    code.setDocument(doc);
                    code.setRegions(regionsOf(script.getNodes()));
                    rebuildTree(script.getNodes());
                    showWarnings(lp.getGlobalWarnings(), script.getWarnings());
                    working = false;
                    setStatus("scenarios/" + script.getFileName() + " — " + code.lineCount() + " lignes, "
                            + script.getPopulationNames().size() + " population(s) → " + script.getPopulationNames().size() + " scénario(s) k6"
                            + (script.getWarnings().isEmpty() ? "" : ", " + script.getWarnings().size() + " avertissement(s)")
                            + "  ·  Cliquez une population ou une politique pour surligner son code ; enregistrez le projet (⌘S) pour actualiser.", false);
                    applyPendingSelection();
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("K6 runtime tab: conversion failed: " + ex + stackSummary(ex));
                SwingUtilities.invokeLater(() -> {
                    if (gen != generation) return;
                    working = false;
                    setStatus("Erreur de conversion : " + describe(ex), true);
                });
            }
        }, "K6-Scenario-Convert", 256L * 1024 * 1024).start();
    }

    /** Each population block of `options` gets its own light band so the scenarios stand out. */
    private static List<JsCodeView.Region> regionsOf(List<SourceNode> nodes) {
        List<JsCodeView.Region> out = new ArrayList<>();
        Deque<SourceNode> queue = new ArrayDeque<>(nodes);
        int i = 0;
        while (!queue.isEmpty()) {
            SourceNode n = queue.poll();
            if ("population".equals(n.getKind())) {
                Color c = i++ % 2 == 0 ? POPULATION_TINT : ACCENT;
                out.add(new JsCodeView.Region(n.getStartLine(), n.getEndLine(),
                        new Color(c.getRed(), c.getGreen(), c.getBlue(), 22), c, false,
                        "Population " + n.getName() + (n.getDetail() == null ? "" : " — " + n.getDetail())));
            }
            queue.addAll(n.getChildren());
        }
        return out;
    }

    private void checkProjectChanged() {
        final LiveConverter.LoadedProject lp = loaded;
        if (lp == null || working || !isShowing()) return;
        try {
            if (converter.signature(lp.getProjectDir()) != lp.getSignature()) {
                NeoLoadK6Agent.log("K6 runtime tab: project files changed, reloading");
                reload(true);
            }
        } catch (Exception ignored) {
        }
    }

    private void showEmpty(List<String> projectWarnings) {
        current = null;
        code.setDocument(JsCodeView.buildDocument(""));
        rebuildTree(Collections.emptyList());
        showWarnings(projectWarnings, Collections.emptyList());
    }

    private void showWarnings(List<String> projectWarnings, List<String> scriptWarnings) {
        StringBuilder sb = new StringBuilder();
        for (String w : scriptWarnings) sb.append("• ").append(w).append('\n');
        List<String> scenarioWarnings = new ArrayList<>();
        for (String w : projectWarnings) if (w.contains("scenario") || w.contains("Population") || w.contains("population")) scenarioWarnings.add(w);
        if (!scenarioWarnings.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("Projet :\n");
            for (String w : scenarioWarnings) sb.append("• ").append(w).append('\n');
        }
        if (sb.length() == 0) sb.append("Aucun avertissement. Le fichier importe les scripts des parcours (scripts/…) exportés par « Exporter vers K6… » ; lancez-le avec k6 run scenarios/<fichier>.js.");
        warningsArea.setText(sb.toString());
        warningsArea.setCaretPosition(0);
    }

    private static String stackSummary(Throwable ex) {
        StringBuilder sb = new StringBuilder();
        StackTraceElement[] st = ex.getStackTrace();
        for (int i = 0; i < Math.min(14, st.length); i++) sb.append("\n    at ").append(st[i]);
        return sb.toString();
    }

    private static String describe(Throwable ex) {
        String msg = ex.getMessage();
        return ex.getClass().getSimpleName() + (msg == null || msg.isEmpty() ? "" : " — " + msg);
    }

    private void setStatus(String text, boolean error) {
        statusLabel.setText(text);
        statusLabel.setForeground(error ? new Color(180, 30, 30) : new Color(90, 90, 90));
    }

    private void setButtonsEnabled(boolean enabled) {
        copyButton.setEnabled(enabled);
        saveButton.setEnabled(enabled);
    }

    String selectedScenario() {
        Object o = scenarioCombo.getSelectedItem();
        return o == null ? null : o.toString();
    }

    // =====================================================================
    // Tree
    // =====================================================================

    private void rebuildTree(List<SourceNode> nodes) {
        syncing = true;
        try {
            rootNode.removeAllChildren();
            for (SourceNode n : nodes) rootNode.add(toTreeNode(n));
            treeModel.reload();
            for (int i = 0; i < tree.getRowCount(); i++) tree.expandRow(i);
            code.clearHighlight();
        } finally {
            syncing = false;
        }
        explain(null);
    }

    /** Shows the generic k6 explanation of [node] (or the default one) in the documentation pane. */
    private void explain(SourceNode node) {
        K6Docs.Entry entry = node == null ? K6Docs.defaultEntry() : K6Docs.explain(node, executorOf(node));
        docPane.setText(K6Docs.toHtml(entry));
        docPane.setCaretPosition(0);
    }

    /** The executor of the population enclosing [node] (or [node] itself), read in the generated code. */
    private String executorOf(SourceNode node) {
        LiveConverter.LiveScenario script = current;
        if (script == null) return null;
        SourceNode pop = node;
        while (pop != null && !"population".equals(pop.getKind())) pop = pop.getParent();
        if (pop == null) return null;
        String[] lines = script.getContent().split("\n", -1);
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("executor:\\s*'([a-z-]+)'");
        for (int i = pop.getStartLine() - 1; i < Math.min(pop.getEndLine(), lines.length); i++) {
            java.util.regex.Matcher m = p.matcher(lines[i]);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    private static DefaultMutableTreeNode toTreeNode(SourceNode n) {
        DefaultMutableTreeNode t = new DefaultMutableTreeNode(n);
        for (SourceNode c : n.getChildren()) t.add(toTreeNode(c));
        return t;
    }

    private static SourceNode nodeAt(TreePath path) {
        if (path == null) return null;
        Object last = path.getLastPathComponent();
        if (last instanceof DefaultMutableTreeNode) {
            Object uo = ((DefaultMutableTreeNode) last).getUserObject();
            if (uo instanceof SourceNode) return (SourceNode) uo;
        }
        return null;
    }

    private void selectNodeAtLine(int line) {
        LiveConverter.LiveScenario script = current;
        if (script == null) return;
        SourceNode target = null;
        for (SourceNode root : script.getNodes()) {
            target = root.deepestAt(line);
            if (target != null) break;
        }
        if (target == null) {
            syncing = true;
            try { tree.clearSelection(); } finally { syncing = false; }
            code.clearHighlight();
            return;
        }
        selectSourceNode(target);
    }

    private void selectSourceNode(SourceNode target) {
        DefaultMutableTreeNode tn = findTreeNode(rootNode, target);
        if (tn == null) return;
        TreePath path = new TreePath(tn.getPath());
        syncing = true;
        try {
            tree.setSelectionPath(path);
            tree.scrollPathToVisible(path);
            treeScroll.getHorizontalScrollBar().setValue(0);
        } finally {
            syncing = false;
        }
        code.highlightLines(target.getStartLine(), target.getEndLine());
    }

    private static DefaultMutableTreeNode findTreeNode(DefaultMutableTreeNode from, SourceNode target) {
        if (from.getUserObject() == target) return from;
        for (int i = 0; i < from.getChildCount(); i++) {
            DefaultMutableTreeNode r = findTreeNode((DefaultMutableTreeNode) from.getChildAt(i), target);
            if (r != null) return r;
        }
        return null;
    }

    private List<String> currentSelectionNames() {
        SourceNode n = nodeAt(tree.getSelectionPath());
        return n == null ? Collections.emptyList() : n.namePath();
    }

    // =====================================================================
    // Sync with NeoLoad's Runtime view (scenario list, population table)
    // =====================================================================

    /**
     * Mirrors a selection made in NeoLoad's Runtime view. [names] are candidate labels
     * (selected scenario name, population name...). Returns true if one of them is a
     * scenario or a population of the project.
     */
    boolean syncFromNative(List<String> names) {
        if (names == null || names.isEmpty()) return false;
        LiveConverter.LoadedProject lp = loaded;
        if (lp == null || scenarioCombo.getItemCount() == 0) {
            pendingNativeNames = new ArrayList<>(names);
            return true;
        }
        String scenario = null;
        String population = null;
        for (String n : names) {
            String t = n == null ? "" : n.trim();
            if (scenario == null && lp.getScenarioNames().contains(t)) scenario = t;
            if (population == null && lp.getPopulationNames().contains(t)) population = t;
        }
        if (scenario == null && population == null) return false;
        if (scenario != null && !scenario.equals(selectedScenario())) {
            pendingSelection = population == null ? Collections.emptyList() : Collections.singletonList(population);
            scenarioCombo.setSelectedItem(scenario); // → convertSelected() → applyPendingSelection()
            return true;
        }
        if (population != null) {
            pendingSelection = Collections.singletonList(population);
            applyPendingSelection();
        }
        return true;
    }

    /** Selects a node of this panel's tree by name (debug channel). */
    void selectByNames(List<String> names) {
        pendingSelection = new ArrayList<>(names);
        applyPendingSelection();
    }

    private void applyPendingSelection() {
        LiveConverter.LiveScenario script = current;
        if (script == null || working) return;
        List<String> rest = pendingSelection;
        pendingSelection = Collections.emptyList();
        if (rest.isEmpty()) return;
        SourceNode found = null;
        List<SourceNode> level = script.getNodes();
        for (String name : rest) {
            SourceNode m = findDeep(level, name, "population");
            if (m == null) m = findDeep(level, name, null);
            if (m == null) break;
            found = m;
            level = m.getChildren();
        }
        if (found != null) selectSourceNode(found);
    }

    private static SourceNode findDeep(List<SourceNode> level, String name, String preferredKind) {
        Deque<SourceNode> queue = new ArrayDeque<>(level);
        while (!queue.isEmpty()) {
            SourceNode n = queue.poll();
            if (n.getName().trim().equalsIgnoreCase(name.trim()) && (preferredKind == null || preferredKind.equals(n.getKind()))) return n;
            queue.addAll(n.getChildren());
        }
        return null;
    }

    // =====================================================================
    // Actions
    // =====================================================================

    private void copyScript() {
        if (current == null) return;
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(current.getContent()), null);
        setStatus("Fichier de scénario copié dans le presse-papiers", false);
    }

    private void saveScript() {
        if (current == null) return;
        JFileChooser fc = new JFileChooser(projectDir);
        fc.setSelectedFile(new File(projectDir != null ? projectDir : ".", current.getFileName()));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        try {
            Files.writeString(fc.getSelectedFile().toPath(), current.getContent());
            setStatus("Fichier enregistré : " + fc.getSelectedFile().getName() + " (à placer dans scenarios/, à côté de scripts/)", false);
        } catch (Exception ex) {
            setStatus("Enregistrement impossible : " + ex.getMessage(), true);
        }
    }
}

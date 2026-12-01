package com.neotys.k6.gui;

import com.neotys.k6.converter.LiveConverter;
import com.neotys.k6.converter.VariableCheck;
import com.neotys.k6.generator.ConversionIssue;
import com.neotys.k6.generator.IssueLevel;
import com.neotys.k6.generator.SourceNode;

import javax.swing.*;
import javax.swing.text.StyledDocument;
import javax.swing.tree.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.List;

/**
 * The "K6" Design tab: converts the selected User Path in memory and shows, side by side,
 * the NeoLoad element tree and the generated K6 script. Selecting an element highlights its
 * K6 code (transaction → group, request → http call, ...); clicking in the code selects the
 * element. Selection in NeoLoad's own User Path tree is mirrored here.
 */
class K6LivePanel extends JPanel {

    private static final Color ACCENT = new Color(255, 103, 29);
    /** Kafka tab / Kafka configuration colour. */
    static final Color KAFKA_GREEN = new Color(46, 150, 80);
    /** SQL tab / SQL configuration colour. */
    static final Color SQL_BLUE = new Color(30, 110, 200);
    /** SAP GUI tab (xk6-sapgui) colour. */
    static final Color SAP_PURPLE = new Color(110, 80, 200);
    /** Playwright tab: icon (two masks, green and red) and selection colour. */
    static final Color PW_GREEN = new Color(45, 160, 85);
    private static Icon pwIcon;
    /** Gherkin tab: feature file icon (sheet with step lines) and selection colour. */
    static final Color GHERKIN_GREEN = new Color(0, 140, 110);
    private static Icon gkIcon;

    static Icon gherkinIcon() {
        if (gkIcon != null) return gkIcon;
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(GHERKIN_GREEN);
        g.fillRoundRect(2, 1, 12, 14, 3, 3);
        g.setColor(Color.WHITE);
        g.fillRect(4, 4, 8, 1);
        g.fillRect(4, 7, 6, 1);
        g.fillRect(4, 10, 8, 1);
        g.fillRect(4, 13, 5, 1);
        g.dispose();
        gkIcon = new ImageIcon(img);
        return gkIcon;
    }

    static Icon playwrightIcon() {
        if (pwIcon != null) return pwIcon;
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(214, 68, 58));
        g.fillOval(6, 2, 10, 11);
        g.setColor(PW_GREEN);
        g.fillOval(0, 4, 10, 11);
        g.setColor(Color.WHITE);
        g.fillOval(2, 7, 2, 2);
        g.fillOval(6, 7, 2, 2);
        g.fillOval(10, 5, 2, 2);
        g.fillOval(13, 5, 2, 2);
        g.dispose();
        pwIcon = new ImageIcon(img);
        return pwIcon;
    }
    /** Windows: Ctrl+S and winget instead of ⌘S and Homebrew in the messages. */
    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    static final String SAVE_KEYS = WINDOWS ? "Ctrl+S" : "⌘S";
    static final String K6_INSTALL = WINDOWS ? "winget install k6 --source winget" : "brew install k6";
    /** Credentials to provide at run time (never copied from NeoLoad). */
    static final Color CREDENTIALS_AMBER = new Color(214, 140, 0);
    /** Conversion errors: variable not extracted / not resolved. */
    static final Color ERROR_RED = new Color(198, 40, 40);

    /**
     * Which User Paths a panel shows: every path ("K6"), only the ones publishing to Kafka
     * ("K6 Kafka", xk6-kafka) or only the ones running SQL statements ("K6 SQL", xk6-sql).
     */
    enum Flavor {
        ALL("K6", "Aperçu K6", null, "Aperçu K6 du parcours utilisateur sélectionné", null, ACCENT),
        KAFKA("K6 Kafka", "Aperçu K6 · Kafka", LiveConverter.Protocol.KAFKA,
                "Parcours utilisateur publiant sur Kafka, convertis en xk6-kafka",
                "CGO_ENABLED=1 xk6 build --with github.com/mostafa/xk6-kafka/v2@v2.1.0", KAFKA_GREEN),
        SQL("K6 SQL", "Aperçu K6 · SQL", LiveConverter.Protocol.SQL,
                "Parcours utilisateur exécutant du SQL (actions avancées SQL), convertis en xk6-sql",
                "xk6 build --with github.com/grafana/xk6-sql@latest --with github.com/grafana/xk6-sql-driver-postgres@latest", SQL_BLUE),
        SAP("K6 SAP", "Aperçu K6 · SAP GUI", LiveConverter.Protocol.SAP,
                "Parcours utilisateur SAP GUI (actions avancées Sap*), convertis en xk6-sapgui (SAP GUI Scripting, Windows)",
                com.neotys.k6.generator.SapGenerator.BUILD_COMMAND, SAP_PURPLE),
        PLAYWRIGHT("Playwright", "Aperçu Playwright", null,
                "Scripts Playwright du parcours utilisateur : navigateur (actions déduites de l'enregistrement) ou API (requêtes rejouées)",
                null, PW_GREEN),
        GHERKIN("Gherkin", "Aperçu Gherkin", LiveConverter.Protocol.HTTP,
                "Spécification Gherkin (.feature, Cucumber) du parcours web : pages, liens, formulaires et appels de l'application, déduits de l'enregistrement",
                null, GHERKIN_GREEN);

        final String tabTitle;
        final String title;
        final LiveConverter.Protocol protocol;
        final String tooltip;
        final String buildCommand;
        /** Tab icon tint and selection-highlight colour. */
        final Color accent;

        Flavor(String tabTitle, String title, LiveConverter.Protocol protocol, String tooltip, String buildCommand, Color accent) {
            this.tabTitle = tabTitle;
            this.title = title;
            this.protocol = protocol;
            this.tooltip = tooltip;
            this.buildCommand = buildCommand;
            this.accent = accent;
        }

        Icon icon() { return this == PLAYWRIGHT ? playwrightIcon() : this == GHERKIN ? gherkinIcon() : NeoLoadGuiInjector.loadK6Icon(accent); }

        String protocolLabel() {
            if (protocol == null) return "";
            switch (protocol) {
                case KAFKA: return "Kafka";
                case SQL: return "SQL";
                case SAP: return "SAP GUI";
                case HTTP: return "HTTP (parcours web)";
                default: return protocol.name();
            }
        }
    }

    final Flavor flavor;

    private final LiveConverter converter = new LiveConverter();
    private volatile LiveConverter.LoadedProject loaded;
    private volatile String projectDir;
    private volatile LiveConverter.LiveScript current;
    private int generation;
    private boolean syncing;
    private boolean working;
    private List<String> pendingSelection = Collections.emptyList();
    private String pendingUserPath;
    /** NeoLoad selection received before the project was loaded (combo still empty). */
    private List<String> pendingNativeNames = Collections.emptyList();

    private final JComboBox<String> pathCombo = new JComboBox<>();
    private final JLabel projectLabel = new JLabel();
    private final JLabel statusLabel = new JLabel(" ");
    private final JButton refreshButton = new JButton("Actualiser");
    private final JButton exportButton = new JButton("Exporter…");
    private final JButton copyButton = new JButton("Copier");
    private final JButton saveButton = new JButton("Enregistrer…");
    private final JButton actionsButton = new JButton("Actions K6 ▾");
    private final JPopupMenu actionsMenu = new JPopupMenu();
    private final JMenuItem validateButton = new JMenuItem("Check User Path K6");
    private K6CheckUserPathDialog validationDialog;
    /** Lines to highlight once the User Path asked by the Check User Path K6 window is displayed. */
    private int[] pendingLines;
    private final JMenuItem checkButton = new JMenuItem("Vérifier la conversion");
    private final JMenuItem compareItem = new JMenuItem("Compare validation NL vs K6…");
    /** Playwright tab: generated script kind (remembered). */
    private com.neotys.k6.playwright.PlaywrightMode pwMode = com.neotys.k6.playwright.PlaywrightMode.valueOf(
            java.util.prefs.Preferences.userNodeForPackage(K6LivePanel.class).get("pw.mode", "BROWSER"));
    private final JToggleButton pwBrowser = new JToggleButton("Navigateur");
    private final JToggleButton pwApi = new JToggleButton("API");
    private final JMenuItem pwValidate = new JMenuItem("Check User Path Playwright");
    private PlaywrightCheckDialog pwDialog;
    private K6ConversionCheckDialog checkDialog;
    private final DefaultMutableTreeNode rootNode = new DefaultMutableTreeNode("root");
    private final DefaultTreeModel treeModel = new DefaultTreeModel(rootNode);
    private final JTree tree = new JTree(treeModel);
    private final JsCodeView code = new JsCodeView();
    private final JTextPane warningsArea = new JTextPane();
    private final NodeRenderer renderer = new NodeRenderer();
    /** Errors of the current script, keyed by source-map kind + "\u0000" + element name. */
    private final Map<String, List<ConversionIssue>> errorsByNode = new HashMap<>();
    private JScrollPane treeScroll;
    private final JSplitPane codeSplit;
    private final javax.swing.Timer watchTimer;
    private final JTextField buildField = new JTextField();
    /** SAP tab: actions of the displayed path (same order as the "sap" source-map nodes) and project folder. */
    private volatile List<com.neotys.k6.model.SapStep> sapSteps = Collections.emptyList();
    private volatile java.nio.file.Path sapRoot;
    private final JLabel sapShot = new JLabel("", SwingConstants.CENTER);
    private final JTextArea sapInfo = new JTextArea(3, 20);
    private BufferedImage sapImage;
    private final JLabel buildLabel = new JLabel();

    K6LivePanel() {
        this(Flavor.ALL);
    }

    K6LivePanel(Flavor flavor) {
        super(new BorderLayout());
        this.flavor = flavor;
        setBackground(Color.WHITE);

        // --- toolbar
        JPanel toolbar = new JPanel(new BorderLayout());
        toolbar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(220, 220, 220)),
                BorderFactory.createEmptyBorder(6, 10, 6, 10)));
        toolbar.setBackground(new Color(250, 250, 250));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        left.setOpaque(false);
        JLabel title = new JLabel(flavor.title, flavor.icon(), SwingConstants.LEFT);
        code.setAccent(flavor.accent);
        title.setFont(title.getFont().deriveFont(Font.BOLD, 13f));
        left.add(title);
        left.add(Box.createHorizontalStrut(10));
        left.add(new JLabel("Parcours Utilisateur :"));
        pathCombo.setPrototypeDisplayValue("Un nom de parcours utilisateur assez long");
        pathCombo.addActionListener(e -> { if (!syncing) convertSelected(); });
        left.add(pathCombo);
        refreshButton.setToolTipText("Recharger le projet depuis le disque et reconvertir");
        refreshButton.addActionListener(e -> reload(true));
        left.add(refreshButton);
        boolean pw = flavor == Flavor.PLAYWRIGHT;
        boolean gk = flavor == Flavor.GHERKIN;
        exportButton.setToolTipText(pw ? "Exporter un projet Playwright (package.json, playwright.config.ts, tests/, data/)"
                : gk ? "Exporter les fichiers .feature (un par parcours web) dans un dossier"
                : "Exporter ce parcours vers des fichiers K6 (scripts, helpers, README)");
        exportButton.addActionListener(e -> { if (pw) exportPlaywright(); else if (gk) exportGherkin(); else NeoLoadGuiInjector.showExportDialog(selectedUserPath()); });
        left.add(exportButton);
        copyButton.setToolTipText(pw ? "Copier le script Playwright dans le presse-papiers" : gk ? "Copier le fichier .feature dans le presse-papiers" : "Copier le script K6 dans le presse-papiers");
        copyButton.addActionListener(e -> copyScript());
        left.add(copyButton);
        saveButton.setToolTipText(pw ? "Enregistrer le script Playwright affiché (.spec.ts)" : gk ? "Enregistrer le fichier .feature affiché" : "Enregistrer le script K6 affiché dans un fichier .js");
        saveButton.addActionListener(e -> saveScript());
        left.add(saveButton);
        if (gk) {
            // no action menu: a feature file is a specification, nothing to run
        } else if (pw) {
            // mode: browser script (deduced actions) or API replay
            ButtonGroup modes = new ButtonGroup();
            modes.add(pwBrowser);
            modes.add(pwApi);
            pwBrowser.setToolTipText("Script navigateur : pages, liens et formulaires déduits de l'enregistrement, clics déduits du nom des transactions (à confirmer)");
            pwApi.setToolTipText("Requêtes NeoLoad rejouées avec l'APIRequestContext de Playwright (comme le script k6)");
            (pwMode == com.neotys.k6.playwright.PlaywrightMode.API ? pwApi : pwBrowser).setSelected(true);
            pwBrowser.putClientProperty("JButton.buttonType", "segmented");
            pwBrowser.putClientProperty("JButton.segmentPosition", "first");
            pwApi.putClientProperty("JButton.buttonType", "segmented");
            pwApi.putClientProperty("JButton.segmentPosition", "last");
            pwBrowser.addActionListener(e -> setPlaywrightMode(com.neotys.k6.playwright.PlaywrightMode.BROWSER));
            pwApi.addActionListener(e -> setPlaywrightMode(com.neotys.k6.playwright.PlaywrightMode.API));
            left.add(pwBrowser);
            left.add(pwApi);
            pwValidate.setIcon(playwrightIcon());
            pwValidate.setFont(pwValidate.getFont().deriveFont(Font.BOLD));
            pwValidate.setToolTipText("Jouer le script Playwright du parcours (Chromium) : étapes, captures, réseau et couverture des requêtes NeoLoad");
            pwValidate.addActionListener(e -> openPlaywrightCheck());
            actionsMenu.add(pwValidate);
            JMenuItem pwExport = new JMenuItem("Exporter le projet Playwright…");
            pwExport.addActionListener(e -> exportPlaywright());
            actionsMenu.add(pwExport);
            actionsButton.setText("Actions Playwright ▾");
            actionsButton.setIcon(flavor.icon());
            actionsButton.setFont(actionsButton.getFont().deriveFont(Font.BOLD));
            actionsButton.setToolTipText("Check User Path Playwright, export du projet Playwright");
            actionsButton.addActionListener(e -> showActionsMenu());
            left.add(actionsButton);
        } else {
        // "Actions K6" menu: Check User Path K6, Vérifier la conversion, Créer le script k6 avec Claude
        validateButton.setIcon(NeoLoadGuiInjector.loadK6Icon(new Color(46, 150, 80)));
        validateButton.setFont(validateButton.getFont().deriveFont(Font.BOLD));
        validateButton.setToolTipText("Check User Path K6 : jouer le script k6 du parcours (1 VU) comme le « Check User Path » de NeoLoad, avec la requête envoyée, la réponse et les variables extraites");
        validateButton.addActionListener(e -> openValidation());
        actionsMenu.add(validateButton);
        checkButton.setIcon(NeoLoadGuiInjector.loadK6Icon(new Color(30, 110, 200)));
        checkButton.setToolTipText("Vérifier la conversion des variables : variable NeoLoad, variable k6 et état (✔ convertie / ✖ à revoir)");
        checkButton.addActionListener(e -> openCheck());
        actionsMenu.add(checkButton);
        JMenuItem claudeItem = new JMenuItem("Créer le script k6 avec Claude (corrélation)…");
        claudeItem.setIcon(NeoLoadGuiInjector.loadK6Icon(new Color(204, 120, 92)));
        claudeItem.setToolTipText("Claude Code corrèle le script, le rejoue avec k6 et rend un rapport");
        claudeItem.addActionListener(e -> K6ClaudeCorrelationDialog.open(SwingUtilities.getWindowAncestor(this), selectedUserPath()));
        actionsMenu.add(claudeItem);
        actionsMenu.addSeparator();
        compareItem.setIcon(NeoLoadGuiInjector.loadK6Icon(new Color(127, 119, 221)));
        compareItem.setToolTipText("Joue le parcours avec le Check User Path de NeoLoad puis avec k6 et compare les temps de réponse, requête par requête");
        compareItem.addActionListener(e -> openCompare());
        actionsMenu.add(compareItem);
        actionsButton.setIcon(flavor.icon());
        actionsButton.setFont(actionsButton.getFont().deriveFont(Font.BOLD));
        actionsButton.setToolTipText("Check User Path K6, Vérifier la conversion, Créer le script k6 avec Claude");
        actionsButton.addActionListener(e -> showActionsMenu());
        left.add(actionsButton);
        }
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

        if (flavor.buildCommand != null) {
            // Extension band: the k6 binary must be built with the extension (xk6)
            JPanel rows = new JPanel(new BorderLayout());
            rows.setOpaque(false);
            rows.add(statusRow, BorderLayout.NORTH);
            JPanel band = new JPanel(new BorderLayout(8, 0));
            band.setOpaque(false);
            band.setBorder(BorderFactory.createEmptyBorder(5, 2, 0, 2));
            buildLabel.setText("Binaire k6 requis (" + flavor.protocolLabel() + ") :");
            buildLabel.setFont(buildLabel.getFont().deriveFont(Font.BOLD, 11f));
            buildLabel.setForeground(flavor.accent.darker());
            band.add(buildLabel, BorderLayout.WEST);
            buildField.setText(flavor.buildCommand);
            buildField.setEditable(false);
            buildField.setFont(JsCodeView.monoFont().deriveFont(11f));
            buildField.setBackground(new Color(245, 245, 245));
            buildField.setToolTipText("Commande xk6 pour construire un k6 avec l'extension ; copiez-la puis lancez ./k6 run");
            band.add(buildField, BorderLayout.CENTER);
            JButton copyBuild = new JButton("Copier la commande");
            copyBuild.setFont(copyBuild.getFont().deriveFont(11f));
            copyBuild.addActionListener(e -> {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(buildField.getText()), null);
                setStatus("Commande xk6 copiée dans le presse-papiers", false);
            });
            band.add(copyBuild, BorderLayout.EAST);
            rows.add(band, BorderLayout.SOUTH);
            toolbar.add(rows, BorderLayout.SOUTH);
        } else {
            toolbar.add(statusRow, BorderLayout.SOUTH);
        }
        add(toolbar, BorderLayout.NORTH);

        // --- tree
        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.setCellRenderer(renderer);
        tree.setRowHeight(0);
        tree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        tree.addTreeSelectionListener(e -> {
            if (syncing) return;
            SourceNode node = nodeAt(e.getNewLeadSelectionPath());
            if (node != null) code.highlightLines(node.getStartLine(), node.getEndLine());
            else code.clearHighlight();
            if (flavor == Flavor.SAP) showSapScreen(node);
        });
        ToolTipManager.sharedInstance().registerComponent(tree);
        treeScroll = new JScrollPane(tree);
        treeScroll.setBorder(BorderFactory.createEmptyBorder());
        JComponent treePanel = titled("Structure NeoLoad", treeScroll);
        if (flavor == Flavor.SAP) {
            // Screen recorded by NeoLoad for the selected SAP action (recorded-screenshots/sc_….jpg)
            sapInfo.setEditable(false);
            sapInfo.setLineWrap(true);
            sapInfo.setWrapStyleWord(true);
            sapInfo.setFont(sapInfo.getFont().deriveFont(11f));
            sapInfo.setBackground(new Color(248, 246, 255));
            sapInfo.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
            sapInfo.setText("Sélectionnez une action SAP pour voir l'écran enregistré par NeoLoad.");
            sapShot.setVerticalAlignment(SwingConstants.TOP);
            sapShot.setToolTipText("Écran SAP enregistré par NeoLoad pour cette action ; double-clic pour l'ouvrir");
            sapShot.addComponentListener(new java.awt.event.ComponentAdapter() {
                @Override public void componentResized(java.awt.event.ComponentEvent e) { scaleSapImage(); }
            });
            sapShot.addMouseListener(new java.awt.event.MouseAdapter() {
                @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (e.getClickCount() == 2 && sapShot.getClientProperty("file") instanceof File) {
                        try { Desktop.getDesktop().open((File) sapShot.getClientProperty("file")); } catch (Exception ignored) { }
                    }
                }
            });
            JPanel shot = new JPanel(new BorderLayout());
            shot.setBackground(Color.WHITE);
            shot.add(sapShot, BorderLayout.CENTER);
            shot.add(sapInfo, BorderLayout.SOUTH);
            JSplitPane treeSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, treePanel, titled("Écran enregistré par NeoLoad", shot));
            treeSplit.setResizeWeight(0.5);
            treeSplit.setDividerLocation(0.5);
            treeSplit.setBorder(BorderFactory.createEmptyBorder());
            treePanel = treeSplit;
        }

        // --- code + warnings
        code.setLineClickListener(this::selectNodeAtLine);
        warningsArea.setEditable(false);
        warningsArea.setFont(JsCodeView.monoFont().deriveFont(11f));
        warningsArea.setForeground(new Color(120, 70, 0));
        warningsArea.setBackground(new Color(255, 250, 240));
        JScrollPane warnScroll = new JScrollPane(warningsArea); // the pane tracks the viewport width → lines wrap
        warnScroll.setBorder(BorderFactory.createEmptyBorder());
        codeSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                titled(flavor == Flavor.PLAYWRIGHT ? "Script Playwright" : flavor == Flavor.GHERKIN ? "Fichier Gherkin (.feature)" : "Script K6", code),
                titled(flavor == Flavor.GHERKIN ? "Étapes à confirmer et remarques" : "Avertissements de conversion", warnScroll));
        codeSplit.setResizeWeight(0.85);
        codeSplit.setOneTouchExpandable(true);
        codeSplit.setBorder(BorderFactory.createEmptyBorder());

        JSplitPane mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, treePanel, codeSplit);
        mainSplit.setDividerLocation(330);
        mainSplit.setResizeWeight(0.0);
        mainSplit.setBorder(BorderFactory.createEmptyBorder());
        add(mainSplit, BorderLayout.CENTER);

        // Watch the project files: NeoLoad writes config.zip when the user saves (⌘S)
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

    /** Called whenever the tab becomes visible. */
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
        final String keepPath = selectedUserPath() != null ? selectedUserPath() : pendingUserPath;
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
                        pathCombo.removeAllItems();
                        for (String n : visibleUserPaths(lp)) pathCombo.addItem(n);
                        if (keepPath != null && lp.getUserPathNames().contains(keepPath)) {
                            pathCombo.setSelectedItem(keepPath);
                        } else if (pathCombo.getItemCount() > 0) {
                            pathCombo.setSelectedIndex(0);
                        }
                        // A NeoLoad selection made before the project was loaded is applied now
                        if (!pendingNativeNames.isEmpty()) {
                            List<String> names = pendingNativeNames;
                            pendingNativeNames = Collections.emptyList();
                            syncFromNative(names);
                        }
                    } finally {
                        syncing = false;
                    }
                    pendingUserPath = null;
                    if (!keepSelection.isEmpty() && pendingSelection.isEmpty()) pendingSelection = keepSelection;
                    setButtonsEnabled(pathCombo.getItemCount() > 0);
                    if (pathCombo.getItemCount() == 0) {
                        working = false;
                        setStatus(flavor.protocol == null
                                ? "Aucun parcours utilisateur dans ce projet"
                                : "Aucun parcours utilisateur n'utilise " + flavor.protocolLabel() + " dans ce projet ("
                                    + lp.getUserPathNames().size() + " parcours, aucune action "
                                    + (flavor.protocol == LiveConverter.Protocol.KAFKA ? "KafkaSendAction"
                                        : flavor.protocol == LiveConverter.Protocol.SAP ? "SapConnect / SapSetText / SapPress…"
                                        : flavor.protocol == LiveConverter.Protocol.HTTP ? "requête HTTP" : "SQL Connection / SQL") + ")", true);
                        showEmpty(lp.getGlobalWarnings());
                    } else {
                        convertSelected();
                    }
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("K6 tab: project load failed: " + ex);
                SwingUtilities.invokeLater(() -> {
                    if (gen != generation) return;
                    working = false;
                    setStatus("Erreur de chargement : " + describe(ex), true);
                });
            }
        }, "K6-Live-Load", 256L * 1024 * 1024).start();
    }

    private void convertSelected() {
        final LiveConverter.LoadedProject lp = loaded;
        final String name = selectedUserPath();
        if (lp == null || name == null) return;
        final int gen = ++generation;
        working = true;
        setStatus("Conversion de « " + name + " »…", false);
        new Thread(null, () -> {
            try {
                LiveConverter.LiveScript script = flavor == Flavor.PLAYWRIGHT ? converter.convertPlaywright(lp, name, pwMode)
                        : flavor == Flavor.GHERKIN ? converter.convertGherkin(lp, name) : converter.convert(lp, name, null);
                StyledDocument doc = JsCodeView.buildDocument(script.getContent(), flavor == Flavor.GHERKIN);
                SwingUtilities.invokeLater(() -> {
                    if (gen != generation) return;
                    current = script;
                    indexOccurrences(script.getNodes());
                    indexIssues(script.getIssues());
                    code.setDocument(doc);
                    List<JsCodeView.Region> regions = regionsOf(script.getNodes());
                    regions.addAll(errorRegions(script.getNodes()));
                    code.setRegions(regions);
                    rebuildTree(script.getNodes());
                    // project warnings of this User Path only (+ project-wide ones), not those of the other paths
                    showWarnings(lp.warningsFor(name), script.getWarnings(), script.getIssues());
                    working = false;
                    int lines = code.lineCount();
                    int requests = countKind(script.getNodes(), "request");
                    int kafka = countKind(script.getNodes(), "kafka");
                    int sqlStatements = countKind(script.getNodes(), "sql");
                    StringBuilder counts = new StringBuilder();
                    if (requests > 0 || flavor.protocol == null) counts.append(requests).append(" requêtes");
                    sapSteps = lp.sapStepsOf(name);
                    sapRoot = lp.getProjectRoot();
                    if (kafka > 0) counts.append(counts.length() > 0 ? ", " : "").append(kafka).append(" messages Kafka");
                    if (sqlStatements > 0) counts.append(counts.length() > 0 ? ", " : "").append(sqlStatements).append(" requêtes SQL");
                    int sapActions = countKind(script.getNodes(), "sap");
                    if (sapActions > 0) counts.append(counts.length() > 0 ? ", " : "").append(sapActions).append(" actions SAP");
                    int errors = countErrors(script.getIssues());
                    if (script.getGherkinStats() != null) {
                        com.neotys.k6.gherkin.GherkinGenerator.Stats st = script.getGherkinStats();
                        setStatus(script.getFileName() + " — " + lines + " lignes, " + st.getSteps() + " étape(s) : " + st.getPages() + " page(s), "
                                + st.getApiCalls() + " appel(s) API, " + st.getSkipped() + " ressource(s) non décrite(s)"
                                + (st.getNonWeb() == 0 ? "" : ", " + st.getNonWeb() + " action(s) non web en commentaire")
                                + (st.getToConfirm() == 0 ? "" : ", ⚠ " + st.getToConfirm() + " à confirmer")
                                + "  ·  Cliquez un élément pour surligner ses étapes ; enregistrez le projet (" + SAVE_KEYS + ") pour actualiser.", false);
                        applyPendingSelection();
                        if (pendingLines != null) { int[] l = pendingLines; pendingLines = null; showCodeLines(l[0], l[1]); }
                        return;
                    }
                    if (script.getPlaywrightStats() != null) {
                        com.neotys.k6.playwright.PlaywrightGenerator.Stats st = script.getPlaywrightStats();
                        setStatus(script.getFileName() + " — " + lines + " lignes, " + st.getRequests() + " requêtes NeoLoad"
                                + (pwMode == com.neotys.k6.playwright.PlaywrightMode.API
                                    ? " rejouées, " + st.getExtractors() + " extracteur(s)"
                                    : " : " + st.getPages() + " page(s), " + st.getActions() + " action(s), " + st.getApiCalls() + " appel(s) API attendus, "
                                      + (st.getStaticSkipped() + st.getAutomatic()) + " chargée(s) par le navigateur"
                                      + (st.getToConfirm() == 0 ? "" : ", ⚠ " + st.getToConfirm() + " à confirmer"))
                                + "  ·  Cliquez un élément pour surligner son code Playwright ; enregistrez le projet (" + SAVE_KEYS + ") pour actualiser.",
                                false);
                        applyPendingSelection();
                        if (pendingLines != null) { int[] l = pendingLines; pendingLines = null; showCodeLines(l[0], l[1]); }
                        return;
                    }
                    setStatus(script.getFileName() + " — " + lines + " lignes, " + counts
                            + (script.getWarnings().isEmpty() ? "" : ", " + script.getWarnings().size() + " avertissement(s)")
                            + (errors == 0 ? "" : ", " + errors + " ERREUR(S) : variable(s) non extraite(s) ou non résolue(s) — voir les éléments en rouge")
                            + "  ·  Cliquez un élément pour surligner son code K6 ; enregistrez le projet (" + SAVE_KEYS + ") pour actualiser.", errors > 0);
                    updateBuildCommand(script);
                    refreshCheck(lp, script);
                    boolean selectionAsked = !pendingSelection.isEmpty();
                    applyPendingSelection();
                    if (pendingLines != null) { int[] l = pendingLines; pendingLines = null; showCodeLines(l[0], l[1]); }
                    else if (!selectionAsked && flavor.protocol != null) selectFirstOfFlavor(script);
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("K6 tab: conversion failed: " + ex + stackSummary(ex));
                SwingUtilities.invokeLater(() -> {
                    if (gen != generation) return;
                    working = false;
                    setStatus("Erreur de conversion : " + describe(ex), true);
                });
            }
        }, "K6-Live-Convert", 256L * 1024 * 1024).start();
    }

    // =====================================================================
    // Configuration / credential regions (tinted bands in the code view)
    // =====================================================================

    static boolean isKafkaConfig(String kind) { return kind.startsWith("kafka-"); }
    static boolean isSqlConfig(String kind) {
        return kind.equals("sql-config") || kind.equals("sql-connection-config") || kind.equals("sql-credentials")
                || kind.equals("sql-open") || kind.equals("sql-helpers");
    }
    static boolean isCredentials(String kind) { return kind.equals("kafka-credentials") || kind.equals("sql-credentials") || kind.equals("sap-credentials"); }

    /**
     * Kafka configuration blocks are tinted green, SQL ones blue; credential lines
     * (SASL user/password, DB user/password) get a stronger amber band and a key glyph.
     */
    private static List<JsCodeView.Region> regionsOf(List<SourceNode> nodes) {
        List<JsCodeView.Region> out = new ArrayList<>();
        for (SourceNode n : nodes) {
            String kind = n.getKind();
            if (kind.equals("kafka-config") || kind.equals("sql-config") || kind.equals("sap-config")) {
                Color c = kind.startsWith("kafka") ? KAFKA_GREEN : kind.startsWith("sap") ? SAP_PURPLE : SQL_BLUE;
                out.add(new JsCodeView.Region(n.getStartLine(), n.getEndLine(),
                        new Color(c.getRed(), c.getGreen(), c.getBlue(), 26), c, false,
                        n.getName() + " — " + (n.getDetail() == null ? "" : n.getDetail())));
                collectCredentialRegions(n, out);
            }
        }
        return out;
    }

    private static void collectCredentialRegions(SourceNode n, List<JsCodeView.Region> out) {
        for (SourceNode c : n.getChildren()) {
            if (isCredentials(c.getKind())) {
                out.add(new JsCodeView.Region(c.getStartLine(), c.getEndLine(),
                        new Color(CREDENTIALS_AMBER.getRed(), CREDENTIALS_AMBER.getGreen(), CREDENTIALS_AMBER.getBlue(), 60),
                        CREDENTIALS_AMBER, true,
                        "Identifiants : jamais copiés depuis NeoLoad, à fournir au lancement (" + (c.getDetail() == null ? "" : c.getDetail()) + ")"));
            }
            collectCredentialRegions(c, out);
        }
    }

    /** User Paths listed in the combo: all of them, or only those using the flavor's protocol. */
    private List<String> visibleUserPaths(LiveConverter.LoadedProject lp) {
        return flavor.protocol == null ? lp.getUserPathNames() : lp.userPathsUsing(flavor.protocol);
    }

    /** The SQL build command names the drivers actually used by the script. */
    private void updateBuildCommand(LiveConverter.LiveScript script) {
        if (flavor != Flavor.SQL) return;
        List<String> drivers = script.getSqlDrivers();
        if (drivers.isEmpty()) { buildField.setText(flavor.buildCommand); return; }
        StringBuilder sb = new StringBuilder("xk6 build --with github.com/grafana/xk6-sql@latest");
        for (String d : drivers) sb.append(" --with github.com/grafana/xk6-sql-driver-").append(d).append("@latest");
        buildField.setText(sb.toString());
        buildField.setCaretPosition(0);
    }

    /** On the Kafka / SQL tabs, highlight the first element of that protocol when nothing else is selected. */
    private void selectFirstOfFlavor(LiveConverter.LiveScript script) {
        String kind = flavor.protocol == LiveConverter.Protocol.KAFKA ? "kafka" : flavor.protocol == LiveConverter.Protocol.SAP ? "sap"
                : flavor.protocol == LiveConverter.Protocol.HTTP ? "request" : "sql";
        SourceNode first = findFirstKind(script.getNodes(), kind);
        if (first != null) selectSourceNode(first);
    }

    private static SourceNode findFirstKind(List<SourceNode> nodes, String kind) {
        for (SourceNode n : nodes) {
            if (kind.equals(n.getKind())) return n;
            SourceNode c = findFirstKind(n.getChildren(), kind);
            if (c != null) return c;
        }
        return null;
    }

    private void checkProjectChanged() {
        final LiveConverter.LoadedProject lp = loaded;
        if (lp == null || working || !isShowing()) return;
        try {
            if (converter.signature(lp.getProjectDir()) != lp.getSignature()) {
                NeoLoadK6Agent.log("K6 tab: project files changed, reloading");
                reload(true);
            }
        } catch (Exception ignored) {
        }
    }

    private void showEmpty(List<String> projectWarnings) {
        current = null;
        indexOccurrences(Collections.emptyList());
        indexIssues(Collections.emptyList());
        code.setDocument(JsCodeView.buildDocument(""));
        rebuildTree(Collections.emptyList());
        showWarnings(projectWarnings, Collections.emptyList(), Collections.emptyList());
    }

    // =====================================================================
    // Conversion errors (red remarks): variables not extracted / not resolved
    // =====================================================================

    static String nodeKey(String kind, String name) { return kind + "\u0000" + name; }
    static String nodeKey(String kind, String name, int occurrence) { return kind + "\u0000" + name + "\u0000" + occurrence; }

    /** Source-map nodes in User Path order with their occurrence index among same kind+name nodes. */
    private static void occurrences(List<SourceNode> nodes, Map<String, Integer> counters, Map<SourceNode, Integer> out) {
        for (SourceNode n : nodes) {
            int occ = counters.merge(nodeKey(n.getKind(), n.getName()), 1, Integer::sum) - 1;
            out.put(n, occ);
            occurrences(n.getChildren(), counters, out);
        }
    }

    /** node → its occurrence index, for the current script. */
    private Map<SourceNode, Integer> nodeOccurrence = new IdentityHashMap<>();

    private static int countErrors(List<ConversionIssue> issues) {
        int n = 0;
        for (ConversionIssue i : issues) if (i.getLevel() == IssueLevel.ERROR) n++;
        return n;
    }

    private void indexIssues(List<ConversionIssue> issues) {
        errorsByNode.clear();
        for (ConversionIssue i : issues) {
            if (i.getLevel() != IssueLevel.ERROR || i.getStepKind() == null || i.getStepName() == null) continue;
            errorsByNode.computeIfAbsent(nodeKey(i.getStepKind(), i.getStepName(), i.getOccurrence()), k -> new ArrayList<>()).add(i);
        }
        renderer.setErrors(errorsByNode);
    }

    private void indexOccurrences(List<SourceNode> nodes) {
        nodeOccurrence = new IdentityHashMap<>();
        occurrences(nodes, new HashMap<>(), nodeOccurrence);
        renderer.setOccurrences(nodeOccurrence);
    }

    List<ConversionIssue> errorsOf(SourceNode n) {
        Integer occ = nodeOccurrence.get(n);
        return errorsByNode.get(nodeKey(n.getKind(), n.getName(), occ == null ? 0 : occ));
    }

    /** Red band on the code of every element that has an error (the message is the tooltip). */
    private List<JsCodeView.Region> errorRegions(List<SourceNode> nodes) {
        List<JsCodeView.Region> out = new ArrayList<>();
        Deque<SourceNode> queue = new ArrayDeque<>(nodes);
        while (!queue.isEmpty()) {
            SourceNode n = queue.poll();
            List<ConversionIssue> errs = errorsOf(n);
            if (errs != null) {
                StringBuilder tip = new StringBuilder("<html><b>Erreur de conversion</b>");
                for (ConversionIssue e : errs) tip.append("<br>• ").append(esc(e.getMessage()));
                out.add(new JsCodeView.Region(n.getStartLine(), n.getEndLine(),
                        new Color(ERROR_RED.getRed(), ERROR_RED.getGreen(), ERROR_RED.getBlue(), 34), ERROR_RED, false, tip + "</html>"));
            }
            queue.addAll(n.getChildren());
        }
        return out;
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private void showWarnings(List<String> projectWarnings, List<String> scriptWarnings, List<ConversionIssue> issues) {
        javax.swing.text.StyledDocument doc = new javax.swing.text.DefaultStyledDocument();
        javax.swing.text.SimpleAttributeSet normal = new javax.swing.text.SimpleAttributeSet();
        javax.swing.text.StyleConstants.setForeground(normal, new Color(120, 70, 0));
        javax.swing.text.SimpleAttributeSet error = new javax.swing.text.SimpleAttributeSet();
        javax.swing.text.StyleConstants.setForeground(error, ERROR_RED);
        javax.swing.text.StyleConstants.setBold(error, true);
        javax.swing.text.SimpleAttributeSet title = new javax.swing.text.SimpleAttributeSet();
        javax.swing.text.StyleConstants.setForeground(title, new Color(90, 90, 90));
        javax.swing.text.StyleConstants.setBold(title, true);
        try {
            List<ConversionIssue> errors = new ArrayList<>();
            for (ConversionIssue i : issues) if (i.getLevel() == IssueLevel.ERROR) errors.add(i);
            if (!errors.isEmpty()) {
                doc.insertString(doc.getLength(), "ERREURS (" + errors.size() + ") — variables non extraites ou non résolues : le script généré ne peut pas reproduire NeoLoad à cet endroit\n", error);
                for (ConversionIssue i : errors) {
                    doc.insertString(doc.getLength(), "✖ " + (i.getStepName() != null ? "[" + i.getStepName() + "] " : "") + i.getMessage() + "\n", error);
                }
                doc.insertString(doc.getLength(), "\n", normal);
            }
            if (!scriptWarnings.isEmpty()) {
                if (!errors.isEmpty()) doc.insertString(doc.getLength(), "Avertissements :\n", title);
                for (String w : scriptWarnings) doc.insertString(doc.getLength(), "• " + w + "\n", normal);
            }
            if (!projectWarnings.isEmpty()) {
                if (doc.getLength() > 0) doc.insertString(doc.getLength(), "\n", normal);
                doc.insertString(doc.getLength(), "Projet (ce parcours) :\n", title);
                int shown = 0;
                for (String w : projectWarnings) {
                    if (shown++ >= 30) { doc.insertString(doc.getLength(), "… (" + (projectWarnings.size() - 30) + " autres)\n", normal); break; }
                    doc.insertString(doc.getLength(), "• " + w + "\n", normal);
                }
            }
            if (doc.getLength() == 0) doc.insertString(0, "Aucun avertissement. Enregistrez le projet dans NeoLoad (" + SAVE_KEYS + ") pour actualiser l'aperçu.", normal);
        } catch (javax.swing.text.BadLocationException ignored) {
        }
        warningsArea.setDocument(doc);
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
        exportButton.setEnabled(enabled);
        copyButton.setEnabled(enabled);
        saveButton.setEnabled(enabled);
        validateButton.setEnabled(enabled);
        checkButton.setEnabled(enabled);
        compareItem.setEnabled(enabled);
    }

    /** Shows the "Actions K6" menu under its button (also used by the debug channel: k6menu). */
    void showActionsMenu() {
        if (actionsButton.isShowing()) actionsMenu.show(actionsButton, 0, actionsButton.getHeight());
    }

    /** Opens (or brings back) the "Vérifier la conversion" window for the displayed User Path. */
    void openCheck() {
        LiveConverter.LoadedProject lp = loaded;
        LiveConverter.LiveScript script = current;
        if (lp == null || script == null) return;
        if (checkDialog == null || !checkDialog.isDisplayable()) {
            checkDialog = new K6ConversionCheckDialog(SwingUtilities.getWindowAncestor(this), this::showCodeLines);
        }
        checkDialog.setVisible(true);
        refreshCheck(lp, script);
        checkDialog.toFront();
    }

    /** Refills the open "Vérifier la conversion" window (after a conversion of another User Path). */
    private void refreshCheck(LiveConverter.LoadedProject lp, LiveConverter.LiveScript script) {
        if (checkDialog == null || !checkDialog.isVisible()) return;
        try {
            checkDialog.setRows(script.getUserPathName(), VariableCheck.INSTANCE.check(lp, script));
        } catch (Throwable ex) {
            NeoLoadK6Agent.log("K6 tab: conversion check failed: " + ex + stackSummary(ex));
        }
    }

    /** Selects the NeoLoad element containing [start] and highlights lines [start, end] of the k6 code. */
    void showCodeLines(int start, int end) {
        selectNodeAtLine(start);
        code.highlightLines(start, end);
    }

    /** Opens (or brings back) the Check User Path K6 window on the displayed User Path. */
    /** Opens (or brings back) the "Compare validation NL vs K6" window on the displayed User Path. */
    void openCompare() {
        LiveConverter.LoadedProject lp = loaded;
        if (lp == null || projectDir == null) return;
        K6CompareDialog open = K6CompareDialog.current();
        if (open != null) {
            open.toFront();
            return;
        }
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < pathCombo.getItemCount(); i++) paths.add(pathCombo.getItemAt(i));
        new K6CompareDialog(SwingUtilities.getWindowAncestor(this), checkHost(), paths, selectedUserPath()).setVisible(true);
    }

    void openValidation() {
        LiveConverter.LoadedProject lp = loaded;
        if (lp == null || projectDir == null) return;
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < pathCombo.getItemCount(); i++) paths.add(pathCombo.getItemAt(i));
        if (validationDialog != null && validationDialog.isDisplayable()) {
            // never kill a verification in progress (k6 sends real requests): bring its window to the front
            if (validationDialog.isRunning()) { validationDialog.toFront(); return; }
            validationDialog.dispose();
        }
        validationDialog = new K6CheckUserPathDialog(SwingUtilities.getWindowAncestor(this), checkHost(), paths, selectedUserPath());
        validationDialog.setVisible(true);
    }

    /** What the Check User Path K6 and Compare windows need from this panel. */
    private K6CheckUserPathDialog.Host checkHost() {
        return new K6CheckUserPathDialog.Host() {
            @Override public LiveConverter.LoadedProject project() { return loaded; }

            @Override public LiveConverter.LiveScript script(String userPath) {
                LiveConverter.LiveScript cur = current;
                if (cur != null && cur.getUserPathName().equals(userPath)) return cur;
                return converter.convert(loaded, userPath, null);
            }

            @Override public void showInK6Tab(String userPath, int start, int end) {
                if (userPath.equals(selectedUserPath()) && current != null && current.getUserPathName().equals(userPath)) {
                    showCodeLines(start, end);
                } else {
                    pendingLines = new int[]{start, end};
                    pathCombo.setSelectedItem(userPath);
                }
            }
        };
    }

    /** The open Check User Path K6 window, if any (debug channel). */
    K6CheckUserPathDialog checkUserPathDialog() {
        return validationDialog != null && validationDialog.isDisplayable() ? validationDialog : null;
    }

    String selectedUserPath() {
        Object o = pathCombo.getSelectedItem();
        return o == null ? null : o.toString();
    }

    private static int countKind(List<SourceNode> nodes, String kind) {
        int n = 0;
        for (SourceNode node : nodes) {
            if (kind.equals(node.getKind())) n++;
            n += countKind(node.getChildren(), kind);
        }
        return n;
    }

    // =====================================================================
    // Tree
    // =====================================================================

    /** SAP tab: shows the screen NeoLoad recorded for the selected SAP action (and the text a SapRead got). */
    private void showSapScreen(SourceNode node) {
        sapImage = null;
        sapShot.setIcon(null);
        sapShot.setText("");
        sapShot.putClientProperty("file", null);
        com.neotys.k6.model.SapStep step = sapStepOf(node);
        if (step == null) {
            sapInfo.setText(node == null ? "Sélectionnez une action SAP pour voir l'écran enregistré par NeoLoad."
                    : "« " + node.getName() + " » n'est pas une action SAP.");
            return;
        }
        StringBuilder info = new StringBuilder("Sap").append(step.getAction()).append("  ").append(step.getObjectId() == null ? "" : step.getObjectId());
        if (step.getObjectType() != null) info.append("  (").append(step.getObjectType()).append(")");
        for (String enc : step.getEncrypted()) {
            info.append("\n").append(enc).append(" : chiffré dans NeoLoad → ")
                .append(com.neotys.k6.generator.SapGenerator.INSTANCE.secretEnv(step, enc)).append(" au lancement");
        }
        java.nio.file.Path root = sapRoot;
        if (step.getRecordedResponse() != null && root != null) {
            String text = recordedSapText(root.resolve(step.getRecordedResponse()));
            if (text != null) info.append("\nLu à l'enregistrement : ").append(text);
        }
        File f = step.getScreenshot() == null || root == null ? null : root.resolve(step.getScreenshot()).toFile();
        if (f != null && f.isFile()) {
            try {
                sapImage = javax.imageio.ImageIO.read(f);
                sapShot.putClientProperty("file", f);
                scaleSapImage();
            } catch (Exception ex) {
                sapShot.setText("Capture illisible : " + f.getName());
            }
        } else {
            sapShot.setText(step.getScreenshot() == null ? "Pas de capture pour cette action" : "Capture introuvable : " + step.getScreenshot());
        }
        sapInfo.setText(info.toString());
        sapInfo.setCaretPosition(0);
    }

    /** SAP step of a "sap" node: the i-th "sap" node of the source map is the i-th SAP action of the path. */
    private com.neotys.k6.model.SapStep sapStepOf(SourceNode node) {
        if (node == null || !"sap".equals(node.getKind()) || current == null) return null;
        List<SourceNode> all = new ArrayList<>();
        collectKind(current.getNodes(), "sap", all);
        int i = all.indexOf(node);
        List<com.neotys.k6.model.SapStep> steps = sapSteps;
        return i >= 0 && i < steps.size() ? steps.get(i) : null;
    }

    private static void collectKind(List<SourceNode> nodes, String kind, List<SourceNode> out) {
        for (SourceNode n : nodes) {
            if (kind.equals(n.getKind())) out.add(n);
            collectKind(n.getChildren(), kind, out);
        }
    }

    /** Text of a recorded SapRead response: {@code <Message prettyType="Success">…</Message>} → "Success : …". */
    static String recordedSapText(java.nio.file.Path file) {
        try {
            String xml = new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("<Message(?:[^>]*?prettyType=\"([^\"]*)\")?[^>]*>([^<]*)</Message>").matcher(xml);
            if (m.find()) return (m.group(1) == null ? "" : m.group(1) + " : ") + m.group(2).trim();
            return xml.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        } catch (Exception e) {
            return null;
        }
    }

    private void scaleSapImage() {
        BufferedImage img = sapImage;
        if (img == null) return;
        int w = Math.max(80, sapShot.getWidth() - 8);
        int h = Math.max(60, sapShot.getHeight() - 8);
        double k = Math.min((double) w / img.getWidth(), (double) h / img.getHeight());
        int sw = Math.max(1, (int) (img.getWidth() * k));
        int sh = Math.max(1, (int) (img.getHeight() * k));
        sapShot.setIcon(new ImageIcon(img.getScaledInstance(sw, sh, Image.SCALE_SMOOTH)));
    }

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
        LiveConverter.LiveScript script = current;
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
            // scrollPathToVisible also scrolls horizontally to show the whole (wide) label: keep the tree left-aligned
            treeScroll.getHorizontalScrollBar().setValue(0);
        } finally {
            syncing = false;
        }
        code.highlightLines(target.getStartLine(), target.getEndLine());
        if (flavor == Flavor.SAP) showSapScreen(target);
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
    // Sync with NeoLoad's own User Path tree
    // =====================================================================

    /**
     * Mirrors a selection made in NeoLoad's tree. [names] are the labels of the selected
     * tree path, from the root down (e.g. [Project, User Paths, MyPath, Actions, Tx, /login]).
     * Returns true if the path pointed inside a known User Path.
     */
    boolean syncFromNative(List<String> names) {
        if (names == null || names.isEmpty()) return false;
        if (pathCombo.getItemCount() == 0) {
            pendingNativeNames = new ArrayList<>(names); // project not loaded yet
            return true;
        }
        int idx = -1;
        for (int i = 0; i < names.size(); i++) {
            if (comboContains(names.get(i))) idx = i;
        }
        if (idx < 0) return false;
        String userPath = names.get(idx);
        pendingSelection = new ArrayList<>(names.subList(idx + 1, names.size()));
        if (!userPath.equals(selectedUserPath())) {
            if (loaded == null) {
                pendingUserPath = userPath;
            } else {
                pathCombo.setSelectedItem(userPath); // triggers convertSelected() → applyPendingSelection()
            }
        } else {
            applyPendingSelection();
        }
        return true;
    }

    private boolean comboContains(String name) {
        for (int i = 0; i < pathCombo.getItemCount(); i++) {
            if (pathCombo.getItemAt(i).equals(name)) return true;
        }
        return false;
    }

    /** Selects a node of this panel's own tree by its name path (debug channel: k6select A|B). */
    void selectByNames(List<String> names) {
        pendingSelection = new ArrayList<>(names);
        applyPendingSelection();
    }

    private void applyPendingSelection() {
        LiveConverter.LiveScript script = current;
        if (script == null || working) return;
        List<String> rest = pendingSelection;
        pendingSelection = Collections.emptyList();
        if (rest.isEmpty()) return;

        List<SourceNode> level = script.getNodes();
        SourceNode found = null;
        for (String name : rest) {
            SourceNode m = findByName(level, name);
            if (m == null) m = findDeep(level, name);
            // NeoLoad levels without k6 node (the "Try" / "Catch" containers of a Try…Catch): skipped
            if (m == null) continue;
            found = m;
            level = m.getChildren();
        }
        if (found != null) selectSourceNode(found);
    }

    private static boolean sameName(String a, String b) {
        if (a.equals(b)) return true;
        String x = a.trim().toLowerCase(Locale.ROOT), y = b.trim().toLowerCase(Locale.ROOT);
        if (x.equals(y)) return true;
        // NeoLoad section labels vary with the UI language
        return (isEnd(x) && isEnd(y)) || (isInit(x) && isInit(y));
    }

    private static boolean isEnd(String s) { return s.equals("end") || s.equals("fin"); }
    private static boolean isInit(String s) { return s.equals("init") || s.equals("initialisation"); }

    private static SourceNode findByName(List<SourceNode> level, String name) {
        for (SourceNode n : level) if (sameName(n.getName(), name)) return n;
        return null;
    }

    private static SourceNode findDeep(List<SourceNode> level, String name) {
        Deque<SourceNode> queue = new ArrayDeque<>(level);
        while (!queue.isEmpty()) {
            SourceNode n = queue.poll();
            if (sameName(n.getName(), name)) return n;
            queue.addAll(n.getChildren());
        }
        return null;
    }

    // =====================================================================
    // Actions
    // =====================================================================

    // ---------------------------------------------------------------- Playwright

    private void setPlaywrightMode(com.neotys.k6.playwright.PlaywrightMode mode) {
        if (mode == pwMode) return;
        pwMode = mode;
        java.util.prefs.Preferences.userNodeForPackage(K6LivePanel.class).put("pw.mode", mode.name());
        convertSelected();
    }

    /** Debug channel: pwmode api | browser. */
    void setPlaywrightModeFromDebug(String mode) {
        com.neotys.k6.playwright.PlaywrightMode m = mode.toLowerCase().startsWith("api")
                ? com.neotys.k6.playwright.PlaywrightMode.API : com.neotys.k6.playwright.PlaywrightMode.BROWSER;
        (m == com.neotys.k6.playwright.PlaywrightMode.API ? pwApi : pwBrowser).setSelected(true);
        setPlaywrightMode(m);
    }

    com.neotys.k6.playwright.PlaywrightMode playwrightMode() { return pwMode; }

    /** Opens (or brings back) the Check User Path Playwright window on the displayed User Path. */
    void openPlaywrightCheck() {
        if (loaded == null || selectedUserPath() == null) return;
        if (pwDialog != null && pwDialog.isDisplayable()) {
            pwDialog.setUserPath(selectedUserPath(), pwMode);
            pwDialog.toFront();
            return;
        }
        pwDialog = new PlaywrightCheckDialog(SwingUtilities.getWindowAncestor(this), new PlaywrightCheckDialog.Host() {
            @Override public LiveConverter.LoadedProject project() { return loaded; }
            @Override public LiveConverter.LiveScript script(String userPath, com.neotys.k6.playwright.PlaywrightMode mode) {
                LiveConverter.LiveScript cur = current;
                if (cur != null && cur.getUserPathName().equals(userPath) && mode == pwMode) return cur;
                return converter.convertPlaywright(loaded, userPath, mode);
            }
            @Override public void showInTab(String userPath, com.neotys.k6.playwright.PlaywrightMode mode, int start, int end) {
                if (mode == pwMode && userPath.equals(selectedUserPath()) && current != null && current.getUserPathName().equals(userPath)) {
                    showCodeLines(start, end);
                    return;
                }
                pendingLines = new int[]{start, end};
                if (mode != pwMode) {
                    (mode == com.neotys.k6.playwright.PlaywrightMode.API ? pwApi : pwBrowser).setSelected(true);
                    pwMode = mode;
                }
                if (userPath.equals(selectedUserPath())) convertSelected(); else pathCombo.setSelectedItem(userPath);
            }
        }, selectedUserPath(), pwMode);
        pwDialog.setVisible(true);
    }

    PlaywrightCheckDialog playwrightDialog() { return pwDialog != null && pwDialog.isDisplayable() ? pwDialog : null; }

    private void exportPlaywright() {
        LiveConverter.LoadedProject lp = loaded;
        if (lp == null) return;
        String one = selectedUserPath();
        Object[] choices = one == null ? new Object[]{"Tous les parcours", "Annuler"} : new Object[]{"Ce parcours", "Tous les parcours", "Annuler"};
        int c = JOptionPane.showOptionDialog(this, "Exporter un projet Playwright (modes navigateur et API) :", "Exporter vers Playwright",
                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, playwrightIcon(), choices, choices[0]);
        if (c < 0 || choices[c].equals("Annuler")) return;
        List<String> names = choices[c].equals("Ce parcours") ? Collections.singletonList(one) : lp.getUserPathNames();
        JFileChooser fc = new JFileChooser(projectDir);
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle("Dossier du projet Playwright");
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.nio.file.Path out = fc.getSelectedFile().toPath();
        setStatus("Export Playwright en cours…", false);
        new Thread(() -> {
            try {
                com.neotys.k6.playwright.PlaywrightRunner.Export e = new com.neotys.k6.playwright.PlaywrightRunner()
                        .export(lp.getProjectDir(), lp.getProject(), names, out, java.util.EnumSet.allOf(com.neotys.k6.playwright.PlaywrightMode.class),
                                K6CheckOptionsDialog.Options.load().baseProxy());
                SwingUtilities.invokeLater(() -> setStatus("Projet Playwright exporté : " + e.getFiles().size() + " fichiers dans " + out
                        + (e.getWarnings().isEmpty() ? "" : " (" + e.getWarnings().size() + " remarque(s))") + " — npm install puis npx playwright test", false));
            } catch (Throwable ex) {
                SwingUtilities.invokeLater(() -> setStatus("Export Playwright impossible : " + ex.getMessage(), true));
            }
        }, "Playwright-Export").start();
    }

    /** Writes the .feature of the selected web User Path, or of all of them, into a folder (plus a short README). */
    private void exportGherkin() {
        LiveConverter.LoadedProject lp = loaded;
        if (lp == null) return;
        String one = selectedUserPath();
        Object[] choices = one == null ? new Object[]{"Tous les parcours web", "Annuler"} : new Object[]{"Ce parcours", "Tous les parcours web", "Annuler"};
        int c = JOptionPane.showOptionDialog(this, "Exporter les fichiers Gherkin (.feature) :", "Exporter vers Gherkin",
                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, gherkinIcon(), choices, choices[0]);
        if (c < 0 || choices[c].equals("Annuler")) return;
        List<String> names = choices[c].equals("Ce parcours") ? Collections.singletonList(one) : lp.userPathsUsing(LiveConverter.Protocol.HTTP);
        JFileChooser fc = new JFileChooser(projectDir);
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle("Dossier des fichiers .feature");
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        java.nio.file.Path out = fc.getSelectedFile().toPath();
        setStatus("Export Gherkin en cours…", false);
        new Thread(() -> {
            int written = 0, toConfirm = 0;
            StringBuilder index = new StringBuilder("# Spécifications Gherkin générées depuis NeoLoad\n\nProjet « " + lp.getProject().getName()
                    + " ». Un fichier `.feature` par parcours web ; les étapes « ⚠ à confirmer » sont déduites du nom des transactions.\n\n");
            try {
                Files.createDirectories(out);
                for (String n : names) {
                    LiveConverter.LiveScript s = converter.convertGherkin(lp, n);
                    Files.writeString(out.resolve(s.getFileName()), s.getContent());
                    written++;
                    com.neotys.k6.gherkin.GherkinGenerator.Stats st = s.getGherkinStats();
                    if (st != null) toConfirm += st.getToConfirm();
                    index.append("- `").append(s.getFileName()).append("` — ").append(n)
                         .append(st == null ? "" : " (" + st.getSteps() + " étapes" + (st.getToConfirm() == 0 ? "" : ", " + st.getToConfirm() + " à confirmer") + ")").append("\n");
                }
                Files.writeString(out.resolve("README.md"), index.toString());
                final int w = written, t = toConfirm;
                SwingUtilities.invokeLater(() -> setStatus("Gherkin exporté : " + w + " fichier(s) .feature dans " + out + (t == 0 ? "" : " (⚠ " + t + " étape(s) à confirmer)"), false));
            } catch (Throwable ex) {
                SwingUtilities.invokeLater(() -> setStatus("Export Gherkin impossible : " + ex.getMessage(), true));
            }
        }, "Gherkin-Export").start();
    }

    private void copyScript() {
        if (current == null) return;
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(current.getContent()), null);
        setStatus("Script copié dans le presse-papiers", false);
    }

    private void saveScript() {
        if (current == null) return;
        JFileChooser fc = new JFileChooser(projectDir);
        fc.setSelectedFile(new File(projectDir != null ? projectDir : ".", current.getFileName()));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        try {
            Files.writeString(fc.getSelectedFile().toPath(), current.getContent());
            setStatus("Script enregistré : " + fc.getSelectedFile().getName(), false);
        } catch (Exception ex) {
            setStatus("Enregistrement impossible : " + ex.getMessage(), true);
        }
    }

    // =====================================================================
    // Rendering
    // =====================================================================

    static final class NodeRenderer extends DefaultTreeCellRenderer {
        private final Map<String, Icon> icons = new HashMap<>();
        private Map<String, List<ConversionIssue>> errors = Collections.emptyMap();
        private Map<SourceNode, Integer> occurrences = Collections.emptyMap();

        void setErrors(Map<String, List<ConversionIssue>> errors) { this.errors = errors; }
        void setOccurrences(Map<SourceNode, Integer> occurrences) { this.occurrences = occurrences; }

        @Override
        public Component getTreeCellRendererComponent(JTree tree, Object value, boolean sel, boolean expanded,
                                                      boolean leaf, int row, boolean hasFocus) {
            super.getTreeCellRendererComponent(tree, value, sel, expanded, leaf, row, hasFocus);
            Object uo = value instanceof DefaultMutableTreeNode ? ((DefaultMutableTreeNode) value).getUserObject() : null;
            if (uo instanceof SourceNode) {
                SourceNode n = (SourceNode) uo;
                String detail = n.getDetail();
                if ("request".equals(n.getKind()) && detail != null) {
                    String method = NodeIcons.method(n);
                    String url = detail.length() > method.length() ? detail.substring(method.length()).trim() : "";
                    detail = url.equals(n.getName()) ? method : detail;
                }
                String lines = n.getStartLine() == n.getEndLine()
                        ? "l. " + n.getStartLine() : "l. " + n.getStartLine() + "–" + n.getEndLine();
                Integer occ = occurrences.get(n);
                List<ConversionIssue> errs = errors.get(nodeKey(n.getKind(), n.getName(), occ == null ? 0 : occ));
                if (errs != null) {
                    // red remark: a variable used/extracted here is not converted
                    StringBuilder vars = new StringBuilder();
                    for (ConversionIssue e : errs) if (e.getVariable() != null) vars.append(vars.length() > 0 ? ", " : "").append("${").append(e.getVariable()).append("}");
                    setText("<html><font color='#c62828'><b>" + esc(n.getName()) + "</b> ✖ "
                            + (vars.length() > 0 ? esc(vars.toString()) + " non résolue" + (errs.size() > 1 ? "s" : "") : "erreur de conversion") + "</font>"
                            + " <font color='#b0b0b0' size='-2'>" + lines + "</font></html>");
                    StringBuilder tip = new StringBuilder("<html><b>Erreur de conversion</b>");
                    for (ConversionIssue e : errs) tip.append("<br>• ").append(esc(e.getMessage()));
                    setToolTipText(tip + "</html>");
                    setIcon(icons.computeIfAbsent("error", k -> NodeIcons.error()));
                    return this;
                }
                setText("<html>" + esc(n.getName())
                        + (detail != null && !detail.isEmpty() && !detail.equals(n.getName())
                            ? " <font color='#8a8a8a'>" + esc(detail) + "</font>" : "")
                        + " <font color='#b0b0b0' size='-2'>" + lines + "</font></html>");
                setToolTipText(n.getKind() + (detail != null ? " — " + detail : "") + " → K6 " + lines
                        + (isCredentials(n.getKind()) ? " (à fournir au lancement, jamais copié depuis NeoLoad)" : ""));
                setIcon(icons.computeIfAbsent(iconKey(n), k -> NodeIcons.create(n)));
            }
            return this;
        }

        private static String iconKey(SourceNode n) {
            if ("request".equals(n.getKind())) return "request:" + NodeIcons.method(n);
            if ("sap".equals(n.getKind())) return "sap:" + (n.getDetail() == null ? "" : n.getDetail().split(" ")[0]);
            return n.getKind();
        }

        private static String esc(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }
    }

    /** Small programmatic icons, one per NeoLoad element kind. */
    static final class NodeIcons {
        /** Red circle with a white cross: element with a conversion error. */
        static Icon error() {
            BufferedImage img = new BufferedImage(18, 16, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(ERROR_RED);
            g.fillOval(2, 1, 14, 14);
            g.setColor(Color.WHITE);
            g.setStroke(new BasicStroke(2f));
            g.drawLine(6, 5, 12, 11);
            g.drawLine(12, 5, 6, 11);
            g.dispose();
            return new ImageIcon(img);
        }

        static String method(SourceNode n) {
            String d = n.getDetail();
            if (d == null) return "GET";
            int sp = d.indexOf(' ');
            return (sp > 0 ? d.substring(0, sp) : d).toUpperCase(Locale.ROOT);
        }

        static Icon create(SourceNode n) {
            BufferedImage img = new BufferedImage(18, 16, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            switch (n.getKind()) {
                case "init": case "actions": case "end": folder(g, new Color(96, 125, 139)); break;
                case "transaction": folder(g, new Color(241, 180, 44)); break;
                case "request": badge(g, methodColor(method(n)), method(n).substring(0, 1)); break;
                case "delay": case "thinktime": clock(g); break;
                case "loop": case "while": loop(g, "while".equals(n.getKind()) ? new Color(0, 137, 123) : new Color(67, 160, 71)); break;
                case "if": badge(g, new Color(121, 85, 72), "?"); break;
                case "switch": badge(g, new Color(121, 85, 72), "≡"); break;
                case "javascript": badge(g, new Color(240, 180, 0), "JS"); break;
                case "kafka": badge(g, new Color(35, 35, 35), "K"); break;
                case "sql": badge(g, SQL_BLUE, "SQL"); break;
                case "sql-connection": plug(g, new Color(46, 150, 80)); break;
                case "sql-disconnection": plug(g, new Color(200, 40, 40)); break;
                case "kafka-config": gear(g, KAFKA_GREEN); break;
                case "sql-config": gear(g, SQL_BLUE); break;
                case "kafka-credentials": case "sql-credentials": case "sap-credentials": key(g, CREDENTIALS_AMBER); break;
                case "try": badge(g, new Color(121, 85, 72), "{}"); break;
                case "sap": sapIcon(g, n.getDetail()); break;
                case "sap-config": gear(g, SAP_PURPLE); break;
                case "sap-connection": plug(g, SAP_PURPLE); break;
                case "sap-session": badge(g, SAP_PURPLE, "S"); break;
                case "kafka-tls": lock(g, KAFKA_GREEN); break;
                case "kafka-brokers": badge(g, KAFKA_GREEN, "B"); break;
                case "kafka-registry": badge(g, KAFKA_GREEN, "R"); break;
                case "kafka-producer": badge(g, KAFKA_GREEN, "P"); break;
                case "sql-connection-config": plug(g, SQL_BLUE); break;
                case "sql-open": badge(g, SQL_BLUE, "DSN"); break;
                case "sql-helpers": badge(g, SQL_BLUE, "fx"); break;
                // Runtime (scenario) nodes
                case "scenario": gear(g, ACCENT); break;
                case "options": badge(g, ACCENT, "{ }"); break;
                case "population": people(g, new Color(96, 125, 139)); break;
                case "load-policy": chart(g, ACCENT); break;
                case "duration-policy": clock(g); break;
                case "start-stop": badge(g, new Color(121, 85, 72), "▶"); break;
                case "thresholds": badge(g, new Color(200, 40, 40), "SLA"); break;
                case "imports": badge(g, new Color(0, 51, 179), "im"); break;
                case "exec-functions": case "exec": badge(g, new Color(122, 62, 157), "fn"); break;
                case "lifecycle": badge(g, new Color(96, 125, 139), "S/T"); break;
                default: badge(g, new Color(120, 120, 120), "•"); break;
            }
            g.dispose();
            return new ImageIcon(img);
        }

        private static Color methodColor(String m) {
            switch (m) {
                case "POST": return ACCENT;
                case "PUT": case "PATCH": return new Color(30, 110, 200);
                case "DELETE": return new Color(200, 40, 40);
                default: return new Color(46, 150, 80);
            }
        }

        /** SAP action: purple badge whose label depends on the action (detail "SapSetText wnd[0]/…"). */
        private static void sapIcon(Graphics2D g, String detail) {
            String a = detail == null ? "" : detail.split(" ")[0];
            switch (a) {
                case "SapConnect": plug(g, new Color(46, 150, 80)); return;
                case "SapClose": case "SapCloseAllSessions": plug(g, new Color(200, 40, 40)); return;
                case "SapSetText": badge(g, SAP_PURPLE, "Ab"); return;
                case "SapPress": badge(g, SAP_PURPLE, "⏎"); return;
                case "SapFocus": badge(g, new Color(150, 130, 220), "I"); return;
                case "SapRead": badge(g, SAP_PURPLE, "R"); return;
                case "SapSelect": case "SapUnselect": badge(g, SAP_PURPLE, "✓"); return;
                case "SapDoubleClick": badge(g, SAP_PURPLE, "2x"); return;
                default: badge(g, SAP_PURPLE, "S");
            }
        }

        private static void folder(Graphics2D g, Color c) {
            g.setColor(c);
            g.fillRoundRect(1, 4, 16, 10, 3, 3);
            g.fillRoundRect(1, 2, 7, 4, 2, 2);
            g.setColor(new Color(255, 255, 255, 90));
            g.fillRect(2, 6, 14, 1);
        }

        private static void badge(Graphics2D g, Color c, String text) {
            g.setColor(c);
            g.fillRoundRect(1, 1, 16, 14, 5, 5);
            g.setColor(Color.WHITE);
            g.setFont(new Font("SansSerif", Font.BOLD, text.length() > 2 ? 6 : text.length() > 1 ? 8 : 10));
            FontMetrics fm = g.getFontMetrics();
            g.drawString(text, 9 - fm.stringWidth(text) / 2, 8 + fm.getAscent() / 2 - 1);
        }

        /** Two heads: population. */
        private static void people(Graphics2D g, Color c) {
            g.setColor(c);
            g.fillOval(3, 1, 6, 6);
            g.fillRoundRect(1, 8, 10, 7, 4, 4);
            g.setColor(c.brighter());
            g.fillOval(10, 2, 5, 5);
            g.fillRoundRect(9, 8, 8, 7, 4, 4);
        }

        /** Rising step chart: load variation policy. */
        private static void chart(Graphics2D g, Color c) {
            g.setColor(new Color(120, 120, 120));
            g.drawLine(2, 14, 16, 14);
            g.drawLine(2, 2, 2, 14);
            g.setColor(c);
            g.setStroke(new BasicStroke(2f));
            int[] xs = {3, 6, 6, 10, 10, 15}; int[] ys = {12, 12, 8, 8, 4, 4};
            g.drawPolyline(xs, ys, 6);
        }

        /** Gear: configuration block. */
        private static void gear(Graphics2D g, Color c) {
            g.setColor(c);
            g.setStroke(new BasicStroke(3f));
            g.drawOval(4, 3, 10, 10);
            g.setStroke(new BasicStroke(2f));
            for (int i = 0; i < 8; i++) {
                double a = i * Math.PI / 4;
                int x1 = (int) Math.round(9 + 5 * Math.cos(a)), y1 = (int) Math.round(8 + 5 * Math.sin(a));
                int x2 = (int) Math.round(9 + 7.5 * Math.cos(a)), y2 = (int) Math.round(8 + 7.5 * Math.sin(a));
                g.drawLine(x1, y1, x2, y2);
            }
            g.setColor(Color.WHITE);
            g.fillOval(7, 6, 4, 4);
        }

        /** Key: credentials. */
        private static void key(Graphics2D g, Color c) {
            g.setColor(c);
            g.setStroke(new BasicStroke(2f));
            g.drawOval(1, 4, 7, 7);
            g.drawLine(8, 8, 17, 8);
            g.drawLine(14, 8, 14, 12);
            g.drawLine(17, 8, 17, 11);
        }

        /** Padlock: TLS. */
        private static void lock(Graphics2D g, Color c) {
            g.setColor(c);
            g.setStroke(new BasicStroke(2f));
            g.drawArc(5, 1, 8, 9, 0, 180);
            g.fillRoundRect(3, 7, 12, 9, 3, 3);
            g.setColor(Color.WHITE);
            g.fillOval(8, 10, 3, 3);
        }

        /** Database cylinder with a coloured connector dot (SQL connection / disconnection). */
        private static void plug(Graphics2D g, Color c) {
            g.setColor(new Color(51, 103, 145));
            g.fillOval(2, 1, 11, 4);
            g.fillRect(2, 3, 11, 9);
            g.fillOval(2, 10, 11, 4);
            g.setColor(new Color(255, 255, 255, 110));
            g.fillOval(2, 1, 11, 4);
            g.setColor(c);
            g.fillOval(11, 9, 7, 7);
        }

        private static void clock(Graphics2D g) {
            g.setColor(new Color(90, 90, 90));
            g.setStroke(new BasicStroke(1.5f));
            g.drawOval(2, 1, 13, 13);
            g.drawLine(9, 8, 9, 4);
            g.drawLine(9, 8, 12, 10);
        }

        private static void loop(Graphics2D g, Color c) {
            g.setColor(c);
            g.setStroke(new BasicStroke(2f));
            g.drawArc(3, 2, 12, 12, 30, 290);
            int[] xs = {13, 17, 14}; int[] ys = {2, 5, 7};
            g.fillPolygon(xs, ys, 3);
        }
    }
}

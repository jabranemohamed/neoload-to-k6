package com.neotys.k6.gui;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Paths;

/**
 * Injects K6 export into NeoLoad's Swing GUI.
 *
 * Three injection points:
 * 1. "Outils" menu → "Exporter vers K6..."
 * 2. User Path tree right-click → adds item to NeoLoad's OWN popup menu
 * 3. Design view → "K6" tab after "Monitors & Connectors" (see K6DesignTabInjector)
 */
public class NeoLoadGuiInjector {

    private static JFrame mainFrame;
    private static Icon k6Icon;
    private static Icon claudeIcon;

    /**
     * Loads the K6 logo icon, with a programmatic fallback.
     */
    static Icon loadK6Icon() {
        if (k6Icon != null) return k6Icon;

        // Try loading from resources
        try {
            InputStream is = NeoLoadGuiInjector.class.getResourceAsStream("/icons/k6-16.png");
            if (is != null) {
                BufferedImage img = ImageIO.read(is);
                is.close();
                if (img != null) {
                    k6Icon = new ImageIcon(img);
                    NeoLoadK6Agent.log("K6 icon loaded from resources");
                    return k6Icon;
                }
            }
        } catch (Exception e) {
            NeoLoadK6Agent.log("Failed to load icon from resources: " + e.getMessage());
        }

        // Fallback: draw K6 icon programmatically (orange rounded rect with "K6")
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        // K6 orange background
        g2.setColor(new Color(255, 103, 29)); // K6 brand orange #FF671D
        g2.fillRoundRect(0, 0, 16, 16, 4, 4);

        // White "K6" text
        g2.setColor(Color.WHITE);
        g2.setFont(new Font("SansSerif", Font.BOLD, 10));
        g2.drawString("K6", 1, 12);
        g2.dispose();

        k6Icon = new ImageIcon(img);
        NeoLoadK6Agent.log("K6 icon generated programmatically");
        return k6Icon;
    }

    private static final java.util.Map<Color, Icon> tintedIcons = new java.util.HashMap<>();

    /**
     * The K6 icon recoloured: every saturated (orange) pixel takes the hue/saturation of
     * [tint], keeping its own brightness; white/grey pixels (the logo) are left as is.
     */
    static Icon loadK6Icon(Color tint) {
        if (tint == null) return loadK6Icon();
        Icon cached = tintedIcons.get(tint);
        if (cached != null) return cached;
        Icon base = loadK6Icon();
        BufferedImage src = new BufferedImage(base.getIconWidth(), base.getIconHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = src.createGraphics();
        base.paintIcon(null, g, 0, 0);
        g.dispose();
        float[] t = Color.RGBtoHSB(tint.getRed(), tint.getGreen(), tint.getBlue(), null);
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < src.getHeight(); y++) {
            for (int x = 0; x < src.getWidth(); x++) {
                int argb = src.getRGB(x, y);
                int a = (argb >>> 24);
                if (a == 0) { out.setRGB(x, y, argb); continue; }
                float[] hsb = Color.RGBtoHSB((argb >> 16) & 0xff, (argb >> 8) & 0xff, argb & 0xff, null);
                if (hsb[1] < 0.25f) { out.setRGB(x, y, argb); continue; } // white / grey: keep
                int rgb = Color.HSBtoRGB(t[0], Math.max(t[1], hsb[1] * 0.9f), hsb[2] * t[2]);
                out.setRGB(x, y, (a << 24) | (rgb & 0xffffff));
            }
        }
        Icon icon = new ImageIcon(out);
        tintedIcons.put(tint, icon);
        return icon;
    }

    /**
     * Claude AI icon (warm brown/beige circle with "AI").
     */
    private static Icon loadClaudeIcon() {
        if (claudeIcon != null) return claudeIcon;
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setColor(new Color(212, 165, 116)); // Claude brand warm tone
        g2.fillRoundRect(0, 0, 16, 16, 4, 4);
        g2.setColor(Color.WHITE);
        g2.setFont(new Font("SansSerif", Font.BOLD, 9));
        g2.drawString("AI", 2, 12);
        g2.dispose();
        claudeIcon = new ImageIcon(img);
        return claudeIcon;
    }

    // ============================
    // RESULTS ANALYZER DIALOG
    // ============================

    private static void showAnalyzeDialog() {
        NeoLoadK6Agent.log("showAnalyzeDialog");

        String projectDir = detectProjectDir();

        JDialog dialog = new JDialog(mainFrame, "Analyser les résultats avec Claude AI", true);
        dialog.setSize(600, 320);
        dialog.setLocationRelativeTo(mainFrame);
        dialog.setLayout(new BorderLayout(10, 10));

        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(15, 15, 10, 15));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(5, 5, 5, 5);

        // Title
        gbc.gridx = 0; gbc.gridy = 0; gbc.gridwidth = 3;
        panel.add(new JLabel("<html><b style='font-size:14px'>Analyser les résultats avec Claude AI</b></html>"), gbc);

        // Results directory — dropdown of valid results
        gbc.gridy = 1; gbc.gridwidth = 1; gbc.weightx = 0;
        panel.add(new JLabel("Résultat de test :"), gbc);

        // Find all valid results with summary reports
        java.util.List<java.io.File> validResults = new java.util.ArrayList<>();
        if (projectDir != null) {
            java.io.File resultsDir = new java.io.File(projectDir, "results");
            if (resultsDir.exists()) {
                java.io.File[] resultDirs = resultsDir.listFiles(f ->
                        f.isDirectory() && f.getName().startsWith("result_")
                                && new java.io.File(f, "summary/index_files/summary.html").exists());
                if (resultDirs != null) {
                    java.util.Arrays.sort(resultDirs, (a, b) ->
                            Long.compare(b.lastModified(), a.lastModified()));
                    validResults.addAll(java.util.Arrays.asList(resultDirs));
                }
            }
        }

        // Build labels for dropdown: "result_UUID (date)"
        String[] resultLabels = validResults.stream().map(f -> {
            String date = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date(f.lastModified()));
            String shortId = f.getName().replace("result_", "").substring(0, 8);
            return date + " — " + shortId + "...";
        }).toArray(String[]::new);

        JComboBox<String> resultCombo = new JComboBox<>(resultLabels.length > 0 ? resultLabels : new String[]{"Aucun résultat trouvé"});
        resultCombo.setEnabled(resultLabels.length > 0);
        gbc.gridx = 1; gbc.gridwidth = 2; gbc.weightx = 1;
        panel.add(resultCombo, gbc);

        NeoLoadK6Agent.log("Found " + validResults.size() + " valid results");

        // Claude Code info
        gbc.gridx = 0; gbc.gridy = 2; gbc.gridwidth = 1; gbc.weightx = 0;
        panel.add(new JLabel("Moteur IA :"), gbc);
        gbc.gridx = 1; gbc.gridwidth = 2; gbc.weightx = 1;
        panel.add(new JLabel("<html><b>Claude Code</b> (votre abonnement)</html>"), gbc);

        gbc.gridx = 0; gbc.gridy = 3; gbc.gridwidth = 3;
        panel.add(new JLabel("<html><i>Utilise votre session Claude Code. Aucune clé requise. Réponse en ~5s.</i></html>"), gbc);

        dialog.add(panel, BorderLayout.CENTER);

        // Buttons
        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton cancelBtn = new JButton("Annuler");
        cancelBtn.addActionListener(e -> dialog.dispose());
        JButton launchBtn = new JButton("  Lancer l'analyse  ");
        launchBtn.setFont(launchBtn.getFont().deriveFont(Font.BOLD));
        launchBtn.addActionListener(e -> {
            int selectedIdx = resultCombo.getSelectedIndex();
            String resultPath = (selectedIdx >= 0 && selectedIdx < validResults.size())
                    ? validResults.get(selectedIdx).getAbsolutePath() : "";
            if (resultPath.isEmpty() || validResults.isEmpty()) {
                JOptionPane.showMessageDialog(dialog, "Aucun résultat de test valide trouvé.", "Erreur", JOptionPane.WARNING_MESSAGE);
                return;
            }
            dialog.dispose();
            launchAnalyzerClaudeCode(resultPath);
        });
        btnPanel.add(cancelBtn);
        btnPanel.add(launchBtn);
        dialog.add(btnPanel, BorderLayout.SOUTH);

        dialog.setVisible(true);
    }

    static String detectClaudeCode() {
        // macOS, Linux and Windows (claude.exe, %APPDATA%\\npm\\claude.cmd...), CLAUDE_CODE_PATH, PATH, login shell
        String p = com.neotys.k6.ai.ClaudeCodeLocator.find(null);
        NeoLoadK6Agent.log(p != null ? "Claude Code found at: " + p : "Claude Code not found");
        return p;
    }

    private static void launchAnalyzerClaudeCode(String resultPath) {
        String claudePath = detectClaudeCode();
        // launched by NeoLoad, Claude Code needs its own sign-in (the Claude application signs in only the one it runs)
        com.neotys.k6.ai.ClaudeCodeLocator.AuthStatus auth = claudePath == null ? null : com.neotys.k6.ai.ClaudeCodeLocator.authStatus(claudePath);
        if (auth != null && !auth.getLoggedIn()) {
            int c = JOptionPane.showConfirmDialog(mainFrame, "Claude Code n'est pas connecté à votre compte Claude : l'analyse échouerait.\n"
                    + "Ouvrir la connexion maintenant ? (une seule fois, dans le navigateur, puis relancez l'analyse)",
                    "Analyse avec Claude", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (c == JOptionPane.YES_OPTION) {
                try { new ProcessBuilder(com.neotys.k6.ai.ClaudeCodeLocator.loginCommand(claudePath)).start(); }
                catch (Exception ex) { NeoLoadK6Agent.log("Claude Code login console not opened: " + ex); }
            }
            return;
        }
        NeoLoadK6Agent.log("Launching Claude Code analyzer: " + resultPath);
        JDialog progress = new JDialog(mainFrame, "Chargement...", false);
        progress.setSize(350, 80);
        progress.setLocationRelativeTo(mainFrame);
        JProgressBar bar = new JProgressBar(); bar.setIndeterminate(true);
        JPanel p = new JPanel(new BorderLayout(10, 10));
        p.setBorder(BorderFactory.createEmptyBorder(15, 15, 15, 15));
        p.add(new JLabel("Analyse avec Claude Code..."), BorderLayout.NORTH);
        p.add(bar, BorderLayout.CENTER);
        progress.add(p); progress.setVisible(true);

        new Thread(() -> {
            try {
                com.neotys.k6.analyzer.AnalyzerLauncher.launchWithClaudeCode(
                        Paths.get(resultPath), claudePath);
                SwingUtilities.invokeLater(() -> { progress.dispose(); NeoLoadK6Agent.log("Claude Code analyzer launched"); });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Claude Code analyzer error: " + ex.getMessage());
                SwingUtilities.invokeLater(() -> {
                    progress.dispose();
                    JOptionPane.showMessageDialog(mainFrame,
                            "<html>Erreur : " + ex.getMessage() + "</html>",
                            "Erreur", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "ClaudeCode-Launch").start();
    }

    private static String[] detectOllamaModels() {
        try {
            var client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(2)).build();
            var request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("http://127.0.0.1:11434/api/tags"))
                    .GET().timeout(java.time.Duration.ofSeconds(2)).build();
            var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                // Simple regex parsing to avoid Gson dependency in GUI module
                String body = response.body();
                java.util.List<String> modelNames = new java.util.ArrayList<>();
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(body);
                while (m.find()) {
                    modelNames.add(m.group(1));
                }
                if (!modelNames.isEmpty()) {
                    NeoLoadK6Agent.log("Ollama models detected: " + modelNames);
                    return modelNames.toArray(new String[0]);
                }
            }
        } catch (Exception e) {
            NeoLoadK6Agent.log("Ollama not reachable: " + e.getMessage());
        }
        return new String[]{"llama3.2:3b"};
    }

    private static void launchAnalyzerGemini(String resultPath, String apiKey) {
        NeoLoadK6Agent.log("Launching Gemini analyzer: " + resultPath);
        JDialog progress = new JDialog(mainFrame, "Chargement...", false);
        progress.setSize(350, 80);
        progress.setLocationRelativeTo(mainFrame);
        JProgressBar bar = new JProgressBar(); bar.setIndeterminate(true);
        JPanel p = new JPanel(new BorderLayout(10, 10));
        p.setBorder(BorderFactory.createEmptyBorder(15, 15, 15, 15));
        p.add(new JLabel("Connexion à Google Gemini..."), BorderLayout.NORTH);
        p.add(bar, BorderLayout.CENTER);
        progress.add(p); progress.setVisible(true);

        new Thread(() -> {
            try {
                com.neotys.k6.analyzer.AnalyzerLauncher.launchWithGemini(
                        Paths.get(resultPath), apiKey);
                SwingUtilities.invokeLater(() -> {
                    progress.dispose();
                    NeoLoadK6Agent.log("Gemini analyzer launched");
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Gemini analyzer error: " + ex.getMessage());
                ex.printStackTrace(NeoLoadK6Agent.LOG);
                SwingUtilities.invokeLater(() -> {
                    progress.dispose();
                    JOptionPane.showMessageDialog(mainFrame,
                            "<html>Erreur Gemini : <b>" + ex.getClass().getSimpleName()
                                    + "</b><br/>" + ex.getMessage() + "</html>",
                            "Erreur", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "Gemini-Launch").start();
    }

    private static void launchAnalyzerOllama(String resultPath, String model) {
        NeoLoadK6Agent.log("Launching Ollama analyzer: " + resultPath + " model=" + model);
        JDialog progress = new JDialog(mainFrame, "Chargement...", false);
        progress.setSize(350, 80);
        progress.setLocationRelativeTo(mainFrame);
        JProgressBar bar = new JProgressBar(); bar.setIndeterminate(true);
        JPanel p = new JPanel(new BorderLayout(10, 10));
        p.setBorder(BorderFactory.createEmptyBorder(15, 15, 15, 15));
        p.add(new JLabel("Analyse avec Ollama (" + model + ")..."), BorderLayout.NORTH);
        p.add(bar, BorderLayout.CENTER);
        progress.add(p); progress.setVisible(true);

        new Thread(() -> {
            try {
                com.neotys.k6.analyzer.AnalyzerLauncher.launchWithOllama(
                        Paths.get(resultPath), model, "http://127.0.0.1:11434");
                SwingUtilities.invokeLater(() -> {
                    progress.dispose();
                    NeoLoadK6Agent.log("Ollama analyzer launched");
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Ollama analyzer error: " + ex.getMessage());
                ex.printStackTrace(NeoLoadK6Agent.LOG);
                SwingUtilities.invokeLater(() -> {
                    progress.dispose();
                    JOptionPane.showMessageDialog(mainFrame,
                            "<html>Erreur : <b>" + ex.getClass().getSimpleName()
                                    + "</b><br/>" + ex.getMessage()
                                    + "<br/><br/><i>Assurez-vous qu'Ollama est lancé : <code>ollama serve</code></i></html>",
                            "Erreur Analyse", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "Ollama-Launch").start();
    }

    private static void launchAnalyzer(String resultPath, String apiKey) {
        NeoLoadK6Agent.log("Launching analyzer for: " + resultPath);

        // Show progress
        JDialog progress = new JDialog(mainFrame, "Chargement...", false);
        progress.setSize(350, 80);
        progress.setLocationRelativeTo(mainFrame);
        JProgressBar bar = new JProgressBar(); bar.setIndeterminate(true);
        JPanel p = new JPanel(new BorderLayout(10, 10));
        p.setBorder(BorderFactory.createEmptyBorder(15, 15, 15, 15));
        p.add(new JLabel("Analyse des résultats NeoLoad..."), BorderLayout.NORTH);
        p.add(bar, BorderLayout.CENTER);
        progress.add(p); progress.setVisible(true);

        new Thread(() -> {
            try {
                com.neotys.k6.analyzer.AnalyzerLauncher.launch(
                        Paths.get(resultPath), apiKey);

                SwingUtilities.invokeLater(() -> {
                    progress.dispose();
                    NeoLoadK6Agent.log("Analyzer launched successfully");
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Analyzer error: " + ex.getMessage());
                ex.printStackTrace(NeoLoadK6Agent.LOG);
                SwingUtilities.invokeLater(() -> {
                    progress.dispose();
                    JOptionPane.showMessageDialog(mainFrame,
                            "<html>Erreur : <b>" + ex.getClass().getSimpleName()
                                    + "</b><br/>" + ex.getMessage() + "</html>",
                            "Erreur Analyse", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "Analyzer-Launch").start();
    }

    /**
     * @return true if injection succeeded
     */
    public static boolean inject() {
        mainFrame = findNeoLoadFrame();
        if (mainFrame == null) {
            NeoLoadK6Agent.log("NeoLoad frame not found yet");
            return false;
        }

        NeoLoadK6Agent.log("Found frame: " + mainFrame.getTitle());

        boolean menuOk = injectToolsMenu();
        boolean treeOk = injectTreePopup(mainFrame.getContentPane());

        // 3. "K6" tab in the Design view (live preview of the selected User Path)
        SwingUtilities.invokeLater(() -> {
            try {
                K6DesignTabInjector.install(mainFrame);
            } catch (Throwable t) {
                NeoLoadK6Agent.log("K6 tab injection failed: " + t);
                t.printStackTrace(NeoLoadK6Agent.LOG);
            }
        });

        return menuOk; // Menu is the minimum requirement
    }

    // =========================
    // 1. TOOLS MENU INJECTION
    // =========================

    private static boolean injectToolsMenu() {
        JMenuBar menuBar = mainFrame.getJMenuBar();
        if (menuBar == null) {
            NeoLoadK6Agent.log("No menu bar");
            return false;
        }

        // Check if already injected
        for (int i = 0; i < menuBar.getMenuCount(); i++) {
            JMenu menu = menuBar.getMenu(i);
            if (menu != null) {
                for (int j = 0; j < menu.getItemCount(); j++) {
                    JMenuItem item = menu.getItem(j);
                    if (item != null && "Exporter vers K6...".equals(item.getText())) {
                        NeoLoadK6Agent.log("Already injected in menu");
                        return true;
                    }
                }
            }
        }

        // Find "Outils" or "Tools" menu
        JMenu toolsMenu = null;
        for (int i = 0; i < menuBar.getMenuCount(); i++) {
            JMenu menu = menuBar.getMenu(i);
            if (menu != null) {
                String text = menu.getText();
                NeoLoadK6Agent.log("Menu[" + i + "]: '" + text + "'");
                if ("Outils".equals(text) || "Tools".equals(text)) {
                    toolsMenu = menu;
                }
            }
        }

        if (toolsMenu == null) {
            NeoLoadK6Agent.log("'Outils' menu not found");
            return false;
        }

        toolsMenu.addSeparator();
        JMenuItem exportItem = new JMenuItem("Exporter vers K6...");
        exportItem.setIcon(loadK6Icon());
        exportItem.addActionListener(e -> showExportDialog(null));
        toolsMenu.add(exportItem);

        JMenuItem analyzeItem = new JMenuItem("Analyser les résultats avec Claude...");
        analyzeItem.setIcon(loadClaudeIcon());
        analyzeItem.addActionListener(e -> showAnalyzeDialog());
        toolsMenu.add(analyzeItem);

        NeoLoadK6Agent.log("✅ 'Exporter vers K6...' added to Outils menu");
        return true;
    }

    // ====================================
    // 2. TREE RIGHT-CLICK POPUP INJECTION
    // ====================================

    private static boolean injectTreePopup(Container container) {
        // Find ALL JTree instances and hook into their popup menus
        java.util.List<JTree> trees = new java.util.ArrayList<>();
        findAllJTrees(container, trees);

        NeoLoadK6Agent.log("Found " + trees.size() + " JTree(s)");

        for (JTree tree : trees) {
            hookTreePopup(tree);
        }

        // Also set up a global AWTEventListener to catch popup menus as they appear
        Toolkit.getDefaultToolkit().addAWTEventListener(event -> {
            if (event instanceof ContainerEvent) {
                ContainerEvent ce = (ContainerEvent) event;
                if (ce.getID() == ContainerEvent.COMPONENT_ADDED) {
                    Component child = ce.getChild();
                    if (child instanceof JPopupMenu) {
                        handlePopupShown((JPopupMenu) child);
                    }
                }
            }
        }, AWTEvent.CONTAINER_EVENT_MASK);

        // Also listen for any popup menu becoming visible
        Toolkit.getDefaultToolkit().addAWTEventListener(event -> {
            if (event instanceof WindowEvent) {
                WindowEvent we = (WindowEvent) event;
                if (we.getID() == WindowEvent.WINDOW_OPENED) {
                    Window w = we.getWindow();
                    if (w instanceof JWindow) {
                        // Popup menus appear in JWindows
                        injectIntoVisiblePopup((JWindow) w);
                    }
                }
            }
        }, AWTEvent.WINDOW_EVENT_MASK);

        NeoLoadK6Agent.log("AWTEventListener installed for popup detection");
        return true;
    }

    /**
     * When NeoLoad shows its own popup menu on the tree,
     * we intercept it and add our item.
     */
    private static void handlePopupShown(JPopupMenu popup) {
        // Check if this popup belongs to a JTree (User Path tree)
        Component invoker = popup.getInvoker();
        if (!(invoker instanceof JTree)) return;

        JTree tree = (JTree) invoker;
        TreePath selPath = tree.getSelectionPath();
        if (selPath == null) return;

        // Check if it's a User Path node (depth 2 or 3 in the tree)
        if (selPath.getPathCount() < 2) return;

        // Check if "Exporter vers K6" is already in this popup
        for (int i = 0; i < popup.getComponentCount(); i++) {
            Component c = popup.getComponent(i);
            if (c instanceof JMenuItem && "Exporter vers K6...".equals(((JMenuItem) c).getText())) {
                return; // Already there
            }
        }

        String nodeName = selPath.getLastPathComponent().toString();
        NeoLoadK6Agent.log("Adding K6 export to popup for: " + nodeName);

        popup.addSeparator();
        JMenuItem k6Item = new JMenuItem("Exporter vers K6...");
        k6Item.setIcon(loadK6Icon());
        k6Item.setFont(k6Item.getFont().deriveFont(Font.BOLD));
        k6Item.addActionListener(e -> showExportDialog(nodeName));
        popup.add(k6Item);
        JMenuItem aiItem = new JMenuItem("Créer le script k6 avec Claude (corrélation)…");
        aiItem.setIcon(loadK6Icon(new Color(204, 120, 92)));
        aiItem.setToolTipText("Claude Code corrèle le script k6 du parcours, le rejoue avec k6 et rend un rapport");
        aiItem.addActionListener(e -> K6ClaudeCorrelationDialog.open(mainFrame, nodeName));
        popup.add(aiItem);
    }

    private static void injectIntoVisiblePopup(JWindow window) {
        for (Component c : window.getContentPane().getComponents()) {
            if (c instanceof JPopupMenu) {
                handlePopupShown((JPopupMenu) c);
            }
            // JPopupMenu is often inside a JPanel inside a JLayeredPane
            if (c instanceof Container) {
                for (Component cc : ((Container) c).getComponents()) {
                    if (cc instanceof JPopupMenu) {
                        handlePopupShown((JPopupMenu) cc);
                    }
                }
            }
        }
    }

    private static void hookTreePopup(JTree tree) {
        // Add a component listener to detect when popup menus are set
        tree.addPropertyChangeListener("componentPopupMenu", evt -> {
            if (evt.getNewValue() instanceof JPopupMenu) {
                NeoLoadK6Agent.log("Tree popup menu set via property");
            }
        });

        // Also add a hierarchy listener to catch dynamically added popups
        tree.addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
                JPopupMenu popup = tree.getComponentPopupMenu();
                if (popup != null) {
                    handlePopupShown(popup);
                }
            }
        });

        NeoLoadK6Agent.log("Hooked tree: " + tree.getClass().getName());
    }

    // ==================
    // 3. EXPORT DIALOG
    // ==================

    static void showExportDialog(String userPathName) {
        NeoLoadK6Agent.log("showExportDialog for: " + userPathName);

        String projectDir = detectProjectDir();

        JDialog dialog = new JDialog(mainFrame, "Exporter vers K6", true);
        dialog.setSize(600, 380);
        dialog.setLocationRelativeTo(mainFrame);
        dialog.setLayout(new BorderLayout(10, 10));

        JPanel mainPanel = new JPanel(new GridBagLayout());
        mainPanel.setBorder(BorderFactory.createEmptyBorder(15, 15, 10, 15));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.insets = new Insets(5, 5, 5, 5);

        // Title
        JLabel titleLabel = new JLabel("<html><b style='font-size:14px'>Exporter vers K6</b></html>");
        gbc.gridx = 0; gbc.gridy = 0; gbc.gridwidth = 3;
        mainPanel.add(titleLabel, gbc);

        // Project
        gbc.gridy = 1; gbc.gridwidth = 1; gbc.weightx = 0;
        mainPanel.add(new JLabel("Projet NeoLoad :"), gbc);
        JTextField projectField = new JTextField(projectDir != null ? projectDir : "", 30);
        gbc.gridx = 1; gbc.weightx = 1;
        mainPanel.add(projectField, gbc);
        JButton browseProject = new JButton("...");
        gbc.gridx = 2; gbc.weightx = 0;
        browseProject.addActionListener(e -> {
            JFileChooser fc = new JFileChooser(projectField.getText());
            fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (fc.showOpenDialog(dialog) == JFileChooser.APPROVE_OPTION)
                projectField.setText(fc.getSelectedFile().getAbsolutePath());
        });
        mainPanel.add(browseProject, gbc);

        // User Path
        gbc.gridx = 0; gbc.gridy = 2; gbc.weightx = 0;
        mainPanel.add(new JLabel("Parcours Utilisateur :"), gbc);
        JTextField userPathField = new JTextField(userPathName != null ? userPathName : "", 30);
        gbc.gridx = 1; gbc.gridwidth = 2; gbc.weightx = 1;
        mainPanel.add(userPathField, gbc);

        // Output
        gbc.gridx = 0; gbc.gridy = 3; gbc.gridwidth = 1; gbc.weightx = 0;
        mainPanel.add(new JLabel("Dossier de sortie :"), gbc);
        String defaultOut = (projectDir != null ? projectDir : ".") + "/k6-export";
        JTextField outputField = new JTextField(defaultOut, 30);
        gbc.gridx = 1; gbc.weightx = 1;
        mainPanel.add(outputField, gbc);
        JButton browseOut = new JButton("...");
        gbc.gridx = 2; gbc.weightx = 0;
        browseOut.addActionListener(e -> {
            JFileChooser fc = new JFileChooser(outputField.getText());
            fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            if (fc.showOpenDialog(dialog) == JFileChooser.APPROVE_OPTION)
                outputField.setText(fc.getSelectedFile().getAbsolutePath());
        });
        mainPanel.add(browseOut, gbc);

        // Info
        gbc.gridx = 0; gbc.gridy = 4; gbc.gridwidth = 3;
        mainPanel.add(new JLabel("<html><b>Vide = exporter tous les parcours</b></html>"), gbc);

        // Proxy written to config/proxy.env of the export (applied by run.sh / run.ps1): the one of the Check User Path K6 options
        gbc.gridx = 0; gbc.gridy = 5; gbc.gridwidth = 1;
        mainPanel.add(new JLabel("Proxy :"), gbc);
        JComboBox<String> proxyCombo = new JComboBox<>();
        proxyCombo.addItem("Aucun");
        for (com.neotys.k6.config.ProxyConfig c : NeoLoadProxyAccess.list()) proxyCombo.addItem("NeoLoad : " + c.getName());
        for (String n : ProxyStore.names()) proxyCombo.addItem("k6 : " + n);
        K6CheckOptionsDialog.Options checkOptions = K6CheckOptionsDialog.Options.load();
        if (checkOptions.proxyMode.equals("neoload")) proxyCombo.setSelectedItem("NeoLoad : " + checkOptions.proxyName);
        else if (checkOptions.proxyMode.equals("custom")) proxyCombo.setSelectedItem("k6 : " + checkOptions.proxyName);
        proxyCombo.setToolTipText("Écrit dans config/proxy.env (jamais le mot de passe) ; les lanceurs run.sh / run.ps1 l'appliquent avant k6 run");
        gbc.gridx = 1; gbc.gridwidth = 2; gbc.weightx = 1;
        mainPanel.add(proxyCombo, gbc);
        gbc.gridx = 0; gbc.gridy = 6; gbc.gridwidth = 3;
        mainPanel.add(new JLabel("<html><font color='#6e6e6e'>Le proxy est exporté dans <code>config/proxy.env</code>, appliqué par <code>run.sh</code> / "
                + "<code>run.ps1</code> ; le mot de passe n'est jamais écrit.</font></html>"), gbc);

        dialog.add(mainPanel, BorderLayout.CENTER);

        // Buttons
        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton cancelBtn = new JButton("Annuler");
        cancelBtn.addActionListener(e -> dialog.dispose());
        JButton exportBtn = new JButton("  Exporter  ");
        exportBtn.setFont(exportBtn.getFont().deriveFont(Font.BOLD));
        exportBtn.addActionListener(e -> {
            String sel = String.valueOf(proxyCombo.getSelectedItem());
            com.neotys.k6.config.ProxyConfig proxy = sel.startsWith("NeoLoad : ") ? NeoLoadProxyAccess.find(sel.substring("NeoLoad : ".length()))
                    : sel.startsWith("k6 : ") ? ProxyStore.find(sel.substring("k6 : ".length())) : null;
            dialog.dispose();
            runExport(projectField.getText(), userPathField.getText(), outputField.getText(), proxy);
        });
        btnPanel.add(cancelBtn);
        btnPanel.add(exportBtn);
        dialog.add(btnPanel, BorderLayout.SOUTH);

        dialog.setVisible(true);
    }

    private static void runExport(String projectDir, String filter, String outputDir, com.neotys.k6.config.ProxyConfig proxy) {
        // Create export dialog with log panel
        JDialog progress = new JDialog(mainFrame, "Export K6", false);
        progress.setSize(700, 450);
        progress.setLocationRelativeTo(mainFrame);
        progress.setLayout(new BorderLayout(10, 10));

        // Top panel: status + progress bar
        JPanel topPanel = new JPanel(new BorderLayout(5, 5));
        topPanel.setBorder(BorderFactory.createEmptyBorder(10, 15, 5, 15));
        JLabel statusLabel = new JLabel("Conversion en cours...");
        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.BOLD, 13f));
        topPanel.add(statusLabel, BorderLayout.NORTH);
        JProgressBar bar = new JProgressBar();
        bar.setIndeterminate(true);
        topPanel.add(bar, BorderLayout.SOUTH);
        progress.add(topPanel, BorderLayout.NORTH);

        // Center panel: scrollable log area
        JTextArea logArea = new JTextArea();
        logArea.setEditable(false);
        logArea.setFont(new Font("Monospaced", Font.PLAIN, 11));
        logArea.setBackground(new Color(30, 30, 30));
        logArea.setForeground(new Color(200, 200, 200));
        logArea.setCaretColor(new Color(200, 200, 200));
        JScrollPane scrollPane = new JScrollPane(logArea);
        scrollPane.setBorder(BorderFactory.createTitledBorder("Log d'exécution"));
        scrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_ALWAYS);
        progress.add(scrollPane, BorderLayout.CENTER);

        // Bottom panel: close button (disabled during export)
        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        btnPanel.setBorder(BorderFactory.createEmptyBorder(0, 10, 10, 10));
        JButton closeBtn = new JButton("Fermer");
        closeBtn.setEnabled(false);
        closeBtn.addActionListener(e -> progress.dispose());
        JButton openDirBtn = new JButton("Ouvrir le dossier");
        openDirBtn.setEnabled(false);
        openDirBtn.addActionListener(e -> {
            try { Desktop.getDesktop().open(new File(outputDir)); } catch (Exception ignored) {}
        });
        btnPanel.add(openDirBtn);
        btnPanel.add(closeBtn);
        progress.add(btnPanel, BorderLayout.SOUTH);

        progress.setVisible(true);

        // Helper to append log messages to the UI
        java.util.function.Consumer<String> appendLog = (msg) -> {
            SwingUtilities.invokeLater(() -> {
                logArea.append(msg + "\n");
                logArea.setCaretPosition(logArea.getDocument().getLength());
            });
        };

        new Thread(() -> {
            try {
                appendLog.accept("[INFO] Démarrage de l'export...");
                appendLog.accept("[INFO] Projet : " + projectDir);
                appendLog.accept("[INFO] Sortie : " + outputDir);
                NeoLoadK6Agent.log("Starting export: project=" + projectDir + " filter=" + filter + " output=" + outputDir);

                // Build user path filter set
                java.util.Set<String> filterSet;
                if (filter == null || filter.trim().isEmpty()) {
                    filterSet = java.util.Collections.emptySet();
                    appendLog.accept("[INFO] Filtre : TOUS les parcours");
                } else {
                    filterSet = new java.util.HashSet<>();
                    for (String s : filter.split("\\s*,\\s*")) {
                        if (!s.isEmpty()) filterSet.add(s);
                    }
                    appendLog.accept("[INFO] Filtre : " + filterSet);
                }

                appendLog.accept("[INFO] Parsing du projet NeoLoad...");

                appendLog.accept("[INFO] Proxy (config/proxy.env) : " + (proxy == null ? "aucun" : proxy.describe()));
                com.neotys.k6.converter.ConversionConfig config =
                    new com.neotys.k6.converter.ConversionConfig(
                        Paths.get(projectDir), Paths.get(outputDir),
                        filterSet, null, true, true, true, true, null, false, java.util.Collections.emptySet(), proxy);

                NeoLoadK6Agent.log("Config created, running pipeline...");
                com.neotys.k6.converter.ConversionPipeline pipeline =
                    new com.neotys.k6.converter.ConversionPipeline();
                com.neotys.k6.converter.ConversionReport report = pipeline.execute(config);

                NeoLoadK6Agent.log("Pipeline complete! Paths=" + report.getUserPathsConverted().size()
                    + " Requests=" + report.getTotalRequests());

                // Log results
                appendLog.accept("");
                appendLog.accept("[OK] Export terminé !");
                appendLog.accept("[OK] Parcours convertis : " + report.getUserPathsConverted().size());
                for (String up : report.getUserPathsConverted()) {
                    appendLog.accept("     - " + up);
                }
                // Only show skipped paths when exporting ALL (no filter active)
                if (!report.getUserPathsSkipped().isEmpty() && filterSet.isEmpty()) {
                    appendLog.accept("[WARN] Parcours ignorés : " + report.getUserPathsSkipped().size());
                    for (String up : report.getUserPathsSkipped()) {
                        appendLog.accept("     - " + up);
                    }
                } else if (!report.getUserPathsSkipped().isEmpty()) {
                    appendLog.accept("[INFO] " + report.getUserPathsSkipped().size() + " autres parcours non exportés (filtre actif)");
                }
                appendLog.accept("[OK] Requêtes HTTP : " + report.getTotalRequests());
                appendLog.accept("[OK] Extracteurs : " + report.getTotalExtractors());
                appendLog.accept("[OK] Assertions : " + report.getTotalAssertions());
                appendLog.accept("[OK] Corrélations détectées : " + report.getCorrelations().size());

                // Log warnings — only those relevant to exported paths
                if (!report.getWarnings().isEmpty()) {
                    // Filter warnings to only show those from converted user paths
                    java.util.List<com.neotys.k6.converter.ConversionWarning> relevantWarnings;
                    if (!filterSet.isEmpty()) {
                        relevantWarnings = new java.util.ArrayList<>();
                        for (var w : report.getWarnings()) {
                            String src = w.getSource();
                            boolean relevant = (src == null);
                            if (!relevant) {
                                for (String convertedUp : report.getUserPathsConverted()) {
                                    if (src.contains(convertedUp)) {
                                        relevant = true;
                                        break;
                                    }
                                }
                            }
                            // Also include warnings without a specific source (global warnings)
                            if (!relevant && src != null && !src.contains("UserPath[")) {
                                relevant = true;
                            }
                            if (relevant) relevantWarnings.add(w);
                        }
                    } else {
                        relevantWarnings = new java.util.ArrayList<>(report.getWarnings());
                    }

                    if (!relevantWarnings.isEmpty()) {
                        appendLog.accept("");
                        appendLog.accept("[WARN] " + relevantWarnings.size() + " warnings :");
                        for (var w : relevantWarnings) {
                            appendLog.accept("  [" + w.getCategory() + "] " + w.getMessage());
                        }
                    }
                    // Mention hidden warnings count if some were filtered
                    int hiddenCount = report.getWarnings().size() - (relevantWarnings != null ? relevantWarnings.size() : 0);
                    if (hiddenCount > 0) {
                        appendLog.accept("[INFO] " + hiddenCount + " warnings masqués (parcours non exportés)");
                    }
                }

                long errorCount = report.getWarnings().stream().filter(w -> w.getLevel() == com.neotys.k6.converter.WarningLevel.ERROR).count();
                appendLog.accept("");
                appendLog.accept((errorCount > 0 ? "[ERREUR] " + errorCount + " erreur(s) de conversion — " : "[OK] ")
                        + "toutes les erreurs et avertissements sont dans " + outputDir + File.separator + "error.log");

                // Log generated files
                appendLog.accept("");
                appendLog.accept("[OK] Fichiers générés :");
                for (String f : report.getGeneratedFiles()) {
                    appendLog.accept("     " + f);
                }

                appendLog.accept("");
                appendLog.accept("[OK] Scripts dans : " + outputDir);

                SwingUtilities.invokeLater(() -> {
                    bar.setIndeterminate(false);
                    bar.setValue(100);
                    statusLabel.setText("Export terminé !");
                    statusLabel.setForeground(new Color(0, 128, 0));
                    closeBtn.setEnabled(true);
                    openDirBtn.setEnabled(true);
                });
            } catch (Throwable ex) {
                NeoLoadK6Agent.log("Export FAILED: " + ex.getClass().getName() + ": " + ex.getMessage());
                ex.printStackTrace(NeoLoadK6Agent.LOG);

                appendLog.accept("");
                appendLog.accept("[ERREUR] " + ex.getClass().getSimpleName() + " : " + ex.getMessage());
                if (ex.getCause() != null) {
                    appendLog.accept("[ERREUR] Cause : " + ex.getCause().getMessage());
                }
                // Print stack trace to log
                for (StackTraceElement ste : ex.getStackTrace()) {
                    appendLog.accept("    at " + ste.toString());
                    if (ste.getClassName().startsWith("com.neotys")) continue;
                    break; // Stop at first non-neotys frame
                }

                SwingUtilities.invokeLater(() -> {
                    bar.setIndeterminate(false);
                    bar.setValue(0);
                    statusLabel.setText("Erreur lors de l'export");
                    statusLabel.setForeground(Color.RED);
                    closeBtn.setEnabled(true);
                });
            }
        }, "K6-Export").start();
    }

    // ==================
    // UTILITIES
    // ==================

    private static JFrame findNeoLoadFrame() {
        Frame[] frames = Frame.getFrames();
        NeoLoadK6Agent.log("Total frames: " + frames.length);
        JFrame bestCandidate = null;
        for (Frame frame : frames) {
            String title = frame.getTitle();
            boolean visible = frame.isVisible();
            NeoLoadK6Agent.log("  Frame: '" + title + "' visible=" + visible
                + " class=" + frame.getClass().getName()
                + " size=" + frame.getWidth() + "x" + frame.getHeight());
            if (frame instanceof JFrame) {
                JFrame jf = (JFrame) frame;
                // Match any visible JFrame with a menu bar (NeoLoad main window)
                if (visible && jf.getJMenuBar() != null) {
                    NeoLoadK6Agent.log("  → Has menu bar! Good candidate.");
                    bestCandidate = jf;
                }
                // Also match by title
                if (visible && title != null && (title.contains("NeoLoad") || title.contains("neoload"))) {
                    NeoLoadK6Agent.log("  → Title matches NeoLoad!");
                    return jf;
                }
            }
        }
        // If no title match, use the one with menu bar
        if (bestCandidate != null) {
            NeoLoadK6Agent.log("Using frame with menu bar: " + bestCandidate.getTitle());
        }
        return bestCandidate;
    }

    private static void findAllJTrees(Container container, java.util.List<JTree> trees) {
        for (Component comp : container.getComponents()) {
            if (comp instanceof JTree) trees.add((JTree) comp);
            if (comp instanceof Container) findAllJTrees((Container) comp, trees);
        }
    }

    static String detectProjectDir() {
        // Project name from the window title, e.g. "NeoLoad - [Vega_26_1_globale]"
        String projName = null;
        if (mainFrame != null) {
            String title = mainFrame.getTitle();
            int s = title.indexOf('['), e = title.indexOf(']');
            if (s >= 0 && e > s) projName = title.substring(s + 1, e).trim();
        }

        // NeoLoad records opened projects in conf/controller_user.properties (project.recent.N=<path>.nlp).
        // Prefer the entry matching the open project's name, else the most recent one.
        java.util.List<String> recents = readRecentProjects();
        String fallback = null;
        for (String nlpPath : recents) {
            File nlp = new File(nlpPath);
            File dir = nlp.getParentFile();
            if (dir == null || (!new File(dir, "config.zip").exists() && !nlp.exists())) continue;
            String base = nlp.getName().replaceFirst("(?i)\\.nlp$", "");
            if (projName == null || base.equals(projName)) {
                return dir.getAbsolutePath();
            }
            if (fallback == null) fallback = dir.getAbsolutePath();
        }
        if (fallback != null) {
            NeoLoadK6Agent.log("Project '" + projName + "' not in recent list, falling back to: " + fallback);
            return fallback;
        }

        // Last resort: common locations based on the project name
        if (projName != null) {
            String home = System.getProperty("user.home");
            String[] paths = {
                home + "/neoload_projects/" + projName,
                home + "/Desktop/" + projName,
                home + "/Desktop/" + projName + "/" + projName,
                home + "/Documents/" + projName,
                home + "/Documents/" + projName + "/" + projName,
                home + "/Downloads/" + projName,
                home + "/Downloads/" + projName + "/" + projName,
            };
            for (String p : paths) {
                if (new File(p, "config.zip").exists()) return p;
            }
        }
        return null;
    }

    /**
     * Reads the recent project list (.nlp paths) from NeoLoad's user preferences,
     * scanning ~/.neotys/neoload/v* from the newest version down.
     */
    private static java.util.List<String> readRecentProjects() {
        java.util.List<String> result = new java.util.ArrayList<>();
        // macOS / Linux: ~/.neotys/neoload/<version>; Windows: %APPDATA%\Neotys\NeoLoad\<version> (or ~/.neotys)
        java.util.List<File> bases = new java.util.ArrayList<>();
        bases.add(new File(System.getProperty("user.home"), ".neotys/neoload"));
        String appData = System.getenv("APPDATA");
        if (appData != null) { bases.add(new File(appData, "Neotys/NeoLoad")); bases.add(new File(appData, "Neotys/neoload")); }
        bases.add(new File(System.getProperty("user.home"), "AppData/Roaming/Neotys/NeoLoad"));
        java.util.List<File> all = new java.util.ArrayList<>();
        for (File base : bases) {
            File[] vs = base.listFiles(File::isDirectory);
            if (vs != null) all.addAll(java.util.Arrays.asList(vs));
        }
        if (all.isEmpty()) return result;
        File[] versions = all.toArray(new File[0]);
        java.util.Arrays.sort(versions, (a, b) -> b.getName().compareTo(a.getName()));
        for (File version : versions) {
            File propsFile = new File(version, "conf/controller_user.properties");
            if (!propsFile.isFile()) continue;
            java.util.Properties props = new java.util.Properties();
            try (java.io.FileInputStream in = new java.io.FileInputStream(propsFile)) {
                props.load(in);
            } catch (Exception e) {
                continue;
            }
            for (int i = 0; i < 20; i++) {
                String path = props.getProperty("project.recent." + i);
                if (path != null && !path.trim().isEmpty()) result.add(path.trim());
            }
            if (!result.isEmpty()) break;
        }
        return result;
    }
}

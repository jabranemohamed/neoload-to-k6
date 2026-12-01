package com.neotys.k6.gui;

import javax.swing.*;
import javax.swing.event.TreeSelectionListener;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.Collections;

/**
 * Adds the "K6", "K6 Kafka" and "K6 SQL" tabs after "Monitors & Connectors" in NeoLoad's Design view.
 *
 * The tab button is a JToggleButton inserted in NeoLoad's own tab bar (same ButtonGroup,
 * same look). When selected, the {@link K6LivePanel} is shown as an overlay in the frame's
 * layered pane, exactly over the Design content area, so NeoLoad's layout is never modified.
 * Selecting another tab (or leaving the Design view) hides the overlay.
 */
final class K6DesignTabInjector {

    private static final String[] ANCHOR_LABELS = {
        "Monitors & Connectors", "Moniteurs & Connecteurs", "Monitors &amp; Connectors", "Populations"
    };

    private static JFrame frame;
    private static JTabbedPane tabs;
    /** The "K6" panel (every User Path); also the overlay of the legacy injection path. */
    private static K6LivePanel panel;
    /** All panels in tab order: K6, K6 Kafka, K6 SQL. */
    private static final List<K6LivePanel> panels = new ArrayList<>();
    private static JToggleButton k6Button;
    private static AbstractButton anchor;
    private static Timer ensureTimer;
    private static int attempts;
    private static Rectangle lastBounds;
    private static int selectionLogs;
    private static final Set<JTree> hookedTrees = Collections.newSetFromMap(new WeakHashMap<>());
    private static List<String> lastNativeSelection = Collections.emptyList();

    private K6DesignTabInjector() {}

    /** The Design panel of a flavor (K6, K6 Kafka, K6 SQL, K6 SAP, Playwright). */
    static K6LivePanel panelOf(K6LivePanel.Flavor flavor) {
        for (K6LivePanel p : panels) if (p.flavor == flavor) return p;
        return panels.get(0);
    }

    static void install(JFrame f) {
        frame = f;
        if (panel == null) {
            panel = new K6LivePanel(K6LivePanel.Flavor.ALL);
            panels.add(panel);
            panels.add(new K6LivePanel(K6LivePanel.Flavor.KAFKA));
            panels.add(new K6LivePanel(K6LivePanel.Flavor.SQL));
            panels.add(new K6LivePanel(K6LivePanel.Flavor.SAP));
            panels.add(new K6LivePanel(K6LivePanel.Flavor.PLAYWRIGHT));
            panels.add(new K6LivePanel(K6LivePanel.Flavor.GHERKIN));
        }
        tryInject();
        hookTrees();
        K6RuntimeTabInjector.install(f);
        K6ResultsTabInjector.install(f);
        if (ensureTimer == null) {
            ensureTimer = new Timer(2000, e -> ensure());
            ensureTimer.setRepeats(true);
            ensureTimer.start();
        }
    }

    /** Periodic self-check: re-inject if NeoLoad rebuilt its tab bar, keep the overlay in place. */
    private static void ensure() {
        try {
            // NeoLoad can replace its main window while the project loads: follow the visible one
            if (frame != null && !frame.isShowing()) {
                for (Frame f : Frame.getFrames()) {
                    if (f != frame && f instanceof JFrame && f.isShowing() && f.getTitle() != null && f.getTitle().startsWith("NeoLoad")) {
                        NeoLoadK6Agent.log("K6 tab: NeoLoad main window replaced (" + f.getTitle() + ") → injecting into the new one");
                        tabs = null;
                        k6Button = null;
                        install((JFrame) f);
                        return;
                    }
                }
            }
            if (tabs != null) {
                if (panels.stream().anyMatch(p -> p.getParent() != tabs)) tryInject(); // NeoLoad rebuilt its tabs
            } else if (k6Button == null || !k6Button.isDisplayable()) {
                tryInject();
            } else if (k6Button.isSelected()) {
                updateOverlay();
            }
            hookTrees();
            K6RuntimeTabInjector.ensure();
            K6ResultsTabInjector.ensure();
            handleDebugRequests();
        } catch (Throwable t) {
            NeoLoadK6Agent.log("K6 tab ensure() error: " + t);
        }
    }

    // =====================================================================
    // Tab button injection
    // =====================================================================

    private static void tryInject() {
        // Preferred: NeoLoad's Design sub-navigation is a JTabbedPane → add a real tab
        JTabbedPane tp = findTabbedPane(frame.getContentPane());
        if (tp != null) {
            injectIntoTabbedPane(tp);
            return;
        }

        AbstractButton found = findAnchorButton(frame.getContentPane());
        if (found == null) {
            if (attempts++ % 15 == 0) {
                NeoLoadK6Agent.log("K6 tab: Design tab bar not found yet (buttons: " + listButtonTexts(frame.getContentPane()) + ")");
                logMatchingComponents(frame.getContentPane());
            }
            return;
        }
        if (k6Button != null && k6Button.getParent() == found.getParent() && k6Button.isDisplayable()) return;

        anchor = found;
        Container bar = anchor.getParent();
        NeoLoadK6Agent.log("K6 tab: anchor '" + text(anchor) + "' " + anchor.getClass().getName()
                + " in bar " + bar.getClass().getName() + " layout=" + (bar.getLayout() == null ? "null" : bar.getLayout().getClass().getName()));
        logAncestors(bar);

        if (k6Button == null) {
            k6Button = new JToggleButton("K6", NeoLoadGuiInjector.loadK6Icon());
            k6Button.setName("neoload-k6-tab");
            k6Button.setToolTipText("Aperçu K6 du parcours utilisateur sélectionné");
            k6Button.addItemListener(e -> {
                if (e.getStateChange() == java.awt.event.ItemEvent.SELECTED) showOverlay();
                else hideOverlay();
            });
        }
        copyLook(anchor, k6Button);

        ButtonModel model = anchor.getModel();
        if (model instanceof DefaultButtonModel) {
            ButtonGroup group = ((DefaultButtonModel) model).getGroup();
            if (group != null) {
                group.add(k6Button);
            } else {
                // No group: deselect ourselves when any sibling tab is pressed
                for (Component c : bar.getComponents()) {
                    if (c instanceof AbstractButton && c != k6Button) {
                        ((AbstractButton) c).addActionListener(ev -> k6Button.setSelected(false));
                    }
                }
            }
        }

        int idx = indexOf(bar, anchor);
        try {
            LayoutManager lm = bar.getLayout();
            if (lm instanceof GridBagLayout) {
                GridBagConstraints c = (GridBagConstraints) ((GridBagLayout) lm).getConstraints(anchor).clone();
                if (c.gridx != GridBagConstraints.RELATIVE) c.gridx = c.gridx + 1;
                bar.add(k6Button, c, idx + 1);
            } else {
                bar.add(k6Button, idx + 1);
            }
        } catch (Throwable t) {
            NeoLoadK6Agent.log("K6 tab: add with index failed (" + t + "), appending");
            bar.add(k6Button);
        }
        bar.revalidate();
        bar.repaint();
        NeoLoadK6Agent.log("✅ K6 tab added after '" + text(anchor) + "' (index " + (idx + 1) + ")");
    }

    // ---- JTabbedPane variant -------------------------------------------------------

    private static JTabbedPane findTabbedPane(Container root) {
        List<JTabbedPane> panes = new ArrayList<>();
        collectTabbedPanes(root, panes);
        JTabbedPane best = null;
        for (JTabbedPane tp : panes) {
            if (anchorTabIndex(tp) < 0) continue;
            if (tp.isShowing()) return tp;
            if (best == null) best = tp;
        }
        return best;
    }

    private static void collectTabbedPanes(Container c, List<JTabbedPane> out) {
        for (Component comp : c.getComponents()) {
            if (comp instanceof JTabbedPane) out.add((JTabbedPane) comp);
            if (comp instanceof Container) collectTabbedPanes((Container) comp, out);
        }
    }

    private static String plain(String t) {
        return t == null ? "" : t.replaceAll("<[^>]+>", "").replace("&amp;", "&").trim();
    }

    /** Index of the "Monitors & Connectors" tab (or "Populations" as a fallback), -1 if none. */
    private static int anchorTabIndex(JTabbedPane tp) {
        int fallback = -1;
        for (int i = 0; i < tp.getTabCount(); i++) {
            String t = plain(tp.getTitleAt(i));
            if (t.startsWith("Monitors") || t.startsWith("Moniteurs")) return i;
            if (t.equalsIgnoreCase("Populations")) fallback = i;
        }
        return fallback;
    }

    private static void injectIntoTabbedPane(JTabbedPane tp) {
        boolean allPresent = true;
        for (K6LivePanel p : panels) if (p.getParent() != tp) allPresent = false;
        if (allPresent) return;
        if (tabs != tp) {
            NeoLoadK6Agent.log("K6 tab: Design JTabbedPane found " + tp.getClass().getName()
                    + " ui=" + tp.getUI().getClass().getName() + " tabs=" + tabTitles(tp));
            logAncestors(tp);
            tp.addChangeListener(e -> {
                Component selected = tp.getSelectedComponent();
                for (K6LivePanel p : panels) {
                    if (selected == p) {
                        p.onShown(NeoLoadGuiInjector.detectProjectDir());
                        if (!lastNativeSelection.isEmpty()) p.syncFromNative(lastNativeSelection);
                        NeoLoadK6Agent.log(p.flavor.tabTitle + " tab selected");
                    } else {
                        p.onHidden();
                    }
                }
            });
            tabs = tp;
        }
        // Remove any of our tabs still present, then insert the three in order after the anchor
        for (K6LivePanel p : panels) {
            for (int i = tp.getTabCount() - 1; i >= 0; i--) if (tp.getComponentAt(i) == p) tp.removeTabAt(i);
            if (p.getParent() != null) p.getParent().remove(p);
            p.setVisible(true);
        }
        int idx = anchorTabIndex(tp);
        int at = idx + 1;
        for (K6LivePanel p : panels) {
            tp.insertTab(p.flavor.tabTitle, p.flavor.icon(), p, p.flavor.tooltip, at++);
        }
        tp.revalidate();
        tp.repaint();
        NeoLoadK6Agent.log("✅ K6 tabs inserted at index " + (idx + 1) + " of " + tabTitles(tp));
    }

    static boolean isOurs(Component c) {
        for (K6LivePanel p : panels) if (SwingUtilities.isDescendingFrom(c, p)) return true;
        return K6RuntimeTabInjector.isOurs(c) || K6ResultsTabInjector.isOurs(c);
    }

    /** The K6 panel currently displayed, if any. */
    private static K6LivePanel showingPanel() {
        for (K6LivePanel p : panels) if (p.isShowing()) return p;
        return null;
    }

    private static String tabTitles(JTabbedPane tp) {
        List<String> titles = new ArrayList<>();
        for (int i = 0; i < tp.getTabCount(); i++) titles.add(plain(tp.getTitleAt(i)));
        return titles.toString();
    }

    /** Diagnostic: components whose text looks like the Design sub-navigation. */
    private static void logMatchingComponents(Container root) {
        StringBuilder sb = new StringBuilder("K6 tab: components mentioning Populations/Monitors:");
        logMatching(root, sb, 0);
        NeoLoadK6Agent.log(sb.toString());
    }

    private static void logMatching(Container c, StringBuilder sb, int found) {
        for (Component comp : c.getComponents()) {
            String t = null;
            if (comp instanceof JLabel) t = ((JLabel) comp).getText();
            else if (comp instanceof AbstractButton) t = ((AbstractButton) comp).getText();
            else if (comp instanceof JTabbedPane) t = tabTitles((JTabbedPane) comp);
            else if (comp.getName() != null) t = comp.getName();
            if (t != null && (t.contains("Populations") || t.contains("Monitors") || t.contains("Moniteurs"))) {
                sb.append("\n    ").append(comp.getClass().getName()).append(" text='").append(plain(t)).append("'");
                Container p = comp.getParent();
                int depth = 0;
                while (p != null && depth++ < 4) {
                    sb.append("\n        < ").append(p.getClass().getName())
                      .append(" layout=").append(p.getLayout() == null ? "null" : p.getLayout().getClass().getSimpleName())
                      .append(" children=").append(p.getComponentCount());
                    p = p.getParent();
                }
            }
            if (comp instanceof Container) logMatching((Container) comp, sb, found);
        }
    }

    private static void copyLook(AbstractButton from, AbstractButton to) {
        to.setFont(from.getFont());
        to.setMargin(from.getMargin());
        to.setBorder(from.getBorder());
        to.setBorderPainted(from.isBorderPainted());
        to.setContentAreaFilled(from.isContentAreaFilled());
        to.setFocusPainted(from.isFocusPainted());
        to.setOpaque(from.isOpaque());
        to.setRolloverEnabled(from.isRolloverEnabled());
        to.setHorizontalTextPosition(from.getHorizontalTextPosition());
        to.setVerticalTextPosition(from.getVerticalTextPosition());
        to.setIconTextGap(from.getIconTextGap());
        to.setForeground(from.getForeground());
        to.setBackground(from.getBackground());
        to.setPreferredSize(null);
        for (String key : new String[]{"JButton.buttonType", "JComponent.sizeVariant", "Quaqua.Button.style"}) {
            Object v = from.getClientProperty(key);
            if (v != null) to.putClientProperty(key, v);
        }
        if (from.getUI() != null && to.getUI() != null
                && !from.getUI().getClass().equals(to.getUI().getClass())) {
            try {
                to.setUI((javax.swing.plaf.ButtonUI) from.getUI().getClass().getMethod("createUI", JComponent.class).invoke(null, to));
            } catch (Throwable ignored) {
                // keep the default UI
            }
        }
    }

    private static AbstractButton findAnchorButton(Container root) {
        List<AbstractButton> buttons = new ArrayList<>();
        collectButtons(root, buttons);
        for (String label : ANCHOR_LABELS) {
            for (AbstractButton b : buttons) {
                if (label.equalsIgnoreCase(text(b)) && b.isShowing()) return b;
            }
        }
        for (AbstractButton b : buttons) {
            String t = text(b);
            if (b.isShowing() && (t.startsWith("Monitors") || t.startsWith("Moniteurs"))) return b;
        }
        return null;
    }

    private static void collectButtons(Container c, List<AbstractButton> out) {
        for (Component comp : c.getComponents()) {
            if (comp instanceof AbstractButton) out.add((AbstractButton) comp);
            if (comp instanceof Container) collectButtons((Container) comp, out);
        }
    }

    private static String text(AbstractButton b) {
        String t = b.getText();
        if (t == null) return "";
        return t.replaceAll("<[^>]+>", "").replace("&amp;", "&").trim();
    }

    private static String listButtonTexts(Container root) {
        List<AbstractButton> buttons = new ArrayList<>();
        collectButtons(root, buttons);
        List<String> texts = new ArrayList<>();
        for (AbstractButton b : buttons) {
            String t = text(b);
            if (!t.isEmpty() && b.isShowing()) texts.add(t);
        }
        return texts.toString();
    }

    private static int indexOf(Container parent, Component child) {
        Component[] cs = parent.getComponents();
        for (int i = 0; i < cs.length; i++) if (cs[i] == child) return i;
        return cs.length - 1;
    }

    private static void logAncestors(Container c) {
        StringBuilder sb = new StringBuilder("K6 tab: hierarchy:");
        Container cur = c;
        int depth = 0;
        while (cur != null && depth < 7) {
            sb.append("\n    ").append("  ".repeat(depth)).append(cur.getClass().getName())
              .append(" layout=").append(cur.getLayout() == null ? "null" : cur.getLayout().getClass().getSimpleName())
              .append(" bounds=").append(cur.getBounds())
              .append(" children=").append(cur.getComponentCount());
            if (depth == 1) {
                for (Component sib : cur.getComponents()) {
                    sb.append("\n        - ").append(sib.getClass().getName()).append(" ").append(sib.getBounds())
                      .append(sib.isVisible() ? "" : " (hidden)");
                }
            }
            cur = cur.getParent();
            depth++;
        }
        NeoLoadK6Agent.log(sb.toString());
    }

    // =====================================================================
    // Overlay
    // =====================================================================

    private static void showOverlay() {
        JLayeredPane lp = frame.getLayeredPane();
        if (panel.getParent() != lp) lp.add(panel, JLayeredPane.PALETTE_LAYER);
        lastBounds = null;
        updateOverlay();
        panel.setVisible(true);
        panel.onShown(NeoLoadGuiInjector.detectProjectDir());
        if (!lastNativeSelection.isEmpty()) panel.syncFromNative(lastNativeSelection);
        NeoLoadK6Agent.log("K6 tab shown");
    }

    private static void hideOverlay() {
        panel.setVisible(false);
        panel.onHidden();
        frame.getLayeredPane().repaint();
        NeoLoadK6Agent.log("K6 tab hidden");
    }

    /** Places the overlay over the Design content area (below the tab bar). */
    private static void updateOverlay() {
        if (anchor == null || panel.getParent() == null) return;
        Container bar = anchor.getParent();
        if (bar == null || !bar.isShowing()) {
            if (panel.isVisible()) panel.setVisible(false);
            return;
        }
        JLayeredPane lp = frame.getLayeredPane();
        Rectangle barR = SwingUtilities.convertRectangle(bar.getParent(), bar.getBounds(), lp);

        // Content region: the bar's holder minus the bar itself; fall back to everything below the bar
        Container holder = bar.getParent();
        Rectangle region = null;
        if (holder != null && holder.getParent() != null) {
            Rectangle h = SwingUtilities.convertRectangle(holder.getParent(), holder.getBounds(), lp);
            int top = barR.y + barR.height;
            Rectangle r = new Rectangle(h.x, top, h.width, h.y + h.height - top);
            if (r.height > 120 && r.width > 200) region = r;
        }
        if (region == null) {
            Rectangle cp = SwingUtilities.convertRectangle(frame.getContentPane().getParent(), frame.getContentPane().getBounds(), lp);
            int top = barR.y + barR.height + 2;
            region = new Rectangle(cp.x, top, cp.width, cp.y + cp.height - top);
        }
        if (!region.equals(lastBounds)) {
            lastBounds = region;
            panel.setBounds(region);
            panel.revalidate();
            panel.repaint();
        }
        if (k6Button.isSelected() && !panel.isVisible()) panel.setVisible(true);
    }

    // =====================================================================
    // NeoLoad tree selection → K6 panel
    // =====================================================================

    private static void hookTrees() {
        List<JTree> trees = new ArrayList<>();
        collectTrees(frame.getContentPane(), trees);
        for (JTree tree : trees) {
            if (hookedTrees.contains(tree)) continue;
            if (isOurs(tree)) continue; // our own trees
            hookedTrees.add(tree);
            TreeSelectionListener l = e -> onNativeSelection(tree, e.getNewLeadSelectionPath());
            tree.addTreeSelectionListener(l);
            NeoLoadK6Agent.log("K6 tab: selection hooked on tree " + tree.getClass().getName());
        }
    }

    private static void collectTrees(Container c, List<JTree> out) {
        for (Component comp : c.getComponents()) {
            if (comp instanceof JTree) out.add((JTree) comp);
            if (comp instanceof Container) collectTrees((Container) comp, out);
        }
    }

    private static void onNativeSelection(JTree tree, TreePath path) {
        if (path == null) return;
        List<String> names = new ArrayList<>();
        Object[] comps = path.getPath();
        for (int i = 0; i < comps.length; i++) {
            names.add(labelOf(tree, comps[i], i == comps.length - 1));
        }
        lastNativeSelection = names;
        if (selectionLogs++ < 8) NeoLoadK6Agent.log("K6 tab: NeoLoad selection " + names);
        K6LivePanel showing = showingPanel();
        if (showing != null) showing.syncFromNative(names);
    }

    // =====================================================================
    // Debug channel (no UI automation needed): ~/.neotys/neoload-k6-cmd.request, one command per line:
    //   tab | tab-kafka | tab-sql | tab-sap | tab-gherkin   select a K6 tab     tab-userpaths     back to User Paths
    //   select A|B|C      select a node of NeoLoad's User Path tree by labels (e.g. MyPath|Actions|Tx|/login)
    //   k6select A|B      select a node of the displayed K6 panel's own tree (e.g. Configuration Kafka|Identifiants SASL)
    //   k6validate        open « Check User Path K6 »    k6check   open « Vérifier la conversion » of the displayed K6 panel
    //   cuprun | cuprow N | cuptab Réponse   run the Check User Path K6 window, select its N-th request, select a details tab
    //   cupstop | cupstate | cupwait | cuprefresh 250   stop the run, log its state, log « cupwait done » at the end, refresh period
    //   view-design | view-runtime | view-results   click NeoLoad's main navigation buttons
    //   tab-runtime       select the K6 tab of the Runtime view      rtselect Pop|Charge   select in its tree
    //   capture           write ~/.neotys/neoload-k6-capture.png
    // =====================================================================

    /**
     * Commands written from Windows PowerShell come as UTF-16 (`>`) or UTF-8 with a BOM (`-Encoding utf8`):
     * decode by BOM, default UTF-8, CRLF tolerated.
     */
    static List<String> readCommandLines(byte[] b) {
        java.nio.charset.Charset cs = java.nio.charset.StandardCharsets.UTF_8;
        int off = 0;
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE) { cs = java.nio.charset.StandardCharsets.UTF_16LE; off = 2; }
        else if (b.length >= 2 && (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF) { cs = java.nio.charset.StandardCharsets.UTF_16BE; off = 2; }
        else if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) off = 3;
        String text = new String(b, off, b.length - off, cs).replace("\uFEFF", "");
        return java.util.Arrays.asList(text.split("\r?\n"));
    }

    private static void handleDebugRequests() {
        File home = new File(System.getProperty("user.home"), ".neotys");
        File legacy = new File(home, "neoload-k6-capture.request");
        if (legacy.exists()) {
            //noinspection ResultOfMethodCallIgnored
            legacy.delete();
            capture();
        }
        File cmd = new File(home, "neoload-k6-cmd.request");
        if (!cmd.exists()) return;
        List<String> lines;
        try {
            lines = readCommandLines(java.nio.file.Files.readAllBytes(cmd.toPath()));
        } catch (Exception e) {
            return;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            cmd.delete();
        }
        for (String line : lines) {
            String c = line.trim();
            if (c.isEmpty()) continue;
            try {
                if (c.equals("tab") && tabs != null) {
                    tabs.setSelectedComponent(panels.get(0));
                } else if (c.equals("tab-kafka") && tabs != null) {
                    tabs.setSelectedComponent(panels.get(1));
                } else if (c.equals("tab-sql") && tabs != null) {
                    tabs.setSelectedComponent(panels.get(2));
                } else if (c.equals("tab-sap") && tabs != null) {
                    tabs.setSelectedComponent(panelOf(K6LivePanel.Flavor.SAP));
                } else if (c.equals("tab-userpaths") && tabs != null) {
                    tabs.setSelectedIndex(0);
                } else if (c.startsWith("select ")) {
                    selectInNativeTree(c.substring(7).split("\\|"));
                } else if (c.equals("dumpwin") || c.startsWith("dumpwin ")) {
                    NeoLoadK6Agent.log("K6 tab: dump written to " + SwingProbe.dumpAll(c.length() > 8 ? c.substring(8).trim() : null));
                } else if (c.startsWith("nlwatch ")) {
                    NeoLoadK6Agent.log("K6 tab: nlwatch -> " + SwingProbe.watch(c.substring(8).trim()) + " window(s)");
                } else if (c.startsWith("nlrow ")) {
                    String[] a = c.substring(6).trim().split("\\s+");
                    NeoLoadK6Agent.log("K6 tab: nlrow -> " + SwingProbe.probeRow(a[0], Integer.parseInt(a[1])));
                } else if (c.startsWith("nlclick ")) {
                    NeoLoadK6Agent.log("K6 tab: nlclick -> " + SwingProbe.click(c.substring(8).trim()));
                } else if (c.equals("cmpopen")) {
                    K6LivePanel showing = showingPanel();
                    if (showing != null) showing.openCompare();
                } else if (c.startsWith("cmpset ")) {
                    K6CompareDialog d = K6CompareDialog.current();
                    if (d != null) {
                        int rounds = -1;
                        Boolean alt = null, connect = null;
                        for (String kv : c.substring(7).trim().split("\\s+")) {
                            String[] p = kv.split("=", 2);
                            if (p.length < 2) continue;
                            if (p[0].equals("rounds")) rounds = Integer.parseInt(p[1]);
                            if (p[0].equals("alt")) alt = Boolean.parseBoolean(p[1]);
                            if (p[0].equals("connect")) connect = Boolean.parseBoolean(p[1]);
                        }
                        d.setRun(rounds, alt, connect);
                    }
                } else if (c.equals("cmprun")) {
                    K6CompareDialog d = K6CompareDialog.current();
                    if (d != null) d.startRun();
                } else if (c.startsWith("cmptab ")) {
                    K6CompareDialog d = K6CompareDialog.current();
                    if (d != null) d.selectTab(c.substring(7).trim());
                } else if (c.startsWith("cmprow ")) {
                    K6CompareDialog d = K6CompareDialog.current();
                    if (d != null) d.selectRow(Integer.parseInt(c.substring(7).trim()));
                } else if (c.equals("cmpclose")) {
                    K6CompareDialog d = K6CompareDialog.current();
                    if (d != null) d.dispose();
                } else if (c.equals("tab-gherkin") && tabs != null) {
                    tabs.setSelectedComponent(panelOf(K6LivePanel.Flavor.GHERKIN));
                } else if (c.equals("tab-playwright") && tabs != null) {
                    tabs.setSelectedComponent(panelOf(K6LivePanel.Flavor.PLAYWRIGHT));
                } else if (c.startsWith("pwmode ")) {
                    panelOf(K6LivePanel.Flavor.PLAYWRIGHT).setPlaywrightModeFromDebug(c.substring(7).trim());
                } else if (c.equals("pwvalidate")) {
                    panelOf(K6LivePanel.Flavor.PLAYWRIGHT).openPlaywrightCheck();
                } else if (c.equals("pwrun") || c.startsWith("pwtab ") || c.startsWith("pwrow ") || c.equals("pwclose")) {
                    PlaywrightCheckDialog d = panelOf(K6LivePanel.Flavor.PLAYWRIGHT).playwrightDialog();
                    if (d != null) {
                        if (c.equals("pwrun")) d.startRun();
                        else if (c.startsWith("pwtab ")) d.selectTab(c.substring(6).trim());
                        else if (c.startsWith("pwrow ")) d.selectStep(Integer.parseInt(c.substring(6).trim()));
                        else d.dispose();
                    }
                } else if (c.equals("k6menu")) {
                    K6LivePanel showing = showingPanel();
                    if (showing != null) showing.showActionsMenu();
                } else if (c.startsWith("cupproxy ")) {
                    // cupproxy none | nl:<nom> | k6:<nom> : proxy of the Check User Path K6 options (saved)
                    K6CheckOptionsDialog.Options o = K6CheckOptionsDialog.Options.load();
                    String v = c.substring("cupproxy ".length()).trim();
                    if (v.startsWith("nl:")) { o.proxyMode = "neoload"; o.proxyName = v.substring(3).trim(); }
                    else if (v.startsWith("k6:")) { o.proxyMode = "custom"; o.proxyName = v.substring(3).trim(); }
                    else { o.proxyMode = "none"; o.proxyName = ""; }
                    o.save();
                    NeoLoadK6Agent.log("K6 tab: proxy option → " + o.proxyLabel() + " (NeoLoad proxies: " + NeoLoadProxyAccess.list().size()
                            + ", k6 proxies: " + ProxyStore.names() + ")");
                } else if (c.startsWith("k6proxyadd ")) {
                    // k6proxyadd name=local;host=127.0.0.1;port=3128;login=u;password=p;exclusions=*.x.fr,10.0.0.0/8;tls=true
                    java.util.Map<String, String> kv = new java.util.LinkedHashMap<>();
                    for (String part : c.substring("k6proxyadd ".length()).split(";")) {
                        int eq = part.indexOf('=');
                        if (eq > 0) kv.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
                    }
                    java.util.List<com.neotys.k6.config.ProxyConfig> list = new java.util.ArrayList<>(ProxyStore.load());
                    String pname = kv.getOrDefault("name", kv.getOrDefault("host", "proxy"));
                    list.removeIf(p -> p.getName().equals(pname));
                    list.add(new com.neotys.k6.config.ProxyConfig(pname, kv.getOrDefault("host", "127.0.0.1"),
                            Integer.parseInt(kv.getOrDefault("port", "8080")), kv.get("login"), kv.get("password"),
                            ProxyStore.splitExclusions(kv.getOrDefault("exclusions", "")), "true".equals(kv.get("tls")),
                            com.neotys.k6.config.ProxyConfig.Source.CUSTOM, null, null));
                    ProxyStore.save(list);
                    NeoLoadK6Agent.log("K6 tab: k6 proxy saved: " + pname + " (" + ProxyStore.names() + ")");
                } else if (c.equals("k6proxies")) {
                    SwingUtilities.invokeLater(() -> new K6ProxyDialog(javax.swing.FocusManager.getCurrentManager().getActiveWindow()).showDialog());
                } else if (c.equals("k6check")) {
                    K6LivePanel showing = showingPanel();
                    if (showing != null) showing.openCheck();
                } else if (c.equals("k6validate") || c.equals("k6checkup")) {
                    K6LivePanel showing = showingPanel();
                    if (showing != null) showing.openValidation();
                } else if (c.startsWith("aicorr ")) {
                    K6ClaudeCorrelationDialog.open(frame, c.substring(7).trim());
                } else if (c.startsWith("aimodel")) {
                    K6ClaudeCorrelationDialog d = K6ClaudeCorrelationDialog.current();
                    if (d != null) d.setModel(c.substring(7).trim());
                } else if (c.equals("airun") || c.equals("aistop")) {
                    K6ClaudeCorrelationDialog d = K6ClaudeCorrelationDialog.current();
                    if (d != null) { if (c.equals("airun")) d.start(); else d.stopRun(); }
                } else if (c.equals("cupclose")) {
                    K6LivePanel showing = showingPanel();
                    K6CheckUserPathDialog d = showing == null ? null : showing.checkUserPathDialog();
                    if (d != null) d.dispose();
                } else if (c.equals("cuprun") || c.startsWith("cuprow ") || c.startsWith("cuptab ")) {
                    K6LivePanel showing = showingPanel();
                    K6CheckUserPathDialog d = showing == null ? null : showing.checkUserPathDialog();
                    if (d != null) {
                        if (c.equals("cuprun")) d.runCheck();
                        else if (c.startsWith("cuprow ")) d.selectRow(Integer.parseInt(c.substring(7).trim()));
                        else d.selectTab(c.substring(7).trim());
                    }
                } else if (c.equals("cupstop") || c.equals("cupstate") || c.equals("cupwait") || c.startsWith("cuprefresh ")) {
                    // real-time Check User Path K6: stop, state line in the log, « cupwait done » at the end, refresh period
                    K6LivePanel showing = showingPanel();
                    K6CheckUserPathDialog d = showing == null ? null : showing.checkUserPathDialog();
                    if (d != null) {
                        if (c.equals("cupstop")) d.stopRun();
                        else if (c.equals("cupstate")) NeoLoadK6Agent.log("K6 tab: cupstate " + d.stateLine());
                        else if (c.equals("cupwait")) d.whenDone(() -> NeoLoadK6Agent.log("K6 tab: cupwait done " + d.stateLine()));
                        else d.setRefreshMs(Integer.parseInt(c.substring("cuprefresh ".length()).trim()));
                    }
                } else if (c.startsWith("k6select ")) {
                    K6LivePanel showing = showingPanel();
                    if (showing != null) showing.selectByNames(java.util.Arrays.asList(c.substring(9).split("\\|")));
                } else if (c.equals("capture")) {
                    capture();
                } else if (!K6RuntimeTabInjector.handleDebug(c) && !K6ResultsTabInjector.handleDebug(c)) {
                    NeoLoadK6Agent.log("K6 tab: unknown debug command: " + c);
                }
                NeoLoadK6Agent.log("K6 tab: debug command done: " + c);
            } catch (Throwable t) {
                NeoLoadK6Agent.log("K6 tab: debug command failed: " + c + " → " + t);
            }
        }
    }

    private static final java.util.regex.Pattern NAME_IN_TOSTRING = java.util.regex.Pattern.compile("^\\[.*?\\bname=([^;\\]]*).*\\]$");

    /**
     * Display label of a NeoLoad tree node. Containers answer their name through
     * convertValueToText; requests answer a "[name=...;path=...;uid=...]" dump, so the
     * name is extracted from it; otherwise the renderer's text is used.
     */
    static String labelOf(JTree tree, Object value, boolean leaf) {
        String label = null;
        try {
            label = tree.convertValueToText(value, false, true, leaf, -1, false);
        } catch (Throwable ignored) {
        }
        if (label != null) {
            java.util.regex.Matcher m = NAME_IN_TOSTRING.matcher(label.trim());
            if (m.matches()) label = m.group(1);
        }
        if (label == null || label.isEmpty() || label.matches(".*@[0-9a-f]+$") || label.startsWith("[")) {
            try {
                Component r = tree.getCellRenderer().getTreeCellRendererComponent(tree, value, false, true, leaf, -1, false);
                if (r instanceof JLabel && ((JLabel) r).getText() != null && !((JLabel) r).getText().isEmpty()) {
                    label = ((JLabel) r).getText();
                }
            } catch (Throwable ignored) {
            }
        }
        if (label == null) label = String.valueOf(value);
        return label.replaceAll("<[^>]+>", "").trim();
    }

    /** Selects the node of NeoLoad's User Path tree whose label path (after the User Path node) matches [names]. */
    private static void selectInNativeTree(String[] names) {
        List<JTree> trees = new ArrayList<>();
        collectTrees(frame.getContentPane(), trees);
        for (JTree tree : trees) {
            if (!tree.isShowing() || isOurs(tree)) continue;
            javax.swing.tree.TreeModel model = tree.getModel();
            Object root = model.getRoot();
            if (root == null) continue;
            // find the User Path node (names[0]) within depth 3
            List<Object> path = findNode(tree, model, root, names[0], 3, new ArrayList<>());
            if (path == null) continue;
            Object cur = path.get(path.size() - 1);
            for (int i = 1; i < names.length; i++) {
                Object next = null;
                for (int j = 0; j < model.getChildCount(cur); j++) {
                    Object child = model.getChild(cur, j);
                    if (labelOf(tree, child, model.isLeaf(child)).equals(names[i])) { next = child; break; }
                }
                if (next == null) {
                    List<String> labels = new ArrayList<>();
                    for (int j = 0; j < model.getChildCount(cur); j++) {
                        Object child = model.getChild(cur, j);
                        labels.add(labelOf(tree, child, model.isLeaf(child)) + " (" + child.getClass().getSimpleName() + ")");
                    }
                    NeoLoadK6Agent.log("K6 tab: debug select: '" + names[i] + "' not found under " + labelOf(tree, cur, false) + ", children=" + labels);
                    break;
                }
                path.add(next);
                cur = next;
            }
            TreePath tp = new TreePath(path.toArray());
            tree.expandPath(tp.getParentPath());
            tree.setSelectionPath(tp);
            tree.scrollPathToVisible(tp);
            return;
        }
        NeoLoadK6Agent.log("K6 tab: debug select: user path '" + names[0] + "' not found in any visible tree");
    }

    private static List<Object> findNode(JTree tree, javax.swing.tree.TreeModel model, Object node, String label, int depth, List<Object> path) {
        path.add(node);
        if (labelOf(tree, node, model.isLeaf(node)).equals(label)) return path;
        if (depth > 0) {
            for (int j = 0; j < model.getChildCount(node); j++) {
                List<Object> r = findNode(tree, model, model.getChild(node, j), label, depth - 1, new ArrayList<>(path));
                if (r != null) return r;
            }
        }
        return null;
    }

    private static void capture() {
        try {
            BufferedImage img = new BufferedImage(Math.max(1, frame.getWidth()), Math.max(1, frame.getHeight()), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            frame.paint(g);
            // Dialogs (migration prompts, errors...) are separate windows: composite the visible ones
            for (Window w : Window.getWindows()) {
                if (w == frame || !w.isShowing() || w instanceof Frame) continue; // dialogs and popup menus
                Graphics2D gw = (Graphics2D) g.create(w.getX() - frame.getX(), w.getY() - frame.getY(), w.getWidth(), w.getHeight());
                w.paint(gw);
                gw.dispose();
                NeoLoadK6Agent.log("K6 tab: capture includes " + (w instanceof Dialog ? "dialog '" + ((Dialog) w).getTitle() + "'" : "window " + w.getClass().getSimpleName()));
            }
            g.dispose();
            File out = new File(System.getProperty("user.home"), ".neotys/neoload-k6-capture.png");
            javax.imageio.ImageIO.write(img, "png", out);
            NeoLoadK6Agent.log("K6 tab: capture written to " + out);
        } catch (Throwable t) {
            NeoLoadK6Agent.log("K6 tab: capture failed: " + t);
        }
    }
}

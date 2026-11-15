package com.neotys.k6.gui;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Adds a "K6" tab at the end of NeoLoad's Results sub-navigation (Test Summary, Values, Graphs,
 * Errors, Alerts, Logs, Details, K6) showing the {@link K6ResultsPanel}: the k6 runs started with
 * "Lancer" in the Runtime K6 tab. Like the Runtime tab, the injection is retried by the periodic
 * ensure() of {@link K6DesignTabInjector} (the Results pane only exists once the view was opened).
 */
final class K6ResultsTabInjector {

    private static JFrame frame;
    private static JTabbedPane tabs;
    private static K6ResultsPanel panel;

    private K6ResultsTabInjector() {}

    static void install(JFrame f) {
        frame = f;
        if (panel == null) panel = new K6ResultsPanel();
        ensure();
    }

    static void ensure() {
        if (frame == null) return;
        try {
            if (tabs == null || panel.getParent() != tabs) tryInject();
            if (panel.isShowing()) panel.refreshIfChanged();
        } catch (Throwable t) {
            NeoLoadK6Agent.log("K6 results tab ensure() error: " + t);
        }
    }

    static boolean isOurs(Component c) {
        return panel != null && SwingUtilities.isDescendingFrom(c, panel);
    }

    /** Opens NeoLoad's Results view on the K6 tab and selects the run [resultId]. */
    static void showResult(String resultId) {
        if (panel == null) return;
        K6RuntimeTabInjector.handleDebug("view-results");
        // the Results pane may only be created now: inject, then select (retried by the timer)
        Timer t = new Timer(400, null);
        final int[] tries = {0};
        t.addActionListener(e -> {
            ensure();
            if (tabs != null && panel.getParent() == tabs) {
                tabs.setSelectedComponent(panel);
                panel.select(resultId);
                t.stop();
            } else if (++tries[0] > 15) {
                t.stop();
                NeoLoadK6Agent.log("K6 results tab: Results view not found to show " + resultId);
            }
        });
        t.start();
    }

    private static void tryInject() {
        JTabbedPane tp = findResultsTabbedPane(frame.getContentPane());
        if (tp == null) return;
        for (int i = 0; i < tp.getTabCount(); i++) if (tp.getComponentAt(i) == panel) { tabs = tp; return; }
        if (tabs != tp) {
            NeoLoadK6Agent.log("K6 results tab: Results JTabbedPane found " + tp.getClass().getName() + " tabs=" + titles(tp));
            tp.addChangeListener(e -> {
                if (tp.getSelectedComponent() == panel) {
                    panel.onShown(NeoLoadGuiInjector.detectProjectDir());
                    NeoLoadK6Agent.log("K6 results tab selected");
                }
            });
            tabs = tp;
        }
        if (panel.getParent() != null) panel.getParent().remove(panel);
        panel.setVisible(true);
        tp.addTab("K6", NeoLoadGuiInjector.loadK6Icon(), panel, "Résultats des scénarios joués avec k6 depuis Runtime → K6 → Lancer");
        tp.revalidate();
        tp.repaint();
        NeoLoadK6Agent.log("✅ K6 results tab inserted: " + titles(tp));
    }

    /**
     * The Results sub-navigation. English: Test Summary, Values, Graphs, …, Logs, Details ;
     * French (NeoLoad 2026.2): Synthèse du test, Valeurs, Graphiques, Erreurs, Alertes, Logs, Détails.
     */
    private static JTabbedPane findResultsTabbedPane(Container root) {
        List<JTabbedPane> panes = new ArrayList<>();
        collect(root, panes);
        JTabbedPane best = null;
        for (JTabbedPane tp : panes) {
            if (!isResultsPane(tp)) continue;
            if (tp.isShowing()) return tp;
            if (best == null) best = tp;
        }
        return best;
    }

    private static boolean isResultsPane(JTabbedPane tp) {
        boolean values = false, graphs = false, summary = false;
        for (int i = 0; i < tp.getTabCount(); i++) {
            String t = plain(tp.getTitleAt(i)).toLowerCase();
            if (t.equals("values") || t.equals("valeurs")) values = true;
            if (t.equals("graphs") || t.equals("graphiques")) graphs = true;
            if (t.contains("summary") || t.contains("résumé") || t.contains("synthèse")) summary = true;
        }
        return values && graphs && summary;
    }

    private static String plain(String t) {
        return t == null ? "" : t.replaceAll("<[^>]+>", "").replace("&amp;", "&").trim();
    }

    private static String titles(JTabbedPane tp) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < tp.getTabCount(); i++) out.add(plain(tp.getTitleAt(i)));
        return out.toString();
    }

    private static void collect(Container c, List<JTabbedPane> out) {
        for (Component comp : c.getComponents()) {
            if (comp instanceof JTabbedPane) out.add((JTabbedPane) comp);
            if (comp instanceof Container) collect((Container) comp, out);
        }
    }

    // =====================================================================
    // Debug channel: tab-results | rsselect N | rstab Valeurs | rsref N | rsscope <transaction>
    // =====================================================================

    static boolean handleDebug(String c) {
        if (c.equals("tab-results")) {
            ensure();
            if (tabs != null && panel.getParent() == tabs) tabs.setSelectedComponent(panel);
            return true;
        }
        if (panel == null) return false;
        if (c.startsWith("rsselect ")) { panel.debugSelect(Integer.parseInt(c.substring(9).trim())); return true; }
        if (c.startsWith("rstab ")) { panel.debugTab(c.substring(6).trim()); return true; }
        if (c.startsWith("rsref ")) { panel.debugReference(Integer.parseInt(c.substring(6).trim())); return true; }
        if (c.startsWith("rsscope ")) { panel.debugScope(c.substring(8).trim()); return true; }
        return false;
    }
}

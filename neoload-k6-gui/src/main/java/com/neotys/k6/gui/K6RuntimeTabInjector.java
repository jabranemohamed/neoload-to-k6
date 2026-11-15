package com.neotys.k6.gui;

import javax.swing.*;
import javax.swing.event.ListSelectionListener;
import java.awt.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Adds a "K6" tab at the end of NeoLoad's Runtime sub-navigation
 * (Scenarios, Runtime Overview, ..., Runtime Users, K6) showing the {@link K6ScenarioPanel}.
 *
 * The Runtime JTabbedPane only exists once the user opened the Runtime view, so the
 * injection is retried by {@link K6DesignTabInjector}'s periodic ensure(). Selections made
 * in NeoLoad's scenario list / population table are mirrored in the panel.
 */
final class K6RuntimeTabInjector {

    private static JFrame frame;
    private static JTabbedPane tabs;
    private static K6ScenarioPanel panel;
    private static final Set<JComponent> hooked = Collections.newSetFromMap(new WeakHashMap<>());
    /** Last scenario selected in NeoLoad's scenario list / last population selected in its table. */
    private static List<String> lastScenarioLabels = Collections.emptyList();
    private static List<String> lastPopulationLabels = Collections.emptyList();
    private static int selectionLogs;

    private K6RuntimeTabInjector() {}

    static void install(JFrame f) {
        frame = f;
        if (panel == null) panel = new K6ScenarioPanel();
        ensure();
    }

    /** Periodic self-check (called by K6DesignTabInjector.ensure()). */
    static void ensure() {
        if (frame == null) return;
        try {
            if (tabs == null || panel.getParent() != tabs) tryInject();
            hookLists();
        } catch (Throwable t) {
            NeoLoadK6Agent.log("K6 runtime tab ensure() error: " + t);
        }
    }

    static K6ScenarioPanel panel() { return panel; }

    static boolean isOurs(Component c) {
        return panel != null && SwingUtilities.isDescendingFrom(c, panel);
    }

    // =====================================================================
    // Tab injection
    // =====================================================================

    private static void tryInject() {
        JTabbedPane tp = findRuntimeTabbedPane(frame.getContentPane());
        if (tp == null) return;
        for (int i = 0; i < tp.getTabCount(); i++) if (tp.getComponentAt(i) == panel) { tabs = tp; return; }
        if (tabs != tp) {
            NeoLoadK6Agent.log("K6 runtime tab: Runtime JTabbedPane found " + tp.getClass().getName() + " tabs=" + tabTitles(tp));
            tp.addChangeListener(e -> {
                if (tp.getSelectedComponent() == panel) {
                    panel.onShown(NeoLoadGuiInjector.detectProjectDir());
                    List<String> combined = combinedSelection();
                    if (!combined.isEmpty()) panel.syncFromNative(combined);
                    NeoLoadK6Agent.log("K6 runtime tab selected");
                } else {
                    panel.onHidden();
                }
            });
            tabs = tp;
        }
        if (panel.getParent() != null) panel.getParent().remove(panel);
        panel.setVisible(true);
        tp.addTab("K6", NeoLoadGuiInjector.loadK6Icon(), panel, "Conversion du scénario NeoLoad sélectionné en fichier de scénario k6 (options, populations, exec)");
        tp.revalidate();
        tp.repaint();
        NeoLoadK6Agent.log("✅ K6 runtime tab inserted: " + tabTitles(tp));
    }

    /**
     * The Runtime sub-navigation. English: Scenarios, Runtime Overview, …, Runtime Users ;
     * French (NeoLoad 2026.2): Scénarios, Surveillance globale, Graphiques, Erreurs, Alertes, Surveillance utilisateurs.
     */
    private static JTabbedPane findRuntimeTabbedPane(Container root) {
        List<JTabbedPane> panes = new ArrayList<>();
        collect(root, JTabbedPane.class, panes);
        JTabbedPane best = null;
        for (JTabbedPane tp : panes) {
            if (!isRuntimePane(tp)) continue;
            if (tp.isShowing()) return tp;
            if (best == null) best = tp;
        }
        return best;
    }

    private static boolean isRuntimePane(JTabbedPane tp) {
        int runtime = 0;
        boolean scenarios = false;
        for (int i = 0; i < tp.getTabCount(); i++) {
            String t = plain(tp.getTitleAt(i));
            if (t.startsWith("Runtime") || t.startsWith("Exécution") || t.startsWith("Surveillance")) runtime++;
            if (t.equalsIgnoreCase("Scenarios") || t.equalsIgnoreCase("Scénarios")) scenarios = true;
        }
        return scenarios && runtime >= 2;
    }

    private static String plain(String t) {
        return t == null ? "" : t.replaceAll("<[^>]+>", "").replace("&amp;", "&").trim();
    }

    private static String tabTitles(JTabbedPane tp) {
        List<String> titles = new ArrayList<>();
        for (int i = 0; i < tp.getTabCount(); i++) titles.add(plain(tp.getTitleAt(i)));
        return titles.toString();
    }

    @SuppressWarnings("unchecked")
    private static <T extends Component> void collect(Container c, Class<T> type, List<T> out) {
        for (Component comp : c.getComponents()) {
            if (type.isInstance(comp)) out.add((T) comp);
            if (comp instanceof Container) collect((Container) comp, type, out);
        }
    }

    // =====================================================================
    // NeoLoad scenario list / population table → panel
    // =====================================================================

    private static void hookLists() {
        List<JList> lists = new ArrayList<>();
        collect(frame.getContentPane(), JList.class, lists);
        for (JList<?> list : lists) {
            if (hooked.contains(list) || isOurs(list) || K6DesignTabInjector.isOurs(list)) continue;
            hooked.add(list);
            ListSelectionListener l = e -> { if (!e.getValueIsAdjusting()) onNativeSelection(list, labelsOf(list)); };
            list.addListSelectionListener(l);
        }
        List<JTable> tables = new ArrayList<>();
        collect(frame.getContentPane(), JTable.class, tables);
        for (JTable table : tables) {
            if (hooked.contains(table) || isOurs(table) || K6DesignTabInjector.isOurs(table)) continue;
            hooked.add(table);
            ListSelectionListener l = e -> { if (!e.getValueIsAdjusting()) onNativeSelection(table, labelsOf(table)); };
            table.getSelectionModel().addListSelectionListener(l);
        }
    }

    /** Candidate labels of the selected list value (renderer text + toString). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<String> labelsOf(JList<?> list) {
        List<String> out = new ArrayList<>();
        Object v = list.getSelectedValue();
        if (v == null) return out;
        try {
            ListCellRenderer renderer = list.getCellRenderer();
            Component r = renderer.getListCellRendererComponent((JList) list, v, list.getSelectedIndex(), false, false);
            if (r instanceof JLabel) out.add(plain(((JLabel) r).getText()));
        } catch (Throwable ignored) {
        }
        out.add(String.valueOf(v));
        return out;
    }

    /** Candidate labels of the selected table row (every column: renderer text + toString). */
    private static List<String> labelsOf(JTable table) {
        List<String> out = new ArrayList<>();
        int row = table.getSelectedRow();
        if (row < 0) return out;
        for (int col = 0; col < table.getColumnCount(); col++) {
            Object v = table.getValueAt(row, col);
            if (v == null) continue;
            try {
                Component r = table.getCellRenderer(row, col).getTableCellRendererComponent(table, v, false, false, row, col);
                if (r instanceof JLabel) out.add(plain(((JLabel) r).getText()));
            } catch (Throwable ignored) {
            }
            out.add(String.valueOf(v));
        }
        return out;
    }

    private static void onNativeSelection(JComponent source, List<String> labels) {
        if (labels.isEmpty() || !source.isShowing()) return;
        if (selectionLogs++ < 12) NeoLoadK6Agent.log("K6 runtime tab: NeoLoad selection " + source.getClass().getName() + " " + labels);
        // Scenario list (JList) and population table (JTable) are remembered separately so that the
        // panel can select the scenario AND the population when it is shown
        if (source instanceof JList) lastScenarioLabels = labels; else lastPopulationLabels = labels;
        if (panel != null && panel.isShowing()) panel.syncFromNative(combinedSelection());
    }

    private static List<String> combinedSelection() {
        List<String> all = new ArrayList<>(lastScenarioLabels);
        all.addAll(lastPopulationLabels);
        return all;
    }

    // =====================================================================
    // Debug channel: view-runtime | view-design | tab-runtime | rtselect A|B | rtset load=30 max=40s | rtrun | rtstop | rttab Transactions
    // =====================================================================

    static boolean handleDebug(String c) {
        if (c.equals("tab-runtime")) {
            if (tabs != null) tabs.setSelectedComponent(panel);
            return true;
        }
        if (c.equals("tab-scenarios")) {
            if (tabs != null) tabs.setSelectedIndex(0);
            return true;
        }
        if (c.equals("view-runtime") || c.equals("view-design") || c.equals("view-results")) {
            String wanted = c.equals("view-runtime") ? "Runtime" : c.equals("view-design") ? "Design" : "Results";
            // NeoLoad names its view buttons whatever the language (French: Conception / Exécution / Résultats)
            String buttonName = "viewButton-" + (c.equals("view-runtime") ? "runtime" : c.equals("view-design") ? "design" : "analysis");
            List<JComponent> comps = new ArrayList<>();
            collect(frame.getContentPane(), JComponent.class, comps);
            List<String> seen = new ArrayList<>();
            for (JComponent comp : comps) {
                if (!comp.isShowing()) continue;
                String text = comp instanceof AbstractButton ? ((AbstractButton) comp).getText()
                        : comp instanceof JLabel ? ((JLabel) comp).getText() : null;
                boolean match = (text != null && plain(text).equalsIgnoreCase(wanted)) || buttonName.equals(comp.getName());
                if (!match) {
                    String[] alt = { comp.getName(), comp.getToolTipText(),
                            comp.getAccessibleContext() == null ? null : comp.getAccessibleContext().getAccessibleName() };
                    for (String a : alt) if (a != null && plain(a).equalsIgnoreCase(wanted)) match = true;
                }
                if (!match) continue;
                seen.add(comp.getClass().getName());
                if (comp instanceof AbstractButton) { ((AbstractButton) comp).doClick(); return true; }
                // a label inside a clickable navigation component: click it (and its clickable ancestor)
                Component target = comp;
                for (Component a = comp; a != null; a = a.getParent()) {
                    if (a.getMouseListeners().length > 0) { target = a; break; }
                }
                Point pt = SwingUtilities.convertPoint(comp, comp.getWidth() / 2, comp.getHeight() / 2, target);
                long now = System.currentTimeMillis();
                target.dispatchEvent(new java.awt.event.MouseEvent(target, java.awt.event.MouseEvent.MOUSE_PRESSED, now, java.awt.event.InputEvent.BUTTON1_DOWN_MASK, pt.x, pt.y, 1, false, java.awt.event.MouseEvent.BUTTON1));
                target.dispatchEvent(new java.awt.event.MouseEvent(target, java.awt.event.MouseEvent.MOUSE_RELEASED, now, 0, pt.x, pt.y, 1, false, java.awt.event.MouseEvent.BUTTON1));
                target.dispatchEvent(new java.awt.event.MouseEvent(target, java.awt.event.MouseEvent.MOUSE_CLICKED, now, 0, pt.x, pt.y, 1, false, java.awt.event.MouseEvent.BUTTON1));
                NeoLoadK6Agent.log("K6 runtime tab: debug view '" + wanted + "' clicked via " + target.getClass().getName());
                return true;
            }
            NeoLoadK6Agent.log("K6 runtime tab: debug view '" + wanted + "' not found (candidates " + seen + ")");
            return true;
        }
        if (c.startsWith("rtscenario ") || c.startsWith("rtpop ")) {
            // select an item of NeoLoad's own scenario list / population table by its label
            String wanted = c.substring(c.indexOf(' ') + 1).trim();
            if (tabs != null && tabs.getTabCount() > 0) tabs.setSelectedIndex(0); // NeoLoad's "Scenarios" tab must be showing
            if (c.startsWith("rtscenario ")) {
                List<JList> lists = new ArrayList<>();
                collect(frame.getContentPane(), JList.class, lists);
                for (JList<?> list : lists) {
                    if (!list.isShowing() || isOurs(list)) continue;
                    for (int i = 0; i < list.getModel().getSize(); i++) {
                        list.setSelectedIndex(i);
                        if (labelsOf(list).contains(wanted)) { NeoLoadK6Agent.log("K6 runtime tab: debug scenario '" + wanted + "' selected"); return true; }
                    }
                }
            } else {
                List<JTable> tables = new ArrayList<>();
                collect(frame.getContentPane(), JTable.class, tables);
                for (JTable table : tables) {
                    if (!table.isShowing() || isOurs(table)) continue;
                    for (int row = 0; row < table.getRowCount(); row++) {
                        table.setRowSelectionInterval(row, row);
                        if (labelsOf(table).contains(wanted)) { NeoLoadK6Agent.log("K6 runtime tab: debug population '" + wanted + "' selected"); return true; }
                    }
                }
            }
            NeoLoadK6Agent.log("K6 runtime tab: debug '" + wanted + "' not found");
            return true;
        }
        if (c.equals("dump-nav")) {
            // diagnostic: every showing component in the top 160 px of the frame
            List<JComponent> comps = new ArrayList<>();
            collect(frame.getContentPane(), JComponent.class, comps);
            for (JComponent comp : comps) {
                if (!comp.isShowing()) continue;
                Point p = SwingUtilities.convertPoint(comp, 0, 0, frame.getContentPane());
                if (p.y > 160 || comp.getWidth() > 600 || comp.getHeight() > 120) continue;
                String text = comp instanceof AbstractButton ? ((AbstractButton) comp).getText()
                        : comp instanceof JLabel ? ((JLabel) comp).getText() : null;
                NeoLoadK6Agent.log("nav: " + comp.getClass().getName() + " name=" + comp.getName() + " text=" + text
                        + " tip=" + comp.getToolTipText() + " acc=" + (comp.getAccessibleContext() == null ? null : comp.getAccessibleContext().getAccessibleName())
                        + " at " + p.x + "," + p.y + " " + comp.getWidth() + "x" + comp.getHeight() + " listeners=" + comp.getMouseListeners().length);
            }
            return true;
        }
        if (c.startsWith("rtset ")) {
            if (panel != null) panel.setRunOptions(c.substring(6));
            return true;
        }
        if (c.equals("rtrun") || c.equals("rtrun-confirm")) {
            // "Lancer" of the Runtime K6 tab (rtrun skips the confirmation, for the debug channel only)
            if (panel != null) panel.launch(c.equals("rtrun-confirm"));
            return true;
        }
        if (c.equals("rtclose")) {
            K6LiveRunDialog d = panel == null ? null : panel.liveRunDialog();
            if (d != null && !d.isRunning()) d.dispose();
            return true;
        }
        if (c.equals("rtstop") || c.startsWith("rttab ")) {
            K6LiveRunDialog d = panel == null ? null : panel.liveRunDialog();
            if (d != null) { if (c.equals("rtstop")) d.stopRun(); else d.selectTab(c.substring(6).trim()); }
            return true;
        }
        if (c.startsWith("rtselect ")) {
            if (panel != null) panel.selectByNames(java.util.Arrays.asList(c.substring(9).split("\\|")));
            return true;
        }
        return false;
    }
}

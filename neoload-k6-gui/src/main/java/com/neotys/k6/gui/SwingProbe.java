package com.neotys.k6.gui;

import javax.swing.*;
import javax.swing.table.TableModel;
import javax.swing.tree.TreeModel;
import java.awt.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Inspection and driving of NeoLoad's own Swing windows (obfuscated classes): component dump for the debug
 * channel, search of buttons / menu items by text or tooltip, and generic table / tree readers.
 */
final class SwingProbe {

    private SwingProbe() {
    }

    // ------------------------------------------------------------------ dump

    /** Writes the component tree of every showing window to ~/.neotys/neoload-k6-dump.txt. */
    static File dumpAll(String filter) {
        StringBuilder sb = new StringBuilder();
        for (Window w : Window.getWindows()) {
            if (!w.isShowing()) {
                if (w.isDisplayable()) sb.append("--- hidden window ").append(w.getClass().getName()).append(" '").append(titleOf(w)).append("' name=").append(w.getName()).append('\n');
                continue;
            }
            sb.append("=== WINDOW ").append(w.getClass().getName()).append(" '").append(titleOf(w)).append("' ")
                    .append(w.getBounds()).append('\n');
            if (w instanceof JFrame && ((JFrame) w).getJMenuBar() != null) dumpMenu(((JFrame) w).getJMenuBar(), sb, 1);
            dump(w, sb, 1, filter);
        }
        File out = new File(System.getProperty("user.home"), ".neotys/neoload-k6-dump.txt");
        try {
            Files.writeString(out.toPath(), sb.toString(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            NeoLoadK6Agent.log("dump failed: " + e);
        }
        return out;
    }

    private static void dumpMenu(MenuElement m, StringBuilder sb, int depth) {
        for (MenuElement e : m.getSubElements()) {
            Component c = e.getComponent();
            if (c instanceof JMenuItem) {
                JMenuItem mi = (JMenuItem) c;
                sb.append("  ".repeat(depth)).append("[menu] ").append(mi.getText())
                        .append(mi.getActionCommand() != null ? " cmd=" + mi.getActionCommand() : "").append('\n');
            }
            dumpMenu(e, sb, depth + 1);
        }
    }

    private static void dump(Component c, StringBuilder sb, int depth, String filter) {
        if (!c.isVisible()) return;
        String desc = describe(c);
        boolean ours = c.getClass().getName().startsWith("com.neotys.k6.");
        if (filter == null || filter.isEmpty() || desc.toLowerCase().contains(filter.toLowerCase())) {
            sb.append("  ".repeat(depth)).append(desc).append('\n');
        }
        if (c instanceof JTable) dumpTable((JTable) c, sb, depth + 1);
        if (c instanceof JTree) dumpTree((JTree) c, sb, depth + 1);
        if (ours) return;
        if (c instanceof Container) {
            for (Component child : ((Container) c).getComponents()) dump(child, sb, depth + 1, filter);
        }
    }

    static String describe(Component c) {
        StringBuilder d = new StringBuilder(c.getClass().getName());
        Class<?> sup = c.getClass().getSuperclass();
        if (sup != null && !c.getClass().getName().startsWith("javax.swing")) d.append(" <").append(sup.getSimpleName()).append('>');
        if (c.getName() != null) d.append(" name=").append(c.getName());
        String text = textOf(c);
        if (text != null && !text.isEmpty()) d.append(" text='").append(text).append('\'');
        if (c instanceof JComponent && ((JComponent) c).getToolTipText() != null) d.append(" tip='").append(((JComponent) c).getToolTipText()).append('\'');
        if (c instanceof AbstractButton) {
            AbstractButton b = (AbstractButton) c;
            if (b.getActionCommand() != null && !b.getActionCommand().equals(text)) d.append(" cmd=").append(b.getActionCommand());
            if (b.getAction() != null) d.append(" action=").append(b.getAction().getClass().getName());
            if (!b.isEnabled()) d.append(" DISABLED");
        }
        if (c instanceof JTabbedPane) {
            JTabbedPane t = (JTabbedPane) c;
            List<String> tabs = new ArrayList<>();
            for (int i = 0; i < t.getTabCount(); i++) tabs.add(t.getTitleAt(i));
            d.append(" tabs=").append(tabs).append(" sel=").append(t.getSelectedIndex());
        }
        if (c instanceof JProgressBar) d.append(" value=").append(((JProgressBar) c).getValue()).append(" str=").append(((JProgressBar) c).getString());
        if (c.isShowing()) d.append(" @").append(c.getWidth()).append('x').append(c.getHeight());
        return d.toString();
    }

    static String textOf(Component c) {
        try {
            if (c instanceof AbstractButton) return ((AbstractButton) c).getText();
            if (c instanceof JLabel) return ((JLabel) c).getText();
            if (c instanceof javax.swing.text.JTextComponent && !(c instanceof JEditorPane)) {
                String t = ((javax.swing.text.JTextComponent) c).getText();
                return t.length() > 120 ? t.substring(0, 120) + "…" : t;
            }
            if (c instanceof Dialog) return ((Dialog) c).getTitle();
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String titleOf(Window w) {
        if (w instanceof Dialog) return ((Dialog) w).getTitle();
        if (w instanceof Frame) return ((Frame) w).getTitle();
        return "";
    }

    private static void dumpTable(JTable t, StringBuilder sb, int depth) {
        TableModel m = t.getModel();
        List<String> cols = new ArrayList<>();
        for (int i = 0; i < m.getColumnCount(); i++) cols.add(m.getColumnName(i) + ":" + m.getColumnClass(i).getSimpleName());
        sb.append("  ".repeat(depth)).append("table model=").append(m.getClass().getName()).append(" rows=").append(m.getRowCount())
                .append(" cols=").append(cols).append('\n');
        for (int r = 0; r < Math.min(8, m.getRowCount()); r++) {
            List<String> vals = new ArrayList<>();
            for (int i = 0; i < m.getColumnCount(); i++) {
                Object v = m.getValueAt(r, i);
                vals.add(v == null ? "null" : v + " (" + v.getClass().getSimpleName() + ")");
            }
            sb.append("  ".repeat(depth + 1)).append(vals).append('\n');
        }
    }

    private static void dumpTree(JTree tree, StringBuilder sb, int depth) {
        TreeModel m = tree.getModel();
        sb.append("  ".repeat(depth)).append("tree model=").append(m.getClass().getName()).append('\n');
        dumpNode(tree, m, m.getRoot(), sb, depth + 1, 0);
    }

    private static int dumpNode(JTree tree, TreeModel m, Object node, StringBuilder sb, int depth, int count) {
        if (node == null || count > 60) return count;
        sb.append("  ".repeat(depth)).append(nodeLabel(tree, node, m.isLeaf(node))).append("  {").append(node.getClass().getName()).append("}\n");
        count++;
        if (depth > 7) return count;
        for (int i = 0; i < m.getChildCount(node) && count <= 60; i++) count = dumpNode(tree, m, m.getChild(node, i), sb, depth + 1, count);
        return count;
    }

    static String nodeLabel(JTree tree, Object node, boolean leaf) {
        String label = null;
        try {
            Component r = tree.getCellRenderer().getTreeCellRendererComponent(tree, node, false, false, leaf, 0, false);
            if (r instanceof JLabel) label = ((JLabel) r).getText();
        } catch (Throwable ignored) {
        }
        if (label == null || label.isEmpty()) label = String.valueOf(node);
        return label.replaceAll("<[^>]+>", "").trim();
    }

    /** Logs (with the call stack) when a showing window named/titled [match] is hidden or closed. */
    static int watch(String match) {
        int n = 0;
        for (Window w : Window.getWindows()) {
            if (!w.isShowing()) continue;
            String id = w.getName() + " " + titleOf(w);
            if (!id.toLowerCase().contains(match.toLowerCase())) continue;
            n++;
            w.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override public void windowClosing(java.awt.event.WindowEvent e) { trace("closing " + id); }
                @Override public void windowClosed(java.awt.event.WindowEvent e) { trace("closed " + id); }
            });
            w.addComponentListener(new java.awt.event.ComponentAdapter() {
                @Override public void componentHidden(java.awt.event.ComponentEvent e) { trace("hidden " + id); }
            });
        }
        return n;
    }

    private static void trace(String what) {
        StringBuilder sb = new StringBuilder("WATCH " + what + " on " + Thread.currentThread().getName());
        for (StackTraceElement e : new Throwable().getStackTrace()) sb.append("\n    at ").append(e);
        NeoLoadK6Agent.log(sb.toString());
    }

    /** Selects row [row] of the showing table named [name] and logs the row's backing objects (reflection). */
    static String probeRow(String name, int row) {
        for (Window w : Window.getWindows()) {
            if (!w.isShowing()) continue;
            for (JTable t : findAll(w, JTable.class, x -> name.equals(x.getName()))) {
                if (row >= 0 && row < t.getRowCount()) {
                    t.setRowSelectionInterval(row, row);
                    t.scrollRectToVisible(t.getCellRect(row, 0, true));
                }
                StringBuilder sb = new StringBuilder("PROBE " + name + " row " + row + " model " + t.getModel().getClass().getName());
                reflect(t.getModel(), sb, 1, 2, new java.util.IdentityHashMap<>(), row);
                NeoLoadK6Agent.log(sb.toString());
                return "ok";
            }
        }
        return "table not found";
    }

    private static void reflect(Object o, StringBuilder sb, int depth, int max, java.util.Map<Object, Boolean> seen, int row) {
        if (o == null || seen.containsKey(o) || depth > max) return;
        seen.put(o, true);
        for (Class<?> k = o.getClass(); k != null && k != Object.class && !k.getName().startsWith("javax.swing"); k = k.getSuperclass()) {
            for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    String vs = v == null ? "null" : v.getClass().getName() + " = " + abbreviate(String.valueOf(v));
                    sb.append("\n").append("  ".repeat(depth)).append(k.getSimpleName()).append('.').append(f.getName()).append(" : ").append(vs);
                    if (v instanceof java.util.List && row >= 0 && ((java.util.List<?>) v).size() > row) {
                        Object e = ((java.util.List<?>) v).get(row);
                        sb.append("\n").append("  ".repeat(depth + 1)).append("[row] ").append(e == null ? "null" : e.getClass().getName() + " = " + abbreviate(String.valueOf(e)));
                        reflect(e, sb, depth + 2, depth + 3, seen, -1);
                    } else if (v != null && v.getClass().getName().startsWith("com.neotys") && depth < max) {
                        reflect(v, sb, depth + 1, max, seen, row);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String abbreviate(String s) {
        s = s.replace('\n', ' ');
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    // ------------------------------------------------------------------ search

    static <T extends Component> List<T> findAll(Container root, Class<T> type, Predicate<T> accept) {
        List<T> out = new ArrayList<>();
        collect(root, type, accept, out);
        return out;
    }

    private static <T extends Component> void collect(Component c, Class<T> type, Predicate<T> accept, List<T> out) {
        if (type.isInstance(c) && accept.test(type.cast(c))) out.add(type.cast(c));
        if (c.getClass().getName().startsWith("com.neotys.k6.")) return;
        if (c instanceof Container) for (Component child : ((Container) c).getComponents()) collect(child, type, accept, out);
    }

    /** Buttons of the showing windows whose text, tooltip or action command contains [text] (case-insensitive). */
    static List<AbstractButton> findButtons(String text) {
        String t = text.toLowerCase();
        List<AbstractButton> out = new ArrayList<>();
        for (Window w : Window.getWindows()) {
            if (!w.isShowing()) continue;
            out.addAll(findAll(w, AbstractButton.class, b -> b.isShowing() && matches(b, t)));
        }
        return out;
    }

    private static boolean matches(AbstractButton b, String t) {
        if (t.startsWith("=")) return b.getText() != null && b.getText().trim().equalsIgnoreCase(t.substring(1).trim());
        return (b.getText() != null && b.getText().toLowerCase().contains(t))
                || (b.getToolTipText() != null && b.getToolTipText().toLowerCase().contains(t))
                || (b.getActionCommand() != null && b.getActionCommand().toLowerCase().contains(t));
    }

    /** Clicks the first showing, enabled button matching [text]; returns its description or null. */
    static String click(String text) {
        for (AbstractButton b : findButtons(text)) {
            if (!b.isEnabled()) continue;
            // later on the event thread: a button that opens a modal dialog would otherwise block the debug timer's action
            javax.swing.SwingUtilities.invokeLater(b::doClick);
            return describe(b);
        }
        return null;
    }
}

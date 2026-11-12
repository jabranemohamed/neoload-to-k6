package com.neotys.k6.gui;

import com.neotys.k6.converter.VariableCheck;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableRowSorter;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * "Vérifier la conversion" window: one row per variable the User Path defines or uses in NeoLoad.
 * Column 1 = NeoLoad variable (tooltip: how NeoLoad defines it), column 2 = k6 equivalent
 * (tooltip: the generated code), column 3 = green check when converted, red cross on any problem.
 * Double-clicking a row highlights its k6 code in the K6 panel.
 */
class K6ConversionCheckDialog extends JDialog {

    private static final Color OK = new Color(46, 150, 80);
    private static final Color KO = new Color(198, 40, 40);
    private static final Color MUTED = new Color(110, 110, 110);
    private static final int TOOLTIP_DISMISS_MS = 60_000;

    private final BiConsumer<Integer, Integer> showLines;
    private final RowsModel model = new RowsModel();
    private final JTable table;
    private final TableRowSorter<RowsModel> sorter = new TableRowSorter<>(model);
    private final JLabel summary = new JLabel(" ");
    private final JCheckBox onlyProblems = new JCheckBox("Afficher seulement les variables à revoir");
    private final JEditorPane detail = new JEditorPane("text/html", "");
    private String userPath = "";
    private int savedDismissDelay = -1;

    K6ConversionCheckDialog(Window owner, BiConsumer<Integer, Integer> showLines) {
        super(owner, "Vérifier la conversion", ModalityType.MODELESS);
        this.showLines = showLines;

        table = new JTable(model) {
            @Override
            public String getToolTipText(MouseEvent e) {
                int viewRow = rowAtPoint(e.getPoint());
                int viewCol = columnAtPoint(e.getPoint());
                if (viewRow < 0 || viewCol < 0) return null;
                VariableCheck.Row r = model.rows.get(convertRowIndexToModel(viewRow));
                switch (convertColumnIndexToModel(viewCol)) {
                    case 0: return neoloadTooltip(r);
                    case 1: return k6Tooltip(r);
                    default: return statusTooltip(r);
                }
            }
        };
        table.setRowSorter(sorter);
        sorter.setComparator(2, Comparator.comparing((Boolean ok) -> ok)); // ✖ first when sorted ascending
        table.setRowHeight(26);
        table.setFillsViewportHeight(true);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        table.getColumnModel().getColumn(0).setPreferredWidth(380);
        table.getColumnModel().getColumn(1).setPreferredWidth(380);
        table.getColumnModel().getColumn(2).setPreferredWidth(70);
        table.getColumnModel().getColumn(2).setMaxWidth(90);
        table.getColumnModel().getColumn(0).setCellRenderer(new NeoLoadRenderer());
        table.getColumnModel().getColumn(1).setCellRenderer(new K6Renderer());
        table.getColumnModel().getColumn(2).setCellRenderer(new StatusRenderer());
        table.getTableHeader().setReorderingAllowed(false);
        table.getSelectionModel().addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) showDetail(); });
        table.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2) goToCode();
            }
            // Long tooltips (expressions, generated code) need time to be read
            @Override public void mouseEntered(MouseEvent e) {
                if (savedDismissDelay < 0) savedDismissDelay = ToolTipManager.sharedInstance().getDismissDelay();
                ToolTipManager.sharedInstance().setDismissDelay(TOOLTIP_DISMISS_MS);
            }
            @Override public void mouseExited(MouseEvent e) { restoreDismissDelay(); }
        });
        ToolTipManager.sharedInstance().registerComponent(table);

        onlyProblems.addActionListener(e -> applyFilter());

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(12, 14, 12, 14));

        JPanel header = new JPanel(new BorderLayout(10, 4));
        JLabel intro = new JLabel("<html>Chaque variable définie ou utilisée par le parcours NeoLoad, son équivalent dans le script k6 "
                + "et son état. Survolez une cellule pour voir l'expression NeoLoad, le code k6 ou le problème ; "
                + "double-cliquez une ligne pour surligner son code dans l'onglet K6.</html>");
        intro.setForeground(MUTED);
        summary.setFont(summary.getFont().deriveFont(Font.BOLD, 13f));
        header.add(summary, BorderLayout.NORTH);
        header.add(intro, BorderLayout.CENTER);
        header.add(onlyProblems, BorderLayout.SOUTH);
        content.add(header, BorderLayout.NORTH);

        detail.setEditable(false);
        detail.putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
        JScrollPane detailScroll = new JScrollPane(detail);
        detailScroll.setBorder(BorderFactory.createTitledBorder("Détail de la variable sélectionnée"));
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, new JScrollPane(table), detailScroll);
        split.setResizeWeight(0.7);
        split.setBorder(null);
        content.add(split, BorderLayout.CENTER);

        JButton copy = new JButton("Copier le rapport");
        copy.setToolTipText("Copier le tableau (texte) dans le presse-papiers");
        copy.addActionListener(e -> Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(report()), null));
        JButton close = new JButton("Fermer");
        close.addActionListener(e -> dispose());
        JPanel south = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        south.add(copy);
        south.add(close);
        content.add(south, BorderLayout.SOUTH);

        setContentPane(content);
        setSize(1040, 680);
        setLocationRelativeTo(owner);
        getRootPane().registerKeyboardAction(e -> dispose(), KeyStroke.getKeyStroke("ESCAPE"), JComponent.WHEN_IN_FOCUSED_WINDOW);
    }

    @Override
    public void dispose() {
        restoreDismissDelay();
        super.dispose();
    }

    /** Shows the rows of [userPath] (called again when the K6 panel converts another User Path). */
    void setRows(String userPath, List<VariableCheck.Row> rows) {
        this.userPath = userPath;
        setTitle("Vérifier la conversion — " + userPath);
        model.set(rows);
        long ko = rows.stream().filter(r -> !r.getOk()).count();
        if (rows.isEmpty()) {
            summary.setForeground(MUTED);
            summary.setText("Aucune variable dans « " + userPath + " »");
        } else if (ko == 0) {
            summary.setForeground(OK);
            summary.setText("✔ « " + userPath + " » : les " + rows.size() + " variable(s) sont converties");
        } else {
            summary.setForeground(KO);
            summary.setText("✖ « " + userPath + " » : " + ko + " variable(s) à revoir sur " + rows.size()
                    + " (" + (rows.size() - ko) + " convertie(s))");
        }
        applyFilter();
        if (table.getRowCount() > 0) table.setRowSelectionInterval(0, 0);
        else detail.setText("");
    }

    private void applyFilter() {
        sorter.setRowFilter(onlyProblems.isSelected()
                ? new RowFilter<RowsModel, Integer>() {
                    @Override public boolean include(Entry<? extends RowsModel, ? extends Integer> e) {
                        return !model.rows.get(e.getIdentifier()).getOk();
                    }
                }
                : null);
    }

    private VariableCheck.Row selectedRow() {
        int v = table.getSelectedRow();
        return v < 0 ? null : model.rows.get(table.convertRowIndexToModel(v));
    }

    private void goToCode() {
        VariableCheck.Row r = selectedRow();
        if (r == null || r.getK6Line() == null) return;
        int end = r.getK6EndLine() == null ? r.getK6Line() : r.getK6EndLine();
        showLines.accept(r.getK6Line(), end);
    }

    private void showDetail() {
        VariableCheck.Row r = selectedRow();
        if (r == null) { detail.setText(""); return; }
        StringBuilder h = new StringBuilder("<html><body style='font-family:sans-serif;font-size:11px;margin:4px'>");
        h.append("<b>").append(esc(r.getNeoloadName())).append("</b> <span style='color:#6e6e6e'>· ")
                .append(esc(r.getKind())).append("</span>");
        if (r.getLocation() != null) h.append("<br><span style='color:#6e6e6e'>Défini dans : ").append(esc(r.getLocation())).append("</span>");
        h.append(statusHtml(r));
        h.append("<table width='100%' cellspacing='0' cellpadding='4'><tr valign='top'>")
                .append("<td width='50%'><b>NeoLoad</b>").append(pre(r.getNeoloadExpression(), 400)).append("</td>")
                .append("<td width='50%'><b>k6</b> <code>").append(esc(r.getK6Name())).append("</code>")
                .append(r.getK6Line() != null ? " <span style='color:#6e6e6e'>(ligne " + r.getK6Line()
                        + (r.getK6EndLine() != null && !r.getK6EndLine().equals(r.getK6Line()) ? "–" + r.getK6EndLine() : "") + ")</span>" : "")
                .append(pre(r.getK6Expression().isEmpty() ? "(aucun code k6 généré)" : r.getK6Expression(), 400)).append("</td>")
                .append("</tr></table></body></html>");
        detail.setText(h.toString());
        detail.setCaretPosition(0);
    }

    // ---------------------------------------------------------------- tooltips

    private static String neoloadTooltip(VariableCheck.Row r) {
        return "<html><b>" + esc(r.getNeoloadName()) + "</b> <span style='color:#6e6e6e'>· " + esc(r.getKind()) + "</span>"
                + (r.getLocation() != null ? "<br><span style='color:#6e6e6e'>Défini dans : " + esc(r.getLocation()) + "</span>" : "")
                + pre(r.getNeoloadExpression(), 160) + "</html>";
    }

    private static String k6Tooltip(VariableCheck.Row r) {
        String where = r.getK6Line() == null ? "<span style='color:#c62828'>Aucun code k6 trouvé</span>"
                : "<span style='color:#6e6e6e'>Ligne " + r.getK6Line() + " du script</span>";
        return "<html><b><code>" + esc(r.getK6Name()) + "</code></b><br>" + where
                + (r.getK6Expression().isEmpty() ? "" : pre(r.getK6Expression(), 160)) + "</html>";
    }

    private static String statusTooltip(VariableCheck.Row r) {
        return "<html>" + statusHtml(r) + "</html>";
    }

    private static String statusHtml(VariableCheck.Row r) {
        if (r.getOk()) return "<p style='color:#2e9650'><b>✔ Convertie</b> : code k6 trouvé, aucun problème détecté.</p>";
        StringBuilder sb = new StringBuilder("<p style='color:#c62828'><b>✖ À revoir</b></p><ul style='margin-left:14px;color:#c62828'>");
        for (String p : r.getProblems()) sb.append("<li>").append(esc(p)).append("</li>");
        return sb.append("</ul>").toString();
    }

    /** Monospace block, long lines cut to [maxCols] (a recorded body can be thousands of characters). */
    private static String pre(String text, int maxCols) {
        StringBuilder sb = new StringBuilder("<pre style='font-family:monospace;font-size:10px;margin-top:4px'>");
        String[] lines = text.split("\n", -1);
        int max = Math.min(lines.length, 40);
        for (int i = 0; i < max; i++) {
            String l = lines[i];
            if (l.length() > maxCols) l = l.substring(0, maxCols) + " …";
            sb.append(esc(l)).append('\n');
        }
        if (lines.length > max) sb.append(esc("… (" + (lines.length - max) + " ligne(s) de plus)"));
        return sb.append("</pre>").toString();
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private void restoreDismissDelay() {
        if (savedDismissDelay >= 0) {
            ToolTipManager.sharedInstance().setDismissDelay(savedDismissDelay);
            savedDismissDelay = -1;
        }
    }

    private String report() {
        StringBuilder sb = new StringBuilder("Vérification de la conversion — " + userPath + "\n\n");
        sb.append(String.format("%-40s %-45s %s%n", "Variable NeoLoad", "Variable k6", "État"));
        for (VariableCheck.Row r : model.rows) {
            sb.append(String.format("%-40s %-45s %s%n", r.getNeoloadName() + " (" + r.getKind() + ")", r.getK6Name(), r.getOk() ? "OK" : "À REVOIR"));
            for (String p : r.getProblems()) sb.append("    - ").append(p).append('\n');
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- table

    private static final class RowsModel extends AbstractTableModel {
        final List<VariableCheck.Row> rows = new ArrayList<>();
        private final String[] cols = {"Variable NeoLoad", "Variable k6", "État"};

        void set(List<VariableCheck.Row> r) { rows.clear(); rows.addAll(r); fireTableDataChanged(); }
        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return cols.length; }
        @Override public String getColumnName(int c) { return cols[c]; }
        @Override public Class<?> getColumnClass(int c) { return c == 2 ? Boolean.class : String.class; }
        @Override public Object getValueAt(int r, int c) {
            VariableCheck.Row x = rows.get(r);
            switch (c) {
                case 0: return x.getNeoloadName();
                case 1: return x.getK6Name();
                default: return x.getOk();
            }
        }
    }

    private final class NeoLoadRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean sel, boolean focus, int row, int col) {
            super.getTableCellRendererComponent(t, value, sel, focus, row, col);
            VariableCheck.Row r = model.rows.get(t.convertRowIndexToModel(row));
            String kindColor = sel ? "" : " color='#6e6e6e'";
            setText("<html><b>" + esc(r.getNeoloadName()) + "</b>&nbsp;&nbsp;<font" + kindColor + ">" + esc(r.getKind()) + "</font></html>");
            if (!sel) setBackground(r.getOk() ? t.getBackground() : new Color(255, 242, 242));
            return this;
        }
    }

    private final class K6Renderer extends DefaultTableCellRenderer {
        private final Font mono = new Font(Font.MONOSPACED, Font.PLAIN, 12);

        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean sel, boolean focus, int row, int col) {
            super.getTableCellRendererComponent(t, value, sel, focus, row, col);
            VariableCheck.Row r = model.rows.get(t.convertRowIndexToModel(row));
            setFont(mono);
            if (!sel) {
                setBackground(r.getOk() ? t.getBackground() : new Color(255, 242, 242));
                setForeground(r.getK6Line() == null ? KO : new Color(30, 30, 30));
            }
            return this;
        }
    }

    private final class StatusRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean sel, boolean focus, int row, int col) {
            super.getTableCellRendererComponent(t, "", sel, focus, row, col);
            VariableCheck.Row r = model.rows.get(t.convertRowIndexToModel(row));
            setIcon(icon(r.getOk()));
            setHorizontalAlignment(SwingConstants.CENTER);
            if (!sel) setBackground(r.getOk() ? t.getBackground() : new Color(255, 242, 242));
            return this;
        }
    }

    private static Icon okIcon, koIcon;

    /** Green check mark / red cross, drawn so they look the same on every platform. */
    private static Icon icon(boolean ok) {
        if (ok && okIcon != null) return okIcon;
        if (!ok && koIcon != null) return koIcon;
        int s = 18;
        BufferedImage img = new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setStroke(new BasicStroke(2.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(ok ? OK : KO);
        if (ok) {
            g.drawPolyline(new int[]{3, 7, 15}, new int[]{9, 14, 4}, 3);
        } else {
            g.drawLine(4, 4, 14, 14);
            g.drawLine(14, 4, 4, 14);
        }
        g.dispose();
        Icon icon = new ImageIcon(img);
        if (ok) okIcon = icon; else koIcon = icon;
        return icon;
    }
}

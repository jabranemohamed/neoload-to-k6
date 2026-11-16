package com.neotys.k6.gui;

import javax.swing.*;
import javax.swing.text.*;
import java.awt.*;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only JavaScript viewer: light syntax colouring, line-number gutter and a
 * full-width highlight of a line range (the K6 code of the selected NeoLoad element).
 */
class JsCodeView extends JPanel {

    static final Color HL_FILL = new Color(255, 103, 29, 48);
    static final Color HL_EDGE = new Color(255, 103, 29);
    private Color hlFill = HL_FILL;
    private Color hlEdge = HL_EDGE;
    private static final Color GUTTER_BG = new Color(246, 246, 246);
    private static final Color GUTTER_FG = new Color(150, 150, 150);

    private final JTextPane textPane;
    private final JScrollPane scroll;
    private final Gutter gutter;
    private final LinePainter painter = new LinePainter();
    private int hlStart = 0, hlEnd = 0; // 1-based inclusive, 0 = none
    private Object highlightTag;
    private final java.util.List<Region> regions = new java.util.ArrayList<>();
    private final java.util.List<Object> regionTags = new java.util.ArrayList<>();

    /**
     * A persistent, lightly tinted line range (e.g. the Kafka or SQL configuration block of the
     * script, or the credential lines inside it), painted under the selection highlight.
     */
    static final class Region {
        final int startLine, endLine;
        final Color fill, edge;
        /** Credential lines: drawn with a key glyph in the gutter. */
        final boolean credentials;
        final String tooltip;

        Region(int startLine, int endLine, Color fill, Color edge, boolean credentials, String tooltip) {
            this.startLine = startLine; this.endLine = endLine; this.fill = fill; this.edge = edge;
            this.credentials = credentials; this.tooltip = tooltip;
        }
    }
    private IntConsumer lineClickListener;
    private boolean internalChange;

    // --- styles
    private static final SimpleAttributeSet DEFAULT = new SimpleAttributeSet();
    private static final SimpleAttributeSet KEYWORD = new SimpleAttributeSet();
    private static final SimpleAttributeSet STRING = new SimpleAttributeSet();
    private static final SimpleAttributeSet COMMENT = new SimpleAttributeSet();
    private static final SimpleAttributeSet NUMBER = new SimpleAttributeSet();
    private static final SimpleAttributeSet CALL = new SimpleAttributeSet();

    static {
        StyleConstants.setForeground(DEFAULT, new Color(40, 40, 40));
        StyleConstants.setForeground(KEYWORD, new Color(0, 51, 179));
        StyleConstants.setBold(KEYWORD, true);
        StyleConstants.setForeground(STRING, new Color(6, 125, 23));
        StyleConstants.setForeground(COMMENT, new Color(140, 140, 140));
        StyleConstants.setItalic(COMMENT, true);
        StyleConstants.setForeground(NUMBER, new Color(23, 80, 235));
        StyleConstants.setForeground(CALL, new Color(122, 62, 157));
    }

    private static final Pattern TOKENS = Pattern.compile(
        "(?<comment>//[^\\n]*|/\\*[\\s\\S]*?\\*/)" +
        // unrolled-loop form: (a|b)* makes java.util.regex recurse once per character and overflow the stack on long tokens
        "|(?<string>'[^'\\\\\\n]*+(?:\\\\.[^'\\\\\\n]*+)*+'|\"[^\"\\\\\\n]*+(?:\\\\.[^\"\\\\\\n]*+)*+\"|`[^`\\\\]*+(?:\\\\.[^`\\\\]*+)*+`)" +
        "|(?<keyword>\\b(?:import|export|from|const|let|var|function|return|if|else|for|while|do|switch|case|break|continue|default|new|try|catch|finally|throw|typeof|instanceof|null|undefined|true|false|this|of|in)\\b)" +
        "|(?<number>\\b\\d+(?:\\.\\d+)?\\b)" +
        "|(?<call>\\b(?:http|check|group|sleep|console|JSON|Math|Date|open|__ENV|SharedArray)\\b)");

    JsCodeView() {
        super(new BorderLayout());
        textPane = new JTextPane();
        textPane.setEditable(false);
        textPane.setFont(monoFont());
        textPane.setBackground(Color.WHITE);
        textPane.setMargin(new Insets(4, 8, 4, 8));
        textPane.setHighlighter(new DefaultHighlighter());
        ((DefaultHighlighter) textPane.getHighlighter()).setDrawsLayeredHighlights(false);

        // BorderLayout holder = no line wrapping (the pane gets its preferred width)
        JPanel noWrap = new JPanel(new BorderLayout());
        noWrap.setBackground(Color.WHITE);
        noWrap.add(textPane, BorderLayout.CENTER);

        scroll = new JScrollPane(noWrap);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        gutter = new Gutter();
        scroll.setRowHeaderView(gutter);
        add(scroll, BorderLayout.CENTER);

        textPane.addMouseMotionListener(new java.awt.event.MouseMotionAdapter() {
            @Override public void mouseMoved(java.awt.event.MouseEvent e) {
                int off = textPane.viewToModel2D(e.getPoint());
                Region r = off >= 0 ? regionAt(lineOfOffset(off)) : null;
                textPane.setToolTipText(r == null ? null : r.tooltip);
            }
        });
        textPane.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) {
                if (lineClickListener == null || internalChange) return;
                int off = textPane.viewToModel2D(e.getPoint());
                if (off >= 0) lineClickListener.accept(lineOfOffset(off));
            }
        });
    }

    static Font monoFont() {
        for (String name : new String[]{"Menlo", "JetBrains Mono", "SF Mono", "Consolas", "DejaVu Sans Mono"}) {
            Font f = new Font(name, Font.PLAIN, 12);
            if (f.getFamily().equalsIgnoreCase(name)) return f;
        }
        return new Font(Font.MONOSPACED, Font.PLAIN, 12);
    }

    /** Colour of the selection highlight (orange for K6, green for Kafka, blue for SQL). */
    void setAccent(Color accent) {
        hlEdge = accent;
        hlFill = new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 48);
    }

    /** Replaces the persistent tinted regions (configuration / credential blocks). */
    void setRegions(java.util.List<Region> newRegions) {
        for (Object tag : regionTags) textPane.getHighlighter().removeHighlight(tag);
        regionTags.clear();
        regions.clear();
        regions.addAll(newRegions);
        Element root = textPane.getDocument().getDefaultRootElement();
        int count = root.getElementCount();
        for (Region r : regions) {
            if (r.startLine < 1 || r.startLine > count) continue;
            int end = Math.min(Math.max(r.endLine, r.startLine), count);
            int p0 = root.getElement(r.startLine - 1).getStartOffset();
            int p1 = root.getElement(end - 1).getEndOffset() - 1;
            try {
                regionTags.add(textPane.getHighlighter().addHighlight(p0, Math.max(p0, p1), new RegionPainter(r)));
            } catch (BadLocationException ignored) {
            }
        }
        // keep the selection on top of the regions
        if (hlStart > 0) highlightLines(hlStart, hlEnd);
        gutter.repaint();
        textPane.repaint();
    }

    private Region regionAt(int line) {
        Region best = null;
        for (Region r : regions) if (line >= r.startLine && line <= r.endLine) best = r; // last = innermost
        return best;
    }

    /** Called with the 1-based line number when the user clicks in the code. */
    void setLineClickListener(IntConsumer listener) { this.lineClickListener = listener; }

    /**
     * Builds a coloured document for [code]. Safe to call off the EDT (the document is
     * not yet attached to any component); install it with [setDocument].
     */
    /** Gherkin (.feature) colouring: keywords at the start of a line, "quoted" values, <placeholders>, @tags, # comments, | tables. */
    private static final Pattern GHERKIN_TOKENS = Pattern.compile(
        "(?<comment>(?m)^[ \\t]*#[^\\n]*|[ \\t]+#[^\\n]*)" +
        "|(?<string>\"[^\"\\n]*\"|<[A-Za-z0-9_.-]+>)" +
        "|(?<keyword>(?m)^[ \\t]*(?:Fonctionnalité|Contexte|Scénario|Plan du scénario|Plan du Scénario|Exemples|Exemple|Règle|Étant donné que|Étant donné|Soit|Quand|Lorsque|Alors|Et que|Et|Mais que|Mais)\\b:?)" +
        "|(?<number>(?m)^[ \\t]*@[^\\s]+(?:[ \\t]+@[^\\s]+)*)" +
        "|(?<call>\\|)");

    static StyledDocument buildDocument(String code) { return buildDocument(code, false); }

    static StyledDocument buildDocument(String code, boolean gherkin) {
        DefaultStyledDocument doc = new DefaultStyledDocument();
        try {
            doc.insertString(0, code, DEFAULT);
            Matcher m = (gherkin ? GHERKIN_TOKENS : TOKENS).matcher(code);
            while (m.find()) {
                AttributeSet style;
                if (m.group("comment") != null) style = COMMENT;
                else if (m.group("string") != null) style = STRING;
                else if (m.group("keyword") != null) style = KEYWORD;
                else if (m.group("number") != null) style = NUMBER;
                else style = CALL;
                doc.setCharacterAttributes(m.start(), m.end() - m.start(), style, false);
            }
        } catch (BadLocationException ignored) {
        }
        return doc;
    }

    void setDocument(StyledDocument doc) {
        internalChange = true;
        try {
            clearHighlight();
            for (Object tag : regionTags) textPane.getHighlighter().removeHighlight(tag);
            regionTags.clear();
            regions.clear();
            textPane.setDocument(doc);
            textPane.setCaretPosition(0);
            gutter.revalidate();
            gutter.repaint();
        } finally {
            internalChange = false;
        }
    }

    String getText() { return textPane.getText(); }

    int lineCount() { return textPane.getDocument().getDefaultRootElement().getElementCount(); }

    int lineOfOffset(int offset) {
        return textPane.getDocument().getDefaultRootElement().getElementIndex(offset) + 1;
    }

    void clearHighlight() {
        if (highlightTag != null) {
            textPane.getHighlighter().removeHighlight(highlightTag);
            highlightTag = null;
        }
        hlStart = hlEnd = 0;
        gutter.repaint();
    }

    /** Highlights lines [startLine, endLine] (1-based, inclusive) and scrolls them into view. */
    void highlightLines(int startLine, int endLine) {
        clearHighlight();
        Element root = textPane.getDocument().getDefaultRootElement();
        int count = root.getElementCount();
        if (startLine < 1 || startLine > count) return;
        endLine = Math.min(Math.max(endLine, startLine), count);
        hlStart = startLine;
        hlEnd = endLine;

        int p0 = root.getElement(startLine - 1).getStartOffset();
        int p1 = root.getElement(endLine - 1).getEndOffset() - 1;
        try {
            highlightTag = textPane.getHighlighter().addHighlight(p0, Math.max(p0, p1), painter);
            ToolTipManager.sharedInstance().registerComponent(textPane);
            Rectangle r0 = textPane.modelToView2D(p0).getBounds();
            Rectangle r1 = textPane.modelToView2D(Math.max(p0, p1)).getBounds();
            int viewportH = scroll.getViewport().getExtentSize().height;
            int height = r1.y + r1.height - r0.y;
            int context = 3 * r0.height;
            Rectangle target = new Rectangle(0, Math.max(0, r0.y - context), 1,
                    Math.min(height + 2 * context, Math.max(viewportH - 1, r0.height)));
            internalChange = true;
            try {
                textPane.scrollRectToVisible(target);
            } finally {
                internalChange = false;
            }
        } catch (BadLocationException ignored) {
        }
        gutter.repaint();
        textPane.repaint();
    }

    /** Full-width line highlight painted behind the text. */
    private final class LinePainter implements Highlighter.HighlightPainter {
        @Override
        public void paint(Graphics g, int p0, int p1, Shape bounds, JTextComponent c) {
            try {
                Rectangle r0 = c.modelToView2D(p0).getBounds();
                Rectangle r1 = c.modelToView2D(p1).getBounds();
                int y = r0.y;
                int h = r1.y + r1.height - r0.y;
                g.setColor(hlFill);
                g.fillRect(0, y, c.getWidth(), h);
                g.setColor(hlEdge);
                g.fillRect(0, y, 3, h);
            } catch (BadLocationException ignored) {
            }
        }
    }

    /** Full-width tinted band of a configuration / credentials region (under the selection). */
    private static final class RegionPainter implements Highlighter.HighlightPainter {
        private final Region region;
        RegionPainter(Region region) { this.region = region; }

        @Override
        public void paint(Graphics g, int p0, int p1, Shape bounds, JTextComponent c) {
            try {
                Rectangle r0 = c.modelToView2D(p0).getBounds();
                Rectangle r1 = c.modelToView2D(p1).getBounds();
                int y = r0.y;
                int h = r1.y + r1.height - r0.y;
                g.setColor(region.fill);
                g.fillRect(0, y, c.getWidth(), h);
                if (region.credentials) {
                    // dashed right-hand rule: "to be provided at run time"
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setColor(region.edge);
                    g2.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 1f, new float[]{4f, 3f}, 0f));
                    g2.drawLine(c.getWidth() - 6, y, c.getWidth() - 6, y + h);
                    g2.dispose();
                }
            } catch (BadLocationException ignored) {
            }
        }
    }

    /** Row header with line numbers; highlighted lines get an orange marker. */
    private final class Gutter extends JComponent {
        Gutter() {
            setFont(monoFont());
            setBackground(GUTTER_BG);
            setOpaque(true);
        }

        @Override
        public Dimension getPreferredSize() {
            int digits = Math.max(3, String.valueOf(lineCount()).length());
            int w = getFontMetrics(getFont()).charWidth('0') * digits + 26;
            return new Dimension(w, textPane.getPreferredSize().height + 8);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g;
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Rectangle clip = g.getClipBounds();
            g2.setColor(GUTTER_BG);
            g2.fillRect(clip.x, clip.y, clip.width, clip.height);

            Element root = textPane.getDocument().getDefaultRootElement();
            int first = root.getElementIndex(textPane.viewToModel2D(new Point(0, clip.y)));
            int last = root.getElementIndex(textPane.viewToModel2D(new Point(0, clip.y + clip.height)));
            FontMetrics fm = g2.getFontMetrics();
            int w = getWidth();
            for (int i = Math.max(0, first); i <= last && i < root.getElementCount(); i++) {
                try {
                    Rectangle r = textPane.modelToView2D(root.getElement(i).getStartOffset()).getBounds();
                    int line = i + 1;
                    Region region = regionAt(line);
                    if (region != null) {
                        g2.setColor(region.fill);
                        g2.fillRect(0, r.y, w, r.height);
                        g2.setColor(region.edge);
                        g2.fillRect(0, r.y, 3, r.height);
                        if (region.credentials) key(g2, 5, r.y + (r.height - 9) / 2, region.edge);
                    }
                    boolean hl = line >= hlStart && line <= hlEnd;
                    if (hl) {
                        g2.setColor(hlFill);
                        g2.fillRect(0, r.y, w, r.height);
                        g2.setColor(hlEdge);
                        g2.fillRect(w - 3, r.y, 3, r.height);
                    }
                    g2.setColor(hl ? hlEdge.darker() : region != null ? region.edge.darker() : GUTTER_FG);
                    String s = String.valueOf(line);
                    g2.drawString(s, w - 8 - fm.stringWidth(s), r.y + fm.getAscent());
                } catch (BadLocationException ignored) {
                }
            }
            g2.setColor(new Color(225, 225, 225));
            g2.drawLine(w - 1, clip.y, w - 1, clip.y + clip.height);
        }

        /** Tiny key glyph (credential line). */
        private void key(Graphics2D g2, int x, int y, Color c) {
            g2.setColor(c);
            g2.setStroke(new BasicStroke(1.5f));
            g2.drawOval(x, y, 5, 5);
            g2.drawLine(x + 5, y + 3, x + 11, y + 3);
            g2.drawLine(x + 9, y + 3, x + 9, y + 6);
            g2.drawLine(x + 11, y + 3, x + 11, y + 5);
        }
    }
}

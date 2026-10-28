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
    private static final Color GUTTER_BG = new Color(246, 246, 246);
    private static final Color GUTTER_FG = new Color(150, 150, 150);

    private final JTextPane textPane;
    private final JScrollPane scroll;
    private final Gutter gutter;
    private final LinePainter painter = new LinePainter();
    private int hlStart = 0, hlEnd = 0; // 1-based inclusive, 0 = none
    private Object highlightTag;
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
        "|(?<string>'(?:[^'\\\\\\n]|\\\\.)*'|\"(?:[^\"\\\\\\n]|\\\\.)*\"|`(?:[^`\\\\]|\\\\.)*`)" +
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

    /** Called with the 1-based line number when the user clicks in the code. */
    void setLineClickListener(IntConsumer listener) { this.lineClickListener = listener; }

    /**
     * Builds a coloured document for [code]. Safe to call off the EDT (the document is
     * not yet attached to any component); install it with [setDocument].
     */
    static StyledDocument buildDocument(String code) {
        DefaultStyledDocument doc = new DefaultStyledDocument();
        try {
            doc.insertString(0, code, DEFAULT);
            Matcher m = TOKENS.matcher(code);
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
    private static final class LinePainter implements Highlighter.HighlightPainter {
        @Override
        public void paint(Graphics g, int p0, int p1, Shape bounds, JTextComponent c) {
            try {
                Rectangle r0 = c.modelToView2D(p0).getBounds();
                Rectangle r1 = c.modelToView2D(p1).getBounds();
                int y = r0.y;
                int h = r1.y + r1.height - r0.y;
                g.setColor(HL_FILL);
                g.fillRect(0, y, c.getWidth(), h);
                g.setColor(HL_EDGE);
                g.fillRect(0, y, 3, h);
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
            int w = getFontMetrics(getFont()).charWidth('0') * digits + 14;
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
                    boolean hl = line >= hlStart && line <= hlEnd;
                    if (hl) {
                        g2.setColor(HL_FILL);
                        g2.fillRect(0, r.y, w, r.height);
                        g2.setColor(HL_EDGE);
                        g2.fillRect(w - 3, r.y, 3, r.height);
                    }
                    g2.setColor(hl ? HL_EDGE.darker() : GUTTER_FG);
                    String s = String.valueOf(line);
                    g2.drawString(s, w - 8 - fm.stringWidth(s), r.y + fm.getAscent());
                } catch (BadLocationException ignored) {
                }
            }
            g2.setColor(new Color(225, 225, 225));
            g2.drawLine(w - 1, clip.y, w - 1, clip.y + clip.height);
        }
    }
}

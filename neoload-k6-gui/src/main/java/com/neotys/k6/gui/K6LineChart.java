package com.neotys.k6.gui;

import com.neotys.k6.validate.K6ScenarioRunner;

import javax.swing.*;
import java.awt.*;
import java.awt.geom.Path2D;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Line chart of k6 per-second points: VUs, requests/s and errors/s on the left axis, p95 and
 * average response times (ms) on the right axis. Used by the live run window and the Results K6 tab.
 */
class K6LineChart extends JPanel {

    static final Color C_VUS = new Color(55, 138, 221);
    static final Color C_RPS = new Color(29, 158, 117);
    static final Color C_P95 = new Color(216, 90, 48);
    static final Color C_AVG = new Color(127, 119, 221);
    static final Color C_ERR = new Color(226, 75, 74);
    private static final Color MUTED = new Color(110, 110, 110);

    private List<K6ScenarioRunner.Point> points = Collections.emptyList();
    private boolean vus = true, rps = true, p95 = true, avg = false, errors = false;
    private String emptyText = "En attente des premières mesures…";

    K6LineChart() {
        setBackground(Color.WHITE);
        setBorder(BorderFactory.createLineBorder(new Color(225, 225, 225)));
    }

    void setPoints(List<K6ScenarioRunner.Point> p) { points = p == null ? Collections.emptyList() : p; repaint(); }

    void setSeries(boolean vus, boolean rps, boolean p95, boolean avg, boolean errors) {
        this.vus = vus; this.rps = rps; this.p95 = p95; this.avg = avg; this.errors = errors;
        repaint();
    }

    void setEmptyText(String text) { emptyText = text; repaint(); }

    @Override
    protected void paintComponent(Graphics g0) {
        super.paintComponent(g0);
        Graphics2D g = (Graphics2D) g0.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int left = 44, right = 64, top = 22, bottom = 22;
        int w = getWidth() - left - right, h = getHeight() - top - bottom;
        g.setFont(getFont().deriveFont(10f));
        legend(g, left, 14);
        if (w <= 10 || h <= 10) { g.dispose(); return; }
        double maxL = 1, maxR = 1;
        long maxT = 10;
        for (K6ScenarioRunner.Point p : points) {
            if (vus) maxL = Math.max(maxL, p.getVus());
            if (rps) maxL = Math.max(maxL, p.getRps());
            if (errors) maxL = Math.max(maxL, p.getErrors());
            if (p95) maxR = Math.max(maxR, p.getP95Ms());
            if (avg) maxR = Math.max(maxR, p.getAvgMs());
            maxT = Math.max(maxT, p.getSecond());
        }
        maxL = nice(maxL);
        maxR = nice(maxR);
        boolean rightAxis = p95 || avg;
        for (int i = 0; i <= 4; i++) {
            int y = top + h - h * i / 4;
            g.setColor(new Color(235, 235, 235));
            g.drawLine(left, y, left + w, y);
            g.setColor(MUTED);
            g.drawString(fmtNum(maxL * i / 4), 4, y + 4);
            if (rightAxis) g.drawString(fmtNum(maxR * i / 4) + " ms", left + w + 4, y + 4);
        }
        for (int i = 0; i <= 5; i++) {
            long t = maxT * i / 5;
            g.drawString(K6LiveRunDialog.fmt(t), left + (int) (w * i / 5.0) - 14, top + h + 15);
        }
        if (points.isEmpty()) {
            g.drawString(emptyText, left + w / 2 - g.getFontMetrics().stringWidth(emptyText) / 2, top + h / 2);
            g.dispose();
            return;
        }
        if (vus) line(g, C_VUS, left, top, w, h, maxT, maxL, 0);
        if (rps) line(g, C_RPS, left, top, w, h, maxT, maxL, 1);
        if (errors) line(g, C_ERR, left, top, w, h, maxT, maxL, 4);
        if (p95) line(g, C_P95, left, top, w, h, maxT, maxR, 2);
        if (avg) line(g, C_AVG, left, top, w, h, maxT, maxR, 3);
        g.dispose();
    }

    private void line(Graphics2D g, Color c, int left, int top, int w, int h, long maxT, double max, int which) {
        Path2D path = new Path2D.Double();
        boolean first = true;
        for (K6ScenarioRunner.Point p : points) {
            double v = which == 0 ? p.getVus() : which == 1 ? p.getRps() : which == 2 ? p.getP95Ms() : which == 3 ? p.getAvgMs() : p.getErrors();
            if ((which == 2 || which == 3) && v <= 0) continue;
            double x = left + w * (double) p.getSecond() / maxT;
            double y = top + h - h * Math.min(1, v / max);
            if (first) { path.moveTo(x, y); first = false; } else path.lineTo(x, y);
        }
        g.setColor(c);
        g.setStroke(new BasicStroke(1.8f));
        g.draw(path);
    }

    private void legend(Graphics2D g, int x, int y) {
        Object[][] items = {{vus, C_VUS, "VU actifs"}, {rps, C_RPS, "Requêtes/s"}, {errors, C_ERR, "Erreurs/s"},
                {p95, C_P95, "p95 (ms, axe de droite)"}, {avg, C_AVG, "Moyenne (ms, axe de droite)"}};
        for (Object[] it : items) {
            if (!(Boolean) it[0]) continue;
            g.setColor((Color) it[1]);
            g.fillRect(x, y - 4, 12, 3);
            g.setColor(MUTED);
            g.drawString((String) it[2], x + 16, y);
            x += 30 + g.getFontMetrics().stringWidth((String) it[2]);
        }
    }

    private static double nice(double v) {
        double p = Math.pow(10, Math.floor(Math.log10(v)));
        for (double m : new double[]{1, 2, 2.5, 5, 10}) if (v <= m * p) return m * p;
        return 10 * p;
    }

    private static String fmtNum(double v) {
        return v == Math.floor(v) ? String.valueOf((long) v) : String.format(Locale.ROOT, "%.1f", v);
    }
}

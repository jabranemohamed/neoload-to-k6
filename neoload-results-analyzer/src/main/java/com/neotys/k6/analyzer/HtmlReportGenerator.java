package com.neotys.k6.analyzer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Generates a professional dark-theme HTML performance report from NeoLoad results.
 * No LLM needed — instant, algorithmic analysis with beautiful rendering.
 */
public class HtmlReportGenerator {

    public static String generate(ResultsData data) {
        StringBuilder html = new StringBuilder();

        // Compute derived metrics — use global data, not transaction sums (transaction errors != request errors)
        int totalTransactions = data.totalRequests > 0 ? data.totalRequests : data.transactions.stream().mapToInt(t -> t.count).sum();
        int totalTransactionErrors = data.totalErrors;
        double successRate = totalTransactions > 0 ? ((totalTransactions - Math.min(totalTransactionErrors, totalTransactions)) / (double) totalTransactions) * 100 : 100;

        // Sort transactions by avg response time (desc) for "slowest" table
        List<ResultsData.TransactionStat> byAvg = data.transactions.stream()
                .filter(t -> parseDouble(t.avg) > 0)
                .sorted((a, b) -> Double.compare(parseDouble(b.avg), parseDouble(a.avg)))
                .collect(Collectors.toList());

        // Sort by count (desc) for "volume" table
        List<ResultsData.TransactionStat> byVolume = data.transactions.stream()
                .filter(t -> t.count > 0)
                .sorted((a, b) -> Integer.compare(b.count, a.count))
                .collect(Collectors.toList());

        // Transactions with errors
        List<ResultsData.TransactionStat> withErrors = data.transactions.stream()
                .filter(t -> t.errors > 0)
                .sorted((a, b) -> Integer.compare(b.errors, a.errors))
                .collect(Collectors.toList());

        // Verdict
        String verdictClass, verdictIcon, verdictTitle, verdictText;
        if (data.errorRate >= 5 || byAvg.stream().anyMatch(t -> parseDouble(t.avg) > 30)) {
            verdictClass = "alert-box"; verdictIcon = "ri-close-circle-line"; verdictTitle = "NO-GO — Problèmes critiques";
            verdictText = "Des temps de réponse excessifs et/ou un taux d'erreur élevé nécessitent des corrections avant mise en production.";
        } else if (data.errorRate >= 1 || byAvg.stream().anyMatch(t -> parseDouble(t.avg) > 5)) {
            verdictClass = "warning-box"; verdictIcon = "ri-alert-line"; verdictTitle = "GO avec réserves — Points d'attention";
            verdictText = "Les performances sont globalement acceptables mais certaines transactions nécessitent une optimisation.";
        } else {
            verdictClass = "summary-box"; verdictIcon = "ri-checkbox-circle-line"; verdictTitle = "GO — Bilan global positif";
            verdictText = String.format("Taux de succès de %.2f%% sur %s transactions. Temps de réponse moyen de %ss.",
                    successRate, formatNum(totalTransactions), data.avgRequestResponseTime);
        }

        html.append("""
<!DOCTYPE html>
<html lang="fr">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=1400">
    <title>Rapport Performance — """).append(esc(data.testName)).append("""
</title>
    <link href="https://fonts.googleapis.com/css2?family=EB+Garamond:wght@400;600;700&family=Work+Sans:wght@300;400;500;600;700&display=swap" rel="stylesheet">
    <link href="https://cdn.jsdelivr.net/npm/remixicon@3.5.0/fonts/remixicon.css" rel="stylesheet">
    <style>
""").append(CSS).append("""
    </style>
</head>
<body>
    <div class="container">
        <header>
            <h1><i class="ri-dashboard-3-line"></i> Rapport de Performance</h1>
            <p class="subtitle">""").append(esc(data.testName)).append(" — ").append(esc(data.scenarioName)).append("""
</p>
            <span class="date-badge"><i class="ri-calendar-line"></i> """).append(esc(data.testDate)).append(" — Durée: ").append(esc(data.duration)).append("""
</span>
        </header>
""");

        // KPI Cards
        html.append("""
        <h2 class="section-title"><i class="ri-bar-chart-box-line"></i> Indicateurs globaux</h2>
        <div class="kpi-grid">
""");
        kpiCard(html, "Temps réponse moyen", data.avgRequestResponseTime + "s",
                (int)(data.avgRequestResponseTime * 1000) + " ms par requête", "teal", "ri-timer-line");
        kpiCard(html, "Requêtes/seconde", String.valueOf(data.avgRequestsPerSec),
                formatNum(data.totalRequests) + " requêtes totales", "gold", "ri-speed-line");
        kpiCard(html, "Utilisateurs", String.valueOf(data.totalUsers),
                formatNum(data.totalIterations) + " itérations", "blue", "ri-group-line");
        String errColor = data.totalErrors == 0 ? "green" : data.errorRate > 1 ? "red" : "purple";
        kpiCard(html, "Erreurs", String.valueOf(data.totalErrors),
                String.format("Taux: %.2f%%", data.errorRate), errColor, "ri-error-warning-line");
        html.append("        </div>\n");

        // Stats grid
        html.append("""
        <div class="stats-grid">
            <div class="stat-box">
                <h3><i class="ri-exchange-line"></i> Transactions</h3>
""");
        statRow(html, "Total", formatNum(totalTransactions), null);
        statRow(html, "En succès", formatNum(totalTransactions - totalTransactionErrors), "success");
        statRow(html, "En échec", formatNum(totalTransactionErrors), totalTransactionErrors > 0 ? "error" : "success");
        statRow(html, "Taux de succès", String.format("%.2f%%", successRate), successRate > 99 ? "success" : "error");
        html.append("            </div>\n");

        html.append("""
            <div class="stat-box">
                <h3><i class="ri-send-plane-line"></i> Requêtes</h3>
""");
        statRow(html, "Total", formatNum(data.totalRequests), null);
        statRow(html, "Débit (Req/s)", String.valueOf(data.avgRequestsPerSec), null);
        statRow(html, "Temps moyen", data.avgRequestResponseTime + "s", null);
        statRow(html, "Erreurs", formatNum(data.totalErrors), data.totalErrors > 0 ? "error" : "success");
        html.append("            </div>\n");

        // Error breakdown
        html.append("""
            <div class="stat-box">
                <h3><i class="ri-pie-chart-line"></i> Répartition erreurs</h3>
""");
        if (withErrors.isEmpty()) {
            statRow(html, "Aucune erreur détectée", "✅", "success");
        } else {
            for (var t : withErrors.subList(0, Math.min(5, withErrors.size()))) {
                statRow(html, truncate(t.name, 35), String.valueOf(t.errors), "error");
            }
        }
        html.append("            </div>\n        </div>\n");

        // Top slow transactions
        if (!byAvg.isEmpty()) {
            html.append("""
        <div class="table-container">
            <h2 class="section-title"><i class="ri-time-line"></i> Top transactions par temps de réponse</h2>
            <table class="data-table">
                <thead><tr>
                    <th>#</th><th>Transaction</th><th>Min</th><th>Moy</th><th>Max</th>
                    <th>Nombre</th><th>Erreurs</th><th>P50</th><th>P95</th><th>P99</th>
                </tr></thead>
                <tbody>
""");
            int rank = 0;
            for (var t : byAvg.subList(0, Math.min(10, byAvg.size()))) {
                rank++;
                String rankClass = rank == 1 ? "gold" : rank == 2 ? "silver" : rank == 3 ? "bronze" : "";
                double avg = parseDouble(t.avg);
                String avgClass = avg > 5 ? "error" : avg > 1 ? "highlight" : "success";
                String maxClass = parseDouble(t.max) > 30 ? "error" : parseDouble(t.max) > 5 ? "warning" : "";
                String errBadge = t.errors == 0 ? "zero" : t.errors > 10 ? "high" : "low";

                html.append("                <tr>\n");
                html.append("                    <td><span class=\"rank-badge ").append(rankClass).append("\">").append(rank).append("</span></td>\n");
                html.append("                    <td class=\"transaction-name\">").append(esc(t.name)).append("</td>\n");
                html.append("                    <td class=\"value-cell\">").append(fmtTime(t.min)).append("</td>\n");
                html.append("                    <td class=\"value-cell ").append(avgClass).append("\">").append(fmtTime(t.avg)).append("</td>\n");
                html.append("                    <td class=\"value-cell ").append(maxClass).append("\">").append(fmtTime(t.max)).append("</td>\n");
                html.append("                    <td class=\"value-cell\">").append(formatNum(t.count)).append("</td>\n");
                html.append("                    <td><span class=\"error-badge ").append(errBadge).append("\">").append(t.errors).append("</span></td>\n");
                html.append("                    <td class=\"value-cell\">").append(fmtTime(t.p50)).append("</td>\n");
                html.append("                    <td class=\"value-cell\">").append(fmtTime(t.p95)).append("</td>\n");
                html.append("                    <td class=\"value-cell\">").append(fmtTime(t.p99)).append("</td>\n");
                html.append("                </tr>\n");
            }
            html.append("                </tbody></table></div>\n");
        }

        // Top volume transactions
        if (!byVolume.isEmpty()) {
            int maxCount = byVolume.get(0).count;
            html.append("""
        <div class="table-container">
            <h2 class="section-title"><i class="ri-bar-chart-horizontal-line"></i> Top transactions par volume</h2>
            <table class="data-table">
                <thead><tr>
                    <th>#</th><th>Transaction</th><th>Nombre</th><th>Moy</th><th>Erreurs</th><th>Charge relative</th>
                </tr></thead>
                <tbody>
""");
            int rank = 0;
            for (var t : byVolume.subList(0, Math.min(10, byVolume.size()))) {
                rank++;
                String rankClass = rank == 1 ? "gold" : rank == 2 ? "silver" : rank == 3 ? "bronze" : "";
                double avg = parseDouble(t.avg);
                String avgClass = avg > 0 && avg < 0.5 ? "success" : avg > 2 ? "error" : "";
                int pct = maxCount > 0 ? (int)((t.count / (double) maxCount) * 100) : 0;
                String barColor = t.errors > 5 ? "red" : avg > 2 ? "orange" : "green";
                String errBadge = t.errors == 0 ? "zero" : t.errors > 10 ? "high" : "low";

                html.append("                <tr>\n");
                html.append("                    <td><span class=\"rank-badge ").append(rankClass).append("\">").append(rank).append("</span></td>\n");
                html.append("                    <td class=\"transaction-name\">").append(esc(t.name)).append("</td>\n");
                html.append("                    <td class=\"value-cell highlight\">").append(formatNum(t.count)).append("</td>\n");
                html.append("                    <td class=\"value-cell ").append(avgClass).append("\">").append(fmtTime(t.avg)).append("</td>\n");
                html.append("                    <td><span class=\"error-badge ").append(errBadge).append("\">").append(t.errors).append("</span></td>\n");
                html.append("                    <td><div class=\"progress-container\">");
                html.append("<div class=\"progress-bar\"><div class=\"progress-fill ").append(barColor).append("\" style=\"width:").append(pct).append("%\"></div></div>");
                html.append("<span class=\"value-cell\">").append(pct).append("%</span></div></td>\n");
                html.append("                </tr>\n");
            }
            html.append("                </tbody></table></div>\n");
        }

        // Verdict box
        html.append("        <div class=\"").append(verdictClass).append("\">\n");
        html.append("            <div class=\"summary-icon\"><i class=\"").append(verdictIcon).append("\"></i></div>\n");
        html.append("            <div class=\"summary-content\"><h3>").append(esc(verdictTitle)).append("</h3>\n");
        html.append("            <p>").append(esc(verdictText)).append("</p></div></div>\n");

        // Points d'attention
        if (!withErrors.isEmpty() || byAvg.stream().anyMatch(t -> parseDouble(t.avg) > 3)) {
            html.append("        <div class=\"alert-box\">\n");
            html.append("            <div class=\"summary-icon\"><i class=\"ri-alert-line\"></i></div>\n");
            html.append("            <div class=\"summary-content\"><h3>Points d'attention</h3><p>");

            List<String> issues = new ArrayList<>();
            long slowCount = byAvg.stream().filter(t -> parseDouble(t.avg) > 3).count();
            if (slowCount > 0) issues.add("<strong>" + slowCount + " transaction(s) lente(s)</strong> (avg > 3s)");
            if (totalTransactionErrors > 0) issues.add("<strong>" + totalTransactionErrors + " erreurs</strong> sur les transactions");
            for (var t : withErrors.subList(0, Math.min(3, withErrors.size()))) {
                issues.add(esc(t.name) + " : " + t.errors + " erreurs");
            }
            html.append(String.join(". ", issues)).append(".</p></div></div>\n");
        }

        // Footer
        html.append("""
        <footer>
            <p>Rapport généré automatiquement par NeoLoad K6 Plugin • """).append(esc(data.testDate)).append("""
</p>
        </footer>
    </div>
    <script>
    // Listen for theme changes from parent window
    window.addEventListener('message', function(e) {
        if (e.data && e.data.theme) {
            document.documentElement.setAttribute('data-theme', e.data.theme);
        }
    });
    // Check parent theme on load
    try {
        var parentTheme = window.parent.document.documentElement.getAttribute('data-theme');
        if (parentTheme) document.documentElement.setAttribute('data-theme', parentTheme);
    } catch(e) {}
    </script>
</body>
</html>
""");

        return html.toString();
    }

    /**
     * Generate and save the report to a file.
     */
    public static Path generateToFile(ResultsData data, Path outputDir) throws IOException {
        Files.createDirectories(outputDir);
        String fileName = "rapport_" + data.testName.replaceAll("[^a-zA-Z0-9_-]", "_").toLowerCase() + ".html";
        Path file = outputDir.resolve(fileName);
        Files.writeString(file, generate(data));
        return file;
    }

    // --- Helpers ---

    private static void kpiCard(StringBuilder html, String title, String value, String detail, String color, String icon) {
        html.append("            <div class=\"kpi-card ").append(color).append("\">\n");
        html.append("                <div class=\"kpi-header\"><span class=\"kpi-title\">").append(esc(title)).append("</span>\n");
        html.append("                <div class=\"kpi-icon ").append(color).append("\"><i class=\"").append(icon).append("\"></i></div></div>\n");
        html.append("                <div class=\"kpi-value ").append(color).append("\">").append(esc(value)).append("</div>\n");
        html.append("                <div class=\"kpi-detail\">").append(esc(detail)).append("</div></div>\n");
    }

    private static void statRow(StringBuilder html, String label, String value, String cls) {
        html.append("                <div class=\"stat-row\"><span class=\"stat-label\">").append(esc(label)).append("</span>");
        html.append("<span class=\"stat-value").append(cls != null ? " " + cls : "").append("\">").append(esc(value)).append("</span></div>\n");
    }

    private static String fmtTime(String v) {
        if (v == null || v.equals("-") || v.isEmpty()) return "-";
        try {
            double d = Double.parseDouble(v.replace(",", "."));
            return String.format("%.3fs", d);
        } catch (Exception e) { return v; }
    }

    private static double parseDouble(String v) {
        if (v == null || v.equals("-") || v.isEmpty()) return 0;
        try { return Double.parseDouble(v.replace(",", ".")); }
        catch (Exception e) { return 0; }
    }

    private static String formatNum(int n) { return String.format("%,d", n).replace(',', ' '); }

    private static String truncate(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max - 2) + ".." : (s != null ? s : "");
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    // --- CSS (same style as rapport_osd, with light theme support) ---
    private static final String CSS = """
* { margin: 0; padding: 0; box-sizing: border-box; }

/* Light theme overrides */
[data-theme="light"] body { background: #f1f5f9 !important; color: #1e293b !important; }
[data-theme="light"] .kpi-card, [data-theme="light"] .stat-box, [data-theme="light"] .table-container {
    background: #ffffff !important; border-color: #e2e8f0 !important; box-shadow: 0 2px 10px rgba(0,0,0,0.06) !important; }
[data-theme="light"] .kpi-title, [data-theme="light"] .stat-label { color: #64748b !important; }
[data-theme="light"] .kpi-value, [data-theme="light"] .stat-value, [data-theme="light"] .value-cell { color: #1e293b !important; }
[data-theme="light"] .kpi-value.teal { color: #0d9488 !important; } [data-theme="light"] .kpi-value.gold { color: #d97706 !important; }
[data-theme="light"] .kpi-value.blue { color: #2563eb !important; } [data-theme="light"] .kpi-value.red { color: #dc2626 !important; }
[data-theme="light"] .kpi-value.green { color: #059669 !important; } [data-theme="light"] .kpi-value.purple { color: #7c3aed !important; }
[data-theme="light"] .stat-value.success { color: #059669 !important; } [data-theme="light"] .stat-value.error { color: #dc2626 !important; }
[data-theme="light"] .value-cell.highlight { color: #d97706 !important; } [data-theme="light"] .value-cell.success { color: #059669 !important; }
[data-theme="light"] .value-cell.error { color: #dc2626 !important; } [data-theme="light"] .value-cell.warning { color: #ea580c !important; }
[data-theme="light"] .data-table th { background: #f8fafc !important; color: #64748b !important; border-color: #e2e8f0 !important; }
[data-theme="light"] .data-table td { border-color: #f1f5f9 !important; color: #334155 !important; }
[data-theme="light"] .data-table tr:hover { background: #f8fafc !important; }
[data-theme="light"] .transaction-name { color: #1e293b !important; }
[data-theme="light"] .stat-row { border-color: #f1f5f9 !important; }
[data-theme="light"] .summary-box { background: #ecfdf5 !important; border-color: #059669 !important; }
[data-theme="light"] .summary-content h3 { color: #059669 !important; } [data-theme="light"] .summary-content p { color: #064e3b !important; }
[data-theme="light"] .alert-box { background: #fef2f2 !important; border-color: #dc2626 !important; }
[data-theme="light"] .alert-box h3 { color: #dc2626 !important; } [data-theme="light"] .alert-box p { color: #7f1d1d !important; }
[data-theme="light"] .warning-box { background: #fffbeb !important; border-color: #d97706 !important; }
[data-theme="light"] .warning-box h3 { color: #d97706 !important; } [data-theme="light"] .warning-box p { color: #78350f !important; }
[data-theme="light"] header h1 { color: #1e293b !important; } [data-theme="light"] .subtitle { color: #64748b !important; }
[data-theme="light"] .section-title { color: #1e293b !important; }
[data-theme="light"] footer { border-color: #e2e8f0 !important; color: #94a3b8 !important; }
[data-theme="light"] .kpi-detail { color: #94a3b8 !important; }

body { font-family: 'Work Sans', sans-serif; background: linear-gradient(135deg, #0f172a 0%, #1e293b 100%); min-height: 100vh; padding: 40px; color: #e2e8f0; }
.container { max-width: 1400px; margin: 0 auto; }
header { text-align: center; margin-bottom: 40px; }
h1 { font-family: 'EB Garamond', serif; font-size: 2.5rem; font-weight: 700; color: #f1f5f9; margin-bottom: 10px; display: flex; align-items: center; justify-content: center; gap: 15px; }
h1 i { color: #10b981; }
.subtitle { font-size: 1.1rem; color: #94a3b8; }
.date-badge { display: inline-block; background: linear-gradient(135deg, #10b981, #059669); color: white; padding: 8px 20px; border-radius: 50px; font-weight: 600; font-size: 0.9rem; margin-top: 15px; }
.section-title { font-family: 'EB Garamond', serif; font-size: 1.5rem; font-weight: 600; color: #f1f5f9; margin-bottom: 20px; display: flex; align-items: center; gap: 10px; }
.section-title i { color: #10b981; }
.kpi-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 20px; margin-bottom: 30px; }
.kpi-card { background: linear-gradient(135deg, #1e293b, #334155); border-radius: 16px; padding: 25px; box-shadow: 0 4px 20px rgba(0,0,0,0.3); position: relative; overflow: hidden; border: 1px solid #475569; }
.kpi-card::before { content: ''; position: absolute; top: 0; left: 0; width: 100%; height: 4px; }
.kpi-card.teal::before { background: linear-gradient(90deg, #14b8a6, #2dd4bf); }
.kpi-card.gold::before { background: linear-gradient(90deg, #f59e0b, #fbbf24); }
.kpi-card.purple::before { background: linear-gradient(90deg, #a855f7, #c084fc); }
.kpi-card.blue::before { background: linear-gradient(90deg, #3b82f6, #60a5fa); }
.kpi-card.green::before { background: linear-gradient(90deg, #10b981, #34d399); }
.kpi-card.red::before { background: linear-gradient(90deg, #ef4444, #f87171); }
.kpi-header { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 15px; }
.kpi-title { font-size: 0.85rem; font-weight: 600; color: #94a3b8; text-transform: uppercase; letter-spacing: 0.5px; }
.kpi-icon { width: 45px; height: 45px; border-radius: 12px; display: flex; align-items: center; justify-content: center; font-size: 1.4rem; flex-shrink: 0; }
.kpi-icon.teal { background: rgba(20,184,166,0.25); color: #2dd4bf; }
.kpi-icon.gold { background: rgba(245,158,11,0.25); color: #fbbf24; }
.kpi-icon.purple { background: rgba(168,85,247,0.25); color: #c084fc; }
.kpi-icon.blue { background: rgba(59,130,246,0.25); color: #60a5fa; }
.kpi-icon.green { background: rgba(16,185,129,0.25); color: #34d399; }
.kpi-icon.red { background: rgba(239,68,68,0.25); color: #f87171; }
.kpi-value { font-family: 'EB Garamond', serif; font-size: 2rem; font-weight: 700; color: #f1f5f9; margin-bottom: 5px; }
.kpi-value.teal { color: #2dd4bf; } .kpi-value.gold { color: #fbbf24; } .kpi-value.purple { color: #c084fc; }
.kpi-value.blue { color: #60a5fa; } .kpi-value.green { color: #34d399; } .kpi-value.red { color: #f87171; }
.kpi-detail { font-size: 0.85rem; color: #64748b; }
.stats-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 20px; margin-bottom: 30px; }
.stat-box { background: linear-gradient(135deg, #1e293b, #334155); border-radius: 16px; padding: 25px; box-shadow: 0 4px 20px rgba(0,0,0,0.3); border: 1px solid #475569; }
.stat-box h3 { font-family: 'EB Garamond', serif; font-size: 1.2rem; font-weight: 600; color: #f1f5f9; margin-bottom: 20px; display: flex; align-items: center; gap: 10px; }
.stat-box h3 i { color: #10b981; }
.stat-row { display: flex; justify-content: space-between; align-items: center; padding: 12px 0; border-bottom: 1px solid #334155; }
.stat-row:last-child { border-bottom: none; }
.stat-label { color: #94a3b8; font-size: 0.9rem; }
.stat-value { font-family: 'EB Garamond', serif; font-size: 1.1rem; font-weight: 600; color: #f1f5f9; }
.stat-value.success { color: #34d399; } .stat-value.error { color: #f87171; }
.table-container { background: linear-gradient(135deg, #1e293b, #334155); border-radius: 16px; padding: 30px; box-shadow: 0 4px 20px rgba(0,0,0,0.3); border: 1px solid #475569; margin-bottom: 30px; overflow-x: auto; }
.data-table { width: 100%; border-collapse: collapse; }
.data-table th { text-align: left; padding: 15px 12px; font-size: 0.8rem; font-weight: 600; color: #94a3b8; text-transform: uppercase; letter-spacing: 0.5px; border-bottom: 2px solid #475569; white-space: nowrap; }
.data-table td { padding: 14px 12px; border-bottom: 1px solid #334155; font-size: 0.9rem; color: #e2e8f0; }
.data-table tr:last-child td { border-bottom: none; }
.data-table tr:hover { background: rgba(71,85,105,0.3); }
.transaction-name { font-weight: 500; color: #f1f5f9; max-width: 350px; }
.value-cell { font-family: 'EB Garamond', serif; font-size: 1rem; font-weight: 600; }
.value-cell.highlight { color: #fbbf24; } .value-cell.success { color: #34d399; }
.value-cell.error { color: #f87171; } .value-cell.warning { color: #fb923c; }
.error-badge { display: inline-block; padding: 4px 10px; border-radius: 20px; font-size: 0.8rem; font-weight: 600; }
.error-badge.zero { background: rgba(16,185,129,0.2); color: #34d399; }
.error-badge.low { background: rgba(251,146,60,0.2); color: #fb923c; }
.error-badge.high { background: rgba(239,68,68,0.2); color: #f87171; }
.rank-badge { display: inline-flex; align-items: center; justify-content: center; width: 28px; height: 28px; border-radius: 50%; font-size: 0.8rem; font-weight: 700; background: linear-gradient(135deg, #475569, #334155); color: #f1f5f9; }
.rank-badge.gold { background: linear-gradient(135deg, #f59e0b, #d97706); }
.rank-badge.silver { background: linear-gradient(135deg, #94a3b8, #64748b); }
.rank-badge.bronze { background: linear-gradient(135deg, #c2410c, #9a3412); }
.progress-container { display: flex; align-items: center; gap: 10px; }
.progress-bar { flex: 1; height: 8px; background: #334155; border-radius: 4px; overflow: hidden; }
.progress-fill { height: 100%; border-radius: 4px; }
.progress-fill.green { background: linear-gradient(90deg, #10b981, #34d399); }
.progress-fill.orange { background: linear-gradient(90deg, #f59e0b, #fbbf24); }
.progress-fill.red { background: linear-gradient(90deg, #ef4444, #f87171); }
.summary-box { background: linear-gradient(135deg, #064e3b, #065f46); border-radius: 16px; padding: 25px 30px; display: flex; align-items: center; gap: 20px; border: 1px solid #10b981; margin-top: 30px; }
.summary-icon { width: 60px; height: 60px; background: rgba(16,185,129,0.3); border-radius: 50%; display: flex; align-items: center; justify-content: center; font-size: 1.8rem; color: #34d399; flex-shrink: 0; }
.summary-content h3 { font-family: 'EB Garamond', serif; font-size: 1.3rem; font-weight: 600; color: #34d399; margin-bottom: 8px; }
.summary-content p { color: #a7f3d0; font-size: 0.95rem; line-height: 1.6; }
.alert-box { background: linear-gradient(135deg, #7f1d1d, #991b1b); border-radius: 16px; padding: 25px 30px; display: flex; align-items: center; gap: 20px; border: 1px solid #ef4444; margin-top: 20px; }
.alert-box .summary-icon { background: rgba(239,68,68,0.3); color: #f87171; }
.alert-box h3 { color: #f87171; } .alert-box p { color: #fecaca; }
.warning-box { background: linear-gradient(135deg, #78350f, #92400e); border-radius: 16px; padding: 25px 30px; display: flex; align-items: center; gap: 20px; border: 1px solid #f59e0b; margin-top: 20px; }
.warning-box .summary-icon { background: rgba(245,158,11,0.3); color: #fbbf24; }
.warning-box h3 { color: #fbbf24; } .warning-box p { color: #fef3c7; }
footer { text-align: center; margin-top: 40px; padding-top: 20px; border-top: 1px solid #475569; color: #64748b; font-size: 0.85rem; }
@media (max-width: 1200px) { .kpi-grid { grid-template-columns: repeat(2, 1fr); } }
""";
}

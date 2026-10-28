package com.neotys.k6.analyzer;

import java.util.ArrayList;
import java.util.List;

/**
 * Model for parsed NeoLoad test results.
 */
public class ResultsData {

    // Test metadata
    public String testName = "";
    public String testDate = "";
    public String duration = "";
    public String neoloadVersion = "";
    public String scenarioName = "";
    public String resultId = "";

    // Global stats
    public int totalUsers = 0;
    public int totalPages = 0;
    public int totalRequests = 0;
    public int totalErrors = 0;
    public int totalIterations = 0;
    public double errorRate = 0.0;
    public double avgPageResponseTime = 0.0;
    public double avgRequestResponseTime = 0.0;
    public double avgThroughput = 0.0;
    public double avgRequestsPerSec = 0.0;

    // Detailed stats
    public List<TransactionStat> transactions = new ArrayList<>();
    public List<PageStat> pages = new ArrayList<>();
    public List<ErrorEntry> topErrors = new ArrayList<>();
    public List<String> alerts = new ArrayList<>();

    // Raw summary text for Claude context
    public String rawSummaryText = "";

    public static class TransactionStat {
        public String name;
        public String userPath;
        public String min, avg, max;
        public int count;
        public int errors;
        public double errorPercent;
        public String p50, p95, p99;
        public String stdDev;
        public String avg90;

        @Override
        public String toString() {
            return String.format("%-50s | Avg: %8s | P95: %8s | Count: %6d | Err: %d (%.1f%%)",
                    name, avg, p95, count, errors, errorPercent);
        }
    }

    public static class PageStat {
        public String name;
        public String userPath;
        public String min, avg, max;
        public int count;
        public int errors;
        public double errorPercent;
        public String p50, p95, p99;
    }

    public static class ErrorEntry {
        public String message;
        public int count;
        public String userPath;
        public String transaction;
    }

    /**
     * Generates a COMPACT text summary optimized for small LLMs.
     * Minimizes tokens while keeping all critical data.
     */
    public String toAnalysisText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Test:").append(testName).append(" Date:").append(testDate).append(" Dur:").append(duration).append("\n");
        sb.append("Users:").append(totalUsers).append(" Reqs:").append(totalRequests);
        sb.append(" Errs:").append(totalErrors).append(" ErrRate:").append(String.format("%.2f%%", errorRate));
        sb.append(" AvgResp:").append(avgRequestResponseTime).append("s");
        sb.append(" Req/s:").append(avgRequestsPerSec).append("\n\n");

        if (!transactions.isEmpty()) {
            sb.append("Transactions (Name|Avg|P95|P99|Max|Count|Err|Err%):\n");
            // Only include transactions with actual data (count > 0 or meaningful avg)
            int included = 0;
            for (TransactionStat t : transactions) {
                if (included >= 20) { sb.append("...(").append(transactions.size() - 20).append(" more)\n"); break; }
                String avg = (t.avg != null && !t.avg.equals("-") && !t.avg.equals("0")) ? t.avg : "-";
                sb.append(truncate(t.name, 40)).append("|").append(avg)
                        .append("|").append(t.p95 != null ? t.p95 : "-")
                        .append("|").append(t.p99 != null ? t.p99 : "-")
                        .append("|").append(t.max != null ? t.max : "-")
                        .append("|").append(t.count).append("|").append(t.errors)
                        .append("|").append(String.format("%.1f%%", t.errorPercent)).append("\n");
                included++;
            }
            sb.append("\n");
        }

        if (!topErrors.isEmpty()) {
            sb.append("Errors:\n");
            for (int i = 0; i < Math.min(topErrors.size(), 5); i++) {
                ErrorEntry e = topErrors.get(i);
                sb.append("[").append(e.count).append("] ").append(truncate(e.message, 80)).append("\n");
            }
        }

        return sb.toString();
    }

    private String truncate(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max - 3) + "..." : (s != null ? s : "");
    }
}

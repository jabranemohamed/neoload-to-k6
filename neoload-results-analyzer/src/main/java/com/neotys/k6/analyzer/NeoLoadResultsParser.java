package com.neotys.k6.analyzer;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Parses NeoLoad HTML test reports into structured ResultsData.
 * Handles the actual NeoLoad HTML format with classes like "field1", "titleCell", "bordered".
 */
public class NeoLoadResultsParser {

    public ResultsData parse(Path resultDir) throws Exception {
        ResultsData data = new ResultsData();
        data.resultId = resultDir.getFileName().toString();

        Path summaryDir = resultDir.resolve("summary/index_files");
        if (!Files.exists(summaryDir)) {
            throw new RuntimeException("No summary reports found in " + resultDir);
        }

        parseProperties(resultDir.resolve("additionalbenchinfo.properties"), data);
        parseSummary(summaryDir.resolve("summary.html"), data);
        parseTransactions(summaryDir.resolve("transactions.html"), data);
        parsePages(summaryDir.resolve("pages.html"), data);
        parseSettings(summaryDir.resolve("settings.html"), data);

        data.rawSummaryText = data.toAnalysisText();
        return data;
    }

    public List<Path> listResults(Path projectDir) {
        Path resultsDir = projectDir.resolve("results");
        if (!Files.exists(resultsDir)) return Collections.emptyList();
        try {
            return Files.list(resultsDir)
                    .filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("result_"))
                    .filter(p -> Files.exists(p.resolve("summary")))
                    .sorted(Comparator.<Path, Long>comparing(p -> {
                        try { return Files.getLastModifiedTime(p).toMillis(); }
                        catch (Exception e) { return 0L; }
                    }).reversed())
                    .collect(Collectors.toList());
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    // --- Properties ---
    private void parseProperties(Path propsFile, ResultsData data) {
        if (!Files.exists(propsFile)) return;
        try {
            Properties props = new Properties();
            try (FileInputStream fis = new FileInputStream(propsFile.toFile())) { props.load(fis); }
            data.neoloadVersion = props.getProperty("product.version", "");
            data.testDate = props.getProperty("bench.startdate", "");
        } catch (Exception e) { /* ignore */ }
    }

    // --- Summary ---
    private void parseSummary(Path file, ResultsData data) {
        if (!Files.exists(file)) return;
        try {
            Document doc = Jsoup.parse(file.toFile(), "UTF-8");

            // Parse "titleCell" rows for test metadata
            for (Element td : doc.select("td.titleCell")) {
                String label = td.text().trim().toLowerCase();
                Element valueTd = td.nextElementSibling();
                if (valueTd == null) continue;
                String value = valueTd.text().trim();

                if (label.contains("name") && !label.contains("scenario")) data.testName = value;
                else if (label.contains("project")) { if (data.testName.isEmpty()) data.testName = value; }
                else if (label.contains("scenario")) data.scenarioName = value;
                else if (label.equals("duration")) data.duration = value;
                else if (label.contains("start date")) data.testDate = value;
            }

            // Parse "field1" cells for statistics (NeoLoad uses class="field1" for metric labels)
            for (Element td : doc.select("td.field1")) {
                String label = td.text().trim().toLowerCase();
                Element valueTd = td.nextElementSibling();
                if (valueTd == null) continue;
                String value = valueTd.text().trim().replace("\u00a0", " ").trim();

                if (label.contains("total pages")) data.totalPages = parseInt(value);
                else if (label.contains("total requests")) data.totalRequests = parseInt(value);
                else if (label.contains("total users")) data.totalUsers = parseInt(value);
                else if (label.contains("total iterations")) data.totalIterations = parseInt(value);
                else if (label.contains("total request error") || label.contains("total action error"))
                    data.totalErrors = Math.max(data.totalErrors, parseInt(value));
                else if (label.contains("error rate")) data.errorRate = parseDouble(value.replace("%", ""));
                else if (label.contains("average request") && label.contains("response"))
                    data.avgRequestResponseTime = parseDouble(value.replace("s", ""));
                else if (label.contains("average page") && label.contains("response"))
                    data.avgPageResponseTime = parseDouble(value.replace("s", ""));
                else if (label.contains("average requests/s") || label.contains("average requests"))
                    data.avgRequestsPerSec = parseDouble(value);
                else if (label.contains("average throughput"))
                    data.avgThroughput = parseDouble(value.replaceAll("[^0-9.]", ""));
            }

            // Parse transaction stats from summary (uses "bordered" class)
            parseBorderedTable(doc, data);

            // Parse errors section
            for (Element table : doc.select("table")) {
                Elements rows = table.select("tr");
                for (Element row : rows) {
                    Elements cells = row.select("td");
                    if (cells.size() >= 2) {
                        String firstCell = cells.first().text().trim();
                        // Error rows have format: ErrorName | Count | Description
                        if (firstCell.contains("FAILED") || firstCell.contains("ERROR")
                                || firstCell.contains("Timeout") || firstCell.contains("Exception")) {
                            ResultsData.ErrorEntry err = new ResultsData.ErrorEntry();
                            err.message = firstCell;
                            err.count = parseInt(cells.get(1).text());
                            data.topErrors.add(err);
                        }
                    }
                }
            }

        } catch (Exception e) {
            System.err.println("[Analyzer] Failed to parse summary: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Parse tables with "bordered" class cells — NeoLoad transaction stats format.
     * Format: name | Min | Avg | Max | Count | Err | Err% | P50 | P95 | P99 | StdDev | Avg90
     */
    private void parseBorderedTable(Document doc, ResultsData data) {
        for (Element table : doc.select("table")) {
            Elements rows = table.select("tr");
            if (rows.isEmpty()) continue;

            // Check if header has Min/Avg/Max
            Element headerRow = rows.first();
            String headerText = headerRow.text();
            if (!headerText.contains("Min") || !headerText.contains("Avg")) continue;

            for (int i = 1; i < rows.size(); i++) {
                Element row = rows.get(i);
                // Get name from the div.tablelabel or first td
                String name = "";
                Element labelDiv = row.selectFirst("div.tablelabel");
                if (labelDiv != null) {
                    name = labelDiv.text().trim();
                }

                // Get all "bordered" value cells
                Elements valueCells = row.select("td.line1right, td.line2right, td[class*=bordered]");
                if (valueCells.size() < 6) {
                    // Try colspan cells (container names without values)
                    Element colspanTd = row.selectFirst("td[colspan]");
                    if (colspanTd != null && name.isEmpty()) {
                        name = colspanTd.text().trim();
                    }
                    continue;
                }

                // If no name found from label, get from first td
                if (name.isEmpty()) {
                    Element firstTd = row.selectFirst("td");
                    if (firstTd != null) name = firstTd.text().trim();
                }

                ResultsData.TransactionStat tx = new ResultsData.TransactionStat();
                tx.name = name;
                tx.min = clean(valueCells.get(0).text());
                tx.avg = clean(valueCells.get(1).text());
                tx.max = clean(valueCells.get(2).text());
                tx.count = parseInt(valueCells.get(3).text());
                tx.errors = parseInt(valueCells.get(4).text());
                tx.errorPercent = parseDouble(valueCells.get(5).text().replace("%", ""));

                if (valueCells.size() > 6) tx.p50 = clean(valueCells.get(6).text());
                if (valueCells.size() > 7) tx.p95 = clean(valueCells.get(7).text());
                if (valueCells.size() > 8) tx.p99 = clean(valueCells.get(8).text());
                if (valueCells.size() > 9) tx.stdDev = clean(valueCells.get(9).text());
                if (valueCells.size() > 10) tx.avg90 = clean(valueCells.get(10).text());

                // Skip entries with numeric-only names (summary rows, not real transactions)
                boolean isNumericName = tx.name.matches("^[0-9.\\-]+$");
                if (!tx.name.isEmpty() && !isNumericName
                        && !data.transactions.stream().anyMatch(t -> t.name.equals(tx.name))) {
                    data.transactions.add(tx);
                }
            }
        }
    }

    // --- Transactions page ---
    private void parseTransactions(Path file, ResultsData data) {
        if (!Files.exists(file)) return;
        try {
            Document doc = Jsoup.parse(file.toFile(), "UTF-8");
            parseBorderedTable(doc, data);
        } catch (Exception e) {
            System.err.println("[Analyzer] Failed to parse transactions: " + e.getMessage());
        }
    }

    // --- Pages ---
    private void parsePages(Path file, ResultsData data) {
        if (!Files.exists(file)) return;
        try {
            Document doc = Jsoup.parse(file.toFile(), "UTF-8");
            for (Element table : doc.select("table")) {
                Elements rows = table.select("tr");
                if (rows.isEmpty()) continue;
                String header = rows.first().text();
                if (!header.contains("Min") || !header.contains("Avg")) continue;

                for (int i = 1; i < rows.size(); i++) {
                    Element row = rows.get(i);
                    Elements cells = row.select("td.line1right, td.line2right, td[class*=bordered]");
                    if (cells.size() < 5) continue;

                    String name = "";
                    Element labelDiv = row.selectFirst("div.tablelabel");
                    if (labelDiv != null) name = labelDiv.text().trim();
                    if (name.isEmpty()) {
                        Element first = row.selectFirst("td");
                        if (first != null) name = first.text().trim();
                    }

                    ResultsData.PageStat page = new ResultsData.PageStat();
                    page.name = name;
                    page.min = clean(cells.get(0).text());
                    page.avg = clean(cells.get(1).text());
                    page.max = clean(cells.get(2).text());
                    page.count = parseInt(cells.get(3).text());
                    page.errors = parseInt(cells.get(4).text());

                    if (!page.name.isEmpty() && page.count > 0) data.pages.add(page);
                }
            }
        } catch (Exception e) {
            System.err.println("[Analyzer] Failed to parse pages: " + e.getMessage());
        }
    }

    // --- Settings ---
    private void parseSettings(Path file, ResultsData data) {
        if (!Files.exists(file)) return;
        try {
            Document doc = Jsoup.parse(file.toFile(), "UTF-8");
            for (Element td : doc.select("td.titleCell")) {
                String label = td.text().trim().toLowerCase();
                Element valueTd = td.nextElementSibling();
                if (valueTd == null) continue;
                String value = valueTd.text().trim();
                if (label.contains("scenario") && data.scenarioName.isEmpty()) data.scenarioName = value;
                if (label.contains("duration") && data.duration.isEmpty()) data.duration = value;
            }
        } catch (Exception e) { /* ignore */ }
    }

    // --- Utilities ---
    private String clean(String v) {
        if (v == null) return "-";
        v = v.trim().replace("\u00a0", " ").trim();
        return v.isEmpty() || v.equals("-") ? "-" : v;
    }

    private int parseInt(String v) {
        try { return Integer.parseInt(v.trim().replace(",", "").replace("\u00a0", "").replace(" ", "")); }
        catch (Exception e) { return 0; }
    }

    private double parseDouble(String v) {
        try { return Double.parseDouble(v.trim().replace(",", ".").replace("\u00a0", "").replace(" ", "")); }
        catch (Exception e) { return 0.0; }
    }
}

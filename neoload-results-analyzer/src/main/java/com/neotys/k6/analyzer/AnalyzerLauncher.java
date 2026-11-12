package com.neotys.k6.analyzer;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.Path;

/**
 * Orchestrates the analysis workflow:
 * 1. Parse NeoLoad results
 * 2. Start web server
 * 3. Open browser
 */
public class AnalyzerLauncher {

    private static LocalWebServer server;
    private static final int DEFAULT_PORT = 8686;

    /**
     * Launch with Claude Code CLI (uses existing subscription, fast).
     */
    public static void launchWithClaudeCode(Path resultDir, String claudePath) throws Exception {
        stopServer();
        ResultsData results = new NeoLoadResultsParser().parse(resultDir);
        System.out.println("[Analyzer] Parsed: " + results.testName + " | " + results.totalRequests + " requests");

        int port = DEFAULT_PORT;
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                server = new LocalWebServer(port);
                server.start(results, ClaudeAnalyzer.claudeCode(claudePath));
                break;
            } catch (java.net.BindException e) { port++; server = null; }
        }
        if (server == null) throw new RuntimeException("No available port");
        openBrowser(port);
    }

    /**
     * Launch with Claude Code CLI on results that are already loaded (e.g. a k6 run saved by the plugin).
     */
    public static void launchWithClaudeCode(ResultsData results, String claudePath) throws Exception {
        stopServer();
        int port = DEFAULT_PORT;
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                server = new LocalWebServer(port);
                server.start(results, ClaudeAnalyzer.claudeCode(claudePath));
                break;
            } catch (java.net.BindException e) { port++; server = null; }
        }
        if (server == null) throw new RuntimeException("No available port");
        openBrowser(port);
    }

    /**
     * Launch with Gemini (Google, fast, free).
     */
    public static void launchWithGemini(Path resultDir, String apiKey) throws Exception {
        stopServer();
        ResultsData results = new NeoLoadResultsParser().parse(resultDir);
        System.out.println("[Analyzer] Parsed: " + results.testName + " | " + results.totalRequests + " requests");

        int port = DEFAULT_PORT;
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                server = new LocalWebServer(port);
                server.start(results, ClaudeAnalyzer.gemini(apiKey));
                break;
            } catch (java.net.BindException e) { port++; server = null; }
        }
        if (server == null) throw new RuntimeException("No available port");
        openBrowser(port);
    }

    /**
     * Launch with Ollama (local LLM).
     */
    public static void launchWithOllama(Path resultDir, String model, String ollamaUrl) throws Exception {
        stopServer();
        NeoLoadResultsParser parser = new NeoLoadResultsParser();
        ResultsData results = parser.parse(resultDir);
        System.out.println("[Analyzer] Parsed: " + results.testName + " | " + results.totalRequests + " requests");

        int port = DEFAULT_PORT;
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                server = new LocalWebServer(port);
                server.start(results, model, ollamaUrl);
                break;
            } catch (java.net.BindException e) {
                port++;
                server = null;
            }
        }
        if (server == null) throw new RuntimeException("No available port");
        openBrowser(port);
    }

    /**
     * Launch with Claude API.
     */
    public static void launch(Path resultDir, String apiKey) throws Exception {
        // Stop any running server
        stopServer();

        // Parse results
        NeoLoadResultsParser parser = new NeoLoadResultsParser();
        ResultsData results = parser.parse(resultDir);

        System.out.println("[Analyzer] Parsed results: " + results.testName
                + " | " + results.totalRequests + " requests"
                + " | " + results.transactions.size() + " transactions");

        int port = DEFAULT_PORT;
        for (int attempt = 0; attempt < 10; attempt++) {
            try {
                server = new LocalWebServer(port);
                server.start(results, apiKey);
                break;
            } catch (java.net.BindException e) {
                port++;
                server = null;
            }
        }
        if (server == null) throw new RuntimeException("No available port");
        openBrowser(port);
    }

    private static void openBrowser(int port) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { if (server != null) server.stop(); }));
        String url = "http://127.0.0.1:" + port;
        System.out.println("[Analyzer] Opening browser: " + url);
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(url));
            } else {
                Runtime.getRuntime().exec(new String[]{"open", url});
            }
        } catch (Exception e) {
            System.out.println("[Analyzer] Open manually: " + url);
        }
    }

    /**
     * Launch with comparison data (two result sets).
     */
    public static void launchComparison(Path resultDir1, Path resultDir2, String apiKey) throws Exception {
        stopServer();

        NeoLoadResultsParser parser = new NeoLoadResultsParser();
        ResultsData results1 = parser.parse(resultDir1);
        ResultsData results2 = parser.parse(resultDir2);

        int port = DEFAULT_PORT;
        server = new LocalWebServer(port);
        server.start(results2, apiKey); // Latest as primary
        server.setComparisonResults(results1); // Reference

        String url = "http://127.0.0.1:" + port;
        if (Desktop.isDesktopSupported()) {
            Desktop.getDesktop().browse(new URI(url));
        } else {
            Runtime.getRuntime().exec(new String[]{"open", url});
        }
    }

    public static void stopServer() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }
}

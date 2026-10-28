package com.neotys.k6.analyzer;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * Embedded HTTP server serving the analysis web UI.
 * Uses JDK built-in HttpServer — zero external dependencies.
 */
public class LocalWebServer {

    private final int port;
    private HttpServer server;
    private ResultsData currentResults;
    private ResultsData comparisonResults;
    private ClaudeAnalyzer claudeAnalyzer;
    private final Gson gson = new Gson();

    public LocalWebServer(int port) {
        this.port = port;
    }

    /**
     * Start with a pre-configured analyzer.
     */
    public void start(ResultsData results, ClaudeAnalyzer analyzer) throws IOException {
        this.currentResults = results;
        this.claudeAnalyzer = analyzer;
        startServer();
    }

    /** Start with Ollama */
    public void start(ResultsData results, String model, String ollamaUrl) throws IOException {
        start(results, ClaudeAnalyzer.ollama(model, ollamaUrl));
    }

    /** Start with Claude API */
    public void start(ResultsData results, String apiKey) throws IOException {
        this.currentResults = results;
        this.claudeAnalyzer = new ClaudeAnalyzer(apiKey);
        startServer();
    }

    private void startServer() throws IOException {

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        // Use non-daemon threads so the server stays alive
        server.setExecutor(Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "Analyzer-HTTP");
            t.setDaemon(false); // Keep JVM alive
            return t;
        }));

        // Static files
        server.createContext("/", this::serveStaticFile);
        server.createContext("/style.css", this::serveStaticFile);
        server.createContext("/app.js", this::serveStaticFile);

        // API endpoints
        server.createContext("/api/results", this::handleGetResults);
        server.createContext("/api/analyze", this::handleAnalyze);
        server.createContext("/api/report", this::handleReport);
        server.createContext("/api/status", this::handleStatus);

        server.start();
        System.out.println("[Analyzer] Web server started at http://127.0.0.1:" + port);
    }

    public void stop() {
        if (server != null) {
            server.stop(1);
            System.out.println("[Analyzer] Web server stopped");
        }
    }

    public void setComparisonResults(ResultsData data) {
        this.comparisonResults = data;
    }

    public int getPort() { return port; }

    // --- Static file serving ---

    private void serveStaticFile(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/")) path = "/index.html";

        String resourcePath = "/web" + path;
        InputStream is = getClass().getResourceAsStream(resourcePath);

        if (is == null) {
            sendResponse(exchange, 404, "text/plain", "Not found: " + path);
            return;
        }

        String contentType = switch (path.substring(path.lastIndexOf('.'))) {
            case ".html" -> "text/html; charset=utf-8";
            case ".css" -> "text/css; charset=utf-8";
            case ".js" -> "application/javascript; charset=utf-8";
            case ".json" -> "application/json; charset=utf-8";
            case ".png" -> "image/png";
            default -> "application/octet-stream";
        };

        byte[] content = is.readAllBytes();
        is.close();
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(200, content.length);
        exchange.getResponseBody().write(content);
        exchange.getResponseBody().close();
    }

    // --- API: Get parsed results ---

    private void handleGetResults(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equals("GET")) {
            sendResponse(exchange, 405, "text/plain", "Method not allowed");
            return;
        }
        String json = gson.toJson(currentResults);
        sendResponse(exchange, 200, "application/json", json);
    }

    // --- API: Analyze with Claude (streaming SSE) ---

    private void handleAnalyze(HttpExchange exchange) throws IOException {
        if (exchange.getRequestMethod().equals("OPTIONS")) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "POST, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
            exchange.sendResponseHeaders(204, -1);
            return;
        }

        if (!exchange.getRequestMethod().equals("POST")) {
            sendResponse(exchange, 405, "text/plain", "Method not allowed");
            return;
        }

        // Read request body
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonObject req = JsonParser.parseString(body).getAsJsonObject();
        String type = req.has("type") ? req.get("type").getAsString() : "performance";
        String customPrompt = req.has("prompt") ? req.get("prompt").getAsString() : null;

        // For custom prompts, override the type to pass the user's question
        if ("custom".equals(type) && customPrompt != null) {
            // Store custom prompt in results data for the analyzer to use
            currentResults.rawSummaryText = currentResults.toAnalysisText();
            type = "custom:" + customPrompt;
        }

        // Set up SSE streaming
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(200, 0);

        OutputStream os = exchange.getResponseBody();

        // Send an immediate SSE event so the client knows we're connected
        System.out.println("[Analyzer] Starting analysis: type=" + type);
        os.write("data: {\"text\":\"⏳ Chargement du modèle IA...\\n\"}\n\n".getBytes(StandardCharsets.UTF_8));
        os.flush();

        claudeAnalyzer.analyzeStreaming(
                type,
                currentResults,
                comparisonResults,
                // onChunk: send SSE data event
                (chunk) -> {
                    try {
                        // Escape for JSON
                        String escaped = chunk.replace("\\", "\\\\").replace("\"", "\\\"")
                                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
                        os.write(("data: {\"text\":\"" + escaped + "\"}\n\n").getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    } catch (IOException e) {
                        // Client disconnected
                    }
                },
                // onDone
                () -> {
                    try {
                        System.out.println("[Analyzer] Analysis complete");
                        os.write("data: {\"done\": true}\n\n".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        os.close();
                    } catch (IOException e) { /* ignore */ }
                },
                // onError
                (error) -> {
                    try {
                        String escaped = error.replace("\\", "\\\\").replace("\"", "\\\"")
                                .replace("\n", "\\n").replace("\r", "");
                        System.out.println("[Analyzer] Analysis error: " + error);
                        os.write(("data: {\"error\":\"" + escaped + "\"}\n\n").getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        os.close();
                    } catch (IOException e) { /* ignore */ }
                }
        );
    }

    // --- API: Generate HTML report (instant, no LLM) ---

    private void handleReport(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equals("GET")) {
            sendResponse(exchange, 405, "text/plain", "Method not allowed");
            return;
        }
        System.out.println("[Analyzer] Generating HTML report...");
        String report = HtmlReportGenerator.generate(currentResults);
        sendResponse(exchange, 200, "text/html; charset=utf-8", report);
    }

    // --- API: Health check ---

    private void handleStatus(HttpExchange exchange) throws IOException {
        JsonObject status = new JsonObject();
        status.addProperty("status", "ok");
        status.addProperty("testName", currentResults.testName);
        status.addProperty("hasComparison", comparisonResults != null);
        sendResponse(exchange, 200, "application/json", gson.toJson(status));
    }

    // --- Helper ---

    private void sendResponse(HttpExchange exchange, int code, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.getResponseBody().close();
    }
}

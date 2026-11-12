package com.neotys.k6.analyzer;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Consumer;

/**
 * Calls an LLM API to analyze NeoLoad test results.
 * Supports: Gemini (Google, free), Ollama (local), Claude (Anthropic).
 */
public class ClaudeAnalyzer {

    public enum Provider { CLAUDE_CODE, GEMINI, OLLAMA, CLAUDE }

    private final Provider provider;
    private final String model;
    private final String apiKey;
    private final String ollamaUrl;
    private final HttpClient httpClient;

    /** Claude Code CLI (uses current session's Claude, free) */
    public static ClaudeAnalyzer claudeCode(String claudePath) {
        return new ClaudeAnalyzer(Provider.CLAUDE_CODE, claudePath, null, null);
    }

    /** Gemini (Google) */
    public static ClaudeAnalyzer gemini(String apiKey) {
        return new ClaudeAnalyzer(Provider.GEMINI, "gemini-2.0-flash", apiKey, null);
    }

    /** Ollama (local) */
    public static ClaudeAnalyzer ollama(String model, String url) {
        return new ClaudeAnalyzer(Provider.OLLAMA, model, null, url);
    }

    /** Claude (Anthropic) */
    public static ClaudeAnalyzer claude(String apiKey) {
        return new ClaudeAnalyzer(Provider.CLAUDE, "claude-sonnet-4-20250514", apiKey, null);
    }

    private ClaudeAnalyzer(Provider provider, String model, String apiKey, String ollamaUrl) {
        this.provider = provider;
        this.model = model;
        this.apiKey = apiKey;
        this.ollamaUrl = ollamaUrl;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    }

    // Legacy constructors
    public ClaudeAnalyzer(String model, String ollamaUrl) { this(Provider.OLLAMA, model, null, ollamaUrl); }
    public ClaudeAnalyzer(String apiKey) { this(Provider.CLAUDE, "claude-sonnet-4-20250514", apiKey, null); }

    public void analyzeStreaming(
            String type, ResultsData data, ResultsData comparisonData,
            Consumer<String> onChunk, Runnable onDone, Consumer<String> onError
    ) {
        new Thread(() -> {
            try {
                switch (provider) {
                    case CLAUDE_CODE -> analyzeWithClaudeCode(type, data, comparisonData, onChunk, onDone, onError);
                    case GEMINI -> analyzeWithGemini(type, data, comparisonData, onChunk, onDone, onError);
                    case OLLAMA -> analyzeWithOllama(type, data, comparisonData, onChunk, onDone, onError);
                    case CLAUDE -> analyzeWithClaude(type, data, comparisonData, onChunk, onDone, onError);
                }
            } catch (Exception e) {
                onError.accept("Error: " + e.getMessage());
            }
        }, "LLM-Analyzer").start();
    }

    // ===========================
    // CLAUDE CODE CLI — uses existing Claude session
    // ===========================

    private void analyzeWithClaudeCode(
            String type, ResultsData data, ResultsData comparisonData,
            Consumer<String> onChunk, Runnable onDone, Consumer<String> onError
    ) {
        java.io.File tempFile = null;
        try {
            String systemPrompt = getSystemPrompt(type);
            String userMessage = getUserMessage(type, data, comparisonData);
            String fullPrompt = systemPrompt + "\n\n" + userMessage;

            // Write prompt to temp file to avoid CLI argument length limits
            tempFile = java.io.File.createTempFile("claude-prompt-", ".txt");
            tempFile.deleteOnExit();
            try (var writer = new java.io.FileWriter(tempFile, java.nio.charset.StandardCharsets.UTF_8)) {
                writer.write(fullPrompt);
            }

            System.out.println("[Analyzer] Prompt written to: " + tempFile.getAbsolutePath()
                    + " (" + fullPrompt.length() + " chars)");

            // model field holds the claude binary path
            String claudePath = model;
            if (claudePath == null || claudePath.isBlank()) {
                onError.accept("Claude Code introuvable : installez-le (commande claude) ou définissez CLAUDE_CODE_PATH");
                return;
            }

            // Launched directly (no shell): works on macOS, Linux and Windows. The prompt goes through stdin.
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            java.util.List<String> cmd = new java.util.ArrayList<>();
            String lower = claudePath.toLowerCase();
            if (windows && (lower.endsWith(".cmd") || lower.endsWith(".bat"))) { cmd.add("cmd"); cmd.add("/c"); }
            cmd.add(claudePath);
            cmd.add("--print");
            cmd.add("--output-format");
            cmd.add("text");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectInput(tempFile);

            if (!windows) {
                String path = pb.environment().getOrDefault("PATH", "/usr/bin");
                if (!path.contains("/usr/local/bin")) {
                    pb.environment().put("PATH", "/usr/local/bin:/opt/homebrew/bin:" + path);
                }
            }
            // Remove env vars that signal we're inside a Claude session
            pb.environment().remove("CLAUDECODE");
            pb.environment().remove("CLAUDE_CODE");
            pb.environment().remove("MCP_SESSION_ID");
            pb.redirectErrorStream(true);

            System.out.println("[Analyzer] Launching Claude Code: " + String.join(" ", cmd));

            Process process = pb.start();

            // Read output in chunks for streaming
            java.io.InputStream is = process.getInputStream();
            byte[] buf = new byte[256];
            int n;
            while ((n = is.read(buf)) != -1) {
                String chunk = new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
                System.out.print(chunk); // Log to console
                onChunk.accept(chunk);
            }

            int exitCode = process.waitFor();
            System.out.println("\n[Analyzer] Claude Code exited: " + exitCode);

            if (exitCode != 0) {
                onError.accept("Claude Code exited with code " + exitCode);
            } else {
                onDone.run();
            }

        } catch (Exception e) {
            System.err.println("[Analyzer] Claude Code error: " + e.getMessage());
            e.printStackTrace();
            onError.accept("Claude Code error: " + e.getMessage());
        } finally {
            if (tempFile != null) tempFile.delete();
        }
    }

    // ===========================
    // GEMINI (Google) — fast, free
    // ===========================

    private void analyzeWithGemini(
            String type, ResultsData data, ResultsData comparisonData,
            Consumer<String> onChunk, Runnable onDone, Consumer<String> onError
    ) {
        try {
            String systemPrompt = getSystemPrompt(type);
            String userMessage = getUserMessage(type, data, comparisonData);

            // Gemini API: POST https://generativelanguage.googleapis.com/v1beta/models/MODEL:streamGenerateContent
            String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model
                    + ":streamGenerateContent?alt=sse&key=" + apiKey;

            JsonObject requestBody = new JsonObject();

            // System instruction
            JsonObject systemInstruction = new JsonObject();
            JsonArray systemParts = new JsonArray();
            JsonObject sysPart = new JsonObject();
            sysPart.addProperty("text", systemPrompt);
            systemParts.add(sysPart);
            systemInstruction.add("parts", systemParts);
            requestBody.add("system_instruction", systemInstruction);

            // User message
            JsonArray contents = new JsonArray();
            JsonObject userContent = new JsonObject();
            userContent.addProperty("role", "user");
            JsonArray parts = new JsonArray();
            JsonObject textPart = new JsonObject();
            textPart.addProperty("text", userMessage);
            parts.add(textPart);
            userContent.add("parts", parts);
            contents.add(userContent);
            requestBody.add("contents", contents);

            // Generation config
            JsonObject genConfig = new JsonObject();
            genConfig.addProperty("temperature", 0.3);
            genConfig.addProperty("maxOutputTokens", 4096);
            requestBody.add("generationConfig", genConfig);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(new Gson().toJson(requestBody)))
                    .timeout(Duration.ofMinutes(5))
                    .build();

            HttpResponse<java.io.InputStream> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() != 200) {
                String errorBody = new String(response.body().readAllBytes());
                onError.accept("Gemini API error (" + response.statusCode() + "): " + errorBody);
                return;
            }

            // Parse Gemini SSE stream
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(response.body()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data: ")) continue;
                    String jsonStr = line.substring(6).trim();
                    if (jsonStr.isEmpty()) continue;
                    try {
                        JsonObject event = JsonParser.parseString(jsonStr).getAsJsonObject();
                        JsonArray candidates = event.getAsJsonArray("candidates");
                        if (candidates != null && !candidates.isEmpty()) {
                            JsonObject candidate = candidates.get(0).getAsJsonObject();
                            JsonObject content = candidate.getAsJsonObject("content");
                            if (content != null) {
                                JsonArray respParts = content.getAsJsonArray("parts");
                                if (respParts != null && !respParts.isEmpty()) {
                                    String text = respParts.get(0).getAsJsonObject().get("text").getAsString();
                                    if (!text.isEmpty()) onChunk.accept(text);
                                }
                            }
                        }
                    } catch (Exception e) { /* skip malformed */ }
                }
            }

            onDone.run();

        } catch (Exception e) {
            onError.accept("Gemini error: " + e.getMessage());
        }
    }

    // ===========================
    // OLLAMA (local)
    // ===========================

    private void analyzeWithOllama(
            String type, ResultsData data, ResultsData comparisonData,
            Consumer<String> onChunk, Runnable onDone, Consumer<String> onError
    ) {
        try {
            String systemPrompt = getSystemPrompt(type);
            String userMessage = getUserMessage(type, data, comparisonData);

            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("model", model);
            requestBody.addProperty("stream", true);

            JsonArray messages = new JsonArray();
            JsonObject sysMsg = new JsonObject();
            sysMsg.addProperty("role", "system");
            sysMsg.addProperty("content", systemPrompt);
            messages.add(sysMsg);
            JsonObject userMsg = new JsonObject();
            userMsg.addProperty("role", "user");
            userMsg.addProperty("content", userMessage);
            messages.add(userMsg);
            requestBody.add("messages", messages);

            JsonObject options = new JsonObject();
            options.addProperty("temperature", 0.3);
            options.addProperty("num_ctx", 2048);
            options.addProperty("num_thread", 16);
            options.addProperty("num_predict", 1024);
            requestBody.add("options", options);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(ollamaUrl + "/api/chat"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(new Gson().toJson(requestBody)))
                    .timeout(Duration.ofMinutes(10))
                    .build();

            HttpResponse<java.io.InputStream> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() != 200) {
                onError.accept("Ollama error (" + response.statusCode() + "): " + new String(response.body().readAllBytes()));
                return;
            }

            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(response.body()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.trim().isEmpty()) continue;
                    try {
                        JsonObject event = JsonParser.parseString(line).getAsJsonObject();
                        JsonObject message = event.getAsJsonObject("message");
                        if (message != null && message.has("content")) {
                            String content = message.get("content").getAsString();
                            if (!content.isEmpty()) onChunk.accept(content);
                        }
                        if (event.has("done") && event.get("done").getAsBoolean()) break;
                    } catch (Exception e) { /* skip */ }
                }
            }
            onDone.run();

        } catch (java.net.ConnectException e) {
            onError.accept("Ollama n'est pas démarré. Lancez: ollama serve");
        } catch (Exception e) {
            onError.accept("Ollama error: " + e.getMessage());
        }
    }

    // ===========================
    // CLAUDE (Anthropic)
    // ===========================

    private void analyzeWithClaude(
            String type, ResultsData data, ResultsData comparisonData,
            Consumer<String> onChunk, Runnable onDone, Consumer<String> onError
    ) {
        try {
            String systemPrompt = getSystemPrompt(type);
            String userMessage = getUserMessage(type, data, comparisonData);

            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("model", "claude-sonnet-4-20250514");
            requestBody.addProperty("max_tokens", 4096);
            requestBody.addProperty("stream", true);
            requestBody.addProperty("system", systemPrompt);

            JsonArray messages = new JsonArray();
            JsonObject msg = new JsonObject();
            msg.addProperty("role", "user");
            msg.addProperty("content", userMessage);
            messages.add(msg);
            requestBody.add("messages", messages);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.anthropic.com/v1/messages"))
                    .header("Content-Type", "application/json")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
                    .POST(HttpRequest.BodyPublishers.ofString(new Gson().toJson(requestBody)))
                    .timeout(Duration.ofMinutes(5))
                    .build();

            HttpResponse<java.io.InputStream> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() != 200) {
                onError.accept("Claude error (" + response.statusCode() + "): " + new String(response.body().readAllBytes()));
                return;
            }

            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(response.body()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data: ")) continue;
                    String jsonStr = line.substring(6).trim();
                    if (jsonStr.equals("[DONE]")) break;
                    try {
                        JsonObject event = JsonParser.parseString(jsonStr).getAsJsonObject();
                        if ("content_block_delta".equals(event.get("type").getAsString())) {
                            JsonObject delta = event.getAsJsonObject("delta");
                            if (delta != null && delta.has("text"))
                                onChunk.accept(delta.get("text").getAsString());
                        } else if ("message_stop".equals(event.get("type").getAsString())) break;
                    } catch (Exception e) { /* skip */ }
                }
            }
            onDone.run();

        } catch (Exception e) {
            onError.accept("Claude error: " + e.getMessage());
        }
    }

    // ===========================
    // PROMPTS
    // ===========================

    private String getSystemPrompt(String type) {
        if (type.startsWith("custom:")) {
            return "Expert performance testing NeoLoad. Réponds en français, Markdown. Cite les chiffres.";
        }
        return "Expert tests de performance. Analyse en français, Markdown.";
    }

    private String getUserMessage(String type, ResultsData data, ResultsData comparisonData) {
        String results = data.toAnalysisText();
        if (type.startsWith("custom:")) {
            String question = type.substring("custom:".length());
            return "Résultats du test:\n\n" + results + "\n\nQuestion: " + question;
        }
        return "Analyse ces résultats:\n\n" + results;
    }
}

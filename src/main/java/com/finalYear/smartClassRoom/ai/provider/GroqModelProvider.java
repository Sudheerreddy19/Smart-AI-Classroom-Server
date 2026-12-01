package com.finalYear.smartClassRoom.ai.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@Slf4j
public class GroqModelProvider implements AIModelProvider {

    private static final String GROQ_CHAT_COMPLETIONS_URL = "https://api.groq.com/openai/v1/chat/completions";

    private final String apiKey;
    private final String model;
    private final int timeoutSeconds;
    private final double temperature;
    private final int maxRetries;
    private final long backoffMs;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client;

    public GroqModelProvider(
            @Value("${app.ai.groq.api-key:}") String apiKey,
            @Value("${app.ai.groq.model:openai/gpt-oss-20b}") String model,
            @Value("${app.ai.groq.timeout-seconds:30}") int timeoutSeconds,
            @Value("${app.ai.groq.temperature:0.7}") double temperature,
            @Value("${app.ai.groq.max-retries:2}") int maxRetries,
            @Value("${app.ai.groq.backoff-ms:1000}") long backoffMs
    ) {
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.model = model;
        this.timeoutSeconds = timeoutSeconds;
        this.temperature = temperature;
        this.maxRetries = maxRetries;
        this.backoffMs = backoffMs;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(10, Math.max(2, timeoutSeconds))))
                .build();

        log.info("Initialized GroqModelProvider with model: {}, configured={}, timeout: {}s",
                this.model, !this.apiKey.isBlank(), this.timeoutSeconds);
    }

    @Override
    public String generateResponse(String systemPrompt, String userPrompt) {
        return generateResponseWithHistory(systemPrompt, userPrompt, java.util.Collections.emptyList());
    }

    public String generateResponseWithHistory(
            String systemPrompt,
            String userPrompt,
            List<Map<String, String>> history
    ) {
        if (apiKey == null || apiKey.isBlank()) {
            return "AI service authentication error. API key is not configured.";
        }

        List<Map<String, String>> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            messages.add(Map.of("role", "system", "content", systemPrompt.trim()));
        }

        if (history != null && !history.isEmpty()) {
            int startIdx = Math.max(0, history.size() - 6);
            for (int i = startIdx; i < history.size(); i++) {
                Map<String, String> turn = history.get(i);
                String rawRole = turn.getOrDefault("role", "user");
                String role = ("assistant".equalsIgnoreCase(rawRole)
                        || "jarvis".equalsIgnoreCase(rawRole)
                        || "model".equalsIgnoreCase(rawRole))
                        ? "assistant"
                        : "user";
                String content = turn.getOrDefault("content", turn.getOrDefault("text", ""));
                if (content != null && !content.isBlank()) {
                    messages.add(Map.of("role", role, "content", content));
                }
            }
        }

        messages.add(Map.of("role", "user", "content", userPrompt != null ? userPrompt : ""));

        Map<String, Object> bodyMap = new HashMap<>();
        bodyMap.put("model", model);
        bodyMap.put("messages", messages);
        bodyMap.put("temperature", temperature);

        String jsonPayload;
        try {
            jsonPayload = mapper.writeValueAsString(bodyMap);
        } catch (Exception e) {
            log.error("Failed to serialize Groq request payload: {}", e.getMessage());
            return "AI service is currently unavailable. Please try again.";
        }

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(GROQ_CHAT_COMPLETIONS_URL))
                        .timeout(Duration.ofSeconds(timeoutSeconds))
                        .header("Content-Type", "application/json")
                        .header("User-Agent", "AiClass-Java-Client/1.0")
                        .header("Authorization", "Bearer " + apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                        .build();

                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                int statusCode = response.statusCode();

                if (statusCode == 200) {
                    JsonNode root = mapper.readTree(response.body());
                    JsonNode choices = root.path("choices");
                    if (choices.isArray() && !choices.isEmpty()) {
                        String answer = choices.get(0).path("message").path("content").asText("").trim();
                        if (!answer.isBlank()) {
                            return answer;
                        }
                    }
                    return "I received an empty response. Please try rephrasing your question.";
                }

                if (statusCode == 401 || statusCode == 403) {
                    log.error("Groq authentication error (HTTP {})", statusCode);
                    return "AI service authentication error. API key is not configured or invalid.";
                }

                if (statusCode == 429) {
                    log.warn("Groq rate limit exceeded (HTTP 429) on attempt {}/{}", attempt + 1, maxRetries + 1);
                    if (attempt < maxRetries) {
                        sleepWithBackoff(attempt);
                        continue;
                    }
                    return "AI service rate limit exceeded. Please wait a moment and try again.";
                }

                log.error("Groq API error (HTTP {}): {}", statusCode, response.body());
                if (statusCode >= 500 && attempt < maxRetries) {
                    sleepWithBackoff(attempt);
                    continue;
                }
                return "AI service is currently unavailable. Please try again.";
            } catch (HttpTimeoutException e) {
                log.warn("Groq request timed out on attempt {}/{}", attempt + 1, maxRetries + 1);
                if (attempt < maxRetries) {
                    sleepWithBackoff(attempt);
                    continue;
                }
                return "AI service is currently unavailable. Please try again.";
            } catch (Exception e) {
                log.error("Groq request exception on attempt {}/{}: {}", attempt + 1, maxRetries + 1, e.getMessage());
                if (attempt < maxRetries) {
                    sleepWithBackoff(attempt);
                    continue;
                }
                return "AI service is currently unavailable. Please try again.";
            }
        }

        return "AI service is currently unavailable. Please try again.";
    }

    private void sleepWithBackoff(int attempt) {
        try {
            Thread.sleep(backoffMs * (attempt + 1L));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public String getProviderName() {
        return "Groq";
    }

    @Override
    public String getModelName() {
        return model;
    }

    @Override
    public boolean isAvailable() {
        return apiKey != null && !apiKey.isBlank();
    }
}

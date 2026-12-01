package com.finalYear.smartClassRoom.ai.provider;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

@Service
@Primary
@Slf4j
public class DelegatingAIProvider implements AIModelProvider {

    private final String configuredProvider;
    private final GroqModelProvider groqProvider;
    private final GeminiModelProvider geminiProvider;
    private final OllamaModelProvider ollamaProvider;

    @Autowired
    public DelegatingAIProvider(
            @Value("${app.ai.provider:groq}") String configuredProvider,
            GroqModelProvider groqProvider,
            GeminiModelProvider geminiProvider,
            OllamaModelProvider ollamaProvider
    ) {
        this.configuredProvider = configuredProvider != null ? configuredProvider.trim() : "groq";
        this.groqProvider = groqProvider;
        this.geminiProvider = geminiProvider;
        this.ollamaProvider = ollamaProvider;
        log.info("Initialized DelegatingAIProvider. Active default provider: {}", this.configuredProvider);
    }

    public DelegatingAIProvider(
            String configuredProvider,
            GeminiModelProvider geminiProvider,
            OllamaModelProvider ollamaProvider
    ) {
        this(configuredProvider, null, geminiProvider, ollamaProvider);
    }

    @Override
    public String generateResponse(String systemPrompt, String userPrompt) {
        return generateResponseWithHistory(systemPrompt, userPrompt, java.util.Collections.emptyList());
    }

    /**
     * Delegates multi-turn generation strictly to the configured provider (Groq by default).
     * Never silently substitutes Gemini or another cloud provider when Groq is configured.
     */
    public String generateResponseWithHistory(String systemPrompt, String userPrompt, java.util.List<java.util.Map<String, String>> history) {
        if ("ollama".equalsIgnoreCase(configuredProvider)) {
            String ollamaResponse = ollamaProvider.generateResponse(systemPrompt, userPrompt);
            if (ollamaResponse != null && !ollamaResponse.isBlank()) {
                return ollamaResponse;
            }
            return "AI service is currently unavailable. Please try again.";
        }

        if ("gemini".equalsIgnoreCase(configuredProvider)) {
            return geminiProvider.generateResponseWithHistory(systemPrompt, userPrompt, history);
        }

        // Default & mandated provider: Groq Cloud API (never substitute Gemini)
        if (groqProvider == null) {
            return "AI service is currently unavailable. Groq provider is not initialized.";
        }
        return groqProvider.generateResponseWithHistory(systemPrompt, userPrompt, history);
    }

    @Override
    public String getProviderName() {
        if ("ollama".equalsIgnoreCase(configuredProvider)) return "Ollama";
        if ("gemini".equalsIgnoreCase(configuredProvider)) return "Google Gemini";
        return groqProvider != null ? groqProvider.getProviderName() : "Groq";
    }

    @Override
    public String getModelName() {
        if ("ollama".equalsIgnoreCase(configuredProvider)) return ollamaProvider.getModelName();
        if ("gemini".equalsIgnoreCase(configuredProvider)) return geminiProvider.getModelName();
        return groqProvider != null ? groqProvider.getModelName() : "openai/gpt-oss-20b";
    }

    @Override
    public boolean isAvailable() {
        if ("ollama".equalsIgnoreCase(configuredProvider)) return ollamaProvider.isAvailable();
        if ("gemini".equalsIgnoreCase(configuredProvider)) return geminiProvider.isAvailable();
        return groqProvider != null && groqProvider.isAvailable();
    }
}

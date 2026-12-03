package com.finalYear.smartClassRoom.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalYear.smartClassRoom.ai.model.AgentResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * YouTube Data API v3 educational video search with caching, deduplication,
 * and graceful fallback when YOUTUBE_API_KEY is missing or quota is exhausted.
 */
@Service
@Slf4j
public class YouTubeSearchService {

    private static final String SEARCH_URL = "https://www.googleapis.com/youtube/v3/search";
    private static final long CACHE_TTL_MS = 15 * 60 * 1000L;
    private static final int MAX_CACHE_SIZE = 100;

    private final String apiKey;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, CachedSearch> cache = new ConcurrentHashMap<>();

    public YouTubeSearchService(@Value("${YOUTUBE_API_KEY:}") String apiKey) {
        this.apiKey = apiKey != null ? apiKey.trim() : "";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public boolean isConfigured() {
        return !apiKey.isBlank();
    }

    public List<AgentResponse.VideoRecommendation> searchEducationalVideos(String topic, int maxResults) {
        if (!isConfigured() || topic == null || topic.isBlank()) {
            return List.of();
        }

        String normalizedTopic = topic.trim().toLowerCase(Locale.ROOT);
        int limit = Math.max(1, Math.min(5, maxResults));

        CachedSearch cached = cache.get(normalizedTopic);
        if (cached != null && (System.currentTimeMillis() - cached.timestampMs) < CACHE_TTL_MS) {
            return cached.results.subList(0, Math.min(limit, cached.results.size()));
        }

        try {
            String query = URLEncoder.encode(topic.trim() + " tutorial explanation", StandardCharsets.UTF_8);
            String url = SEARCH_URL
                    + "?part=snippet&type=video&videoEmbeddable=true&safeSearch=strict"
                    + "&maxResults=" + limit
                    + "&q=" + query
                    + "&key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("YouTube API returned status {}", response.statusCode());
                return List.of();
            }

            JsonNode root = mapper.readTree(response.body());
            JsonNode items = root.path("items");
            if (!items.isArray()) {
                return List.of();
            }

            Set<String> seenIds = new HashSet<>();
            List<AgentResponse.VideoRecommendation> results = new ArrayList<>();
            for (JsonNode item : items) {
                String videoId = item.path("id").path("videoId").asText("");
                if (videoId.isBlank() || !seenIds.add(videoId)) continue;

                JsonNode snippet = item.path("snippet");
                String title = snippet.path("title").asText("Educational Video");
                String channel = snippet.path("channelTitle").asText("");
                String thumbnail = snippet.path("thumbnails").path("medium").path("url").asText(
                        snippet.path("thumbnails").path("default").path("url").asText("")
                );
                String videoUrl = "https://www.youtube.com/watch?v=" + videoId;
                results.add(new AgentResponse.VideoRecommendation(
                        title + (channel.isBlank() ? "" : " — " + channel),
                        videoUrl,
                        thumbnail,
                        ""
                ));
            }

            if (cache.size() >= MAX_CACHE_SIZE) {
                cache.clear();
            }
            cache.put(normalizedTopic, new CachedSearch(results, System.currentTimeMillis()));
            return results;
        } catch (Exception e) {
            log.warn("YouTube search failed for '{}': {}", normalizedTopic, e.getMessage());
            return List.of();
        }
    }

    private record CachedSearch(List<AgentResponse.VideoRecommendation> results, long timestampMs) {}
}

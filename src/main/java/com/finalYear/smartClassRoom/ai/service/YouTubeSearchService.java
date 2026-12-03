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
                    + "&maxResults=10"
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
            List<String> candidateIds = new ArrayList<>();
            Map<String, JsonNode> snippetsById = new LinkedHashMap<>();
            Map<String, Integer> relevanceRank = new HashMap<>();
            int rankIdx = 0;
            for (JsonNode item : items) {
                String videoId = item.path("id").path("videoId").asText("");
                if (videoId.isBlank() || !seenIds.add(videoId)) continue;
                candidateIds.add(videoId);
                snippetsById.put(videoId, item.path("snippet"));
                relevanceRank.put(videoId, rankIdx++);
            }

            Map<String, VideoMeta> validatedMeta = fetchValidatedVideoMeta(candidateIds);
            Set<String> channelIds = new HashSet<>();
            for (VideoMeta m : validatedMeta.values()) {
                if (m.channelId != null && !m.channelId.isBlank()) {
                    channelIds.add(m.channelId);
                }
            }
            Map<String, Long> channelSubs = fetchChannelSubscribers(channelIds);

            List<ScoredVideo> scored = new ArrayList<>();
            int totalCandidates = Math.max(1, candidateIds.size());
            for (String videoId : candidateIds) {
                VideoMeta meta = validatedMeta.get(videoId);
                if (meta != null && (!meta.isPublic || !meta.embeddable)) {
                    continue;
                }
                JsonNode snippet = snippetsById.get(videoId);
                String title = snippet.path("title").asText("Educational Video");
                String channel = snippet.path("channelTitle").asText("");
                String thumbnail = snippet.path("thumbnails").path("medium").path("url").asText(
                        snippet.path("thumbnails").path("default").path("url").asText("")
                );
                Long subs = meta != null && meta.channelId != null ? channelSubs.get(meta.channelId) : null;
                Long views = meta != null ? meta.viewCount : null;
                Long likes = meta != null ? meta.likeCount : null;

                double relScore = 1.0 - ((double) relevanceRank.getOrDefault(videoId, totalCandidates - 1) / totalCandidates);
                double viewScore = views != null && views > 0 ? Math.min(1.0, Math.log10(views + 1) / 8.0) : 0.3;
                double subScore = subs != null && subs > 0 ? Math.min(1.0, Math.log10(subs + 1) / 7.5) : 0.3;
                double likeScore = likes != null && likes > 0 ? Math.min(1.0, Math.log10(likes + 1) / 6.0) : 0.3;
                double totalScore = 0.40 * relScore + 0.25 * viewScore + 0.20 * subScore + 0.15 * likeScore;

                String videoUrl = "https://www.youtube.com/watch?v=" + videoId;
                AgentResponse.VideoRecommendation rec = new AgentResponse.VideoRecommendation(
                        title,
                        videoUrl,
                        thumbnail,
                        meta != null ? meta.duration : "",
                        videoId,
                        channel,
                        subs,
                        views,
                        likes,
                        meta == null || meta.embeddable
                );
                scored.add(new ScoredVideo(rec, channel, totalScore));
            }

            scored.sort((a, b) -> Double.compare(b.score, a.score));
            List<AgentResponse.VideoRecommendation> results = new ArrayList<>();
            Map<String, Integer> perChannelCount = new HashMap<>();
            for (ScoredVideo sv : scored) {
                int count = perChannelCount.getOrDefault(sv.channel, 0);
                if (count >= 2 && scored.size() > limit) continue;
                perChannelCount.put(sv.channel, count + 1);
                results.add(sv.rec);
                if (results.size() >= limit) break;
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

    private Map<String, VideoMeta> fetchValidatedVideoMeta(List<String> videoIds) {
        Map<String, VideoMeta> metaMap = new HashMap<>();
        if (videoIds == null || videoIds.isEmpty()) return metaMap;
        try {
            String idsParam = URLEncoder.encode(String.join(",", videoIds), StandardCharsets.UTF_8);
            String url = "https://www.googleapis.com/youtube/v3/videos"
                    + "?part=status,contentDetails,statistics,snippet"
                    + "&id=" + idsParam
                    + "&key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(6))
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return metaMap;

            JsonNode items = mapper.readTree(response.body()).path("items");
            if (!items.isArray()) return metaMap;

            for (JsonNode item : items) {
                String id = item.path("id").asText("");
                if (id.isBlank()) continue;
                String privacy = item.path("status").path("privacyStatus").asText("public");
                boolean embeddable = item.path("status").path("embeddable").asBoolean(true);
                String isoDuration = item.path("contentDetails").path("duration").asText("");
                String channelId = item.path("snippet").path("channelId").asText("");
                JsonNode stats = item.path("statistics");
                Long views = stats.hasNonNull("viewCount") ? stats.path("viewCount").asLong() : null;
                Long likes = stats.hasNonNull("likeCount") ? stats.path("likeCount").asLong() : null;
                metaMap.put(id, new VideoMeta("public".equalsIgnoreCase(privacy), embeddable, formatIsoDuration(isoDuration), channelId, views, likes));
            }
        } catch (Exception e) {
            log.debug("YouTube videos.list validation skipped: {}", e.getMessage());
        }
        return metaMap;
    }

    private String formatIsoDuration(String iso) {
        if (iso == null || iso.isBlank() || !iso.startsWith("PT")) return "";
        String s = iso.substring(2);
        int h = 0, m = 0, sec = 0;
        StringBuilder num = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (Character.isDigit(c)) {
                num.append(c);
            } else if (!num.isEmpty()) {
                int val = Integer.parseInt(num.toString());
                num.setLength(0);
                if (c == 'H') h = val;
                else if (c == 'M') m = val;
                else if (c == 'S') sec = val;
            }
        }
        if (h > 0) return String.format("%d:%02d:%02d", h, m, sec);
        return String.format("%d:%02d", m, sec);
    }

    private Map<String, Long> fetchChannelSubscribers(Set<String> channelIds) {
        Map<String, Long> subMap = new HashMap<>();
        if (channelIds == null || channelIds.isEmpty()) return subMap;
        try {
            String idsParam = URLEncoder.encode(String.join(",", channelIds), StandardCharsets.UTF_8);
            String url = "https://www.googleapis.com/youtube/v3/channels"
                    + "?part=statistics"
                    + "&id=" + idsParam
                    + "&key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(6))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return subMap;
            JsonNode items = mapper.readTree(response.body()).path("items");
            if (!items.isArray()) return subMap;
            for (JsonNode item : items) {
                String id = item.path("id").asText("");
                JsonNode stats = item.path("statistics");
                if (!id.isBlank() && !stats.path("hiddenSubscriberCount").asBoolean(false) && stats.hasNonNull("subscriberCount")) {
                    subMap.put(id, stats.path("subscriberCount").asLong());
                }
            }
        } catch (Exception e) {
            log.debug("YouTube channels.list skipped: {}", e.getMessage());
        }
        return subMap;
    }

    private record VideoMeta(boolean isPublic, boolean embeddable, String duration, String channelId, Long viewCount, Long likeCount) {}
    private record ScoredVideo(AgentResponse.VideoRecommendation rec, String channel, double score) {}
    private record CachedSearch(List<AgentResponse.VideoRecommendation> results, long timestampMs) {}
}

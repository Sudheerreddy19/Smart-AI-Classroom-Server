package com.finalYear.smartClassRoom.websocket;

import com.finalYear.smartClassRoom.ai.decision.ClassroomAutomationEngine.CameraPresenceProvider;
import com.finalYear.smartClassRoom.ai.decision.ClassroomAutomationEngine.CameraPresenceResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.*;

/**
 * Production CameraPresenceProvider using the authenticated outbound WebSocket agent
 * (wss://.../ws/agent) as primary camera communication channel, with optional disabled-by-default
 * non-localhost HTTP fallback.
 */
@Component
@Primary
@RequiredArgsConstructor
@Slf4j
public class WebSocketCameraPresenceProvider implements CameraPresenceProvider {

    private final FaceAgentSessionManager sessionManager;

    @Value("${app.automation.camera-response-timeout-seconds:5}")
    private long responseTimeoutSeconds = 5L;

    @Value("${face.service.url:}")
    private String faceServiceUrl = "";

    @Value("${face.service.http-fallback-enabled:false}")
    private boolean httpFallbackEnabled = false;

    @Override
    public CameraPresenceResult checkPresence(Long classroomId) {
        boolean agentConnected = sessionManager.isAgentConnected();
        log.info("[CAMERA] Verification triggered: classroomId={} | transport=WEBSOCKET | agentConnected={}",
                classroomId, agentConnected);

        if (agentConnected) {
            Map<String, Object> raw = sessionManager.dispatchPresenceCheck(classroomId, responseTimeoutSeconds);
            CameraPresenceResult parsed = parsePresencePayload(classroomId, raw, true);
            log.info("[CAMERA] Connection result: connected={} | status={} | humanPresent={} | count={} | conf={} | timestamp={} | reqId={}",
                    parsed.cameraConnected(), parsed.presenceStatus(), parsed.humanPresent(),
                    parsed.personCount(), parsed.confidence(), parsed.timestamp(), parsed.requestId());
            return parsed;
        }

        if (isUsableRemoteHttpFallback()) {
            try {
                SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
                rf.setConnectTimeout(2500);
                rf.setReadTimeout((int) (responseTimeoutSeconds * 1000L));
                RestTemplate rt = new RestTemplate(rf);
                String endpoint = faceServiceUrl.replaceAll("/+$", "") + "/occupancy/presence";
                log.info("[CAMERA] Request URL (HTTP fallback): {}", endpoint);
                @SuppressWarnings("unchecked")
                Map<String, Object> raw = rt.getForObject(endpoint, Map.class);
                return parsePresencePayload(classroomId, raw, false);
            } catch (Exception ex) {
                log.warn("[CAMERA] HTTP fallback failed: {}", ex.getMessage());
                return CameraPresenceResult.unavailable(false, "Agent disconnected and HTTP fallback failed: " + ex.getMessage());
            }
        }

        log.warn("[CAMERA] Connection result: Python laptop agent disconnected (classroomId={})", classroomId);
        return CameraPresenceResult.unavailable(false, "Python camera agent disconnected");
    }

    CameraPresenceResult parsePresencePayload(Long expectedClassroomId, Map<String, Object> raw, boolean agentConnected) {
        if (raw == null || raw.isEmpty()) {
            return CameraPresenceResult.unavailable(agentConnected, "Empty camera response");
        }

        String requestId = raw.get("requestId") != null ? String.valueOf(raw.get("requestId")) : null;
        String error = raw.get("error") != null ? String.valueOf(raw.get("error")) : null;
        boolean camConnected = Boolean.TRUE.equals(raw.get("cameraConnected"));

        Object cidObj = raw.get("classroomId");
        if (expectedClassroomId != null && cidObj instanceof Number n && !expectedClassroomId.equals(n.longValue())) {
            log.warn("[CAMERA] Classroom ID mismatch in PRESENCE_RESULT: expected={} got={}",
                    expectedClassroomId, n.longValue());
            return CameraPresenceResult.unavailable(agentConnected, "Mismatched classroomId in camera response");
        }

        String status = raw.get("presenceStatus") != null
                ? String.valueOf(raw.get("presenceStatus")).trim().toUpperCase()
                : (raw.get("status") != null ? String.valueOf(raw.get("status")).trim().toUpperCase() : "CAMERA_UNAVAILABLE");

        if (!camConnected || "CAMERA_UNAVAILABLE".equals(status)) {
            return new CameraPresenceResult(
                    false, false, false, false, 0.0, null,
                    "CAMERA_UNAVAILABLE", requestId, 0, agentConnected,
                    error != null ? error : "Camera unavailable"
            );
        }

        Instant ts = parseTimestamp(raw.get("timestamp"));
        if (ts == null) {
            log.warn("[CAMERA] Missing or invalid timestamp in camera response (requestId={})", requestId);
            return new CameraPresenceResult(
                    false, false, false, false, 0.0, null,
                    "CAMERA_UNAVAILABLE", requestId, 0, agentConnected,
                    "Missing or invalid timestamp"
            );
        }

        double confidence = raw.get("confidence") instanceof Number n ? n.doubleValue() : 0.0;
        int personCount = raw.get("personCount") instanceof Number n ? n.intValue() : 0;
        boolean known = Boolean.TRUE.equals(raw.get("knownPersonDetected"));

        boolean isHuman = "HUMAN_PRESENT".equals(status)
                || "OCCUPIED_CAMERA_PRESENCE".equals(status)
                || Boolean.TRUE.equals(raw.get("humanPresent"));
        boolean isExplicitEmpty = ("EMPTY".equals(status) || "EMPTY_FRAME".equals(status)) && !isHuman;
        boolean isUncertain = !isHuman && !isExplicitEmpty;

        String normalizedStatus = isHuman ? "HUMAN_PRESENT" : (isUncertain ? "UNKNOWN" : "EMPTY");
        boolean unknownPersonDetected = isHuman && !known;
        int frameWidth = raw.get("frameWidth") instanceof Number n ? Math.max(0, n.intValue()) : 0;
        int frameHeight = raw.get("frameHeight") instanceof Number n ? Math.max(0, n.intValue()) : 0;
        List<Map<String, Object>> boxes = parseBoxes(raw.get("boxes"));

        return new CameraPresenceResult(
                true,
                isHuman,
                known,
                unknownPersonDetected,
                confidence,
                ts,
                normalizedStatus,
                requestId,
                personCount,
                agentConnected,
                error,
                boxes,
                frameWidth,
                frameHeight
        );
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseBoxes(Object boxesObj) {
        if (!(boxesObj instanceof List<?> rawList)) {
            return List.of();
        }
        List<Map<String, Object>> valid = new ArrayList<>();
        for (Object item : rawList) {
            if (item instanceof Map<?, ?> m) {
                Object x = m.get("x");
                Object y = m.get("y");
                Object w = m.get("w");
                Object h = m.get("h");
                if (x instanceof Number && y instanceof Number && w instanceof Number && h instanceof Number) {
                    Map<String, Object> box = new LinkedHashMap<>();
                    box.put("x", ((Number) x).intValue());
                    box.put("y", ((Number) y).intValue());
                    box.put("w", ((Number) w).intValue());
                    box.put("h", ((Number) h).intValue());
                    box.put("label", m.get("label") != null ? String.valueOf(m.get("label")) : "PERSON");
                    if (m.get("confidence") instanceof Number c) {
                        box.put("confidence", c.doubleValue());
                    }
                    valid.add(box);
                }
            }
        }
        return valid;
    }

    private Instant parseTimestamp(Object tsObj) {
        if (tsObj == null) return null;
        String raw = String.valueOf(tsObj).trim();
        if (raw.isEmpty() || "null".equalsIgnoreCase(raw)) return null;
        try {
            return Instant.parse(raw);
        } catch (Exception e) {
            try {
                return java.time.OffsetDateTime.parse(raw).toInstant();
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private boolean isUsableRemoteHttpFallback() {
        if (!httpFallbackEnabled || faceServiceUrl == null || faceServiceUrl.isBlank()) {
            return false;
        }
        String lower = faceServiceUrl.trim().toLowerCase();
        return !lower.contains("://localhost") && !lower.contains("://127.0.0.1") && !lower.contains("://0.0.0.0");
    }
}

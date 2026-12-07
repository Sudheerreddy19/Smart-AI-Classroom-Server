package com.finalYear.smartClassRoom.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.*;

@Component
@Slf4j
@RequiredArgsConstructor
public class FaceAgentSessionManager {

    private final ObjectMapper objectMapper;

    // Active session for the connected Python AI agent
    private volatile WebSocketSession agentSession;
    private volatile String agentId;
    @Getter
    private volatile Long authenticatedClassroomId;
    private volatile Instant lastHeartbeat;

    @Getter
    private volatile String cameraStatus = "UNKNOWN";

    @Getter
    private volatile boolean cameraConnected = false;

    @Getter
    private volatile String cameraMessage = "";

    // Pending capture jobs: jobId -> CompletableFuture<Map<String, Object>>
    private final ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> pendingJobs = new ConcurrentHashMap<>();

    // Per-session unknown-face count & deduplication (in-memory; resets on server restart)
    private static final long UNKNOWN_COOLDOWN_SECONDS = 30L;
    private static final long UNKNOWN_STALE_SECONDS = 60L;
    private final ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger> sessionUnknownCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Instant> sessionLastUnknownEventAt = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, java.util.Set<String>> sessionSeenUnknownTimestamps = new ConcurrentHashMap<>();

    // Pending camera presence RPC checks: requestId -> CompletableFuture<Map<String, Object>>
    private final ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> pendingPresenceChecks = new ConcurrentHashMap<>();

    public synchronized void registerSession(WebSocketSession session, String agentId) {
        registerSession(session, agentId, null);
    }

    public synchronized void registerSession(WebSocketSession session, String agentId, Long classroomId) {
        if (this.agentSession != null && this.agentSession.isOpen() && !this.agentSession.getId().equals(session.getId())) {
            log.warn("[AGENT-WS] Replacing existing active agent session {} with new session {}",
                    this.agentSession.getId(), session.getId());
            try {
                this.agentSession.close();
            } catch (IOException e) {
                log.warn("[AGENT-WS] Error closing old session: {}", e.getMessage());
            }
        }
        this.agentSession = session;
        this.agentId = agentId;
        this.authenticatedClassroomId = classroomId;
        this.lastHeartbeat = Instant.now();
        // Reset stale camera connection state until camera explicitly reports healthy
        this.cameraConnected = false;
        this.cameraStatus = "UNKNOWN";
        log.info("[AGENT-WS] Python AI Agent registered successfully: agentId={}, classroomId={}, sessionId={}",
                agentId, classroomId, session.getId());
    }

    public boolean isCurrentActiveSession(WebSocketSession session) {
        return session != null && this.agentSession != null
                && session.getId().equals(this.agentSession.getId())
                && session.isOpen();
    }

    public synchronized void removeSession(WebSocketSession session) {
        if (this.agentSession != null && this.agentSession.getId().equals(session.getId())) {
            log.warn("[AGENT-WS] Python AI Agent disconnected: agentId={}, sessionId={}", agentId, session.getId());
            this.agentSession = null;
            this.agentId = null;
            this.cameraConnected = false;
            this.cameraStatus = "DISCONNECTED";
            this.cameraMessage = "Python agent disconnected";

            // Fail all pending jobs with agent disconnection error
            if (!pendingJobs.isEmpty()) {
                log.warn("[AGENT-WS] Cancelling {} pending jobs due to agent disconnection", pendingJobs.size());
                pendingJobs.forEach((jobId, future) ->
                        future.completeExceptionally(new IllegalStateException("Python agent disconnected during capture job"))
                );
                pendingJobs.clear();
            }

            if (!pendingPresenceChecks.isEmpty()) {
                log.warn("[AGENT-WS] Cancelling {} pending presence checks due to agent disconnection",
                        pendingPresenceChecks.size());
                pendingPresenceChecks.forEach((reqId, future) ->
                        future.complete(Map.of(
                                "requestId", reqId,
                                "agentConnected", false,
                                "cameraConnected", false,
                                "presenceStatus", "CAMERA_UNAVAILABLE",
                                "error", "Python agent disconnected before replying"
                        ))
                );
                pendingPresenceChecks.clear();
            }
        }
    }

    public boolean isAgentConnected() {
        return agentSession != null && agentSession.isOpen();
    }

    public String getConnectedAgentId() {
        return agentId;
    }

    public Instant getLastHeartbeat() {
        return lastHeartbeat;
    }

    public void updateHeartbeat() {
        this.lastHeartbeat = Instant.now();
    }

    public void updateCameraStatus(String status, String message) {
        this.cameraStatus = status != null ? status : "UNKNOWN";
        this.cameraMessage = message != null ? message : "";
        if ("OPEN".equalsIgnoreCase(this.cameraStatus) || "CONNECTED".equalsIgnoreCase(this.cameraStatus)) {
            this.cameraConnected = true;
        } else if ("ERROR".equalsIgnoreCase(this.cameraStatus)
                || "DISCONNECTED".equalsIgnoreCase(this.cameraStatus)
                || "CLOSED".equalsIgnoreCase(this.cameraStatus)
                || "CAMERA_UNAVAILABLE".equalsIgnoreCase(this.cameraStatus)) {
            this.cameraConnected = false;
        }
        log.debug("[AGENT-WS] Camera status updated: {} (connected={}) — {}",
                this.cameraStatus, this.cameraConnected, this.cameraMessage);
    }

    /**
     * Records an UNKNOWN_FACE_EVENT for an active attendance session with:
     * 1) Stale event rejection (> 60s old)
     * 2) Exact timestamp deduplication (prevents double-counting on WebSocket reconnect)
     * 3) 30-second per-session cooldown window (prevents per-frame inflation)
     *
     * @return true if the event was counted, false if rejected/deduplicated
     */
    public boolean recordUnknownFaceEvent(Long sessionId, String eventTimestamp) {
        if (sessionId == null) {
            return false;
        }
        Instant now = Instant.now();
        if (eventTimestamp != null && !eventTimestamp.isBlank()) {
            try {
                Instant parsed = eventTimestamp.endsWith("Z") || eventTimestamp.contains("+")
                        ? Instant.parse(eventTimestamp)
                        : java.time.LocalDateTime.parse(eventTimestamp)
                            .atZone(java.time.ZoneId.systemDefault()).toInstant();
                if (Math.abs(java.time.Duration.between(parsed, now).getSeconds()) > UNKNOWN_STALE_SECONDS) {
                    log.debug("[AGENT-WS] Ignoring stale UNKNOWN_FACE_EVENT for session={} ts={}", sessionId, eventTimestamp);
                    return false;
                }
            } catch (Exception ignored) {
                // If timestamp format is unparseable, fall back to cooldown check
            }
            java.util.Set<String> seen = sessionSeenUnknownTimestamps.computeIfAbsent(
                    sessionId, k -> java.util.Collections.newSetFromMap(new ConcurrentHashMap<>()));
            if (!seen.add(eventTimestamp)) {
                log.debug("[AGENT-WS] Ignoring duplicate UNKNOWN_FACE_EVENT for session={} ts={}", sessionId, eventTimestamp);
                return false;
            }
        }

        Instant lastAt = sessionLastUnknownEventAt.get(sessionId);
        if (lastAt != null && java.time.Duration.between(lastAt, now).getSeconds() < UNKNOWN_COOLDOWN_SECONDS) {
            log.debug("[AGENT-WS] Cooldown active for UNKNOWN_FACE_EVENT session={}", sessionId);
            return false;
        }

        sessionLastUnknownEventAt.put(sessionId, now);
        sessionUnknownCounts.computeIfAbsent(sessionId, k -> new java.util.concurrent.atomic.AtomicInteger(0))
                .incrementAndGet();
        return true;
    }

    public int getUnknownCount(Long sessionId) {
        if (sessionId == null) return 0;
        java.util.concurrent.atomic.AtomicInteger count = sessionUnknownCounts.get(sessionId);
        return count != null ? count.get() : 0;
    }

    public void clearUnknownCount(Long sessionId) {
        if (sessionId == null) return;
        sessionUnknownCounts.remove(sessionId);
        sessionLastUnknownEventAt.remove(sessionId);
        sessionSeenUnknownTimestamps.remove(sessionId);
    }

    /**
     * Dispatches a correlated PRESENCE_CHECK RPC to the connected Python camera agent
     * over the authenticated WebSocket without holding locks while awaiting the response.
     */
    public Map<String, Object> dispatchPresenceCheck(Long classroomId, long timeoutSeconds) {
        WebSocketSession session = this.agentSession;
        if (session == null || !session.isOpen()) {
            return Map.of(
                    "agentConnected", false,
                    "cameraConnected", false,
                    "presenceStatus", "CAMERA_UNAVAILABLE",
                    "error", "Python camera agent is not connected"
            );
        }

        String requestId = "pres-" + java.util.UUID.randomUUID();
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        pendingPresenceChecks.put(requestId, future);

        try {
            Map<String, Object> payload = Map.of(
                    "type", "PRESENCE_CHECK",
                    "requestId", requestId,
                    "classroomId", classroomId != null ? classroomId : 1L,
                    "requestTimestamp", Instant.now().toString()
            );
            String json = objectMapper.writeValueAsString(payload);
            synchronized (session) {
                if (!session.isOpen()) {
                    pendingPresenceChecks.remove(requestId);
                    return Map.of(
                            "requestId", requestId,
                            "agentConnected", false,
                            "cameraConnected", false,
                            "presenceStatus", "CAMERA_UNAVAILABLE",
                            "error", "WebSocket session closed before PRESENCE_CHECK dispatch"
                    );
                }
                session.sendMessage(new TextMessage(json));
            }
            long boundedTimeout = timeoutSeconds > 0 ? timeoutSeconds : 5L;
            return future.get(boundedTimeout, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            log.warn("[CAMERA] PRESENCE_CHECK timed out after {}s for requestId={}", timeoutSeconds, requestId);
            return Map.of(
                    "requestId", requestId,
                    "agentConnected", true,
                    "cameraConnected", false,
                    "presenceStatus", "CAMERA_UNAVAILABLE",
                    "error", "PRESENCE_CHECK timed out after " + timeoutSeconds + "s"
            );
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return Map.of(
                    "requestId", requestId,
                    "agentConnected", isAgentConnected(),
                    "cameraConnected", false,
                    "presenceStatus", "CAMERA_UNAVAILABLE",
                    "error", "Interrupted while waiting for PRESENCE_RESULT"
            );
        } catch (Exception e) {
            log.error("[CAMERA] PRESENCE_CHECK dispatch failed for requestId={}: {}", requestId, e.getMessage());
            return Map.of(
                    "requestId", requestId,
                    "agentConnected", isAgentConnected(),
                    "cameraConnected", false,
                    "presenceStatus", "CAMERA_UNAVAILABLE",
                    "error", "Dispatch failure: " + e.getMessage()
            );
        } finally {
            pendingPresenceChecks.remove(requestId);
        }
    }

    public void completePresenceCheck(Map<String, Object> result) {
        if (result == null) {
            return;
        }
        Object reqIdObj = result.get("requestId");
        String requestId = reqIdObj != null ? String.valueOf(reqIdObj).trim() : "";
        if (requestId.isBlank()) {
            log.warn("[CAMERA] Ignored PRESENCE_RESULT missing requestId");
            return;
        }

        CompletableFuture<Map<String, Object>> future = pendingPresenceChecks.remove(requestId);
        if (future == null) {
            log.debug("[CAMERA] Ignored duplicate or late PRESENCE_RESULT for requestId={}", requestId);
            return;
        }

        boolean camConn = Boolean.TRUE.equals(result.get("cameraConnected"));
        this.cameraConnected = camConn;
        String status = result.get("presenceStatus") != null
                ? String.valueOf(result.get("presenceStatus"))
                : (camConn ? "CONNECTED" : "CAMERA_UNAVAILABLE");
        this.cameraStatus = camConn ? "CONNECTED" : "CAMERA_UNAVAILABLE";
        this.cameraMessage = status;

        java.util.Map<String, Object> copy = new java.util.HashMap<>(result);
        copy.put("agentConnected", isAgentConnected());
        future.complete(copy);
    }

    public CompletableFuture<Map<String, Object>> dispatchJob(Map<String, Object> jobPayload, long timeoutSeconds) {
        WebSocketSession session = this.agentSession;
        if (session == null || !session.isOpen()) {
            throw new IllegalStateException("Face recognition service is not connected. " +
                    "Please ensure the Python Class AI service is running on your classroom laptop.");
        }

        String jobId = (String) jobPayload.get("jobId");
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("jobId is required in jobPayload");
        }

        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        pendingJobs.put(jobId, future);

        try {
            String json = objectMapper.writeValueAsString(jobPayload);
            synchronized (session) {
                if (!session.isOpen()) {
                    throw new IllegalStateException("WebSocket session closed before job dispatch");
                }
                session.sendMessage(new TextMessage(json));
            }
            log.info("[AGENT-WS] Dispatched CAPTURE_JOB to agent: jobId={}, studentDbId={}",
                    jobId, jobPayload.get("studentDbId"));
        } catch (Exception e) {
            pendingJobs.remove(jobId);
            log.error("[AGENT-WS] Failed to send job to agent: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to dispatch capture job to Python agent: " + e.getMessage(), e);
        }

        // Auto-remove job after timeout to prevent memory leak
        CompletableFuture.delayedExecutor(timeoutSeconds + 5, TimeUnit.SECONDS).execute(() -> {
            CompletableFuture<Map<String, Object>> timedOut = pendingJobs.remove(jobId);
            if (timedOut != null && !timedOut.isDone()) {
                timedOut.completeExceptionally(new TimeoutException("Capture job " + jobId + " timed out after " + timeoutSeconds + " seconds."));
            }
        });

        return future;
    }

    public void completeJob(String jobId, Map<String, Object> result) {
        CompletableFuture<Map<String, Object>> future = pendingJobs.remove(jobId);
        if (future != null) {
            log.info("[AGENT-WS] Completing capture job: jobId={}, success={}", jobId, result.get("success"));
            future.complete(result);
        } else {
            log.warn("[AGENT-WS] Received result for unknown or already completed job: jobId={}", jobId);
        }
    }

    /**
     * Fire-and-forget command to the Python agent over WebSocket.
     * Used for ATTENDANCE_START, ATTENDANCE_PAUSE, ATTENDANCE_RESUME, ATTENDANCE_STOP.
     */
    public void sendCommand(Map<String, Object> payload) {
        WebSocketSession session = this.agentSession;
        if (session == null || !session.isOpen()) {
            throw new IllegalStateException(
                    "Face recognition service is not connected. " +
                    "Please ensure the Python Class AI service is running on your classroom laptop.");
        }
        try {
            String json = objectMapper.writeValueAsString(payload);
            synchronized (session) {
                if (!session.isOpen()) {
                    throw new IllegalStateException("WebSocket session closed before command dispatch");
                }
                session.sendMessage(new TextMessage(json));
            }
            log.info("[AGENT-WS] Sent command type={} to agent", payload.get("type"));
        } catch (Exception e) {
            log.error("[AGENT-WS] Failed to send command to agent: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to send command to Python agent: " + e.getMessage(), e);
        }
    }
}

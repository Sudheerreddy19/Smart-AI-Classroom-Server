package com.finalYear.smartClassRoom.ai.tools;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;

/**
 * Coordinates physical ESP32 command delivery, heartbeat freshness checks,
 * and genuine hardware acknowledgment without relying on simulated success.
 */
@Component
@Slf4j
public class CommandDeliveryCoordinator {

    public record AckResult(
            String commandId,
            boolean verified,
            boolean gpioVerified,
            boolean gasEmergency,
            String fanStatus,
            String lightStatus,
            String reason,
            Instant timestamp
    ) {}

    private final Map<Long, Instant> lastEsp32Seen = new ConcurrentHashMap<>();
    private final Map<Long, Map<String, Object>> latestCommands = new ConcurrentHashMap<>();
    private final Map<Long, Map<String, Object>> queuedCommands = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<AckResult>> pendingAcks = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.finalYear.smartClassRoom.service.TimetableAttendanceSchedulingService schedulingService;

    public void recordEsp32Heartbeat(Long classroomId) {
        if (classroomId != null) {
            lastEsp32Seen.put(classroomId, Instant.now());
        }
    }

    public boolean isEsp32Online(Long classroomId, long maxAgeSeconds) {
        if (classroomId == null) return false;
        Instant seen = lastEsp32Seen.get(classroomId);
        if (seen == null) return false;
        return Duration.between(seen, Instant.now()).getSeconds() <= maxAgeSeconds;
    }

    public Instant getLastEsp32Seen(Long classroomId) {
        return classroomId != null ? lastEsp32Seen.get(classroomId) : null;
    }

    public void queueCommand(Long classroomId, Map<String, Object> commandPayload) {
        if (classroomId == null || commandPayload == null) return;
        Map<String, Object> copy = new LinkedHashMap<>(commandPayload);
        String commandId = String.valueOf(copy.get("commandId"));
        pendingAcks.put(commandId, new CompletableFuture<>());
        latestCommands.put(classroomId, copy);
        queuedCommands.put(classroomId, copy);
        if (schedulingService != null) {
            try {
                String source = String.valueOf(copy.getOrDefault("source", "COMMAND"));
                String device = String.valueOf(copy.getOrDefault("device", ""));
                String action = String.valueOf(copy.getOrDefault("action", ""));
                schedulingService.skipActiveClassAttendanceForCommand(
                        classroomId,
                        source,
                        java.time.LocalDateTime.now(com.finalYear.smartClassRoom.service.TimetableAttendanceSchedulingService.IST_ZONE),
                        "Authorized command: " + device + " " + action
                );
            } catch (Exception e) {
                log.warn("[AUTO-ATTENDANCE] Command-aware skip evaluation failed for classroomId={}: {}", classroomId, e.getMessage());
            }
        }
        log.info("Queued ESP32 command: classroomId={} commandId={} device={} action={}",
                classroomId, commandId, copy.get("device"), copy.get("action"));
    }

    public Map<String, Object> getCommandForEsp32(Long classroomId) {
        if (classroomId == null) return null;
        Map<String, Object> queued = queuedCommands.get(classroomId);
        if (queued != null) {
            Map<String, Object> snapshot = new LinkedHashMap<>(queued);
            snapshot.put("executionStatus", "DISPATCHED");
            return snapshot;
        }
        Map<String, Object> latest = latestCommands.get(classroomId);
        return latest != null ? new LinkedHashMap<>(latest) : null;
    }

    public AckResult awaitAck(String commandId, Duration timeout) {
        if (commandId == null || timeout == null || timeout.isZero() || timeout.isNegative()) {
            return null;
        }
        CompletableFuture<AckResult> future = pendingAcks.get(commandId);
        if (future == null) {
            return null;
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            log.warn("Error awaiting ESP32 ack for command {}: {}", commandId, e.getMessage());
            return null;
        } finally {
            pendingAcks.remove(commandId);
        }
    }

    public void clearQueuedCommand(Long classroomId, String commandId, String finalStatus) {
        if (classroomId != null) {
            queuedCommands.computeIfPresent(classroomId, (cid, cmd) ->
                    String.valueOf(cmd.get("commandId")).equals(commandId) ? null : cmd);
            latestCommands.computeIfPresent(classroomId, (cid, cmd) -> {
                if (String.valueOf(cmd.get("commandId")).equals(commandId)) {
                    Map<String, Object> updated = new LinkedHashMap<>(cmd);
                    updated.put("executionStatus", finalStatus);
                    return updated;
                }
                return cmd;
            });
        }
        if (commandId != null) {
            pendingAcks.remove(commandId);
        }
    }

    public AckResult recordAck(
            Long classroomId,
            String commandId,
            String fanStatus,
            String lightStatus,
            boolean gpioVerified,
            boolean gasEmergency,
            String reason) {

        recordEsp32Heartbeat(classroomId);
        boolean verified = gpioVerified && !gasEmergency;
        AckResult ack = new AckResult(
                commandId,
                verified,
                gpioVerified,
                gasEmergency,
                fanStatus,
                lightStatus,
                reason,
                Instant.now()
        );

        CompletableFuture<AckResult> future = commandId != null ? pendingAcks.remove(commandId) : null;
        clearQueuedCommand(classroomId, commandId, verified ? "VERIFIED" : "FAILED");

        if (future != null) {
            future.complete(ack);
        }
        log.info("ESP32 ACK recorded: classroomId={} commandId={} verified={} gpioVerified={} gasEmergency={} fan={} light={}",
                classroomId, commandId, verified, gpioVerified, gasEmergency, fanStatus, lightStatus);
        return ack;
    }

    public void clearForClassroom(Long classroomId) {
        if (classroomId == null) return;
        queuedCommands.remove(classroomId);
        latestCommands.remove(classroomId);
        log.info("Cleared queued/latest ESP32 commands for classroomId={} on fresh boot", classroomId);
    }

    public void clearAll() {
        lastEsp32Seen.clear();
        latestCommands.clear();
        queuedCommands.clear();
        pendingAcks.clear();
    }
}

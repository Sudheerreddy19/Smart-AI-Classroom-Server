package com.finalYear.smartClassRoom.controller;

import com.finalYear.smartClassRoom.ai.agent.DeviceAgent;
import com.finalYear.smartClassRoom.ai.decision.AutomationDecisionResult;
import com.finalYear.smartClassRoom.ai.decision.ClassroomAutomationEngine;
import com.finalYear.smartClassRoom.ai.tools.CommandDeliveryCoordinator;
import com.finalYear.smartClassRoom.dto.response.EnvironmentResponse;
import com.finalYear.smartClassRoom.entity.Classroom;
import com.finalYear.smartClassRoom.entity.DeviceCommand;
import com.finalYear.smartClassRoom.entity.EnvironmentData;
import com.finalYear.smartClassRoom.repository.ClassroomRepository;
import com.finalYear.smartClassRoom.repository.DeviceCommandRepository;
import com.finalYear.smartClassRoom.repository.EnvironmentDataRepository;
import com.finalYear.smartClassRoom.websocket.FaceAgentSessionManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/environment")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
@Slf4j
public class EnvironmentController {

    private final EnvironmentDataRepository environmentDataRepository;
    private final ClassroomRepository classroomRepository;
    private final ClassroomAutomationEngine automationEngine;
    private final com.finalYear.smartClassRoom.service.DeviceOverrideService deviceOverrideService;

    @Autowired(required = false)
    private FaceAgentSessionManager faceAgentSessionManager;

    @Autowired(required = false)
    private CommandDeliveryCoordinator commandDeliveryCoordinator;

    @Autowired(required = false)
    private DeviceCommandRepository deviceCommandRepository;

    /** Latest reading for every classroom */
    @GetMapping("/latest")
    public ResponseEntity<List<EnvironmentResponse>> getAllLatest() {
        List<Classroom> classrooms = classroomRepository.findByActiveTrue();
        List<EnvironmentResponse> results = classrooms.stream()
                .map(c -> {
                    EnvironmentData data = environmentDataRepository
                            .findTopByClassroomOrderByRecordedAtDesc(c);
                    return toResponse(c, data);
                })
                .collect(Collectors.toList());
        return ResponseEntity.ok(results);
    }

    /** Latest reading for a specific classroom */
    @GetMapping("/latest/{classroomId}")
    public ResponseEntity<EnvironmentResponse> getLatest(@PathVariable Long classroomId) {
        Classroom classroom = classroomRepository.findById(classroomId)
                .orElseThrow(() -> new com.finalYear.smartClassRoom.exception
                        .ResourceNotFoundException("Classroom", classroomId));
        EnvironmentData data = environmentDataRepository
                .findTopByClassroomOrderByRecordedAtDesc(classroom);
        return ResponseEntity.ok(toResponse(classroom, data));
    }

    /** Historical data for a classroom (last N entries) */
    @GetMapping("/history/{classroomId}")
    public ResponseEntity<List<EnvironmentResponse>> getHistory(
            @PathVariable Long classroomId,
            @RequestParam(defaultValue = "50") int limit) {
        Classroom classroom = classroomRepository.findById(classroomId)
                .orElseThrow(() -> new com.finalYear.smartClassRoom.exception
                        .ResourceNotFoundException("Classroom", classroomId));
        List<EnvironmentData> data = environmentDataRepository
                .findByClassroomOrderByRecordedAtAsc(classroom);
        int size = data.size();
        List<EnvironmentData> paged = data.subList(Math.max(0, size - limit), size);
        List<EnvironmentResponse> result = paged.stream()
                .map(d -> toResponse(classroom, d))
                .collect(Collectors.toList());
        return ResponseEntity.ok(result);
    }

    /** Dashboard summary (latest across all classrooms) */
    @GetMapping("/dashboard")
    public ResponseEntity<List<EnvironmentResponse>> getDashboard() {
        return getAllLatest();
    }

    // ── IoT data ingestion (called by ESP32 / Arduino hardware) ───────────────
    @PostMapping(value = {"/ingest", "/telemetry"})
    public ResponseEntity<TelemetryIngestResponse> ingest(@RequestBody EnvironmentIngestRequest req) {
        Classroom classroom = null;
        if (req.classroomId() != null) {
            classroom = classroomRepository.findById(req.classroomId()).orElse(null);
        }
        if (classroom == null && req.esp32Id() != null && !req.esp32Id().isBlank()) {
            classroom = classroomRepository.findByEsp32Id(req.esp32Id()).orElse(null);
        }
        if (classroom == null && req.roomNumber() != null && !req.roomNumber().isBlank()) {
            classroom = classroomRepository.findByRoomNumber(req.roomNumber()).orElse(null);
        }
        if (classroom == null) {
            List<Classroom> allActive = classroomRepository.findByActiveTrue();
            classroom = allActive.isEmpty() ? null : allActive.get(0);
        }

        if (classroom == null) {
            return ResponseEntity.badRequest().body(new TelemetryIngestResponse(
                    "ERROR: No active classroom found", null, "OFF", "OFF", false, false,
                    "UNKNOWN", "UNKNOWN", null, null, false, "UNKNOWN", "UNKNOWN", "NOT_VERIFIED",
                    null, "No classroom found", java.util.Collections.emptyList()));
        }

        Double light = req.lightIntensity() != null ? req.lightIntensity() : req.lightLevel();
        Boolean motion = req.motionDetected() != null
                ? req.motionDetected()
                : "ACTIVE".equalsIgnoreCase(req.roomState());
        Integer ldr = req.ldrRaw() != null
                ? req.ldrRaw()
                : (light != null ? light.intValue() : null);

        EnvironmentData data = EnvironmentData.builder()
                .classroom(classroom)
                .temperature(req.temperature())
                .humidity(req.humidity())
                .co2Level(req.co2Level())
                .lightLevel(light)
                .noiseLevel(req.noiseLevel())
                .airQualityIndex(req.airQualityIndex())
                .roomState(req.roomState())
                .isDark(req.isDark())
                .gasLeak(req.gasLeak())
                .gasPpm(req.gasPpm())
                .fanStatus(req.fanStatus())
                .lightStatus(req.lightStatus())
                .ldrRaw(ldr)
                .motionDetected(motion)
                .build();

        EnvironmentData saved = environmentDataRepository.save(data);

        // ── Autonomous Sensor-Driven Automation Evaluation ────────────────────
        List<AutomationDecisionResult> decisions = java.util.Collections.emptyList();
        try {
            if (automationEngine != null) {
                decisions = automationEngine.evaluateTelemetry(classroom, saved);
            }
        } catch (Exception e) {
            log.error("ClassroomAutomationEngine evaluation failed for classroom {}: {}",
                    classroom.getId(), e.getMessage(), e);
        }

        String activeFan   = saved.getFanStatus()   != null ? saved.getFanStatus()   : "OFF";
        String activeLight = saved.getLightStatus()  != null ? saved.getLightStatus() : "OFF";
        boolean gasEmergency = Boolean.TRUE.equals(saved.getGasLeak())
                || (saved.getGasPpm() != null && saved.getGasPpm() > 400.0);

        // Occupancy & camera status from in-memory engine state
        Long classroomId = classroom.getId();
        if (commandDeliveryCoordinator != null) {
            commandDeliveryCoordinator.recordEsp32Heartbeat(classroomId);
            if ("BOOT".equalsIgnoreCase(req.eventType()) && req.bootId() != null && !req.bootId().isBlank()) {
            automationEngine.handleBootSession(classroom, req.bootId(), req.bootSeq(), req.bootGeneration());
            commandDeliveryCoordinator.clearForClassroom(classroom.getId());
        } else if (req.bootId() != null && !automationEngine.validateBootTelemetry(classroom.getId(), req.bootId(), req.bootSeq(), req.bootGeneration())) {
            return ResponseEntity.status(409).body(new TelemetryIngestResponse(
                    "STALE_BOOT_SESSION", classroom.getId(), "OFF", "OFF", false, false,
                    "AWAITING_FIRST_MOTION", null, null, null, false,
                    "Stale or out-of-order boot session rejected.", null, null, null, null, List.of()
            ));
        }

        if (req.acknowledgedCommandId() != null && !req.acknowledgedCommandId().isBlank()) {
                commandDeliveryCoordinator.recordAck(
                        classroomId,
                        req.acknowledgedCommandId(),
                        req.fanStatus(),
                        req.lightStatus(),
                        Boolean.TRUE.equals(req.gpioVerified()),
                        Boolean.TRUE.equals(req.gasLeak()) || (req.gasPpm() != null && req.gasPpm() >= 400.0),
                        "Acknowledged inline with telemetry"
                );
            }
        }
        String occupancyStatus = automationEngine.getOccupancyStatus(classroomId);
        Long vacancyCountdown  = automationEngine.getVacancyCountdown(classroomId);
        ClassroomAutomationEngine.CameraPresenceResult cam = automationEngine.getLastCameraPresence(classroomId);
        boolean agentConnected = (faceAgentSessionManager != null && faceAgentSessionManager.isAgentConnected())
                || (cam != null && cam.agentConnected());
        String cameraStatus;
        if (cam != null && cam.cameraConnected()) {
            cameraStatus = "CONNECTED";
        } else if (cam != null && "CAMERA_UNAVAILABLE".equalsIgnoreCase(cam.presenceStatus())) {
            cameraStatus = "CAMERA_UNAVAILABLE";
        } else if (faceAgentSessionManager != null && !faceAgentSessionManager.isAgentConnected()) {
            cameraStatus = "AGENT_DISCONNECTED";
        } else {
            cameraStatus = faceAgentSessionManager != null ? faceAgentSessionManager.getCameraStatus() : "UNKNOWN";
        }
        String humanPresent = (cam != null && cam.cameraConnected())
                ? (cam.presenceStatus() != null ? cam.presenceStatus() : (cam.humanPresent() ? "HUMAN_PRESENT" : "EMPTY"))
                : (cam != null && cam.errorReason() != null ? "CAMERA_UNAVAILABLE" : "UNKNOWN");
        String identityStatus = (cam != null && cam.knownPersonDetected()) ? "VERIFIED" : "NOT_VERIFIED";
        Map<String, Object> latestCommand = commandDeliveryCoordinator != null
                ? commandDeliveryCoordinator.getCommandForEsp32(classroomId)
                : DeviceAgent.getLatestCommand(classroomId);
        if (latestCommand != null) {
            latestCommand = new java.util.LinkedHashMap<>(latestCommand);
            String activeBootId = automationEngine.getActiveBootId(classroomId);
            Long activeBootGen = automationEngine.getActiveBootGeneration(classroomId);
            if (activeBootId != null) {
                latestCommand.putIfAbsent("bootId", activeBootId);
            }
            if (activeBootGen != null) {
                latestCommand.putIfAbsent("bootGeneration", activeBootGen);
            }
        }
        if (latestCommand != null && deviceCommandRepository != null && latestCommand.get("commandId") != null) {
            String cmdIdStr = String.valueOf(latestCommand.get("commandId"));
            deviceCommandRepository.findByCommandId(cmdIdStr).ifPresent(cmd -> {
                if (cmd.getStatus() == DeviceCommand.CommandStatus.CREATED) {
                    cmd.setStatus(DeviceCommand.CommandStatus.DISPATCHED);
                    cmd.setDispatchedAt(java.time.LocalDateTime.now());
                    deviceCommandRepository.save(cmd);
                }
            });
        }

        // Latest decision summary for ESP32 serial monitor logging
        String decisionSummary = decisions.isEmpty() ? "No decisions" :
                decisions.get(decisions.size() - 1).reason();

        return ResponseEntity.ok(new TelemetryIngestResponse(
                "SUCCESS",
                classroomId,
                activeFan,
                activeLight,
                gasEmergency,
                Boolean.TRUE.equals(motion),
                occupancyStatus,
                occupancyStatus,
                vacancyCountdown,
                vacancyCountdown,
                agentConnected,
                cameraStatus,
                humanPresent,
                identityStatus,
                latestCommand,
                decisionSummary,
                decisions
        ));
    }

    /**
     * Receives immediate physical execution & GPIO verification acknowledgment from ESP32.
     */
    @PostMapping("/ack")
    public ResponseEntity<Map<String, Object>> acknowledgeCommand(@RequestBody Esp32AckRequest req) {
        Long classroomId = req.classroomId() != null ? req.classroomId() : 1L;
        if ((req.bootId() != null || req.bootGeneration() != null)
                && !automationEngine.validateBootSession(classroomId, req.bootId(), req.bootGeneration())) {
            return ResponseEntity.status(409).body(Map.of(
                    "status", "STALE_BOOT_SESSION",
                    "message", "ACK rejected because bootId/bootGeneration does not match active ESP32 boot session."
            ));
        }
        boolean gpioOk = Boolean.TRUE.equals(req.gpioVerified());
        boolean gasEmergency = Boolean.TRUE.equals(req.gasEmergency());

        if (commandDeliveryCoordinator != null) {
            commandDeliveryCoordinator.recordAck(
                    classroomId,
                    req.commandId(),
                    req.fanStatus(),
                    req.lightStatus(),
                    gpioOk,
                    gasEmergency,
                    req.reason()
            );
        }

        if (deviceCommandRepository != null && req.commandId() != null && !req.commandId().isBlank()) {
            deviceCommandRepository.findByCommandId(req.commandId()).ifPresent(cmd -> {
                java.time.LocalDateTime now = java.time.LocalDateTime.now();
                if (gpioOk && !gasEmergency) {
                    cmd.setStatus(DeviceCommand.CommandStatus.VERIFIED);
                    cmd.setAcknowledgedAt(now);
                    cmd.setVerifiedAt(now);
                } else {
                    cmd.setStatus(DeviceCommand.CommandStatus.FAILED);
                    cmd.setErrorMessage(gasEmergency ? "Gas emergency blocked relay" : "GPIO verification failed");
                }
                deviceCommandRepository.save(cmd);
            });
        }

        return ResponseEntity.ok(Map.of(
                "status", (gpioOk && !gasEmergency) ? "VERIFIED" : "FAILED",
                "commandId", req.commandId() != null ? req.commandId() : "",
                "classroomId", classroomId
        ));
    }

    /**
     * Inspect or manually trigger decision engine evaluation for a classroom.
     */
    @PostMapping("/evaluate/{classroomId}")
    public ResponseEntity<List<AutomationDecisionResult>> evaluateNow(@PathVariable Long classroomId) {
        Classroom classroom = classroomRepository.findById(classroomId)
                .orElseThrow(() -> new com.finalYear.smartClassRoom.exception
                        .ResourceNotFoundException("Classroom", classroomId));
        EnvironmentData data = environmentDataRepository.findTopByClassroomOrderByRecordedAtDesc(classroom);
        if (data == null) {
            return ResponseEntity.ok(List.of());
        }
        return ResponseEntity.ok(automationEngine.evaluateTelemetry(classroom, data));
    }

    /**
     * Get active durable teacher manual overrides for a classroom.
     */
    @GetMapping("/overrides/{classroomId}")
    public ResponseEntity<List<com.finalYear.smartClassRoom.entity.DeviceOverride>> getActiveOverrides(@PathVariable Long classroomId) {
        Classroom classroom = classroomRepository.findById(classroomId)
                .orElseThrow(() -> new com.finalYear.smartClassRoom.exception
                        .ResourceNotFoundException("Classroom", classroomId));
        return ResponseEntity.ok(deviceOverrideService.getActiveOverrides(classroom));
    }

    /**
     * Clear / cancel a manual override (teachers/admins only).
     */
    @DeleteMapping("/overrides/{overrideId}")
    public ResponseEntity<String> clearOverride(@PathVariable Long overrideId) {
        deviceOverrideService.clearOverride(overrideId);
        return ResponseEntity.ok("Override cancelled successfully.");
    }

    /** Current occupancy status for a classroom (dashboard polling endpoint). */
    @GetMapping("/occupancy/{classroomId}")
    public ResponseEntity<OccupancyStatusResponse> getOccupancy(@PathVariable Long classroomId) {
        return ResponseEntity.ok(new OccupancyStatusResponse(
                classroomId,
                automationEngine.getOccupancyStatus(classroomId),
                automationEngine.getVacancyCountdown(classroomId)
        ));
    }

    /** Latest classroom monitoring metadata & person bounding boxes (not attendance). */
    @GetMapping("/monitoring/{classroomId}")
    public ResponseEntity<Map<String, Object>> getMonitoringMetadata(@PathVariable Long classroomId) {
        ClassroomAutomationEngine.CameraPresenceResult cam = automationEngine.getLastCameraPresence(classroomId);
        boolean stale = cam == null || cam.timestamp() == null
                || java.time.Duration.between(cam.timestamp(), java.time.Instant.now()).abs().getSeconds() > 60;
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("classroomId", classroomId);
        body.put("mode", "CLASSROOM_MONITORING");
        body.put("occupancyState", automationEngine.getOccupancyStatus(classroomId));
        body.put("countdownSeconds", automationEngine.getVacancyCountdown(classroomId));
        body.put("verificationActive", automationEngine.isVerificationActive(classroomId));
        body.put("verificationWindowSeconds", 10);
        body.put("cameraConnected", cam != null && cam.cameraConnected());
        body.put("presenceStatus", cam != null ? cam.presenceStatus() : "CAMERA_UNAVAILABLE");
        body.put("humanPresent", cam != null && cam.humanPresent());
        body.put("personCount", cam != null ? cam.personCount() : 0);
        body.put("confidence", cam != null ? cam.confidence() : 0.0);
        body.put("boxes", (cam != null && !stale && cam.boxes() != null) ? cam.boxes() : List.of());
        body.put("frameWidth", cam != null ? cam.frameWidth() : 0);
        body.put("frameHeight", cam != null ? cam.frameHeight() : 0);
        body.put("observationTimestamp", cam != null && cam.timestamp() != null ? cam.timestamp().toString() : null);
        body.put("requestId", cam != null ? cam.requestId() : null);
        body.put("stale", stale);
        return ResponseEntity.ok(body);
    }

    // ── Helper ────────────────────────────────────────────────────────────────
    private EnvironmentResponse toResponse(Classroom classroom, EnvironmentData data) {
        Long classroomId = classroom.getId();
        String occupancyStatus = automationEngine.getOccupancyStatus(classroomId);
        Long vacancyCountdown  = automationEngine.getVacancyCountdown(classroomId);

        if (data == null) {
            return EnvironmentResponse.builder()
                    .classroomId(classroomId)
                    .roomNumber(classroom.getRoomNumber())
                    .occupancyStatus(occupancyStatus)
                    .vacancyCountdownSeconds(vacancyCountdown)
                    .decisionSummary("No telemetry received yet")
                    .build();
        }
        return EnvironmentResponse.builder()
                .id(data.getId())
                .classroomId(classroomId)
                .roomNumber(classroom.getRoomNumber())
                .temperature(data.getTemperature())
                .humidity(data.getHumidity())
                .co2Level(data.getCo2Level())
                .lightLevel(data.getLightLevel())
                .noiseLevel(data.getNoiseLevel())
                .airQualityIndex(data.getAirQualityIndex())
                .roomState(data.getRoomState())
                .isDark(data.getIsDark())
                .gasLeak(data.getGasLeak())
                .gasPpm(data.getGasPpm())
                .fanStatus(data.getFanStatus())
                .lightStatus(data.getLightStatus())
                .ldrRaw(data.getLdrRaw())
                .motionDetected(data.getMotionDetected())
                .deviceId(data.getDeviceId())
                .hardwareClassroomId(data.getHardwareClassroomId())
                .occupancyStatus(occupancyStatus)
                .vacancyCountdownSeconds(vacancyCountdown)
                .decisionSummary(null) // Populated live during ingest, not in GET
                .recordedAt(data.getRecordedAt())
                .build();
    }

    // ── Record types ──────────────────────────────────────────────────────────

    public record EnvironmentIngestRequest(
            Long classroomId,
            String roomNumber,
            String esp32Id,
            Double temperature,
            Double humidity,
            Double lightIntensity,
            Double lightLevel,
            Double co2Level,
            Double noiseLevel,
            Double airQualityIndex,
            String roomState,       // "ACTIVE" or "EMPTY" (PIR motion)
            Boolean isDark,         // true / false
            Boolean gasLeak,        // true / false
            Double gasPpm,          // Gas sensor value
            String fanStatus,       // "ON" or "OFF"
            String lightStatus,     // "ON" or "OFF"
            Integer ldrRaw,         // Raw LDR ADC value
            Boolean motionDetected, // PIR sensor direct boolean
            String acknowledgedCommandId,
            Boolean gpioVerified,
            String bootId,
            Long bootSeq,
            String eventType,
            Long bootGeneration
    ) {}

    public record Esp32AckRequest(
            Long classroomId,
            String commandId,
            String device,
            String action,
            String fanStatus,
            String lightStatus,
            Boolean gpioVerified,
            Boolean gasEmergency,
            String reason,
            String bootId,
            Long bootGeneration
    ) {}

    public record TelemetryIngestResponse(
            String status,
            Long classroomId,
            String fanStatus,               // "ON" or "OFF" → sets fan relay on ESP32
            String lightStatus,             // "ON" or "OFF" → sets light relay on ESP32
            boolean gasEmergency,           // true if gas leak detected
            boolean motionDetected,         // current PIR motion flag
            String occupancyStatus,         // "OCCUPIED", "COUNTDOWN", "VACANCY_PENDING", "UNKNOWN_CAMERA", "VACANT"
            String occupancyState,          // alias consumed by ESP32 firmware
            Long vacancyCountdownSeconds,   // seconds remaining before timeout (null if not COUNTDOWN)
            Long countdownSeconds,          // alias consumed by ESP32 firmware
            boolean agentConnected,         // WebSocket agent connection status (separate from camera)
            String cameraStatus,            // CONNECTED / CAMERA_UNAVAILABLE / AGENT_DISCONNECTED / UNKNOWN
            String humanPresent,            // HUMAN_PRESENT / EMPTY / UNKNOWN / CAMERA_UNAVAILABLE
            String identityStatus,          // VERIFIED / NOT_VERIFIED
            Map<String, Object> latestCommand, // latest executed JARVIS command for ESP32 serial monitor
            String decisionSummary,         // human-readable automation summary for ESP32 serial log
            List<AutomationDecisionResult> decisions
    ) {}

    public record OccupancyStatusResponse(
            Long classroomId,
            String occupancyStatus,
            Long vacancyCountdownSeconds
    ) {}
}

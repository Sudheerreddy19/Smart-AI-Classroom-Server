package com.finalYear.smartClassRoom.ai.decision;

import com.finalYear.smartClassRoom.entity.Classroom;
import com.finalYear.smartClassRoom.entity.Device;
import com.finalYear.smartClassRoom.entity.DeviceCommand;
import com.finalYear.smartClassRoom.entity.DeviceOverride;
import com.finalYear.smartClassRoom.entity.EnvironmentData;
import com.finalYear.smartClassRoom.repository.DeviceCommandRepository;
import com.finalYear.smartClassRoom.repository.DeviceRepository;
import com.finalYear.smartClassRoom.repository.EnvironmentDataRepository;
import com.finalYear.smartClassRoom.service.AuditLogService;
import com.finalYear.smartClassRoom.service.DeviceOverrideService;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Spring Boot Decision Engine — Sensor-Based Automation.
 *
 * Automation Priority Order (highest to lowest):
 *   1. Gas Emergency Protection  — blocks relay switching to prevent arcing
 *   2. Data Freshness Gate       — skips control on stale/missing readings
 *   3. PIR Vacancy Override      — 60-second timer forces FAN+LIGHT OFF; blocks temp/LDR automation
 *   4. Temperature Fan Policy    — temp > 24.0°C → ON; ≤ 24.0°C → OFF (immediate, no cooldown)
 *   5. LDR Light Policy          — LDR ≤ 1700 → ON; > 1700 → OFF (immediate, no cooldown)
 *
 * Teacher overrides (durable, persisted) block policies 4 and 5.
 * PIR vacancy state (OCCUPIED / COUNTDOWN / VACANT) is held in-memory per classroom.
 */
@Service
@Slf4j
public class ClassroomAutomationEngine {

    // ── Occupancy state enum ───────────────────────────────────────────────────
    public enum OccupancyState {
        OCCUPIED, COUNTDOWN, VACANT,
        OCCUPIED_PIR, OCCUPIED_CAMERA_KNOWN, OCCUPIED_CAMERA_UNKNOWN,
        VACANCY_PENDING, EMPTY_CONFIRMED, UNKNOWN_CAMERA, SENSOR_UNAVAILABLE
    }

    public record CameraPresenceResult(
            boolean cameraConnected,
            boolean humanPresent,
            boolean knownPersonDetected,
            boolean unknownPersonDetected,
            double confidence,
            Instant timestamp,
            String presenceStatus,
            String requestId,
            int personCount,
            boolean agentConnected,
            String errorReason,
            List<Map<String, Object>> boxes,
            int frameWidth,
            int frameHeight
    ) {
        /** Backward-compatible 11-arg constructor. */
        public CameraPresenceResult(
                boolean cameraConnected,
                boolean humanPresent,
                boolean knownPersonDetected,
                boolean unknownPersonDetected,
                double confidence,
                Instant timestamp,
                String presenceStatus,
                String requestId,
                int personCount,
                boolean agentConnected,
                String errorReason) {
            this(cameraConnected, humanPresent, knownPersonDetected, unknownPersonDetected,
                    confidence, timestamp, presenceStatus, requestId, personCount,
                    agentConnected, errorReason, List.of(), 0, 0);
        }

        /** Backward-compatible 6-arg constructor for unit tests. */
        public CameraPresenceResult(
                boolean cameraConnected,
                boolean humanPresent,
                boolean knownPersonDetected,
                boolean unknownPersonDetected,
                double confidence,
                Instant timestamp) {
            this(
                    cameraConnected,
                    humanPresent,
                    knownPersonDetected,
                    unknownPersonDetected,
                    confidence,
                    timestamp,
                    !cameraConnected ? "CAMERA_UNAVAILABLE" : (humanPresent ? "HUMAN_PRESENT" : "EMPTY"),
                    null,
                    humanPresent ? 1 : 0,
                    cameraConnected,
                    null
            );
        }

        public static CameraPresenceResult unavailable() {
            return new CameraPresenceResult(
                    false, false, false, false, 0.0, null,
                    "CAMERA_UNAVAILABLE", null, 0, false, "Camera unavailable");
        }

        public static CameraPresenceResult unavailable(boolean agentConnected, String reason) {
            return new CameraPresenceResult(
                    false, false, false, false, 0.0, null,
                    "CAMERA_UNAVAILABLE", null, 0, agentConnected, reason);
        }
    }

    @FunctionalInterface
    public interface CameraPresenceProvider {
        CameraPresenceResult checkPresence(Long classroomId);
    }

    /** Per-classroom occupancy tracking record. */
    private static class OccupancyTracker {
        OccupancyState state = OccupancyState.OCCUPIED; // default: assume occupied at startup
        Instant vacancyStarted = null;                  // preserved from initial PIR HIGH->LOW
        Instant lastCameraRetryAt = null;               // last post-timeout failed/unknown camera retry
        int consecutiveEmptyObservations = 0;
        Instant lastEmptyObservationTimestamp = null;
        String lastEmptyRequestId = null;
        boolean firstMotionDetected = false;
        boolean lastMotionState = true;
        CameraPresenceResult lastCameraResult = CameraPresenceResult.unavailable();
        volatile boolean verificationActive = false;
        volatile Instant verificationExpiresAt = null;

        OccupancyTracker() {}
    }

    // ── Dependencies ──────────────────────────────────────────────────────────
    private final DeviceRepository deviceRepository;
    private final EnvironmentDataRepository environmentDataRepository;
    private final DeviceCommandRepository deviceCommandRepository;
    private final DeviceOverrideService deviceOverrideService;
    private final AuditLogService auditLogService;

    // ── Configurable thresholds ───────────────────────────────────────────────
    @Getter @Setter private double temperatureThreshold;
    @Getter @Setter private double lightIntensityThreshold;
    @Getter @Setter private long cooldownSeconds;       // kept for backward-compat; effectively 0
    @Getter @Setter private long inactivitySeconds;
    @Getter @Setter private long maxFreshnessSeconds;
    @Getter @Setter private long vacancyTimeoutSeconds; // seconds of no-motion before VACANT

    // ── Clock (overridable for deterministic unit tests) ──────────────────────
    @Setter
    private Clock clock = Clock.systemDefaultZone();

    private CameraPresenceProvider cameraPresenceProvider = classroomId -> CameraPresenceResult.unavailable();

    @Autowired(required = false)
    public void setCameraPresenceProvider(CameraPresenceProvider cameraPresenceProvider) {
        if (cameraPresenceProvider != null) {
            this.cameraPresenceProvider = cameraPresenceProvider;
        }
    }

    @PostConstruct
    void logConfigurationSummary() {
        log.info("[AUTOMATION] Initialized ClassroomAutomationEngine: vacancyTimeout={}s | cameraRetry={}s | emptyConfirmations={} | cameraFreshness={}s | cameraProvider={}",
                vacancyTimeoutSeconds, cameraRetrySeconds, requiredEmptyObservations, cameraFreshnessSeconds,
                cameraPresenceProvider.getClass().getSimpleName());
    }

    @Value("${app.automation.empty-confirmation-count:2}")
    @Getter @Setter private int requiredEmptyObservations = 2;

    @Value("${app.automation.camera-freshness-seconds:30}")
    @Getter @Setter private long cameraFreshnessSeconds = 30;

    @Value("${app.automation.camera-retry-seconds:30}")
    @Getter @Setter private long cameraRetrySeconds = 30;

    // ── In-memory state maps ──────────────────────────────────────────────────
    /** Key: "{classroomId}_{deviceType}" → Instant of last state change (anti-flapping) */
    private final Map<String, Instant> lastStateChangeMap = new ConcurrentHashMap<>();

    /** Key: classroomId → OccupancyTracker */
    private final Map<Long, OccupancyTracker> occupancyTrackerMap = new ConcurrentHashMap<>();

    // ── Constructor ───────────────────────────────────────────────────────────
    public ClassroomAutomationEngine(
            DeviceRepository deviceRepository,
            EnvironmentDataRepository environmentDataRepository,
            DeviceCommandRepository deviceCommandRepository,
            DeviceOverrideService deviceOverrideService,
            AuditLogService auditLogService,
            @Value("${app.automation.temperature-threshold:24.0}") double temperatureThreshold,
            @Value("${app.automation.light-threshold:1700.0}") double lightIntensityThreshold,
            @Value("${app.automation.cooldown-seconds:0}") long cooldownSeconds,
            @Value("${app.automation.inactivity-seconds:60}") long inactivitySeconds,
            @Value("${app.automation.max-freshness-seconds:600}") long maxFreshnessSeconds,
            @Value("${app.automation.vacancy-timeout-seconds:300}") long vacancyTimeoutSeconds) {
        this.deviceRepository = deviceRepository;
        this.environmentDataRepository = environmentDataRepository;
        this.deviceCommandRepository = deviceCommandRepository;
        this.deviceOverrideService = deviceOverrideService;
        this.auditLogService = auditLogService;
        this.temperatureThreshold = temperatureThreshold;
        this.lightIntensityThreshold = lightIntensityThreshold;
        this.cooldownSeconds = cooldownSeconds;
        this.inactivitySeconds = inactivitySeconds;
        this.maxFreshnessSeconds = maxFreshnessSeconds;
        this.vacancyTimeoutSeconds = vacancyTimeoutSeconds;
    }

    private final Map<Long, String> activeBootIds = new ConcurrentHashMap<>();
    private final Map<Long, Long> activeBootGenerations = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastBootSeqs = new ConcurrentHashMap<>();

    public synchronized boolean handleBootSession(Classroom classroom, String bootId, Long bootSeq) {
        return handleBootSession(classroom, bootId, bootSeq, null);
    }

    /**
     * Registers a fresh ESP32 boot session for a classroom, resetting all volatile
     * automation state and forcing fan/light OFF until the first PIR HIGH event.
     */
    public synchronized boolean handleBootSession(Classroom classroom, String bootId, Long bootSeq, Long bootGeneration) {
        if (classroom == null || classroom.getId() == null || bootId == null || bootId.isBlank()) {
            return false;
        }
        Long classroomId = classroom.getId();
        restoreBootSessionIfNeeded(classroomId);
        Long currentGen = activeBootGenerations.get(classroomId);
        if (bootGeneration != null && currentGen != null && bootGeneration < currentGen) {
            log.warn("[BOOT] Rejected delayed BOOT from older generation for classroom={} bootId={} gen={} (activeGen={})",
                    classroom.getRoomNumber(), bootId, bootGeneration, currentGen);
            return false;
        }
        String existingBootId = activeBootIds.get(classroomId);
        long seq = bootSeq != null ? bootSeq : 0L;
        if (bootId.equals(existingBootId)) {
            Long prevSeq = lastBootSeqs.get(classroomId);
            if (prevSeq != null && seq <= prevSeq) {
                log.info("[BOOT] Duplicate BOOT event ignored for classroom={} bootId={} seq={}",
                        classroom.getRoomNumber(), bootId, seq);
                return false;
            }
            lastBootSeqs.put(classroomId, seq);
            return true;
        }

        activeBootIds.put(classroomId, bootId);
        if (bootGeneration != null) {
            activeBootGenerations.put(classroomId, bootGeneration);
        }
        lastBootSeqs.put(classroomId, seq);
        auditLogService.logSync("ESP32_BOOT_SESSION", "Classroom", classroomId,
                bootId + "|" + (bootGeneration != null ? bootGeneration : 0L));

        OccupancyTracker tracker = new OccupancyTracker();
        tracker.firstMotionDetected = false;
        tracker.lastMotionState = false;
        tracker.vacancyStarted = null;
        tracker.consecutiveEmptyObservations = 0;
        tracker.lastEmptyObservationTimestamp = null;
        tracker.lastEmptyRequestId = null;
        tracker.verificationActive = false;
        tracker.verificationExpiresAt = null;
        tracker.lastCameraRetryAt = null;
        occupancyTrackerMap.put(classroomId, tracker);

        applyDeviceState(classroom, "FAN", "OFF", "Fresh ESP32 boot session — fan initialized OFF");
        applyDeviceState(classroom, "LIGHT", "OFF", "Fresh ESP32 boot session — light initialized OFF");
        deviceOverrideService.clearAllOverridesForClassroom(classroom);
        log.info("[BOOT] Registered fresh ESP32 boot session: classroom={} bootId={} seq={} state=AWAITING_FIRST_MOTION",
                classroom.getRoomNumber(), bootId, seq);
        return true;
    }

    public synchronized boolean validateBootTelemetry(Long classroomId, String bootId, Long bootSeq) {
        return validateBootTelemetry(classroomId, bootId, bootSeq, null);
    }

    public synchronized boolean validateBootTelemetry(Long classroomId, String bootId, Long bootSeq, Long bootGeneration) {
        if (classroomId == null) return false;
        restoreBootSessionIfNeeded(classroomId);
        Long currentGen = activeBootGenerations.get(classroomId);
        if (bootGeneration != null && currentGen != null && bootGeneration < currentGen) {
            log.warn("[BOOT] Rejected stale generation telemetry for classroomId={} bootId={} gen={} (activeGen={})",
                    classroomId, bootId, bootGeneration, currentGen);
            return false;
        }
        String activeBootId = activeBootIds.get(classroomId);
        if (activeBootId == null) {
            if (bootId != null && !bootId.isBlank()) {
                activeBootIds.put(classroomId, bootId);
                if (bootGeneration != null) {
                    activeBootGenerations.put(classroomId, bootGeneration);
                }
                if (bootSeq != null) {
                    lastBootSeqs.put(classroomId, bootSeq);
                }
            }
            return true;
        }
        if (bootId == null || !activeBootId.equals(bootId)) {
            log.warn("[BOOT] Rejected stale telemetry for classroomId={} bootId={} (active={})",
                    classroomId, bootId, activeBootId);
            return false;
        }
        if (bootSeq != null) {
            Long prevSeq = lastBootSeqs.get(classroomId);
            if (prevSeq != null && bootSeq <= prevSeq) {
                log.warn("[BOOT] Rejected out-of-order/duplicate telemetry for classroomId={} bootId={} seq={} (last={})",
                        classroomId, bootId, bootSeq, prevSeq);
                return false;
            }
            lastBootSeqs.put(classroomId, bootSeq);
        }
        return true;
    }

    public synchronized boolean validateBootId(Long classroomId, String bootId) {
        return validateBootSession(classroomId, bootId, null);
    }

    public synchronized boolean validateBootSession(Long classroomId, String bootId, Long bootGeneration) {
        if (classroomId == null) return false;
        restoreBootSessionIfNeeded(classroomId);
        Long currentGen = activeBootGenerations.get(classroomId);
        if (bootGeneration != null && currentGen != null && !bootGeneration.equals(currentGen)) {
            log.warn("[BOOT] Rejected stale generation ACK for classroomId={} bootId={} gen={} (activeGen={})",
                    classroomId, bootId, bootGeneration, currentGen);
            return false;
        }
        String activeBootId = activeBootIds.get(classroomId);
        if (activeBootId == null) return true;
        boolean valid = bootId != null && activeBootId.equals(bootId);
        if (!valid) {
            log.warn("[BOOT] Rejected stale ACK for classroomId={} bootId={} (active={})",
                    classroomId, bootId, activeBootId);
        }
        return valid;
    }

    public synchronized String getActiveBootId(Long classroomId) {
        if (classroomId == null) return null;
        restoreBootSessionIfNeeded(classroomId);
        return activeBootIds.get(classroomId);
    }

    public synchronized Long getActiveBootGeneration(Long classroomId) {
        if (classroomId == null) return null;
        restoreBootSessionIfNeeded(classroomId);
        return activeBootGenerations.get(classroomId);
    }

    private void restoreBootSessionIfNeeded(Long classroomId) {
        if (classroomId == null || activeBootIds.containsKey(classroomId)) {
            return;
        }
        auditLogService.findLatestDetails("ESP32_BOOT_SESSION", "Classroom", classroomId)
                .ifPresent(details -> {
                    int sep = details.indexOf('|');
                    if (sep > 0) {
                        String restoredBootId = details.substring(0, sep);
                        activeBootIds.putIfAbsent(classroomId, restoredBootId);
                        try {
                            long restoredGen = Long.parseLong(details.substring(sep + 1));
                            if (restoredGen > 0L) {
                                activeBootGenerations.putIfAbsent(classroomId, restoredGen);
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }
                });
    }

    // ── Public occupancy query methods (for dashboard / controller) ───────────

    /**
     * Returns current occupancy state for the given classroom.
     * Returns "UNKNOWN" conservatively before any fresh telemetry is evaluated.
     */
    public String getOccupancyStatus(Long classroomId) {
        OccupancyTracker tracker = occupancyTrackerMap.get(classroomId);
        if (tracker == null) return "UNKNOWN";
        return tracker.state.name();
    }

    /**
     * Returns seconds remaining in the vacancy countdown (>= 0) when state is COUNTDOWN,
     * or null when no countdown is active.
     */
    public Long getVacancyCountdown(Long classroomId) {
        OccupancyTracker tracker = occupancyTrackerMap.get(classroomId);
        if (tracker == null || tracker.state != OccupancyState.COUNTDOWN || tracker.vacancyStarted == null) {
            return null;
        }
        long elapsed = Duration.between(tracker.vacancyStarted, clock.instant()).getSeconds();
        long remaining = vacancyTimeoutSeconds - elapsed;
        return Math.max(0L, remaining);
    }

    public CameraPresenceResult getLastCameraPresence(Long classroomId) {
        OccupancyTracker tracker = occupancyTrackerMap.get(classroomId);
        return tracker != null ? tracker.lastCameraResult : CameraPresenceResult.unavailable();
    }

    public boolean isVerificationActive(Long classroomId) {
        OccupancyTracker tracker = occupancyTrackerMap.get(classroomId);
        return tracker != null && tracker.verificationActive && tracker.verificationExpiresAt != null
                && Instant.now(clock).isBefore(tracker.verificationExpiresAt);
    }

    public Instant getVacancyStarted(Long classroomId) {
        OccupancyTracker tracker = occupancyTrackerMap.get(classroomId);
        return tracker != null ? tracker.vacancyStarted : null;
    }

    // ── Primary evaluation entry point ────────────────────────────────────────

    /**
     * Called on every ESP32 telemetry ingest.
     * Evaluates all automation policies in priority order.
     */
    @Transactional
    public List<AutomationDecisionResult> evaluateTelemetry(Classroom classroom, EnvironmentData data) {
        if (classroom == null || data == null) {
            log.warn("Cannot evaluate automation: classroom or data is null");
            return Collections.emptyList();
        }

        Long classroomId = classroom.getId();
        Instant now = clock.instant();
        List<AutomationDecisionResult> results = new ArrayList<>();
        Map<String, Object> snapshot = buildSnapshot(data);

        // ── PRIORITY 1: Gas Emergency Protection ──────────────────────────────
        boolean gasLeakActive = Boolean.TRUE.equals(data.getGasLeak())
                || (data.getGasPpm() != null && data.getGasPpm() > 400.0);

        if (gasLeakActive) {
            String emergencyReason = String.format(
                    "EMERGENCY: Gas leak detected! PPM=%.1f in %s. Relay switching disabled to prevent spark/arcing.",
                    data.getGasPpm() != null ? data.getGasPpm() : 0.0, classroom.getRoomNumber());
            log.error(emergencyReason);
            auditLogService.log("SAFETY_EMERGENCY", "Classroom", classroomId, emergencyReason);

            results.add(new AutomationDecisionResult(
                    "EMERGENCY_PROTECTION",
                    "EMERGENCY_SYSTEM",
                    "ALERT_ONLY",
                    AutomationDecisionStatus.ACTION_REQUIRED,
                    "NORMAL",
                    "EMERGENCY_ACTIVE",
                    emergencyReason,
                    snapshot,
                    LocalDateTime.now(clock),
                    true
            ));
            return results; // Do NOT cycle relays — risk of electrical arcing during gas leak
        }

        // ── PRIORITY 2: Data Freshness Gate ───────────────────────────────────
        LocalDateTime recordedAt = data.getRecordedAt();
        if (recordedAt != null) {
            Duration age = Duration.between(recordedAt.atZone(clock.getZone()).toInstant(), now);
            if (age.getSeconds() > maxFreshnessSeconds) {
                String staleMsg = String.format(
                        "Telemetry data is stale (%d seconds old, limit=%d). Skipping automatic control.",
                        age.getSeconds(), maxFreshnessSeconds);
                log.info(staleMsg);
                results.add(new AutomationDecisionResult(
                        "DATA_FRESHNESS_GATE",
                        "ALL",
                        "RETAIN",
                        AutomationDecisionStatus.INSUFFICIENT_DATA,
                        "UNKNOWN",
                        "UNKNOWN",
                        staleMsg,
                        snapshot,
                        LocalDateTime.now(clock),
                        false
                ));
                return results;
            }
        }

        // ── PRIORITY 3: PIR Vacancy Timer ─────────────────────────────────────
        boolean motionDetected = Boolean.TRUE.equals(data.getMotionDetected())
                || "ACTIVE".equalsIgnoreCase(data.getRoomState());

        OccupancyTracker tracker = occupancyTrackerMap.computeIfAbsent(
                classroomId, id -> reconstructTrackerFromPersistence(classroom, data, now));

        String previousOccState = tracker.state.name();
        boolean prevMotion = tracker.lastMotionState;
        log.info("[PIR] Classroom ID: {} | Previous state: {} | Current state: {}",
                classroomId, prevMotion ? "HIGH" : "LOW", motionDetected ? "HIGH" : "LOW");

        if (motionDetected) {
            if (!tracker.lastMotionState) {
                // PIR LOW -> HIGH transition: trigger immediate camera check (telemetry & visibility)
                log.info("[PIR] Transition: LOW -> HIGH (classroom={})", classroom.getRoomNumber());
                CameraPresenceResult cam = cameraPresenceProvider.checkPresence(classroomId);
                tracker.lastCameraResult = cam != null ? cam : CameraPresenceResult.unavailable();
                logCameraResultSummary(cam);
            }
            tracker.firstMotionDetected = true;
            tracker.lastMotionState = true;
            tracker.verificationActive = false;
            tracker.verificationExpiresAt = null;
            // Motion detected → classroom is OCCUPIED; reset any countdown
            if (tracker.state != OccupancyState.OCCUPIED) {
                log.info("[VACANCY] Timer reset reason: PIR motion detected (was={}) | classroom={}",
                        tracker.state, classroom.getRoomNumber());
                auditLogService.log("PIR_MOTION", "Classroom", classroomId,
                        "PIR motion detected — classroom marked OCCUPIED, normal automation restored.");
            }
            tracker.state = OccupancyState.OCCUPIED;
            tracker.vacancyStarted = null;
            tracker.lastCameraRetryAt = null;
            tracker.consecutiveEmptyObservations = 0;
            tracker.lastEmptyObservationTimestamp = null;
            tracker.lastEmptyRequestId = null;

            log.info("[VACANCY] Empty observation count: 0 | Final occupancy state: OCCUPIED");
            results.add(new AutomationDecisionResult(
                    "PIR_OCCUPANCY",
                    "OCCUPANCY",
                    "OCCUPIED",
                    AutomationDecisionStatus.NO_ACTION_REQUIRED,
                    previousOccState,
                    "OCCUPIED",
                    "Motion detected — classroom is OCCUPIED. Normal temp/LDR automation active.",
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            ));

        } else if (!tracker.firstMotionDetected) {
            tracker.lastMotionState = false;
            tracker.verificationActive = false;
            tracker.verificationExpiresAt = null;
            tracker.vacancyStarted = null;

            applyDeviceState(classroom, "FAN", "OFF",
                    "Awaiting first PIR motion — fan remains OFF");
            applyDeviceState(classroom, "LIGHT", "OFF",
                    "Awaiting first PIR motion — light remains OFF");

            results.add(new AutomationDecisionResult(
                    "PIR_OCCUPANCY",
                    "OCCUPANCY",
                    "AWAITING_FIRST_MOTION",
                    AutomationDecisionStatus.NO_ACTION_REQUIRED,
                    previousOccState,
                    "AWAITING_FIRST_MOTION",
                    "Awaiting first PIR motion — devices OFF and 300s countdown not started.",
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            ));
            return results;
        } else {
            boolean wasHigh = tracker.lastMotionState;
            tracker.lastMotionState = false;

            // Transition HIGH -> LOW from any occupied state: start 600s inactivity countdown & trigger immediate camera check
            if ((wasHigh && (tracker.state == OccupancyState.OCCUPIED
                    || tracker.state == OccupancyState.OCCUPIED_CAMERA_KNOWN
                    || tracker.state == OccupancyState.OCCUPIED_CAMERA_UNKNOWN))
                    || tracker.state == OccupancyState.OCCUPIED) {
                tracker.state = OccupancyState.COUNTDOWN;
                tracker.vacancyStarted = now;
                tracker.lastCameraRetryAt = null;
                tracker.consecutiveEmptyObservations = 0;
                tracker.lastEmptyObservationTimestamp = null;
                tracker.lastEmptyRequestId = null;

                log.info("[PIR] Transition: HIGH -> LOW (classroom={})", classroom.getRoomNumber());
                log.info("[VACANCY] Timer started: true | Started timestamp: {} | timeout={}s",
                        tracker.vacancyStarted, vacancyTimeoutSeconds);
                CameraPresenceResult camCheck = cameraPresenceProvider.checkPresence(classroomId);
                tracker.lastCameraResult = camCheck != null ? camCheck : CameraPresenceResult.unavailable();
                logCameraResultSummary(camCheck);
                auditLogService.log("PIR_COUNTDOWN_START", "Classroom", classroomId,
                        String.format("No PIR motion — starting %d-second vacancy countdown.", vacancyTimeoutSeconds));
            }

            if (tracker.state == OccupancyState.OCCUPIED_CAMERA_UNKNOWN
                    || tracker.state == OccupancyState.OCCUPIED_CAMERA_KNOWN) {
                // Human was detected via camera on prior post; subsequent LOW resumes countdown window from that reset timestamp
                tracker.state = OccupancyState.COUNTDOWN;
            }

            if (tracker.state == OccupancyState.COUNTDOWN
                    || tracker.state == OccupancyState.VACANCY_PENDING
                    || tracker.state == OccupancyState.UNKNOWN_CAMERA) {
                if (tracker.vacancyStarted == null) {
                    tracker.vacancyStarted = now;
                }
                long elapsed = Duration.between(tracker.vacancyStarted, now).getSeconds();
                long remaining = vacancyTimeoutSeconds - elapsed;
                log.info("[VACANCY] Started timestamp: {} | Elapsed seconds: {} | Remaining seconds: {}",
                        tracker.vacancyStarted, elapsed, Math.max(0L, remaining));

                if (remaining > 0 && tracker.state == OccupancyState.COUNTDOWN) {
                    String countdownMsg = String.format(
                            "No motion — vacancy countdown: %d/%d seconds elapsed, %d seconds remaining.",
                            elapsed, vacancyTimeoutSeconds, remaining);
                    results.add(new AutomationDecisionResult(
                            "PIR_OCCUPANCY",
                            "OCCUPANCY",
                            "COUNTDOWN",
                            AutomationDecisionStatus.NO_ACTION_REQUIRED,
                            previousOccState,
                            "COUNTDOWN",
                            countdownMsg,
                            snapshot,
                            LocalDateTime.now(clock),
                            false
                    ));
                } else {
                    boolean waitingForRetryWindow = (tracker.state == OccupancyState.UNKNOWN_CAMERA
                            || tracker.state == OccupancyState.VACANCY_PENDING)
                            && tracker.lastCameraRetryAt != null
                            && Duration.between(tracker.lastCameraRetryAt, now).getSeconds() < cameraRetrySeconds;

                    if (waitingForRetryWindow) {
                        long sinceRetry = Duration.between(tracker.lastCameraRetryAt, now).getSeconds();
                        String retryMsg = String.format(
                                "Camera unavailable/uncertain — preserving vacancyStarted=%s, retrying in %ds.",
                                tracker.vacancyStarted, Math.max(0L, cameraRetrySeconds - sinceRetry));
                        log.info("[VACANCY] {}", retryMsg);
                        results.add(new AutomationDecisionResult(
                                "PIR_OCCUPANCY",
                                "OCCUPANCY",
                                "UNKNOWN_CAMERA",
                                AutomationDecisionStatus.INSUFFICIENT_DATA,
                                previousOccState,
                                "UNKNOWN_CAMERA",
                                retryMsg,
                                snapshot,
                                LocalDateTime.now(clock),
                                false
                        ));
                    } else {
                        tracker.verificationActive = true;
                        tracker.verificationExpiresAt = now.plusSeconds(10);
                        CameraPresenceResult cam = cameraPresenceProvider.checkPresence(classroomId);
                        tracker.lastCameraResult = cam != null ? cam : CameraPresenceResult.unavailable();
                        logCameraResultSummary(cam);

                        boolean fresh = cam != null
                                && cam.cameraConnected()
                                && cam.timestamp() != null
                                && Math.abs(Duration.between(cam.timestamp(), now).getSeconds()) <= cameraFreshnessSeconds;

                        String presenceStatus = (cam != null && cam.presenceStatus() != null)
                                ? cam.presenceStatus().trim().toUpperCase(Locale.ROOT)
                                : "CAMERA_UNAVAILABLE";

                        if (!fresh || "CAMERA_UNAVAILABLE".equals(presenceStatus) || "UNKNOWN".equals(presenceStatus)) {
                            // CRITICAL: NEVER overwrite tracker.vacancyStarted here! Keep original inactivity start intact.
                            tracker.state = OccupancyState.UNKNOWN_CAMERA;
                            tracker.lastCameraRetryAt = now;
                            tracker.consecutiveEmptyObservations = 0;
                            tracker.lastEmptyObservationTimestamp = null;
                            tracker.lastEmptyRequestId = null;
                            log.warn("[VACANCY] Camera {} after {}s inactivity (preserving original vacancyStarted={}); next retry in {}s. Final occupancy state: UNKNOWN_CAMERA",
                                    !fresh ? "unavailable/stale" : "uncertain",
                                    vacancyTimeoutSeconds, tracker.vacancyStarted, cameraRetrySeconds);
                            results.add(new AutomationDecisionResult(
                                    "PIR_OCCUPANCY",
                                    "OCCUPANCY",
                                    "UNKNOWN_CAMERA",
                                    AutomationDecisionStatus.INSUFFICIENT_DATA,
                                    previousOccState,
                                    "UNKNOWN_CAMERA",
                                    "Camera verification unavailable/uncertain — preserving safe device states.",
                                    snapshot,
                                    LocalDateTime.now(clock),
                                    false
                            ));
                        } else if (cam.humanPresent() || "HUMAN_PRESENT".equals(presenceStatus)) {
                            tracker.vacancyStarted = now;
                            tracker.lastCameraRetryAt = null;
                            tracker.consecutiveEmptyObservations = 0;
                            tracker.lastEmptyObservationTimestamp = null;
                            tracker.lastEmptyRequestId = null;
                            tracker.state = cam.knownPersonDetected()
                                    ? OccupancyState.OCCUPIED
                                    : OccupancyState.OCCUPIED_CAMERA_UNKNOWN;
                            log.info("[VACANCY] Timer reset reason: Camera detected human presence (known={}) | Final occupancy state: {}",
                                    cam.knownPersonDetected(), tracker.state);
                            results.add(new AutomationDecisionResult(
                                    "PIR_OCCUPANCY",
                                    "OCCUPANCY",
                                    tracker.state.name(),
                                    AutomationDecisionStatus.NO_ACTION_REQUIRED,
                                    previousOccState,
                                    tracker.state.name(),
                                    "Camera detected human presence — classroom occupied, vacancy timer reset.",
                                    snapshot,
                                    LocalDateTime.now(clock),
                                    false
                            ));
                        } else {
                            // Fresh valid EMPTY observation
                            boolean sameTimestamp = tracker.lastEmptyObservationTimestamp != null
                                    && cam.timestamp().equals(tracker.lastEmptyObservationTimestamp);
                            boolean sameRequestId = tracker.lastEmptyRequestId != null
                                    && cam.requestId() != null
                                    && !cam.requestId().isBlank()
                                    && cam.requestId().equals(tracker.lastEmptyRequestId);

                            boolean duplicate = sameTimestamp || sameRequestId;
                            if (!duplicate) {
                                tracker.lastEmptyObservationTimestamp = cam.timestamp();
                                tracker.lastEmptyRequestId = cam.requestId();
                                tracker.consecutiveEmptyObservations += 1;
                            }
                            log.info("[VACANCY] Empty observation count: {} | Duplicate observation: {}",
                                    tracker.consecutiveEmptyObservations, duplicate);

                            if (tracker.consecutiveEmptyObservations >= requiredEmptyObservations) {
                                tracker.state = OccupancyState.VACANT;
                                tracker.lastCameraRetryAt = null;
                                log.info("[VACANCY] Final occupancy state: VACANT (confirmed after {} distinct empty observations)",
                                        tracker.consecutiveEmptyObservations);
                                auditLogService.log("PIR_VACANT", "Classroom", classroomId,
                                        String.format("Classroom marked VACANT after %d seconds without motion and %d camera confirmations.",
                                                vacancyTimeoutSeconds, tracker.consecutiveEmptyObservations));
                            } else {
                                tracker.state = OccupancyState.VACANCY_PENDING;
                                tracker.lastCameraRetryAt = now;
                                log.info("[VACANCY] Final occupancy state: VACANCY_PENDING (awaiting second distinct empty observation in {}s)", cameraRetrySeconds);
                                results.add(new AutomationDecisionResult(
                                        "PIR_OCCUPANCY",
                                        "OCCUPANCY",
                                        "VACANCY_PENDING",
                                        AutomationDecisionStatus.NO_ACTION_REQUIRED,
                                        previousOccState,
                                        "VACANCY_PENDING",
                                        "First empty camera observation recorded — awaiting second distinct confirmation.",
                                        snapshot,
                                        LocalDateTime.now(clock),
                                        false
                                ));
                            }
                        }
                    }
                }
            }

            if (tracker.state == OccupancyState.VACANT) {
                boolean changed = false;
                if (!"OFF".equalsIgnoreCase(data.getFanStatus())) {
                    applyDeviceState(classroom, "FAN", "OFF",
                            "PIR vacancy: classroom vacant for " + vacancyTimeoutSeconds + "s, forcing FAN OFF.");
                    data.setFanStatus("OFF");
                    changed = true;
                }
                if (!"OFF".equalsIgnoreCase(data.getLightStatus())) {
                    applyDeviceState(classroom, "LIGHT", "OFF",
                            "PIR vacancy: classroom vacant for " + vacancyTimeoutSeconds + "s, forcing LIGHT OFF.");
                    data.setLightStatus("OFF");
                    changed = true;
                }
                if (changed) {
                    environmentDataRepository.save(data);
                }

                String vacantMsg = String.format(
                        "Classroom VACANT (no motion for ≥%d seconds). FAN and LIGHT forced OFF. Automation blocked.",
                        vacancyTimeoutSeconds);

                results.add(new AutomationDecisionResult(
                        "PIR_OCCUPANCY",
                        "FAN+LIGHT",
                        "OFF",
                        AutomationDecisionStatus.EXECUTION_SUCCESS,
                        previousOccState,
                        "OFF",
                        vacantMsg,
                        snapshot,
                        LocalDateTime.now(clock),
                        true
                ));

                log.info("[DEVICE] Desired fan: OFF | Desired light: OFF | Decision reason: Confirmed vacancy shutdown");
                // RETURN EARLY — temp/LDR automation is blocked while VACANT
                return results;
            }
        }

        // ── PRIORITY 4: Temperature-Based Fan Control ──────────────────────────
        // Reached when classroom is OCCUPIED, COUNTDOWN, VACANCY_PENDING, or UNKNOWN_CAMERA
        AutomationDecisionResult fanRes = evaluateFanPolicy(classroom, data, now, snapshot);
        results.add(fanRes);

        // ── PRIORITY 5: LDR-Based Light Control ───────────────────────────────
        AutomationDecisionResult lightRes = evaluateLightPolicy(classroom, data, now, snapshot);
        results.add(lightRes);

        log.info("[DEVICE] Desired fan: {} | Desired light: {} | Decision reason: {} / {}",
                data.getFanStatus() != null ? data.getFanStatus() : fanRes.newState(),
                data.getLightStatus() != null ? data.getLightStatus() : lightRes.newState(),
                fanRes.reason(), lightRes.reason());

        return results;
    }

    private OccupancyTracker reconstructTrackerFromPersistence(
            Classroom classroom, EnvironmentData currentData, Instant now) {
        OccupancyTracker tracker = new OccupancyTracker();
        try {
            List<EnvironmentData> history = environmentDataRepository.findByClassroomOrderByRecordedAtAsc(classroom);
            if (history == null || history.isEmpty()) {
                return tracker;
            }

            List<EnvironmentData> prior = new ArrayList<>();
            for (EnvironmentData d : history) {
                if (d == null || d.getRecordedAt() == null) continue;
                if (currentData.getId() != null && currentData.getId().equals(d.getId())) continue;
                Instant dInst = d.getRecordedAt().atZone(clock.getZone()).toInstant();
                if (!dInst.isAfter(now)) {
                    prior.add(d);
                }
            }
            if (prior.isEmpty()) {
                return tracker;
            }

            EnvironmentData lastDb = prior.get(prior.size() - 1);
            Instant lastDbInst = lastDb.getRecordedAt().atZone(clock.getZone()).toInstant();
            long ageSeconds = Duration.between(lastDbInst, now).getSeconds();

            if (ageSeconds > maxFreshnessSeconds) {
                log.info("[VACANCY] Persisted telemetry for classroom {} is stale ({}s > {}s); starting conservative fresh state.",
                        classroom.getRoomNumber(), ageSeconds, maxFreshnessSeconds);
                return tracker;
            }

            boolean lastDbMotion = Boolean.TRUE.equals(lastDb.getMotionDetected())
                    || "ACTIVE".equalsIgnoreCase(lastDb.getRoomState());
            if (lastDbMotion) {
                tracker.state = OccupancyState.OCCUPIED;
                tracker.firstMotionDetected = true;
                tracker.lastMotionState = true;
                tracker.verificationActive = false;
                tracker.verificationExpiresAt = null;
                return tracker;
            }

            // Walk backwards across fresh contiguous LOW records to find the original PIR HIGH->LOW timestamp
            Instant earliestLow = lastDbInst;
            Instant nextInst = lastDbInst;
            for (int i = prior.size() - 2; i >= 0; i--) {
                EnvironmentData prev = prior.get(i);
                Instant prevInst = prev.getRecordedAt().atZone(clock.getZone()).toInstant();
                boolean prevMotion = Boolean.TRUE.equals(prev.getMotionDetected())
                        || "ACTIVE".equalsIgnoreCase(prev.getRoomState());
                long gap = Duration.between(prevInst, nextInst).getSeconds();
                if (prevMotion || gap > maxFreshnessSeconds) {
                    break;
                }
                earliestLow = prevInst;
                nextInst = prevInst;
            }

            tracker.state = OccupancyState.COUNTDOWN;
            tracker.firstMotionDetected = true;
            tracker.vacancyStarted = earliestLow;
            tracker.lastMotionState = false;
            log.info("[VACANCY] Reconstructed inactivity timer after startup for classroom {}: started={}, elapsed={}s",
                    classroom.getRoomNumber(), earliestLow, Duration.between(earliestLow, now).getSeconds());
            return tracker;
        } catch (Exception e) {
            log.warn("[VACANCY] Could not reconstruct timer from persistence: {}", e.getMessage());
            return tracker;
        }
    }

    private void logCameraResultSummary(CameraPresenceResult cam) {
        if (cam == null) {
            log.info("[CAMERA] Observation timestamp: null | Freshness: UNAVAILABLE | Human present: UNKNOWN | Person count: 0 | Detection confidence: 0.0");
            return;
        }
        String freshness = (cam.cameraConnected() && cam.timestamp() != null
                && Math.abs(Duration.between(cam.timestamp(), clock.instant()).getSeconds()) <= cameraFreshnessSeconds)
                ? "FRESH"
                : "STALE_OR_UNAVAILABLE";
        log.info("[CAMERA] Observation timestamp: {} | Freshness: {} | Human present: {} | Person count: {} | Detection confidence: {}",
                cam.timestamp(), freshness,
                cam.presenceStatus() != null ? cam.presenceStatus() : (cam.humanPresent() ? "HUMAN_PRESENT" : "UNKNOWN"),
                cam.personCount(), cam.confidence());
    }

    // ── Policy: Temperature-Based Fan Control ─────────────────────────────────

    /**
     * Temp > 24.0°C → FAN ON; ≤ 24.0°C → FAN OFF.
     * Immediate — no cooldown (cooldownSeconds = 0 in config).
     * Teacher overrides block this policy.
     */
    private AutomationDecisionResult evaluateFanPolicy(
            Classroom classroom, EnvironmentData data, Instant now, Map<String, Object> snapshot) {

        String currentFanState = normalizeState(data.getFanStatus());

        // Check durable teacher override first so manual control works even if temp sensor is unavailable
        Optional<DeviceOverride> overrideOpt = deviceOverrideService.getActiveOverride(classroom, "FAN");
        if (overrideOpt.isPresent()) {
            DeviceOverride override = overrideOpt.get();
            String forcedState = normalizeState(override.getForcedState());
            if (!forcedState.equalsIgnoreCase(data.getFanStatus())) {
                data.setFanStatus(forcedState);
                environmentDataRepository.save(data);
            }
            return new AutomationDecisionResult(
                    "TEMPERATURE_FAN_CONTROL",
                    "FAN",
                    forcedState,
                    AutomationDecisionStatus.NO_ACTION_REQUIRED,
                    currentFanState,
                    forcedState,
                    String.format("Durable teacher override active: FAN forced %s until %s by %s (%s)",
                            forcedState, override.getExpiresAt(), override.getSetBy(), override.getReason()),
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            );
        }

        Double temp = data.getTemperature();

        if (temp == null || temp < -10.0 || temp > 60.0) {
            return new AutomationDecisionResult(
                    "TEMPERATURE_FAN_CONTROL",
                    "FAN",
                    "RETAIN",
                    AutomationDecisionStatus.INSUFFICIENT_DATA,
                    data.getFanStatus(),
                    data.getFanStatus(),
                    "Temperature reading is missing or out of plausible range (-10°C to 60°C)",
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            );
        }

        // Deterministic threshold: > 24.0 → ON; ≤ 24.0 → OFF
        String desiredFanState = (temp > temperatureThreshold) ? "ON" : "OFF";

        if (desiredFanState.equalsIgnoreCase(currentFanState)) {
            return new AutomationDecisionResult(
                    "TEMPERATURE_FAN_CONTROL",
                    "FAN",
                    desiredFanState,
                    AutomationDecisionStatus.NO_ACTION_REQUIRED,
                    currentFanState,
                    currentFanState,
                    String.format("Fan already in desired state (%s). Temp=%.1f°C (Threshold=%.1f°C).",
                            desiredFanState, temp, temperatureThreshold),
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            );
        }

        // Cooldown check (effectively disabled since cooldownSeconds=0, but kept for safety)
        String cooldownKey = classroom.getId() + "_FAN";
        Instant lastChange = lastStateChangeMap.get(cooldownKey);
        if (lastChange != null && cooldownSeconds > 0) {
            long elapsedSeconds = Duration.between(lastChange, now).getSeconds();
            if (elapsedSeconds < cooldownSeconds) {
                return new AutomationDecisionResult(
                        "TEMPERATURE_FAN_CONTROL",
                        "FAN",
                        desiredFanState,
                        AutomationDecisionStatus.COOLDOWN_ACTIVE,
                        currentFanState,
                        currentFanState,
                        String.format("Cooldown active for FAN (%d/%d seconds elapsed).", elapsedSeconds, cooldownSeconds),
                        snapshot,
                        LocalDateTime.now(clock),
                        false
                );
            }
        }

        boolean executed = applyDeviceState(classroom, "FAN", desiredFanState,
                String.format("Auto fan control: Temp=%.1f°C, Threshold=%.1f°C", temp, temperatureThreshold));

        if (executed) {
            lastStateChangeMap.put(cooldownKey, now);
            data.setFanStatus(desiredFanState);
            environmentDataRepository.save(data);
            auditLogService.log("AUTO_FAN_CONTROL", "Classroom", classroom.getId(),
                    String.format("Automatic fan control: set %s (Temp=%.1f°C, Threshold=%.1f°C)",
                            desiredFanState, temp, temperatureThreshold));
            return new AutomationDecisionResult(
                    "TEMPERATURE_FAN_CONTROL",
                    "FAN",
                    desiredFanState,
                    AutomationDecisionStatus.EXECUTION_SUCCESS,
                    currentFanState,
                    desiredFanState,
                    String.format("Successfully switched fan %s (Temp=%.1f°C)", desiredFanState, temp),
                    snapshot,
                    LocalDateTime.now(clock),
                    true
            );
        } else {
            return new AutomationDecisionResult(
                    "TEMPERATURE_FAN_CONTROL",
                    "FAN",
                    desiredFanState,
                    AutomationDecisionStatus.EXECUTION_FAILED,
                    currentFanState,
                    currentFanState,
                    "Failed to update fan state in database/hardware",
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            );
        }
    }

    // ── Policy: LDR-Based Light Control ───────────────────────────────────────

    /**
     * LDR ≤ 1700 → LIGHT ON; > 1700 → LIGHT OFF.
     * Immediate — no cooldown.
     * Teacher overrides block this policy.
     */
    private AutomationDecisionResult evaluateLightPolicy(
            Classroom classroom, EnvironmentData data, Instant now, Map<String, Object> snapshot) {

        Long classroomId = classroom.getId();
        String currentLightState = normalizeState(data.getLightStatus());

        // Check durable teacher override
        Optional<DeviceOverride> overrideOpt = deviceOverrideService.getActiveOverride(classroom, "LIGHT");
        if (overrideOpt.isPresent()) {
            DeviceOverride override = overrideOpt.get();
            String forcedState = normalizeState(override.getForcedState());
            if (!forcedState.equalsIgnoreCase(data.getLightStatus())) {
                data.setLightStatus(forcedState);
                environmentDataRepository.save(data);
            }
            return new AutomationDecisionResult(
                    "LIGHT_INTENSITY_CONTROL",
                    "LIGHT",
                    forcedState,
                    AutomationDecisionStatus.NO_ACTION_REQUIRED,
                    currentLightState,
                    forcedState,
                    String.format("Durable teacher override active: LIGHT forced %s until %s by %s (%s)",
                            forcedState, override.getExpiresAt(), override.getSetBy(), override.getReason()),
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            );
        }

        Double lightIntensity = resolveLightIntensity(data);
        if (lightIntensity == null || lightIntensity < 0.0) {
            return new AutomationDecisionResult(
                    "LIGHT_INTENSITY_CONTROL",
                    "LIGHT",
                    "RETAIN",
                    AutomationDecisionStatus.INSUFFICIENT_DATA,
                    currentLightState,
                    currentLightState,
                    "Light intensity sensor reading is missing or invalid",
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            );
        }

        // Deterministic threshold: ≤ 1700 → ON (dark); > 1700 → OFF (bright)
        String desiredLightState = (lightIntensity <= lightIntensityThreshold) ? "ON" : "OFF";

        if (desiredLightState.equalsIgnoreCase(currentLightState)) {
            return new AutomationDecisionResult(
                    "LIGHT_INTENSITY_CONTROL",
                    "LIGHT",
                    desiredLightState,
                    AutomationDecisionStatus.NO_ACTION_REQUIRED,
                    currentLightState,
                    currentLightState,
                    String.format("Light already in desired state (%s). Intensity=%.1f (Threshold=%.1f).",
                            desiredLightState, lightIntensity, lightIntensityThreshold),
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            );
        }

        // Cooldown check (effectively disabled since cooldownSeconds=0)
        String cooldownKey = classroomId + "_LIGHT";
        Instant lastChange = lastStateChangeMap.get(cooldownKey);
        if (lastChange != null && cooldownSeconds > 0) {
            long elapsedSeconds = Duration.between(lastChange, now).getSeconds();
            if (elapsedSeconds < cooldownSeconds) {
                return new AutomationDecisionResult(
                        "LIGHT_INTENSITY_CONTROL",
                        "LIGHT",
                        desiredLightState,
                        AutomationDecisionStatus.COOLDOWN_ACTIVE,
                        currentLightState,
                        currentLightState,
                        String.format("Cooldown active for LIGHT (%d/%d seconds elapsed).", elapsedSeconds, cooldownSeconds),
                        snapshot,
                        LocalDateTime.now(clock),
                        false
                );
            }
        }

        boolean executed = applyDeviceState(classroom, "LIGHT", desiredLightState,
                String.format("Auto light control: Intensity=%.1f, Threshold=%.1f", lightIntensity, lightIntensityThreshold));

        if (executed) {
            lastStateChangeMap.put(cooldownKey, now);
            data.setLightStatus(desiredLightState);
            environmentDataRepository.save(data);
            auditLogService.log("AUTO_LIGHT_CONTROL", "Classroom", classroomId,
                    String.format("Automatic light control: set %s (Intensity=%.1f, Threshold=%.1f)",
                            desiredLightState, lightIntensity, lightIntensityThreshold));
            return new AutomationDecisionResult(
                    "LIGHT_INTENSITY_CONTROL",
                    "LIGHT",
                    desiredLightState,
                    AutomationDecisionStatus.EXECUTION_SUCCESS,
                    currentLightState,
                    desiredLightState,
                    String.format("Successfully switched light %s (Intensity=%.1f)", desiredLightState, lightIntensity),
                    snapshot,
                    LocalDateTime.now(clock),
                    true
            );
        } else {
            return new AutomationDecisionResult(
                    "LIGHT_INTENSITY_CONTROL",
                    "LIGHT",
                    desiredLightState,
                    AutomationDecisionStatus.EXECUTION_FAILED,
                    currentLightState,
                    currentLightState,
                    "Failed to update light state in database/hardware",
                    snapshot,
                    LocalDateTime.now(clock),
                    false
            );
        }
    }

    // ── Device Command Execution ───────────────────────────────────────────────

    /**
     * Writes device state to DB and creates full command lifecycle record
     * (CREATED → DISPATCHED → ACKNOWLEDGED).
     * Physical relay actuation happens via the ESP32 reading the telemetry response.
     */
    private boolean applyDeviceState(Classroom classroom, String targetType, String action, String reason) {
        String commandUuid = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(clock);

        DeviceCommand cmd = DeviceCommand.builder()
                .commandId(commandUuid)
                .classroom(classroom)
                .targetType(targetType)
                .action(action)
                .issuedBy("AUTOMATION_ENGINE")
                .reason(reason)
                .status(DeviceCommand.CommandStatus.CREATED)
                .issuedAt(now)
                .build();

        try {
            cmd = deviceCommandRepository.save(cmd);
            cmd.setStatus(DeviceCommand.CommandStatus.DISPATCHED);
            cmd.setDispatchedAt(now);

            Device.DeviceStatus targetStatus = "ON".equalsIgnoreCase(action)
                    ? Device.DeviceStatus.ONLINE
                    : Device.DeviceStatus.OFFLINE;

            List<Device> devices = deviceRepository.findByClassroom(classroom);
            for (Device d : devices) {
                String name = d.getDeviceName() != null ? d.getDeviceName().toUpperCase(Locale.ROOT) : "";
                String type = d.getDeviceType() != null ? d.getDeviceType().name() : "";

                if (name.contains(targetType) || type.contains(targetType)) {
                    d.setStatus(targetStatus);
                    deviceRepository.save(d);
                }
            }

            cmd.setStatus(DeviceCommand.CommandStatus.ACKNOWLEDGED);
            cmd.setAcknowledgedAt(LocalDateTime.now(clock));
            deviceCommandRepository.save(cmd);
            return true;
        } catch (Exception e) {
            log.error("Error applying device state for {}: {}", targetType, e.getMessage(), e);
            cmd.setStatus(DeviceCommand.CommandStatus.FAILED);
            cmd.setErrorMessage(e.getMessage());
            deviceCommandRepository.save(cmd);
            return false;
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Double resolveLightIntensity(EnvironmentData data) {
        if (data.getLightLevel() != null) return data.getLightLevel();
        if (data.getLdrRaw() != null) return data.getLdrRaw().doubleValue();
        return null;
    }

    private String normalizeState(String state) {
        if (state == null || state.isBlank()) return "OFF";
        return state.trim().toUpperCase(Locale.ROOT);
    }

    private Map<String, Object> buildSnapshot(EnvironmentData data) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("temperature", data.getTemperature());
        map.put("lightLevel", data.getLightLevel());
        map.put("ldrRaw", data.getLdrRaw());
        map.put("motionDetected", data.getMotionDetected());
        map.put("roomState", data.getRoomState());
        map.put("fanStatus", data.getFanStatus());
        map.put("lightStatus", data.getLightStatus());
        map.put("gasLeak", data.getGasLeak());
        map.put("gasPpm", data.getGasPpm());
        return map;
    }

    /**
     * Resets all in-memory trackers. Used in tests and state resets.
     */
    public void resetTrackers() {
        lastStateChangeMap.clear();
        occupancyTrackerMap.clear();
    }
}

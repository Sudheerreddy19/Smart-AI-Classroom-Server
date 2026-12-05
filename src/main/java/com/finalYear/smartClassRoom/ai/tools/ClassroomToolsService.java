package com.finalYear.smartClassRoom.ai.tools;

import com.finalYear.smartClassRoom.config.KioskPrincipal;
import com.finalYear.smartClassRoom.entity.*;
import com.finalYear.smartClassRoom.repository.*;
import com.finalYear.smartClassRoom.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Server-side tools for Smart Classroom.
 * Each tool is a thin wrapper over existing repositories and services.
 * Strictly adheres to Free-Tier Privacy Rule: NEVER leaks individual student names,
 * marks, or personal attendance to external models.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ClassroomToolsService {

    private static final Set<String> SUPPORTED_TARGETS = Set.of("LIGHT", "FAN", "PROJECTOR", "ALL");

    private final EnvironmentDataRepository environmentDataRepository;
    private final DeviceRepository deviceRepository;
    private final ClassroomRepository classroomRepository;
    private final TimetableRepository timetableRepository;
    private final AttendanceSessionRepository attendanceSessionRepository;
    private final AuditLogService auditLogService;
    private final UserRepository userRepository;
    private final DeviceCommandRepository deviceCommandRepository;
    private final com.finalYear.smartClassRoom.service.DeviceOverrideService deviceOverrideService;

    @Autowired(required = false)
    @Setter
    private CommandDeliveryCoordinator deliveryCoordinator;

    @Value("${app.kiosk.ack-timeout-ms:6500}")
    @Setter
    private long ackTimeoutMs = 6500L;

    @Value("${app.kiosk.esp32-online-window-seconds:45}")
    @Setter
    private long esp32OnlineWindowSeconds = 45L;

    // ── 1. getCurrentSensorReadings ───────────────────────────────────────────
    @Transactional(readOnly = true)
    public Map<String, Object> getCurrentSensorReadings(Long classroomId) {
        Classroom classroom = resolveClassroom(classroomId);
        if (classroom == null) {
            return Map.of(
                    "status", "ERROR",
                    "message", "Classroom not found for ID: " + classroomId
            );
        }

        EnvironmentData latest = environmentDataRepository.findTopByClassroomOrderByRecordedAtDesc(classroom);
        if (latest == null) {
            return Map.of(
                    "status", "UNAVAILABLE",
                    "classroomId", classroom.getId(),
                    "roomNumber", classroom.getRoomNumber(),
                    "message", "No telemetry data recorded yet for " + classroom.getRoomNumber()
            );
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "AVAILABLE");
        data.put("classroomId", classroom.getId());
        data.put("roomNumber", classroom.getRoomNumber());
        data.put("temperatureC", latest.getTemperature());
        data.put("humidityPercent", latest.getHumidity());
        data.put("lightLevel", latest.getLightLevel());
        data.put("gasLeakDetected", Boolean.TRUE.equals(latest.getGasLeak()));
        data.put("motionDetected", Boolean.TRUE.equals(latest.getMotionDetected()));
        data.put("roomOccupancyState", latest.getRoomState() != null ? latest.getRoomState() : "UNKNOWN");
        data.put("fanStatus", latest.getFanStatus() != null ? latest.getFanStatus() : "OFF");
        data.put("lightStatus", latest.getLightStatus() != null ? latest.getLightStatus() : "OFF");
        data.put("recordedAt", latest.getRecordedAt() != null ? latest.getRecordedAt().toString() : "N/A");

        // Stale-data verification: >10 minutes marked as STALE
        boolean isStale = false;
        long ageMinutes = 0;
        if (latest.getRecordedAt() != null) {
            ageMinutes = java.time.Duration.between(latest.getRecordedAt(), LocalDateTime.now()).toMinutes();
            isStale = ageMinutes > 10;
        }
        data.put("isStale", isStale);
        data.put("ageMinutes", ageMinutes);
        data.put("freshness", isStale ? "STALE" : "FRESH");

        return data;
    }

    // ── 2. getDeviceStatus ────────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public Map<String, Object> getDeviceStatus(Long classroomId, String deviceId) {
        if (deviceId != null && !deviceId.isBlank()) {
            Optional<Device> deviceOpt = deviceRepository.findByDeviceId(deviceId);
            if (deviceOpt.isPresent()) {
                Device d = deviceOpt.get();
                return Map.of(
                        "status", "SUCCESS",
                        "deviceId", d.getDeviceId(),
                        "deviceName", d.getDeviceName(),
                        "deviceType", d.getDeviceType().name(),
                        "onlineStatus", d.getStatus().name(),
                        "roomNumber", d.getClassroom() != null ? d.getClassroom().getRoomNumber() : "Unassigned"
                );
            }
        }

        Classroom classroom = resolveClassroom(classroomId);
        List<Device> devices = (classroom != null)
                ? deviceRepository.findByClassroom(classroom)
                : deviceRepository.findAll();

        long onlineCount = devices.stream().filter(d -> d.getStatus() == Device.DeviceStatus.ONLINE).count();

        List<Map<String, Object>> deviceList = devices.stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("deviceId", d.getDeviceId());
            m.put("deviceName", d.getDeviceName());
            m.put("deviceType", d.getDeviceType().name());
            m.put("status", d.getStatus().name());
            m.put("lastSeen", d.getLastSeen() != null ? d.getLastSeen().toString() : "Never");
            return m;
        }).collect(Collectors.toList());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "SUCCESS");
        result.put("classroomId", classroom != null ? classroom.getId() : null);
        result.put("totalDevices", devices.size());
        result.put("onlineCount", onlineCount);
        result.put("offlineCount", devices.size() - onlineCount);
        result.put("devices", deviceList);

        return result;
    }

    // ── 3. getCurrentTimetable ────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public Map<String, Object> getCurrentTimetable(Long classroomId) {
        return getCurrentTimetable(classroomId, LocalDate.now(), LocalTime.now());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getCurrentTimetable(Long classroomId, LocalDate today, LocalTime now) {
        Classroom classroom = resolveClassroom(classroomId);
        if (classroom == null) {
            return Map.of("status", "ERROR", "message", "Classroom not found");
        }

        Timetable.DayOfWeek dayOfWeek = mapDayOfWeek(today.getDayOfWeek());

        List<Timetable> slots = (dayOfWeek != null)
                ? timetableRepository.findByClassroomAndDayOfWeek(classroom, dayOfWeek)
                : Collections.emptyList();

        Optional<Timetable> currentSlot = slots.stream()
                .filter(Timetable::isActive)
                .filter(t -> !now.isBefore(t.getStartTime()) && !now.isAfter(t.getEndTime()))
                .findFirst();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("roomNumber", classroom.getRoomNumber());
        result.put("dayOfWeek", dayOfWeek != null ? dayOfWeek.name() : "SUNDAY");
        result.put("currentTime", now.format(DateTimeFormatter.ofPattern("HH:mm")));

        if (currentSlot.isPresent()) {
            Timetable slot = currentSlot.get();
            result.put("status", "IN_SESSION");
            result.put("subject", slot.getSubject() != null ? slot.getSubject().getName() : "General Class");
            result.put("teacher", slot.getTeacher() != null ? slot.getTeacher().getUser().getFirstName() + " " + slot.getTeacher().getUser().getLastName() : "Faculty");
            result.put("startTime", slot.getStartTime().toString());
            result.put("endTime", slot.getEndTime().toString());

            // Check if teacher has initiated/conducted attendance session for this slot today
            List<AttendanceSession> todaySessions = attendanceSessionRepository.findByClassroom(classroom);
            boolean teacherPresent = todaySessions.stream().anyMatch(s ->
                    today.equals(s.getSessionDate()) &&
                    slot.getSubject() != null &&
                    slot.getSubject().equals(s.getSubject())
            );
            result.put("teacherPresent", teacherPresent);
            result.put("attendanceSessionActive", teacherPresent);
        } else {
            result.put("status", "NO_ACTIVE_CLASS");
            result.put("message", "No class is currently in session for " + classroom.getRoomNumber());

            // Check if there is a next class later today
            Optional<Timetable> nextSlot = slots.stream()
                    .filter(Timetable::isActive)
                    .filter(t -> t.getStartTime().isAfter(now))
                    .min(Comparator.comparing(Timetable::getStartTime));

            nextSlot.ifPresent(next -> {
                result.put("nextClassSubject", next.getSubject() != null ? next.getSubject().getName() : "Upcoming Class");
                result.put("nextClassStartsAt", next.getStartTime().toString());
            });
        }

        return result;
    }

    // ── 4. getUpcomingClasses ─────────────────────────────────────────────────
    @Transactional(readOnly = true)
    public Map<String, Object> getUpcomingClasses(Long classroomId, Integer limit) {
        return getUpcomingClasses(classroomId, limit, LocalDate.now(), LocalTime.now());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getUpcomingClasses(Long classroomId, Integer limit, LocalDate today, LocalTime now) {
        Classroom classroom = resolveClassroom(classroomId);
        if (classroom == null) {
            return Map.of("status", "ERROR", "message", "Classroom not found");
        }

        int max = (limit != null && limit > 0) ? limit : 5;
        Timetable.DayOfWeek dayOfWeek = mapDayOfWeek(today.getDayOfWeek());

        List<Timetable> slots = (dayOfWeek != null)
                ? timetableRepository.findByClassroomAndDayOfWeek(classroom, dayOfWeek)
                : Collections.emptyList();

        List<Map<String, Object>> upcoming = slots.stream()
                .filter(Timetable::isActive)
                .filter(t -> t.getStartTime().isAfter(now))
                .sorted(Comparator.comparing(Timetable::getStartTime))
                .limit(max)
                .map(t -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("subject", t.getSubject() != null ? t.getSubject().getName() : "Subject");
                    m.put("startTime", t.getStartTime().toString());
                    m.put("endTime", t.getEndTime().toString());
                    m.put("teacher", t.getTeacher() != null ? t.getTeacher().getUser().getFirstName() + " " + t.getTeacher().getUser().getLastName() : "Assigned Faculty");
                    return m;
                })
                .collect(Collectors.toList());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "SUCCESS");
        response.put("roomNumber", classroom.getRoomNumber());
        response.put("dayOfWeek", dayOfWeek != null ? dayOfWeek.name() : "SUNDAY");
        response.put("upcomingCount", upcoming.size());
        response.put("classes", upcoming);

        return response;
    }

    // ── 5. getAttendanceSummary (Aggregate Only - Privacy Compliant) ──────────
    @Transactional(readOnly = true)
    public Map<String, Object> getAttendanceSummary(Long classroomId, String dateStr) {
        LocalDate date = (dateStr != null && !dateStr.isBlank())
                ? LocalDate.parse(dateStr)
                : LocalDate.now();

        Classroom classroom = resolveClassroom(classroomId);

        List<AttendanceSession> sessions = (classroom != null)
                ? attendanceSessionRepository.findByClassroom(classroom)
                : attendanceSessionRepository.findBySessionDate(date);

        if (sessions.isEmpty()) {
            return Map.of(
                    "status", "NO_DATA",
                    "classroomId", classroom != null ? classroom.getId() : null,
                    "date", date.toString(),
                    "message", "No attendance sessions recorded for this date/classroom."
            );
        }

        int totalStudentsScheduled = 0;
        int totalPresent = 0;
        int totalSessions = sessions.size();

        for (AttendanceSession s : sessions) {
            if (s.getTotalStudents() != null) totalStudentsScheduled += s.getTotalStudents();
            if (s.getPresentCount() != null) totalPresent += s.getPresentCount();
        }

        int totalAbsent = Math.max(0, totalStudentsScheduled - totalPresent);
        double percentage = (totalStudentsScheduled > 0)
                ? (totalPresent * 100.0 / totalStudentsScheduled)
                : 0.0;

        String healthTone = (percentage >= 85.0) ? "OPTIMAL" : (percentage >= 70.0) ? "NORMAL" : "ATTENTION_NEEDED";

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("status", "SUCCESS");
        summary.put("date", date.toString());
        summary.put("classroom", classroom != null ? classroom.getRoomNumber() : "All Classrooms");
        summary.put("totalSessions", totalSessions);
        summary.put("totalStudentSlots", totalStudentsScheduled);
        summary.put("totalPresent", totalPresent);
        summary.put("totalAbsent", totalAbsent);
        summary.put("attendancePercentage", String.format(Locale.ROOT, "%.1f%%", percentage));
        summary.put("attendanceHealth", healthTone);
        summary.put("privacyNotice", "Aggregated only. No individual student identities are exposed.");

        return summary;
    }

    // ── 6. executeDeviceControl (RBAC / Kiosk Auth, Safety Checks, Confirmation & ESP32 Ack) ──
    @Transactional
    public Map<String, Object> executeDeviceControl(Long classroomId, String target, String action, boolean confirmed, User user) {
        return executeDeviceControlInternal(classroomId, target, action, confirmed, user, null, null);
    }

    @Transactional
    public Map<String, Object> executeDeviceControlForKiosk(
            Long classroomId, String target, String action, boolean confirmed, KioskPrincipal kiosk, String originalSpeech) {
        return executeDeviceControlInternal(classroomId, target, action, confirmed, null, kiosk, originalSpeech);
    }

    private Map<String, Object> executeDeviceControlInternal(
            Long classroomId,
            String target,
            String action,
            boolean confirmed,
            User user,
            KioskPrincipal kiosk,
            String originalSpeech) {

        String actorEmail;
        String actorRole;

        // A. Authorization Check: Kiosk (restricted) OR Staff User (TEACHER/HOD/ADMIN/SUPER_ADMIN)
        if (kiosk != null) {
            if (classroomId != null && !classroomId.equals(kiosk.getClassroomId())) {
                return Map.of(
                        "status", "FORBIDDEN",
                        "executed", false,
                        "verified", false,
                        "message", "Kiosk session is not authorized for classroom ID: " + classroomId
                );
            }
            if (target == null || !kiosk.isTargetAllowed(target)) {
                return Map.of(
                        "status", "FORBIDDEN",
                        "executed", false,
                        "verified", false,
                        "message", "Unsupported or restricted target for JARVIS kiosk mode. Allowed targets: LIGHT, FAN, ALL."
                );
            }
            actorEmail = "jarvis-kiosk@" + kiosk.getClientId();
            actorRole = "KIOSK";
            if (classroomId == null) {
                classroomId = kiosk.getClassroomId();
            }
        } else {
            if (user == null || user.getRole() == User.Role.STUDENT) {
                return Map.of(
                        "status", "FORBIDDEN",
                        "executed", false,
                        "verified", false,
                        "message", "You don't have permission to control classroom devices. Only teachers and administrators can perform this action."
                );
            }
            actorEmail = user.getEmail();
            actorRole = user.getRole().name();
        }

        // B. Strict Target & Action Validation
        String rawTarget = (target != null) ? target.trim().toUpperCase(Locale.ROOT) : "";
        String targetNorm = normalizeTarget(rawTarget);
        String actionNorm = (action != null) ? action.trim().toUpperCase(Locale.ROOT) : "";

        if (!"ON".equals(actionNorm) && !"OFF".equals(actionNorm)) {
            return Map.of(
                    "status", "UNSUPPORTED_OPERATION",
                    "executed", false,
                    "verified", false,
                    "message", "Unsupported device action '" + action + "'. Supported actions: ON, OFF."
            );
        }

        boolean isKnownDeviceId = kiosk == null && !rawTarget.isBlank() && deviceRepository.findByDeviceId(target.trim()).isPresent();
        if (!SUPPORTED_TARGETS.contains(targetNorm) && !isKnownDeviceId) {
            return Map.of(
                    "status", "UNSUPPORTED_OPERATION",
                    "executed", false,
                    "verified", false,
                    "message", "Unsupported device target '" + target + "'. Supported targets: LIGHT, FAN, PROJECTOR, ALL."
            );
        }

        Classroom classroom = resolveClassroom(classroomId);
        if (classroom == null) {
            return Map.of(
                    "status", "ERROR",
                    "executed", false,
                    "verified", false,
                    "message", "Classroom not found for ID: " + classroomId
            );
        }

        EnvironmentData latest = environmentDataRepository.findTopByClassroomOrderByRecordedAtDesc(classroom);

        // C. Safety Checks (Priority 1: Gas Emergency Protection)
        boolean gasEmergency = latest != null && (
                Boolean.TRUE.equals(latest.getGasLeak())
                || (latest.getGasPpm() != null && latest.getGasPpm() >= 400.0)
        );
        if (gasEmergency) {
            auditLogService.log("SAFETY_EMERGENCY_BLOCK", "Classroom", classroom.getId(),
                    String.format("Blocked %s %s %s due to active gas emergency.", actorEmail, targetNorm, actionNorm));
            return Map.of(
                    "status", "BLOCKED_SAFETY",
                    "executed", false,
                    "verified", false,
                    "verificationStatus", "GAS_EMERGENCY_BLOCKED",
                    "classroomId", classroom.getId(),
                    "roomNumber", classroom.getRoomNumber(),
                    "message", "SAFETY INTERLOCK: Gas emergency detected in " + classroom.getRoomNumber() + ". Relay switching is blocked to prevent electrical arcing."
            );
        }

        List<String> safetyWarnings = new ArrayList<>();

        if ("OFF".equals(actionNorm)) {
            // Safety Check 1: Motion detected in last 5 minutes when turning off lights or all power
            if ("LIGHT".equals(targetNorm) || "ALL".equals(targetNorm)) {
                LocalDateTime fiveMinutesAgo = LocalDateTime.now().minusMinutes(5);
                boolean recentMotion = latest != null && (
                        (latest.getRecordedAt() != null && latest.getRecordedAt().isAfter(fiveMinutesAgo) && Boolean.TRUE.equals(latest.getMotionDetected()))
                        || "ACTIVE".equalsIgnoreCase(latest.getRoomState())
                        || "OCCUPIED".equalsIgnoreCase(latest.getRoomState())
                );
                if (recentMotion) {
                    safetyWarnings.add("Safety warning: Motion was detected in the classroom within the last 5 minutes. Students or staff may still be present inside.");
                }
            }

            // Safety Check 2: Projector turned off during an active timetable class
            if ("PROJECTOR".equals(targetNorm) || "ALL".equals(targetNorm)) {
                Map<String, Object> tt = getCurrentTimetable(classroom.getId());
                if ("IN_SESSION".equals(tt.get("status"))) {
                    safetyWarnings.add(String.format(
                            "Safety warning: Class '%s' taught by %s is currently in session until %s. Turning off the %s may disrupt instruction.",
                            tt.get("subject"), tt.get("teacher"), tt.get("endTime"), targetNorm.toLowerCase()
                    ));
                }
            }
        }

        // D. Confirmation Step: preserve preview confirmation for unconfirmed direct staff requests
        if (!confirmed && kiosk == null) {
            String previewMsg = String.format("Are you sure you want to turn %s %s in %s?",
                    actionNorm, targetNorm, classroom.getRoomNumber());

            Map<String, Object> preview = new LinkedHashMap<>();
            preview.put("status", "CONFIRMATION_REQUIRED");
            preview.put("requiresConfirmation", true);
            preview.put("previewMessage", previewMsg);
            preview.put("safetyWarnings", safetyWarnings);
            preview.put("target", targetNorm);
            preview.put("action", actionNorm);
            preview.put("classroomId", classroom.getId());
            preview.put("roomNumber", classroom.getRoomNumber());
            return preview;
        }

        List<Device> classroomDevices = deviceRepository.findByClassroom(classroom);
        boolean isRelayTarget = "LIGHT".equals(targetNorm) || "FAN".equals(targetNorm) || "ALL".equals(targetNorm);
        boolean esp32Online = isEsp32Online(classroom.getId(), latest, classroomDevices);

        String commandUuid = "cmd-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 6);
        LocalDateTime now = LocalDateTime.now();

        // E. Offline hardware guard for ESP32-controlled classroom relays
        if (isRelayTarget && deliveryCoordinator != null && !esp32Online) {
            DeviceCommand failedCmd = DeviceCommand.builder()
                    .commandId(commandUuid)
                    .classroom(classroom)
                    .targetType(targetNorm)
                    .action(actionNorm)
                    .issuedBy(actorEmail)
                    .reason("ESP32 offline: " + (originalSpeech != null ? originalSpeech : targetNorm + " -> " + actionNorm))
                    .status(DeviceCommand.CommandStatus.FAILED)
                    .errorMessage("ESP32 hardware offline (no recent telemetry)")
                    .issuedAt(now)
                    .build();
            deviceCommandRepository.save(failedCmd);
            auditLogService.log("AI_DEVICE_CONTROL_OFFLINE", "Classroom", classroom.getId(),
                    String.format("User %s (%s) attempted %s %s in %s, but ESP32 is offline.",
                            actorEmail, actorRole, targetNorm, actionNorm, classroom.getRoomNumber()));

            Map<String, Object> offlineResp = new LinkedHashMap<>();
            offlineResp.put("status", "DEVICE_OFFLINE");
            offlineResp.put("executed", false);
            offlineResp.put("verified", false);
            offlineResp.put("verificationStatus", "DEVICE_OFFLINE");
            offlineResp.put("commandId", commandUuid);
            offlineResp.put("commandStatus", DeviceCommand.CommandStatus.FAILED.name());
            offlineResp.put("target", targetNorm);
            offlineResp.put("action", actionNorm);
            offlineResp.put("classroomId", classroom.getId());
            offlineResp.put("roomNumber", classroom.getRoomNumber());
            offlineResp.put("message", String.format(
                    "Classroom ESP32 hardware is currently offline (no recent telemetry). Could not turn %s %s in %s.",
                    actionNorm, targetNorm, classroom.getRoomNumber()));
            return offlineResp;
        }

        // F. Enqueue Command & Wait for Genuine Hardware Execution/Acknowledgment when ESP32 is live
        DeviceCommand cmd = DeviceCommand.builder()
                .commandId(commandUuid)
                .classroom(classroom)
                .targetType(targetNorm)
                .action(actionNorm)
                .issuedBy(actorEmail)
                .reason(String.format("%s control: %s -> %s", actorRole, targetNorm, actionNorm))
                .status(isRelayTarget && deliveryCoordinator != null
                        ? DeviceCommand.CommandStatus.CREATED
                        : DeviceCommand.CommandStatus.ACKNOWLEDGED)
                .issuedAt(now)
                .dispatchedAt(now)
                .build();
        deviceCommandRepository.save(cmd);

        DeviceOverride override = deviceOverrideService.setOverride(
                classroom, targetNorm, actionNorm, actorEmail,
                kiosk != null ? "JARVIS Kiosk voice/chat command" : "Manual control via JARVIS tools", 60);

        if (isRelayTarget && deliveryCoordinator != null) {
            Map<String, Object> esp32Payload = new LinkedHashMap<>();
            esp32Payload.put("commandId", commandUuid);
            esp32Payload.put("classroomId", classroom.getId());
            esp32Payload.put("originalSpeech", originalSpeech != null ? originalSpeech : ("Turn " + actionNorm.toLowerCase() + " " + targetNorm.toLowerCase()));
            esp32Payload.put("device", targetNorm);
            esp32Payload.put("action", actionNorm);
            esp32Payload.put("authorization", actorRole);
            esp32Payload.put("executionStatus", "QUEUED");
            esp32Payload.put("timestamp", java.time.Instant.now().toString());
            deliveryCoordinator.queueCommand(classroom.getId(), esp32Payload);

            CommandDeliveryCoordinator.AckResult ack =
                    deliveryCoordinator.awaitAck(commandUuid, Duration.ofMillis(ackTimeoutMs));

            if (ack == null) {
                cmd.setStatus(DeviceCommand.CommandStatus.EXPIRED);
                cmd.setErrorMessage("ESP32 acknowledgment timed out");
                deviceCommandRepository.save(cmd);
                deliveryCoordinator.clearQueuedCommand(classroom.getId(), commandUuid, "EXPIRED");
                if (override != null && override.getId() != null) {
                    deviceOverrideService.clearOverride(override.getId());
                }
                auditLogService.log("AI_DEVICE_CONTROL_TIMEOUT", "Classroom", classroom.getId(),
                        String.format("Command %s (%s -> %s) timed out waiting for ESP32 acknowledgment.",
                                commandUuid, targetNorm, actionNorm));

                Map<String, Object> timeoutResp = new LinkedHashMap<>();
                timeoutResp.put("status", "UNVERIFIED");
                timeoutResp.put("executed", false);
                timeoutResp.put("verified", false);
                timeoutResp.put("verificationStatus", "TIMEOUT");
                timeoutResp.put("commandId", commandUuid);
                timeoutResp.put("commandStatus", DeviceCommand.CommandStatus.EXPIRED.name());
                timeoutResp.put("target", targetNorm);
                timeoutResp.put("action", actionNorm);
                timeoutResp.put("classroomId", classroom.getId());
                timeoutResp.put("roomNumber", classroom.getRoomNumber());
                timeoutResp.put("message", String.format(
                        "Command timed out: ESP32 in %s did not acknowledge turning %s %s.",
                        classroom.getRoomNumber(), actionNorm, targetNorm));
                return timeoutResp;
            }

            if (ack.gasEmergency() || !ack.verified()) {
                cmd.setStatus(DeviceCommand.CommandStatus.FAILED);
                cmd.setErrorMessage(ack.gasEmergency() ? "Gas emergency blocked relay on ESP32" : "ESP32 GPIO verification failed");
                deviceCommandRepository.save(cmd);
                if (override != null && override.getId() != null) {
                    deviceOverrideService.clearOverride(override.getId());
                }
                Map<String, Object> failResp = new LinkedHashMap<>();
                failResp.put("status", ack.gasEmergency() ? "BLOCKED_SAFETY" : "FAILED");
                failResp.put("executed", false);
                failResp.put("verified", false);
                failResp.put("verificationStatus", ack.gasEmergency() ? "GAS_EMERGENCY_BLOCKED" : "GPIO_VERIFICATION_FAILED");
                failResp.put("commandId", commandUuid);
                failResp.put("commandStatus", DeviceCommand.CommandStatus.FAILED.name());
                failResp.put("target", targetNorm);
                failResp.put("action", actionNorm);
                failResp.put("classroomId", classroom.getId());
                failResp.put("roomNumber", classroom.getRoomNumber());
                failResp.put("message", ack.gasEmergency()
                        ? "ESP32 blocked relay update due to local gas emergency."
                        : "ESP32 reported GPIO verification failure for " + targetNorm + ".");
                return failResp;
            }

            cmd.setStatus(DeviceCommand.CommandStatus.VERIFIED);
            cmd.setAcknowledgedAt(LocalDateTime.now());
            cmd.setVerifiedAt(LocalDateTime.now());
            deviceCommandRepository.save(cmd);
        }

        // G. Apply DB Device & EnvironmentData updates for confirmed / verified execution
        Device.DeviceStatus targetStatus = "ON".equals(actionNorm) ? Device.DeviceStatus.ONLINE : Device.DeviceStatus.OFFLINE;
        String previousState = "OFF";
        int affectedCount = 0;

        if ("ALL".equals(targetNorm)) {
            for (Device d : classroomDevices) {
                previousState = d.getStatus().name();
                d.setStatus(targetStatus);
                deviceRepository.save(d);
                affectedCount++;
            }
        } else if ("PROJECTOR".equals(targetNorm)) {
            for (Device d : classroomDevices) {
                if (d.getDeviceType() == Device.DeviceType.PROJECTOR || d.getDeviceName().toLowerCase().contains("projector")) {
                    previousState = d.getStatus().name();
                    d.setStatus(targetStatus);
                    deviceRepository.save(d);
                    affectedCount++;
                }
            }
        } else {
            Optional<Device> specific = deviceRepository.findByDeviceId(target != null ? target.trim() : "");
            if (specific.isPresent()) {
                Device d = specific.get();
                previousState = d.getStatus().name();
                d.setStatus(targetStatus);
                deviceRepository.save(d);
                affectedCount++;
            } else {
                for (Device d : classroomDevices) {
                    if (d.getDeviceName().toUpperCase().contains(targetNorm) || d.getDeviceType().name().contains(targetNorm)) {
                        previousState = d.getStatus().name();
                        d.setStatus(targetStatus);
                        deviceRepository.save(d);
                        affectedCount++;
                    }
                }
            }
        }

        if (latest != null) {
            if ("LIGHT".equals(targetNorm) || "ALL".equals(targetNorm)) {
                latest.setLightStatus(actionNorm);
            }
            if ("FAN".equals(targetNorm) || "ALL".equals(targetNorm)) {
                latest.setFanStatus(actionNorm);
            }
            environmentDataRepository.save(latest);
        }

        if (!isRelayTarget || deliveryCoordinator == null) {
            cmd.setStatus(affectedCount > 0 ? DeviceCommand.CommandStatus.ACKNOWLEDGED : DeviceCommand.CommandStatus.FAILED);
            cmd.setAcknowledgedAt(affectedCount > 0 ? LocalDateTime.now() : null);
            deviceCommandRepository.save(cmd);
        }

        String auditDetails = String.format(
                "User %s (%s) set %s to %s in %s. Devices affected: %d. Command: %s. Status: %s. Override until: %s.",
                actorEmail, actorRole, targetNorm, actionNorm, classroom.getRoomNumber(),
                affectedCount, commandUuid, cmd.getStatus(),
                override != null ? override.getExpiresAt() : "N/A");
        auditLogService.log("AI_DEVICE_CONTROL", "Classroom", classroom.getId(), auditDetails);

        boolean hardwareVerified = (isRelayTarget && deliveryCoordinator != null)
                ? cmd.getStatus() == DeviceCommand.CommandStatus.VERIFIED
                : affectedCount > 0;
        String verificationStatus = (isRelayTarget && deliveryCoordinator != null)
                ? DeviceCommand.CommandStatus.VERIFIED.name()
                : (affectedCount > 0 ? DeviceCommand.CommandStatus.ACKNOWLEDGED.name() : "NO_DEVICES_MATCHED");

        Map<String, Object> success = new LinkedHashMap<>();
        success.put("status", "SUCCESS");
        success.put("executed", true);
        success.put("verified", hardwareVerified);
        success.put("verificationStatus", verificationStatus);
        success.put("commandId", commandUuid);
        success.put("commandStatus", cmd.getStatus().name());
        success.put("overrideActive", override != null);
        if (override != null && override.getExpiresAt() != null) {
            success.put("overrideExpiresAt", override.getExpiresAt().toString());
        }
        success.put("message", (isRelayTarget && deliveryCoordinator != null)
                ? String.format("Verified: %s in %s turned %s and acknowledged by ESP32.",
                        targetNorm, classroom.getRoomNumber(), actionNorm)
                : String.format("Successfully turned %s %s in %s%s.",
                        actionNorm, targetNorm, classroom.getRoomNumber(),
                        override != null ? " (Override active until " + override.getExpiresAt().toLocalTime() + ")" : ""));
        success.put("target", targetNorm);
        success.put("action", actionNorm);
        success.put("classroomId", classroom.getId());
        success.put("roomNumber", classroom.getRoomNumber());
        success.put("affectedDevices", affectedCount);
        success.put("previousState", previousState);
        success.put("newState", actionNorm);
        success.put("safetyWarnings", safetyWarnings);
        success.put("timestamp", now.toString());

        return success;
    }

    private String normalizeTarget(String rawTarget) {
        if ("LIGHTS".equals(rawTarget)) return "LIGHT";
        if ("FANS".equals(rawTarget)) return "FAN";
        if ("POWER".equals(rawTarget)) return "ALL";
        return rawTarget;
    }

    private boolean isEsp32Online(Long classroomId, EnvironmentData latest, List<Device> classroomDevices) {
        if (deliveryCoordinator != null && deliveryCoordinator.isEsp32Online(classroomId, esp32OnlineWindowSeconds)) {
            return true;
        }
        LocalDateTime now = LocalDateTime.now();
        if (latest != null && latest.getRecordedAt() != null) {
            long ageSec = Math.abs(Duration.between(latest.getRecordedAt(), now).getSeconds());
            if (ageSec <= esp32OnlineWindowSeconds) {
                return true;
            }
        }
        if (classroomDevices != null) {
            for (Device d : classroomDevices) {
                if (d.getDeviceType() == Device.DeviceType.ESP32 && d.getStatus() == Device.DeviceStatus.ONLINE) {
                    LocalDateTime seen = d.getLastHeartbeat() != null ? d.getLastHeartbeat() : d.getLastSeen();
                    if (seen != null && Math.abs(Duration.between(seen, now).getSeconds()) <= esp32OnlineWindowSeconds) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────
    public Classroom resolveClassroom(Long classroomId) {
        if (classroomId != null) {
            return classroomRepository.findById(classroomId).orElse(null);
        }
        List<Classroom> active = classroomRepository.findByActiveTrue();
        if (!active.isEmpty()) return active.get(0);
        List<Classroom> all = classroomRepository.findAll();
        return all.isEmpty() ? null : all.get(0);
    }

    private Timetable.DayOfWeek mapDayOfWeek(java.time.DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> Timetable.DayOfWeek.MONDAY;
            case TUESDAY -> Timetable.DayOfWeek.TUESDAY;
            case WEDNESDAY -> Timetable.DayOfWeek.WEDNESDAY;
            case THURSDAY -> Timetable.DayOfWeek.THURSDAY;
            case FRIDAY -> Timetable.DayOfWeek.FRIDAY;
            case SATURDAY -> Timetable.DayOfWeek.SATURDAY;
            case SUNDAY -> null;
        };
    }
}

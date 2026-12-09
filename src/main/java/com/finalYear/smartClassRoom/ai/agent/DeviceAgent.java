package com.finalYear.smartClassRoom.ai.agent;

import com.finalYear.smartClassRoom.ai.model.AgentRequest;
import com.finalYear.smartClassRoom.ai.model.AgentResponse;
import com.finalYear.smartClassRoom.ai.tools.ClassroomToolsService;
import com.finalYear.smartClassRoom.entity.User;
import com.finalYear.smartClassRoom.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class DeviceAgent extends BaseAgent {

    private final ClassroomToolsService toolsService;
    private final UserRepository userRepository;

    private static final Map<Long, Map<String, Object>> LATEST_COMMANDS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, PendingCommand> PENDING_CONFIRMATIONS = new java.util.concurrent.ConcurrentHashMap<>();

    private record PendingCommand(Long classroomId, String target, String action) {}

    public static Map<String, Object> getLatestCommand(Long classroomId) {
        return classroomId != null ? LATEST_COMMANDS.get(classroomId) : null;
    }

    public boolean hasPendingConfirmation(Long userId, Long classroomId) {
        return PENDING_CONFIRMATIONS.containsKey(pendingKey(userId, classroomId));
    }

    private String pendingKey(Long userId, Long classroomId) {
        return (userId != null ? "u_" + userId : "kiosk") + ":" + (classroomId != null ? classroomId : 1L);
    }

    @Override
    public AgentResponse handle(AgentRequest request) {
        String prompt = request.getPrompt() != null ? request.getPrompt().toLowerCase(Locale.ROOT).trim() : "";
        User.Role role = request.getRole();
        Long classroomId = request.getClassroomId();
        String pKey = pendingKey(request.getUserId(), classroomId);

        if (isCancelReply(prompt)) {
            PENDING_CONFIRMATIONS.remove(pKey);
            return AgentResponse.builder()
                    .answer("Command cancelled.")
                    .agentName(agentName())
                    .build();
        }

        // Follow-up confirmation reply ("Confirm", "Yes", "Proceed")
        PendingCommand pending = isConfirmationReply(prompt) ? PENDING_CONFIRMATIONS.remove(pKey) : null;

        // 1. Control Action Intent (turn on/off, switch on/off, power, or confirmed pending command)
        if (pending != null || isControlIntent(prompt)) {
            // RBAC Check for Students
            if (role == User.Role.STUDENT) {
                return AgentResponse.builder()
                        .answer("You don't have permission to control classroom devices. Only teachers and administrators can perform this action.")
                        .agentName(agentName())
                        .build();
            }

            if (role == null && !request.isKioskAuthorized()) {
                return AgentResponse.builder()
                        .answer("Unauthorized: Classroom device control requires an active JARVIS kiosk session or staff login.")
                        .agentName(agentName())
                        .data(Map.of("status", "FORBIDDEN", "executed", false, "verified", false))
                        .build();
            }

            String target = pending != null ? pending.target() : extractTarget(prompt);
            String action = pending != null ? pending.action() : extractAction(prompt);
            Long effectiveClassroomId = pending != null ? pending.classroomId() : classroomId;

            Map<String, Object> result;
            if (role == null) {
                com.finalYear.smartClassRoom.config.KioskPrincipal kiosk =
                        new com.finalYear.smartClassRoom.config.KioskPrincipal(
                                effectiveClassroomId,
                                "jarvis-chat",
                                com.finalYear.smartClassRoom.config.KioskPrincipal.SUPPORTED_KIOSK_TARGETS);
                result = toolsService.executeDeviceControlForKiosk(
                        effectiveClassroomId, target, action, true, kiosk, request.getPrompt());
            } else {
                User user = null;
                if (request.getUserId() != null) {
                    user = userRepository.findById(request.getUserId()).orElse(null);
                }
                if (user == null) {
                    user = User.builder().email("staff@smartclass.edu").role(role).build();
                }

                // Authenticated staff projector commands preserve confirmation prompt unless confirmed.
                boolean explicitConfirm = pending != null
                        || hasWord(prompt, "confirm") || hasWord(prompt, "proceed") || hasWord(prompt, "yes");
                boolean isConfirmed = !"PROJECTOR".equals(target) || explicitConfirm;

                result = toolsService.executeDeviceControl(
                        effectiveClassroomId, target, action, isConfirmed, user);
            }

            if ("CONFIRMATION_REQUIRED".equals(result.get("status"))) {
                PENDING_CONFIRMATIONS.put(pKey, new PendingCommand(effectiveClassroomId, target, action));
                @SuppressWarnings("unchecked")
                List<String> warnings = (List<String>) result.get("safetyWarnings");
                StringBuilder sb = new StringBuilder();
                sb.append(result.get("previewMessage")).append("\n\n");
                if (warnings != null && !warnings.isEmpty()) {
                    for (String w : warnings) {
                        sb.append("⚠️ ").append(w).append("\n");
                    }
                    sb.append("\n");
                }
                sb.append("Please reply with 'Confirm' to execute this action.");

                return AgentResponse.builder()
                        .answer(sb.toString())
                        .agentName(agentName())
                        .data(result)
                        .followUpQuestions(List.of("Confirm " + action + " " + target, "Cancel command"))
                        .build();
            }

            if ("SUCCESS".equals(result.get("status"))) {
                Long cid = effectiveClassroomId != null ? effectiveClassroomId : 1L;
                String cmdId = result.get("commandId") != null
                        ? String.valueOf(result.get("commandId"))
                        : "cmd-" + System.currentTimeMillis();
                LATEST_COMMANDS.put(cid, Map.ofEntries(
                        Map.entry("commandId", cmdId),
                        Map.entry("classroomId", cid),
                        Map.entry("originalSpeech", request.getPrompt() != null ? request.getPrompt() : ""),
                        Map.entry("transcript", request.getPrompt() != null ? request.getPrompt() : ""),
                        Map.entry("device", target),
                        Map.entry("action", action),
                        Map.entry("structuredAction", target + "_" + action),
                        Map.entry("source", role != null ? "DASHBOARD" : "JARVIS"),
                        Map.entry("reason", result.get("message") != null ? String.valueOf(result.get("message")) : ""),
                        Map.entry("authorization", role != null ? role.name() : "KIOSK"),
                        Map.entry("executionStatus", result.get("verificationStatus") != null
                                ? String.valueOf(result.get("verificationStatus"))
                                : "VERIFIED"),
                        Map.entry("timestamp", java.time.Instant.now().toString())
                ));
                return AgentResponse.builder()
                        .answer((String) result.get("message"))
                        .agentName(agentName())
                        .data(result)
                        .build();
            }

            return AgentResponse.builder()
                    .answer((String) result.get("message"))
                    .agentName(agentName())
                    .data(result)
                    .build();
        }

        // 2. Sensor / Telemetry / Occupancy / Why Query Intent
        if (isSensorQuery(prompt) || prompt.contains("anyone") || prompt.contains("empty")
                || prompt.contains("why") || prompt.contains("happening")
                || prompt.contains("camera") || prompt.contains("working")
                || prompt.contains("fan") || prompt.contains("light")) {
            Map<String, Object> sensors = toolsService.getCurrentSensorReadings(classroomId);
            if ("AVAILABLE".equals(sensors.get("status"))) {
                String telemetryText = String.format(
                        "Live classroom telemetry for %s:\n" +
                                "• Temperature: %.1f°C\n" +
                                "• Humidity: %.1f%%\n" +
                                "• Light Level: %.1f lux (Lights: %s)\n" +
                                "• Fans: %s\n" +
                                "• Room Status: %s (Motion: %s)\n" +
                                "• Gas Safety: %s",
                        sensors.get("roomNumber"),
                        sensors.get("temperatureC"),
                        sensors.get("humidityPercent"),
                        sensors.get("lightLevel"),
                        sensors.get("lightStatus"),
                        sensors.get("fanStatus"),
                        sensors.get("roomOccupancyState"),
                        Boolean.TRUE.equals(sensors.get("motionDetected")) ? "Detected" : "None",
                        Boolean.TRUE.equals(sensors.get("gasLeakDetected")) ? "ALERT - Gas Leak Detected!" : "Normal"
                );

                return AgentResponse.builder()
                        .answer(telemetryText)
                        .agentName(agentName())
                        .data(sensors)
                        .build();
            } else {
                return AgentResponse.builder()
                        .answer((String) sensors.get("message"))
                        .agentName(agentName())
                        .data(sensors)
                        .build();
            }
        }

        // 3. Default: Device Status Query
        Map<String, Object> devStatus = toolsService.getDeviceStatus(classroomId, null);
        String statusText = String.format(
                "Classroom Device Summary:\n" +
                        "• Total Devices: %s\n" +
                        "• Online: %s\n" +
                        "• Offline: %s\n\n" +
                        "Visit the Devices tab to inspect individual device telemetry or toggle controls.",
                devStatus.get("totalDevices"),
                devStatus.get("onlineCount"),
                devStatus.get("offlineCount")
        );

        return AgentResponse.builder()
                .answer(statusText)
                .agentName(agentName())
                .data(devStatus)
                .build();
    }

    private boolean isControlIntent(String p) {
        if (p.contains("turn on") || p.contains("turn off")
                || p.contains("switch on") || p.contains("switch off")
                || p.contains("power on") || p.contains("power off")
                || p.contains("shut down") || p.contains("start projector")) {
            return true;
        }
        boolean hasDevice = p.contains("light") || p.contains("fan") || p.contains("projector")
                || p.contains("devices") || hasWord(p, "all") || p.contains("everything");
        boolean hasVerb = p.contains("turn") || p.contains("switch") || p.contains("power")
                || hasWord(p, "down") || hasWord(p, "stop") || hasWord(p, "start")
                || hasWord(p, "close") || hasWord(p, "open");
        boolean hasStateWord = hasWord(p, "on") || hasWord(p, "off")
                || hasWord(p, "down") || hasWord(p, "stop") || hasWord(p, "start")
                || hasWord(p, "close") || hasWord(p, "open");
        if (hasDevice && hasVerb && hasStateWord) {
            return true;
        }
        boolean isQuestion = p.startsWith("is ") || p.startsWith("are ") || p.startsWith("what")
                || p.startsWith("why") || p.startsWith("how") || p.contains("status") || p.contains("?");
        boolean hasWhisperOff = hasWord(p, "of") && (p.startsWith("of ") || p.contains(" of the "));
        return !isQuestion && hasDevice && (hasStateWord || hasWhisperOff);
    }

    private boolean isConfirmationReply(String p) {
        return hasWord(p, "confirm") || hasWord(p, "yes") || hasWord(p, "proceed");
    }

    private boolean isCancelReply(String p) {
        return p.equals("cancel") || p.equals("cancel command") || p.equals("no");
    }

    private boolean hasWord(String text, String word) {
        return java.util.regex.Pattern.compile("\\b" + java.util.regex.Pattern.quote(word) + "\\b")
                .matcher(text)
                .find();
    }

    private String extractAction(String p) {
        if (hasWord(p, "off") || hasWord(p, "of") || p.contains("shut down")
                || hasWord(p, "down") || hasWord(p, "stop") || hasWord(p, "close")) {
            return "OFF";
        }
        if (hasWord(p, "on") || p.contains("start") || hasWord(p, "open")) {
            return "ON";
        }
        return "OFF";
    }

    private boolean isSensorQuery(String p) {
        return p.contains("temperature") || p.contains("humidity")
                || p.contains("sensor") || p.contains("motion")
                || p.contains("gas") || p.contains("occupied")
                || p.contains("empty") || p.contains("environment");
    }

    private String extractTarget(String p) {
        boolean hasLight = p.contains("light");
        boolean hasFan = p.contains("fan");
        boolean hasProjector = p.contains("projector");
        if ((hasLight && hasFan) || hasWord(p, "all") || p.contains("everything")) return "ALL";
        if (hasLight) return "LIGHT";
        if (hasFan) return "FAN";
        if (hasProjector) return "PROJECTOR";
        return "ALL";
    }

    @Override
    protected String agentName() {
        return "DeviceAgent";
    }
}

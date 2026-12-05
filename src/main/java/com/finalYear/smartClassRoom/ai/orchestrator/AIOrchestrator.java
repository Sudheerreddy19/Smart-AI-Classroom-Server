package com.finalYear.smartClassRoom.ai.orchestrator;

import com.finalYear.smartClassRoom.ai.agent.*;
import com.finalYear.smartClassRoom.ai.model.AgentRequest;
import com.finalYear.smartClassRoom.ai.model.AgentResponse;
import com.finalYear.smartClassRoom.ai.provider.DelegatingAIProvider;
import com.finalYear.smartClassRoom.entity.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class AIOrchestrator {

    private static final Set<String> VALID_INTENTS = Set.of(
        "GENERAL_KNOWLEDGE",
        "CLASSROOM_CONTEXT",
        "ATTENDANCE_INFORMATION",
        "ENVIRONMENT_INFORMATION",
        "VISUAL_LEARNING",
        "DEVICE_CONTROL",
        "FOLLOW_UP"
    );

    private final ChatAgent          chatAgent;
    private final AttendanceAgent    attendanceAgent;
    private final MarksAgent         marksAgent;
    private final TimetableAgent     timetableAgent;
    private final StudentAgent       studentAgent;
    private final TeacherAgent       teacherAgent;
    private final DeviceAgent        deviceAgent;
    private final ReportAgent        reportAgent;
    private final VideoAgent         videoAgent;
    private final QuizAgent          quizAgent;

    @Autowired(required = false)
    private DelegatingAIProvider aiProvider;

    public AgentResponse route(AgentRequest request) {
        String prompt    = request.getPrompt() != null ? request.getPrompt().toLowerCase() : "";
        User.Role role   = request.getRole();

        log.info("Orchestrator routing: userId={} role={} prompt={}...",
            request.getUserId(), role, prompt.substring(0, Math.min(50, prompt.length())));

        // ── Role-specific routing ──────────────────────────────────────────────
        if (role == null) {
            // Anonymous kiosk callers get general Q&A, educational videos, and restricted classroom device/sensor control.
            if (isVideoRequest(prompt)) {
                AgentResponse res = videoAgent.handle(request);
                res.setIntent("VISUAL_LEARNING");
                return res;
            }
            if ((isDeviceQuery(prompt) || deviceAgent.hasPendingConfirmation(request.getUserId(), request.getClassroomId()))
                    && !isStudentQuery(prompt) && !isAttendanceQuery(prompt) && !isReportRequest(prompt)) {
                AgentResponse res = deviceAgent.handle(request);
                if (res != null) {
                    boolean hasControlData = res.getData() instanceof java.util.Map<?, ?> m
                            && (m.containsKey("commandId") || "CONFIRMATION_REQUIRED".equals(m.get("status")));
                    res.setIntent(hasControlData || isControlPhrase(prompt)
                            ? "DEVICE_CONTROL" : "ENVIRONMENT_INFORMATION");
                    return res;
                }
            }
            AgentResponse res = chatAgent.handle(request);
            res.setIntent("GENERAL_KNOWLEDGE");
            return res;
        }

        String intent = classifyIntent(request, prompt);
        AgentResponse response;

        if (role == User.Role.STUDENT) {
            if ("ATTENDANCE_INFORMATION".equals(intent) || isAttendanceQuery(prompt)) {
                response = attendanceAgent.handle(request);
                response.setIntent("ATTENDANCE_INFORMATION");
            } else if (isMarksQuery(prompt)) {
                response = marksAgent.handle(request);
            } else if ("ENVIRONMENT_INFORMATION".equals(intent) || "DEVICE_CONTROL".equals(intent) || isDeviceQuery(prompt)) {
                response = deviceAgent.handle(request);
                response.setIntent("DEVICE_CONTROL".equals(intent) ? "DEVICE_CONTROL" : "ENVIRONMENT_INFORMATION");
            } else if ("VISUAL_LEARNING".equals(intent) || isVideoRequest(prompt)) {
                response = videoAgent.handle(request);
                response.setIntent("VISUAL_LEARNING");
            } else if (isTimetableQuery(prompt)) {
                response = timetableAgent.handle(request);
                response.setIntent("CLASSROOM_CONTEXT");
            } else if (isQuizRequest(prompt)) {
                response = quizAgent.handle(request);
            } else {
                response = chatAgent.handle(request);
                if ("FOLLOW_UP".equals(intent)) response.setIntent("FOLLOW_UP");
            }
            return response;
        }

        // ── Staff routing (ADMIN, HOD, TEACHER, SUPER_ADMIN) ──────────────────
        if ("ATTENDANCE_INFORMATION".equals(intent) || isAttendanceQuery(prompt)) {
            response = attendanceAgent.handle(request);
            response.setIntent("ATTENDANCE_INFORMATION");
        } else if (isMarksQuery(prompt)) {
            response = marksAgent.handle(request);
        } else if (isTimetableQuery(prompt)) {
            response = timetableAgent.handle(request);
            response.setIntent("CLASSROOM_CONTEXT");
        } else if (isStudentQuery(prompt)) {
            response = studentAgent.handle(request);
            response.setIntent("CLASSROOM_CONTEXT");
        } else if (isTeacherQuery(prompt)) {
            response = teacherAgent.handle(request);
            response.setIntent("CLASSROOM_CONTEXT");
        } else if ("ENVIRONMENT_INFORMATION".equals(intent) || "DEVICE_CONTROL".equals(intent) || isDeviceQuery(prompt)) {
            response = deviceAgent.handle(request);
            response.setIntent("DEVICE_CONTROL".equals(intent) ? "DEVICE_CONTROL" : "ENVIRONMENT_INFORMATION");
        } else if ("CLASSROOM_CONTEXT".equals(intent) || isReportRequest(prompt)) {
            response = reportAgent.handle(request);
            response.setIntent("CLASSROOM_CONTEXT");
        } else if (isQuizRequest(prompt)) {
            response = quizAgent.handle(request);
        } else if ("VISUAL_LEARNING".equals(intent) || isVideoRequest(prompt)) {
            response = videoAgent.handle(request);
            response.setIntent("VISUAL_LEARNING");
        } else {
            response = chatAgent.handle(request);
            if ("FOLLOW_UP".equals(intent)) response.setIntent("FOLLOW_UP");
        }
        return response;
    }

    private String classifyIntent(AgentRequest request, String lowerPrompt) {
        if (isVideoRequest(lowerPrompt)) return "VISUAL_LEARNING";
        if (isAttendanceQuery(lowerPrompt)) return "ATTENDANCE_INFORMATION";
        if (isControlPhrase(lowerPrompt)
                || deviceAgent.hasPendingConfirmation(request.getUserId(), request.getClassroomId())) {
            return "DEVICE_CONTROL";
        }
        if (lowerPrompt.contains("temperature") || lowerPrompt.contains("humidity")
                || lowerPrompt.contains("air quality") || lowerPrompt.contains("gas")) {
            return "ENVIRONMENT_INFORMATION";
        }
        if (lowerPrompt.contains("classroom summary") || lowerPrompt.contains("happening in the classroom")) {
            return "CLASSROOM_CONTEXT";
        }
        if (request.getConversationHistory() != null && !request.getConversationHistory().isEmpty()
                && (lowerPrompt.contains("explain that again") || lowerPrompt.contains("another example")
                    || lowerPrompt.contains("continue") || lowerPrompt.contains("simpler"))) {
            return "FOLLOW_UP";
        }

        if (aiProvider != null && lowerPrompt.split("\\s+").length >= 3) {
            try {
                String raw = aiProvider.generateResponse(
                    "Classify the user's classroom request into exactly ONE of these labels: "
                    + "GENERAL_KNOWLEDGE, CLASSROOM_CONTEXT, ATTENDANCE_INFORMATION, "
                    + "ENVIRONMENT_INFORMATION, VISUAL_LEARNING, DEVICE_CONTROL, FOLLOW_UP. "
                    + "Reply with ONLY the label.",
                    request.getPrompt()
                );
                if (raw != null) {
                    String candidate = raw.trim().toUpperCase().replaceAll("[^A-Z_]", "");
                    if (VALID_INTENTS.contains(candidate)) {
                        return candidate;
                    }
                }
            } catch (Exception e) {
                log.debug("LLM intent classification fallback: {}", e.getMessage());
            }
        }
        return "GENERAL_KNOWLEDGE";
    }

    // ── Intent detection helpers ───────────────────────────────────────────────
    private boolean isAttendanceQuery(String p)  { return p.contains("attendance") || p.contains("present") || p.contains("absent") || p.contains("late"); }
    private boolean isMarksQuery(String p)        { return p.contains("mark") || p.contains("grade") || p.contains("score") || p.contains("result") || p.contains("exam"); }
    private boolean isTimetableQuery(String p)    { return p.contains("timetable") || p.contains("schedule") || p.contains("class today") || p.contains("when is"); }
    private boolean isStudentQuery(String p)      { return p.contains("student") || p.contains("enroll") || p.contains("at risk") || p.contains("weak student"); }
    private boolean isTeacherQuery(String p)      { return p.contains("teacher") || p.contains("faculty") || p.contains("who teaches"); }
    private boolean isControlPhrase(String p) {
        if (p.contains("turn on") || p.contains("turn off")
                || p.contains("switch on") || p.contains("switch off")
                || p.contains("power on") || p.contains("power off")
                || p.contains("shut down") || p.contains("start projector")
                || p.contains("light on") || p.contains("light off")
                || p.contains("lights on") || p.contains("lights off")
                || p.contains("fan on") || p.contains("fan off")
                || p.contains("fans on") || p.contains("fans off")) {
            return true;
        }
        boolean hasDevice = p.contains("light") || p.contains("fan") || p.contains("projector");
        boolean hasAction = p.matches(".*\\b(on|off)\\b.*");
        boolean isQuestion = p.startsWith("is ") || p.startsWith("are ") || p.startsWith("what")
                || p.startsWith("why") || p.startsWith("how") || p.contains("status") || p.contains("?");
        return !isQuestion && hasDevice && hasAction;
    }
    private boolean isDeviceQuery(String p)       {
        return p.contains("device") || p.contains("sensor") || p.contains("temperature")
            || p.contains("humidity") || p.contains("iot") || p.contains("camera")
            || p.contains("light") || p.contains("fan") || p.contains("projector")
            || p.contains("turn on") || p.contains("turn off") || p.contains("switch on")
            || p.contains("switch off") || p.contains("power") || p.contains("too hot")
            || p.contains("anyone") || p.contains("occupied") || p.contains("empty")
            || p.contains("gas") || p.contains("motion");
    }
    private boolean isReportRequest(String p)     { return p.contains("report") || p.contains("summary") || p.contains("generate") || p.contains("analytics"); }
    private boolean isQuizRequest(String p)       { return p.contains("quiz") || p.contains("question") || p.contains("mcq") || p.contains("test me"); }
    private boolean isVideoRequest(String p)      { return p.contains("video") || p.contains("tutorial") || p.contains("youtube") || p.contains("recommend"); }
}

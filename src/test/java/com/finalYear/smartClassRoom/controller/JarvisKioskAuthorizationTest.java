package com.finalYear.smartClassRoom.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalYear.smartClassRoom.ai.decision.ClassroomAutomationEngine;
import com.finalYear.smartClassRoom.ai.provider.AIModelProvider;
import com.finalYear.smartClassRoom.ai.provider.RateLimiterService;
import com.finalYear.smartClassRoom.ai.tools.ClassroomToolDispatcher;
import com.finalYear.smartClassRoom.ai.tools.ClassroomToolsService;
import com.finalYear.smartClassRoom.ai.tools.CommandDeliveryCoordinator;
import com.finalYear.smartClassRoom.config.JwtAuthenticationEntryPoint;
import com.finalYear.smartClassRoom.config.JwtAuthenticationFilter;
import com.finalYear.smartClassRoom.config.JwtService;
import com.finalYear.smartClassRoom.config.KioskPrincipal;
import com.finalYear.smartClassRoom.config.SecurityConfig;
import com.finalYear.smartClassRoom.entity.Classroom;
import com.finalYear.smartClassRoom.entity.EnvironmentData;
import com.finalYear.smartClassRoom.repository.ClassroomRepository;
import com.finalYear.smartClassRoom.repository.DeviceCommandRepository;
import com.finalYear.smartClassRoom.repository.EnvironmentDataRepository;
import com.finalYear.smartClassRoom.repository.UserRepository;
import com.finalYear.smartClassRoom.service.AIService;
import com.finalYear.smartClassRoom.service.AttendanceService;
import com.finalYear.smartClassRoom.service.DeviceOverrideService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({
        KioskAuthController.class,
        ClassroomToolsController.class,
        EnvironmentController.class,
        AttendanceController.class,
        AIController.class
})
@Import({
        SecurityConfig.class,
        JwtAuthenticationFilter.class,
        JwtAuthenticationEntryPoint.class,
        JwtService.class,
        CommandDeliveryCoordinator.class
})
@TestPropertySource(properties = {
        "app.jwt.secret=SmartClassroomHub2025SecretKeyForJWTMin32CharactersLong!!",
        "app.jwt.access-token-expiration=3600000",
        "app.jwt.refresh-token-expiration=604800000",
        "app.kiosk.enabled=true",
        "app.kiosk.ttl-seconds=1800"
})
public class JarvisKioskAuthorizationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private CommandDeliveryCoordinator coordinator;

    @MockBean private ClassroomToolsService toolsService;
    @MockBean private ClassroomToolDispatcher dispatcher;
    @MockBean private ClassroomRepository classroomRepository;
    @MockBean private EnvironmentDataRepository environmentDataRepository;
    @MockBean private ClassroomAutomationEngine automationEngine;
    @MockBean private DeviceOverrideService deviceOverrideService;
    @MockBean private DeviceCommandRepository deviceCommandRepository;
    @MockBean private UserRepository userRepository;
    @MockBean private AttendanceService attendanceService;
    @MockBean private com.finalYear.smartClassRoom.websocket.FaceAgentSessionManager faceAgentSessionManager;
    @MockBean private AIService aiService;
    @MockBean private AIModelProvider aiModelProvider;
    @MockBean private RateLimiterService rateLimiterService;
    @MockBean private UserDetailsService userDetailsService;

    private Classroom classroom;

    @BeforeEach
    void setUp() {
        coordinator.clearAll();
        classroom = Classroom.builder().id(1L).roomNumber("LH-101").active(true).build();
        when(classroomRepository.findById(1L)).thenReturn(Optional.of(classroom));
        when(rateLimiterService.tryAcquire(anyString())).thenReturn(true);
    }

    @Test
    @DisplayName("External unauthenticated request to /api/ai/tools/control is rejected with 401")
    void externalUnauthenticatedDeviceControlRejected() throws Exception {
        mockMvc.perform(post("/api/ai/tools/control")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"classroomId\":1,\"target\":\"LIGHT\",\"action\":\"ON\",\"confirmed\":true}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Forged X-Jarvis-Kiosk-Token is rejected with 401")
    void forgedKioskTokenRejected() throws Exception {
        mockMvc.perform(post("/api/ai/tools/control")
                        .header("X-Jarvis-Kiosk-Token", "eyJhbGciOiJIUzI1NiJ9.forged.signature")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"classroomId\":1,\"target\":\"LIGHT\",\"action\":\"ON\",\"confirmed\":true}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Kiosk session handshake rejects missing X-Jarvis-Kiosk-Client header")
    void kioskSessionRequiresClientHeader() throws Exception {
        mockMvc.perform(post("/api/kiosk/session")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"classroomId\":1}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Authorized JARVIS kiosk token executes light/fan commands, cannot access staff attendance close, and ESP32 ingest+ack work")
    void kioskTokenExecutesCommandsAndIsScoped() throws Exception {
        MvcResult sessionRes = mockMvc.perform(post("/api/kiosk/session")
                        .header("X-Jarvis-Kiosk-Client", "classroom-ai-kiosk")
                        .header("Origin", "http://localhost:5173")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"classroomId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("KIOSK"))
                .andExpect(jsonPath("$.kioskToken").isNotEmpty())
                .andReturn();

        JsonNode json = objectMapper.readTree(sessionRes.getResponse().getContentAsString());
        String kioskToken = json.get("kioskToken").asText();

        when(toolsService.executeDeviceControlForKiosk(
                eq(1L), eq("LIGHT"), eq("ON"), eq(true), any(KioskPrincipal.class), eq("Turn on the light")))
                .thenReturn(Map.of(
                        "status", "SUCCESS",
                        "executed", true,
                        "verified", true,
                        "verificationStatus", "VERIFIED",
                        "newState", "ON",
                        "commandId", "cmd-test-1",
                        "message", "Verified: LIGHT in LH-101 turned ON and acknowledged by ESP32."
                ));

        mockMvc.perform(post("/api/ai/tools/control")
                        .header("X-Jarvis-Kiosk-Token", kioskToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"classroomId\":1,\"target\":\"LIGHT\",\"action\":\"ON\",\"confirmed\":true,\"originalSpeech\":\"Turn on the light\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.verificationStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.newState").value("ON"));

        // Kiosk privilege must NOT bypass role restrictions on staff attendance endpoints
        mockMvc.perform(put("/api/attendance/session/55/close")
                        .header("X-Jarvis-Kiosk-Token", kioskToken))
                .andExpect(status().isForbidden());

        // ESP32 ingest receives queued command and ESP32 ack verifies it
        coordinator.queueCommand(1L, Map.of(
                "commandId", "cmd-test-99",
                "classroomId", 1L,
                "originalSpeech", "Turn off the light",
                "device", "LIGHT",
                "action", "OFF",
                "authorization", "KIOSK",
                "executionStatus", "QUEUED",
                "timestamp", "2026-12-06T00:00:00Z"
        ));
        when(environmentDataRepository.save(any(EnvironmentData.class))).thenAnswer(inv -> {
            EnvironmentData ed = inv.getArgument(0);
            ed.setLightStatus("OFF");
            ed.setFanStatus("OFF");
            return ed;
        });
        when(automationEngine.evaluateTelemetry(eq(classroom), any(EnvironmentData.class))).thenReturn(List.of());
        when(automationEngine.getOccupancyStatus(1L)).thenReturn("OCCUPIED");

        mockMvc.perform(post("/api/environment/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"classroomId\":1,\"temperature\":25.0,\"humidity\":50.0,\"lightLevel\":1200,\"gasPpm\":100.0,\"gasLeak\":false,\"motionDetected\":true,\"roomState\":\"ACTIVE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.latestCommand.commandId").value("cmd-test-99"))
                .andExpect(jsonPath("$.latestCommand.originalSpeech").value("Turn off the light"))
                .andExpect(jsonPath("$.lightStatus").value("OFF"));

        mockMvc.perform(post("/api/environment/ack")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"classroomId\":1,\"commandId\":\"cmd-test-99\",\"device\":\"LIGHT\",\"action\":\"OFF\",\"fanStatus\":\"OFF\",\"lightStatus\":\"OFF\",\"gpioVerified\":true,\"gasEmergency\":false,\"reason\":\"Verified\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"));

        assertTrue(coordinator.isEsp32Online(1L, 30));
    }

    @Test
    @WithMockUser(roles = "TEACHER")
    @DisplayName("Authenticated TEACHER can still invoke /api/ai/tools/control")
    void authenticatedTeacherStillAllowed() throws Exception {
        when(toolsService.executeDeviceControl(eq(1L), eq("FAN"), eq("OFF"), eq(true), any()))
                .thenReturn(Map.of("status", "SUCCESS", "executed", true, "newState", "OFF"));

        mockMvc.perform(post("/api/ai/tools/control")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"classroomId\":1,\"target\":\"FAN\",\"action\":\"OFF\",\"confirmed\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));
    }
}

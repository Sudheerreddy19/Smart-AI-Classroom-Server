package com.finalYear.smartClassRoom.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalYear.smartClassRoom.config.KioskPrincipal;
import com.finalYear.smartClassRoom.controller.AttendanceController;
import com.finalYear.smartClassRoom.service.AttendanceService;
import com.finalYear.smartClassRoom.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FaceAgentUnknownCountStage5DTest {

    private FaceAgentSessionManager sessionManager;
    private AttendanceService attendanceService;
    private NotificationService notificationService;
    private FaceAgentWebSocketHandler handler;
    private AttendanceController attendanceController;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        sessionManager = new FaceAgentSessionManager(objectMapper);
        attendanceService = mock(AttendanceService.class);
        notificationService = mock(NotificationService.class);
        handler = new FaceAgentWebSocketHandler(sessionManager, objectMapper, attendanceService, notificationService);
        ReflectionTestUtils.setField(handler, "expectedAuthSecret", "test-secret");
        ReflectionTestUtils.setField(handler, "configuredClassroomBindings", "LAPTOP_WEBCAM_01:1,AGENT_1:1");
        attendanceController = new AttendanceController(attendanceService, sessionManager);
    }

    private WebSocketSession mockWsSession(String id, boolean open) {
        WebSocketSession ws = mock(WebSocketSession.class);
        Map<String, Object> attrs = new HashMap<>();
        when(ws.getId()).thenReturn(id);
        when(ws.isOpen()).thenReturn(open);
        when(ws.getAttributes()).thenReturn(attrs);
        return ws;
    }

    @Test
    @DisplayName("AUTH succeeds with valid agentId, token, and positive classroomId")
    void testAuthValidWithClassroomId() throws Exception {
        WebSocketSession ws = mockWsSession("ws-1", true);
        handler.handleTextMessage(ws, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "AUTH",
                "agentId", "LAPTOP_WEBCAM_01",
                "token", "test-secret",
                "classroomId", 1
        ))));
        assertEquals(1L, sessionManager.getAuthenticatedClassroomId());
        assertTrue(sessionManager.isCurrentActiveSession(ws));
        verify(ws, never()).close(any());
    }

    @Test
    @DisplayName("AUTH rejects missing or invalid classroomId")
    void testAuthRejectsMissingOrInvalidClassroomId() throws Exception {
        WebSocketSession wsMissing = mockWsSession("ws-missing", true);
        handler.handleTextMessage(wsMissing, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "AUTH",
                "agentId", "LAPTOP_WEBCAM_01",
                "token", "test-secret"
        ))));
        verify(wsMissing).close(CloseStatus.POLICY_VIOLATION);

        WebSocketSession wsZero = mockWsSession("ws-zero", true);
        handler.handleTextMessage(wsZero, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "AUTH",
                "agentId", "LAPTOP_WEBCAM_01",
                "token", "test-secret",
                "classroomId", 0
        ))));
        verify(wsZero).close(CloseStatus.POLICY_VIOLATION);

        // Correct agent, wrong classroom -> rejected
        WebSocketSession wsWrongRoom = mockWsSession("ws-wrong-room", true);
        handler.handleTextMessage(wsWrongRoom, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "AUTH",
                "agentId", "LAPTOP_WEBCAM_01",
                "token", "test-secret",
                "classroomId", 2
        ))));
        verify(wsWrongRoom).close(CloseStatus.POLICY_VIOLATION);

        // Unknown agentId -> rejected
        WebSocketSession wsUnknownAgent = mockWsSession("ws-unknown-agent", true);
        handler.handleTextMessage(wsUnknownAgent, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "AUTH",
                "agentId", "ROGUE_AGENT",
                "token", "test-secret",
                "classroomId", 1
        ))));
        verify(wsUnknownAgent).close(CloseStatus.POLICY_VIOLATION);

        // Missing backend mapping -> rejected
        ReflectionTestUtils.setField(handler, "configuredClassroomBindings", "");
        WebSocketSession wsNoBinding = mockWsSession("ws-no-binding", true);
        handler.handleTextMessage(wsNoBinding, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "AUTH",
                "agentId", "LAPTOP_WEBCAM_01",
                "token", "test-secret",
                "classroomId", 1
        ))));
        verify(wsNoBinding).close(CloseStatus.POLICY_VIOLATION);
    }

    @Test
    @DisplayName("UNKNOWN_FACE_EVENT accepted for agent's own active classroom and rejected for wrong classroom or obsolete session")
    void testUnknownFaceEventClassroomAndSessionValidation() throws Exception {
        WebSocketSession ws1 = mockWsSession("ws-1", true);
        handler.handleTextMessage(ws1, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "AUTH", "agentId", "AGENT_1", "token", "test-secret", "classroomId", 1
        ))));

        when(attendanceService.isSessionActiveForClassroom(10L, 1L)).thenReturn(true);
        when(attendanceService.isSessionActiveForClassroom(20L, 1L)).thenReturn(false);

        String nowIso = Instant.now().toString();
        // Own classroom active session -> counted
        handler.handleTextMessage(ws1, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "UNKNOWN_FACE_EVENT", "sessionId", 10L, "timestamp", nowIso
        ))));
        assertEquals(1, sessionManager.getUnknownCount(10L));

        // Different classroom -> rejected
        handler.handleTextMessage(ws1, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "UNKNOWN_FACE_EVENT", "sessionId", 20L, "timestamp", nowIso
        ))));
        assertEquals(0, sessionManager.getUnknownCount(20L));

        // Obsolete session after reconnect -> rejected
        WebSocketSession ws2 = mockWsSession("ws-2", true);
        handler.handleTextMessage(ws2, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "AUTH", "agentId", "AGENT_1", "token", "test-secret", "classroomId", 1
        ))));
        handler.handleTextMessage(ws1, new TextMessage(objectMapper.writeValueAsString(Map.of(
                "type", "UNKNOWN_FACE_EVENT", "sessionId", 10L, "timestamp", Instant.now().plusSeconds(35).toString()
        ))));
        assertEquals(1, sessionManager.getUnknownCount(10L));
    }

    @Test
    @DisplayName("Deduplication: rejects stale (>60s), exact duplicate, cooldown (<30s), isolates sessions, and cleans up")
    void testDeduplicationStaleIsolationAndCleanup() {
        String ts1 = Instant.now().toString();
        assertTrue(sessionManager.recordUnknownFaceEvent(100L, ts1));
        assertFalse(sessionManager.recordUnknownFaceEvent(100L, ts1)); // exact duplicate
        assertFalse(sessionManager.recordUnknownFaceEvent(100L, Instant.now().plusSeconds(5).toString())); // cooldown
        assertFalse(sessionManager.recordUnknownFaceEvent(100L, Instant.now().minusSeconds(120).toString())); // stale

        // Separate session is independent
        assertTrue(sessionManager.recordUnknownFaceEvent(200L, ts1));
        assertEquals(1, sessionManager.getUnknownCount(100L));
        assertEquals(1, sessionManager.getUnknownCount(200L));

        // Cleanup resets count
        sessionManager.clearUnknownCount(100L);
        assertEquals(0, sessionManager.getUnknownCount(100L));
        assertEquals(1, sessionManager.getUnknownCount(200L));
    }

    @Test
    @DisplayName("GET /api/attendance/session/{id}/unknown-count enforces staff/kiosk RBAC and classroom ownership")
    void testUnknownCountEndpointAuthorization() {
        sessionManager.recordUnknownFaceEvent(50L, Instant.now().toString());
        when(attendanceService.sessionExists(50L)).thenReturn(true);
        when(attendanceService.sessionExists(999L)).thenReturn(false);
        when(attendanceService.isSessionInClassroom(50L, 1L)).thenReturn(true);
        when(attendanceService.isSessionInClassroom(50L, 2L)).thenReturn(false);

        // 404 for missing session
        Authentication teacherAuth = new UsernamePasswordAuthenticationToken(
                "teacher", null, List.of(new SimpleGrantedAuthority("ROLE_TEACHER")));
        assertEquals(HttpStatus.NOT_FOUND, attendanceController.getSessionUnknownCount(999L, teacherAuth).getStatusCode());

        // 200 for TEACHER
        ResponseEntity<Map<String, Object>> teacherRes = attendanceController.getSessionUnknownCount(50L, teacherAuth);
        assertEquals(HttpStatus.OK, teacherRes.getStatusCode());
        assertEquals(1, teacherRes.getBody().get("unknownCount"));

        // 200 for Kiosk in matching classroom
        Authentication kiosk1 = new UsernamePasswordAuthenticationToken(
                new KioskPrincipal(1L, "jarvis-kiosk", KioskPrincipal.SUPPORTED_KIOSK_TARGETS),
                null, List.of(new SimpleGrantedAuthority("ROLE_KIOSK")));
        assertEquals(HttpStatus.OK, attendanceController.getSessionUnknownCount(50L, kiosk1).getStatusCode());

        // 403 for Kiosk in wrong classroom
        Authentication kiosk2 = new UsernamePasswordAuthenticationToken(
                new KioskPrincipal(2L, "jarvis-kiosk", KioskPrincipal.SUPPORTED_KIOSK_TARGETS),
                null, List.of(new SimpleGrantedAuthority("ROLE_KIOSK")));
        assertEquals(HttpStatus.FORBIDDEN, attendanceController.getSessionUnknownCount(50L, kiosk2).getStatusCode());

        // 403 for STUDENT
        Authentication studentAuth = new UsernamePasswordAuthenticationToken(
                "student", null, List.of(new SimpleGrantedAuthority("ROLE_STUDENT")));
        assertEquals(HttpStatus.FORBIDDEN, attendanceController.getSessionUnknownCount(50L, studentAuth).getStatusCode());
    }
}

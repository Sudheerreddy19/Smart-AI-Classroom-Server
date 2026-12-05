package com.finalYear.smartClassRoom.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finalYear.smartClassRoom.ai.decision.ClassroomAutomationEngine.CameraPresenceResult;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class WebSocketCameraPresenceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void disconnectedAgentReturnsUnavailableAndDoesNotBlock() {
        FaceAgentSessionManager manager = new FaceAgentSessionManager(objectMapper);
        WebSocketCameraPresenceProvider provider = new WebSocketCameraPresenceProvider(manager);

        CameraPresenceResult res = provider.checkPresence(1L);

        assertFalse(res.agentConnected());
        assertFalse(res.cameraConnected());
        assertEquals("CAMERA_UNAVAILABLE", res.presenceStatus());
        assertNull(res.timestamp());
    }

    @Test
    void agentReconnectAndCorrelatedConcurrentPresenceChecksSucceed() throws Exception {
        FaceAgentSessionManager manager = new FaceAgentSessionManager(objectMapper);
        WebSocketCameraPresenceProvider provider = new WebSocketCameraPresenceProvider(manager);

        // Disconnect first -> unavailable
        assertFalse(provider.checkPresence(1L).cameraConnected());

        // Agent connects -> must still NOT claim cameraConnected before camera result
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getId()).thenReturn("ws-1");

        // Reply asynchronously with matched requestId
        doAnswer(inv -> {
            TextMessage msg = inv.getArgument(0);
            @SuppressWarnings("unchecked")
            Map<String, Object> req = objectMapper.readValue(msg.getPayload(), Map.class);
            if ("PRESENCE_CHECK".equals(req.get("type"))) {
                String reqId = String.valueOf(req.get("requestId"));
                Long cid = ((Number) req.get("classroomId")).longValue();
                CompletableFuture.runAsync(() -> {
                    manager.completePresenceCheck(Map.of(
                            "type", "PRESENCE_RESULT",
                            "requestId", reqId,
                            "classroomId", cid,
                            "cameraConnected", true,
                            "presenceStatus", cid == 1L ? "HUMAN_PRESENT" : "EMPTY",
                            "humanPresent", cid == 1L,
                            "personCount", cid == 1L ? 2 : 0,
                            "confidence", cid == 1L ? 0.91 : 0.0,
                            "timestamp", Instant.now().toString()
                    ));
                });
            }
            return null;
        }).when(session).sendMessage(any(TextMessage.class));

        manager.registerSession(session, "LAPTOP_WEBCAM_01");
        assertTrue(manager.isAgentConnected());
        assertFalse(manager.isCameraConnected()); // WebSocket connect alone != cameraConnected

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<CameraPresenceResult> f1 = pool.submit(() -> provider.checkPresence(1L));
        Future<CameraPresenceResult> f2 = pool.submit(() -> provider.checkPresence(2L));

        CameraPresenceResult r1 = f1.get(5, TimeUnit.SECONDS);
        CameraPresenceResult r2 = f2.get(5, TimeUnit.SECONDS);
        pool.shutdown();

        assertTrue(r1.cameraConnected());
        assertTrue(r1.humanPresent());
        assertTrue(r1.unknownPersonDetected());
        assertEquals("HUMAN_PRESENT", r1.presenceStatus());

        assertTrue(r2.cameraConnected());
        assertFalse(r2.humanPresent());
        assertEquals("EMPTY", r2.presenceStatus());
    }

    @Test
    void lateOrDuplicateResponsesDoNotCorruptNewerRequests() throws Exception {
        FaceAgentSessionManager manager = new FaceAgentSessionManager(objectMapper);

        WebSocketSession session = mock(WebSocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getId()).thenReturn("ws-2");
        manager.registerSession(session, "LAPTOP_WEBCAM_01");

        // Complete unknown/late requestId safely -> no exception, does not set cameraConnected incorrectly
        manager.completePresenceCheck(Map.of(
                "requestId", "late-stale-id",
                "cameraConnected", true,
                "presenceStatus", "EMPTY",
                "timestamp", Instant.now().toString()
        ));
        assertFalse(manager.isCameraConnected());

        // Timeout case returns CAMERA_UNAVAILABLE
        doNothing().when(session).sendMessage(any(TextMessage.class));
        Map<String, Object> timedOut = manager.dispatchPresenceCheck(1L, 1L);
        assertEquals("CAMERA_UNAVAILABLE", timedOut.get("presenceStatus"));
        assertEquals(false, timedOut.get("cameraConnected"));
    }

    @Test
    void applicationYamlResolvesAutomationPropertiesAtTopLevelAppAutomation() {
        var yaml = new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        yaml.setResources(
                new org.springframework.core.io.ClassPathResource("application.yml"),
                new org.springframework.core.io.ClassPathResource("application-prod.yml")
        );
        java.util.Properties props = yaml.getObject();
        assertNotNull(props);
        assertTrue(String.valueOf(props.getProperty("app.automation.vacancy-timeout-seconds")).contains("600"));
        assertTrue(String.valueOf(props.getProperty("app.automation.camera-retry-seconds")).contains("30"));
        assertTrue(String.valueOf(props.getProperty("app.automation.empty-confirmation-count")).contains("2"));
        assertEquals("false", String.valueOf(props.getProperty("face.service.http-fallback-enabled"))
                .replace("${FACE_HTTP_FALLBACK_ENABLED:false}", "false"));
    }
}

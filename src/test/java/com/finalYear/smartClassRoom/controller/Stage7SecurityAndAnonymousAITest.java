package com.finalYear.smartClassRoom.controller;

import com.finalYear.smartClassRoom.ai.agent.*;
import com.finalYear.smartClassRoom.ai.model.AgentRequest;
import com.finalYear.smartClassRoom.ai.model.AgentResponse;
import com.finalYear.smartClassRoom.ai.orchestrator.AIOrchestrator;
import com.finalYear.smartClassRoom.ai.prompt.PromptProvider;
import com.finalYear.smartClassRoom.ai.provider.AIModelProvider;
import com.finalYear.smartClassRoom.ai.provider.RateLimiterService;
import com.finalYear.smartClassRoom.config.JwtAuthenticationEntryPoint;
import com.finalYear.smartClassRoom.config.JwtAuthenticationFilter;
import com.finalYear.smartClassRoom.config.JwtService;
import com.finalYear.smartClassRoom.config.SecurityConfig;
import com.finalYear.smartClassRoom.dto.request.AIQueryRequest;
import com.finalYear.smartClassRoom.dto.response.AIQueryResponse;
import com.finalYear.smartClassRoom.dto.response.AttendanceSessionResponse;
import com.finalYear.smartClassRoom.entity.AttendanceSession;
import com.finalYear.smartClassRoom.entity.User;
import com.finalYear.smartClassRoom.repository.AIQueryRepository;
import com.finalYear.smartClassRoom.repository.AISessionRepository;
import com.finalYear.smartClassRoom.repository.UserRepository;
import com.finalYear.smartClassRoom.service.AIService;
import com.finalYear.smartClassRoom.service.AttendanceService;
import com.finalYear.smartClassRoom.service.impl.AIServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({AttendanceController.class, AIController.class})
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, JwtAuthenticationEntryPoint.class})
public class Stage7SecurityAndAnonymousAITest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private AttendanceService attendanceService;

    @MockBean
    private com.finalYear.smartClassRoom.websocket.FaceAgentSessionManager faceAgentSessionManager;

    @MockBean
    private AIService aiService;

    @MockBean
    private AIModelProvider aiModelProvider;

    @MockBean
    private RateLimiterService rateLimiterService;

    @MockBean
    private JwtService jwtService;

    @MockBean
    private UserDetailsService userDetailsService;

    @Test
    @DisplayName("P0-4: Unauthenticated PUT /api/attendance/session/{id}/close returns 401")
    void closeSessionAnonymousRejected() throws Exception {
        mockMvc.perform(put("/api/attendance/session/55/close"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(attendanceService);
    }

    @Test
    @WithMockUser(roles = "STUDENT")
    @DisplayName("P0-4: STUDENT cannot close attendance session (403 Forbidden)")
    void closeSessionStudentForbidden() throws Exception {
        mockMvc.perform(put("/api/attendance/session/55/close"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(attendanceService);
    }

    @Test
    @WithMockUser(roles = "TEACHER")
    @DisplayName("P0-4: TEACHER can close attendance session (200 OK)")
    void closeSessionTeacherAllowed() throws Exception {
        when(attendanceService.closeSession(55L)).thenReturn(
                AttendanceSessionResponse.builder()
                        .id(55L)
                        .status(AttendanceSession.SessionStatus.COMPLETED)
                        .build()
        );

        mockMvc.perform(put("/api/attendance/session/55/close"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(55))
                .andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("P0-4: ADMIN can close attendance session (200 OK)")
    void closeSessionAdminAllowed() throws Exception {
        when(attendanceService.closeSession(77L)).thenReturn(
                AttendanceSessionResponse.builder()
                        .id(77L)
                        .status(AttendanceSession.SessionStatus.COMPLETED)
                        .build()
        );

        mockMvc.perform(put("/api/attendance/session/77/close"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(77))
                .andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    @DisplayName("P0-4: Unauthenticated POST /api/ai/chat uses anonymous kiosk path instead of user 27L")
    void anonymousChatDoesNotFallbackToUser27() throws Exception {
        when(rateLimiterService.tryAcquire("kiosk_anonymous")).thenReturn(true);
        when(rateLimiterService.getRemainingRequests("kiosk_anonymous")).thenReturn(14);
        when(aiModelProvider.getProviderName()).thenReturn("Google Gemini");
        when(aiService.processAnonymousChat(any(AIQueryRequest.class))).thenReturn(
                AIQueryResponse.builder()
                        .response("Photosynthesis converts light energy into chemical energy.")
                        .build()
        );

        mockMvc.perform(post("/api/ai/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Explain photosynthesis\",\"sessionId\":99}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value("Photosynthesis converts light energy into chemical energy."))
                .andExpect(jsonPath("$.sessionId").value(0));

        verify(aiService, never()).processQuery(anyLong(), any());
        verify(aiService, times(1)).processAnonymousChat(any(AIQueryRequest.class));
    }

    @Test
    @DisplayName("P0-4: Authenticated POST /api/ai/chat uses principal user ID")
    void authenticatedChatUsesPrincipalUserId() throws Exception {
        User teacher = User.builder()
                .id(42L)
                .firstName("Ravi")
                .lastName("Kumar")
                .email("ravi@college.edu")
                .password("encoded")
                .role(User.Role.TEACHER)
                .enabled(true)
                .build();

        when(rateLimiterService.tryAcquire("user_42")).thenReturn(true);
        when(rateLimiterService.getRemainingRequests("user_42")).thenReturn(14);
        when(aiModelProvider.getProviderName()).thenReturn("Google Gemini");
        when(aiService.processQuery(eq(42L), any(AIQueryRequest.class))).thenReturn(
                AIQueryResponse.builder()
                        .id(901L)
                        .sessionId(12L)
                        .response("Lesson plan ready.")
                        .build()
        );

        mockMvc.perform(post("/api/ai/chat")
                        .with(user(teacher))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Help with OS lesson plan\",\"sessionId\":12}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value("Lesson plan ready."))
                .andExpect(jsonPath("$.sessionId").value(12))
                .andExpect(jsonPath("$.queryId").value(901));

        verify(aiService, times(1)).processQuery(eq(42L), any(AIQueryRequest.class));
        verify(aiService, never()).processAnonymousChat(any());
    }

    @Test
    @DisplayName("P0-4: Anonymous role == null orchestrator routes only to ChatAgent (never privileged agents)")
    void anonymousOrchestratorRoutesOnlyToChatAgent() {
        ChatAgent chatAgent = mock(ChatAgent.class);
        AttendanceAgent attendanceAgent = mock(AttendanceAgent.class);
        MarksAgent marksAgent = mock(MarksAgent.class);
        TimetableAgent timetableAgent = mock(TimetableAgent.class);
        StudentAgent studentAgent = mock(StudentAgent.class);
        TeacherAgent teacherAgent = mock(TeacherAgent.class);
        DeviceAgent deviceAgent = mock(DeviceAgent.class);
        ReportAgent reportAgent = mock(ReportAgent.class);
        VideoAgent videoAgent = mock(VideoAgent.class);
        QuizAgent quizAgent = mock(QuizAgent.class);

        when(chatAgent.handle(any(AgentRequest.class)))
                .thenReturn(AgentResponse.text("General educational response", "ChatAgent"));

        AIOrchestrator orchestrator = new AIOrchestrator(
                chatAgent, attendanceAgent, marksAgent, timetableAgent,
                studentAgent, teacherAgent, deviceAgent, reportAgent,
                videoAgent, quizAgent
        );

        AgentResponse resp = orchestrator.route(AgentRequest.builder()
                .userId(null)
                .role(null)
                .prompt("Turn on fan and show weak student attendance report")
                .build());

        assertEquals("ChatAgent", resp.getAgentName());
        verify(chatAgent, times(1)).handle(any(AgentRequest.class));
        verifyNoInteractions(attendanceAgent, marksAgent, timetableAgent, studentAgent, teacherAgent, deviceAgent, reportAgent, videoAgent, quizAgent);
    }

    @Test
    @DisplayName("P0-4: PromptProvider.getPrompt(null) returns base prompt safely without NPE")
    void promptProviderHandlesNullRole() {
        PromptProvider provider = new PromptProvider();
        String prompt = provider.getPrompt(null);
        assertNotNull(prompt);
        assertFalse(prompt.isBlank());
    }

    @Test
    @DisplayName("P0-4: AIServiceImpl.processAnonymousChat does not read User(27) or persist session")
    void anonymousServiceSkipsDbUserLookup() {
        AISessionRepository sessionRepo = mock(AISessionRepository.class);
        AIQueryRepository queryRepo = mock(AIQueryRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        AIOrchestrator orchestrator = mock(AIOrchestrator.class);

        when(orchestrator.route(any(AgentRequest.class)))
                .thenReturn(AgentResponse.text("Ohm's law is V = I * R.", "ChatAgent"));

        AIServiceImpl service = new AIServiceImpl(sessionRepo, queryRepo, userRepo, orchestrator);
        AIQueryRequest req = new AIQueryRequest();
        req.setPrompt("Explain why.");
        req.setConversationHistory(java.util.List.of(
                java.util.Map.of("role", "user", "text", "What is the boiling point of water?"),
                java.util.Map.of("role", "assistant", "text", "Water boils at 100 degrees Celsius.")
        ));

        AIQueryResponse res = service.processAnonymousChat(req);
        assertEquals("Ohm's law is V = I * R.", res.getResponse());
        assertNull(res.getSessionId());
        verify(orchestrator).route(argThat(ar -> ar.getConversationHistory() != null && ar.getConversationHistory().size() == 2));
        verifyNoInteractions(userRepo, sessionRepo, queryRepo);
    }
}

package com.finalYear.smartClassRoom.dto.request;

import com.finalYear.smartClassRoom.entity.AIQuery;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class AIQueryRequest {


    private Long sessionId;

    @NotBlank(message = "Prompt is required")
    private String prompt;

    private AIQuery.QueryType queryType = AIQuery.QueryType.GENERAL;


    private String subjectContext;


    private String sessionTitle;

    private List<Map<String, String>> conversationHistory;

    private Long classroomId;

    /** Server-verified flag set by AIController from SecurityContextHolder; never trust client JSON alone. */
    private boolean kioskAuthorized;
}
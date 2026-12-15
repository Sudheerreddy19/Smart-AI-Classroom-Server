package com.finalYear.smartClassRoom.service;

import com.finalYear.smartClassRoom.entity.AiDecision;
import com.finalYear.smartClassRoom.repository.AiDecisionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class AiAnalysisService {

    private final AiDecisionRepository aiDecisionRepository;

    public AiAnalysisService(AiDecisionRepository aiDecisionRepository) {
        this.aiDecisionRepository = aiDecisionRepository;
    }

    public AiDecision analyze(Double temperature,
                              Double humidity,
                              Integer light,
                              Integer airQuality,
                              Boolean motion) {

        return saveDecision(
                temperature,
                humidity,
                light,
                airQuality,
                motion,
                motion ? "ON" : "OFF",
                light < 300 ? "ON" : "OFF",
                motion ? "ON" : "OFF",
                "Rule-based decision"
        );
    }

    private AiDecision parseAndSave(String response,
                                    Double temp,
                                    Double hum,
                                    Integer light,
                                    Integer aq,
                                    Boolean motion) {

        String fan = "OFF";
        String lightAction = "OFF";
        String projector = "OFF";
        String reason = "";

        for (String line : response.split("\\R")) {

            line = line.trim();

            if (line.startsWith("Fan=")) {

                fan = line.substring(4).trim();

            } else if (line.startsWith("Light=")) {

                lightAction = line.substring(6).trim();

            } else if (line.startsWith("Projector=")) {

                projector = line.substring(10).trim();

            } else if (line.startsWith("Reason=")) {

                reason = line.substring(7).trim();
            }
        }

        return saveDecision(
                temp,
                hum,
                light,
                aq,
                motion,
                fan,
                lightAction,
                projector,
                reason
        );
    }

    private AiDecision saveDecision(Double temp,
                                    Double hum,
                                    Integer light,
                                    Integer aq,
                                    Boolean motion,
                                    String fan,
                                    String lightAction,
                                    String projector,
                                    String reason) {

        AiDecision decision = AiDecision.builder()
                .temperature(temp)
                .humidity(hum)
                .light(light)
                .airQuality(aq)
                .motion(motion)
                .fan(fan)
                .lightAction(lightAction)
                .projector(projector)
                .reason(reason)
                .build();

        return aiDecisionRepository.save(decision);
    }
}
package com.finalYear.smartClassRoom.ai.decision;

import com.finalYear.smartClassRoom.entity.Classroom;
import com.finalYear.smartClassRoom.entity.DeviceOverride;
import com.finalYear.smartClassRoom.entity.EnvironmentData;
import com.finalYear.smartClassRoom.repository.DeviceCommandRepository;
import com.finalYear.smartClassRoom.repository.DeviceRepository;
import com.finalYear.smartClassRoom.repository.EnvironmentDataRepository;
import com.finalYear.smartClassRoom.service.AuditLogService;
import com.finalYear.smartClassRoom.service.DeviceOverrideService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ClassroomAutomationEngineStage5Test {

    private DeviceRepository deviceRepository;
    private EnvironmentDataRepository environmentDataRepository;
    private DeviceCommandRepository deviceCommandRepository;
    private AuditLogService auditLogService;
    private DeviceOverrideService deviceOverrideService;
    private ClassroomAutomationEngine.CameraPresenceProvider cameraProvider;
    private AtomicReference<Instant> clockRef;
    private ClassroomAutomationEngine engine;
    private Classroom classroom;

    @BeforeEach
    void setUp() {
        deviceRepository = mock(DeviceRepository.class);
        environmentDataRepository = mock(EnvironmentDataRepository.class);
        deviceCommandRepository = mock(DeviceCommandRepository.class);
        auditLogService = mock(AuditLogService.class);
        deviceOverrideService = mock(DeviceOverrideService.class);
        cameraProvider = mock(ClassroomAutomationEngine.CameraPresenceProvider.class);

        when(deviceRepository.findByClassroom(any())).thenReturn(List.of());
        when(environmentDataRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(deviceCommandRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(deviceOverrideService.getActiveOverride(any(), any())).thenReturn(Optional.empty());

        clockRef = new AtomicReference<>(Instant.parse("2026-12-09T10:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override
            public Clock withZone(ZoneId zone) { return this; }
            @Override
            public Instant instant() { return clockRef.get(); }
        };

        engine = new ClassroomAutomationEngine(
                deviceRepository, environmentDataRepository, deviceCommandRepository,
                deviceOverrideService, auditLogService,
                24.0, 1700.0, 600L, 600L, 600L, 30L
        );
        engine.setCameraPresenceProvider(cameraProvider);
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "clock", mutableClock);
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "vacancyTimeoutSeconds", 600L);
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "cameraRetrySeconds", 30L);
        classroom = Classroom.builder().id(1L).roomNumber("LH-101").build();
    }

    private EnvironmentData telemetry(boolean motion, boolean gasLeak, double temp, int lightLevel) {
        return EnvironmentData.builder()
                .classroom(classroom)
                .motionDetected(motion)
                .roomState(motion ? "ACTIVE" : "IDLE")
                .gasLeak(gasLeak)
                .gasPpm(gasLeak ? 500.0 : 25.0)
                .temperature(temp)
                .lightLevel((double) lightLevel)
                .fanStatus("OFF")
                .lightStatus("OFF")
                .recordedAt(java.time.LocalDateTime.now(Clock.fixed(clockRef.get(), ZoneId.of("UTC"))))
                .build();
    }

    @Test
    @DisplayName("600s boundary, 10s verificationActive window, 30s retry, and 2 empty observations -> VACANT")
    void testVerificationBoundaryAndTwoEmptyObservations() {
        when(cameraProvider.checkPresence(1L)).thenAnswer(inv -> new ClassroomAutomationEngine.CameraPresenceResult(
                true, false, false, false, 0.0, clockRef.get(), "EMPTY", "req-" + clockRef.get().getEpochSecond(), 0, true, null
        ));

        // 1. PIR HIGH -> OCCUPIED
        engine.evaluateTelemetry(classroom, telemetry(true, false, 28.0, 2000));
        assertFalse(engine.isVerificationActive(1L));

        // 2. PIR LOW -> COUNTDOWN (overlay stays closed)
        engine.evaluateTelemetry(classroom, telemetry(false, false, 28.0, 2000));
        assertEquals("COUNTDOWN", engine.getOccupancyStatus(1L));
        assertFalse(engine.isVerificationActive(1L));

        // 3. Advance 599s -> still COUNTDOWN, no verification
        clockRef.set(clockRef.get().plusSeconds(599));
        engine.evaluateTelemetry(classroom, telemetry(false, false, 28.0, 2000));
        assertEquals("COUNTDOWN", engine.getOccupancyStatus(1L));
        assertFalse(engine.isVerificationActive(1L));

        // 4. Advance +1s (600s) -> 1st EMPTY -> VACANCY_PENDING & verificationActive=true for 10s
        clockRef.set(clockRef.get().plusSeconds(1));
        engine.evaluateTelemetry(classroom, telemetry(false, false, 28.0, 2000));
        assertEquals("VACANCY_PENDING", engine.getOccupancyStatus(1L));
        assertTrue(engine.isVerificationActive(1L));

        // 5. After 11s -> verificationActive expires; within 30s retry window -> still VACANCY_PENDING
        clockRef.set(clockRef.get().plusSeconds(11));
        assertFalse(engine.isVerificationActive(1L));
        engine.evaluateTelemetry(classroom, telemetry(false, false, 28.0, 2000));
        assertEquals("VACANCY_PENDING", engine.getOccupancyStatus(1L));

        // 6. After 30s -> 2nd distinct EMPTY -> VACANT
        clockRef.set(clockRef.get().plusSeconds(20));
        EnvironmentData d2 = telemetry(false, false, 28.0, 2000);
        d2.setFanStatus("ON");
        d2.setLightStatus("ON");
        engine.evaluateTelemetry(classroom, d2);
        assertEquals("VACANT", engine.getOccupancyStatus(1L));
        assertEquals("OFF", d2.getFanStatus());
        assertEquals("OFF", d2.getLightStatus());
    }

    @Test
    @DisplayName("PIR HIGH during countdown/verification cancels shutdown and respects manual override & gas emergency")
    void testPirCancelsPendingAndGasEmergencyOverrides() {
        when(cameraProvider.checkPresence(1L)).thenAnswer(inv -> new ClassroomAutomationEngine.CameraPresenceResult(
                false, false, false, false, 0.0, null, "CAMERA_UNAVAILABLE", null, 0, false, "offline"
        ));

        engine.evaluateTelemetry(classroom, telemetry(true, false, 28.0, 2000));
        engine.evaluateTelemetry(classroom, telemetry(false, false, 28.0, 2000));
        assertEquals("COUNTDOWN", engine.getOccupancyStatus(1L));

        // Manual FAN OFF during countdown is respected
        DeviceOverride fanOff = DeviceOverride.builder().classroom(classroom).deviceType("FAN").forcedState("OFF").active(true).build();
        when(deviceOverrideService.getActiveOverride(classroom, "FAN")).thenReturn(Optional.of(fanOff));
        EnvironmentData duringCountdown = telemetry(false, false, 28.0, 2000);
        engine.evaluateTelemetry(classroom, duringCountdown);
        assertEquals("OFF", duringCountdown.getFanStatus());

        // PIR HIGH cancels countdown/verification
        engine.evaluateTelemetry(classroom, telemetry(true, false, 28.0, 2000));
        assertEquals("OCCUPIED", engine.getOccupancyStatus(1L));
        assertFalse(engine.isVerificationActive(1L));

        // Gas emergency blocks automation
        var gasRes = engine.evaluateTelemetry(classroom, telemetry(true, true, 28.0, 2000));
        assertEquals("EMERGENCY_PROTECTION", gasRes.get(0).ruleName());
    }

    @Test
    @DisplayName("Before first PIR motion devices stay OFF and countdown does not start; first PIR HIGH activates devices")
    void testFirstMotionActivationBeforeAndAfter() {
        EnvironmentData initialLow = telemetry(false, false, 28.0, 2000);
        engine.evaluateTelemetry(classroom, initialLow);
        assertEquals("OFF", initialLow.getFanStatus());
        assertEquals("OFF", initialLow.getLightStatus());
        assertFalse(engine.isVerificationActive(1L));
        verify(cameraProvider, never()).checkPresence(1L);

        EnvironmentData firstHigh = telemetry(true, false, 28.0, 500);
        engine.evaluateTelemetry(classroom, firstHigh);
        assertEquals("OCCUPIED", engine.getOccupancyStatus(1L));
        assertEquals("ON", firstHigh.getFanStatus());
        assertEquals("ON", firstHigh.getLightStatus());
    }
}

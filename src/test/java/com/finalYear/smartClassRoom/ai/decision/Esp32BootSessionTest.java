package com.finalYear.smartClassRoom.ai.decision;

import com.finalYear.smartClassRoom.entity.Classroom;
import com.finalYear.smartClassRoom.repository.DeviceCommandRepository;
import com.finalYear.smartClassRoom.repository.DeviceRepository;
import com.finalYear.smartClassRoom.repository.EnvironmentDataRepository;
import com.finalYear.smartClassRoom.service.AuditLogService;
import com.finalYear.smartClassRoom.service.DeviceOverrideService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class Esp32BootSessionTest {

    private ClassroomAutomationEngine engine;
    private Classroom classroom;
    private DeviceRepository deviceRepo;
    private EnvironmentDataRepository envRepo;
    private DeviceCommandRepository cmdRepo;
    private DeviceOverrideService overrideService;
    private AuditLogService auditLogService;

    @BeforeEach
    void setUp() {
        deviceRepo = mock(DeviceRepository.class);
        envRepo = mock(EnvironmentDataRepository.class);
        cmdRepo = mock(DeviceCommandRepository.class);
        when(cmdRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        overrideService = mock(DeviceOverrideService.class);
        auditLogService = mock(AuditLogService.class);

        engine = new ClassroomAutomationEngine(
                deviceRepo, envRepo, cmdRepo, overrideService, auditLogService,
                25.0, 1700.0, 0L, 600L, 600L, 30L
        );

        classroom = new Classroom();
        classroom.setId(1L);
        classroom.setRoomNumber("LH-101");
    }

    @Test
    void normalBootAndDuplicateBootAreHandledSafely() {
        assertTrue(engine.handleBootSession(classroom, "boot-A", 1L));
        assertEquals("OCCUPIED", engine.getOccupancyStatus(1L));

        // Duplicate BOOT with same or lower seq is ignored
        assertFalse(engine.handleBootSession(classroom, "boot-A", 1L));
    }

    @Test
    void staleTelemetryAndStaleAckAreRejectedAfterNewBoot() {
        assertTrue(engine.handleBootSession(classroom, "boot-A", 1L));
        assertTrue(engine.validateBootTelemetry(1L, "boot-A", 2L));

        // New boot B replaces A
        assertTrue(engine.handleBootSession(classroom, "boot-B", 1L));
        assertFalse(engine.validateBootTelemetry(1L, "boot-A", 3L));
        assertFalse(engine.validateBootId(1L, "boot-A"));

        // Out-of-order seq for boot-B is rejected
        assertFalse(engine.validateBootTelemetry(1L, "boot-B", 1L));
        assertTrue(engine.validateBootTelemetry(1L, "boot-B", 2L));
        assertTrue(engine.validateBootId(1L, "boot-B"));
    }

    @Test
    void backendRestartRecoversActiveBootSessionWithout409Loop() {
        // Before any BOOT in fresh backend memory, telemetry with boot-A recovers cleanly
        assertTrue(engine.validateBootTelemetry(1L, "boot-A", 10L, 5L));
        // Subsequent older boot or older generation is now rejected
        assertFalse(engine.validateBootTelemetry(1L, "boot-OLD", 11L, 4L));
        assertFalse(engine.handleBootSession(classroom, "boot-OLD", 1L, 4L));
    }

    @Test
    void durableBootGenerationSurvivesSimulatedBackendRestart() {
        // Persist boot-gen5|5 in auditLogService
        org.mockito.Mockito.when(auditLogService.findLatestDetails("ESP32_BOOT_SESSION", "Classroom", 1L))
                .thenReturn(java.util.Optional.of("boot-gen5|5"));

        // Fresh engine instance (simulating backend restart with empty in-memory maps)
        ClassroomAutomationEngine restartedEngine = new ClassroomAutomationEngine(
                deviceRepo, envRepo, cmdRepo, overrideService, auditLogService,
                25.0, 1700.0, 0L, 600L, 600L, 30L
        );

        // Same generation telemetry is accepted after restart
        assertTrue(restartedEngine.validateBootTelemetry(1L, "boot-gen5", 1L, 5L));
        // Delayed older generation telemetry and BOOT are rejected after restart
        assertFalse(restartedEngine.validateBootTelemetry(1L, "boot-gen4", 2L, 4L));
        assertFalse(restartedEngine.handleBootSession(classroom, "boot-gen4", 1L, 4L));
        // Active bootId and bootGeneration are restored
        assertEquals("boot-gen5", restartedEngine.getActiveBootId(1L));
        assertEquals(5L, restartedEngine.getActiveBootGeneration(1L));
    }

    @Test
    void staleBootGenerationAckIsRejectedAndActiveAccepted() {
        assertTrue(engine.handleBootSession(classroom, "boot-gen5", 0L, 5L));
        assertFalse(engine.validateBootSession(1L, "boot-gen5", 4L));
        assertFalse(engine.validateBootSession(1L, "boot-gen4", 5L));
        assertTrue(engine.validateBootSession(1L, "boot-gen5", 5L));
    }

    @Test
    void newerGenerationBootCannotBeOverwrittenByOlderBoot() {
        assertTrue(engine.handleBootSession(classroom, "boot-gen6", 0L, 6L));
        assertFalse(engine.handleBootSession(classroom, "boot-gen5", 0L, 5L));
        assertEquals("boot-gen6", engine.getActiveBootId(1L));
        assertEquals(6L, engine.getActiveBootGeneration(1L));
    }

    @Test
    void freshBootClearsPreviousSessionManualOverrides() {
        assertTrue(engine.handleBootSession(classroom, "boot-gen7", 0L, 7L));
        verify(overrideService, times(1)).clearAllOverridesForClassroom(classroom);

        // Duplicate BOOT for same session must not clear overrides again
        assertFalse(engine.handleBootSession(classroom, "boot-gen7", 0L, 7L));
        verify(overrideService, times(1)).clearAllOverridesForClassroom(classroom);
    }
}

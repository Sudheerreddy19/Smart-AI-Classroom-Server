package com.finalYear.smartClassRoom.service;

import com.finalYear.smartClassRoom.dto.response.AttendanceSessionResponse;
import com.finalYear.smartClassRoom.entity.*;
import com.finalYear.smartClassRoom.repository.AttendanceSessionRepository;
import com.finalYear.smartClassRoom.repository.ScheduledAttendanceTriggerRepository;
import com.finalYear.smartClassRoom.repository.TimetableRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TimetableAttendanceSchedulingTest {

    private TimetableRepository timetableRepo;
    private ScheduledAttendanceTriggerRepository triggerRepo;
    private AttendanceSessionRepository sessionRepo;
    private AttendanceService attendanceService;
    private AuditLogService auditLogService;

    private Classroom classroom;
    private Subject subject;
    private Teacher teacher;
    private Timetable classSlot;
    private Timetable breakSlot;

    // Monday 2026-12-21 10:30 IST
    private static final Instant MON_10_30_IST = ZonedDateTime.of(
            2026, 12, 21, 10, 30, 0, 0, TimetableAttendanceSchedulingService.IST_ZONE
    ).toInstant();

    @BeforeEach
    void setUp() {
        timetableRepo = mock(TimetableRepository.class);
        triggerRepo = mock(ScheduledAttendanceTriggerRepository.class);
        sessionRepo = mock(AttendanceSessionRepository.class);
        attendanceService = mock(AttendanceService.class);
        auditLogService = mock(AuditLogService.class);

        classroom = new Classroom();
        classroom.setId(1L);
        classroom.setRoomNumber("LH-101");

        subject = new Subject();
        subject.setId(10L);

        teacher = new Teacher();
        teacher.setId(20L);

        classSlot = Timetable.builder()
                .id(100L)
                .classroom(classroom)
                .subject(subject)
                .teacher(teacher)
                .dayOfWeek(Timetable.DayOfWeek.MONDAY)
                .startTime(LocalTime.of(10, 0))
                .endTime(LocalTime.of(11, 0))
                .periodType(Timetable.PeriodType.CLASS)
                .published(true)
                .active(true)
                .build();

        breakSlot = Timetable.builder()
                .id(101L)
                .classroom(classroom)
                .subject(subject)
                .teacher(teacher)
                .dayOfWeek(Timetable.DayOfWeek.MONDAY)
                .startTime(LocalTime.of(11, 0))
                .endTime(LocalTime.of(11, 15))
                .periodType(Timetable.PeriodType.SHORT_BREAK)
                .published(true)
                .active(true)
                .build();

        when(triggerRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void midpointCalculationIsExact() {
        assertEquals(LocalTime.of(10, 30),
                TimetableAttendanceSchedulingService.calculateMidpoint(LocalTime.of(10, 0), LocalTime.of(11, 0)));
    }

    @Test
    void triggersAttendanceAtMidpointAndExcludesBreaks() {
        Clock clock = Clock.fixed(MON_10_30_IST, TimetableAttendanceSchedulingService.IST_ZONE);
        TimetableAttendanceSchedulingService service = new TimetableAttendanceSchedulingService(
                timetableRepo, triggerRepo, sessionRepo, attendanceService, auditLogService, clock);

        when(timetableRepo.findByActiveTrue()).thenReturn(List.of(classSlot, breakSlot));
        when(triggerRepo.findByTimetableIdAndTriggerDate(100L, LocalDate.of(2026, 12, 21))).thenReturn(Optional.empty());
        when(sessionRepo.findBySessionDate(LocalDate.of(2026, 12, 21))).thenReturn(List.of());
        when(attendanceService.startFaceAttendanceSession(any())).thenReturn(java.util.Map.of("sessionId", 555L));

        service.evaluateAndTriggerDuePeriods();

        verify(attendanceService, times(1)).startFaceAttendanceSession(any());
        verify(triggerRepo, times(1)).save(argThat(t ->
                t.getStatus() == ScheduledAttendanceTrigger.TriggerStatus.IN_PROGRESS
                        && Long.valueOf(555L).equals(t.getAttendanceSessionId())));
    }

    @Test
    void commandDuringClassBeforeMidpointSkipsOnlyThatPeriod() {
        Instant mon1010 = ZonedDateTime.of(2026, 12, 21, 10, 10, 0, 0,
                TimetableAttendanceSchedulingService.IST_ZONE).toInstant();
        Clock clock = Clock.fixed(mon1010, TimetableAttendanceSchedulingService.IST_ZONE);
        TimetableAttendanceSchedulingService service = new TimetableAttendanceSchedulingService(
                timetableRepo, triggerRepo, sessionRepo, attendanceService, auditLogService, clock);

        when(timetableRepo.findByActiveTrue()).thenReturn(List.of(classSlot, breakSlot));
        when(triggerRepo.findByTimetableIdAndTriggerDate(100L, LocalDate.of(2026, 12, 21))).thenReturn(Optional.empty());

        Optional<ScheduledAttendanceTrigger> skipped = service.skipActiveClassAttendanceForCommand(
                1L, "JARVIS", LocalDateTime.of(2026, 12, 21, 10, 10), "Turn off light");

        assertTrue(skipped.isPresent());
        assertEquals(ScheduledAttendanceTrigger.TriggerStatus.SKIPPED_COMMAND, skipped.get().getStatus());
        assertEquals("JARVIS", skipped.get().getCommandSource());

        // Later at 10:30 midpoint, persisted SKIPPED_COMMAND prevents triggering
        when(triggerRepo.findByTimetableIdAndTriggerDate(100L, LocalDate.of(2026, 12, 21)))
                .thenReturn(skipped);
        service.evaluateAndTriggerDuePeriods();
        verify(attendanceService, never()).startFaceAttendanceSession(any());
    }

    @Test
    void commandDuringBreakDoesNotSkipNextClass() {
        Clock clock = Clock.fixed(MON_10_30_IST, TimetableAttendanceSchedulingService.IST_ZONE);
        TimetableAttendanceSchedulingService service = new TimetableAttendanceSchedulingService(
                timetableRepo, triggerRepo, sessionRepo, attendanceService, auditLogService, clock);

        when(timetableRepo.findByActiveTrue()).thenReturn(List.of(classSlot, breakSlot));

        Optional<ScheduledAttendanceTrigger> skipped = service.skipActiveClassAttendanceForCommand(
                1L, "DASHBOARD", LocalDateTime.of(2026, 12, 21, 11, 5), "Turn on fan");

        assertTrue(skipped.isEmpty());
        verify(triggerRepo, never()).save(any());
    }
}

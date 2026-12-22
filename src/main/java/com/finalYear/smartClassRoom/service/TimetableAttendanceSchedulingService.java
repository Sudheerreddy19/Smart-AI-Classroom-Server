package com.finalYear.smartClassRoom.service;

import com.finalYear.smartClassRoom.dto.request.AttendanceSessionRequest;
import com.finalYear.smartClassRoom.entity.AttendanceSession;
import com.finalYear.smartClassRoom.entity.ScheduledAttendanceTrigger;
import com.finalYear.smartClassRoom.entity.Timetable;
import com.finalYear.smartClassRoom.repository.AttendanceSessionRepository;
import com.finalYear.smartClassRoom.repository.ScheduledAttendanceTriggerRepository;
import com.finalYear.smartClassRoom.repository.TimetableRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.List;
import java.util.Optional;

@Service
@Slf4j
public class TimetableAttendanceSchedulingService {

    public static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private final TimetableRepository timetableRepository;
    private final ScheduledAttendanceTriggerRepository triggerRepository;
    private final AttendanceSessionRepository attendanceSessionRepository;
    private final AttendanceService attendanceService;
    private final AuditLogService auditLogService;
    private final Clock clock;

    @Autowired
    public TimetableAttendanceSchedulingService(
            TimetableRepository timetableRepository,
            ScheduledAttendanceTriggerRepository triggerRepository,
            AttendanceSessionRepository attendanceSessionRepository,
            AttendanceService attendanceService,
            AuditLogService auditLogService) {
        this(timetableRepository, triggerRepository, attendanceSessionRepository,
                attendanceService, auditLogService, Clock.system(IST_ZONE));
    }

    public TimetableAttendanceSchedulingService(
            TimetableRepository timetableRepository,
            ScheduledAttendanceTriggerRepository triggerRepository,
            AttendanceSessionRepository attendanceSessionRepository,
            AttendanceService attendanceService,
            AuditLogService auditLogService,
            Clock clock) {
        this.timetableRepository = timetableRepository;
        this.triggerRepository = triggerRepository;
        this.attendanceSessionRepository = attendanceSessionRepository;
        this.attendanceService = attendanceService;
        this.auditLogService = auditLogService;
        this.clock = clock;
    }

    public static LocalTime calculateMidpoint(LocalTime startTime, LocalTime endTime) {
        long halfSeconds = Duration.between(startTime, endTime).getSeconds() / 2L;
        return startTime.plusSeconds(Math.max(0L, halfSeconds));
    }

    public static Timetable.DayOfWeek toTimetableDay(java.time.DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> Timetable.DayOfWeek.MONDAY;
            case TUESDAY -> Timetable.DayOfWeek.TUESDAY;
            case WEDNESDAY -> Timetable.DayOfWeek.WEDNESDAY;
            case THURSDAY -> Timetable.DayOfWeek.THURSDAY;
            case FRIDAY -> Timetable.DayOfWeek.FRIDAY;
            case SATURDAY -> Timetable.DayOfWeek.SATURDAY;
            default -> null;
        };
    }

    public boolean isWithinEffectiveDates(Timetable slot, LocalDate date) {
        if (slot.getEffectiveFrom() != null && date.isBefore(slot.getEffectiveFrom())) {
            return false;
        }
        if (slot.getEffectiveTo() != null && date.isAfter(slot.getEffectiveTo())) {
            return false;
        }
        return true;
    }

    @Transactional
    public Optional<ScheduledAttendanceTrigger> skipActiveClassAttendanceForCommand(
            Long classroomId, String commandSource, LocalDateTime commandReceivedAt, String reason) {
        if (classroomId == null) {
            return Optional.empty();
        }
        ZonedDateTime istNow = commandReceivedAt != null
                ? commandReceivedAt.atZone(IST_ZONE)
                : ZonedDateTime.now(clock.withZone(IST_ZONE));
        LocalDate today = istNow.toLocalDate();
        LocalTime nowTime = istNow.toLocalTime();
        Timetable.DayOfWeek dow = toTimetableDay(today.getDayOfWeek());
        if (dow == null) {
            return Optional.empty();
        }

        List<Timetable> activeClassSlots = timetableRepository.findByActiveTrue().stream()
                .filter(t -> t.isPublished())
                .filter(t -> t.getClassroom() != null && classroomId.equals(t.getClassroom().getId()))
                .filter(t -> t.getDayOfWeek() == dow)
                .filter(t -> t.getPeriodType() == Timetable.PeriodType.CLASS)
                .filter(t -> isWithinEffectiveDates(t, today))
                .filter(t -> t.getStartTime() != null && t.getEndTime() != null)
                .filter(t -> !nowTime.isBefore(t.getStartTime()) && !nowTime.isAfter(t.getEndTime()))
                .toList();

        if (activeClassSlots.isEmpty()) {
            return Optional.empty();
        }

        Timetable slot = activeClassSlots.get(0);
        ScheduledAttendanceTrigger trigger = triggerRepository
                .findByTimetableIdAndTriggerDate(slot.getId(), today)
                .orElseGet(() -> ScheduledAttendanceTrigger.builder()
                        .timetable(slot)
                        .classroomId(classroomId)
                        .triggerDate(today)
                        .scheduledTriggerTime(calculateMidpoint(slot.getStartTime(), slot.getEndTime()))
                        .status(ScheduledAttendanceTrigger.TriggerStatus.SCHEDULED)
                        .build());

        if (trigger.getStatus() == ScheduledAttendanceTrigger.TriggerStatus.SCHEDULED
                || trigger.getStatus() == ScheduledAttendanceTrigger.TriggerStatus.PENDING) {
            trigger.setStatus(ScheduledAttendanceTrigger.TriggerStatus.SKIPPED_COMMAND);
            trigger.setCommandSource(commandSource);
            trigger.setCommandReceivedAt(istNow.toLocalDateTime());
            trigger.setSkipReason(reason != null ? reason : "Authorized command received during class prior to attendance trigger");
            ScheduledAttendanceTrigger saved = triggerRepository.save(trigger);
            auditLogService.log("ATTENDANCE_SKIPPED_COMMAND", "Timetable", slot.getId(),
                    String.format("classroomId=%d source=%s receivedAt=%s reason=%s",
                            classroomId, commandSource, istNow.toLocalDateTime(), trigger.getSkipReason()));
            log.info("[AUTO-ATTENDANCE] Skipped period {} in classroom {} due to command from {}",
                    slot.getId(), classroomId, commandSource);
            return Optional.of(saved);
        }

        return Optional.of(trigger);
    }

    @Transactional
    public void evaluateAndTriggerDuePeriods() {
        ZonedDateTime istNow = ZonedDateTime.now(clock.withZone(IST_ZONE));
        LocalDate today = istNow.toLocalDate();
        LocalTime now = istNow.toLocalTime();
        Timetable.DayOfWeek dow = toTimetableDay(today.getDayOfWeek());
        if (dow == null) {
            return;
        }

        List<Timetable> todaySlots = timetableRepository.findByActiveTrue().stream()
                .filter(Timetable::isPublished)
                .filter(t -> t.getDayOfWeek() == dow)
                .filter(t -> isWithinEffectiveDates(t, today))
                .filter(t -> t.getClassroom() != null && t.getStartTime() != null && t.getEndTime() != null)
                .toList();

        for (Timetable slot : todaySlots) {
            Long classroomId = slot.getClassroom().getId();
            if (slot.getPeriodType() == Timetable.PeriodType.SHORT_BREAK
                    || slot.getPeriodType() == Timetable.PeriodType.LUNCH_BREAK
                    || slot.getPeriodType() == Timetable.PeriodType.FREE_PERIOD) {
                continue;
            }
            if (slot.getPeriodType() == Timetable.PeriodType.HOLIDAY
                    || slot.getPeriodType() == Timetable.PeriodType.CANCELLED) {
                continue;
            }

            if (now.isBefore(slot.getStartTime()) || now.isAfter(slot.getEndTime())) {
                continue;
            }

            LocalTime midpoint = calculateMidpoint(slot.getStartTime(), slot.getEndTime());
            if (now.isBefore(midpoint)) {
                continue;
            }

            Optional<ScheduledAttendanceTrigger> existingOpt =
                    triggerRepository.findByTimetableIdAndTriggerDate(slot.getId(), today);
            if (existingOpt.isPresent()) {
                ScheduledAttendanceTrigger.TriggerStatus st = existingOpt.get().getStatus();
                if (st != ScheduledAttendanceTrigger.TriggerStatus.SCHEDULED
                        && st != ScheduledAttendanceTrigger.TriggerStatus.PENDING) {
                    continue;
                }
            }

            boolean sessionExists = attendanceSessionRepository.findBySessionDate(today).stream()
                    .anyMatch(s -> s.getClassroom() != null
                            && classroomId.equals(s.getClassroom().getId())
                            && s.getTimetable() != null
                            && slot.getId().equals(s.getTimetable().getId()));
            if (sessionExists) {
                continue;
            }

            ScheduledAttendanceTrigger trigger = existingOpt.orElseGet(() -> ScheduledAttendanceTrigger.builder()
                    .timetable(slot)
                    .classroomId(classroomId)
                    .triggerDate(today)
                    .scheduledTriggerTime(midpoint)
                    .status(ScheduledAttendanceTrigger.TriggerStatus.TRIGGERED)
                    .build());

            try {
                AttendanceSessionRequest req = new AttendanceSessionRequest();
                req.setSubjectId(slot.getSubject().getId());
                req.setClassroomId(classroomId);
                req.setTeacherId(slot.getTeacher().getId());
                req.setTimetableId(slot.getId());
                req.setSessionDate(today);
                req.setStartTime(now);
                var started = attendanceService.startFaceAttendanceSession(req);
                trigger.setStatus(ScheduledAttendanceTrigger.TriggerStatus.IN_PROGRESS);
                if (started != null) {
                    Object sid = started.getOrDefault("sessionId", started.get("id"));
                    if (sid instanceof Number n) {
                        trigger.setAttendanceSessionId(n.longValue());
                    }
                }
                triggerRepository.save(trigger);
                auditLogService.log("ATTENDANCE_AUTO_TRIGGERED", "Timetable", slot.getId(),
                        String.format("classroomId=%d midpoint=%s", classroomId, midpoint));
            } catch (Exception e) {
                trigger.setStatus(ScheduledAttendanceTrigger.TriggerStatus.FAILED);
                trigger.setSkipReason(e.getMessage());
                triggerRepository.save(trigger);
                log.error("[AUTO-ATTENDANCE] Failed to trigger session for timetable={}: {}", slot.getId(), e.getMessage());
            }
        }
    }
}

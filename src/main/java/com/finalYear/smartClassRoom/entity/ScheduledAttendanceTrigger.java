package com.finalYear.smartClassRoom.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

@Entity
@Table(
        name = "scheduled_attendance_triggers",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_trigger_timetable_date", columnNames = {"timetable_id", "trigger_date"})
        },
        indexes = {
                @Index(name = "idx_trigger_classroom_date", columnList = "classroom_id, trigger_date"),
                @Index(name = "idx_trigger_status", columnList = "status")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ScheduledAttendanceTrigger {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "timetable_id", nullable = false)
    private Timetable timetable;

    @Column(name = "classroom_id", nullable = false)
    private Long classroomId;

    @Column(name = "trigger_date", nullable = false)
    private LocalDate triggerDate;

    @Column(name = "scheduled_trigger_time", nullable = false)
    private LocalTime scheduledTriggerTime;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    private TriggerStatus status;

    @Column(name = "attendance_session_id")
    private Long attendanceSessionId;

    @Column(name = "command_source", length = 60)
    private String commandSource;

    @Column(name = "command_received_at")
    private LocalDateTime commandReceivedAt;

    @Column(name = "skip_reason", length = 500)
    private String skipReason;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    public enum TriggerStatus {
        SCHEDULED,
        PENDING,
        TRIGGERED,
        IN_PROGRESS,
        COMPLETED,
        SKIPPED_COMMAND,
        SKIPPED_BREAK,
        SKIPPED_HOLIDAY,
        CANCELLED,
        MISSED,
        CAMERA_UNAVAILABLE,
        FAILED
    }
}

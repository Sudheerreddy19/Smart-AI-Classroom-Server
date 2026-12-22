package com.finalYear.smartClassRoom.repository;

import com.finalYear.smartClassRoom.entity.ScheduledAttendanceTrigger;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface ScheduledAttendanceTriggerRepository extends JpaRepository<ScheduledAttendanceTrigger, Long> {

    Optional<ScheduledAttendanceTrigger> findByTimetableIdAndTriggerDate(Long timetableId, LocalDate triggerDate);

    List<ScheduledAttendanceTrigger> findByTriggerDateOrderByScheduledTriggerTimeAsc(LocalDate triggerDate);

    List<ScheduledAttendanceTrigger> findByClassroomIdAndTriggerDateOrderByScheduledTriggerTimeAsc(Long classroomId, LocalDate triggerDate);
}

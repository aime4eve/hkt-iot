package com.hkt.devicehub.domain.repository;

import com.hkt.devicehub.domain.alarm.AlarmEvent;
import com.hkt.devicehub.domain.alarm.AlarmEventSource;
import com.hkt.devicehub.domain.model.DeviceProject;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Optional;

/**
 * Derived queries only, each pinned to an existing plan Task 10 need (YAGNI —
 * add more only when a consumer actually requires them; console views and the
 * Task 11 monitor will extend this deliberately). Derived-query correctness is
 * exercised for real on the dev compose DB in the fresh-database Flyway smoke;
 * unit tests deliberately do not mock Spring Data internals.
 */
public interface AlarmEventRepository extends JpaRepository<AlarmEvent, Long> {

    /**
     * Storm-aggregation window re-seed (plan Task 10, uses
     * idx_alarm_events_source_device): recent alarm volume for the same
     * source and device. The in-process aggregation window is keyed by the
     * NOTIFY_REQUEST dedup-key, which is not persisted (P-3 single-instance);
     * after a restart that window is cold, and this count is the closest
     * DB-side proxy — it keeps suppressing a storm that predates the restart.
     */
    long countBySourceAndDeviceIdAndCreatedAtAfter(AlarmEventSource source, Long deviceId, Instant after);

    /**
     * Semantic dedup for the Task 11 silence/integration alarms (plan Task
     * 11 ruling: "DB 背书非内存" — a restart must not re-raise an alert the
     * dedup window already covers): whether an alarm of the given source for
     * the given device was persisted inside the dedup window. Indexed by
     * idx_alarm_events_source_device.
     */
    boolean existsBySourceAndDeviceIdAndCreatedAtAfter(AlarmEventSource source, Long deviceId, Instant after);

    /**
     * Semantic dedup for the project-wide silence alarm (plan Task 11):
     * project-level events carry a NULL device_id, so the device-keyed query
     * above cannot see them — this project-keyed variant is their dedup
     * anchor. Also served by idx_alarm_events_source_device (source prefix).
     */
    boolean existsBySourceAndProjectAndCreatedAtAfter(AlarmEventSource source, DeviceProject project, Instant after);

    /**
     * Resolution sweep (plan Task 11 ruling: "按最后一个 SILENT 之后无
     * RESOLVED 判"): the newest DEVICE_SILENT / DEVICE_SILENT_RESOLVED row
     * of a device. The monitor resolves when the SILENT row outranks the
     * RESOLVED row (createdAt, then id as the same-timestamp tiebreaker).
     */
    Optional<AlarmEvent> findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
            AlarmEventSource source, Long deviceId);
}

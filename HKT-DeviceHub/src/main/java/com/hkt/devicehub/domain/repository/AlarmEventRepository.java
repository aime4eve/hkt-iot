package com.hkt.devicehub.domain.repository;

import com.hkt.devicehub.domain.alarm.AlarmEvent;
import com.hkt.devicehub.domain.alarm.AlarmEventSource;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;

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
}

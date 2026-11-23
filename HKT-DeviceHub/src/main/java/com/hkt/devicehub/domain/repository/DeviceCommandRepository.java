package com.hkt.devicehub.domain.repository;

import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import com.hkt.devicehub.domain.model.DeviceProject;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Derived queries only, each pinned to an existing plan Task 4/6 need
 * (YAGNI — add more only when a service actually requires them).
 * Derived-query correctness is exercised for real on the dev compose DB in
 * Task 8 (fresh-database Flyway smoke); unit tests deliberately do not mock
 * Spring Data internals.
 */
public interface DeviceCommandRepository extends JpaRepository<DeviceCommand, Long> {

    /** Device command history, newest first (uses idx_device_commands_device). */
    Page<DeviceCommand> findByDeviceIdOrderByCreatedAtDesc(Long deviceId, Pageable pageable);

    /** Device command history filtered by status (spec §4 list endpoint status= param). */
    Page<DeviceCommand> findByDeviceIdAndStatusInOrderByCreatedAtDesc(Long deviceId,
                                                                      Collection<DeviceCommandStatus> statuses,
                                                                      Pageable pageable);

    /**
     * Supersede lookup (Task 4): same device, same command, still in flight —
     * PENDING or SENT (spec §5.1 non-terminal states; terminal ones never
     * revive, so they must never be cancelled or superseded).
     */
    List<DeviceCommand> findByDeviceIdAndCommandAndStatusIn(Long deviceId,
                                                            String command,
                                                            Collection<DeviceCommandStatus> statuses);

    /**
     * Global command list across every device of one project (plan Task 9,
     * 2026-11-22 option-A ruling: ops/console read-only endpoint
     * {@code GET /api/v1/commands}). The scope is the {@code X-Project}
     * project itself — DeviceCommand carries no association to
     * RegisteredDevice (repo-wide plain-id style), so the project filter is a
     * comma cross-join resolved in the WHERE clause (identical SQL plan to an
     * INNER JOIN ON, valid on every Hibernate version this repo could run).
     *
     * <p>Optional filters use the {@code (:x IS NULL OR …)} shape already
     * proven by {@code RegisteredDeviceRepository.search} on this exact
     * stack. Parameter names deliberately avoid JPQL reserved words
     * ({@code createdFrom/createdTo}, never {@code from/to}) — a reserved-word
     * parameter name parses but silently binds wrong (livestock lesson #8).
     * A {@code deviceId} belonging to another project simply matches no row
     * (empty page) — a list-type filter must not 404 and must not leak
     * cross-project existence. Sort rides on the {@link Pageable}
     * (createdAt DESC, {@code OffsetPageRequest}).</p>
     */
    /**
     * Global ops list (Task 9 A 案). NATIVE query with explicit
     * {@code CAST(:x AS type)} — MR-4 review D3 real-DB gate caught the JPQL
     * form failing on Postgres with 42P18 "could not determine data type of
     * parameter": a NULL-bound timestamp/long parameter inside
     * {@code (? IS NULL OR …)} gives the driver nothing to infer the type
     * from (mock tests can never surface this). The CAST pins the type
     * regardless of the binding. Count query mirrors the filters.
     */
    @Query(value = """
            SELECT c.* FROM device_commands c JOIN registered_devices d ON c.device_id = d.id
            WHERE d.project = :project
              AND (CAST(:deviceId AS bigint) IS NULL OR c.device_id = :deviceId)
              AND (CAST(:command AS text) IS NULL OR c.command = :command)
              AND (CAST(:createdFrom AS timestamptz) IS NULL OR c.created_at >= :createdFrom)
              AND (CAST(:createdTo AS timestamptz) IS NULL OR c.created_at <= :createdTo)
            ORDER BY c.created_at DESC, c.id DESC
            """,
            countQuery = """
            SELECT count(*) FROM device_commands c JOIN registered_devices d ON c.device_id = d.id
            WHERE d.project = :project
              AND (CAST(:deviceId AS bigint) IS NULL OR c.device_id = :deviceId)
              AND (CAST(:command AS text) IS NULL OR c.command = :command)
              AND (CAST(:createdFrom AS timestamptz) IS NULL OR c.created_at >= :createdFrom)
              AND (CAST(:createdTo AS timestamptz) IS NULL OR c.created_at <= :createdTo)
            """,
            nativeQuery = true)
    Page<DeviceCommand> searchAll(@Param("project") String project,
                                  @Param("deviceId") Long deviceId,
                                  @Param("command") String command,
                                  @Param("createdFrom") Instant createdFrom,
                                  @Param("createdTo") Instant createdTo,
                                  Pageable pageable);

    /**
     * Status-filtered variant of {@link #searchAll} (same native+CAST
     * treatment; the status collection cannot use the {@code (:x IS NULL OR
     * …)} shape — an IN predicate has no null binding, so the service picks
     * this method only when the filter is non-empty).
     */
    @Query(value = """
            SELECT c.* FROM device_commands c JOIN registered_devices d ON c.device_id = d.id
            WHERE d.project = :project
              AND (CAST(:deviceId AS bigint) IS NULL OR c.device_id = :deviceId)
              AND (CAST(:command AS text) IS NULL OR c.command = :command)
              AND (CAST(:createdFrom AS timestamptz) IS NULL OR c.created_at >= :createdFrom)
              AND (CAST(:createdTo AS timestamptz) IS NULL OR c.created_at <= :createdTo)
              AND c.status IN (:statuses)
            ORDER BY c.created_at DESC, c.id DESC
            """,
            countQuery = """
            SELECT count(*) FROM device_commands c JOIN registered_devices d ON c.device_id = d.id
            WHERE d.project = :project
              AND (CAST(:deviceId AS bigint) IS NULL OR c.device_id = :deviceId)
              AND (CAST(:command AS text) IS NULL OR c.command = :command)
              AND (CAST(:createdFrom AS timestamptz) IS NULL OR c.created_at >= :createdFrom)
              AND (CAST(:createdTo AS timestamptz) IS NULL OR c.created_at <= :createdTo)
              AND c.status IN (:statuses)
            """,
            nativeQuery = true)
    Page<DeviceCommand> searchAllWithStatuses(@Param("project") String project,
                                              @Param("deviceId") Long deviceId,
                                              @Param("command") String command,
                                              @Param("createdFrom") Instant createdFrom,
                                              @Param("createdTo") Instant createdTo,
                                              @Param("statuses") Collection<String> statuses,
                                              Pageable pageable);

    /** Lookup by ThingsBoard persistent RPC id (uses idx_device_commands_tbrpc). */
    Optional<DeviceCommand> findByTbRpcId(UUID tbRpcId);

    /** Reaper scan for in-flight commands (PENDING/SENT, spec §7.3). */
    List<DeviceCommand> findByStatusIn(Collection<DeviceCommandStatus> statuses);

    /** Zombie sweep: enqueued never happened — no tb_rpc_id, older than the 2 min requeue window (plan Task 6). */
    List<DeviceCommand> findByStatusAndTbRpcIdIsNullAndCreatedAtBefore(DeviceCommandStatus status, Instant cutoff);

    /**
     * Task 7 ACK attribution (spec §5.3, MR-4 review B3 ruling 2026-11-23):
     * FIFO-oldest — the device's SENT row with the smallest sent_at. TB's
     * device actor AND the NS device queue are per-device FIFO, so the first
     * ACK after an uplink window belongs to the earliest frame still
     * attributed to this device; newest-first mis-attributed old frames'
     * ACKs onto newer rows (false ACKED + a write-back of a config the
     * device may never have received). sent_at IS NULL rows are excluded
     * (a NULL would sort first on Postgres and permanently block matching
     * for the device). Ties on sent_at resolve non-deterministically — a
     * declared precision loss of the weak ACK association (firmware F3,
     * ACK echo, is the future exact fix).
     */
    Optional<DeviceCommand> findFirstByDeviceIdAndStatusAndSentAtIsNotNullOrderBySentAtAsc(
            Long deviceId, DeviceCommandStatus status);

    /**
     * Reaper idempotent reconcile (MR-4 review B2): ACKED setReportConfig
     * rows whose device expected-interval column drifted from the payload
     * (crash between the matcher's CAS and the column write-back) get the
     * column re-written — see {@code CommandReaper.reconcileExpectedIntervals}.
     */
    List<DeviceCommand> findByStatusAndCommand(DeviceCommandStatus status, String command);

    /**
     * Task 7 CAS transition SENT → ACKED for the AckMatcher (spec §5.1
     * terminal-no-revival): the status is re-checked inside the atomic
     * UPDATE, so a row the Reaper has already judged UNACKED (or moved
     * anywhere else) can never be resurrected, and of two concurrent writers
     * only the one that matched status=SENT wins — returns 1; the loser
     * returns 0 and must stand down. {@code ackedAt} = the ACK frame time
     * (frame ts); {@code now} = {@code updated_at} is set explicitly because
     * a JPQL bulk update bypasses {@code @PreUpdate} (application-side clock
     * keeps the single-clock baseline, spec §7.3 v3.3). Own transaction —
     * the dispatcher hot path has none
     * ({@code TelemetryFrameRecordRepository.insertIgnoreConflict} precedent).
     */
    @Transactional
    @Modifying
    @Query("""
            UPDATE DeviceCommand c
            SET c.status = :newStatus, c.ackedAt = :ackedAt, c.updatedAt = :now
            WHERE c.id = :id AND c.status = :expectedStatus
            """)
    int casTransitionToAcked(@Param("id") Long id,
                             @Param("expectedStatus") DeviceCommandStatus expectedStatus,
                             @Param("newStatus") DeviceCommandStatus newStatus,
                             @Param("ackedAt") Instant ackedAt,
                             @Param("now") Instant now);

    /**
     * MR-4 review B1: the Reaper's SENT → UNACKED judgment must be a CAS,
     * not a whole-entity save — the loaded row is a detached round-start
     * snapshot and a plain merge would overwrite an ACKED status (plus
     * acked_at) that the AckMatcher wrote mid-scan ("UNACKED yet write-back
     * done" violates spec §5.1 terminal-no-revival). Returns 1 when this
     * call performed the transition; 0 means the row moved elsewhere first
     * (ACKED by the matcher) and the Reaper must stand down.
     */
    @Transactional
    @Modifying
    @Query("""
            UPDATE DeviceCommand c
            SET c.status = 'UNACKED', c.updatedAt = :now
            WHERE c.id = :id AND c.status = 'SENT'
            """)
    int casTransitionToUnacked(@Param("id") Long id, @Param("now") Instant now);
}

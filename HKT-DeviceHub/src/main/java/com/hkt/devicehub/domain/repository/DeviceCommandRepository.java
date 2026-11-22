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
    @Query("""
            SELECT c FROM DeviceCommand c, RegisteredDevice d
            WHERE c.deviceId = d.id AND d.project = :project
              AND (:deviceId IS NULL OR c.deviceId = :deviceId)
              AND (:command IS NULL OR c.command = :command)
              AND (:createdFrom IS NULL OR c.createdAt >= :createdFrom)
              AND (:createdTo IS NULL OR c.createdAt <= :createdTo)
            """)
    Page<DeviceCommand> searchAll(@Param("project") DeviceProject project,
                                  @Param("deviceId") Long deviceId,
                                  @Param("command") String command,
                                  @Param("createdFrom") Instant createdFrom,
                                  @Param("createdTo") Instant createdTo,
                                  Pageable pageable);

    /**
     * Status-filtered variant of {@link #searchAll}. The status collection
     * cannot use the {@code (:x IS NULL OR …)} shape (an IN predicate has no
     * null binding and an empty collection renders invalid SQL
     * {@code in ()}), so — exactly like the paired per-device finders above —
     * the service picks this method only when the filter is non-empty, and
     * the collection is guaranteed non-empty here.
     */
    @Query("""
            SELECT c FROM DeviceCommand c, RegisteredDevice d
            WHERE c.deviceId = d.id AND d.project = :project
              AND (:deviceId IS NULL OR c.deviceId = :deviceId)
              AND (:command IS NULL OR c.command = :command)
              AND (:createdFrom IS NULL OR c.createdAt >= :createdFrom)
              AND (:createdTo IS NULL OR c.createdAt <= :createdTo)
              AND c.status IN :statuses
            """)
    Page<DeviceCommand> searchAllWithStatuses(@Param("project") DeviceProject project,
                                              @Param("deviceId") Long deviceId,
                                              @Param("command") String command,
                                              @Param("createdFrom") Instant createdFrom,
                                              @Param("createdTo") Instant createdTo,
                                              @Param("statuses") Collection<DeviceCommandStatus> statuses,
                                              Pageable pageable);

    /** Lookup by ThingsBoard persistent RPC id (uses idx_device_commands_tbrpc). */
    Optional<DeviceCommand> findByTbRpcId(UUID tbRpcId);

    /** Reaper scan for in-flight commands (PENDING/SENT, spec §7.3). */
    List<DeviceCommand> findByStatusIn(Collection<DeviceCommandStatus> statuses);

    /** Zombie sweep: enqueued never happened — no tb_rpc_id, older than the 2 min requeue window (plan Task 6). */
    List<DeviceCommand> findByStatusAndTbRpcIdIsNullAndCreatedAtBefore(DeviceCommandStatus status, Instant cutoff);

    /**
     * Task 7 ACK attribution (spec §5.3): the device's most recently sent
     * SENT row (max sent_at) — an ACK frame in the window belongs to this
     * one. Ties on sent_at resolve non-deterministically, a declared
     * precision loss of the weak ACK association (spec §5.3; firmware F3
     * would make the association exact).
     */
    Optional<DeviceCommand> findFirstByDeviceIdAndStatusOrderBySentAtDesc(Long deviceId,
                                                                          DeviceCommandStatus status);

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
}

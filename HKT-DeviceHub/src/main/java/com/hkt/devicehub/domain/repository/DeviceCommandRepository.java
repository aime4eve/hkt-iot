package com.hkt.devicehub.domain.repository;

import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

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

    /** Lookup by ThingsBoard persistent RPC id (uses idx_device_commands_tbrpc). */
    Optional<DeviceCommand> findByTbRpcId(UUID tbRpcId);

    /** Reaper scan for in-flight commands (PENDING/SENT, spec §7.3). */
    List<DeviceCommand> findByStatusIn(Collection<DeviceCommandStatus> statuses);

    /** Zombie sweep: enqueued never happened — no tb_rpc_id, older than the 2 min requeue window (plan Task 6). */
    List<DeviceCommand> findByStatusAndTbRpcIdIsNullAndCreatedAtBefore(DeviceCommandStatus status, Instant cutoff);
}

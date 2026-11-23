package com.hkt.devicehub.domain.model;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Construction and default-value checks for the device_commands entity.
 * Column-level truth is the V7 DDL; persistence itself is exercised on the
 * dev compose DB in Task 8 (fresh-database Flyway smoke).
 */
class DeviceCommandTest {

    @Test
    void newCommandDefaultsMatchV7ColumnDefaults() {
        DeviceCommand command = new DeviceCommand();
        assertEquals(DeviceCommandStatus.PENDING, command.getStatus(),
                "V7 DEFAULT 'PENDING' is mirrored as the Java-side default");
        assertEquals("{}", command.getPayload(),
                "V7 DEFAULT '{}' is mirrored as the Java-side default");
        // created_at / updated_at are assigned by @PrePersist at flush time,
        // not at construction — same behavior as RegisteredDevice.
        assertNull(command.getCreatedAt());
        assertNull(command.getUpdatedAt());
        assertNull(command.getTbRpcId(), "tb_rpc_id is NULL until enqueue (zombie-sweep predicate)");
        assertNull(command.getOperator(), "V10 operator is NULL until it is set at creation (write-once column)");
    }

    @Test
    void storesAllColumnsRoundTrip() {
        DeviceCommand command = new DeviceCommand();
        UUID rpcId = UUID.fromString("0e6b3a2e-6f5c-4b1e-9a5d-3c7f8a1b2d4e");
        Instant now = Instant.parse("2026-11-22T08:00:00Z");

        command.setId(42L);
        command.setDeviceId(7L);
        command.setCommand("setReportConfig");
        command.setPayload("{\"idleReportIntervalMinutes\":15,\"runMode\":0}");
        command.setStatus(DeviceCommandStatus.SENT);
        command.setTbRpcId(rpcId);
        command.setCorrelationId("0007");
        command.setOperator("ops-0007");
        command.setScheduledAt(null); // NULL = immediate (reserved column)
        command.setExpectedIntervalAtCreation(3600L);
        command.setSentAt(now);
        command.setAckedAt(null);
        command.setFailureReason(null);
        command.setSupersededBy(null);
        command.setCreatedAt(now);
        command.setUpdatedAt(now);

        assertEquals(42L, command.getId());
        assertEquals(7L, command.getDeviceId());
        assertEquals("setReportConfig", command.getCommand());
        assertEquals("{\"idleReportIntervalMinutes\":15,\"runMode\":0}", command.getPayload());
        assertEquals(DeviceCommandStatus.SENT, command.getStatus());
        assertEquals(rpcId, command.getTbRpcId());
        assertEquals("0007", command.getCorrelationId());
        assertEquals("ops-0007", command.getOperator());
        assertNull(command.getScheduledAt());
        assertEquals(3600L, command.getExpectedIntervalAtCreation());
        assertEquals(now, command.getSentAt());
        assertNull(command.getAckedAt());
        assertNull(command.getFailureReason());
        assertNull(command.getSupersededBy());
        assertEquals(now, command.getCreatedAt());
        assertEquals(now, command.getUpdatedAt());
    }
}

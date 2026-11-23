package com.hkt.devicehub.domain.model;

/**
 * Lifecycle of a downlink device command (spec §5.1, mapped onto ThingsBoard
 * persistent RPC states).
 *
 * <p>Non-terminal: {@link #PENDING}, {@link #SENT}.</p>
 *
 * <p>Terminal (never revived; a retry is always a new command so the audit
 * chain stays complete): {@link #ACKED}, {@link #UNACKED}, {@link #FAILED},
 * {@link #EXPIRED}, {@link #CANCELLED}, {@link #SUPERSEDED}.</p>
 *
 * <p>Semantics (spec §5.1): PENDING covers TB QUEUED; SENT = TB DELIVERED
 * (module received the frame); TB SENT (gateway sent, not confirmed) stays a
 * PENDING observation state. UNACKED is NOT a failure — it means the outcome
 * is unknown (the firmware ACK only proves frame receipt; a frame failing TLV
 * validation is silently dropped and also shows up as UNACKED). Business-side
 * confirmation relies on the 0x39 read-back, not on this state.</p>
 *
 * <p>This set must stay exactly in sync with the CHECK constraint in
 * {@code V7__device_commands.sql} (spec §5.2 DDL); DeviceCommandStatusTest
 * pins that reconciliation.</p>
 */
public enum DeviceCommandStatus {
    PENDING,
    SENT,
    ACKED,
    UNACKED,
    FAILED,
    EXPIRED,
    CANCELLED,
    SUPERSEDED
}

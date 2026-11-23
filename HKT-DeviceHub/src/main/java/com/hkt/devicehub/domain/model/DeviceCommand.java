package com.hkt.devicehub.domain.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * One downlink command to a device, persisted before enqueueing to the
 * ThingsBoard persistent RPC queue (spec §5.2; the DDL in
 * {@code V7__device_commands.sql} is the column-level golden source).
 *
 * <p>Design notes:</p>
 * <ul>
 *   <li>{@code command} is carried as the raw wire name string (e.g.
 *       "setReportConfig"), NOT as the enum in
 *       {@code application.command.CommandType}: the domain layer must not
 *       depend on the application layer. Task 4 (CommandService) does the
 *       mapping at the boundary.</li>
 *   <li>{@code payload} is the validated JSON document carried as a String on
 *       a jsonb column — same precedent as {@link RegisteredDevice#getCapabilities()}.</li>
 *   <li>{@code deviceId} / {@code supersededBy} are plain id references, no
 *       JPA associations (repo-wide style; Flyway owns the FKs).</li>
 *   <li>TIMESTAMPTZ columns map to {@link Instant}, matching the
 *       {@link RegisteredDevice} precedent.</li>
 *   <li>{@code expectedIntervalAtCreation} is the v3.2 snapshot column: the
 *       device expected reporting interval (seconds) taken at command
 *       creation; the ACK window formula reads this snapshot, not the device
 *       current column (which ACKED write-back would drift).</li>
 * </ul>
 */
@Entity
@Table(name = "device_commands")
@Getter
@Setter
public class DeviceCommand {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "device_id", nullable = false)
    private Long deviceId;

    /** Wire command name (spec §4); String by design — see class javadoc. */
    @Column(name = "command", nullable = false)
    private String command;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "jsonb")
    private String payload = "{}";

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private DeviceCommandStatus status = DeviceCommandStatus.PENDING;

    /** ThingsBoard persistent RPC id; NULL until the command is enqueued. */
    @Column(name = "tb_rpc_id")
    private UUID tbRpcId;

    /** Audit id: downlink frame seq; not a match key (spec §5.3). */
    @Column(name = "correlation_id")
    private String correlationId;

    /**
     * Issuer trace (V10): the sanitized {@code X-Operator} request header at
     * creation, NULL when the caller sent none. Write-once —
     * {@code updatable = false} keeps the column out of every UPDATE, so no
     * later whole-entity save (Reaper sync, AckMatcher, cancel) can rewrite
     * who issued the command.
     */
    @Column(name = "operator", length = 64, updatable = false)
    private String operator;

    /** NULL = immediate execution (reserved for later phases). */
    @Column(name = "scheduled_at")
    private Instant scheduledAt;

    @Column(name = "expected_interval_at_creation", nullable = false)
    private Long expectedIntervalAtCreation;

    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(name = "acked_at")
    private Instant ackedAt;

    @Column(name = "failure_reason")
    private String failureReason;

    /** Id of the command that superseded this one (self-reference, FK in V7). */
    @Column(name = "superseded_by")
    private Long supersededBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }
}

package com.hkt.devicehub.domain.alarm;

import com.hkt.devicehub.domain.model.DeviceProject;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * One persisted alarm event ({@code alarm_events}, V8 — spec §5.6 v3.1/v3.2
 * single-table design; the migration DDL is the column-level golden source).
 * Every alarm is persisted BEFORE the NOTIFY_REQUEST publish is attempted
 * ("先落库再发布"): the row is the audit floor and the console observation
 * surface while the L2 notification center (l2/svc-suite#2) is not live.
 *
 * <p>Design notes:</p>
 * <ul>
 *   <li>{@code detail} is a per-source JSON document carried as a String on a
 *       jsonb column — same precedent as
 *       {@code DeviceCommand#getPayload()} (domain/model). The shape is owned
 *       by the producing publisher method.</li>
 *   <li>{@code deviceId} / {@code project} are nullable: platform-scoped
 *       sources (INTEGRATION) carry neither.</li>
 *   <li>The NOTIFY_REQUEST dedup-key is deliberately NOT a column (plan Task
 *       10, P-3 single-instance): the storm-aggregation window lives in
 *       publisher process memory, keyed by the payload dedup-key.</li>
 *   <li>TIMESTAMPTZ columns map to {@link Instant}, matching the
 *       DeviceCommand precedent; the application-side clock writes
 *       {@code created_at} (@PrePersist) — no DB-now() second clock source
 *       (spec §7.3 v3.3 baseline).</li>
 * </ul>
 */
@Entity
@Table(name = "alarm_events")
@Getter
@Setter
public class AlarmEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "source", nullable = false)
    private AlarmEventSource source;

    @Enumerated(EnumType.STRING)
    @Column(name = "severity", nullable = false)
    private AlarmSeverity severity;

    @Column(name = "device_id")
    private Long deviceId;

    @Enumerated(EnumType.STRING)
    @Column(name = "project")
    private DeviceProject project;

    @Column(name = "title", nullable = false)
    private String title;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "detail", columnDefinition = "jsonb")
    private String detail;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private AlarmEventStatus status = AlarmEventStatus.PENDING;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        this.createdAt = Instant.now();
    }
}

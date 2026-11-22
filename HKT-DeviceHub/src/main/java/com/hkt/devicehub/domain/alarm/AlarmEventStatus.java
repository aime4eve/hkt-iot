package com.hkt.devicehub.domain.alarm;

/**
 * Lifecycle of one alarm event row in {@code alarm_events} (spec §5.6 v3.2
 * semantics): the row is the audit floor — every alarm is persisted BEFORE any
 * NOTIFY_REQUEST is attempted, and the status tracks that pipeline.
 *
 * <ul>
 *   <li>{@link #PENDING} — persisted, not yet published. Includes the
 *       MQ-degraded state (broker down, publish failed, notify disabled): the
 *       row is the durable trace a later reconciliation can pick up.</li>
 *   <li>{@link #PUBLISHED} — the NOTIFY_REQUEST publish succeeded. Whether the
 *       notification actually reached a human is the L2 notification center's
 *       concern and is unknowable here by design.</li>
 *   <li>{@link #AGGREGATED} — merged by the publish-side storm aggregation
 *       (same dedup-key over the sliding window): row kept for the audit and
 *       the console, message suppressed in favor of one summary notification.</li>
 *   <li>{@link #SUPPRESSED} — rate-limit suppression. Schema-reserved only:
 *       Task 10 has no SUPPRESSED producer (aggregation produces
 *       {@link #AGGREGATED}); the value exists so the CHECK constraint and the
 *       enum already agree when a rate limiter lands.</li>
 * </ul>
 *
 * <p>This set must stay exactly in sync with the CHECK constraint in
 * {@code V8__alarm_events.sql} (spec §5.6 column list); AlarmEventStatusTest
 * pins that reconciliation.</p>
 */
public enum AlarmEventStatus {
    PENDING,
    PUBLISHED,
    AGGREGATED,
    SUPPRESSED
}

package com.hkt.devicehub.domain.alarm;

/**
 * Alarm severity carried on alarm_events and in the NOTIFY_REQUEST payload
 * (spec §5.6 NOTIFY_REQUEST contract). Severity routing (CRITICAL → all
 * channels incl. @all, WARN → IM, INFO → default) is the L2 notification
 * center's job (l2/svc-suite#2) — DeviceHub only labels the event.
 *
 * <p>This set must stay exactly in sync with the CHECK constraint in
 * {@code V8__alarm_events.sql}; AlarmEventStatusTest pins that
 * reconciliation.</p>
 */
public enum AlarmSeverity {
    INFO,
    WARN,
    CRITICAL
}

package com.hkt.devicehub.domain.alarm;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Static reconciliation between the alarm enums and the CHECK constraints in
 * V8__alarm_events.sql (spec §5.6 column list, golden source) — same method
 * as DeviceCommandStatusTest: Hibernate ddl-auto is off in this service, so
 * an enum/CHECK drift would only explode at insert time on a real database;
 * this test catches it at build time instead (CI 守护协议 §4 静态对账).
 */
class AlarmEventStatusTest {

    /** Verbatim status list of the V8 CHECK constraint (spec §5.6 v3.2). */
    private static final java.util.Set<String> V8_CHECK_STATUSES = java.util.Set.of(
            "PENDING", "PUBLISHED", "AGGREGATED", "SUPPRESSED");

    /** Verbatim source list of the V8 CHECK constraint (spec §5.6 matrix). */
    private static final java.util.Set<String> V8_CHECK_SOURCES = java.util.Set.of(
            "COMMAND_TERMINAL", "DEVICE_SILENT", "DEVICE_SILENT_RESOLVED", "INTEGRATION");

    /** Verbatim severity list of the V8 CHECK constraint (NOTIFY_REQUEST contract). */
    private static final java.util.Set<String> V8_CHECK_SEVERITIES = java.util.Set.of(
            "INFO", "WARN", "CRITICAL");

    @Test
    void statusEnumCoversExactlyTheV8CheckStates() {
        assertEquals(V8_CHECK_STATUSES, names(AlarmEventStatus.values()),
                "status enum and V8 CHECK constraint drifted — reconcile one against spec §5.6");
        assertEquals(4, AlarmEventStatus.values().length);
    }

    @Test
    void statusSemanticsMatchSpec5_6() {
        // Task 10 produces exactly three of the four states; SUPPRESSED is
        // schema-reserved for a future rate limiter (AlarmEventStatus javadoc).
        var produced = java.util.Set.of(
                AlarmEventStatus.PENDING.name(),
                AlarmEventStatus.PUBLISHED.name(),
                AlarmEventStatus.AGGREGATED.name());
        assertTrue(V8_CHECK_STATUSES.containsAll(produced),
                "every produced status must be a legal V8 CHECK value");
        assertTrue(V8_CHECK_STATUSES.contains("SUPPRESSED"),
                "SUPPRESSED is reserved in the CHECK even without a producer yet");
    }

    @Test
    void sourceEnumCoversExactlyTheV8CheckStates() {
        assertEquals(V8_CHECK_SOURCES, names(AlarmEventSource.values()),
                "source enum and V8 CHECK constraint drifted — reconcile one against spec §5.6");
    }

    @Test
    void severityEnumCoversExactlyTheV8CheckStates() {
        assertEquals(V8_CHECK_SEVERITIES, names(AlarmSeverity.values()),
                "severity enum and V8 CHECK constraint drifted — reconcile one against spec §5.6");
    }

    private static java.util.Set<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).collect(Collectors.toSet());
    }
}

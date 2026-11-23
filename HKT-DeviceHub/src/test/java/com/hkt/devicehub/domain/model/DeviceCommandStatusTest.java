package com.hkt.devicehub.domain.model;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Static reconciliation between the {@link DeviceCommandStatus} enum and the
 * CHECK constraint in V7__device_commands.sql (spec §5.2 DDL, golden source).
 * Hibernate ddl-auto is off in this service, so a drift between the two would
 * only explode at insert time on a real database — this test catches it at
 * build time instead.
 */
class DeviceCommandStatusTest {

    /** Verbatim status list of the V7 CHECK constraint (spec §5.2). */
    private static final Set<String> V7_CHECK_STATES = Set.of(
            "PENDING", "SENT", "ACKED", "UNACKED",
            "FAILED", "EXPIRED", "CANCELLED", "SUPERSEDED");

    /** Terminal states per spec §5.1 — never revived; retry is a new command. */
    private static final Set<String> TERMINAL_STATES = Set.of(
            "ACKED", "UNACKED", "FAILED", "EXPIRED", "CANCELLED", "SUPERSEDED");

    @Test
    void enumCoversExactlyTheV7CheckStates() {
        Set<String> enumNames = Arrays.stream(DeviceCommandStatus.values())
                .map(Enum::name)
                .collect(Collectors.toSet());
        assertEquals(V7_CHECK_STATES, enumNames,
                "enum and V7 CHECK constraint drifted — reconcile one against spec §5.2");
        assertEquals(8, DeviceCommandStatus.values().length);
    }

    @Test
    void terminalStatesMatchSpec5_1() {
        Set<String> enumNames = Arrays.stream(DeviceCommandStatus.values())
                .map(Enum::name)
                .collect(Collectors.toSet());
        assertTrue(enumNames.containsAll(TERMINAL_STATES));
        List<String> nonTerminal = Arrays.stream(DeviceCommandStatus.values())
                .map(Enum::name)
                .filter(name -> !TERMINAL_STATES.contains(name))
                .collect(Collectors.toList());
        assertEquals(List.of("PENDING", "SENT"), nonTerminal,
                "spec §5.1 has exactly two non-terminal states: PENDING and SENT");
    }
}

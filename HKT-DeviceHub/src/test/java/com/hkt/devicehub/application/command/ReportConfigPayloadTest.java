package com.hkt.devicehub.application.command;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validation matrix for {@link ReportConfigPayload} (spec section 4 schema +
 * section 8 platform narrowing). Illegal payloads must throw
 * {@link IllegalArgumentException} — ticket 4 later maps it to
 * {@code PAYLOAD_INVALID}.
 */
class ReportConfigPayloadTest {

    private ReportConfigPayload.Slot slot(String start, String end, int interval) {
        return new ReportConfigPayload.Slot(start, end, interval);
    }

    // ------------------------------------------------------------- legal

    @Test
    void legalRunModeZeroAtIntervalBounds() {
        assertDoesNotThrow(() -> new ReportConfigPayload(0, 10, List.of()));
        assertDoesNotThrow(() -> new ReportConfigPayload(0, 1440, List.of()));
        assertEquals(List.of(), new ReportConfigPayload(0, 10, null).slots(),
                "null slots normalize to an empty list for runMode=0");
    }

    @Test
    void legalRunModeOneSingleSlotAtIntervalBounds() {
        ReportConfigPayload payload =
                new ReportConfigPayload(1, 10, List.of(slot("06:00", "20:00", 1440)));
        assertEquals(1, payload.slots().size());
        assertEquals(360, payload.slots().get(0).startMinutes(), "06:00 = 360 min of day");
        assertEquals(1200, payload.slots().get(0).endMinutes(), "20:00 = 1200 min of day");
    }

    @Test
    void legalTouchingSlotsDoNotOverlap() {
        // Spec section 4 canonical example: 06:00-20:00 next to 20:00-06:00.
        assertDoesNotThrow(() -> new ReportConfigPayload(1, 30, List.of(
                slot("06:00", "20:00", 10),
                slot("20:00", "06:00", 60))));
    }

    @Test
    void legalSingleSlotMayWrapMidnight() {
        assertDoesNotThrow(() -> new ReportConfigPayload(1, 30, List.of(
                slot("20:00", "06:00", 15))));
        // End at 00:00 produces an empty second segment — still a legal wrap.
        assertDoesNotThrow(() -> new ReportConfigPayload(1, 30, List.of(
                slot("23:59", "00:00", 15))));
    }

    @Test
    void legalCrossMidnightDisjointSlots() {
        assertDoesNotThrow(() -> new ReportConfigPayload(1, 1440, List.of(
                slot("23:30", "04:30", 20),
                slot("05:00", "23:00", 30))));
    }

    // ------------------------------------------------------------- illegal

    @Test
    void idleIntervalOutsideNarrowedRangeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(0, 0, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(0, 9, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(0, 1441, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(1, 9, List.of(
                slot("06:00", "20:00", 10))));
    }

    @Test
    void unknownRunModeIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new ReportConfigPayload(2, 30, List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new ReportConfigPayload(-1, 30, List.of()));
    }

    @Test
    void runModeZeroWithSlotsIsRejected() {
        // Platform-side supplement to the ticket-2 contract: rather reject
        // than silently swallow fields the firmware would ignore.
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> new ReportConfigPayload(0, 30, List.of(slot("06:00", "20:00", 10))));
        assertTrue(thrown.getMessage().contains("runMode=0"),
                "message must point at the runMode=0 slots rule");
    }

    @Test
    void runModeOneRequiresOneOrTwoSlots() {
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(1, 30, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ReportConfigPayload(1, 30, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(1, 30, List.of(
                slot("06:00", "12:00", 10),
                slot("13:00", "14:00", 10),
                slot("15:00", "16:00", 10))));
    }

    @Test
    void slotStartEqualEndIsRejected() {
        // Firmware start==end means a never-fall-back permanent switch.
        assertThrows(IllegalArgumentException.class,
                () -> slot("06:00", "06:00", 10));
        assertThrows(IllegalArgumentException.class,
                () -> new ReportConfigPayload(1, 30, List.of(slot("06:00", "06:00", 10))));
    }

    @Test
    void slotTimeFormatMustBeStrictHhMm() {
        assertThrows(IllegalArgumentException.class, () -> slot("24:00", "12:00", 10));
        assertThrows(IllegalArgumentException.class, () -> slot("06:60", "12:00", 10));
        assertThrows(IllegalArgumentException.class, () -> slot("6:00", "12:00", 10));
        assertThrows(IllegalArgumentException.class, () -> slot("06:00:30", "12:00", 10));
        assertThrows(IllegalArgumentException.class, () -> slot(null, "12:00", 10));
        assertThrows(IllegalArgumentException.class, () -> slot("06:00", "", 10));
    }

    @Test
    void slotIntervalOutsideNarrowedRangeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> slot("06:00", "12:00", 9));
        assertThrows(IllegalArgumentException.class, () -> slot("06:00", "12:00", 1441));
    }

    @Test
    void overlappingSlotsAreRejectedAfterMidnightExpansion() {
        // Same-day partial overlap.
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(1, 30, List.of(
                slot("06:00", "20:00", 10),
                slot("19:00", "23:00", 10))));
        // Full containment.
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(1, 30, List.of(
                slot("06:00", "20:00", 10),
                slot("10:00", "12:00", 10))));
        // Identical ranges.
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(1, 30, List.of(
                slot("08:00", "12:00", 10),
                slot("08:00", "12:00", 20))));
        // Overlap through the midnight expansion of a wrap slot.
        assertThrows(IllegalArgumentException.class, () -> new ReportConfigPayload(1, 30, List.of(
                slot("23:00", "02:00", 10),
                slot("01:00", "05:00", 10))));
    }
}

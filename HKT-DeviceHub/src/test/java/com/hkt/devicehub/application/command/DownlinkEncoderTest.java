package com.hkt.devicehub.application.command;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Byte-level golden vectors for the downlink frame encoder (spec section 8).
 * Each expected frame was derived from the firmware dispatch code
 * (communicate.c) and asserts every byte: sync head, special=0x01, seq, TLV
 * type, 0-based month, runMode=0 slot zeroing and slot-2 replication.
 */
class DownlinkEncoderTest {

    private static final Instant JANUARY_INSTANT = Instant.parse("2026-01-05T20:15:30Z");
    private static final Instant DECEMBER_INSTANT = Instant.parse("2026-12-01T00:00:00Z");

    /** Fixed clock pinned to a UTC instant; the encoder converts to UTC+8. */
    private static Clock fixedAt(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    /** Parses a space-separated hex string into the expected byte array. */
    private static byte[] hex(String hex) {
        String[] parts = hex.trim().split("\\s+");
        byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }

    @Test
    void timeSyncFrameMatchesGoldenVectorAndJanuaryIsMonthZero() {
        // 2026-01-05T20:15:30Z = 2026-01-06 04:15:30 UTC+8 → month byte 0x00.
        DownlinkEncoder encoder = new DownlinkEncoder(fixedAt(JANUARY_INSTANT));
        byte[] frame = encoder.encodeSetTimeSync(1);
        assertEquals(12, frame.length, "setTimeSync frame must be exactly 12 bytes");
        assertArrayEquals(hex("68 6B 74 01 01 80 1A 00 06 04 0F 1E"), frame);
    }

    @Test
    void timeSyncDecemberIsMonthElevenAndSeqAccepts255() {
        // 2026-12-01T00:00:00Z = 2026-12-01 08:00:00 UTC+8 → month byte 0x0B.
        DownlinkEncoder encoder = new DownlinkEncoder(fixedAt(DECEMBER_INSTANT));
        byte[] frame = encoder.encodeSetTimeSync(255);
        assertArrayEquals(hex("68 6B 74 01 FF 80 1A 0B 01 08 00 00"), frame);
    }

    @Test
    void timeSyncRejectsSeqOutOfRange() {
        DownlinkEncoder encoder = new DownlinkEncoder(fixedAt(JANUARY_INSTANT));
        assertThrows(IllegalArgumentException.class, () -> encoder.encodeSetTimeSync(-1));
        assertThrows(IllegalArgumentException.class, () -> encoder.encodeSetTimeSync(256));
    }

    @Test
    void reportConfigRunModeZeroZeroesSlotBytesButKeepsIdle() {
        // v2.1 revision: firmware runMode=0 still validates idle in [1,1440],
        // so only the 12 slot bytes (i1..e2) are zeroed; idle=30 stays real.
        DownlinkEncoder encoder = new DownlinkEncoder(fixedAt(JANUARY_INSTANT));
        ReportConfigPayload payload = new ReportConfigPayload(0, 30, List.of());
        byte[] frame = encoder.encodeSetReportConfig(7, payload);
        assertEquals(21, frame.length, "setReportConfig frame must be exactly 21 bytes");
        assertArrayEquals(hex("68 6B 74 01 07 39 00 00 00 00 00 00 00 00 00 00 00 00 00 00 1E"), frame);
    }

    @Test
    void reportConfigDualSlotFrameMatchesGoldenVector() {
        DownlinkEncoder encoder = new DownlinkEncoder(fixedAt(JANUARY_INSTANT));
        ReportConfigPayload payload = new ReportConfigPayload(1, 60, List.of(
                new ReportConfigPayload.Slot("06:00", "20:00", 10),
                new ReportConfigPayload.Slot("20:00", "06:00", 60)));
        byte[] frame = encoder.encodeSetReportConfig(2, payload);
        assertArrayEquals(hex("68 6B 74 01 02 39 01 00 0A 06 00 14 00 00 3C 14 00 06 00 00 3C"), frame);
    }

    @Test
    void reportConfigSingleSlotIsReplicatedIntoSlotTwo() {
        // 08:30-18:45 @ 15min copied into slot 2 so the fixed TLV stays 16B;
        // the firmware else-if branch never re-triggers on the same-value slot.
        DownlinkEncoder encoder = new DownlinkEncoder(fixedAt(JANUARY_INSTANT));
        ReportConfigPayload payload = new ReportConfigPayload(1, 120, List.of(
                new ReportConfigPayload.Slot("08:30", "18:45", 15)));
        byte[] frame = encoder.encodeSetReportConfig(3, payload);
        assertArrayEquals(hex("68 6B 74 01 03 39 01 00 0F 08 1E 12 2D 00 0F 08 1E 12 2D 00 78"), frame);
    }

    @Test
    void reportConfigCrossMidnightSlotsEncodeAndStayNonOverlapping() {
        // 23:30-04:30 wraps midnight (legal single-slot shape); paired with a
        // disjoint 05:00-23:00 the expansion check must accept it.
        DownlinkEncoder encoder = new DownlinkEncoder(fixedAt(JANUARY_INSTANT));
        ReportConfigPayload payload = new ReportConfigPayload(1, 1440, List.of(
                new ReportConfigPayload.Slot("23:30", "04:30", 20),
                new ReportConfigPayload.Slot("05:00", "23:00", 30)));
        byte[] frame = encoder.encodeSetReportConfig(0, payload);
        assertArrayEquals(hex("68 6B 74 01 00 39 01 00 14 17 1E 04 1E 00 1E 05 00 17 00 05 A0"), frame);
    }

    @Test
    void reportConfigRejectsSeqOutOfRangeAndNullPayload() {
        DownlinkEncoder encoder = new DownlinkEncoder(fixedAt(JANUARY_INSTANT));
        ReportConfigPayload payload = new ReportConfigPayload(0, 30, List.of());
        assertThrows(IllegalArgumentException.class,
                () -> encoder.encodeSetReportConfig(-1, payload));
        assertThrows(IllegalArgumentException.class,
                () -> encoder.encodeSetReportConfig(256, payload));
        assertThrows(IllegalArgumentException.class,
                () -> encoder.encodeSetReportConfig(0, null));
    }
}

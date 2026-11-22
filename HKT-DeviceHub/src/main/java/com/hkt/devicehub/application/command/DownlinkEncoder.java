package com.hkt.devicehub.application.command;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Encodes downlink frames for the tracker firmware (spec section 8, byte
 * layout verified against {@code HKT-Firmwares/in-house/LoRaWAN_Animals_Track}).
 * Frame = 3-byte sync head {@code 68 6B 74} + special byte + seq byte, then
 * TLV value bytes, all multi-byte values big-endian.
 * <p>
 * Wire facts the encoder must preserve (each verified in firmware source):
 * <ul>
 *   <li>special byte bit0=1 requests the device ACK (spec section 3/M0 probe
 *       design relies on it);</li>
 *   <li>the device ACK does <b>not</b> echo the downlink seq — it carries the
 *       device's own uplink counter (communicate.c:302-320), so seq is an
 *       audit number (device_commands.correlation_id) only, never a matching
 *       key;</li>
 *   <li>0x80 time bytes go straight into the firmware {@code struct tm}:
 *       year minus 2000, month 0-based (communicate.c:401-406) — encoding a
 *       calendar month would fast-forward the device date by one month;</li>
 *   <li>the firmware runMode=0 branch still validates idle∈[1,1440]
 *       ({@code __config_fail} otherwise), so idle keeps its real value even
 *       when the schedule slots are zeroed.</li>
 * </ul>
 * Payloads must be validated {@link ReportConfigPayload} instances — their
 * constructors enforce every invariant (runMode, intervals, slots, overlap),
 * so encoding cannot emit a frame the firmware would silently drop.
 */
public class DownlinkEncoder {

    /** Sync head every frame starts with (firmware {@code SYNC_HEAD}). */
    private static final byte[] SYNC_HEAD = {0x68, 0x6B, 0x74};

    /**
     * special byte: bit0 set = device must answer with an ACK frame. Both
     * phase-1 commands always request the ACK (spec section 8 frame tables).
     */
    private static final byte SPECIAL_ACK_REQUIRED = 0x01;

    /**
     * Wall-clock zone of the 0x80 time bytes: the firmware writes them into
     * its RTC and reports wall time, so the platform encodes UTC+8 (the
     * deployment timezone of the tracker fleet, spec section 8).
     */
    private static final ZoneOffset WIRE_ZONE = ZoneOffset.ofHours(8);

    private static final int HEADER_LEN = 5;
    private static final int TIME_SYNC_FRAME_LEN = 12;
    private static final int REPORT_CONFIG_FRAME_LEN = 21;

    private static final int MAX_SEQ = 255;

    private final Clock clock;

    /**
     * The clock feeds the 0x80 time value (server-generated, never taken from
     * the business payload). Injected for determinism — tests pin a
     * {@link Clock#fixed} and assert exact frame bytes; production wiring
     * (ticket 4/5) supplies the system clock.
     */
    public DownlinkEncoder(Clock clock) {
        this.clock = clock;
    }

    /**
     * Encodes {@code setTimeSync} (0x80, 12B):
     * {@code 68 6B 74 01 <seq> 80 YY MM DD HH MM SS} with MM 0-based and the
     * time taken from the injected clock in UTC+8 wall-clock semantics.
     *
     * @param seq caller-supplied 0-255 audit number (correlation_id)
     */
    public byte[] encodeSetTimeSync(int seq) {
        requireSeq(seq);
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), WIRE_ZONE);
        byte[] frame = new byte[TIME_SYNC_FRAME_LEN];
        writeHeader(frame, seq);
        frame[5] = CommandType.SET_TIME_SYNC.typeByte();
        frame[6] = (byte) (now.getYear() % 100); // firmware adds 2000 back
        frame[7] = (byte) (now.getMonthValue() - 1); // tm_mon is 0-based: Jan=0, Dec=11
        frame[8] = (byte) now.getDayOfMonth();
        frame[9] = (byte) now.getHour();
        frame[10] = (byte) now.getMinute();
        frame[11] = (byte) now.getSecond();
        return frame;
    }

    /**
     * Encodes {@code setReportConfig} (0x39, 21B):
     * {@code 68 6B 74 01 <seq> 39 <runMode> <i1:u16> <s1h> <s1m> <e1h> <e1m>
     * <i2:u16> <s2h> <s2m> <e2h> <e2m> <idle:u16>}.
     * <p>
     * runMode=0: the firmware ignores the schedule slots but still validates
     * idle, so the 12 slot bytes (i1/s1/e1/i2/s2/e2) are zeroed while
     * type/runMode/idle keep their real values (spec section 8 v2.1) — zeroing
     * prevents stale slot values resurrecting when the device is later switched
     * back to runMode=1 (firmware F4).
     * <p>
     * runMode=1 with a single slot: slot 1 is replicated into slot 2 to fill
     * the fixed-length TLV — the firmware dispatches slot 2 in an else-if
     * branch, so a same-value slot never re-triggers.
     *
     * @param seq     caller-supplied 0-255 audit number (correlation_id)
     * @param payload validated payload (its constructor enforces all rules)
     */
    public byte[] encodeSetReportConfig(int seq, ReportConfigPayload payload) {
        requireSeq(seq);
        if (payload == null) {
            throw new IllegalArgumentException("payload is required for setReportConfig");
        }
        byte[] frame = new byte[REPORT_CONFIG_FRAME_LEN];
        writeHeader(frame, seq);
        frame[5] = CommandType.SET_REPORT_CONFIG.typeByte();
        frame[6] = (byte) payload.runMode();
        boolean scheduled = payload.runMode() == 1 && !payload.slots().isEmpty();
        if (scheduled) {
            ReportConfigPayload.Slot first = payload.slots().get(0);
            // Single slot is copied to slot 2 (same-value slot never re-triggers).
            ReportConfigPayload.Slot second =
                    payload.hasSecondSlot() ? payload.slots().get(1) : first;
            frame[7] = (byte) (first.intervalMinutes() >>> 8);
            frame[8] = (byte) first.intervalMinutes();
            frame[9] = (byte) (first.startMinutes() / 60);
            frame[10] = (byte) (first.startMinutes() % 60);
            frame[11] = (byte) (first.endMinutes() / 60);
            frame[12] = (byte) (first.endMinutes() % 60);
            frame[13] = (byte) (second.intervalMinutes() >>> 8);
            frame[14] = (byte) second.intervalMinutes();
            frame[15] = (byte) (second.startMinutes() / 60);
            frame[16] = (byte) (second.startMinutes() % 60);
            frame[17] = (byte) (second.endMinutes() / 60);
            frame[18] = (byte) (second.endMinutes() % 60);
        }
        // else: runMode=0 — bytes 7..18 stay zeroed, idle below keeps its real value.
        frame[19] = (byte) (payload.idleReportIntervalMinutes() >>> 8);
        frame[20] = (byte) payload.idleReportIntervalMinutes();
        return frame;
    }

    private static void writeHeader(byte[] frame, int seq) {
        frame[0] = SYNC_HEAD[0];
        frame[1] = SYNC_HEAD[1];
        frame[2] = SYNC_HEAD[2];
        frame[3] = SPECIAL_ACK_REQUIRED;
        frame[4] = (byte) seq;
    }

    private static void requireSeq(int seq) {
        if (seq < 0 || seq > MAX_SEQ) {
            throw new IllegalArgumentException(
                    "seq must be 0-255 (one downlink header byte): " + seq);
        }
    }
}

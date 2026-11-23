package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.application.TelemetryFrame;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.repository.DeviceCommandRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.CommandProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import static com.hkt.devicehub.domain.model.DeviceCommandStatus.ACKED;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.SENT;

/**
 * Task 7 ACK matcher (spec §5.3): recognizes the tracker's ACK uplink frame
 * in the telemetry stream and transitions the attributed command to ACKED.
 * Ships flag-off (plan Task 7): {@code devicehub.commands.ack-matching.enabled}
 * defaults to false until M0 evidence point c confirms the ACK frame reaches
 * the telemetry channel as dataHex — until then window expiry drives SENT
 * rows to UNACKED via the Reaper, unchanged.
 *
 * <p><b>Firmware evidence</b> (LoRaWAN_Animals_Track {@code communicate.c},
 * fromLoRaWANDataHandle): when the downlink frame requests an answer
 * ({@code data[3] & 0x01 == 1}) the device answers — BEFORE any TLV
 * validation — with {@code SYNC_HEAD(68 6B 74) + 0x00 + packSyncNumber++ +
 * 0xFF 0xFF} ({@code DATATYPE_DEVICE_COMMUNICATE_RESPONSE_ACK = 0xFF}, body
 * {@code dest[1] = 0xFF}). Seven bytes, and no command identifier inside:
 * byte 4 is the device's own uplink counter, NOT the downlink seq, so ACK
 * matching stays a weak association (spec §5.3) = device + frame pattern +
 * time window. ACK = "frame received", never "config validated" (F2).</p>
 *
 * <p><b>Hook contract</b> (fulfils the Task 7 hook promised in the
 * {@link CommandReaper} class javadoc): the dispatcher calls {@link #onFrame}
 * as a flag-gated bypass next to the disposal hook. This class owns the
 * master switch — {@link #isEnabled} lets the dispatcher skip the call
 * entirely when off, and {@link #onFrame} re-checks it first (zero cost:
 * no parse, no DB). The dispatcher additionally wraps the call in
 * try/catch, so anything escaping here is one WARN on the telemetry channel
 * and never affects frame publishing — the live upstream path is sacred.</p>
 *
 * <p><b>Attribution</b> (spec §5.3, MR-4 review B3 ruling 2026-11-23):
 * FIFO-oldest — the ACK frame time T belongs to the device's SENT row with
 * the smallest sent_at (TB device actor AND the NS device queue are
 * per-device FIFO: the first ACK after an uplink window answers the
 * earliest frame still in flight; newest-first mis-attributed old frames'
 * ACKs onto newer rows). Only when {@code T − sent_at ≤ ACK window} does
 * the row go ACKED. The window is the Task 6 formula
 * {@code 2×max(expected_interval_at_creation, configured idle×60, floor)}
 * — implemented once in {@link AckWindows}, the single source shared with
 * the Reaper's UNACKED judgment, so a row is ACK-eligible exactly while
 * the Reaper would still hold it SENT. Outside the window or with no SENT
 * row the frame is ignored with a single INFO line. Cross-command
 * concurrent in-flight commands are a declared precision loss (supersede
 * keeps same-command in-flight rows to one; firmware F3 ACK echo is the
 * future exact fix). The same physical frame arrives multiple times with the
 * same frameId (WS + REST backfill double delivery, plus the WS hex
 * completion event — l1/hkt-iot#2): a bounded LRU dedups them here, and the
 * completion event doubles as the matchable form of an ACK frame when the
 * WS result point (hex-less) was seen first.</p>
 *
 * <p><b>Transition and write-back</b> (spec §5.1/§5.5): the SENT → ACKED
 * write goes through the repository CAS (status re-checked atomically).
 * The Reaper's SENT → UNACKED judgment is CAS-gated too (MR-4 review B1),
 * so exactly one of the two writers can ever match status=SENT: the row
 * ends ACKED (matcher won, write-back follows) or UNACKED (Reaper won,
 * matcher stands down) — a terminal state can never be overwritten by the
 * other side's stale round-start snapshot. Only setReportConfig rows write
 * back {@code registered_devices.expected_report_interval_seconds ←
 * idleReportIntervalMinutes × 60} (runMode=1 carries the same idle value)
 * via a column-level UPDATE (B2 — a whole-entity save was overwritten by
 * TbRestBackfillChannel's stale-entity round-end save); setTimeSync ACKED
 * writes nothing back. The write-back runs strictly after the CAS
 * committed: any failure there is WARN-only and never un-ACKs the row.</p>
 *
 * <p><b>Frame time source</b>: {@link TelemetryFrame#ts()} — a primitive
 * epoch-millis field always present on the contract, so no wall-clock
 * fallback is needed; the injected {@link Clock} is only used for the
 * CAS's {@code updated_at} (single application-side clock baseline, spec
 * §7.3 v3.3).</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AckMatcher {

    /**
     * ACK frame length: the firmware ACK is exactly 7 bytes (3 sync-head +
     * special + counter + 2 body) — M0 real-device capture
     * {@code 686B7400F4FFFF} confirmed the fixed shape, so longer frames are
     * NOT matched (MR-4 review B3).
     */
    static final int ACK_FRAME_LENGTH = 7;

    /**
     * frameId dedup for the WS + REST double-delivery: both telemetry
     * channels carry the same physical frame with the same frameId, and the
     * matcher must act on it once. Bounded LRU (single instance, P-3) —
     * capacity is orders of magnitude above any realistic ACK rate.
     */
    private final Set<String> seenFrameIds =
        java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > 4096;
            }
        });

    private final DeviceCommandRepository commandRepository;
    private final RegisteredDeviceRepository deviceRepository;
    private final CommandProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /**
     * Transition counters (plan Task 11 metrics): the CAS win below is the
     * SENT → ACKED transition site — counted after the write landed.
     */
    private final CommandMetrics metrics;

    /**
     * Master-switch read for the dispatcher gate: off means this matcher
     * never runs and the telemetry flow pays a single boolean read.
     */
    public boolean isEnabled() {
        return properties.getAckMatching().isEnabled();
    }

    /**
     * One telemetry frame. Re-checks the flag first (the dispatcher gates
     * too — defense in depth at zero cost): off → immediate return, no
     * parse, no DB.
     */
    public void onFrame(RegisteredDevice device, TelemetryFrame frame) {
        if (!properties.getAckMatching().isEnabled()) {
            return;
        }
        if (device == null || device.getId() == null) {
            return; // unattributable pass-through frame — nothing to match against
        }
        byte[] bytes = uplinkBytes(frame);
        if (!isAckPattern(bytes)) {
            return;
        }
        matchAndAck(device.getId(), Instant.ofEpochMilli(frame.ts()), frame.frameId());
    }

    /**
     * Parses the raw uplink hex. The ACK frame is the "decoded successfully
     * but properties empty" frame, so it is matchable only because the
     * normalizer attaches the raw hex to every decoded frame (l1/hkt-iot#2
     * — REST attachment or the WS same-frameId completion event). Frames
     * without a valid dataHex parse as null — not a match. Parse failure is
     * treated as "not a match", never as a matcher failure.
     */
    private byte[] uplinkBytes(TelemetryFrame frame) {
        String dataHex = frame.dataHex();
        if (dataHex == null || dataHex.isBlank()) {
            return null;
        }
        try {
            return HexFormat.of().parseHex(dataHex.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The firmware ACK pattern (M0 real-device shape): exactly 7 bytes,
     * {@code 68 6B 74 00 ?? FF FF} — bytes 0–2 the sync head, byte 3 the
     * answer-request echo (0x00), byte 4 the device's own uplink counter
     * (any value), bytes 5–6 the ACK body (type 0xFF + 0xFF).
     */
    static boolean isAckPattern(byte[] b) {
        return b != null
                && b.length == ACK_FRAME_LENGTH
                && b[0] == 0x68 && b[1] == 0x6B && b[2] == 0x74
                && b[3] == 0x00
                && b[5] == (byte) 0xFF && b[6] == (byte) 0xFF;
    }

    private void matchAndAck(Long deviceId, Instant ackTime, String frameId) {
        if (frameId != null && !seenFrameIds.add(frameId)) {
            return; // WS + REST double-delivery of the same physical frame
        }
        DeviceCommand candidate = commandRepository
                .findFirstByDeviceIdAndStatusAndSentAtIsNotNullOrderBySentAtAsc(deviceId, SENT)
                .orElse(null);
        if (candidate == null) {
            log.info("[AckMatcher] device {}: ACK-pattern frame with no in-flight SENT command — ignored "
                    + "(device-originated 0xFF frame or late ACK)", deviceId);
            return;
        }
        OptionalLong window = AckWindows.ackWindowSeconds(candidate, objectMapper, properties,
                log, "[AckMatcher]", "ACK match skipped");
        if (window.isEmpty()) {
            return; // reason already WARN-logged inside AckWindows.ackWindowSeconds
        }
        Duration elapsed = Duration.between(candidate.getSentAt(), ackTime);
        if (elapsed.isNegative() || elapsed.compareTo(Duration.ofSeconds(window.getAsLong())) > 0) {
            log.info("[AckMatcher] command {}: ACK-pattern frame outside the window "
                    + "(elapsed {}s, window {}s) — ignored", candidate.getId(), elapsed.getSeconds(),
                    window.getAsLong());
            return;
        }
        int updated = commandRepository.casTransitionToAcked(
                candidate.getId(), SENT, ACKED, ackTime, clock.instant());
        if (updated == 0) {
            // The Reaper raced us to UNACKED (or another terminal): first
            // writer wins, terminal states never revive (spec §5.1).
            log.info("[AckMatcher] command {}: no longer SENT — ACK not applied (terminal never revives)",
                    candidate.getId());
            return;
        }
        metrics.transition(ACKED);
        log.info("[AckMatcher] command {} (device {}): ACKED at {} (elapsed {}s)",
                candidate.getId(), deviceId, ackTime, elapsed.getSeconds());
        writeBackExpectedInterval(candidate);
    }

    /**
     * spec §5.5 write-back, executed at the ACKED transition site (the hook
     * promised in the {@link CommandReaper} class javadoc): only
     * setReportConfig rows write
     * {@code registered_devices.expected_report_interval_seconds ←
     * idleReportIntervalMinutes × 60} (runMode=1 carries the same idle
     * value); setTimeSync ACKED writes nothing. Runs strictly after the CAS
     * committed — any failure here is WARN-only and never un-ACKs the row.
     */
    private void writeBackExpectedInterval(DeviceCommand row) {
        try {
            if (!CommandType.SET_REPORT_CONFIG.wireName().equals(row.getCommand())) {
                return; // setTimeSync ACKED: zero write-back
            }
            OptionalLong idle = AckWindows.configuredIdleSeconds(row, objectMapper, log,
                    "[AckMatcher]", "write-back skipped");
            if (idle.isEmpty()) {
                return; // trust rule already WARN-logged — never guess a value
            }
            // Column-level UPDATE (MR-4 review B2): a whole-entity save here
            // was overwritten by TbRestBackfillChannel's round-end stale-entity
            // save; only this column may move. 0 rows = device row gone.
            int updated = deviceRepository.updateExpectedReportIntervalSeconds(
                    row.getDeviceId(), (int) idle.getAsLong());
            if (updated == 0) {
                log.warn("[AckMatcher] command {}: device {} gone — expected-interval write-back skipped",
                        row.getId(), row.getDeviceId());
                return;
            }
            log.info("[AckMatcher] device {}: expected_report_interval_seconds ← {}s (command {})",
                    row.getDeviceId(), idle.getAsLong(), row.getId());
        } catch (Exception e) {
            log.warn("[AckMatcher] command {}: expected-interval write-back failed (ACKED state unaffected): {}",
                    row.getId(), e.toString());
        }
    }
}

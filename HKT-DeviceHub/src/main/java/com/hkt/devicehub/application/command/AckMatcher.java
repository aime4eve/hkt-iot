package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.OptionalLong;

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
 * <p><b>Attribution</b> (spec §5.3): the ACK frame time T belongs to the
 * device's SENT row with the greatest sent_at; only when
 * {@code T − sent_at ≤ ACK window} does the row go ACKED. The window is the
 * Task 6 formula {@code 2×max(expected_interval_at_creation, configured
 * idle×60, floor)} — {@code CommandReaper.ackWindowSeconds} is the Task 6
 * twin of the private {@link #ackWindowSeconds}; keep the two in sync so a
 * row is ACK-eligible exactly while the Reaper would still hold it SENT.
 * Outside the window or with no SENT row the frame is ignored with a single
 * INFO line (device-originated 0xFF frames, late ACKs beyond terminal).
 * Cross-command concurrent in-flight commands (setTimeSync + setReportConfig
 * at once) are a declared precision loss; supersede keeps same-command
 * in-flight rows to one, and firmware F3 (ACK echo) is the future exact fix.</p>
 *
 * <p><b>Transition and write-back</b> (spec §5.1/§5.5): the SENT → ACKED
 * write goes through the repository CAS (status re-checked atomically), so
 * a row the Reaper already judged UNACKED never revives — terminal states
 * never revive (spec §5.1) — and of two concurrent writers the first to
 * match status=SENT wins; the loser observes 0 updated rows and stands
 * down. Only setReportConfig rows write back
 * {@code registered_devices.expected_report_interval_seconds ←
 * idleReportIntervalMinutes × 60} (runMode=1 carries the same idle value);
 * setTimeSync ACKED writes nothing back. The write-back runs strictly after
 * the CAS committed: any failure there is WARN-only and never un-ACKs the
 * row.</p>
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
     * ACK frame length lower bound (firmware: 3 sync-head bytes + special
     * type + counter + 2 body bytes = exactly 7; longer frames matching the
     * prefix still count — the window + SENT-row gates carry the precision).
     */
    static final int ACK_FRAME_MIN_LENGTH = 7;

    private final DeviceCommandRepository commandRepository;
    private final RegisteredDeviceRepository deviceRepository;
    private final CommandProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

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
        matchAndAck(device.getId(), Instant.ofEpochMilli(frame.ts()));
    }

    /**
     * Parses the raw uplink hex. Frames without a valid dataHex (e.g.
     * authoritative result frames carry decoded properties instead) parse as
     * null — not a match (spec §5.3: the ACK frame must arrive as uplink
     * dataHex; M0 evidence point c). Parse failure is treated as "not a
     * match", never as a matcher failure.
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
     * The firmware ACK pattern (spec §5.3, plan Task 7 ruling): ≥ 7 bytes,
     * {@code 68 6B 74 00 ?? FF FF} — bytes 0–2 the sync head, byte 3 the
     * answer-request echo (0x00), byte 4 the device's own uplink counter
     * (any value), bytes 5–6 the ACK body (type 0xFF + 0xFF).
     */
    static boolean isAckPattern(byte[] b) {
        return b != null
                && b.length >= ACK_FRAME_MIN_LENGTH
                && b[0] == 0x68 && b[1] == 0x6B && b[2] == 0x74
                && b[3] == 0x00
                && b[5] == (byte) 0xFF && b[6] == (byte) 0xFF;
    }

    private void matchAndAck(Long deviceId, Instant ackTime) {
        DeviceCommand candidate = commandRepository
                .findFirstByDeviceIdAndStatusOrderBySentAtDesc(deviceId, SENT)
                .orElse(null);
        if (candidate == null) {
            log.info("[AckMatcher] device {}: ACK-pattern frame with no in-flight SENT command — ignored "
                    + "(device-originated 0xFF frame or late ACK)", deviceId);
            return;
        }
        if (candidate.getSentAt() == null) {
            log.warn("[AckMatcher] command {}: SENT row without sent_at — ACK match skipped", candidate.getId());
            return;
        }
        OptionalLong window = ackWindowSeconds(candidate);
        if (window.isEmpty()) {
            return; // reason already WARN-logged inside ackWindowSeconds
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
        log.info("[AckMatcher] command {} (device {}): ACKED at {} (elapsed {}s)",
                candidate.getId(), deviceId, ackTime, elapsed.getSeconds());
        writeBackExpectedInterval(candidate);
    }

    /**
     * ACK window in seconds: {@code 2×max(snapshot, configured, floor)}
     * (spec §5.1, plan §2b P1 ruling). Mirrors
     * {@code CommandReaper.ackWindowSeconds} in semantics — keep the two in
     * sync. The configured term exists only for setReportConfig rows and an
     * empty result means "skip this row" — the same no-misjudgment rule as
     * the Reaper's UNACKED judgment.
     */
    private OptionalLong ackWindowSeconds(DeviceCommand row) {
        long configured = 0L;
        String command = row.getCommand();
        if (CommandType.SET_REPORT_CONFIG.wireName().equals(command)) {
            OptionalLong idle = configuredIdleSeconds(row);
            if (idle.isEmpty()) {
                return OptionalLong.empty();
            }
            configured = idle.getAsLong();
        } else if (!CommandType.SET_TIME_SYNC.wireName().equals(command)) {
            log.warn("[AckMatcher] command {}: unknown command '{}' — ACK match skipped",
                    row.getId(), command);
            return OptionalLong.empty();
        }
        long floor = properties.getAckWindowFloorSeconds();
        long snapshot = row.getExpectedIntervalAtCreation();
        return OptionalLong.of(CommandReaper.WINDOW_FACTOR * Math.max(snapshot, Math.max(configured, floor)));
    }

    /**
     * Parses {@code idleReportIntervalMinutes} from the payload canonical
     * JSON into seconds — same trust rules as
     * {@code CommandReaper.configuredIdleSeconds} (keep the two in sync):
     * anything not a trustworthy platform-valid value (unparseable JSON,
     * missing field, out of the 10–1440 platform range) yields empty and
     * skips the row instead of guessing.
     */
    private OptionalLong configuredIdleSeconds(DeviceCommand row) {
        try {
            JsonNode idle = objectMapper.readTree(row.getPayload()).path("idleReportIntervalMinutes");
            if (idle.canConvertToInt()) {
                int minutes = idle.asInt();
                if (minutes >= ReportConfigPayload.MIN_INTERVAL_MINUTES
                        && minutes <= ReportConfigPayload.MAX_INTERVAL_MINUTES) {
                    return OptionalLong.of(minutes * 60L);
                }
            }
            log.warn("[AckMatcher] command {}: payload idleReportIntervalMinutes missing/out of range ({}) — skipped",
                    row.getId(), row.getPayload());
            return OptionalLong.empty();
        } catch (Exception e) {
            log.warn("[AckMatcher] command {}: payload not parseable ({}) — ACK match skipped",
                    row.getId(), e.toString());
            return OptionalLong.empty();
        }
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
            OptionalLong idle = configuredIdleSeconds(row);
            if (idle.isEmpty()) {
                return; // trust rule already WARN-logged — never guess a value
            }
            RegisteredDevice device = deviceRepository.findById(row.getDeviceId()).orElse(null);
            if (device == null) {
                log.warn("[AckMatcher] command {}: device {} gone — expected-interval write-back skipped",
                        row.getId(), row.getDeviceId());
                return;
            }
            device.setExpectedReportIntervalSeconds((int) idle.getAsLong());
            deviceRepository.save(device);
            log.info("[AckMatcher] device {}: expected_report_interval_seconds ← {}s (command {})",
                    row.getDeviceId(), idle.getAsLong(), row.getId());
        } catch (Exception e) {
            log.warn("[AckMatcher] command {}: expected-interval write-back failed (ACKED state unaffected): {}",
                    row.getId(), e.toString());
        }
    }
}

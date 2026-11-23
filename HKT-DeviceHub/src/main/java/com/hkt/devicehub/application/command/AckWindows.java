package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.infrastructure.config.CommandProperties;
import org.slf4j.Logger;

import java.util.OptionalLong;

/**
 * Single implementation of the ACK-window formula and the payload trust
 * rules (spec §5.1, plan §2b P1 ruling) — Task 7 review fix (2026-11-22).
 * Previously mirrored in {@code CommandReaper.ackWindowSeconds} and
 * {@code AckMatcher.ackWindowSeconds} with a "keep in sync" javadoc, i.e.
 * consistency by memory instead of by construction; the two WARN wordings
 * had already drifted. Both callers now delegate here, so a formula change
 * can only land in one place.
 *
 * <p>Callers keep their own log identity and skip wording via the
 * {@code logTag} / {@code skipReason} parameters ("UNACKED judgment
 * skipped" for the Reaper's UNACKED judgment, "ACK match skipped" for the
 * AckMatcher) — same rules, caller-flavored log lines.</p>
 */
final class AckWindows {

    /** Window factor of the spec §5.1 formula: 2×max(three terms). */
    static final long WINDOW_FACTOR = 2;

    private AckWindows() {
    }

    /**
     * ACK window in seconds: {@code 2×max(snapshot, configured, floor)}
     * (spec §5.1, plan §2b P1 ruling). The configured term exists only for
     * setReportConfig rows and is parsed from the payload canonical JSON; a
     * payload that cannot yield a trustworthy value (unparseable, missing,
     * out of range) yields empty — the caller skips the row with a WARN
     * rather than risking a misjudgment (an early UNACKED for the Reaper, a
     * misattributed ACKED for the matcher). setTimeSync rows carry no
     * configured-interval term — the max runs over the remaining two terms.
     * The snapshot column (not the device current column) is the first term
     * so the future ACKED write-back cannot drift the window (spec §5.1
     * v3.2).
     *
     * @param logTag     caller's log prefix, e.g. {@code "[CommandReaper]"}
     * @param skipReason tail of the skip WARN line, e.g. {@code "UNACKED judgment skipped"}
     */
    static OptionalLong ackWindowSeconds(DeviceCommand row, ObjectMapper objectMapper,
                                         CommandProperties properties, Logger log,
                                         String logTag, String skipReason) {
        long configured = 0L;
        String command = row.getCommand();
        if (CommandType.SET_REPORT_CONFIG.wireName().equals(command)) {
            OptionalLong idle = configuredIdleSeconds(row, objectMapper, log, logTag, skipReason);
            if (idle.isEmpty()) {
                return OptionalLong.empty();
            }
            configured = idle.getAsLong();
        } else if (!CommandType.SET_TIME_SYNC.wireName().equals(command)) {
            log.warn("{} command {}: unknown command '{}' — {}", logTag, row.getId(), command, skipReason);
            return OptionalLong.empty();
        }
        long floor = properties.getAckWindowFloorSeconds();
        long snapshot = row.getExpectedIntervalAtCreation();
        return OptionalLong.of(WINDOW_FACTOR * Math.max(snapshot, Math.max(configured, floor)));
    }

    /**
     * Parses {@code idleReportIntervalMinutes} from the payload canonical
     * JSON into seconds. Anything not a trustworthy platform-valid value
     * (unparseable JSON, missing field, out of the 10–1440 platform range —
     * create() validated it, so a deviation means data drift) yields empty:
     * the row is skipped instead of guessing.
     */
    static OptionalLong configuredIdleSeconds(DeviceCommand row, ObjectMapper objectMapper,
                                              Logger log, String logTag, String skipReason) {
        try {
            JsonNode idle = objectMapper.readTree(row.getPayload()).path("idleReportIntervalMinutes");
            if (idle.canConvertToInt()) {
                int minutes = idle.asInt();
                if (minutes >= ReportConfigPayload.MIN_INTERVAL_MINUTES
                        && minutes <= ReportConfigPayload.MAX_INTERVAL_MINUTES) {
                    return OptionalLong.of(minutes * 60L);
                }
            }
            log.warn("{} command {}: payload idleReportIntervalMinutes missing/out of range ({}) — {}",
                    logTag, row.getId(), row.getPayload(), skipReason);
            return OptionalLong.empty();
        } catch (Exception e) {
            log.warn("{} command {}: payload not parseable ({}) — {}", logTag, row.getId(), e.toString(), skipReason);
            return OptionalLong.empty();
        }
    }
}

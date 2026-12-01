package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hkt.devicehub.application.alarm.AlarmEventPublisher;
import com.hkt.devicehub.application.alarm.DeviceSilenceMonitor;
import com.hkt.devicehub.application.command.DownlinkQueuePort.QueueStatus;
import com.hkt.devicehub.application.command.DownlinkQueuePort.Submission;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.repository.DeviceCommandRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.CommandProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;

import static com.hkt.devicehub.domain.model.DeviceCommandStatus.ACKED;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.EXPIRED;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.FAILED;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.PENDING;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.SENT;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.UNACKED;

/**
 * Reaper: state sync and ACK-window judgment for in-flight downlink commands
 * (plan Task 6, spec §7.3). One scheduled scan every 30 s (configurable,
 * single-instance assumption per plan P-3 — HA would need ShedLock, recorded
 * in the runbook §8; a second instance would double-scan and double-requeue).
 *
 * <p><b>Per-scan work</b>:</p>
 * <ol>
 *   <li><b>State sync</b> (PENDING rows only, spec §5.1 mapping, plan Task 6
 *       ruling): TB {@code QUEUED} → keep PENDING; TB {@code SENT} (gateway
 *       sent, device not confirmed) → keep PENDING as an observation state —
 *       it is NOT our SENT (javadoc on {@link com.hkt.devicehub.domain.model.DeviceCommandStatus});
 *       TB {@code DELIVERED} → SENT with {@code sent_at} (observation time —
 *       the Rpc schema carries no delivery timestamp, runbook §4); TB
 *       {@code SUCCESSFUL} → SENT likewise (oneway never produces it, but the
 *       runbook §4 pre-ruling "treat as SENT" is the only liveness-safe
 *       reading and SUCCESSFUL ⊇ delivered evidence); TB {@code FAILED} →
 *       FAILED("tb rpc failed"); TB {@code TIMEOUT} (retry budget exhausted)
 *       → FAILED("tb rpc timeout", Task 6 ruling — the runbook §4 sketch
 *       grouping TIMEOUT under EXPIRED is superseded); TB {@code EXPIRED} →
 *       EXPIRED; TB {@code DELETED} → FAILED("tb rpc deleted") — the entry
 *       was deleted outside this scan (cancel/supersede crash window or
 *       server-side purge) and the Reaper cannot distinguish the deleter, so
 *       it records the conservative terminal; getStatus {@code NOT_FOUND}
 *       (TB 404: expired-then-purged, supersede crash window) →
 *       FAILED("tb rpc not found", Task 6 ruling). Unmapped/null status →
 *       skip the row + WARN, never misjudge the whole scan.</li>
 *   <li><b>ACK window</b> (SENT rows only): {@code now > sent_at +
 *       2×max(expected_interval_at_creation, configured interval, floor)} →
 *       UNACKED (terminal, NOT a failure — spec §5.1). The configured
 *       interval comes from the row payload canonical JSON; a payload that
 *       cannot yield a trustworthy value (unparseable, missing, out of
 *       range) skips the judgment with a WARN rather than risking an early
 *       UNACKED. setTimeSync rows carry no configured-interval term — the
 *       max runs over the remaining two terms. The snapshot column (not the
 *       device current column) is the first term so the future ACKED
 *       write-back cannot drift the window (spec §5.1 v3.2).</li>
 *   <li><b>Zombie sweep</b> (plan §2b): PENDING rows with {@code tb_rpc_id}
 *       NULL older than 2 min (crash window between the durable insert and
 *       the enqueue) are re-submitted ONCE — frame re-encoded from the row
 *       payload (setReportConfig deserializes {@link ReportConfigPayload};
 *       setTimeSync re-encodes with the current server time, which is the
 *       semantics of a time sync and the original encoded time was never
 *       persisted), seq = the original {@code correlation_id} so the audit
 *       chain stays intact, params = {"payload": "<full frame hex>"} (M0 v31
 *       RawDownlink contract) exactly as Task 4 create, {@code
 *       expirationTime} = now + 86400 s — the
 *       original ttlSeconds is not persisted, so the re-submit RESETS the TTL
 *       semantics (accepted ruling; worst case the fresh entry lives another
 *       24 h). Success → tb_rpc_id set, row stays PENDING. ANY failure
 *       (port exception, device gone, capabilities/payload/seq unresolvable)
 *       → FAILED("zombie requeue failed: …") with no second attempt — the row
 *       already waited out the crash window, one shot, then terminal. The
 *       downlink capability flag is deliberately NOT re-checked: the row
 *       passed all gates at create time, the re-submit is recovery of the
 *       same submission, not a new acceptance.</li>
 * </ol>
 *
 * <p><b>Clock baseline</b>: the application-injected {@link Clock} (the
 * systemClock bean, CommandWiringConfig) is the single source for every
 * window computation — spec §7.3 v3.3 revision. All time columns are written
 * application-side ({@code @PrePersist Instant.now()}), so reading DB now()
 * would create a second clock source; the injected clock also satisfies the
 * plan's "clock injected, mock in tests" requirement.</p>
 *
 * <p><b>ACKED write-back (Task 7 hook, spec §5.5)</b>: deliberately NOT
 * implemented here — phase 1 has no ACKED source (the Task 7 AckMatcher ships
 * flag-off), and this scan loads only PENDING/SENT rows anyway. When Task 7
 * lands and the flag goes on, the write-back belongs at the ACKED transition
 * site (AckMatcher), not in this scan:
 * {@code registered_devices.expected_report_interval_seconds ←
 * idleReportIntervalMinutes × 60} (runMode=1 keeps the same value).</p>
 *
 * <p><b>Silence &amp; health sweep</b> (plan Task 11): mounted at the END of
 * the round (ruling 1) — {@link DeviceSilenceMonitor#scan()} runs after state
 * sync and the zombie sweep, so the rows those steps just transitioned
 * participate in the silence judgment with the newest facts. The switch is
 * this Reaper's {@code reaper.enabled} (shared round); the monitor swallows
 * its own failures per section and the call site carries a belt-and-braces
 * catch, so the sweep can never break the command scan.</p>
 *
 * <p><b>Metrics</b> (plan Task 11, {@link CommandMetrics}): every persisted
 * transition site below increments {@code devicehub.commands.transition}
 * (status tag), and each enabled round records {@code devicehub.reaper.scan}.</p>
 *
 * <p><b>Failure isolation</b> (acceptance §9.11): every row is processed in
 * its own try/catch — a TB outage leaves each row untouched (no sync, no
 * misjudgment) and the scan still covers the remaining rows. No
 * {@code @Transactional} on purpose: every DB write is a single
 * repository-save transaction, so no transaction is ever held across a
 * {@link DownlinkQueuePort} HTTP call (CommandService precedent).</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CommandReaper {

    /**
     * Crash-window grace before a tb_rpc_id-less PENDING row is re-submitted
     * (plan §2b: "创建超过 2min 且 tb_rpc_id 为 NULL 的行重投一次").
     */
    static final Duration ZOMBIE_REQUEUE_AFTER = Duration.ofMinutes(2);

    /** device_commands.failure_reason column width (V7, spec §5.2). */
    private static final int FAILURE_REASON_MAX = 256;

    private final DeviceCommandRepository commandRepository;
    private final RegisteredDeviceRepository deviceRepository;
    private final DownlinkQueuePort queuePort;
    private final DownlinkEncoder downlinkEncoder;
    private final ObjectMapper objectMapper;
    private final CommandProperties properties;
    private final Clock clock;

    /**
     * Alarm events (plan Task 10, spec §5.6): wired at the toFailed and
     * EXPIRED transition sites below. Every publisher entry point swallows
     * its own failures (WARN only), so this call can never break a scan —
     * the alarm pipeline must not influence the state machine. UNACKED is
     * deliberately NOT wired (outcome unknown, not a failure).
     */
    private final AlarmEventPublisher alarmEventPublisher;

    /**
     * Device silence &amp; health monitor (plan Task 11): invoked at the END
     * of every enabled round — see the class javadoc. Same failure-isolation
     * red line as the alarm pipeline: the command state machine comes first.
     */
    private final DeviceSilenceMonitor silenceMonitor;

    /** Transition counters + the scan-round timer (plan Task 11 metrics). */
    private final CommandMetrics metrics;

    /**
     * One scan round. Runs unconditionally when enabled — every step is
     * exception-isolated so the scheduler never sees a thrown error. The
     * timer ({@code devicehub.reaper.scan}) wraps the whole enabled round
     * including the silence sweep.
     */
    @Scheduled(fixedDelayString = "${devicehub.commands.reaper.interval-ms:30000}",
            initialDelayString = "${devicehub.commands.reaper.initial-delay-ms:30000}")
    public void reap() {
        if (!properties.getReaper().isEnabled()) {
            return; // plan P-3 master switch: off = zero scanning, zero TB traffic
        }
        metrics.reaperScanTimer().record(this::scanRound);
    }

    private void scanRound() {
        long startNanos = System.nanoTime();
        List<DeviceCommand> inFlight;
        List<DeviceCommand> zombies;
        try {
            inFlight = commandRepository.findByStatusIn(List.of(PENDING, SENT));
            zombies = commandRepository.findByStatusAndTbRpcIdIsNullAndCreatedAtBefore(
                    PENDING, clock.instant().minus(ZOMBIE_REQUEUE_AFTER));
        } catch (Exception e) {
            log.warn("[CommandReaper] scan aborted before any sync (no misjudgment): {}", summarize(e));
            return;
        }
        log.info("[CommandReaper] scan start: {} in-flight, {} zombie candidate(s)",
                inFlight.size(), zombies.size());
        Tallies t = new Tallies();
        for (DeviceCommand row : inFlight) {
            try {
                switch (row.getStatus()) {
                    case PENDING -> syncPending(row, t);
                    case SENT -> judgeAckWindow(row, t);
                    // Unreachable from the finder; kept explicit for safety.
                    default -> log.warn("[CommandReaper] command {}: unexpected scanned status {} — skipped",
                            row.getId(), row.getStatus());
                }
            } catch (Exception e) {
                t.skipped++;
                log.warn("[CommandReaper] command {}: sync failed, row left untouched: {}",
                        row.getId(), summarize(e));
            }
        }
        sweepZombies(zombies, t);
        reconcileExpectedIntervals(t);
        // C3: MQ-degraded PENDING alarm rows get their retry sweep here —
        // publisher swallows its own failures (red line holds).
        alarmEventPublisher.retryPending();
        sweepSilence();
        log.info("[CommandReaper] scan done: sent={} expired={} failed={} unacked={} zombieRequeued={} "
                        + "zombieFailed={} reconciled={} skipped={} in {} ms",
                t.sent, t.expired, t.failed, t.unacked, t.zombieRequeued, t.zombieFailed,
                t.reconciled, t.skipped, (System.nanoTime() - startNanos) / 1_000_000);
    }

    /**
     * Newest-first order used to pick the row a device is reconciled against:
     * by ACK time first (the device applies commands in reception order, so
     * the last acknowledged one is its current configuration), then by row
     * id. Rows without an ACK time sort oldest.
     */
    private static final Comparator<DeviceCommand> NEWEST_ACKED_FIRST =
            Comparator.comparing(DeviceCommand::getAckedAt, Comparator.nullsFirst(Comparator.<Instant>naturalOrder()))
                    .thenComparing(DeviceCommand::getId, Comparator.nullsFirst(Comparator.<Long>naturalOrder()))
                    .reversed();

    /**
     * Idempotent reconcile for the expected-interval write-back (MR-4 review
     * B2): a crash between the AckMatcher's ACKED CAS and the column-level
     * UPDATE would leave the device column at its old value forever. Every
     * round re-checks the device column against the NEWEST ACKED
     * setReportConfig row of each device and re-writes on mismatch.
     *
     * <p>Only the newest acknowledged row per device counts (2026-12-01,
     * found while verifying the ledger command composer): checking every
     * ACKED row rewrote the column back and forth each round as soon as one
     * device held two acknowledged interval commands with different values,
     * and which value survived depended on the row order of an unordered
     * query. Command volume is small (downlinks are rare), so scanning all
     * ACKED setReportConfig rows is bounded in practice; failures are
     * per-row isolated.</p>
     */
    private void reconcileExpectedIntervals(Tallies t) {
        List<DeviceCommand> acked;
        try {
            acked = commandRepository.findByStatusAndCommand(ACKED, "setReportConfig");
        } catch (Exception e) {
            log.warn("[CommandReaper] expected-interval reconcile aborted: {}", summarize(e));
            return;
        }
        Map<Long, DeviceCommand> newestPerDevice = new HashMap<>();
        for (DeviceCommand row : acked) {
            newestPerDevice.merge(row.getDeviceId(), row,
                    (a, b) -> NEWEST_ACKED_FIRST.compare(a, b) <= 0 ? a : b);
        }
        for (DeviceCommand row : newestPerDevice.values()) {
            try {
                OptionalLong idle = AckWindows.configuredIdleSeconds(row, objectMapper, log,
                        "[CommandReaper]", "reconcile skipped");
                if (idle.isEmpty()) {
                    continue; // trust rule already WARN-logged — never guess a value
                }
                int target = (int) idle.getAsLong();
                RegisteredDevice device = deviceRepository.findById(row.getDeviceId()).orElse(null);
                if (device == null) {
                    continue; // device row gone — nothing to reconcile against
                }
                if (device.getExpectedReportIntervalSeconds() != target) {
                    int updated = deviceRepository.updateExpectedReportIntervalSeconds(
                            row.getDeviceId(), target);
                    if (updated == 1) {
                        t.reconciled++;
                        log.info("[CommandReaper] device {}: expected_report_interval_seconds "
                                        + "reconciled to {}s (command {})",
                                row.getDeviceId(), target, row.getId());
                    }
                }
            } catch (Exception e) {
                log.warn("[CommandReaper] command {}: expected-interval reconcile failed: {}",
                        row.getId(), summarize(e));
            }
        }
    }

    // ---------------------------------------------------------- state sync

    /**
     * Maps the TB persistent RPC status onto the local row (ruling table in
     * the class javadoc). Rows without {@code tbRpcId} are never queried —
     * the zombie sweep owns them.
     */
    private void syncPending(DeviceCommand row, Tallies t) {
        if (row.getTbRpcId() == null) {
            return; // crash-window row, younger than the sweep cutoff (or mid-sweep)
        }
        QueueStatus status = queuePort.getStatus(row.getTbRpcId()); // throws → outer catch, row untouched
        if (status == null) {
            t.skipped++;
            log.warn("[CommandReaper] command {}: queue returned no status — row left untouched", row.getId());
            return;
        }
        switch (status) {
            case QUEUED -> { }   // keep PENDING
            case SENT -> { }     // keep PENDING: gateway sent, device not confirmed — observation state
            case DELIVERED, SUCCESSFUL -> toSent(row, t);
            case FAILED -> toFailed(row, "tb rpc failed", t);
            case TIMEOUT -> toFailed(row, "tb rpc timeout", t);
            case EXPIRED -> {
                row.setStatus(EXPIRED);
                commandRepository.save(row);
                metrics.transition(EXPIRED);
                // Plan Task 10: terminal transition fires one COMMAND_TERMINAL
                // alarm (WARN, dedup-key cmd:<id>) — failures swallowed inside.
                alarmEventPublisher.onCommandTerminal(row);
                t.expired++;
            }
            case DELETED -> toFailed(row, "tb rpc deleted", t);
            case NOT_FOUND -> toFailed(row, "tb rpc not found", t);
            default -> {
                // Unknown future QueueStatus value: skip + WARN, never misjudge.
                t.skipped++;
                log.warn("[CommandReaper] command {}: queue status {} unmapped — row left untouched",
                        row.getId(), status);
            }
        }
    }

    private void toSent(DeviceCommand row, Tallies t) {
        if (row.getSentAt() == null) {
            // Observation time — the Rpc schema carries no delivery timestamp.
            row.setSentAt(clock.instant());
        }
        row.setStatus(SENT);
        commandRepository.save(row);
        metrics.transition(SENT);
        t.sent++;
    }

    private void toFailed(DeviceCommand row, String reason, Tallies t) {
        row.setStatus(FAILED);
        row.setFailureReason(reason);
        commandRepository.save(row);
        metrics.transition(FAILED);
        // Plan Task 10: terminal transition fires one COMMAND_TERMINAL alarm
        // (WARN, dedup-key cmd:<id>) — failures swallowed inside.
        alarmEventPublisher.onCommandTerminal(row);
        t.failed++;
    }

    /**
     * Plan Task 11 (ruling 1): the silence/health sweep rides the END of this
     * round, after state sync and the zombie sweep — the newest facts win.
     * Never throws (the monitor swallows per section; this outer catch is
     * belt and braces so the round's own log line still lands).
     */
    private void sweepSilence() {
        try {
            silenceMonitor.scan();
        } catch (Exception e) {
            log.warn("[CommandReaper] silence sweep aborted, command scan unaffected: {}", summarize(e));
        }
    }

    // --------------------------------------------------------- ack window

    /**
     * SENT rows only: window exhausted without an ACK → UNACKED (terminal,
     * not a failure — failure_reason stays empty). The TB side is NOT queried
     * for SENT rows: TB DELIVERED is the last oneway state and the window is
     * judged locally from sent_at.
     */
    private void judgeAckWindow(DeviceCommand row, Tallies t) {
        Instant sentAt = row.getSentAt();
        if (sentAt == null) {
            t.skipped++;
            log.warn("[CommandReaper] command {}: SENT row without sent_at — UNACKED judgment skipped",
                    row.getId());
            return;
        }
        OptionalLong window = AckWindows.ackWindowSeconds(row, objectMapper, properties,
                log, "[CommandReaper]", "UNACKED judgment skipped");
        if (window.isEmpty()) {
            t.skipped++;
            return; // reason already WARN-logged inside AckWindows.ackWindowSeconds
        }
        // Strictly after the deadline (ruling: now > sent_at + window).
        // CAS, not a whole-entity save (MR-4 review B1): `row` is a detached
        // round-start snapshot — if the AckMatcher transitioned this row to
        // ACKED mid-scan, a plain merge would flip it back to UNACKED and
        // null the acked_at ("UNACKED yet write-back done", violating spec
        // §5.1 terminal-no-revival). 0 rows = the matcher won; stand down.
        if (clock.instant().isAfter(sentAt.plusSeconds(window.getAsLong()))) {
            int updated = commandRepository.casTransitionToUnacked(row.getId(), clock.instant());
            if (updated == 1) {
                metrics.transition(UNACKED);
                t.unacked++;
            } else {
                t.skipped++;
                log.info("[CommandReaper] command {}: no longer SENT at UNACKED judgment — "
                        + "ACKED mid-scan, standing down", row.getId());
            }
        }
    }

    // ------------------------------------------------------- zombie sweep

    private void sweepZombies(List<DeviceCommand> zombies, Tallies t) {
        for (DeviceCommand row : zombies) {
            try {
                requeueZombie(row);
                t.zombieRequeued++;
            } catch (Exception e) {
                t.zombieFailed++;
                // One shot only (plan §2b): the row already waited out the
                // crash window — any failure goes straight to the terminal.
                row.setStatus(FAILED);
                row.setFailureReason(truncate("zombie requeue failed: " + summarize(e)));
                commandRepository.save(row);
                metrics.transition(FAILED);
                // Plan Task 10 (review fix): this inline FAILED is a terminal
                // transition too — same COMMAND_TERMINAL alarm semantics as
                // the toFailed verdicts (failures swallowed inside the
                // publisher, the sweep loop is unaffected).
                alarmEventPublisher.onCommandTerminal(row);
                log.warn("[CommandReaper] command {} (device {}): zombie requeue failed, row FAILED",
                        row.getId(), row.getDeviceId());
            }
        }
    }

    /**
     * Re-submits one zombie row once. The rebuilt submission matches the
     * Task 4 create() shape exactly: method {@code RawDownlink} with params
     * {"payload": "<full frame hex>"} (M0 rule-chain v31 contract — fPort/
     * confirmed are hardcoded by the rule chain, never sent), seq = the
     * original correlation_id. expirationTime is now + the 24 h default —
     * the original ttlSeconds was never persisted, so the re-submit resets
     * the TTL semantics (class javadoc).
     */
    private void requeueZombie(DeviceCommand row) throws JsonProcessingException {
        RegisteredDevice device = deviceRepository.findById(row.getDeviceId())
                .orElseThrow(() -> new IllegalStateException(
                        "device " + row.getDeviceId() + " not found — nothing to submit against"));
        if (device.getTbDeviceId() == null) {
            throw new IllegalStateException("device " + row.getDeviceId() + " has no ThingsBoard binding");
        }
        int seq = parseAuditSeq(row);
        byte[] frame = buildFrame(row, seq);
        ObjectNode params = objectMapper.createObjectNode();
        params.put("payload", toHex(frame));
        ObjectNode additionalInfo = objectMapper.createObjectNode();
        additionalInfo.put("correlationId", String.valueOf(seq));
        UUID rpcId = queuePort.submit(new Submission(
                device.getTbDeviceId().toString(), CommandService.DOWNLINK_METHOD, params,
                clock.millis() + CommandService.DEFAULT_TTL_SECONDS * 1000L, null, additionalInfo));
        row.setTbRpcId(rpcId);
        commandRepository.save(row); // stays PENDING — normal state sync resumes next round
    }

    /** seq = the ORIGINAL correlation_id (ruling: keep the audit chain intact). */
    private int parseAuditSeq(DeviceCommand row) {
        String correlationId = row.getCorrelationId();
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalStateException("correlation_id missing — audit chain cannot be preserved");
        }
        // NumberFormatException / out-of-range seq (encoder validates 0-255)
        // propagate as requeue failures → FAILED.
        return Integer.parseInt(correlationId.trim());
    }

    /**
     * Re-encodes the downlink frame from the row payload. Checked/unchecked
     * parse failures propagate as requeue failures → FAILED (sweep catch).
     */
    private byte[] buildFrame(DeviceCommand row, int seq) throws JsonProcessingException {
        CommandType type = CommandType.fromWireName(row.getCommand()); // unknown → requeue failure
        return switch (type) {
            case SET_REPORT_CONFIG -> downlinkEncoder.encodeSetReportConfig(seq,
                    objectMapper.readValue(row.getPayload(), ReportConfigPayload.class));
            case SET_TIME_SYNC -> downlinkEncoder.encodeSetTimeSync(seq);
        };
    }

    // ------------------------------------------------------------- helpers

    private static String toHex(byte[] bytes) {
        return HexFormat.of().withUpperCase().formatHex(bytes);
    }

    private static String truncate(String text) {
        return text.length() > FAILURE_REASON_MAX ? text.substring(0, FAILURE_REASON_MAX) : text;
    }

    /** Unwraps Jackson wrapper exceptions down to the informative root message. */
    private static String summarize(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String summary = root.getClass().getSimpleName() + ": "
                + (root.getMessage() != null ? root.getMessage() : root.toString());
        return truncate(summary);
    }

    /** Per-round counters behind the end-of-round observation log line. */
    private static final class Tallies {
        int sent;
        int expired;
        int failed;
        int unacked;
        int zombieRequeued;
        int zombieFailed;
        int reconciled;
        int skipped;
    }
}

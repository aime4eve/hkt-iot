package com.hkt.devicehub.application.alarm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hkt.devicehub.domain.alarm.AlarmEvent;
import com.hkt.devicehub.domain.alarm.AlarmEventSource;
import com.hkt.devicehub.domain.alarm.AlarmEventStatus;
import com.hkt.devicehub.domain.alarm.AlarmSeverity;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.repository.AlarmEventRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.AlarmProperties;
import com.hkt.devicehub.infrastructure.mq.NotifyRequestMessage;
import com.hkt.devicehub.infrastructure.mq.NotifyRequestProducer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Alarm-event pipeline (plan Task 10, spec §5.6 v3.1/v3.2): persist FIRST
 * (PENDING — audit floor, "先落库再发布") → storm-aggregation gate →
 * NOTIFY_REQUEST publish → status PUBLISHED on success, stay PENDING on MQ
 * degradation (v3.2 status semantics).
 *
 * <p><b>Failure isolation red line</b> (plan Task 10, Task 4/6 precedent):
 * the alarm pipeline must NEVER influence the command state machine. Every
 * entry point swallows all exceptions, WARN-logs, and answers normally — a
 * DB or MQ outage must not fail a command transition that calls into this
 * class.</p>
 *
 * <p><b>Storm aggregation</b> (spec §5.6: dedup-key + max-per-minute=10, plan
 * Task 10 ruling): an in-process sliding window per dedup-key (P-3
 * single-instance assumption — no dedup_key column, no shared store). Window
 * boundaries, precisely:</p>
 * <ul>
 *   <li>The window holds the instants of gate-passed (normally published)
 *       events; entries older than {@code devicehub.alarm.aggregate-window-seconds}
 *       (default 60) are evicted on every gate visit, so the window slides.</li>
 *   <li>While {@code aggregateThreshold} (default 10) gate-passed events are
 *       inside the window, further events are persisted as AGGREGATED and NOT
 *       published ("第 11 条起 → AGGREGATED 落库不发布").</li>
 *   <li>The threshold-crossing event additionally sends ONE summary
 *       NOTIFY_REQUEST ("[AGGREGATED] <source>", body carries the counts).
 *       The summary is latched per window per dedup-key (time-based: a new
 *       summary fires only once the previous one has slid out of the
 *       window) — a burst yields exactly one summary ("10 条正常 + 1 条汇总"),
 *       a sustained storm degrades to one summary per window, never one per
 *       row.</li>
 *   <li>Restart re-seed: the in-process window is lost on restart, and an
 *       empty window is not proof of an empty DB window. When the in-process
 *       window is empty, the gate consults
 *       {@code countBySourceAndDeviceIdAndCreatedAtAfter} (the dedup-key is
 *       not persisted, so source+device is the closest proxy — applied only
 *       when the event carries a deviceId). Conservative direction only: it
 *       may over-aggregate right after a restart, never over-notify.</li>
 *   <li>Timestamps are recorded at gate-pass time (before the MQ send), so a
 *       failed send still consumes window quota — the conservative direction
 *       for a failing broker (fewer messages, not more).</li>
 * </ul>
 *
 * <p><b>Transaction boundary</b>: deliberately NO {@code @Transactional} —
 * every DB write is a single repository-save transaction, so no transaction
 * is ever held across the MQ send (CommandService precedent).</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AlarmEventPublisher {

    /** alarm_events.title column width (V8). */
    private static final int TITLE_MAX = 256;

    /** Dead-window sweep cadence (gate calls); amortized O(1) bookkeeping. */
    private static final int DEAD_WINDOW_SWEEP_EVERY = 256;

    private final AlarmEventRepository alarmEventRepository;
    private final RegisteredDeviceRepository deviceRepository;
    private final NotifyRequestProducer notifyRequestProducer;
    private final AlarmProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /** In-process storm-aggregation state, one per dedup-key (P-3). */
    private final ConcurrentHashMap<String, WindowState> windows = new ConcurrentHashMap<>();

    /** Gate call counter driving the periodic dead-window sweep. */
    private final AtomicInteger gateCalls = new AtomicInteger();

    /**
     * Alarm event for a command terminal transition (spec §5.6 event-source
     * matrix: FAILED/EXPIRED fire ONCE at the transition site — the dedup-key
     * {@code cmd:<commandId>} makes that structural, a terminal state never
     * revives; UNACKED is deliberately NOT wired — "outcome unknown", not a
     * failure). Called AFTER the transition is persisted; safe to call from
     * any state-machine site because everything below is swallowed.
     */
    public void onCommandTerminal(DeviceCommand row) {
        try {
            RegisteredDevice device = deviceRepository.findById(row.getDeviceId()).orElse(null);
            AlarmEvent event = new AlarmEvent();
            event.setSource(AlarmEventSource.COMMAND_TERMINAL);
            event.setSeverity(AlarmSeverity.WARN);
            event.setDeviceId(row.getDeviceId());
            event.setProject(device != null ? device.getProject() : null);
            event.setTitle(truncate("command " + row.getCommand() + " " + row.getStatus().name()));
            event.setDetail(commandDetail(row, device));
            String body = "command " + row.getCommand() + " on device " + row.getDeviceId()
                    + " reached terminal status " + row.getStatus().name()
                    + (row.getFailureReason() != null ? " — " + row.getFailureReason() : "");
            publish(event, "cmd:" + row.getId(), body);
        } catch (Exception e) {
            // Red line: an alarm-pipeline failure must never fail the command
            // transition that triggered it — swallow + WARN only.
            log.warn("[AlarmEvent] command terminal event for command {} failed: {}",
                    row.getId(), summarize(e));
        }
    }

    /**
     * Full pipeline for one alarm event. Never throws.
     *
     * @param event      the event (status is managed here, caller need not set it)
     * @param dedupKey   business dedup key of the NOTIFY_REQUEST payload
     *                   (spec §5.6; not persisted — in-process window key)
     * @param notifyBody human-readable body for the notification; falls back
     *                   to the title when null
     */
    public void publish(AlarmEvent event, String dedupKey, String notifyBody) {
        try {
            event.setStatus(AlarmEventStatus.PENDING);
            AlarmEvent saved = alarmEventRepository.save(event);

            if (!properties.isNotifyEnabled()) {
                // Persist-only transition state (spec §5.6): rows stay PENDING,
                // no aggregation gate (nothing to protect, console sees all).
                log.debug("[AlarmEvent] notify disabled — event {} stays PENDING", saved.getId());
                return;
            }
            if (gate(saved, dedupKey) == GateDecision.AGGREGATE) {
                saved.setStatus(AlarmEventStatus.AGGREGATED);
                alarmEventRepository.save(saved);
                return;
            }
            boolean sent = notifyRequestProducer.publish(toNotifyRequest(saved, dedupKey, notifyBody));
            if (sent) {
                saved.setStatus(AlarmEventStatus.PUBLISHED);
                alarmEventRepository.save(saved);
            } else {
                // MQ degraded (producer already WARN-logged): row stays PENDING
                // per the v3.2 status semantics; the pipeline itself continues.
                log.warn("[AlarmEvent] NOTIFY_REQUEST degraded — event {} stays PENDING", saved.getId());
            }
        } catch (Exception e) {
            log.warn("[AlarmEvent] publish pipeline failed for event {}: {}",
                    event.getTitle(), summarize(e));
        }
    }

    // ------------------------------------------------- storm aggregation

    private GateDecision gate(AlarmEvent saved, String dedupKey) {
        Instant now = clock.instant();
        Instant cutoff = now.minus(Duration.ofSeconds(properties.getAggregateWindowSeconds()));
        int threshold = properties.getAggregateThreshold();
        if (gateCalls.incrementAndGet() % DEAD_WINDOW_SWEEP_EVERY == 0) {
            sweepDeadWindows();
        }
        WindowState state = windows.computeIfAbsent(dedupKey, k -> new WindowState());
        synchronized (state) {
            state.sends.removeIf(ts -> !ts.isAfter(cutoff));
            if (state.sends.size() >= threshold) {
                return aggregate(state, saved, dedupKey, state.sends.size(), cutoff);
            }
            // Restart re-seed (class javadoc): empty in-process window + a
            // DB window that already holds >= threshold rows for the same
            // source+device → keep the suppression running.
            if (state.sends.isEmpty() && saved.getDeviceId() != null) {
                long dbCount = alarmEventRepository.countBySourceAndDeviceIdAndCreatedAtAfter(
                        saved.getSource(), saved.getDeviceId(), cutoff);
                if (dbCount >= threshold) {
                    return aggregate(state, saved, dedupKey, dbCount, cutoff);
                }
            }
            state.sends.addLast(now);
            return GateDecision.PUBLISH;
        }
    }

    /**
     * Suppress this event (caller persists it as AGGREGATED) and send at most
     * ONE summary per window per dedup-key: the time-based latch
     * ({@code lastSummary} inside the window) gives the plan's "10 条正常 +
     * 1 条汇总" for a burst and degrades to 1 summary per window under a
     * sustained storm — no per-row summary spam.
     */
    private GateDecision aggregate(WindowState state, AlarmEvent saved,
                                   String dedupKey, long windowVolume, Instant cutoff) {
        if (state.lastSummary == null || !state.lastSummary.isAfter(cutoff)) {
            state.lastSummary = clock.instant(); // latch BEFORE the send (single-flight, lock held)
            sendAggregateSummary(saved, dedupKey, windowVolume);
        }
        return GateDecision.AGGREGATE;
    }

    /**
     * One summary NOTIFY_REQUEST per threshold crossing (class javadoc).
     * Send failure is WARN-logged only — the AGGREGATED row is already
     * persisted, the summary is best-effort.
     */
    private void sendAggregateSummary(AlarmEvent saved, String dedupKey, long windowVolume) {
        String title = "[AGGREGATED] " + saved.getSource().name();
        String body = windowVolume + " alarm event(s) for key " + dedupKey
                + " within the last " + properties.getAggregateWindowSeconds()
                + "s exceeded the publish threshold (" + properties.getAggregateThreshold()
                + "); further same-key events are persisted as AGGREGATED and summarized here.";
        NotifyRequestMessage summary = new NotifyRequestMessage(
                UUID.randomUUID().toString(), clock.instant(),
                NotifyRequestMessage.SERVICE_KEY, null,
                saved.getSource().name(), saved.getSeverity().name(),
                null, null,
                truncate(title), body, "aggregate:" + dedupKey);
        boolean sent = notifyRequestProducer.publish(summary);
        if (!sent) {
            log.warn("[AlarmEvent] aggregate summary degraded for key {} — row already persisted as AGGREGATED",
                    dedupKey);
        }
    }

    // ----------------------------------------------------------- helpers

    /**
     * Drops fully-dead window entries (empty deque, summary latch expired)
     * so the map cannot grow without bound — command dedup-keys are one-shot
     * and never visited again after their single event. Runs every
     * {@link #DEAD_WINDOW_SWEEP_EVERY} gate calls; each entry is removed
     * under its own lock with a re-check, so a concurrent gate on that key
     * either wins the lock first (entry alive → kept) or recreates state.
     */
    private void sweepDeadWindows() {
        Instant cutoff = clock.instant()
                .minus(Duration.ofSeconds(properties.getAggregateWindowSeconds()));
        windows.forEach((key, state) ->
                windows.computeIfPresent(key, (k, st) -> {
                    synchronized (st) {
                        boolean latchExpired = st.lastSummary == null || !st.lastSummary.isAfter(cutoff);
                        return (st.sends.isEmpty() && latchExpired) ? null : st;
                    }
                }));
    }

    /**
     * detail JSONB for COMMAND_TERMINAL events (plan Task 10 field list):
     * deviceId / devEui / command / status / failureReason / correlationId /
     * tbRpcId / occurredAt — nulls omitted.
     */
    private String commandDetail(DeviceCommand row, RegisteredDevice device) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("deviceId", row.getDeviceId());
        if (device != null && device.getDevEui() != null) {
            node.put("devEui", device.getDevEui());
        }
        node.put("command", row.getCommand());
        node.put("status", row.getStatus().name());
        if (row.getFailureReason() != null) {
            node.put("failureReason", row.getFailureReason());
        }
        if (row.getCorrelationId() != null) {
            node.put("correlationId", row.getCorrelationId());
        }
        if (row.getTbRpcId() != null) {
            node.put("tbRpcId", row.getTbRpcId().toString());
        }
        node.put("occurredAt", clock.instant().toString());
        return node.toString();
    }

    /**
     * NOTIFY_REQUEST payload for one alarm event (spec §5.6 contract):
     * envelope per kernel M6 (eventId UUID / occurredAt / serviceKey; tenantId
     * null — see {@link NotifyRequestMessage}), recipient and channel-hints
     * empty — DeviceHub publishes unaddressed, severity default routing
     * happens in L2.
     */
    private NotifyRequestMessage toNotifyRequest(AlarmEvent event, String dedupKey, String notifyBody) {
        return new NotifyRequestMessage(
                UUID.randomUUID().toString(),
                clock.instant(),
                NotifyRequestMessage.SERVICE_KEY,
                null,
                event.getSource().name(),
                event.getSeverity().name(),
                null,
                null,
                event.getTitle(),
                notifyBody != null ? notifyBody : event.getTitle(),
                dedupKey);
    }

    private static String truncate(String text) {
        return text.length() > TITLE_MAX ? text.substring(0, TITLE_MAX) : text;
    }

    /** Unwraps Jackson wrapper exceptions down to the informative root message. */
    private static String summarize(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": "
                + (root.getMessage() != null ? root.getMessage() : root.toString());
    }

    private enum GateDecision {
        PUBLISH,
        AGGREGATE
    }

    /** Sliding-window state of one dedup-key. Guarded by synchronized(this). */
    private static final class WindowState {
        /** Gate-pass instants inside the window, oldest first. */
        final Deque<Instant> sends = new ArrayDeque<>();
        /** Last aggregate-summary instant (time-based latch, one per window). */
        Instant lastSummary;
    }
}

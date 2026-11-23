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
import com.hkt.devicehub.domain.model.DeviceProject;
import com.hkt.devicehub.infrastructure.config.AlarmProperties;
import com.hkt.devicehub.infrastructure.mq.NotifyRequestMessage;
import com.hkt.devicehub.infrastructure.mq.NotifyRequestProducer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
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
 *
 * <p><b>Task 11 entry points</b>: {@link #onDeviceSilent}, {@link #onProjectSilent},
 * {@link #onIntegrationFailure} and {@link #onDeviceResolved} feed the device
 * silence / health monitor into this same pipeline (persist → gate → publish
 * fully reused; severity per the spec §5.6 event-source matrix). The monitor
 * owns the DB-backed semantic dedup (6 h windows) BEFORE calling these —
 * the publisher itself dedups only via the storm gate.</p>
 */
@Service
@Slf4j
public class AlarmEventPublisher {

    /** alarm_events.title column width (V8). */
    private static final int TITLE_MAX = 256;

    /** Dead-window sweep cadence (gate calls); amortized O(1) bookkeeping. */
    private static final int DEAD_WINDOW_SWEEP_EVERY = 256;

    /**
     * Dedup-key prefixes of the Task 11 monitor events (plan Task 11 ruling;
     * keys are NOT persisted — the monitor's own DB-backed dedup queries are
     * the restart-safe anchor, these only carry into the NOTIFY_REQUEST
     * payload and the in-process storm window).
     */
    static final String KEY_SILENCE_DEVICE = "silence:dev:";
    static final String KEY_SILENCE_PROJECT = "silence:proj:";
    static final String KEY_INTEGRATION_DEVICE = "integration:dev:";
    static final String KEY_RESOLVED_DEVICE = "resolved:dev:";

    private final AlarmEventRepository alarmEventRepository;
    private final RegisteredDeviceRepository deviceRepository;
    private final NotifyRequestProducer notifyRequestProducer;
    private final AlarmProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final MeterRegistry meterRegistry;

    /**
     * MR-4 review C4: the MQ send runs on a dedicated bounded pool, never on
     * a REST request thread or the shared {@code scheduling-1} (a slow broker
     * must not stall the Reaper's sibling scheduled jobs). Tests inject a
     * same-thread executor for determinism.
     */
    private final Executor alarmPublishExecutor;

    /** In-process storm-aggregation state, one per dedup-key (P-3). */
    private final ConcurrentHashMap<String, WindowState> windows = new ConcurrentHashMap<>();

    /** Gate call counter driving the periodic dead-window sweep. */
    private final AtomicInteger gateCalls = new AtomicInteger();

    public AlarmEventPublisher(AlarmEventRepository alarmEventRepository,
                               RegisteredDeviceRepository deviceRepository,
                               NotifyRequestProducer notifyRequestProducer,
                               AlarmProperties properties,
                               ObjectMapper objectMapper,
                               Clock clock,
                               MeterRegistry meterRegistry,
                               Executor alarmPublishExecutor) {
        this.alarmEventRepository = alarmEventRepository;
        this.deviceRepository = deviceRepository;
        this.notifyRequestProducer = notifyRequestProducer;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.meterRegistry = meterRegistry;
        this.alarmPublishExecutor = alarmPublishExecutor;
        registerPendingGauge(); // C3: PENDING backlog gauge, registered once
    }

    /**
     * Alarm event for a command terminal transition (spec §5.6 event-source
     * matrix: FAILED/EXPIRED fire ONCE at the transition site — a terminal
     * state never revives; UNACKED is deliberately NOT wired ("outcome
     * unknown", not a failure). MR-4 review C2: the dedup-key is
     * {@code cmd:<deviceId>} so a per-device storm aggregates. Called AFTER
     * the transition is persisted; safe to call from any state-machine site
     * because everything below is swallowed.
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
            // C2: key by DEVICE, not by row — a storm of 11 different
            // commands failing on one device must aggregate (row-keyed keys
            // were all unique and the gate never fired).
            publish(event, "cmd:" + row.getDeviceId(), body);
        } catch (Exception e) {
            // Red line: an alarm-pipeline failure must never fail the command
            // transition that triggered it — swallow + WARN only.
            log.warn("[AlarmEvent] command terminal event for command {} failed: {}",
                    row.getId(), summarize(e));
        }
    }

    // --------------------------------------------------- task 11 monitors

    /**
     * Single-device silence alarm (plan Task 11, spec §5.6 event matrix row
     * "单设备静默"): WARN, device and project filled, dedup-key
     * {@code silence:dev:<id>}, detail carries lastEventAt / expectedInterval
     * / over-window duration. Called by {@link DeviceSilenceMonitor} only
     * after its own DB-backed dedup check — a repeat call inside the dedup
     * window would still publish (the monitor is the sole gatekeeper).
     */
    public void onDeviceSilent(RegisteredDevice device, Duration silentFor, Duration threshold) {
        try {
            AlarmEvent event = new AlarmEvent();
            event.setSource(AlarmEventSource.DEVICE_SILENT);
            event.setSeverity(AlarmSeverity.WARN);
            event.setDeviceId(device.getId());
            event.setProject(device.getProject());
            event.setTitle(truncate("device silent: " + device.getDevEui()
                    + " no uplink for " + humanize(silentFor)));
            event.setDetail(silenceDetail(device, silentFor, threshold));
            String body = "device " + device.getDevEui() + " (project " + device.getProject()
                    + ") has not reported since " + device.getLastEventAt() + " — silent for "
                    + humanize(silentFor) + " (expected interval "
                    + device.getExpectedReportIntervalSeconds() + "s, alert window "
                    + threshold.getSeconds() + "s)";
            publish(event, KEY_SILENCE_DEVICE + device.getId(), body);
        } catch (Exception e) {
            // Red line: the monitor sweep must never fail because of the
            // alarm pipeline — swallow + WARN only (Task 10 precedent).
            log.warn("[AlarmEvent] device silent event for device {} failed: {}",
                    device.getId(), summarize(e));
        }
    }

    /**
     * Project-wide silence alarm (plan Task 11, spec §5.6 event matrix row
     * "全体设备静默"): ONE CRITICAL per project per dedup window with
     * device_id NULL and dedup-key {@code silence:proj:<project>} — the
     * platform/gateway-side failure signature. Individual device WARNs for
     * the same project are suppressed by the monitor while this condition
     * holds ("个体语义已被 project 级覆盖").
     */
    public void onProjectSilent(DeviceProject project, int judgeableDevices,
                                int silentDevices, Duration longestSilence) {
        try {
            AlarmEvent event = new AlarmEvent();
            event.setSource(AlarmEventSource.DEVICE_SILENT);
            event.setSeverity(AlarmSeverity.CRITICAL);
            event.setProject(project);
            event.setTitle(truncate("project-wide device silence: " + project + " ("
                    + silentDevices + "/" + judgeableDevices + " devices over window)"));
            event.setDetail(projectSilenceDetail(project, judgeableDevices, silentDevices, longestSilence));
            String body = "all " + judgeableDevices + " judgeable ACTIVE device(s) in project " + project
                    + " are over their silence windows (longest " + humanize(longestSilence)
                    + ") — platform or gateway-side failure suspected; individual device alarms "
                    + "are suppressed while this holds. @all routing happens in L2.";
            publish(event, KEY_SILENCE_PROJECT + project.name(), body);
        } catch (Exception e) {
            log.warn("[AlarmEvent] project silence event for {} failed: {}", project, summarize(e));
        }
    }

    /**
     * Southbound integration failure alarm (plan Task 11, spec §5.6 event
     * matrix row "南向集成连续失败"): CRITICAL for a device whose
     * consecutive_failures reached the configured threshold, dedup-key
     * {@code integration:dev:<id>}, DB-backed 6 h dedup in the monitor.
     */
    public void onIntegrationFailure(RegisteredDevice device, int failures) {
        try {
            AlarmEvent event = new AlarmEvent();
            event.setSource(AlarmEventSource.INTEGRATION);
            event.setSeverity(AlarmSeverity.CRITICAL);
            event.setDeviceId(device.getId());
            event.setProject(device.getProject());
            event.setTitle(truncate("southbound integration failing: " + device.getDevEui()
                    + " " + failures + " consecutive failure(s)"));
            event.setDetail(integrationDetail(device, failures));
            String body = "device " + device.getDevEui() + " (project " + device.getProject()
                    + ") recorded " + failures + " consecutive southbound integration failure(s) "
                    + "(threshold " + properties.getIntegrationFailureThreshold() + ")";
            publish(event, KEY_INTEGRATION_DEVICE + device.getId(), body);
        } catch (Exception e) {
            log.warn("[AlarmEvent] integration failure event for device {} failed: {}",
                    device.getId(), summarize(e));
        }
    }

    /**
     * Device-silence RESOLVED (plan Task 11, spec §5.6 event matrix row
     * "设备静默恢复"): INFO, dedup-key {@code resolved:dev:<id>}. Only for
     * devices that previously received their OWN DEVICE_SILENT alarm — a
     * device covered solely by a project-level CRITICAL resolves implicitly
     * (the next round where project-wide silence no longer holds simply does
     * not re-raise it; no project-level RESOLVED event is produced —
     * recorded simplification, plan Task 11 ruling).
     */
    public void onDeviceResolved(RegisteredDevice device) {
        try {
            AlarmEvent event = new AlarmEvent();
            event.setSource(AlarmEventSource.DEVICE_SILENT_RESOLVED);
            event.setSeverity(AlarmSeverity.INFO);
            event.setDeviceId(device.getId());
            event.setProject(device.getProject());
            event.setTitle(truncate("device silence resolved: " + device.getDevEui()));
            ObjectNode node = objectMapper.createObjectNode();
            node.put("deviceId", device.getId());
            if (device.getDevEui() != null) {
                node.put("devEui", device.getDevEui());
            }
            if (device.getLastEventAt() != null) {
                node.put("lastEventAt", device.getLastEventAt().toString());
            }
            node.put("resolvedAt", clock.instant().toString());
            event.setDetail(node.toString());
            String body = "device " + device.getDevEui() + " (project " + device.getProject()
                    + ") is reporting again (last uplink " + device.getLastEventAt()
                    + ") — silence alert resolved";
            publish(event, KEY_RESOLVED_DEVICE + device.getId(), body);
        } catch (Exception e) {
            log.warn("[AlarmEvent] device resolved event for device {} failed: {}",
                    device.getId(), summarize(e));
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
            // E: createdAt comes from the injected Clock (single clock baseline,
            // spec §7.3 v3.3) — the entity's @PrePersist Instant.now() is gone.
            event.setCreatedAt(clock.instant());
            event.setStatus(AlarmEventStatus.PENDING);
            AlarmEvent saved = alarmEventRepository.save(event);

            if (!properties.isNotifyEnabled()) {
                // Persist-only transition state (spec §5.6): rows stay PENDING,
                // no aggregation gate (nothing to protect, console sees all).
                log.debug("[AlarmEvent] notify disabled — event {} stays PENDING", saved.getId());
                return;
            }
            // C4: gate + MQ send run on the dedicated bounded pool — the
            // caller (REST request thread / scheduling-1) returns immediately
            // after the durable PENDING persist. The saved entity (detached,
            // single-instance P-3, no concurrent writer) crosses threads.
            submitPublishTask(saved, dedupKey, notifyBody);
        } catch (Exception e) {
            counter("devicehub.alarm.failed").increment();
            log.warn("[AlarmEvent] publish pipeline failed for event {}: {}",
                    event.getTitle(), summarize(e));
        }
    }

    /**
     * C4: the async half of {@link #publish} — reload the persisted row (the
     * caller's entity is a detached snapshot), run the storm gate, send, and
     * land the terminal status. Queue-full (bounded pool saturated) leaves
     * the row PENDING and counts — the retry sweep (C3) picks it up.
     */
    private void submitPublishTask(AlarmEvent saved, String dedupKey, String notifyBody) {
        try {
            alarmPublishExecutor.execute(() -> doPublish(saved, dedupKey, notifyBody));
        } catch (RejectedExecutionException e) {
            counter("devicehub.alarm.failed").increment();
            log.warn("[AlarmEvent] publish queue saturated — event {} stays PENDING for the retry sweep",
                    saved.getId());
        }
    }

    private void doPublish(AlarmEvent saved, String dedupKey, String notifyBody) {
        try {
            if (saved.getStatus() != AlarmEventStatus.PENDING) {
                return; // retried away / suppressed meanwhile
            }
            if (gate(saved, dedupKey) == GateDecision.AGGREGATE) {
                counter("devicehub.alarm.aggregated").increment();
                saved.setStatus(AlarmEventStatus.AGGREGATED);
                alarmEventRepository.save(saved);
                return;
            }
            boolean sent = notifyRequestProducer.publish(toNotifyRequest(saved, dedupKey, notifyBody));
            if (sent) {
                counter("devicehub.alarm.published").increment();
                saved.setStatus(AlarmEventStatus.PUBLISHED);
                alarmEventRepository.save(saved);
            } else {
                // MQ degraded (producer already WARN-logged): row stays PENDING
                // per the v3.2 status semantics; the retry sweep (C3) picks it up.
                counter("devicehub.alarm.failed").increment();
                log.warn("[AlarmEvent] NOTIFY_REQUEST degraded — event {} stays PENDING", saved.getId());
            }
        } catch (Exception e) {
            counter("devicehub.alarm.failed").increment();
            log.warn("[AlarmEvent] async publish failed for event {}: {}", saved.getId(), summarize(e));
        }
    }

    /**
     * MR-4 review C3: MQ-failed rows must not rot as PENDING forever, and a
     * PENDING row must not silence the monitor's dedup window either (only
     * PUBLISHED/AGGREGATED count there). Called once per Reaper round:
     * oldest ≤20 PENDING rows, ≥60 s between attempts per row, and rows
     * older than 1 h that still fail are SUPPRESSED (attempt count recorded
     * in detail JSONB — no new migration).
     */
    public void retryPending() {
        try {
            for (AlarmEvent row : alarmEventRepository.findTop20ByStatusOrderByCreatedAtAsc(
                    AlarmEventStatus.PENDING)) {
                retryOne(row);
            }
        } catch (Exception e) {
            log.warn("[AlarmEvent] retry sweep failed: {}", summarize(e));
        }
    }

    private void retryOne(AlarmEvent row) {
        try {
            Instant created = row.getCreatedAt();
            Instant lastAttempt = lastNotifyAttempt(row);
            Instant now = clock.instant();
            if (lastAttempt != null && lastAttempt.isAfter(now.minusSeconds(60))) {
                return; // per-row retry spacing (C3)
            }
            String dedupKey = deriveKey(row);
            if (created.isBefore(now.minusSeconds(3600))) {
                int attempts = notifyRetryCount(row);
                ObjectNode detail = row.getDetail() == null || row.getDetail().isBlank()
                        ? objectMapper.createObjectNode()
                        : (ObjectNode) objectMapper.readTree(row.getDetail());
                detail.put("notifyRetryCount", attempts);
                detail.put("suppressedAt", now.toString());
                row.setDetail(detail.toString());
                row.setStatus(AlarmEventStatus.SUPPRESSED);
                alarmEventRepository.save(row);
                counter("devicehub.alarm.suppressed").increment();
                log.warn("[AlarmEvent] event {} SUPPRESSED after {} failed attempt(s) (>1h PENDING)",
                        row.getId(), attempts);
                return;
            }
            markAttempt(row, now);
            boolean sent = notifyRequestProducer.publish(toNotifyRequest(row, dedupKey, notifyBodyOf(row)));
            if (sent) {
                counter("devicehub.alarm.published").increment();
                row.setStatus(AlarmEventStatus.PUBLISHED);
                alarmEventRepository.save(row);
            }
            // else: stays PENDING, attempt recorded — the next sweep retries.
        } catch (Exception e) {
            log.warn("[AlarmEvent] retry of event {} failed (row untouched): {}", row.getId(), summarize(e));
        }
    }

    /** C3 gauge: durable PENDING backlog visible on /actuator/prometheus. */
    private void registerPendingGauge() {
        io.micrometer.core.instrument.Gauge.builder("devicehub.alarm.pending",
                () -> alarmEventRepository.countByStatus(AlarmEventStatus.PENDING))
                .description("alarm_events rows in PENDING (MQ-degraded backlog, MR-4 review C3)")
                .register(meterRegistry);
    }

    /** Attempt bookkeeping lives in detail JSONB (no new migration, C3). */
    private void markAttempt(AlarmEvent row, Instant now) {
        try {
            ObjectNode detail = row.getDetail() == null || row.getDetail().isBlank()
                    ? objectMapper.createObjectNode()
                    : (ObjectNode) objectMapper.readTree(row.getDetail());
            detail.put("notifyRetryCount", notifyRetryCount(row) + 1);
            detail.put("lastNotifyAttemptAt", now.toString());
            row.setDetail(detail.toString());
        } catch (Exception e) {
            log.warn("[AlarmEvent] attempt bookkeeping for event {} failed: {}", row.getId(), summarize(e));
        }
    }

    private int notifyRetryCount(AlarmEvent row) {
        try {
            return row.getDetail() == null || row.getDetail().isBlank()
                    ? 0
                    : objectMapper.readTree(row.getDetail()).path("notifyRetryCount").asInt(0);
        } catch (Exception e) {
            return 0;
        }
    }

    private Instant lastNotifyAttempt(AlarmEvent row) {
        try {
            String ts = row.getDetail() == null || row.getDetail().isBlank()
                    ? null
                    : objectMapper.readTree(row.getDetail()).path("lastNotifyAttemptAt").asText(null);
            return ts == null ? null : Instant.parse(ts);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Human body for a retried event: the original notifyBody is not
     * persisted, so the title carries the message (the structured context is
     * in detail).
     */
    private String notifyBodyOf(AlarmEvent row) {
        return row.getTitle();
    }

    /**
     * C3: the dedup-key of a persisted event, reconstructed from
     * source/device/project (the key itself is not persisted). Must stay in
     * sync with the key builders in the {@code onXxx} entry points.
     */
    private String deriveKey(AlarmEvent row) {
        return switch (row.getSource()) {
            case COMMAND_TERMINAL -> "cmd:" + row.getDeviceId();
            case DEVICE_SILENT -> row.getDeviceId() != null
                    ? KEY_SILENCE_DEVICE + row.getDeviceId()
                    : KEY_SILENCE_PROJECT + (row.getProject() != null ? row.getProject().name() : "unknown");
            case DEVICE_SILENT_RESOLVED -> KEY_RESOLVED_DEVICE + row.getDeviceId();
            case INTEGRATION -> KEY_INTEGRATION_DEVICE + row.getDeviceId();
        };
    }

    /** Publish-outcome counter (plan Task 11 metric group ②: 告警发布成败). */
    private Counter counter(String name) {
        return Counter.builder(name)
                .description("Alarm-event pipeline publish outcomes (plan task 11)")
                .register(meterRegistry);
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
                // C2: exclude the current row — it was persisted moments ago
                // and would otherwise inflate the window count by one.
                long dbCount = alarmEventRepository.countBySourceAndDeviceIdAndIdNotAndCreatedAtAfter(
                        saved.getSource(), saved.getDeviceId(), saved.getId(), cutoff);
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
                null, java.util.List.of(),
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

    // ------------------------------------------------- task 11 detail JSON

    /**
     * detail JSONB for DEVICE_SILENT device-level events (plan Task 11 field
     * list: deviceId / devEui / lastEventAt / expectedReportIntervalSeconds /
     * silenceThresholdSeconds / silentForSeconds / overWindowSeconds /
     * occurredAt).
     */
    private String silenceDetail(RegisteredDevice device, Duration silentFor, Duration threshold) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("deviceId", device.getId());
        if (device.getDevEui() != null) {
            node.put("devEui", device.getDevEui());
        }
        if (device.getLastEventAt() != null) {
            node.put("lastEventAt", device.getLastEventAt().toString());
        }
        node.put("expectedReportIntervalSeconds", device.getExpectedReportIntervalSeconds());
        node.put("silenceThresholdSeconds", threshold.getSeconds());
        node.put("silentForSeconds", silentFor.getSeconds());
        node.put("overWindowSeconds", Math.max(0, silentFor.minus(threshold).getSeconds()));
        node.put("occurredAt", clock.instant().toString());
        return node.toString();
    }

    /** detail JSONB for project-wide DEVICE_SILENT events (plan Task 11). */
    private String projectSilenceDetail(DeviceProject project, int judgeableDevices,
                                        int silentDevices, Duration longestSilence) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("project", project.name());
        node.put("judgeableDevices", judgeableDevices);
        node.put("silentDevices", silentDevices);
        node.put("longestSilenceSeconds", longestSilence.getSeconds());
        node.put("observedAt", clock.instant().toString());
        return node.toString();
    }

    /** detail JSONB for INTEGRATION events (plan Task 11). */
    private String integrationDetail(RegisteredDevice device, int failures) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("deviceId", device.getId());
        if (device.getDevEui() != null) {
            node.put("devEui", device.getDevEui());
        }
        node.put("consecutiveFailures", failures);
        node.put("threshold", properties.getIntegrationFailureThreshold());
        node.put("occurredAt", clock.instant().toString());
        return node.toString();
    }

    /** Compact human duration for titles/bodies, e.g. "6h 0m" / "2d 3h". */
    private static String humanize(Duration d) {
        long minutes = d.toMinutes();
        if (minutes < 60) {
            return minutes + "m";
        }
        long hours = minutes / 60;
        if (hours < 48) {
            return hours + "h " + (minutes % 60) + "m";
        }
        return (hours / 24) + "d " + (hours % 24) + "h";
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
                java.util.List.of(),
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

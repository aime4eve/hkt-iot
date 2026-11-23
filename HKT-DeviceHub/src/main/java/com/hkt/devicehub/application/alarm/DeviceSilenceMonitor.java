package com.hkt.devicehub.application.alarm;

import com.hkt.devicehub.domain.alarm.AlarmEvent;
import com.hkt.devicehub.domain.alarm.AlarmEventSource;
import com.hkt.devicehub.domain.alarm.AlarmEventStatus;
import com.hkt.devicehub.domain.model.DeviceProject;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.model.RegistrationStatus;
import com.hkt.devicehub.domain.repository.AlarmEventRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.AlarmProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Device silence and health monitor (plan Task 11, spec §5.6 event-source
 * matrix). Mounted at the END of the CommandReaper scan round (ruling 1:
 * state sync and zombie sweep run first — the rows they just transitioned
 * participate in this judgment with the newest facts; the switch is the
 * Reaper's {@code devicehub.commands.reaper.enabled}). Produces, via
 * {@link AlarmEventPublisher} (persist → NOTIFY_REQUEST → aggregation, all
 * reused):
 *
 * <ol>
 *   <li><b>Single-device silence</b> (WARN): an ACTIVE device whose
 *       {@code last_event_at} is non-null and older than
 *       {@code max(intervalMultiplier × expected_report_interval_seconds,
 *       silenceFloorHours)} — strictly past the window (exactly-at is NOT
 *       silent, same strictly-after reading as the Reaper's UNACKED
 *       judgment). A device with a NULL {@code last_event_at} has never
 *       produced an uplink here, so silence cannot be judged — it is
 *       deliberately EXCLUDED from the silence set AND from a project's
 *       judgeable denominator (ruling 2). The DB-backed dedup (ruling 3):
 *       when a DEVICE_SILENT row for the same device exists inside the dedup
 *       window (= {@code silenceFloorHours}, ruling fixes it at the floor's
 *       default 6 h), the alarm is skipped — restart-safe ("重启不重发"),
 *       no in-memory state.</li>
 *   <li><b>Project-wide silence</b> (CRITICAL, one per project, device_id
 *       NULL, dedup-key {@code silence:proj:<project>}): when ALL judgeable
 *       devices of a project are over their windows and there are ≥ 2 of
 *       them — the platform/gateway-side failure signature. While this
 *       condition holds, the project's individual WARNs are ALL suppressed
 *       (ruling 4: "个体语义已被 project 级覆盖" — 50 individual + 1 CRITICAL
 *       would spam; the suppression is keyed on the CONDITION, not on whether
 *       the CRITICAL itself passed its own dedup, so a sustained outage stays
 *       quiet on both channels between re-alerts). Project-level recovery is
 *       implicit: the next round where the condition no longer holds simply
 *       does not re-raise it — no project RESOLVED event (recorded
 *       simplification, ruling 6).</li>
 *   <li><b>Southbound integration failure</b> (CRITICAL): ACTIVE device with
 *       {@code consecutive_failures ≥ integrationFailureThreshold}
 *       (default 10), dedup-key {@code integration:dev:<id>}, same DB dedup
 *       window (ruling 5).</li>
 *   <li><b>RESOLVED</b> (INFO): a device that received its OWN DEVICE_SILENT
 *       alarm and is inside its window again gets one
 *       DEVICE_SILENT_RESOLVED (dedup-key {@code resolved:dev:<id>}) —
 *       decided per ruling 6 as "the last SILENT row outranks the last
 *       RESOLVED row" (createdAt, id tiebreaker), so exactly one RESOLVED
 *       per silence episode. Devices covered only by a project-level CRITICAL
 *       never resolve individually (they were never individually alerted) —
 *       their recovery surfaces as the project silence condition dissolving.</li>
 * </ol>
 *
 * <p><b>Gauge</b> (ruling 7): {@code devicehub.silence.current} holds the
 * number of judgeable ACTIVE devices currently over their windows from the
 * LAST completed scan (dedup suppression does not hide them — the gauge is a
 * current-state reading, not a notification count). A scan that aborts
 * before any judgment resets it to 0 (no evidence of silence — Alertmanager
 * {@code up} covers the scrape gap).</p>
 *
 * <p><b>Failure isolation</b> (Task 10 red line, acceptance §9.11 spirit):
 * every section, project and device is processed in its own try/catch — a
 * DB hiccup on one device never aborts the sweep, and nothing here ever
 * throws into the Reaper round. No {@code @Transactional}: reads are single
 * queries, writes go through the publisher's own save transactions.</p>
 */
@Component
@Slf4j
public class DeviceSilenceMonitor {

    private final RegisteredDeviceRepository deviceRepository;
    private final AlarmEventRepository alarmEventRepository;
    private final AlarmEventPublisher publisher;
    private final AlarmProperties properties;
    private final Clock clock;

    /** Backing holder of the devicehub.silence.current gauge. */
    private final AtomicLong currentlySilent = new AtomicLong();

    public DeviceSilenceMonitor(RegisteredDeviceRepository deviceRepository,
                                AlarmEventRepository alarmEventRepository,
                                AlarmEventPublisher publisher,
                                AlarmProperties properties,
                                Clock clock,
                                MeterRegistry meterRegistry) {
        this.deviceRepository = deviceRepository;
        this.alarmEventRepository = alarmEventRepository;
        this.publisher = publisher;
        this.properties = properties;
        this.clock = clock;
        // Registered exactly once — the monitor is a singleton and this is
        // the only gauge site (ruling 7 metric group ④).
        Gauge.builder("devicehub.silence.current", currentlySilent, AtomicLong::doubleValue)
                .description("ACTIVE devices with a last_event_at currently over their silence "
                        + "window, from the last completed monitor scan (plan task 11)")
                .register(meterRegistry);
    }

    /** Per-round outcome counters for the observation log line. */
    static final class Round {
        int judgeable;
        int silent;
        int projectSilenced;
        int individualAlerted;
        int deduped;
        int resolved;
        int integrationAlerted;
    }

    /**
     * One silence/integration sweep. Called at the end of a Reaper round
     * (reaper.enabled already gated upstream). Never throws.
     */
    public void scan() {
        Round round = new Round();
        try {
            List<RegisteredDevice> active = deviceRepository.findByStatus(RegistrationStatus.ACTIVE);
            Instant now = clock.instant();
            currentlySilent.set(0);
            sweepByProject(active, now, round);
            sweepIntegrationFailures(active, now, round);
        } catch (Exception e) {
            // Abort before any judgment: reset the gauge, keep the Reaper round alive.
            currentlySilent.set(0);
            log.warn("[DeviceSilenceMonitor] scan aborted (no judgment): {}", summarize(e));
            return;
        }
        log.info("[DeviceSilenceMonitor] scan done: judgeable={} silent={} projectSilenced={} "
                        + "individualAlerted={} deduped={} resolved={} integrationAlerted={}",
                round.judgeable, round.silent, round.projectSilenced, round.individualAlerted,
                round.deduped, round.resolved, round.integrationAlerted);
    }

    // ------------------------------------------------------ project sweep

    private void sweepByProject(List<RegisteredDevice> active, Instant now, Round round) {
        Instant dedupCutoff = now.minus(Duration.ofHours(properties.getSilenceFloorHours()));
        Map<DeviceProject, List<RegisteredDevice>> byProject = new EnumMap<>(DeviceProject.class);
        for (RegisteredDevice device : active) {
            if (device.getStatus() != RegistrationStatus.ACTIVE) {
                continue; // defensive; the finder already filtered
            }
            byProject.computeIfAbsent(device.getProject(), p -> new ArrayList<>()).add(device);
        }
        byProject.forEach((project, devices) -> {
            try {
                sweepOneProject(project, devices, now, dedupCutoff, round);
            } catch (Exception e) {
                // Per-project isolation: one broken project never hides the others.
                log.warn("[DeviceSilenceMonitor] project {} sweep failed: {}", project, summarize(e));
            }
        });
    }

    private void sweepOneProject(DeviceProject project, List<RegisteredDevice> devices,
                                 Instant now, Instant dedupCutoff, Round round) {
        // Judgeable = ACTIVE with a known last uplink (ruling 2: NULL
        // last_event_at is unjudgeable — excluded from silence AND denominator).
        List<RegisteredDevice> judgeable = devices.stream()
                .filter(d -> d.getLastEventAt() != null)
                .toList();
        round.judgeable += judgeable.size();

        List<RegisteredDevice> silent = new ArrayList<>();
        List<RegisteredDevice> fresh = new ArrayList<>();
        for (RegisteredDevice device : judgeable) {
            if (isOverWindow(device, now)) {
                silent.add(device);
            } else {
                fresh.add(device);
            }
        }
        round.silent += silent.size();
        currentlySilent.addAndGet(silent.size());

        boolean projectWide = judgeable.size() >= 2 && silent.size() == judgeable.size();
        if (projectWide) {
            // Ruling 4: while the condition holds, individual WARNs for this
            // project are suppressed — independent of the CRITICAL's own dedup.
            if (!alarmEventRepository.existsBySourceAndProjectAndDeviceIdIsNullAndStatusInAndCreatedAtAfter(
                    AlarmEventSource.DEVICE_SILENT, project,
                    List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED), dedupCutoff)) {
                publisher.onProjectSilent(project, judgeable.size(), silent.size(),
                        longestSilence(silent, now));
            } else {
                round.deduped++;
            }
            round.projectSilenced += silent.size();
        } else {
            for (RegisteredDevice device : silent) {
                try {
                    alertDeviceSilent(device, now, dedupCutoff, round);
                } catch (Exception e) {
                    // Per-device isolation: one broken dedup query never hides
                    // the other devices of the project.
                    log.warn("[DeviceSilenceMonitor] silence alert for device {} failed: {}",
                            device.getId(), summarize(e));
                }
            }
        }
        // Resolution sweep (ruling 6): fresh judgeable devices only — a device
        // still over its window cannot also be "recovered" this round.
        for (RegisteredDevice device : fresh) {
            try {
                resolveIfOwed(device, round);
            } catch (Exception e) {
                log.warn("[DeviceSilenceMonitor] resolution check for device {} failed: {}",
                        device.getId(), summarize(e));
            }
        }
    }

    /** DB-backed per-device silence dedup, then the publisher entry point. */
    private void alertDeviceSilent(RegisteredDevice device, Instant now,
                                   Instant dedupCutoff, Round round) {
        // C3: only delivered (PUBLISHED) or folded (AGGREGATED) rows count —
        // a PENDING row means the MQ send failed, not "already alerted".
        if (alarmEventRepository.existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                AlarmEventSource.DEVICE_SILENT, device.getId(),
                List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED), dedupCutoff)) {
            round.deduped++;
            return; // ruling 3: DB-backed dedup — restart does not re-raise
        }
        publisher.onDeviceSilent(device, Duration.between(device.getLastEventAt(), now),
                thresholdOf(device));
        round.individualAlerted++;
    }

    /** One RESOLVED per silence episode: last SILENT must outrank last RESOLVED. */
    private void resolveIfOwed(RegisteredDevice device, Round round) {
        AlarmEvent lastSilent = alarmEventRepository
                .findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                        AlarmEventSource.DEVICE_SILENT, device.getId())
                .orElse(null);
        if (lastSilent == null) {
            return; // never individually alerted — nothing to resolve, no spam
        }
        AlarmEvent lastResolved = alarmEventRepository
                .findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                        AlarmEventSource.DEVICE_SILENT_RESOLVED, device.getId())
                .orElse(null);
        if (lastResolved != null && !outranks(lastSilent, lastResolved)) {
            return; // RESOLVED already covers the latest silence episode
        }
        publisher.onDeviceResolved(device);
        round.resolved++;
    }

    /** Ruling 6 verdict: the silent row is newer than the resolved row (id tiebreaker). */
    private static boolean outranks(AlarmEvent silent, AlarmEvent resolved) {
        int byTime = silent.getCreatedAt().compareTo(resolved.getCreatedAt());
        if (byTime != 0) {
            return byTime > 0;
        }
        // Same instant (fixed test clocks / sub-second saves): the higher id
        // was written later — the IDENTITY generator is monotonic per table.
        return resolved.getId() == null || silent.getId().compareTo(resolved.getId()) > 0;
    }

    // -------------------------------------------------- integration sweep

    private void sweepIntegrationFailures(List<RegisteredDevice> active, Instant now, Round round) {
        Instant dedupCutoff = now.minus(Duration.ofHours(properties.getSilenceFloorHours()));
        int threshold = properties.getIntegrationFailureThreshold();
        for (RegisteredDevice device : active) {
            try {
                if (device.getConsecutiveFailures() < threshold) {
                    continue; // boundary: below threshold stays quiet
                }
                if (alarmEventRepository.existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                        AlarmEventSource.INTEGRATION, device.getId(),
                        List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED), dedupCutoff)) {
                    round.deduped++;
                    continue;
                }
                publisher.onIntegrationFailure(device, device.getConsecutiveFailures());
                round.integrationAlerted++;
            } catch (Exception e) {
                // Per-device isolation (acceptance §9.11 spirit).
                log.warn("[DeviceSilenceMonitor] integration check for device {} failed: {}",
                        device.getId(), summarize(e));
            }
        }
    }

    // ------------------------------------------------------------ helpers

    /**
     * Silence window of one device (ruling 2):
     * {@code max(intervalMultiplier × expected_report_interval_seconds, silenceFloorHours)}.
     */
    private Duration thresholdOf(RegisteredDevice device) {
        long floorSeconds = Duration.ofHours(properties.getSilenceFloorHours()).getSeconds();
        long multiplied = properties.getIntervalMultiplier() * device.getExpectedReportIntervalSeconds();
        return Duration.ofSeconds(Math.max(multiplied, floorSeconds));
    }

    /**
     * Strictly past the window: exactly-at is NOT silent (ruling: "恰 6h
     * 不算/超 1s 算"), same strictly-after reading as the Reaper UNACKED
     * judgment.
     */
    private boolean isOverWindow(RegisteredDevice device, Instant now) {
        return Duration.between(device.getLastEventAt(), now).compareTo(thresholdOf(device)) > 0;
    }

    private static Duration longestSilence(List<RegisteredDevice> silent, Instant now) {
        Duration longest = Duration.ZERO;
        for (RegisteredDevice device : silent) {
            Duration d = Duration.between(device.getLastEventAt(), now);
            if (d.compareTo(longest) > 0) {
                longest = d;
            }
        }
        return longest;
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
}

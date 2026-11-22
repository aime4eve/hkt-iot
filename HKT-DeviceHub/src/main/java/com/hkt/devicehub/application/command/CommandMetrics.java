package com.hkt.devicehub.application.command;

import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Micrometer metrics for the downlink command module (plan Task 11, spec
 * §5.6 metrics exposure: "命令按状态计数/告警发布成败/Reaper 轮次时延/设备静默
 * 当前计数"). One component so every transition site shares the exact meter
 * names — the Prometheus scrape of {@code /actuator/prometheus} is the
 * consumer (sp-monitoring Alertmanager bridge, plan Task 11 v3.2 note).
 *
 * <p>Meter naming: micrometer dot notation maps to Prometheus
 * {@code devicehub_commands_transition_total{status="…"}} — the status is a
 * TAG, not a name suffix, per the micrometer convention (a suffix per state
 * would explode meter names and break aggregations). The Reaper scan timer
 * maps to {@code devicehub_reaper_scan_seconds} (count/sum/max series).</p>
 *
 * <p>Counter placement is the transition sites themselves (CommandService
 * create/cancel/supersede/enqueue-failure, CommandReaper sync/UNACKED/zombie
 * verdicts, AckMatcher CAS win), so the count reflects what actually got
 * persisted — a save failure never inflates a transition counter.</p>
 */
@Component
@RequiredArgsConstructor
public class CommandMetrics {

    /** Status dimension of the transition counter (one series per state). */
    static final String TRANSITION_METER = "devicehub.commands.transition";
    static final String REAPER_SCAN_METER = "devicehub.reaper.scan";
    static final String TAG_STATUS = "status";

    private final MeterRegistry registry;

    /**
     * One persisted command status transition. Call AFTER the repository save
     * succeeded, at the transition site — never speculatively.
     */
    public void transition(DeviceCommandStatus status) {
        Counter.builder(TRANSITION_METER)
                .tag(TAG_STATUS, status.name())
                .description("Downlink command state transitions by target status (plan task 11)")
                .register(registry)
                .increment();
    }

    /**
     * The Reaper scan-round timer ({@code devicehub.reaper.scan}); the reap()
     * body records each enabled round's wall time, silence scan included.
     */
    public Timer reaperScanTimer() {
        return Timer.builder(REAPER_SCAN_METER)
                .description("CommandReaper scan-round wall time incl. the silence scan (plan task 11)")
                .register(registry);
    }
}

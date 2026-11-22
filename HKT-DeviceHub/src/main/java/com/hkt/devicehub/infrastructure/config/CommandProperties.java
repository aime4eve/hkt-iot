package com.hkt.devicehub.infrastructure.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Downlink command module settings ({@code devicehub.commands.*}, plan Task
 * 6/7). Defaults live here and in application.yml — nothing requires Nacos;
 * env overrides follow the compose whitelist like every other group. Task 7
 * (AckMatcher) extends this group with its ack-matching flags; one properties
 * class per config group, following the {@link QualityProperties} precedent.
 */
@Component
@ConfigurationProperties(prefix = "devicehub.commands")
@Getter
@Setter
public class CommandProperties {

    /**
     * ACK-window floor in seconds — the third term of the window formula
     * {@code 2×max(expected_interval_at_creation, configured interval, floor)}
     * (spec §5.1 v2.1/v3.2, plan §2b P1 ruling; plan Task 6 config key
     * {@code devicehub.commands.ack-window-floor-seconds}). Default 1800:
     * with the ×2 factor this is the 60-min effective floor of spec §5.1.
     */
    private long ackWindowFloorSeconds = 1_800;

    private Reaper reaper = new Reaper();

    private AckMatching ackMatching = new AckMatching();

    /**
     * Reaper scheduler settings ({@code devicehub.commands.reaper.*}). The
     * @Scheduled annotation reads the same keys from the Environment — the
     * duplicated defaults here and in application.yml follow the
     * {@code devicehub.quality.ns-poll-*} precedent.
     */
    @Getter
    @Setter
    public static class Reaper {

        /** Master switch (plan P-3): off = zero scanning, zero TB traffic. */
        private boolean enabled = true;

        /** Scan cadence (fixedDelay ms); spec §7.3 default 30 s. */
        private long intervalMs = 30_000;

        /** First-scan delay after startup, lets the TB client settle. */
        private long initialDelayMs = 30_000;
    }

    /**
     * ACK matching settings ({@code devicehub.commands.ack-matching.*}).
     */
    @Getter
    @Setter
    public static class AckMatching {

        /**
         * Task 7 master switch (plan Task 7): default false — whether the
         * firmware ACK frame reaches the telemetry channel as dataHex is M0
         * evidence point c, still pending. Off = the AckMatcher never runs
         * (the dispatcher early-exits on a single boolean read: no parse, no
         * DB) and window expiry drives SENT rows to UNACKED as before.
         * Turning it on later is configuration only, no code change.
         */
        private boolean enabled = false;
    }
}

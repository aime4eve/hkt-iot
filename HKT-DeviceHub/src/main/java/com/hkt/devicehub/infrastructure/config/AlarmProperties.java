package com.hkt.devicehub.infrastructure.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Alarm-event module settings ({@code devicehub.alarm.*}, plan Task 10).
 * Defaults live here and in application.yml — nothing requires Nacos; env
 * overrides follow the compose whitelist like every other group. One
 * properties class per config group, following the {@link CommandProperties}
 * precedent.
 */
@Component
@ConfigurationProperties(prefix = "devicehub.alarm")
@Getter
@Setter
public class AlarmProperties {

    /**
     * Master switch for NOTIFY_REQUEST publishing (plan Task 10: default
     * true). false = persist-only transition state: every row stays PENDING,
     * no MQ traffic, no aggregation gate (aggregation exists to protect the
     * topic — with publishing off there is nothing to protect and the console
     * must see every row).
     */
    private boolean notifyEnabled = true;

    /**
     * Storm-aggregation sliding window in seconds (plan Task 10: "same
     * dedup-key 60s window"); applies per dedup-key, in-process (P-3
     * single-instance assumption — HA would need a shared window, recorded in
     * the Task 10 report).
     */
    private long aggregateWindowSeconds = 60;

    /**
     * Max normally-published notifications per dedup-key within the sliding
     * window; entry {@code threshold + 1} and beyond are persisted as
     * AGGREGATED and one summary notification is sent when the threshold is
     * first exceeded (plan Task 10: "10 published + 1 summary").
     */
    private int aggregateThreshold = 10;

    /**
     * Device-silence window floor in hours (plan Task 11, spec §5.6 event
     * matrix): a device is silent once
     * {@code now - last_event_at > max(intervalMultiplier × expected_report_interval_seconds,
     * silenceFloorHours)}. Default 6 h. This knob ALSO sizes the semantic
     * dedup window of the silence/integration alarms (same value re-read for
     * the "recently alerted?" repository check) — the ruling fixes the dedup
     * window at the floor, so raising the floor delays re-alerting in step
     * and only these three silence keys exist (no fourth knob).
     */
    private long silenceFloorHours = 6;

    /**
     * Device-silence multiplier on the expected report interval (plan Task
     * 11): the per-device window is
     * {@code max(intervalMultiplier × expected_report_interval_seconds, silenceFloorHours)}.
     * Default 3 (three missed expected uplinks).
     */
    private long intervalMultiplier = 3;

    /**
     * Southbound integration failure threshold (plan Task 11, spec §5.6
     * event matrix): an ACTIVE device with
     * {@code consecutive_failures >= integrationFailureThreshold} fires one
     * CRITICAL INTEGRATION alarm per dedup window. Default 10.
     */
    private int integrationFailureThreshold = 10;
}

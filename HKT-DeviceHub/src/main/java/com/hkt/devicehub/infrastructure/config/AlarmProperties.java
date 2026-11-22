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
}

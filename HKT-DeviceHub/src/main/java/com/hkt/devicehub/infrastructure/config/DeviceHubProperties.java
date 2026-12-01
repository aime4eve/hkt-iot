package com.hkt.devicehub.infrastructure.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Map;

/**
 * Console-facing DeviceHub settings (devicehub.*): deviceType → TB profile
 * mapping (R-02/R-11), deviceType → default report interval (R-06), and
 * topology probe targets.
 */
@Component
@ConfigurationProperties(prefix = "devicehub")
@Getter
@Setter
public class DeviceHubProperties {

    /** deviceType (CAPSULE/TRACKER/GEOMAGNETIC) → TB profile reference. */
    private Map<String, ProfileRef> profiles = new LinkedHashMap<>();

    /** deviceType → expected report interval seconds (initial defaults, R-06). */
    private Map<String, Integer> reportIntervals = new LinkedHashMap<>(Map.of(
            "CAPSULE", 14400,
            // MR-4 review E: M0 real-device evidence — the tracker fleet's
            // actual cadence is 1800 s (30 min); 60 was the V3-era placeholder
            // masked by the 6 h silence floor.
            "TRACKER", 1800,
            "GEOMAGNETIC", 3600));

    private Topology topology = new Topology();

    public int defaultIntervalSeconds(String deviceType) {
        if (deviceType != null) {
            Integer interval = reportIntervals.get(deviceType.toUpperCase(java.util.Locale.ROOT));
            if (interval != null) return interval;
        }
        return 3600;
    }

    /**
     * Default capabilities JSON per deviceType, applied by provisioning when
     * the register request carries none (2026-12-01 ruling: every device is
     * downlink-capable by default; Nacos-managed, override per type).
     * TRACKER ships the full downlink segment incl. the phase-1 commands;
     * other types get the downlink segment without a commands whitelist
     * (the console still gates per available command types).
     */
    private Map<String, String> defaultCapabilities = new LinkedHashMap<>(Map.of(
            "TRACKER", "{\"downlink\":true,\"deviceClass\":\"A\",\"fPort\":10,"
                    + "\"commands\":[\"setTimeSync\",\"setReportConfig\"]}"));

    private static final String DEFAULT_CAPABILITIES_FALLBACK =
            "{\"downlink\":true,\"deviceClass\":\"A\"}";

    public String defaultCapabilities(String deviceType) {
        if (deviceType != null) {
            String caps = defaultCapabilities.get(deviceType.toUpperCase(java.util.Locale.ROOT));
            if (caps != null && !caps.isBlank()) return caps;
        }
        return DEFAULT_CAPABILITIES_FALLBACK;
    }

    @Getter
    @Setter
    public static class ProfileRef {
        private String name;
        /** Legacy/tenant-specific profile names accepted for this device type. */
        private java.util.List<String> aliases = new ArrayList<>();
        private String id;
    }

    @Getter
    @Setter
    public static class Topology {
        /** NS TCP probe target (LoRaWAN MQTT port of the NS host). */
        private String nsHost = "172.17.201.15";
        private int nsPort = 1883;
        /** Probe result cache TTL to avoid hammering TB/NS on every refresh. */
        private long probeCacheMs = 30_000;
        /** Mapping-gap report TTL: the scan pages the whole NS inventory, so it
         * is served stale-while-revalidate and recomputed at most this often. */
        private long gapCacheMs = 120_000;
        /** A mapping gap counts as active (alert-worthy) when some device of the
         * project was heard by NS within this window; older/never-heard projects
         * are dormant inventory, not live frame loss. */
        private long gapActiveWindowMs = 7 * 24 * 3600 * 1000L;
    }
}

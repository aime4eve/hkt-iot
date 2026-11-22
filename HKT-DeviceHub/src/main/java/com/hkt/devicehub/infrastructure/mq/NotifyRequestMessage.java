package com.hkt.devicehub.infrastructure.mq;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;

/**
 * NOTIFY_REQUEST topic payload (spec §5.6 contract, 2026-11-22 user approval;
 * plan Task 10). Business fields: source / severity / recipient /
 * channel-hints / title / body / dedup-key. Envelope fields align with the L2
 * generic-kernel standard event envelope (DES-GRP-004 M1/M6:
 * eventId / occurredAt / tenantId / serviceKey, ADR-001 idempotency on a
 * unique eventId):
 * <ul>
 *   <li>{@code eventId} — UUID string, also set as the RocketMQ message KEY
 *       (M6 ruling: "幂等键约定（eventId 唯一）").</li>
 *   <li>{@code occurredAt} — event time, ISO-8601 via the Boot ObjectMapper.</li>
 *   <li>{@code tenantId} — null here: DeviceHub (L1) has no tenant concept
 *       yet; the field is carried so consumers can read a stable envelope
 *       shape (kernel assumption A1: tenantId is an opaque String when it
 *       exists).</li>
 *   <li>{@code serviceKey} — "devicehub" (kernel §3.1: the publishing
 *       service's identity).</li>
 * </ul>
 *
 * <p>Hyphenated field names ({@code channel-hints}, {@code dedup-key}) are
 * the user-approved wire contract — renamed via {@link JsonProperty}, the
 * Java identifiers stay camelCase.</p>
 */
public record NotifyRequestMessage(
        String eventId,
        Instant occurredAt,
        String serviceKey,
        String tenantId,
        String source,
        String severity,
        String recipient,
        @JsonProperty("channel-hints") List<String> channelHints,
        String title,
        String body,
        @JsonProperty("dedup-key") String dedupKey) {

    /** Kernel §3.1 service identity of this publishing service (M6 envelope). */
    public static final String SERVICE_KEY = "devicehub";
}

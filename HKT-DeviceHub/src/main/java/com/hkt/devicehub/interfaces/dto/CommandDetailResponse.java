package com.hkt.devicehub.interfaces.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * 200 body of GET /api/v1/commands/{commandId} (contract §8): the full
 * detail projection — the list scalar fields plus the {@code payload} echo.
 *
 * <p>{@code payload} is the canonicalized, validated JSON (unknown fields
 * stripped, fixed field names per contract §4.1), echoed as a JSON object —
 * never the raw input and never a hex frame.</p>
 *
 * <p>{@code operator} is the V10 issuer trace: the sanitized
 * {@code X-Operator} header captured at creation, {@code null} when the
 * caller sent none (contract §1.1).</p>
 */
public record CommandDetailResponse(
        long commandId,
        long deviceId,
        String command,
        String status,
        JsonNode payload,
        String tbRpcId,
        String correlationId,
        String operator,
        String failureReason,
        Long supersededBy,
        long expectedIntervalAtCreation,
        Instant createdAt,
        Instant updatedAt,
        Instant sentAt,
        Instant ackedAt) {
}

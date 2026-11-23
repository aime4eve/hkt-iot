package com.hkt.devicehub.interfaces.dto;

import java.time.Instant;

/**
 * One row of GET /api/v1/devices/{deviceId}/commands (contract §8): the
 * scalar projection of a device command, newest first. Every field is the
 * camelCase mapping of the {@code device_commands} columns (contract §8
 * "实体字段驼峰映射"); the payload echo lives on the detail projection only
 * ({@link CommandDetailResponse}).
 *
 * <p>{@code operator} is the V10 issuer trace: the sanitized
 * {@code X-Operator} header captured at creation, {@code null} when the
 * caller sent none.</p>
 */
public record CommandListItemResponse(
        long commandId,
        long deviceId,
        String command,
        String status,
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

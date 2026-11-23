package com.hkt.devicehub.interfaces.dto;

/**
 * 200 body of POST /api/v1/commands/{commandId}/cancel (contract §1/§6):
 * the command id and its post-cancel status ({@code CANCELLED}).
 */
public record CancelResponse(
        long commandId,
        String status) {
}

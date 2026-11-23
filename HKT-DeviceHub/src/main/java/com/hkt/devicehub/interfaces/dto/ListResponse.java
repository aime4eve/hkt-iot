package com.hkt.devicehub.interfaces.dto;

import java.util.List;

/**
 * 200 body of GET /api/v1/devices/{deviceId}/commands (contract §1):
 * {@code {"items":[…],"total":n}}. {@code total} is the count AFTER the
 * status filter; pagination walks with {@code offset += limit}.
 */
public record ListResponse<T>(
        List<T> items,
        long total) {
}

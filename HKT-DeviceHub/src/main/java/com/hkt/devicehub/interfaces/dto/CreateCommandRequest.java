package com.hkt.devicehub.interfaces.dto;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Create-command request body (contract §1):
 * {@code {"command":"setReportConfig","payload":{…},"supersede":true,"ttlSeconds":86400}}.
 *
 * <p>{@code payload} stays an untyped tree — its schema is command-specific
 * and validated by {@code CommandService} (contract §4), not by the binding
 * layer. {@code supersede} / {@code ttlSeconds} default per contract §1/§5.3
 * (true / 86400) when absent, hence the boxed types.</p>
 */
public record CreateCommandRequest(
        String command,
        JsonNode payload,
        Boolean supersede,
        Integer ttlSeconds) {
}

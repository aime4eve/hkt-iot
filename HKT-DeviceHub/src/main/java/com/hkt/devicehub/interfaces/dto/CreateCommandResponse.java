package com.hkt.devicehub.interfaces.dto;

/**
 * 202 body of POST /api/v1/devices/{deviceId}/commands (contract §1):
 * {@code {"commandId":123,"status":"PENDING","tbRpcId":"uuid"}}.
 *
 * <p>{@code tbRpcId} is the ThingsBoard persistent RPC id — present on
 * success (the row is enqueued before the 202 is answered); a null here
 * would mean the zombie-crash window, which the Reaper reconciles.</p>
 */
public record CreateCommandResponse(
        long commandId,
        String status,
        String tbRpcId) {
}

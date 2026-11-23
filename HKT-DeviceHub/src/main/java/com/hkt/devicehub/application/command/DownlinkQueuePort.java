package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.UUID;

/**
 * Queue-side contract for downlink device commands (spec §7, D4=A). The
 * primary implementation is the ThingsBoard persistent RPC adapter
 * ({@code TbDownlinkQueueAdapter}); the NS direct-enqueue fallback
 * (spec §7.4) would slot in behind the same interface if the TB path fails
 * M0 — REST contracts and the device_commands state machine stay unchanged.
 *
 * <p>Failure contract (plan §2b, Task 4): transport/5xx failures surface as
 * unchecked exceptions (the caller marks the row FAILED and answers 503
 * COMMAND_QUEUE_UNAVAILABLE); authoritative 404s are mapped to NOT_FOUND
 * instead of thrown, so cancel can implement the idempotent-cancel ruling
 * (TB 404 → {@link CancelResult#NOT_FOUND} → service turns it into
 * CANCELLED).</p>
 */
public interface DownlinkQueuePort {

    /**
     * Submit one persistent one-way downlink and return the queue-side handle
     * (TB rpcId) to be stored in {@code device_commands.tb_rpc_id}.
     *
     * <p>Throws on failure: HTTP errors carry their status in
     * {@code TbHttpException} (404 = TB device gone), transport failures are
     * wrapped {@link IllegalStateException}. The TTL is passed as an absolute
     * epoch-ms {@code expirationTime} — the TB 3.8.0 request body has no
     * {@code ttlMs} field (runbook-device-commands.md §3).</p>
     */
    UUID submit(Submission submission);

    /**
     * Queue-side status of a submitted command. {@link QueueStatus#NOT_FOUND}
     * is returned only when the queue authoritatively no longer knows the id
     * (TB 404, e.g. the RPC expired and was purged); transport failures throw.
     */
    QueueStatus getStatus(UUID rpcId);

    /**
     * Cancel (delete) a queued command. Per plan Task 4: 404 →
     * {@link CancelResult#NOT_FOUND} (service turns it into an idempotent
     * CANCELLED — the target is no longer in the queue, which is exactly the
     * cancel semantics); delivered/irreversible → ALREADY_DELIVERED; anything
     * else → FAILED (the command stays PENDING for the Reaper to reconcile).
     */
    CancelResult cancel(UUID rpcId);

    /**
     * Queue-neutral submission record. {@code params} carries the OC connector
     * payload verbatim ({"fPort","dataHex","confirmed"} per spec §7.2); the
     * port does not interpret it.
     */
    record Submission(String tbDeviceId,
                      String method,
                      JsonNode params,
                      long expirationTimeMs,
                      Integer retries,
                      JsonNode additionalInfo) {
    }

    /**
     * ThingsBoard RpcStatus values verbatim (probe 2026-11-22, TB 3.8.0
     * swagger Rpc schema — eight states, runbook-device-commands.md §4) plus
     * NOT_FOUND for a 404 on get. Reaper (Task 6) maps these onto
     * {@link com.hkt.devicehub.domain.model.DeviceCommandStatus} per spec §5.1.
     */
    enum QueueStatus {
        QUEUED,
        SENT,
        DELIVERED,
        SUCCESSFUL,
        TIMEOUT,
        EXPIRED,
        FAILED,
        DELETED,
        NOT_FOUND
    }

    /** Result of a cancel attempt (plan Task 4 cancel ruling). */
    enum CancelResult {
        DELETED,
        ALREADY_DELIVERED,
        NOT_FOUND,
        FAILED
    }
}

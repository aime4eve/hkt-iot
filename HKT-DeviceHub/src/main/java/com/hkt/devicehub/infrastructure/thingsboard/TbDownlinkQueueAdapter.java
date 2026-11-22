package com.hkt.devicehub.infrastructure.thingsboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hkt.devicehub.application.command.DownlinkQueuePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * ThingsBoard persistent RPC queue adapter ({@link DownlinkQueuePort}, plan
 * Task 3). Route and field names are the live probe of 2026-11-22 on the
 * 172.22.3.105 TB 3.8.0 instance (runbook-device-commands.md): the "v2" RPC
 * controller serves the bare {@code /api/rpc} prefix (spec §7.2's
 * {@code /api/v2/rpc} paths do not exist there — 404 No static resource),
 * persistence is the body flag {@code persistent:true} on the oneway route,
 * and TTL is {@code expirationTime} (epoch ms) — the request body has no
 * {@code ttlMs} field.
 *
 * <p>Auth, token caching and the 401 re-login-once-and-replay are reused from
 * {@link TbClient#exchangeRaw} (which shares this channel's RestTemplate,
 * connect 3s / read 10s bounded).</p>
 */
@Component
@Slf4j
public class TbDownlinkQueueAdapter implements DownlinkQueuePort {

    static final String SUBMIT_PATH = "/api/rpc/oneway/";
    static final String STATUS_PATH = "/api/rpc/persistent/";

    private final TbClient tbClient;
    private final ObjectMapper objectMapper;

    public TbDownlinkQueueAdapter(TbClient tbClient, ObjectMapper objectMapper) {
        this.tbClient = tbClient;
        this.objectMapper = objectMapper;
    }

    @Override
    public UUID submit(Submission submission) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("method", submission.method());
        body.set("params", submission.params());
        body.put("persistent", true);
        body.put("expirationTime", submission.expirationTimeMs());
        if (submission.retries() != null) {
            body.put("retries", submission.retries());
        }
        if (submission.additionalInfo() != null && !submission.additionalInfo().isNull()) {
            body.set("additionalInfo", submission.additionalInfo());
        }
        ResponseEntity<String> resp = tbClient.exchangeRaw(
                SUBMIT_PATH + submission.tbDeviceId(), HttpMethod.POST, body);
        UUID rpcId = parseRpcId(resp.getBody());
        log.info("[TB] persistent rpc {} submitted to device {}", rpcId, submission.tbDeviceId());
        return rpcId;
    }

    @Override
    public QueueStatus getStatus(UUID rpcId) {
        ResponseEntity<String> resp;
        try {
            resp = tbClient.exchangeRaw(STATUS_PATH + rpcId, HttpMethod.GET, null);
        } catch (TbHttpException e) {
            if (e.getStatusCode() == 404) {
                return QueueStatus.NOT_FOUND;
            }
            throw e;
        }
        JsonNode status = readBody(resp.getBody()).path("status");
        String raw = status.asText("");
        try {
            return QueueStatus.valueOf(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("TB returned unknown rpc status '" + raw + "' for " + rpcId, e);
        }
    }

    @Override
    public CancelResult cancel(UUID rpcId) {
        try {
            tbClient.exchangeRaw(STATUS_PATH + rpcId, HttpMethod.DELETE, null);
            return CancelResult.DELETED;
        } catch (TbHttpException e) {
            if (e.getStatusCode() == 404) {
                // Plan Task 4: TB 404 → NOT_FOUND, service turns it into an
                // idempotent CANCELLED (nothing left in the queue to cancel).
                return CancelResult.NOT_FOUND;
            }
            // Defensive: TB 3.8.0 deletes DELIVERED rpcs too (RpcV2Controller
            // .deleteRpc has no status check), so a 4xx here means the rpc is
            // irreversible from our side. M0-2 (runbook §6) confirms the
            // delivered-case response on a real device.
            if (e.getStatusCode() == 400 || e.getStatusCode() == 409) {
                return CancelResult.ALREADY_DELIVERED;
            }
            log.warn("[TB] persistent rpc cancel failed for {}: {} {}",
                    rpcId, e.getStatusCode(), e.getResponseBody());
            return CancelResult.FAILED;
        } catch (Exception e) {
            // Transport failure: delete outcome unknown → FAILED, the command
            // stays PENDING for the Reaper to reconcile (plan Task 4).
            log.warn("[TB] persistent rpc cancel failed for {} (transport): {}", rpcId, e.getMessage());
            return CancelResult.FAILED;
        }
    }

    /**
     * Tolerant rpcId parse (runbook M0-1): the persistent submit result is
     * the rpcId UUID; candidate shapes are a JSON string ("uuid"), bare UUID
     * text, or an object carrying rpcId / id / id.id. The first real
     * submission at M0 pins down the exact shape.
     */
    private UUID parseRpcId(String body) {
        String text = body == null ? "" : body.trim();
        if (text.isEmpty()) {
            throw new IllegalStateException("TB persistent rpc submit returned an empty body");
        }
        try {
            JsonNode node = objectMapper.readTree(text);
            if (node.isTextual()) {
                text = node.asText().trim();
            } else if (node.isObject()) {
                JsonNode id = node.path("rpcId");
                if (id.isMissingNode() || id.isNull()) {
                    id = node.path("id");
                }
                if (id.isObject()) {
                    id = id.path("id");
                }
                text = id.asText("").trim();
            } else {
                text = node.asText("").trim();
            }
        } catch (Exception e) {
            // fall through: treat the body as bare UUID text
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "TB persistent rpc submit returned no parsable rpcId: " + body, e);
        }
    }

    private JsonNode readBody(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new IllegalStateException("TB call failed: " + STATUS_PATH, e);
        }
    }
}

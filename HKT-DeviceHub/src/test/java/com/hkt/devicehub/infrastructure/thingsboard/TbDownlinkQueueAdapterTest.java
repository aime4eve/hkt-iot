package com.hkt.devicehub.infrastructure.thingsboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.application.command.DownlinkQueuePort;
import com.hkt.devicehub.application.command.DownlinkQueuePort.CancelResult;
import com.hkt.devicehub.application.command.DownlinkQueuePort.QueueStatus;
import com.hkt.devicehub.application.command.DownlinkQueuePort.Submission;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestOperations;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Locks the TB 3.8.0 persistent RPC routes and body fields discovered by the
 * 2026-11-22 probe (runbook-device-commands.md): submit is POST /api/rpc/
 * oneway/{deviceId} with persistent:true + expirationTime (no ttlMs, no
 * /api/v2/rpc prefix on this instance), status is GET /api/rpc/persistent/
 * {rpcId}, cancel is DELETE on the same path. Mock HTTP style follows
 * TbClientWriteTelemetryTest.
 */
class TbDownlinkQueueAdapterTest {

    private static final String DEVICE_ID = "0e7a76e0-bae5-11f1-8ac2-9b57e1be74c1";
    private static final UUID RPC_ID = UUID.fromString("4b2c8a86-3bab-4a60-82f5-3b9faed45778");

    private RestOperations rest;
    private TbDownlinkQueueAdapter adapter;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        rest = mock(RestOperations.class);
        when(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class),
                eq(String.class))).thenReturn(ResponseEntity.ok("{}"));
        when(rest.postForEntity(anyString(), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("{\"token\":\"t\",\"refreshToken\":\"r\"}"));
        TbClient client = new TbClient(new TbProperties(), new ObjectMapper(), rest);
        adapter = new TbDownlinkQueueAdapter(client, new ObjectMapper());
    }

    private Submission submission() throws Exception {
        return new Submission(DEVICE_ID, "downlink",
                mapper.readTree("{\"fPort\":10,\"dataHex\":\"686B740001FFFF\",\"confirmed\":false}"),
                1700000000000L, 2, mapper.readTree("{\"correlationId\":\"CMD-1\"}"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void submitsPersistentOnewayOnApiRpcRouteAndReturnsRpcId() throws Exception {
        when(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok("\"" + RPC_ID + "\""));

        UUID rpcId = adapter.submit(submission());

        assertEquals(RPC_ID, rpcId);
        ArgumentCaptor<String> url = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<HttpEntity<Object>> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(rest).exchange(url.capture(), eq(HttpMethod.POST), entity.capture(), eq(String.class));

        assertTrue(url.getValue().endsWith("/api/rpc/oneway/" + DEVICE_ID));
        String body = entity.getValue().getBody().toString();
        assertTrue(body.contains("\"method\":\"downlink\""));
        assertTrue(body.contains("\"params\":{\"fPort\":10,\"dataHex\":\"686B740001FFFF\",\"confirmed\":false}"));
        assertTrue(body.contains("\"persistent\":true"));
        assertTrue(body.contains("\"expirationTime\":1700000000000"));
        assertTrue(body.contains("\"retries\":2"));
        assertTrue(body.contains("\"correlationId\":\"CMD-1\""));
        assertFalse(body.contains("\"ttlMs\""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void parsesBareUuidSubmitBodyAndOmitsNullOptionalFields() throws Exception {
        when(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(RPC_ID.toString()));
        Submission minimal = new Submission(DEVICE_ID, "downlink",
                mapper.readTree("{}"), 1700000000000L, null, null);

        UUID rpcId = adapter.submit(minimal);

        assertEquals(RPC_ID, rpcId);
        ArgumentCaptor<HttpEntity<Object>> entity = ArgumentCaptor.forClass(HttpEntity.class);
        verify(rest).exchange(anyString(), eq(HttpMethod.POST), entity.capture(), eq(String.class));
        String body = entity.getValue().getBody().toString();
        assertFalse(body.contains("retries"));
        assertFalse(body.contains("additionalInfo"));
    }

    @Test
    void mapsEveryTbRpcStatusOnGetPersistentRoute() throws Exception {
        for (QueueStatus expected : new QueueStatus[] {
                QueueStatus.QUEUED, QueueStatus.SENT, QueueStatus.DELIVERED, QueueStatus.SUCCESSFUL,
                QueueStatus.TIMEOUT, QueueStatus.EXPIRED, QueueStatus.FAILED, QueueStatus.DELETED}) {
            when(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                    .thenReturn(ResponseEntity.ok("{\"id\":{\"id\":\"" + RPC_ID
                            + "\",\"entityType\":\"RPC\"},\"status\":\"" + expected.name() + "\"}"));

            assertEquals(expected, adapter.getStatus(RPC_ID), "status " + expected);
        }

        ArgumentCaptor<String> url = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<HttpMethod> method = ArgumentCaptor.forClass(HttpMethod.class);
        verify(rest, times(8)).exchange(url.capture(), method.capture(), any(HttpEntity.class), eq(String.class));
        assertEquals(HttpMethod.GET, method.getValue());
        assertTrue(url.getValue().endsWith("/api/rpc/persistent/" + RPC_ID));
    }

    @Test
    void getNotFoundMapsToQueueStatusNotFound() throws Exception {
        when(rest.exchange(contains("/api/rpc/persistent/"), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", new HttpHeaders(),
                        ("{\"status\":404,\"message\":\"Rpc with id [" + RPC_ID
                                + "] is not found\",\"errorCode\":32,\"timestamp\":1795349312010}")
                                .getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        assertEquals(QueueStatus.NOT_FOUND, adapter.getStatus(RPC_ID));
    }

    @Test
    void getOtherHttpErrorsPropagateWithStatus() throws Exception {
        when(rest.exchange(contains("/api/rpc/persistent/"), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "UNAVAILABLE",
                        new HttpHeaders(), new byte[0], StandardCharsets.UTF_8));

        TbHttpException e = assertThrows(TbHttpException.class, () -> adapter.getStatus(RPC_ID));
        assertEquals(503, e.getStatusCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cancelSuccessReturnsDeleted() throws Exception {
        when(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(""));

        assertEquals(CancelResult.DELETED, adapter.cancel(RPC_ID));

        ArgumentCaptor<String> url = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<HttpMethod> method = ArgumentCaptor.forClass(HttpMethod.class);
        verify(rest).exchange(url.capture(), method.capture(), any(HttpEntity.class), eq(String.class));
        assertEquals(HttpMethod.DELETE, method.getValue());
        assertTrue(url.getValue().endsWith("/api/rpc/persistent/" + RPC_ID));
    }

    @Test
    void cancelNotFoundReturnsNotFound() throws Exception {
        when(rest.exchange(contains("/api/rpc/persistent/"), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", new HttpHeaders(),
                        ("{\"status\":404,\"message\":\"Rpc with id [" + RPC_ID + "] is not found\",\"errorCode\":32}")
                                .getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        assertEquals(CancelResult.NOT_FOUND, adapter.cancel(RPC_ID));
    }

    @Test
    void cancelClientErrorOnDeliveredReturnsAlreadyDelivered() throws Exception {
        when(rest.exchange(contains("/api/rpc/persistent/"), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.CONFLICT, "Conflict", new HttpHeaders(),
                        new byte[0], StandardCharsets.UTF_8));

        assertEquals(CancelResult.ALREADY_DELIVERED, adapter.cancel(RPC_ID));
    }

    @Test
    void cancelHttpAndTransportFailuresReturnFailed() throws Exception {
        when(rest.exchange(contains("/api/rpc/persistent/"), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "UNAVAILABLE",
                        new HttpHeaders(), new byte[0], StandardCharsets.UTF_8));
        assertEquals(CancelResult.FAILED, adapter.cancel(RPC_ID));

        when(rest.exchange(contains("/api/rpc/persistent/"), eq(HttpMethod.DELETE), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new ResourceAccessException("connect timed out"));
        assertEquals(CancelResult.FAILED, adapter.cancel(RPC_ID));
    }

    @Test
    void submitDeviceGone404PropagatesWithStatus() throws Exception {
        when(rest.exchange(contains("/api/rpc/oneway/"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", new HttpHeaders(),
                        "Device with requested id wasn't found!".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        TbHttpException e = assertThrows(TbHttpException.class, () -> adapter.submit(submission()));
        assertEquals(404, e.getStatusCode());
        assertTrue(e.getResponseBody().contains("Device with requested id wasn't found!"));
    }

    @Test
    void submitTransportTimeoutSurfacesAsIllegalState() throws Exception {
        when(rest.exchange(contains("/api/rpc/oneway/"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new ResourceAccessException("connect timed out"));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> adapter.submit(submission()));
        assertTrue(e.getMessage().contains("/api/rpc/oneway/" + DEVICE_ID));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reusesTbClientReLoginReplayOn401() throws Exception {
        when(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized",
                        new HttpHeaders(), new byte[0], StandardCharsets.UTF_8))
                .thenReturn(ResponseEntity.ok("\"" + RPC_ID + "\""));

        UUID rpcId = adapter.submit(submission());

        assertEquals(RPC_ID, rpcId);
        verify(rest, times(2)).exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), eq(String.class));
        // Two logins by design: the initial token fetch, then the forced
        // re-login of the 401 replay path (replay never trusts the cache).
        verify(rest, times(2)).postForEntity(contains("/api/auth/login"), any(HttpEntity.class), eq(String.class));
    }
}

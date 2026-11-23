package com.hkt.devicehub.infrastructure.thingsboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.application.TelemetryFrame;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TbFrameNormalizer contract tests: authoritative result path, raw-hex
 * attachment to decoded frames (l1/hkt-iot#2 — including ACK frames that
 * decode to empty properties), the WS same-frameId completion event,
 * dataHex fallback path, 2s same-frame dedup, cache pruning, frameId
 * stability.
 */
class TbFrameNormalizerTest {

    private static final String TB_ID = "3f6f1b2c-9a4d-4e2f-8c1a-2b3c4d5e6f70";
    private static final String EUI = "0018b20000001122";
    /** The real-device ACK shape: 68 6B 74 00 <counter> FF FF. */
    private static final String ACK_HEX = "686B74000DFFFF";

    private final ObjectMapper mapper = new ObjectMapper();
    private final TbFrameNormalizer normalizer = new TbFrameNormalizer(mapper);
    private final TbFrameNormalizer.DeviceRef ref =
            new TbFrameNormalizer.DeviceRef(TB_ID, EUI, "LIVESTOCK");

    private JsonNode timeseries(String json) throws Exception {
        return mapper.readTree(json);
    }

    @Test
    void resultWithDecodeStatusTrueIsAuthoritativeAndCarriesHex() throws Exception {
        JsonNode ts = timeseries("""
                {
                  "result": [{"ts": 1000, "value": "{\\"decodeStatus\\":true,\\"decodeData\\":{\\"properties\\":{\\"battery\\":87,\\"latitude\\":22.5}}}"}],
                  "dataHex": [{"ts": 1100, "value": "aabbcc"}],
                  "rssi":  [{"ts": 1000, "value": -80}],
                  "snr":   [{"ts": 1000, "value": 9}],
                  "downLinkGateway": [{"ts": 1000, "value": "gw-01"}]
                }
                """);
        TbFrameNormalizer.ParseResult result = normalizer.normalizePage(ref, ts);
        assertEquals(1, result.frames().size(),
                "hex within 2s attaches to the result frame — no hex-only duplicate");
        assertTrue(result.skippedTs().isEmpty());

        TelemetryFrame frame = result.frames().get(0);
        assertEquals(1, frame.version());
        assertEquals(1000, frame.ts());
        assertEquals(EUI, frame.devEui());
        assertEquals(TB_ID, frame.tbDeviceId());
        assertEquals(87, ((Number) frame.properties().get("battery")).intValue());
        assertEquals("aabbcc", frame.dataHex(),
                "l1/hkt-iot#2: raw hex is always carried when TB stores it");
        assertEquals(-80, frame.rssi());
        assertEquals(9, frame.snr());
        assertEquals("gw-01", frame.gatewayId());
    }

    @Test
    void ackFrameEmptyPropertiesCarriesRawHexAndNoDuplicate() throws Exception {
        // The real defect (l1/hkt-iot#2): an ACK frame decodes successfully
        // with empty properties — one event, properties empty, hex attached.
        JsonNode ts = timeseries("""
                {
                  "result": [{"ts": 1000, "value": "{\\"decodeStatus\\":true,\\"decodeData\\":{\\"properties\\":{}}}"}],
                  "dataHex": [{"ts": 1000, "value": "%s"}]
                }
                """.formatted(ACK_HEX));
        TbFrameNormalizer.ParseResult result = normalizer.normalizePage(ref, ts);
        assertEquals(1, result.frames().size(), "ACK frame: exactly one event, no hex-only duplicate");
        assertTrue(result.skippedTs().isEmpty());

        TelemetryFrame frame = result.frames().get(0);
        assertTrue(frame.properties().isEmpty());
        assertEquals(ACK_HEX, frame.dataHex());
        assertEquals(TbFrameNormalizer.frameId(TB_ID, 1000), frame.frameId());
        assertEquals(1000, frame.ts());
    }

    @Test
    void hexAttachmentFollowsThe2sWindowBoundary() throws Exception {
        JsonNode attached = timeseries("""
                {
                  "result": [{"ts": 1000, "value": "{\\"decodeStatus\\":true,\\"decodeData\\":{\\"properties\\":{\\"battery\\":87}}}"}],
                  "dataHex": [{"ts": 1300, "value": "aabbcc"}]
                }
                """);
        TbFrameNormalizer.ParseResult inside = normalizer.normalizePage(ref, attached);
        assertEquals(1, inside.frames().size(), "hex 300ms after the result attaches");
        assertEquals("aabbcc", inside.frames().get(0).dataHex());
        assertEquals(1000, inside.frames().get(0).ts());

        JsonNode apart = timeseries("""
                {
                  "result": [{"ts": 1000, "value": "{\\"decodeStatus\\":true,\\"decodeData\\":{\\"properties\\":{\\"battery\\":87}}}"}],
                  "dataHex": [{"ts": 4000, "value": "aabbcc"}]
                }
                """);
        TbFrameNormalizer.ParseResult outside = normalizer.normalizePage(ref, apart);
        assertEquals(2, outside.frames().size(), "hex 3000ms away is a result-less frame");
        assertNull(outside.frames().get(0).dataHex());
        TelemetryFrame fallback = outside.frames().get(1);
        assertEquals(4000, fallback.ts());
        assertEquals("aabbcc", fallback.dataHex());
        assertTrue(fallback.properties().isEmpty());
    }

    @Test
    void dataHexBeyond2sBecomesFallbackFrame() throws Exception {
        JsonNode ts = timeseries("""
                {
                  "result": [{"ts": 1000, "value": "{\\"decodeStatus\\":true,\\"decodeData\\":{\\"properties\\":{\\"battery\\":87}}}"}],
                  "dataHex": [{"ts": 5000, "value": "aabbcc"}]
                }
                """);
        TbFrameNormalizer.ParseResult result = normalizer.normalizePage(ref, ts);
        assertEquals(2, result.frames().size());
        TelemetryFrame fallback = result.frames().get(1);
        assertEquals(5000, fallback.ts());
        assertEquals("aabbcc", fallback.dataHex());
        assertTrue(fallback.properties().isEmpty());
    }

    @Test
    void undecodableResultIsSkippedAndReported() throws Exception {
        JsonNode ts = timeseries("""
                {
                  "result": [{"ts": 2000, "value": "{\\"decodeStatus\\":false}"}]
                }
                """);
        TbFrameNormalizer.ParseResult result = normalizer.normalizePage(ref, ts);
        assertTrue(result.frames().isEmpty());
        assertEquals(1, result.skippedTs().size());
        assertEquals(2000, result.skippedTs().get(0));
    }

    @Test
    void frameIdIsStableAndDistinct() {
        String first = TbFrameNormalizer.frameId(TB_ID, 1000);
        String second = TbFrameNormalizer.frameId(TB_ID, 1000);
        assertEquals(first, second, "same tbDeviceId + ts must yield the same frameId");
        assertNotEquals(first, TbFrameNormalizer.frameId(TB_ID, 1001));
        assertNotEquals(first, TbFrameNormalizer.frameId(EUI, 1000));
    }

    // ------------------------------------------------------- WS (near-now ts: cache prunes by wall clock)

    @Test
    void wsLateHexYieldsSameFrameIdCompletionEventOnce() {
        long now = System.currentTimeMillis();
        JsonNode resultValue = mapper.valueToTree(
                java.util.Map.of("decodeStatus", true,
                        "decodeData", java.util.Map.of("properties", java.util.Map.of("battery", 50))));
        Optional<TelemetryFrame> resultFrame = normalizer.normalizeWsPoint(ref, "result", now, resultValue);
        assertTrue(resultFrame.isPresent());
        assertNull(resultFrame.get().dataHex(),
                "hex had not arrived when the result frame was published");
        String resultFrameId = resultFrame.get().frameId();

        JsonNode hexValue = mapper.valueToTree(ACK_HEX);
        Optional<TelemetryFrame> completion =
                normalizer.normalizeWsPoint(ref, "dataHex", now + 500, hexValue);
        assertTrue(completion.isPresent(),
                "late hex yields the same-frameId completion event (l1/hkt-iot#2)");
        assertEquals(resultFrameId, completion.get().frameId(), "same frameId — consumers dedup");
        assertEquals(now, completion.get().ts(), "completion carries the result frame's ts");
        assertEquals(50, ((Number) completion.get().properties().get("battery")).intValue(),
                "completion carries the same properties");
        assertEquals(ACK_HEX, completion.get().dataHex());

        assertTrue(normalizer.normalizeWsPoint(ref, "dataHex", now + 600, hexValue).isEmpty(),
                "a frame is completed at most once — further hex is suppressed");
    }

    @Test
    void wsHexFirstResultLaterAttachesFromCache() {
        long now = System.currentTimeMillis();
        JsonNode hexValue = mapper.valueToTree(ACK_HEX);
        Optional<TelemetryFrame> hexOnly =
                normalizer.normalizeWsPoint(ref, "dataHex", now, hexValue);
        assertTrue(hexOnly.isPresent(), "no result yet: the hex publishes as its own frame");
        assertEquals(ACK_HEX, hexOnly.get().dataHex());
        assertTrue(hexOnly.get().properties().isEmpty());

        JsonNode resultValue = mapper.valueToTree(
                java.util.Map.of("decodeStatus", true,
                        "decodeData", java.util.Map.of("properties", java.util.Map.of("battery", 50))));
        Optional<TelemetryFrame> resultFrame =
                normalizer.normalizeWsPoint(ref, "result", now + 300, resultValue);
        assertTrue(resultFrame.isPresent());
        assertEquals(ACK_HEX, resultFrame.get().dataHex(),
                "result attaches the hex point that arrived first");
        assertEquals(50, ((Number) resultFrame.get().properties().get("battery")).intValue());
        assertEquals(now + 300, resultFrame.get().ts());
    }

    @Test
    void wsOutOfWindowAndPrunedCachesNeverAttach() {
        long now = System.currentTimeMillis();
        JsonNode hexValue = mapper.valueToTree(ACK_HEX);
        // A 31s-old hex point: written, then immediately pruned by the 30s
        // retention — it must never attach to a result frame arriving now.
        normalizer.normalizeWsPoint(ref, "dataHex",
                now - TbFrameNormalizer.WS_CACHE_RETENTION_MS - 1000, hexValue);

        JsonNode resultValue = mapper.valueToTree(
                java.util.Map.of("decodeStatus", true,
                        "decodeData", java.util.Map.of("properties", java.util.Map.of("battery", 50))));
        Optional<TelemetryFrame> resultFrame = normalizer.normalizeWsPoint(ref, "result", now, resultValue);
        assertTrue(resultFrame.isPresent());
        assertNull(resultFrame.get().dataHex(), "pruned cache: nothing to attach");

        // Hex 3s after the result — outside the same-frame window: no
        // completion event, published as a result-less raw frame.
        Optional<TelemetryFrame> late =
                normalizer.normalizeWsPoint(ref, "dataHex", now + 3_000, hexValue);
        assertTrue(late.isPresent());
        assertEquals(ACK_HEX, late.get().dataHex());
        assertTrue(late.get().properties().isEmpty());
        assertEquals(now + 3_000, late.get().ts());
    }

    @Test
    void wsUndecodableResultDoesNotSuppressLaterDataHex() {
        long now = System.currentTimeMillis();
        JsonNode badResult = mapper.valueToTree(java.util.Map.of("decodeStatus", false));
        assertTrue(normalizer.normalizeWsPoint(ref, "result", now, badResult).isEmpty());
        JsonNode hexValue = mapper.valueToTree("aabbcc");
        // No authoritative result was remembered, so the hex survives.
        assertFalse(normalizer.normalizeWsPoint(ref, "dataHex", now + 500, hexValue).isEmpty());
    }
}

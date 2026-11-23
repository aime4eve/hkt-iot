package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.application.TelemetryFrame;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.repository.DeviceCommandRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.CommandProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static com.hkt.devicehub.domain.model.DeviceCommandStatus.ACKED;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.SENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Mock full-path coverage of the Task 7 AckMatcher (plan Task 7, spec
 * §5.3/§5.1/§5.5): the seven-byte firmware ACK pattern (exact, misaligned,
 * short, longer-than-seven prefix), the ACK window boundaries (exactly-at
 * vs 1 s past vs before sent_at, same Task 6 formula), attribution to the
 * FIFO-oldest SENT row across cross-command in-flight rows (MR-4 review B3),, the §5.5 write-back
 * (only 0x39, idle×60, runMode=1 same value), terminal-no-revival (CAS
 * loser stands down, UNACKED never resurrects), payload trust rules, the
 * flag-off zero-interaction contract, and unattributable frames.
 */
class AckMatcherTest {

    private static final long DEVICE_ID = 7L;
    private static final Instant SENT_AT = Instant.parse("2026-01-05T20:00:00Z");

    /** A plain ACK frame: 68 6B 74 00 <counter=0xAB> FF FF (firmware shape). */
    private static final String ACK_HEX = "686B7400ABFFFF";

    private DeviceCommandRepository commandRepository;
    private RegisteredDeviceRepository deviceRepository;
    private CommandProperties properties;
    private AckMatcher matcher;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        commandRepository = mock(DeviceCommandRepository.class);
        deviceRepository = mock(RegisteredDeviceRepository.class);
        properties = new CommandProperties(); // ackMatching disabled by default — tests that match enable it
        matcher = new AckMatcher(commandRepository, deviceRepository, properties,
                mapper, Clock.fixed(SENT_AT.plusSeconds(3600), ZoneOffset.UTC),
                new CommandMetrics(new SimpleMeterRegistry()));
        properties.getAckMatching().setEnabled(true);
        when(commandRepository.casTransitionToAcked(anyLong(), eq(SENT), eq(ACKED),
                any(Instant.class), any(Instant.class))).thenReturn(1);
        when(deviceRepository.updateExpectedReportIntervalSeconds(anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(1);
    }

    // ------------------------------------------------------- pattern tests

    @Test
    void exactSevenByteAckFrameMatchesAndAcks() {
        DeviceCommand row = sentReportConfigRow(30);
        stubOldestSent(row);

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verifyCas(row.getId(), SENT_AT.plusSeconds(60));
        assertWriteBack(30 * 60);
    }

    @Test
    void misalignedPatternsAreNotAck() {
        stubOldestSent(sentReportConfigRow(30));

        // byte 0..2 sync head wrong / byte 3 not 0x00 / byte 5 not FF / byte 6 not FF
        List<String> wrong = List.of(
                "676B7400ABFFFF", // head byte 0
                "686C7400ABFFFF", // head byte 1
                "686B7500ABFFFF", // head byte 2
                "686B7401ABFFFF", // byte 3 (answer-request echo) must be 0x00
                "686B7400ABFEFF", // byte 5 (ACK type) must be 0xFF
                "686B7400ABFFFE"); // byte 6 (0xFF marker) must be 0xFF
        for (String hex : wrong) {
            matcher.onFrame(device(), frame(hex, SENT_AT.plusSeconds(60)));
        }

        verifyNoInteractions(commandRepository);
        verifyNoInteractions(deviceRepository);
    }

    @Test
    void shortFrameIsNotAck() {
        stubOldestSent(sentReportConfigRow(30));

        matcher.onFrame(device(), frame("686B740005FF", SENT_AT.plusSeconds(60))); // 6 bytes

        verifyNoInteractions(commandRepository);
        verifyNoInteractions(deviceRepository);
    }

    @Test
    void frameLongerThanSevenIsNotAck() {
        // MR-4 review B3: the firmware ACK is exactly 7 bytes (M0 capture
        // 686B7400F4FFFF); an 8-byte frame is not an ACK.
        stubOldestSent(sentReportConfigRow(30));

        matcher.onFrame(device(), frame("686B7400ABFFFF00", SENT_AT.plusSeconds(60)));

        verifyNoInteractions(commandRepository);
        verifyNoInteractions(deviceRepository);
    }

    @Test
    void missingOrUnparseableDataHexIsNotAck() {
        stubOldestSent(sentReportConfigRow(30));

        matcher.onFrame(device(), frame(null, SENT_AT.plusSeconds(60)));
        matcher.onFrame(device(), frame("ZZNOTHEX", SENT_AT.plusSeconds(60)));
        matcher.onFrame(device(), frame("  ", SENT_AT.plusSeconds(60)));

        verifyNoInteractions(commandRepository);
        verifyNoInteractions(deviceRepository);
    }

    // ------------------------------------------------------- window tests

    @Test
    void windowBoundaryExactlyEqualStillAcks() {
        // setTimeSync row: no configured term → window = 2×max(snapshot 3600, floor 1800) = 7200s
        DeviceCommand row = sentTimeSyncRow(3600);
        stubOldestSent(row);
        Instant exactlyWindow = SENT_AT.plusSeconds(7200);

        matcher.onFrame(device(), ackFrame(exactlyWindow));

        verifyCas(row.getId(), exactlyWindow);
    }

    @Test
    void oneSecondPastWindowDoesNotAck() {
        DeviceCommand row = sentTimeSyncRow(3600);
        stubOldestSent(row);
        Instant oneSecondPast = SENT_AT.plusSeconds(7201);

        matcher.onFrame(device(), ackFrame(oneSecondPast));

        verify(commandRepository, never()).casTransitionToAcked(anyLong(), any(), any(),
                any(Instant.class), any(Instant.class));
        verifyNoInteractions(deviceRepository);
    }

    @Test
    void ackTimeBeforeSentAtIsIgnored() {
        DeviceCommand row = sentTimeSyncRow(3600);
        stubOldestSent(row);
        Instant beforeSent = SENT_AT.minusSeconds(1);

        matcher.onFrame(device(), ackFrame(beforeSent));

        verify(commandRepository, never()).casTransitionToAcked(anyLong(), any(), any(),
                any(Instant.class), any(Instant.class));
        verifyNoInteractions(deviceRepository);
    }

    // ---------------------------------------------------- attribution tests

    @Test
    void crossCommandTwoSentRowsAttributeToTheOldestSentAt() {
        // MR-4 review B3 (FIFO-oldest): TB device actor AND the NS device
        // queue are per-device FIFO — the first ACK after an uplink window
        // answers the earliest frame still in flight. The setReportConfig
        // row was sent 600 s ago, the setTimeSync row 60 s ago — the finder
        // (…OrderBySentAtAsc) returns the former and only that row may go
        // ACKED; newest-first would have mis-attributed the old frame's ACK.
        DeviceCommand older = sentReportConfigRow(30); // sent 600 s ago
        older.setId(41L);
        older.setSentAt(SENT_AT.minusSeconds(600));
        DeviceCommand newer = sentTimeSyncRow(3600);
        newer.setId(42L);
        when(commandRepository.findFirstByDeviceIdAndStatusAndSentAtIsNotNullOrderBySentAtAsc(DEVICE_ID, SENT))
                .thenReturn(Optional.of(older));

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verify(commandRepository).findFirstByDeviceIdAndStatusAndSentAtIsNotNullOrderBySentAtAsc(DEVICE_ID, SENT);
        verifyCas(older.getId(), SENT_AT.plusSeconds(60));
        // write-back must follow the attributed row's payload, not the other row
        assertWriteBack(30 * 60);
    }

    @Test
    void noSentRowMeansSingleInfoAndNoStateChange() {
        when(commandRepository.findFirstByDeviceIdAndStatusAndSentAtIsNotNullOrderBySentAtAsc(DEVICE_ID, SENT))
                .thenReturn(Optional.empty());

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verify(commandRepository).findFirstByDeviceIdAndStatusAndSentAtIsNotNullOrderBySentAtAsc(DEVICE_ID, SENT);
        verifyNoInteractions(deviceRepository);
    }

    @Test
    void sameFrameIdIsProcessedOnlyOnce() {
        // MR-4 review B3: WS + REST double-delivery carry the same physical
        // frame (same frameId) — only the first may act.
        DeviceCommand row = sentReportConfigRow(30);
        stubOldestSent(row);

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));
        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verify(commandRepository, org.mockito.Mockito.times(1)).casTransitionToAcked(
                anyLong(), any(), any(), any(Instant.class), any(Instant.class));
    }

    // ----------------------------------------------------- write-back tests

    @Test
    void setTimeSyncAckedWritesNothingBack() {
        DeviceCommand row = sentTimeSyncRow(3600);
        stubOldestSent(row);

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verifyCas(row.getId(), SENT_AT.plusSeconds(60));
        verifyNoInteractions(deviceRepository); // ruling: setTimeSync ACKED → zero write-back
    }

    @Test
    void writeBackUsesIdleTimesSixtyEvenForRunModeOne() {
        // runMode=1 carries the same idle value (§5.5: idle is the fallback cadence)
        DeviceCommand row = sentReportConfigRow(45);
        row.setPayload("""
                {"runMode":1,"idleReportIntervalMinutes":45,"slots":[
                  {"start":"06:00","end":"20:00","intervalMinutes":60}]}
                """);
        stubOldestSent(row);

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verifyCas(row.getId(), SENT_AT.plusSeconds(60));
        assertWriteBack(45 * 60);
    }

    @Test
    void writeBackFailureDoesNotThrowAndStaysAcked() {
        DeviceCommand row = sentReportConfigRow(30);
        stubOldestSent(row);
        when(deviceRepository.updateExpectedReportIntervalSeconds(DEVICE_ID, 30 * 60)).thenReturn(0); // device gone

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verifyCas(row.getId(), SENT_AT.plusSeconds(60)); // ACKED stands
        verify(deviceRepository, never()).save(org.mockito.ArgumentMatchers.any(RegisteredDevice.class));
    }

    @Test
    void payloadNotTrustworthySkipsMatchWithoutMisjudgment() {
        DeviceCommand row = sentReportConfigRow(30);
        row.setPayload("{\"runMode\":1}"); // idleReportIntervalMinutes missing — data drift
        stubOldestSent(row);

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verify(commandRepository, never()).casTransitionToAcked(anyLong(), any(), any(),
                any(Instant.class), any(Instant.class));
        verifyNoInteractions(deviceRepository);
    }

    // ------------------------------------- normalizer-integration test (l1/hkt-iot#2)

    @Test
    void realNormalizerPageOutputDrivesTheMatch() throws Exception {
        // End-to-end shape of the fixed defect: TB stores the ACK frame as a
        // result (decodeStatus=true, empty properties) plus its dataHex. The
        // frame fed to onFrame must come from TbFrameNormalizer.normalizePage
        // — never hand-built (the earlier stub hid exactly this gap).
        com.hkt.devicehub.infrastructure.thingsboard.TbFrameNormalizer normalizer =
                new com.hkt.devicehub.infrastructure.thingsboard.TbFrameNormalizer(mapper);
        com.hkt.devicehub.infrastructure.thingsboard.TbFrameNormalizer.DeviceRef ref =
                new com.hkt.devicehub.infrastructure.thingsboard.TbFrameNormalizer.DeviceRef(
                        "tb-1", device().getDevEui(), "LIVESTOCK");
        long ackTs = SENT_AT.plusSeconds(60).toEpochMilli();
        com.fasterxml.jackson.databind.JsonNode timeseries = mapper.readTree("""
                {
                  "result": [{"ts": %d, "value": "{\\"decodeStatus\\":true,\\"decodeData\\":{\\"properties\\":{}}}"}],
                  "dataHex": [{"ts": %d, "value": "%s"}]
                }
                """.formatted(ackTs, ackTs, ACK_HEX));

        var parsed = normalizer.normalizePage(ref, timeseries);
        assertEquals(1, parsed.frames().size(), "ACK frame: one event with the hex attached");
        TelemetryFrame frame = parsed.frames().get(0);
        assertEquals(ACK_HEX, frame.dataHex(), "the normalizer must carry the raw hex");
        assertTrue(frame.properties().isEmpty());

        DeviceCommand row = sentReportConfigRow(30);
        stubOldestSent(row);

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AckMatcher.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            matcher.onFrame(device(), frame);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        verify(commandRepository).casTransitionToAcked(eq(row.getId()), eq(SENT), eq(ACKED),
                eq(SENT_AT.plusSeconds(60)), any(Instant.class));
        assertTrue(appender.list.stream()
                        .anyMatch(event -> event.getFormattedMessage().contains("ACKED")),
                "matcher must log the ACKED transition");
    }

    // ------------------------------------------------- transition-race tests

    @Test
    void casLoserStandsDownAndNeverRevivesUnacked() {        // The Reaper already judged the row UNACKED (CAS precondition fails,
        // returns 0): the matcher must not write anything and must not fail.
        DeviceCommand row = sentReportConfigRow(30);
        stubOldestSent(row);
        when(commandRepository.casTransitionToAcked(eq(row.getId()), eq(SENT), eq(ACKED),
                any(Instant.class), any(Instant.class))).thenReturn(0);

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verify(commandRepository).casTransitionToAcked(eq(row.getId()), eq(SENT), eq(ACKED),
                any(Instant.class), any(Instant.class));
        verifyNoInteractions(deviceRepository);
    }

    // ------------------------------------------------------- switch tests

    @Test
    void flagOffMeansZeroInteractionAndZeroCost() {
        properties.getAckMatching().setEnabled(false);

        matcher.onFrame(device(), ackFrame(SENT_AT.plusSeconds(60)));

        verifyNoInteractions(commandRepository);
        verifyNoInteractions(deviceRepository);
    }

    @Test
    void unattributableFrameNeverTouchesTheRepo() {
        RegisteredDevice noId = device();
        noId.setId(null);

        matcher.onFrame(noId, ackFrame(SENT_AT.plusSeconds(60)));
        matcher.onFrame(null, ackFrame(SENT_AT.plusSeconds(60)));

        verifyNoInteractions(commandRepository);
        verifyNoInteractions(deviceRepository);
    }

    @Test
    void isEnabledFollowsTheFlag() {
        assertTrue(matcher.isEnabled());
        properties.getAckMatching().setEnabled(false);
        assertFalse(matcher.isEnabled());
    }

    // ------------------------------------------------------------- helpers

    private RegisteredDevice device() {
        RegisteredDevice device = new RegisteredDevice();
        device.setId(DEVICE_ID);
        device.setDevEui("00956906001264ef");
        return device;
    }

    private TelemetryFrame ackFrame(Instant ts) {
        return frame(ACK_HEX, ts);
    }

    private TelemetryFrame frame(String dataHex, Instant ts) {
        return new TelemetryFrame(TelemetryFrame.CONTRACT_VERSION, "f-ack", device().getDevEui(),
                "tb-1", ts.toEpochMilli(), null, dataHex, null, null, null);
    }

    private DeviceCommand sentReportConfigRow(int idleMinutes) {
        DeviceCommand row = baseRow(CommandType.SET_REPORT_CONFIG.wireName());
        row.setPayload("{\"runMode\":0,\"idleReportIntervalMinutes\":" + idleMinutes + ",\"slots\":[]}");
        row.setExpectedIntervalAtCreation(3600L);
        return row;
    }

    private DeviceCommand sentTimeSyncRow(long expectedIntervalAtCreation) {
        DeviceCommand row = baseRow(CommandType.SET_TIME_SYNC.wireName());
        row.setPayload("{}");
        row.setExpectedIntervalAtCreation(expectedIntervalAtCreation);
        return row;
    }

    private DeviceCommand baseRow(String command) {
        DeviceCommand row = new DeviceCommand();
        row.setId(99L);
        row.setDeviceId(DEVICE_ID);
        row.setCommand(command);
        row.setStatus(SENT);
        row.setSentAt(SENT_AT);
        return row;
    }

    private void stubOldestSent(DeviceCommand row) {
        when(commandRepository.findFirstByDeviceIdAndStatusAndSentAtIsNotNullOrderBySentAtAsc(DEVICE_ID, SENT))
                .thenReturn(Optional.of(row));
    }

    private void verifyCas(Long rowId, Instant ackTime) {
        verify(commandRepository).casTransitionToAcked(eq(rowId), eq(SENT), eq(ACKED),
                eq(ackTime), any(Instant.class));
    }

    private void assertWriteBack(int expectedSeconds) {
        verify(deviceRepository).updateExpectedReportIntervalSeconds(DEVICE_ID, expectedSeconds);
    }
}

package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.application.alarm.AlarmEventPublisher;
import com.hkt.devicehub.application.alarm.DeviceSilenceMonitor;
import com.hkt.devicehub.application.command.DownlinkQueuePort.QueueStatus;
import com.hkt.devicehub.application.command.DownlinkQueuePort.Submission;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.repository.DeviceCommandRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.CommandProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Mock full-path coverage of the Reaper (plan Task 6): the TB status→local
 * mapping matrix (all nine QueueStatus values incl. the Task 6 rulings
 * DELETED/NOT_FOUND→FAILED and TB SENT→PENDING observation state), the UNACK
 * window formula boundaries (2×max of the three terms, exactly-at vs 1 s
 * past), the payload-parse skip (no misjudgment), the zombie sweep (requeue
 * success with frame/params/seq/TTL assertions, one-shot failure→FAILED), the
 * whole-round TB-failure degradation (acceptance §9.11: no sync, no
 * misjudgment), per-row isolation, the enabled switch (zero scanning), and
 * the Task 11 mounts (silence sweep at the end of the round, transition
 * counters, scan timer).
 */
class CommandReaperTest {

    private static final Instant NOW = Instant.parse("2026-01-05T20:15:30Z");
    private static final UUID RPC_A = UUID.fromString("4b2c8a86-3bab-4a60-82f5-3b9faed45778");
    private static final UUID RPC_B = UUID.fromString("0e7a76e0-bae5-11f1-8ac2-9b57e1be74c1");
    private static final long DEVICE_ID = 7L;
    private static final String CAPS =
            "{\"downlink\":true,\"deviceClass\":\"A\",\"fPort\":10,"
                    + "\"commands\":[\"setReportConfig\",\"setTimeSync\"]}";
    private static final String CAPS_NO_FPORT =
            "{\"downlink\":true,\"deviceClass\":\"A\",\"commands\":[\"setTimeSync\"]}";

    private DeviceCommandRepository commandRepository;
    private RegisteredDeviceRepository deviceRepository;
    private DownlinkQueuePort queuePort;
    private CommandProperties properties;
    private AlarmEventPublisher alarmEventPublisher;
    private DeviceSilenceMonitor silenceMonitor;
    private MeterRegistry meterRegistry;
    private CommandReaper reaper;
    private final ObjectMapper mapper = new ObjectMapper();
    private final DownlinkEncoder encoder = new DownlinkEncoder(Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void setUp() {
        commandRepository = mock(DeviceCommandRepository.class);
        deviceRepository = mock(RegisteredDeviceRepository.class);
        queuePort = mock(DownlinkQueuePort.class);
        alarmEventPublisher = mock(AlarmEventPublisher.class);
        silenceMonitor = mock(DeviceSilenceMonitor.class);
        meterRegistry = new SimpleMeterRegistry();
        properties = new CommandProperties(); // defaults: enabled, floor 1800
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        reaper = new CommandReaper(commandRepository, deviceRepository, queuePort,
                encoder, mapper, properties, clock, alarmEventPublisher, silenceMonitor,
                new CommandMetrics(meterRegistry));
        when(commandRepository.save(any(DeviceCommand.class))).thenAnswer(inv -> inv.getArgument(0));
        when(commandRepository.findByStatusIn(anyCollection())).thenReturn(List.of());
        when(commandRepository.findByStatusAndTbRpcIdIsNullAndCreatedAtBefore(any(), any(Instant.class)))
                .thenReturn(List.of());
        // B1: the UNACKED judgment is a CAS — default win (1); the race test
        // overrides to 0 for "the matcher ACKED mid-scan".
        when(commandRepository.casTransitionToUnacked(anyLong(), any(Instant.class))).thenReturn(1);
        when(commandRepository.findByStatusAndCommand(any(), any())).thenReturn(List.of());
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.of(device(CAPS)));
    }

    // ------------------------------------------------------------ helpers

    private RegisteredDevice device(String capabilities) {
        RegisteredDevice device = new RegisteredDevice();
        device.setId(DEVICE_ID);
        device.setTbDeviceId(UUID.fromString("0e7a76e0-bae5-11f1-8ac2-9b57e1be74c2"));
        device.setCapabilities(capabilities);
        return device;
    }

    private DeviceCommand pendingRow(UUID rpcId) {
        DeviceCommand row = baseRow("setReportConfig", reportPayloadJson(30));
        row.setStatus(DeviceCommandStatus.PENDING);
        row.setTbRpcId(rpcId);
        return row;
    }

    private DeviceCommand sentRow(Instant sentAt, long expectedInterval, String payload) {
        DeviceCommand row = baseRow("setReportConfig", payload);
        row.setStatus(DeviceCommandStatus.SENT);
        row.setTbRpcId(RPC_A);
        row.setSentAt(sentAt);
        row.setExpectedIntervalAtCreation(expectedInterval);
        return row;
    }

    private DeviceCommand baseRow(String command, String payload) {
        DeviceCommand row = new DeviceCommand();
        row.setId(1L);
        row.setDeviceId(DEVICE_ID);
        row.setCommand(command);
        row.setPayload(payload);
        row.setExpectedIntervalAtCreation(7200L);
        row.setCorrelationId("42");
        row.setCreatedAt(NOW.minusSeconds(3600));
        return row;
    }

    /** Canonical setReportConfig payload JSON with the given idle minutes. */
    private String reportPayloadJson(int idleMinutes) {
        try {
            return mapper.writeValueAsString(new ReportConfigPayload(1, idleMinutes,
                    List.of(new ReportConfigPayload.Slot("06:00", "20:00", 30))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void givenInFlight(DeviceCommand... rows) {
        inFlightRows = List.of(rows);
        when(commandRepository.findByStatusIn(anyCollection())).thenReturn(inFlightRows);
    }

    private void givenZombies(DeviceCommand... rows) {
        when(commandRepository.findByStatusAndTbRpcIdIsNullAndCreatedAtBefore(
                eq(DeviceCommandStatus.PENDING), any(Instant.class))).thenReturn(List.of(rows));
    }

    /** The list the in-flight finder stub returns — the same row instances the Reaper mutates. */
    private List<DeviceCommand> inFlightRows = List.of();

    private DeviceCommand rowAt(int index) {
        return inFlightRows.get(index);
    }

    // ------------------------------------------- TB status mapping matrix

    @Test
    void queuedKeepsPendingWithoutAnyWrite() {
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.QUEUED);

        reaper.reap();

        assertEquals(DeviceCommandStatus.PENDING, row.getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    @Test
    void tbSentStaysPendingObservationState() {
        // TB SENT = gateway sent, device not confirmed — NOT our SENT: the row
        // must not gain sent_at nor start the ACK window (plan Task 6 ruling).
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.SENT);

        reaper.reap();

        assertEquals(DeviceCommandStatus.PENDING, row.getStatus());
        assertNull(row.getSentAt());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    @Test
    void deliveredBecomesSentWithSentAt() {
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.DELIVERED);

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        assertEquals(NOW, row.getSentAt());
        verify(commandRepository).save(row);
    }

    @Test
    void successfulAlsoBecomesSent() {
        // Oneway never produces SUCCESSFUL; the runbook §4 pre-ruling "按 SENT
        // 处理" is the only liveness-safe reading (skip would strand the row
        // PENDING forever).
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.SUCCESSFUL);

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        assertEquals(NOW, row.getSentAt());
    }

    @Test
    void queueFailedFailsWithReason() {
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.FAILED);

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, row.getStatus());
        assertEquals("tb rpc failed", row.getFailureReason());
    }

    @Test
    void queueTimeoutFailsWithReason() {
        // Task 6 ruling: TB TIMEOUT (retry budget exhausted) → FAILED, not
        // EXPIRED (supersedes the runbook §4 sketch grouping).
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.TIMEOUT);

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, row.getStatus());
        assertEquals("tb rpc timeout", row.getFailureReason());
    }

    @Test
    void expiredBecomesTerminalExpired() {
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.EXPIRED);

        reaper.reap();

        assertEquals(DeviceCommandStatus.EXPIRED, row.getStatus());
        assertNull(row.getFailureReason());
    }

    @Test
    void tbDeletedFailsWithReason() {
        // DELETED = entry removed outside this scan (cancel/supersede crash
        // window or purge) — conservative terminal FAILED with audit reason
        // (plan Task 6 ruling; the Reaper cannot distinguish the deleter).
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.DELETED);

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, row.getStatus());
        assertEquals("tb rpc deleted", row.getFailureReason());
    }

    @Test
    void tbNotFoundFailsWithReason() {
        // getStatus NOT_FOUND (TB 404: expired-then-purged / supersede crash
        // window) → FAILED("tb rpc not found") — plan Task 6 ruling for the
        // gap the plan never defined.
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.NOT_FOUND);

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, row.getStatus());
        assertEquals("tb rpc not found", row.getFailureReason());
    }

    @Test
    void unmappedNullStatusSkipsRowWithoutWrite() {
        // Defensive shape of the "unknown enum value" ruling: an unmapped
        // value must skip the row + WARN, never misjudge (the switch default
        // shares this same skip path for future QueueStatus additions — the
        // closed Java enum cannot be extended in a test).
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(null);

        reaper.reap();

        assertEquals(DeviceCommandStatus.PENDING, row.getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    // ------------------------------------------------- UNACK window judge

    @Test
    void sentRowNeverQueriesTheQueue() {
        // SENT rows are judged locally from sent_at — TB DELIVERED is the
        // last oneway state, no TB call needed (plan Task 6 wording).
        givenInFlight(sentRow(NOW.minusSeconds(999_999), 7200, reportPayloadJson(30)));

        reaper.reap();

        verify(queuePort, never()).getStatus(any());
    }

    @Test
    void unackedExactlyAtWindowBoundaryStaysSent() {
        // snapshot 7200 dominates idle 1800: window = 2×7200 = 14400.
        // Strictly-after ruling: now == deadline → still SENT.
        givenInFlight(sentRow(NOW.minusSeconds(14_400), 7200, reportPayloadJson(30)));

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, rowAt(0).getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    @Test
    void unackedOneSecondPastWindowBecomesUnacked() {
        givenInFlight(sentRow(NOW.minusSeconds(14_401), 7200, reportPayloadJson(30)));

        reaper.reap();

        // B1: the transition is the CAS UPDATE itself — the in-memory row is
        // a detached snapshot and is NOT mutated by the Reaper anymore.
        verify(commandRepository).casTransitionToUnacked(eq(rowAt(0).getId()), any(Instant.class));
        verify(commandRepository, never()).save(rowAt(0));
    }

    @Test
    void floorTermDominatesTheMax() {
        // expected 60 s, idle 600 s, floor 1800 s → window = 2×1800 = 3600.
        givenInFlight(sentRow(NOW.minusSeconds(3_600), 60, reportPayloadJson(10)));

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, inFlightRows.get(0).getStatus());
    }

    @Test
    void floorTermDominatesOneSecondPastBecomesUnacked() {
        givenInFlight(sentRow(NOW.minusSeconds(3_601), 60, reportPayloadJson(10)));

        reaper.reap();

        verify(commandRepository).casTransitionToUnacked(eq(inFlightRows.get(0).getId()), any(Instant.class));
    }

    @Test
    void idleTermDominatesTheMax() {
        // expected 60 s, idle 1440 min = 86400 s → window = 2×86400 = 172800.
        givenInFlight(sentRow(NOW.minusSeconds(172_800), 60, reportPayloadJson(1440)));

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, inFlightRows.get(0).getStatus());
    }

    @Test
    void idleTermDominatesOneSecondPastBecomesUnacked() {
        givenInFlight(sentRow(NOW.minusSeconds(172_801), 60, reportPayloadJson(1440)));

        reaper.reap();

        verify(commandRepository).casTransitionToUnacked(eq(inFlightRows.get(0).getId()), any(Instant.class));
    }

    @Test
    void snapshotTermDominatesTheMax() {
        // expected 7200 s dominates idle 1800 s and floor 1800 s.
        givenInFlight(sentRow(NOW.minusSeconds(14_400), 7200, reportPayloadJson(30)));

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, inFlightRows.get(0).getStatus());
    }

    @Test
    void timeSyncRowHasNoConfiguredTerm() {
        // setTimeSync payload "{}": no idle term → window = 2×max(snapshot, floor)
        // = 2×1800 = 3600 (snapshot 60 does not lift it).
        DeviceCommand row = baseRow("setTimeSync", "{}");
        row.setStatus(DeviceCommandStatus.SENT);
        row.setSentAt(NOW.minusSeconds(3_600));
        row.setExpectedIntervalAtCreation(60L);
        givenInFlight(row);

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
    }

    @Test
    void timeSyncRowOneSecondPastWindowBecomesUnacked() {
        DeviceCommand row = baseRow("setTimeSync", "{}");
        row.setStatus(DeviceCommandStatus.SENT);
        row.setSentAt(NOW.minusSeconds(3_601));
        row.setExpectedIntervalAtCreation(60L);
        givenInFlight(row);

        reaper.reap();

        verify(commandRepository).casTransitionToUnacked(eq(row.getId()), any(Instant.class));
    }

    @Test
    void unackedJudgmentStandsDownWhenMatcherAckedMidScan() {
        // B1 race: the AckMatcher transitions the row to ACKED while this
        // scan is in flight — the CAS returns 0 and the Reaper must neither
        // save the stale snapshot nor count the transition.
        DeviceCommand row = sentRow(NOW.minusSeconds(14_401), 7200, reportPayloadJson(30));
        row.setId(103L);
        givenInFlight(row);
        when(commandRepository.casTransitionToUnacked(anyLong(), any(Instant.class))).thenReturn(0);

        reaper.reap();

        verify(commandRepository).casTransitionToUnacked(eq(103L), any(Instant.class));
        verify(commandRepository, never()).save(row);
        assertEquals(DeviceCommandStatus.SENT, row.getStatus()); // stale snapshot untouched
    }

    @Test
    void reconcileRewritesDriftedExpectedInterval() {
        // B2: ACKED setReportConfig row whose device column drifted (crash
        // between the matcher CAS and the column write-back) gets re-written.
        DeviceCommand acked = sentRow(NOW.minusSeconds(90_000), 7200, reportPayloadJson(30));
        acked.setStatus(DeviceCommandStatus.ACKED);
        givenInFlight();
        when(commandRepository.findByStatusAndCommand(DeviceCommandStatus.ACKED, "setReportConfig"))
                .thenReturn(List.of(acked));
        RegisteredDevice device = device(CAPS);
        device.setExpectedReportIntervalSeconds(3600); // drifted from 30×60

        reaper.reap();

        verify(deviceRepository).updateExpectedReportIntervalSeconds(DEVICE_ID, 1800);
    }

    @Test
    void reconcileSkipsMatchingValueAndUntrustworthyPayload() {
        DeviceCommand matching = sentRow(NOW.minusSeconds(90_000), 7200, reportPayloadJson(30));
        matching.setStatus(DeviceCommandStatus.ACKED);
        DeviceCommand drifted = sentRow(NOW.minusSeconds(90_001), 7200, "{\"runMode\":0}"); // idle missing
        drifted.setStatus(DeviceCommandStatus.ACKED);
        givenInFlight();
        when(commandRepository.findByStatusAndCommand(DeviceCommandStatus.ACKED, "setReportConfig"))
                .thenReturn(List.of(matching, drifted));
        RegisteredDevice device = device(CAPS);
        device.setExpectedReportIntervalSeconds(1800); // already correct for `matching`
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.of(device)); // reconcile reads via findById

        reaper.reap();

        verify(deviceRepository, never()).updateExpectedReportIntervalSeconds(anyLong(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void reconcileUsesOnlyTheNewestAckedRowPerDevice() {
        // 2026-12-01: two acknowledged interval commands with different
        // values on one device. The device column already matches the NEWEST
        // one, so nothing may be written — checking every ACKED row (the old
        // behaviour) rewrote the column back and forth every round. Both
        // query orders must behave the same.
        DeviceCommand older = ackedReportRow(283L, NOW.minusSeconds(90), reportPayloadJson(20));
        DeviceCommand newer = ackedReportRow(284L, NOW.minusSeconds(60), reportPayloadJson(30));
        RegisteredDevice device = device(CAPS);
        device.setExpectedReportIntervalSeconds(1800);
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.of(device));
        updatesApplyTo(device);
        givenInFlight();
        for (List<DeviceCommand> order : List.of(List.of(older, newer), List.of(newer, older))) {
            when(commandRepository.findByStatusAndCommand(DeviceCommandStatus.ACKED, "setReportConfig"))
                    .thenReturn(order);

            reaper.reap();
        }

        verify(deviceRepository, never()).updateExpectedReportIntervalSeconds(anyLong(), org.mockito.ArgumentMatchers.anyInt());
        assertEquals(1800, device.getExpectedReportIntervalSeconds());
    }

    @Test
    void reconcileRewritesAStaleColumnToTheNewestAckedValueOnly() {
        // The column sits on the OLDER value (dev 2026-12-01: the device
        // column said 600 s while the newest acknowledged command was 30
        // min): exactly one write, to the newest value — never back to the
        // older one, whatever order the rows come in.
        DeviceCommand older = ackedReportRow(285L, NOW.minusSeconds(15_000), reportPayloadJson(10));
        DeviceCommand newer = ackedReportRow(288L, NOW.minusSeconds(60), reportPayloadJson(30));
        RegisteredDevice device = device(CAPS);
        device.setExpectedReportIntervalSeconds(600);
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.of(device));
        updatesApplyTo(device);
        givenInFlight();
        when(commandRepository.findByStatusAndCommand(DeviceCommandStatus.ACKED, "setReportConfig"))
                .thenReturn(List.of(newer, older)); // the order that used to let the stale value win

        reaper.reap();

        verify(deviceRepository).updateExpectedReportIntervalSeconds(DEVICE_ID, 1800);
        verify(deviceRepository, never()).updateExpectedReportIntervalSeconds(DEVICE_ID, 600);
        verify(deviceRepository, org.mockito.Mockito.times(1))
                .updateExpectedReportIntervalSeconds(anyLong(), org.mockito.ArgumentMatchers.anyInt());
        assertEquals(1800, device.getExpectedReportIntervalSeconds());
    }

    @Test
    void reconcileJudgesEachDeviceAgainstItsOwnNewestRow() {
        DeviceCommand deviceANewest = ackedReportRow(290L, NOW.minusSeconds(60), reportPayloadJson(10));
        DeviceCommand deviceBOlder = ackedReportRow(291L, NOW.minusSeconds(90), reportPayloadJson(10));
        deviceBOlder.setDeviceId(8L);
        DeviceCommand deviceBNewest = ackedReportRow(292L, NOW.minusSeconds(30), reportPayloadJson(30));
        deviceBNewest.setDeviceId(8L);
        RegisteredDevice deviceA = device(CAPS);
        deviceA.setExpectedReportIntervalSeconds(1800); // stale: newest acknowledged row says 10 min
        RegisteredDevice deviceB = device(CAPS);
        deviceB.setId(8L);
        deviceB.setExpectedReportIntervalSeconds(600); // stale: newest acknowledged row says 30 min
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.of(deviceA));
        when(deviceRepository.findById(8L)).thenReturn(Optional.of(deviceB));
        updatesApplyTo(deviceA, deviceB);
        givenInFlight();
        when(commandRepository.findByStatusAndCommand(DeviceCommandStatus.ACKED, "setReportConfig"))
                .thenReturn(List.of(deviceANewest, deviceBNewest, deviceBOlder));

        reaper.reap();

        verify(deviceRepository).updateExpectedReportIntervalSeconds(DEVICE_ID, 600);
        verify(deviceRepository).updateExpectedReportIntervalSeconds(8L, 1800);
        verify(deviceRepository, org.mockito.Mockito.times(2))
                .updateExpectedReportIntervalSeconds(anyLong(), org.mockito.ArgumentMatchers.anyInt());
        assertEquals(600, deviceA.getExpectedReportIntervalSeconds());
        assertEquals(1800, deviceB.getExpectedReportIntervalSeconds());
    }

    /** An ACKED setReportConfig row acknowledged at the given instant. */
    private DeviceCommand ackedReportRow(long id, Instant ackedAt, String payload) {
        DeviceCommand row = sentRow(ackedAt.minusSeconds(30), 7200, payload);
        row.setId(id);
        row.setStatus(DeviceCommandStatus.ACKED);
        row.setAckedAt(ackedAt);
        return row;
    }

    /**
     * Makes the mocked column-level update land on the device object the
     * repository returns, as the real UPDATE lands on the row — without it a
     * row-by-row reconcile cannot see its own previous write.
     */
    private void updatesApplyTo(RegisteredDevice... devices) {
        when(deviceRepository.updateExpectedReportIntervalSeconds(anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(inv -> {
                    long id = inv.getArgument(0);
                    int seconds = inv.getArgument(1);
                    for (RegisteredDevice updated : devices) {
                        if (updated.getId() == id) {
                            updated.setExpectedReportIntervalSeconds(seconds);
                        }
                    }
                    return 1;
                });
    }

    @Test
    void unparsablePayloadSkipsJudgmentWithoutMisjudge() {
        // "解析失败→跳过+WARN，不误判": the row stays SENT untouched.
        DeviceCommand row = sentRow(NOW.minusSeconds(999_999), 7200, "not-json{");
        givenInFlight(row);

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    @Test
    void missingIdleFieldSkipsJudgment() {
        DeviceCommand row = sentRow(NOW.minusSeconds(999_999), 7200, "{\"runMode\":1}");
        givenInFlight(row);

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    @Test
    void outOfRangeIdleSkipsJudgment() {
        // create() can only persist 10..1440 (the record constructor rejects
        // 5 outright — hence raw JSON here, not reportPayloadJson); anything
        // else = data drift — skip instead of shrinking the window.
        DeviceCommand row = sentRow(NOW.minusSeconds(999_999), 60,
                "{\"runMode\":1,\"idleReportIntervalMinutes\":5,"
                        + "\"slots\":[{\"start\":\"06:00\",\"end\":\"20:00\",\"intervalMinutes\":30}]}");
        givenInFlight(row);

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    @Test
    void unknownCommandTypeSkipsJudgment() {
        DeviceCommand row = sentRow(NOW.minusSeconds(999_999), 60, "{}");
        row.setCommand("futureCommand");
        givenInFlight(row);

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    @Test
    void sentRowWithoutSentAtSkipsJudgment() {
        // Defensive: SENT implies sent_at; a null must not NPE the round.
        DeviceCommand row = sentRow(null, 7200, reportPayloadJson(30));
        givenInFlight(row);

        reaper.reap();

        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    // ------------------------------------------------------- zombie sweep

    @Test
    void zombieCutoffIsNowMinusTwoMinutes() {
        givenInFlight();

        reaper.reap();

        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        verify(commandRepository).findByStatusAndTbRpcIdIsNullAndCreatedAtBefore(
                eq(DeviceCommandStatus.PENDING), cutoff.capture());
        assertEquals(NOW.minus(Duration.ofMinutes(2)), cutoff.getValue());
    }

    @Test
    void zombieReportConfigRequeuedWithOriginalSeqAndResetTtl() throws Exception {
        DeviceCommand zombie = baseRow("setReportConfig", reportPayloadJson(30));
        zombie.setStatus(DeviceCommandStatus.PENDING);
        zombie.setTbRpcId(null); // the defining zombie trait
        zombie.setCreatedAt(NOW.minusSeconds(121));
        givenInFlight(zombie); // the zombie is also in the PENDING scan (skipped there)
        givenZombies(zombie);
        when(queuePort.submit(any(Submission.class))).thenReturn(RPC_B);

        reaper.reap();

        assertEquals(RPC_B, zombie.getTbRpcId());
        assertEquals(DeviceCommandStatus.PENDING, zombie.getStatus());
        ArgumentCaptor<Submission> captor = ArgumentCaptor.forClass(Submission.class);
        verify(queuePort).submit(captor.capture());
        Submission submission = captor.getValue();
        assertEquals("RawDownlink", submission.method());
        assertFalse(submission.params().has("fPort"));
        assertFalse(submission.params().has("confirmed"));
        ReportConfigPayload payload = new ReportConfigPayload(1, 30,
                List.of(new ReportConfigPayload.Slot("06:00", "20:00", 30)));
        String expectedHex = HexFormat.of().withUpperCase()
                .formatHex(encoder.encodeSetReportConfig(42, payload));
        assertEquals(expectedHex, submission.params().path("payload").asText());
        assertEquals("42", submission.additionalInfo().path("correlationId").asText());
        // TTL semantics reset: now + the 24 h default (original ttl unpersisted).
        assertEquals(NOW.plusSeconds(86_400).toEpochMilli(), submission.expirationTimeMs());
        verify(commandRepository).save(zombie);
    }

    @Test
    void zombieTimeSyncRequeuedWithFreshServerTime() {
        DeviceCommand zombie = baseRow("setTimeSync", "{}");
        zombie.setStatus(DeviceCommandStatus.PENDING);
        zombie.setTbRpcId(null);
        zombie.setCorrelationId("7");
        zombie.setCreatedAt(NOW.minusSeconds(121));
        givenZombies(zombie);
        when(queuePort.submit(any(Submission.class))).thenReturn(RPC_B);

        reaper.reap();

        assertEquals(RPC_B, zombie.getTbRpcId());
        assertEquals(DeviceCommandStatus.PENDING, zombie.getStatus());
        ArgumentCaptor<Submission> captor = ArgumentCaptor.forClass(Submission.class);
        verify(queuePort).submit(captor.capture());
        String expectedHex = HexFormat.of().withUpperCase()
                .formatHex(encoder.encodeSetTimeSync(7));
        assertEquals(expectedHex, captor.getValue().params().path("payload").asText());
        assertEquals("7", captor.getValue().additionalInfo().path("correlationId").asText());
    }

    @Test
    void zombieSubmitFailureMarksFailedOnceAndForAll() {
        // "port 异常→FAILED(failure_reason) 不重试第二次": one shot, terminal.
        DeviceCommand zombie = baseRow("setTimeSync", "{}");
        zombie.setStatus(DeviceCommandStatus.PENDING);
        zombie.setTbRpcId(null);
        zombie.setCreatedAt(NOW.minusSeconds(121));
        givenZombies(zombie);
        when(queuePort.submit(any(Submission.class))).thenThrow(new IllegalStateException("connect timeout"));

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, zombie.getStatus());
        assertTrue(zombie.getFailureReason().startsWith("zombie requeue failed:"));
        assertNull(zombie.getTbRpcId());
        verify(commandRepository).save(zombie);
        // Task 10 review fix: the inline FAILED fires the COMMAND_TERMINAL
        // alarm exactly like the toFailed verdicts (spec §5.6 event matrix).
        ArgumentCaptor<DeviceCommand> alarmed = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(alarmEventPublisher).onCommandTerminal(alarmed.capture());
        assertEquals(DeviceCommandStatus.FAILED, alarmed.getValue().getStatus());
        assertTrue(alarmed.getValue().getFailureReason().startsWith("zombie requeue failed:"));
    }

    @Test
    void zombieDeviceMissingMarksFailed() {
        DeviceCommand zombie = baseRow("setTimeSync", "{}");
        zombie.setStatus(DeviceCommandStatus.PENDING);
        zombie.setTbRpcId(null);
        zombie.setCreatedAt(NOW.minusSeconds(121));
        givenZombies(zombie);
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.empty());

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, zombie.getStatus());
        assertTrue(zombie.getFailureReason().contains("not found"));
        verify(queuePort, never()).submit(any(Submission.class));
    }

    @Test
    void zombieUnparsablePayloadMarksFailed() {
        DeviceCommand zombie = baseRow("setReportConfig", "not-json{");
        zombie.setStatus(DeviceCommandStatus.PENDING);
        zombie.setTbRpcId(null);
        zombie.setCreatedAt(NOW.minusSeconds(121));
        givenZombies(zombie);

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, zombie.getStatus());
        assertTrue(zombie.getFailureReason().startsWith("zombie requeue failed:"));
        verify(queuePort, never()).submit(any(Submission.class));
    }

    @Test
    void zombieUnknownCommandMarksFailed() {
        DeviceCommand zombie = baseRow("bogusCommand", "{}");
        zombie.setStatus(DeviceCommandStatus.PENDING);
        zombie.setTbRpcId(null);
        zombie.setCreatedAt(NOW.minusSeconds(121));
        givenZombies(zombie);

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, zombie.getStatus());
        assertTrue(zombie.getFailureReason().contains("unknown command"));
    }

    @Test
    void zombieRequeueSendsPayloadOnlyIgnoringCapabilitiesFPort() {
        DeviceCommand zombie = baseRow("setTimeSync", "{}");
        zombie.setStatus(DeviceCommandStatus.PENDING);
        zombie.setTbRpcId(null);
        zombie.setCreatedAt(NOW.minusSeconds(121));
        givenZombies(zombie);
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.of(device(CAPS_NO_FPORT)));
        when(queuePort.submit(any(Submission.class))).thenReturn(RPC_B);

        reaper.reap();

        ArgumentCaptor<Submission> captor = ArgumentCaptor.forClass(Submission.class);
        verify(queuePort).submit(captor.capture());
        // M0 rule-chain v31 contract: fPort/confirmed are hardcoded by the
        // rule chain — capabilities.fPort is informational and never sent.
        assertFalse(captor.getValue().params().has("fPort"));
        assertFalse(captor.getValue().params().has("confirmed"));
        assertTrue(captor.getValue().params().path("payload").asText().startsWith("686B74"));
    }

    @Test
    void youngZombieInsideGraceIsNotSwept() {
        // The repo finder owns the cutoff; the Reaper must PASS exactly
        // now-2min and never touch younger rows itself.
        DeviceCommand young = baseRow("setTimeSync", "{}");
        young.setStatus(DeviceCommandStatus.PENDING);
        young.setTbRpcId(null);
        young.setCreatedAt(NOW.minusSeconds(30));
        givenInFlight(young); // PENDING scan sees it; sync skips (null rpc id)

        reaper.reap();

        verify(queuePort, never()).submit(any(Submission.class));
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    // --------------------------------------- degradation and isolation

    @Test
    void queueTransportFailureLeavesEveryRowUntouched() {
        // Acceptance §9.11: TB API 故障 → 不同步不误判; reap() must not throw.
        DeviceCommand a = pendingRow(RPC_A);
        DeviceCommand b = pendingRow(RPC_B);
        givenInFlight(a, b);
        when(queuePort.getStatus(RPC_A)).thenThrow(new IllegalStateException("connect timeout"));
        when(queuePort.getStatus(RPC_B)).thenThrow(new IllegalStateException("connect timeout"));

        reaper.reap();

        assertEquals(DeviceCommandStatus.PENDING, a.getStatus());
        assertEquals(DeviceCommandStatus.PENDING, b.getStatus());
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    @Test
    void singleRowFailureDoesNotKillTheRound() {
        DeviceCommand broken = pendingRow(RPC_A);
        DeviceCommand healthy = pendingRow(RPC_B);
        givenInFlight(broken, healthy);
        when(queuePort.getStatus(RPC_A)).thenThrow(new IllegalStateException("boom"));
        when(queuePort.getStatus(RPC_B)).thenReturn(QueueStatus.DELIVERED);

        reaper.reap();

        assertEquals(DeviceCommandStatus.PENDING, broken.getStatus());
        assertEquals(DeviceCommandStatus.SENT, healthy.getStatus());
        verify(commandRepository, times(1)).save(healthy);
        verify(commandRepository, times(1)).save(any(DeviceCommand.class)); // only the healthy row
    }

    // ------------------------------------------------------- enabled gate

    @Test
    void disabledSwitchMeansZeroScanning() {
        properties.getReaper().setEnabled(false);

        reaper.reap();

        verifyNoInteractions(commandRepository, deviceRepository, queuePort, silenceMonitor);
        assertNull(meterRegistry.find("devicehub.reaper.scan").timer(),
                "no enabled round → the timer is never even registered");
    }

    @Test
    void pendingRowWithNullRpcIdIsNeverQueried() {
        DeviceCommand row = baseRow("setReportConfig", reportPayloadJson(30));
        row.setStatus(DeviceCommandStatus.PENDING);
        row.setTbRpcId(null);
        givenInFlight(row);

        reaper.reap();

        verifyNoInteractions(queuePort);
        verify(commandRepository, never()).save(any(DeviceCommand.class));
    }

    // ---------------------------------------------- alarm wiring (task 10)

    /**
     * Plan Task 10 wiring: every toFailed verdict (here "tb rpc failed"; the
     * TIMEOUT/DELETED/NOT_FOUND paths share the same transition method) fires
     * one COMMAND_TERMINAL alarm with the already-FAILED row.
     */
    @Test
    void failedTransitionFiresCommandTerminalAlarm() {
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.FAILED);

        reaper.reap();

        assertEquals(DeviceCommandStatus.FAILED, row.getStatus());
        ArgumentCaptor<DeviceCommand> alarmed = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(alarmEventPublisher).onCommandTerminal(alarmed.capture());
        assertEquals(DeviceCommandStatus.FAILED, alarmed.getValue().getStatus());
    }

    /** Plan Task 10 wiring: the EXPIRED transition fires the alarm likewise. */
    @Test
    void expiredTransitionFiresCommandTerminalAlarm() {
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.EXPIRED);

        reaper.reap();

        assertEquals(DeviceCommandStatus.EXPIRED, row.getStatus());
        ArgumentCaptor<DeviceCommand> alarmed = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(alarmEventPublisher).onCommandTerminal(alarmed.capture());
        assertEquals(DeviceCommandStatus.EXPIRED, alarmed.getValue().getStatus());
    }

    /**
     * UNACKED is "outcome unknown", not a failure (spec §5.1) — spec §5.6:
     * no alarm event, no NOTIFY_REQUEST. Same for the SENT observation
     * transition (non-terminal).
     */
    @Test
    void unackedAndSentTransitionsDoNotFireAlarms() {
        // snapshot 7200 dominates idle 1800: window = 2×7200 = 14400 — one row
        // one second past it (UNACKED), one row well inside it (stays SENT;
        // the Reaper never queries the queue for SENT rows).
        DeviceCommand unacked = sentRow(NOW.minusSeconds(14_401), 7200, reportPayloadJson(30));
        DeviceCommand sent = sentRow(NOW.minusSeconds(60), 7200, reportPayloadJson(30));
        unacked.setId(101L);
        sent.setId(102L);
        givenInFlight(unacked, sent);

        reaper.reap();

        verify(commandRepository).casTransitionToUnacked(eq(unacked.getId()), any(Instant.class));
        verify(commandRepository, never()).casTransitionToUnacked(eq(sent.getId()), any(Instant.class));
        // C3: the retry sweep runs every round; the assertion is "no command
        // alarm produced", not "the publisher mock untouched".
        verify(alarmEventPublisher).retryPending();
        verify(alarmEventPublisher, never()).onCommandTerminal(any(DeviceCommand.class));
    }

    // --------------------------------------- task 11 mounts (silence+metrics)

    /**
     * Plan Task 11 ruling 1: the silence sweep rides the END of every enabled
     * round, after the command steps (the sync/zombie work above already ran
     * — this test pins the call itself; sweep ordering is enforced by the
     * scanRound body structure).
     */
    @Test
    void everyEnabledRoundEndsWithTheSilenceSweep() {
        givenInFlight();

        reaper.reap();

        verify(silenceMonitor).scan();
        assertEquals(1L, meterRegistry.get("devicehub.reaper.scan").timer().count(),
                "one timer sample per enabled round");
    }

    /** Red line: a broken silence sweep must not break the command scan. */
    @Test
    void silenceSweepFailureDoesNotBreakTheRound() {
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.DELIVERED);
        doThrow(new IllegalStateException("db down")).when(silenceMonitor).scan();

        assertDoesNotThrow(() -> reaper.reap());

        // The command work BEFORE the sweep completed as usual.
        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        verify(silenceMonitor).scan();
    }

    /** Transition counter wiring: FAILED lands exactly one status-tagged increment. */
    @Test
    void failedTransitionIncrementsTheStatusCounter() {
        DeviceCommand row = pendingRow(RPC_A);
        givenInFlight(row);
        when(queuePort.getStatus(RPC_A)).thenReturn(QueueStatus.FAILED);

        reaper.reap();

        assertEquals(1.0, meterRegistry.get("devicehub.commands.transition")
                .tag("status", "FAILED").counter().count());
        // Micrometer registers lazily — assert the untouched series via the
        // creating accessor (0.0), not the strict finder (would throw).
        assertEquals(0.0, meterRegistry.counter("devicehub.commands.transition",
                "status", "SENT").count(), "only the transitioned status counts");
    }

    /** Zombie-requeue keeps PENDING (not a transition) — the counter stays flat. */
    @Test
    void zombieRequeueIsNotCountedAsATransition() throws Exception {
        DeviceCommand zombie = baseRow("setTimeSync", "{}");
        zombie.setStatus(DeviceCommandStatus.PENDING);
        zombie.setTbRpcId(null);
        zombie.setCorrelationId("7");
        zombie.setCreatedAt(NOW.minusSeconds(121));
        givenZombies(zombie);
        when(queuePort.submit(any(Submission.class))).thenReturn(RPC_B);

        reaper.reap();

        assertEquals(RPC_B, zombie.getTbRpcId());
        assertEquals(0.0, meterRegistry.counter("devicehub.commands.transition",
                "status", "PENDING").count(), "a requeue keeps PENDING — no transition to count");
    }
}

package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hkt.devicehub.application.alarm.AlarmEventPublisher;
import com.hkt.devicehub.application.command.CommandException.Code;
import com.hkt.devicehub.application.command.DownlinkQueuePort.CancelResult;
import com.hkt.devicehub.application.command.DownlinkQueuePort.Submission;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import com.hkt.devicehub.domain.model.DeviceProject;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.repository.DeviceCommandRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Mock full-path coverage of the command orchestration (plan Task 4): the
 * X-Project guard verdicts, capability/whitelist/payload/ttl rejections, the
 * supersede verdict matrix (including the ALREADY_DELIVERED/FAILED
 * don't-block rulings), the durable-before-enqueue persistence details
 * (interval snapshot, audit seq), the enqueue-failure FAILED+503 ruling, the
 * cancel verdict matrix and the pagination normalization (default 20, cap
 * 100, raw offset) — for the per-device list and, since plan Task 9
 * (2026-11-22 option-A ruling), the global {@code listAll} supervision list
 * (guard verdicts, deviceId-as-pure-filter, status-finder routing,
 * pagination semantics).
 */
class CommandServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-05T20:15:30Z");
    private static final UUID TB_ID = UUID.fromString("0e7a76e0-bae5-11f1-8ac2-9b57e1be74c1");
    private static final UUID RPC_ID = UUID.fromString("4b2c8a86-3bab-4a60-82f5-3b9faed45778");
    private static final long DEVICE_ID = 7L;
    private static final String CAPS =
            "{\"downlink\":true,\"deviceClass\":\"A\",\"fPort\":10,"
                    + "\"commands\":[\"setReportConfig\",\"setTimeSync\"]}";

    private RegisteredDeviceRepository deviceRepository;
    private DeviceCommandRepository commandRepository;
    private DownlinkQueuePort queuePort;
    private AlarmEventPublisher alarmEventPublisher;
    private CommandService service;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong idSequence = new AtomicLong(100);
    /** tb_rpc_id at each save call — proves insert-before-submit ordering. */
    private final List<UUID> tbRpcIdAtSave = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() {
        deviceRepository = mock(RegisteredDeviceRepository.class);
        commandRepository = mock(DeviceCommandRepository.class);
        queuePort = mock(DownlinkQueuePort.class);
        alarmEventPublisher = mock(AlarmEventPublisher.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        service = new CommandService(deviceRepository, commandRepository, queuePort,
                new DownlinkEncoder(clock), mapper, clock, alarmEventPublisher,
                new CommandMetrics(new SimpleMeterRegistry()));
        // Simulate IDENTITY id assignment so superseded_by assertions can pin
        // the generated new-command id, and snapshot tb_rpc_id at each save:
        // the service returns the SAME entity instance from every save, so
        // post-hoc field reads would miss the intermediate state.
        when(commandRepository.save(any(DeviceCommand.class))).thenAnswer(inv -> {
            DeviceCommand row = inv.getArgument(0);
            tbRpcIdAtSave.add(row.getTbRpcId());
            if (row.getId() == null) {
                row.setId(idSequence.incrementAndGet());
            }
            return row;
        });
        when(queuePort.submit(any(Submission.class))).thenReturn(RPC_ID);
    }

    private RegisteredDevice device() {
        RegisteredDevice device = new RegisteredDevice();
        device.setId(DEVICE_ID);
        device.setProject(DeviceProject.LIVESTOCK);
        device.setDevEui("001a0102ff000644");
        device.setTbDeviceId(TB_ID);
        device.setExpectedReportIntervalSeconds(7200);
        device.setCapabilities(CAPS);
        return device;
    }

    private void givenDevice(RegisteredDevice device) {
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(java.util.Optional.of(device));
    }

    private ObjectNode reportConfigPayload() {
        ObjectNode slot = mapper.createObjectNode();
        slot.put("start", "06:00");
        slot.put("end", "20:00");
        slot.put("intervalMinutes", 30);
        ObjectNode payload = mapper.createObjectNode();
        payload.put("runMode", 1);
        payload.put("idleReportIntervalMinutes", 30);
        payload.set("slots", mapper.createArrayNode().add(slot));
        return payload;
    }

    private DeviceCommand inFlightRow(DeviceCommandStatus status, UUID rpcId) {
        DeviceCommand row = new DeviceCommand();
        row.setId(1L);
        row.setDeviceId(DEVICE_ID);
        row.setCommand("setReportConfig");
        row.setStatus(status);
        row.setTbRpcId(rpcId);
        row.setExpectedIntervalAtCreation(7200L);
        return row;
    }

    // ---------------------------------------------------------------- guards

    @Test
    void missingProjectHeaderIsRejectedWith400BeforeAnythingElse() {
        CommandException e = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, " ", "setReportConfig", reportConfigPayload(), true, null, null));

        assertEquals(Code.MISSING_PROJECT_HEADER, e.getCode());
        assertEquals(400, e.getHttpStatus());
        verify(commandRepository, never()).save(any());
        verify(queuePort, never()).submit(any());
    }

    @Test
    void deviceGuardFailuresAllAnswerTheSameUniform404() {
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(java.util.Optional.empty());

        CommandException missing = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        RegisteredDevice foreign = device();
        foreign.setProject(DeviceProject.PARKING);
        givenDevice(foreign);
        CommandException mismatched = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        CommandException unknownProject = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "FARM", "setReportConfig", reportConfigPayload(), true, null, null));

        assertEquals(Code.DEVICE_NOT_FOUND, missing.getCode());
        assertEquals(Code.DEVICE_NOT_FOUND, mismatched.getCode());
        assertEquals(Code.DEVICE_NOT_FOUND, unknownProject.getCode());
        assertEquals(404, missing.getHttpStatus());
        // The non-leak property: existence, project mismatch and unknown
        // header value are indistinguishable in the response.
        assertEquals(missing.getMessage(), mismatched.getMessage());
        assertEquals(missing.getMessage(), unknownProject.getMessage());
        verify(queuePort, never()).submit(any());
    }

    @Test
    void downlinkFalseAndUnparseableCapsAreRejected422() {
        RegisteredDevice noDownlink = device();
        noDownlink.setCapabilities("{\"downlink\":false,\"commands\":[\"setReportConfig\"]}");
        givenDevice(noDownlink);
        CommandException notCapable = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        RegisteredDevice brokenCaps = device();
        brokenCaps.setCapabilities("not-json");
        givenDevice(brokenCaps);
        CommandException unparseable = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        RegisteredDevice missingCaps = device();
        missingCaps.setCapabilities("{}");
        givenDevice(missingCaps);
        CommandException emptyCaps = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        assertEquals(Code.DEVICE_NOT_DOWNLINK_CAPABLE, notCapable.getCode());
        assertEquals(Code.DEVICE_NOT_DOWNLINK_CAPABLE, unparseable.getCode());
        assertEquals(Code.DEVICE_NOT_DOWNLINK_CAPABLE, emptyCaps.getCode());
        assertEquals(422, notCapable.getHttpStatus());
        verify(queuePort, never()).submit(any());
    }

    @Test
    void deviceWithoutTbBindingIsRejected422() {
        RegisteredDevice unbound = device();
        unbound.setTbDeviceId(null);
        givenDevice(unbound);

        CommandException e = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        assertEquals(Code.DEVICE_NOT_DOWNLINK_CAPABLE, e.getCode());
        verify(queuePort, never()).submit(any());
    }

    @Test
    void commandOutsideWhitelistAndUnknownCommandNameAreRejected422() {
        RegisteredDevice narrow = device();
        narrow.setCapabilities("{\"downlink\":true,\"commands\":[\"setTimeSync\"]}");
        givenDevice(narrow);
        CommandException whitelisted = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        givenDevice(device());
        CommandException unknown = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "reboot", null, true, null, null));

        CommandException blank = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", " ", null, true, null, null));

        assertEquals(Code.COMMAND_NOT_SUPPORTED, whitelisted.getCode());
        assertEquals(Code.COMMAND_NOT_SUPPORTED, unknown.getCode());
        assertEquals(Code.COMMAND_NOT_SUPPORTED, blank.getCode());
        assertEquals(422, whitelisted.getHttpStatus());
        verify(queuePort, never()).submit(any());
    }

    @Test
    void payloadViolationsAreRejected422() {
        givenDevice(device());

        // unmappable payload shape (malformed bodies are a REST-layer concern)
        CommandException malformed = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", mapper.readTree("[]"), true, null, null));
        // schema violation: idle below the 10-minute platform floor
        CommandException schema = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig",
                        mapper.readTree("{\"runMode\":0,\"idleReportIntervalMinutes\":5}"), true, null, null));
        // platform supplement: runMode=0 must not carry slots
        CommandException slotsOnIdle = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig",
                        mapper.readTree("{\"runMode\":0,\"idleReportIntervalMinutes\":30,"
                                + "\"slots\":[{\"start\":\"06:00\",\"end\":\"20:00\",\"intervalMinutes\":30}]}"),
                        true, null, null));
        // missing payload for setReportConfig
        CommandException absent = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", null, true, null, null));
        // setTimeSync must be an empty object
        CommandException syncNonEmpty = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync",
                        mapper.readTree("{\"epochMs\":123}"), true, null, null));

        for (CommandException e : List.of(malformed, schema, slotsOnIdle, absent, syncNonEmpty)) {
            assertEquals(Code.PAYLOAD_INVALID, e.getCode(), e.getMessage());
            assertEquals(422, e.getHttpStatus());
        }
        verify(queuePort, never()).submit(any());
    }

    @Test
    void ttlOutOfRangeIsRejected422() {
        givenDevice(device());

        CommandException zero = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, 0, null));
        CommandException overCap = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, 604801, null));

        assertEquals(Code.PAYLOAD_INVALID, zero.getCode());
        assertEquals(Code.PAYLOAD_INVALID, overCap.getCode());
        verify(commandRepository, never()).save(any());
    }

    // ---------------------------------------------------------- create happy

    @Test
    void createPersistsSnapshotSeqAndCanonicalPayloadThenWritesBackRpcId() throws Exception {
        givenDevice(device());

        DeviceCommand created = service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig",
                reportConfigPayload(), true, null, null);

        ArgumentCaptor<DeviceCommand> saved = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commandRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        DeviceCommand inserted = saved.getAllValues().get(0);
        DeviceCommand writtenBack = saved.getAllValues().get(1);

        // v3.2 snapshot column: the device expected interval at creation time.
        assertEquals(7200L, inserted.getExpectedIntervalAtCreation());
        assertEquals(DeviceCommandStatus.PENDING, inserted.getStatus());
        assertEquals("setReportConfig", inserted.getCommand());
        // Audit seq starts at 0 and is stored as the decimal string.
        assertEquals("0", inserted.getCorrelationId());
        // Durable-before-enqueue: the insert save saw no rpc id yet; the
        // write-back save (after port.submit) carried it.
        assertNull(tbRpcIdAtSave.get(0));
        assertEquals(RPC_ID, tbRpcIdAtSave.get(1));
        // Canonical echo of the VALIDATED payload, not the raw input.
        assertEquals(
                "{\"runMode\":1,\"idleReportIntervalMinutes\":30,"
                        + "\"slots\":[{\"start\":\"06:00\",\"end\":\"20:00\",\"intervalMinutes\":30}]}",
                inserted.getPayload());

        ArgumentCaptor<Submission> submissions = ArgumentCaptor.forClass(Submission.class);
        verify(queuePort).submit(submissions.capture());
        Submission submission = submissions.getValue();
        assertEquals(TB_ID.toString(), submission.tbDeviceId());
        assertEquals("RawDownlink", submission.method());
        // M0 rule-chain v31 contract: the full frame rides in params.payload;
        // fPort/confirmed are hardcoded by the rule chain and never sent.
        // Golden frame for seq 0, runMode 1, idle 30, slot 06:00-20:00/30
        // (single slot replicated into slot 2 by the encoder).
        assertTrue(submission.params().toString()
                .contains("\"payload\":\"686B7401003901001E06001400001E06001400001E\""));
        assertTrue(submission.additionalInfo().toString().contains("\"correlationId\":\"0\""));
        // Default TTL 86400 → absolute epoch-ms expirationTime.
        assertEquals(NOW.toEpochMilli() + CommandService.DEFAULT_TTL_SECONDS * 1000L,
                submission.expirationTimeMs());

        assertEquals(RPC_ID, writtenBack.getTbRpcId());
        assertEquals(RPC_ID, created.getTbRpcId());
        assertEquals(DeviceCommandStatus.PENDING, created.getStatus());
    }

    @Test
    void setTimeSyncPersistsEmptyPayloadAndPassesExplicitTtlAsAbsoluteExpiration() throws Exception {
        givenDevice(device());

        DeviceCommand created = service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, 3600, null);

        ArgumentCaptor<DeviceCommand> saved = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commandRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        assertEquals("{}", saved.getAllValues().get(0).getPayload());
        assertEquals("0", saved.getAllValues().get(0).getCorrelationId());

        ArgumentCaptor<Submission> submissions = ArgumentCaptor.forClass(Submission.class);
        verify(queuePort).submit(submissions.capture());
        // Golden 0x80 frame for seq 0 at the pinned clock (2026-01-06 04:15:30 UTC+8).
        assertTrue(submissions.getValue().params().toString()
                .contains("\"payload\":\"686B740100801A0006040F1E\""));
        assertEquals(NOW.toEpochMilli() + 3600_000L, submissions.getValue().expirationTimeMs());
        assertEquals(RPC_ID, created.getTbRpcId());
    }

    @Test
    void auditSeqAdvancesAcrossCreatesAndStaysWithinOneByte() throws Exception {
        givenDevice(device());

        service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, null, null);
        service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, null, null);

        ArgumentCaptor<DeviceCommand> saved = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commandRepository, org.mockito.Mockito.times(4)).save(saved.capture());
        assertEquals("0", saved.getAllValues().get(0).getCorrelationId());
        assertEquals("1", saved.getAllValues().get(2).getCorrelationId());
    }

    // ------------------------------------------------------------- supersede

    @Test
    void supersedeMarksDeletedOldCommandWithNewCommandId() {
        givenDevice(device());
        DeviceCommand old = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findByDeviceIdAndCommandAndStatusIn(
                DEVICE_ID, "setReportConfig",
                List.of(DeviceCommandStatus.PENDING, DeviceCommandStatus.SENT)))
                .thenReturn(List.of(old));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.DELETED);

        service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null);

        verify(queuePort).cancel(RPC_ID);
        verify(queuePort).submit(any(Submission.class));
        assertEquals(DeviceCommandStatus.SUPERSEDED, old.getStatus());
        assertEquals(101L, old.getSupersededBy());
    }

    @Test
    void supersedeTreatsTbNotFoundAsSuperseded() {
        givenDevice(device());
        DeviceCommand old = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findByDeviceIdAndCommandAndStatusIn(anyLong(), any(), any()))
                .thenReturn(List.of(old));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.NOT_FOUND);

        service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null);

        assertEquals(DeviceCommandStatus.SUPERSEDED, old.getStatus());
        verify(queuePort).submit(any(Submission.class));
    }

    @Test
    void supersedeMarksSentOldCommandLocallyWithoutQueueCall() {
        givenDevice(device());
        DeviceCommand old = inFlightRow(DeviceCommandStatus.SENT, RPC_ID);
        when(commandRepository.findByDeviceIdAndCommandAndStatusIn(anyLong(), any(), any()))
                .thenReturn(List.of(old));

        service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null);

        // A SENT row's frame is already out — TB DELETE is record-only and
        // cannot un-send the delivery, so supersede marks locally (plan Task 4:
        // in-flight PENDING/SENT are both superseded).
        verify(queuePort, never()).cancel(any());
        assertEquals(DeviceCommandStatus.SUPERSEDED, old.getStatus());
        assertEquals(101L, old.getSupersededBy());
        verify(queuePort).submit(any(Submission.class));
    }

    @Test
    void supersedeKeepsDeliveredPendingOldCommandUntouchedAndStillSubmitsNew() {
        givenDevice(device());
        DeviceCommand old = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findByDeviceIdAndCommandAndStatusIn(anyLong(), any(), any()))
                .thenReturn(List.of(old));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.ALREADY_DELIVERED);

        // Must not throw: a delivered old command never blocks the fresh one.
        service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null);

        // The old row keeps its state (Reaper reconciles it from queue truth).
        assertEquals(DeviceCommandStatus.PENDING, old.getStatus());
        assertNull(old.getSupersededBy());
        verify(queuePort).submit(any(Submission.class));
    }

    @Test
    void supersedeQueueFailureLeavesOldRowAndStillSubmitsNew() {
        givenDevice(device());
        DeviceCommand old = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findByDeviceIdAndCommandAndStatusIn(anyLong(), any(), any()))
                .thenReturn(List.of(old));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.FAILED);

        service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null);

        assertEquals(DeviceCommandStatus.PENDING, old.getStatus());
        verify(queuePort).submit(any(Submission.class));
    }

    @Test
    void supersedeOfNeverEnqueuedRowSkipsQueueAndMarksLocally() {
        givenDevice(device());
        DeviceCommand zombie = inFlightRow(DeviceCommandStatus.PENDING, null);
        when(commandRepository.findByDeviceIdAndCommandAndStatusIn(anyLong(), any(), any()))
                .thenReturn(List.of(zombie));

        service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null);

        verify(queuePort, never()).cancel(any());
        assertEquals(DeviceCommandStatus.SUPERSEDED, zombie.getStatus());
        assertEquals(101L, zombie.getSupersededBy());
    }

    @Test
    void supersedeDisabledSkipsCancelAndLookup() {
        givenDevice(device());

        service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), false, null, null);

        verify(commandRepository, never()).findByDeviceIdAndCommandAndStatusIn(anyLong(), any(), any());
        verify(queuePort, never()).cancel(any());
        verify(queuePort).submit(any(Submission.class));
    }

    // ------------------------------------------------------ enqueue failure

    @Test
    void submitFailureMarksRowFailedAndAnswers503() {
        givenDevice(device());
        when(queuePort.submit(any(Submission.class)))
                .thenThrow(new IllegalStateException("connect timed out"));

        CommandException e = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        assertEquals(Code.COMMAND_QUEUE_UNAVAILABLE, e.getCode());
        assertEquals(503, e.getHttpStatus());

        ArgumentCaptor<DeviceCommand> saved = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commandRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        DeviceCommand failed = saved.getAllValues().get(1);
        assertEquals(DeviceCommandStatus.FAILED, failed.getStatus());
        assertTrue(failed.getFailureReason().contains("IllegalStateException"));
        assertTrue(failed.getFailureReason().contains("connect timed out"));
        assertTrue(failed.getFailureReason().length() <= 256);
        assertNull(failed.getTbRpcId());
    }

    /**
     * Plan Task 10 wiring: the enqueue-failure FAILED transition fires one
     * COMMAND_TERMINAL alarm event with the already-FAILED row (spec §5.6
     * event-source matrix; the publisher swallows its own failures, so this
     * call cannot influence the 503 flow).
     */
    @Test
    void submitFailureFiresCommandTerminalAlarmWithFailedRow() {
        givenDevice(device());
        when(queuePort.submit(any(Submission.class)))
                .thenThrow(new IllegalStateException("connect timed out"));

        assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null));

        ArgumentCaptor<DeviceCommand> alarmed = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(alarmEventPublisher).onCommandTerminal(alarmed.capture());
        assertEquals(DeviceCommandStatus.FAILED, alarmed.getValue().getStatus());
        assertEquals("setReportConfig", alarmed.getValue().getCommand());
        assertTrue(alarmed.getValue().getFailureReason().contains("connect timed out"));
    }

    /** Successful creates never touch the alarm pipeline (Task 10 wiring). */
    @Test
    void successfulCreateDoesNotPublishAlarm() {
        givenDevice(device());

        service.create(DEVICE_ID, "LIVESTOCK", "setReportConfig", reportConfigPayload(), true, null, null);

        verify(alarmEventPublisher, never()).onCommandTerminal(any(DeviceCommand.class));
    }

    // ---------------------------------------------------------------- cancel

    @Test
    void cancelOfAnyTerminalStateIsRejected409WithoutQueueCall() {
        givenDevice(device());
        for (DeviceCommandStatus terminal : List.of(
                DeviceCommandStatus.ACKED, DeviceCommandStatus.UNACKED, DeviceCommandStatus.FAILED,
                DeviceCommandStatus.EXPIRED, DeviceCommandStatus.CANCELLED, DeviceCommandStatus.SUPERSEDED)) {
            DeviceCommand row = inFlightRow(terminal, RPC_ID);
            when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));

            CommandException e = assertThrows(CommandException.class, () ->
                    service.cancel(1L, "LIVESTOCK", null), terminal.name());

            assertEquals(Code.COMMAND_TERMINAL, e.getCode(), terminal.name());
            assertEquals(409, e.getHttpStatus());
        }
        verify(queuePort, never()).cancel(any());
    }

    @Test
    void cancelDeletedBecomesCancelled() {
        givenDevice(device());
        DeviceCommand row = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.DELETED);

        DeviceCommand cancelled = service.cancel(1L, "LIVESTOCK", null);

        assertEquals(DeviceCommandStatus.CANCELLED, cancelled.getStatus());
    }

    @Test
    void cancelTbNotFoundIsAnIdempotentCancel() {
        givenDevice(device());
        DeviceCommand row = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.NOT_FOUND);

        DeviceCommand cancelled = service.cancel(1L, "LIVESTOCK", null);

        // Spec §5.1: the target is no longer in the queue — cancel semantics
        // are fulfilled; NOT_FOUND and DELETED land on the same CANCELLED.
        assertEquals(DeviceCommandStatus.CANCELLED, cancelled.getStatus());
    }

    @Test
    void cancelSentRowIsRejected409WithoutQueueCall() {
        givenDevice(device());
        DeviceCommand row = inFlightRow(DeviceCommandStatus.SENT, RPC_ID);
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));

        // spec §4 frozen contract: SENT = TB DELIVERED — the frame is already
        // out, the verdict is local and deterministic. No TB DELETE, no state
        // write (the Reaper drives the row to its natural terminal).
        CommandException e = assertThrows(CommandException.class, () -> service.cancel(1L, "LIVESTOCK", null));

        assertEquals(Code.COMMAND_ALREADY_DELIVERED, e.getCode());
        assertEquals(409, e.getHttpStatus());
        assertEquals(DeviceCommandStatus.SENT, row.getStatus());
        verify(queuePort, never()).cancel(any());
        verify(commandRepository, never()).save(any());
    }

    @Test
    void cancelAlreadyDeliveredIsRejected409AndRowUntouched() {
        givenDevice(device());
        DeviceCommand row = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.ALREADY_DELIVERED);

        CommandException e = assertThrows(CommandException.class, () -> service.cancel(1L, "LIVESTOCK", null));

        assertEquals(Code.COMMAND_ALREADY_DELIVERED, e.getCode());
        assertEquals(409, e.getHttpStatus());
        assertEquals(DeviceCommandStatus.PENDING, row.getStatus());
        verify(commandRepository, never()).save(any());
    }

    @Test
    void cancelQueueFailureAnswers503AndRowStaysUntouched() {
        givenDevice(device());
        DeviceCommand row = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.FAILED);

        CommandException e = assertThrows(CommandException.class, () -> service.cancel(1L, "LIVESTOCK", null));

        assertEquals(Code.COMMAND_QUEUE_UNAVAILABLE, e.getCode());
        assertEquals(503, e.getHttpStatus());
        // Unknown outcome — the state machine must not be written.
        assertEquals(DeviceCommandStatus.PENDING, row.getStatus());
        verify(commandRepository, never()).save(any());
    }

    @Test
    void cancelOfNeverEnqueuedRowCancelsLocally() {
        givenDevice(device());
        DeviceCommand row = inFlightRow(DeviceCommandStatus.PENDING, null);
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));

        DeviceCommand cancelled = service.cancel(1L, "LIVESTOCK", null);

        verify(queuePort, never()).cancel(any());
        assertEquals(DeviceCommandStatus.CANCELLED, cancelled.getStatus());
    }

    @Test
    void cancelGuardFailuresAnswerTheUniform404() {
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.empty());
        CommandException missing = assertThrows(CommandException.class,
                () -> service.cancel(1L, "LIVESTOCK", null));

        DeviceCommand row = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        row.setDeviceId(99L);
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));
        when(deviceRepository.findById(99L)).thenReturn(java.util.Optional.empty());
        CommandException orphan = assertThrows(CommandException.class,
                () -> service.cancel(1L, "LIVESTOCK", null));

        assertEquals(Code.DEVICE_NOT_FOUND, missing.getCode());
        assertEquals(Code.DEVICE_NOT_FOUND, orphan.getCode());
        assertEquals(missing.getMessage(), orphan.getMessage());
        verify(queuePort, never()).cancel(any());
    }

    // ----------------------------------------------------------------- query

    @Test
    void detailReturnsEntityOnGuardPassAndUniform404Otherwise() {
        givenDevice(device());
        DeviceCommand row = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));

        assertEquals(row, service.detail(1L, "LIVESTOCK"));

        CommandException e = assertThrows(CommandException.class,
                () -> service.detail(1L, "PARKING"));
        assertEquals(Code.DEVICE_NOT_FOUND, e.getCode());
    }

    @Test
    void listDefaultsTo20AndCapsAt100WithRawOffset() {
        givenDevice(device());
        when(commandRepository.findByDeviceIdOrderByCreatedAtDesc(anyLong(), any()))
                .thenReturn(Page.empty());

        service.list(DEVICE_ID, "LIVESTOCK", null, null, null);
        service.list(DEVICE_ID, "LIVESTOCK", null, 500, 35);
        service.list(DEVICE_ID, "LIVESTOCK", null, 0, null);

        ArgumentCaptor<Pageable> pageables = ArgumentCaptor.forClass(Pageable.class);
        verify(commandRepository, org.mockito.Mockito.times(3))
                .findByDeviceIdOrderByCreatedAtDesc(anyLong(), pageables.capture());
        Pageable defaulted = pageables.getAllValues().get(0);
        Pageable capped = pageables.getAllValues().get(1);
        Pageable degenerate = pageables.getAllValues().get(2);

        assertEquals(20, defaulted.getPageSize());
        assertEquals(0, defaulted.getOffset());
        assertEquals(100, capped.getPageSize());
        assertEquals(35, capped.getOffset());
        assertEquals(20, degenerate.getPageSize());
        // Newest first, always — the per-device list() path is JPQL, so the
        // pageable carries the stable sort (D1 tiebreaker included).
        assertEquals(org.springframework.data.domain.Sort.by(
                org.springframework.data.domain.Sort.Direction.DESC, "createdAt")
                .and(org.springframework.data.domain.Sort.by(
                        org.springframework.data.domain.Sort.Direction.DESC, "id")), defaulted.getSort());
    }

    @Test
    void listWithStatusFilterUsesFilteredFinder() {
        givenDevice(device());
        when(commandRepository.findByDeviceIdAndStatusInOrderByCreatedAtDesc(anyLong(), any(), any()))
                .thenReturn(Page.empty());

        service.list(DEVICE_ID, "LIVESTOCK",
                List.of(DeviceCommandStatus.PENDING, DeviceCommandStatus.SENT), null, null);

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(commandRepository).findByDeviceIdAndStatusInOrderByCreatedAtDesc(
                anyLong(), org.mockito.ArgumentMatchers.eq(
                        List.of(DeviceCommandStatus.PENDING, DeviceCommandStatus.SENT)),
                pageable.capture());
        assertEquals(20, pageable.getValue().getPageSize());
    }

    @Test
    void listGuardAppliesProjectFilter() {
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(java.util.Optional.empty());

        CommandException e = assertThrows(CommandException.class,
                () -> service.list(DEVICE_ID, "PARKING", Set.of(), 10, 0));

        assertEquals(Code.DEVICE_NOT_FOUND, e.getCode());
        verify(commandRepository, never()).findByDeviceIdOrderByCreatedAtDesc(anyLong(), any());
    }

    // ------------------------------------------- global list (Task 9, option A 2026-11-22)

    @Test
    void listAllRequiresProjectHeaderWith400BeforeAnyQuery() {
        CommandException e = assertThrows(CommandException.class,
                () -> service.listAll(null, null, null, Set.of(), null, null, null, null));

        assertEquals(Code.MISSING_PROJECT_HEADER, e.getCode());
        assertEquals(400, e.getHttpStatus());
        verify(commandRepository, never()).searchAll(any(), any(), any(), any(), any(), any());
        verify(commandRepository, never()).searchAllWithStatuses(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void listAllUnknownProjectValueAnswersTheUniform404() {
        CommandException e = assertThrows(CommandException.class,
                () -> service.listAll("UNKNOWN", null, null, Set.of(), null, null, null, null));

        assertEquals(Code.DEVICE_NOT_FOUND, e.getCode());
        assertEquals(404, e.getHttpStatus());
        verify(commandRepository, never()).searchAll(any(), any(), any(), any(), any(), any());
        verify(commandRepository, never()).searchAllWithStatuses(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void listAllTreatsDeviceIdAsPureFilterWithoutDeviceLookup() {
        when(commandRepository.searchAll(any(), any(), any(), any(), any(), any())).thenReturn(Page.empty());

        service.listAll("LIVESTOCK", 42L, "setTimeSync", null,
                Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-02T00:00:00Z"), null, null);

        // List-type filter semantics: no device existence check — a cross-
        // project or unknown deviceId is answered by the repository join as
        // an empty page, never a 404 and never an existence leak.
        verify(deviceRepository, never()).findById(anyLong());
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(commandRepository).searchAll(
                org.mockito.ArgumentMatchers.eq("LIVESTOCK"),
                org.mockito.ArgumentMatchers.eq(42L),
                org.mockito.ArgumentMatchers.eq("setTimeSync"),
                org.mockito.ArgumentMatchers.eq(Instant.parse("2026-01-01T00:00:00Z")),
                org.mockito.ArgumentMatchers.eq(Instant.parse("2026-01-02T00:00:00Z")),
                pageable.capture());
        assertEquals(20, pageable.getValue().getPageSize());
        assertEquals(0, pageable.getValue().getOffset());
        // native list path: UNSORTED pageable (Spring would append the
        // camelCase sort verbatim into native SQL); the SQL's own ORDER BY
        // (created_at DESC, id DESC) governs — asserted via the real DB in
        // the verification run (V-17).
        assertEquals(org.springframework.data.domain.Sort.unsorted(), pageable.getValue().getSort());
        verify(commandRepository, never()).searchAllWithStatuses(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void listAllStatusFilterRoutesToTheStatusFinder() {
        when(commandRepository.searchAllWithStatuses(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Page.empty());

        service.listAll("LIVESTOCK", null, null,
                List.of(DeviceCommandStatus.FAILED, DeviceCommandStatus.EXPIRED), null, null, 100, 0);

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(commandRepository).searchAllWithStatuses(
                org.mockito.ArgumentMatchers.eq("LIVESTOCK"),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq(List.of("FAILED", "EXPIRED")),
                pageable.capture());
        assertEquals(100, pageable.getValue().getPageSize());
        assertEquals(0, pageable.getValue().getOffset());
        verify(commandRepository, never()).searchAll(any(), any(), any(), any(), any(), any());
    }

    @Test
    void listAllEmptyStatusCollectionIsNoStatusFilter() {
        when(commandRepository.searchAll(any(), any(), any(), any(), any(), any())).thenReturn(Page.empty());

        service.listAll("LIVESTOCK", null, null, Set.of(), null, null, null, null);

        verify(commandRepository).searchAll(
                org.mockito.ArgumentMatchers.eq("LIVESTOCK"),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(),
                any(Pageable.class));
        verify(commandRepository, never()).searchAllWithStatuses(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void listAllPaginationMatchesListSemantics() {
        when(commandRepository.searchAll(any(), any(), any(), any(), any(), any())).thenReturn(Page.empty());

        service.listAll("LIVESTOCK", null, null, null, null, null, null, null);
        service.listAll("LIVESTOCK", null, null, null, null, null, 500, 35);
        service.listAll("LIVESTOCK", null, null, null, null, null, 0, null);

        ArgumentCaptor<Pageable> pageables = ArgumentCaptor.forClass(Pageable.class);
        verify(commandRepository, org.mockito.Mockito.times(3))
                .searchAll(any(), any(), any(), any(), any(), pageables.capture());
        Pageable defaulted = pageables.getAllValues().get(0);
        Pageable capped = pageables.getAllValues().get(1);
        Pageable degenerate = pageables.getAllValues().get(2);

        assertEquals(20, defaulted.getPageSize());
        assertEquals(0, defaulted.getOffset());
        assertEquals(100, capped.getPageSize());
        assertEquals(35, capped.getOffset());
        assertEquals(20, degenerate.getPageSize());
        // Newest first, always — on the native path the ordering lives in the
        // SQL itself (the pageable is deliberately unsorted, see D3).
        assertEquals(org.springframework.data.domain.Sort.unsorted(), defaulted.getSort());
    }

    // ------------------------------------------------------ operator trace (V10)

    @Test
    void createWithoutOperatorHeaderPersistsNullOperator() {
        givenDevice(device());

        DeviceCommand created = service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, null, null);

        assertNull(created.getOperator());
        // blank / control-only values collapse to NULL too — no empty-string audit rows
        assertNull(CommandService.normalizeOperator("   "));
        assertNull(CommandService.normalizeOperator("\t\r\n"));
        assertNull(CommandService.normalizeOperator(null));
    }

    @Test
    void createTrimsAndStripsControlCharactersFromOperator() {
        givenDevice(device());

        DeviceCommand created = service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, null,
                "  ops-\t-7f\u007f\u0000 \n");

        assertEquals("ops--7f", created.getOperator());
    }

    @Test
    void createTruncatesOverlongOperatorToTheColumnWidth() {
        givenDevice(device());

        DeviceCommand created = service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, null,
                "x".repeat(100));

        assertEquals(64, created.getOperator().length());
        assertEquals("x".repeat(64), created.getOperator());
        assertEquals(CommandService.OPERATOR_MAX, created.getOperator().length());
    }

    @Test
    void operatorTruncationNeverSplitsASurrogatePair() {
        // 33 supplementary code points = 66 UTF-16 chars: the 64-code-point
        // bound is not reached, so nothing is cut — a char-based cut would
        // have split the 33rd pair and left an unencodable lone surrogate.
        String cjk = "\uD840\uDC00".repeat(33);
        assertEquals(cjk, CommandService.normalizeOperator(cjk));
        // 70 code points -> cut to exactly 64 whole code points
        String cut = CommandService.normalizeOperator("\uD840\uDC00".repeat(70));
        assertEquals(64, cut.codePointCount(0, cut.length()));
        assertEquals("\uD840\uDC00".repeat(64), cut);
    }

    @Test
    void createPersistsTheOperatorOnTheDurableRowBeforeEnqueue() {
        givenDevice(device());

        DeviceCommand created = service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, 3600, "ops-7");

        // The operator rides the FIRST save — the durable PENDING insert that
        // precedes the queue call — not a later patch.
        ArgumentCaptor<DeviceCommand> saved = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commandRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        assertEquals("ops-7", saved.getAllValues().get(0).getOperator());
        assertEquals("ops-7", created.getOperator());
        assertEquals(RPC_ID, created.getTbRpcId());
        // The format is not validated: a percent-encoded console value is stored verbatim.
        assertEquals("%E5%BC%A0%E4%B8%89", CommandService.normalizeOperator("%E5%BC%A0%E4%B8%89"));
    }

    @Test
    void enqueueFailureKeepsTheOperatorOnTheFailedRow() {
        givenDevice(device());
        when(queuePort.submit(any(Submission.class)))
                .thenThrow(new IllegalStateException("connection refused"));

        CommandException e = assertThrows(CommandException.class, () ->
                service.create(DEVICE_ID, "LIVESTOCK", "setTimeSync", null, true, null, "ops-9"));

        assertEquals(Code.COMMAND_QUEUE_UNAVAILABLE, e.getCode());
        ArgumentCaptor<DeviceCommand> saved = ArgumentCaptor.forClass(DeviceCommand.class);
        verify(commandRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        DeviceCommand failed = saved.getAllValues().get(1);
        assertEquals(DeviceCommandStatus.FAILED, failed.getStatus());
        assertEquals("ops-9", failed.getOperator());
    }

    @Test
    void cancelDoesNotRecordTheCancelOperator() {
        givenDevice(device());
        DeviceCommand row = inFlightRow(DeviceCommandStatus.PENDING, RPC_ID);
        row.setOperator("issuer");
        when(commandRepository.findById(1L)).thenReturn(java.util.Optional.of(row));
        when(queuePort.cancel(RPC_ID)).thenReturn(CancelResult.DELETED);

        DeviceCommand cancelled = service.cancel(1L, "LIVESTOCK", "someone-else");

        assertEquals(DeviceCommandStatus.CANCELLED, cancelled.getStatus());
        // V10: the cancel operator is not recorded this phase — the row keeps
        // its issuing operator.
        assertEquals("issuer", cancelled.getOperator());
    }
}

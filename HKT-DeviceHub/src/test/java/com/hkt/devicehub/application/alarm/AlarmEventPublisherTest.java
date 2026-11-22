package com.hkt.devicehub.application.alarm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.hkt.devicehub.domain.alarm.AlarmEvent;
import com.hkt.devicehub.domain.alarm.AlarmEventSource;
import com.hkt.devicehub.domain.alarm.AlarmEventStatus;
import com.hkt.devicehub.domain.alarm.AlarmSeverity;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import com.hkt.devicehub.domain.model.DeviceProject;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.repository.AlarmEventRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.AlarmProperties;
import com.hkt.devicehub.infrastructure.mq.NotifyRequestMessage;
import com.hkt.devicehub.infrastructure.mq.NotifyRequestProducer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Mock full-path coverage of the alarm-event pipeline (plan Task 10, spec
 * §5.6 v3.1/v3.2): persist-then-publish with the v3.2 status semantics
 * (PENDING → PUBLISHED on send, PENDING on MQ degradation, AGGREGATED by the
 * storm gate), the storm aggregation window boundaries (10 published + 1
 * summary, one summary per window, sliding re-arm, restart re-seed via the
 * repository count), the never-throws red line, the command-terminal event
 * shape (title/detail/dedup-key per plan Task 10), the Task 11 monitor entry
 * points (silence/project/integration/resolved shapes and dedup-keys per the
 * plan Task 11 ruling), and the publish-outcome metrics (ruling 7 ②).
 */
class AlarmEventPublisherTest {

    private static final Instant T0 = Instant.parse("2026-01-05T20:15:30Z");
    private static final long DEVICE_ID = 7L;
    private static final String DEV_EUI = "001a0102ff000644";
    private static final UUID RPC_ID = UUID.fromString("4b2c8a86-3bab-4a60-82f5-3b9faed45778");

    private AlarmEventRepository alarmEventRepository;
    private RegisteredDeviceRepository deviceRepository;
    private NotifyRequestProducer producer;
    private AlarmProperties properties;
    private MutableClock clock;
    private MeterRegistry meterRegistry;
    private AlarmEventPublisher publisher;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong idSequence = new AtomicLong(500);
    /** Status of the event at each save call — the mutated entity would not. */
    private final List<AlarmEventStatus> statusAtSave = new ArrayList<>();

    @BeforeEach
    void setUp() {
        alarmEventRepository = mock(AlarmEventRepository.class);
        deviceRepository = mock(RegisteredDeviceRepository.class);
        producer = mock(NotifyRequestProducer.class);
        properties = new AlarmProperties(); // defaults: enabled, 60s, threshold 10
        clock = new MutableClock(T0);
        meterRegistry = new SimpleMeterRegistry();
        publisher = new AlarmEventPublisher(alarmEventRepository, deviceRepository,
                producer, properties, mapper, clock, meterRegistry, Runnable::run);
        when(alarmEventRepository.save(any(AlarmEvent.class))).thenAnswer(inv -> {
            AlarmEvent event = inv.getArgument(0);
            statusAtSave.add(event.getStatus());
            if (event.getId() == null) {
                event.setId(idSequence.incrementAndGet());
            }
            return event;
        });
        when(alarmEventRepository.countBySourceAndDeviceIdAndIdNotAndCreatedAtAfter(
                any(AlarmEventSource.class), any(), any(), any(Instant.class))).thenReturn(0L);
        when(producer.publish(any(NotifyRequestMessage.class))).thenReturn(true);
    }

    // ------------------------------------------------------------- helpers

    /** Advancing clock so the sliding-window tests can move time explicitly. */
    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private AlarmEvent event(Long deviceId) {
        AlarmEvent event = new AlarmEvent();
        event.setSource(AlarmEventSource.COMMAND_TERMINAL);
        event.setSeverity(AlarmSeverity.WARN);
        event.setDeviceId(deviceId);
        event.setProject(DeviceProject.LIVESTOCK);
        event.setTitle("command setReportConfig FAILED");
        event.setDetail("{\"deviceId\":7}");
        return event;
    }

    private DeviceCommand failedRow() {
        DeviceCommand row = new DeviceCommand();
        row.setId(42L);
        row.setDeviceId(DEVICE_ID);
        row.setCommand("setReportConfig");
        row.setStatus(DeviceCommandStatus.FAILED);
        row.setTbRpcId(RPC_ID);
        row.setCorrelationId("17");
        row.setFailureReason("tb rpc timeout");
        return row;
    }

    /** Captures all producer calls so far; expectedCalls doubles as an interaction tally. */
    private List<NotifyRequestMessage> allMessages(int expectedCalls) {
        ArgumentCaptor<NotifyRequestMessage> captor = ArgumentCaptor.forClass(NotifyRequestMessage.class);
        verify(producer, times(expectedCalls)).publish(captor.capture());
        return captor.getAllValues();
    }

    private List<NotifyRequestMessage> summaryMessages(int expectedCalls) {
        return allMessages(expectedCalls).stream()
                .filter(m -> m.title().startsWith("[AGGREGATED]"))
                .toList();
    }

    private void publishEvents(int count, String dedupKey) {
        for (int i = 0; i < count; i++) {
            publisher.publish(event(DEVICE_ID), dedupKey, "body " + i);
        }
    }

    // ------------------------------------------------- persist-then-publish

    @Test
    void persistThenPublishMarksRowPendingThenPublished() {
        AlarmEvent e = event(DEVICE_ID);

        publisher.publish(e, "cmd:1", "body");

        assertEquals(List.of(AlarmEventStatus.PENDING, AlarmEventStatus.PUBLISHED), statusAtSave);
        assertEquals(AlarmEventStatus.PUBLISHED, e.getStatus());
    }

    /** spec §5.6 v3.2: PENDING includes the MQ-degraded state; never re-thrown. */
    @Test
    void producerReturningFalseKeepsRowPending() {
        when(producer.publish(any(NotifyRequestMessage.class))).thenReturn(false);

        publisher.publish(event(DEVICE_ID), "cmd:1", "body");

        assertEquals(List.of(AlarmEventStatus.PENDING), statusAtSave);
    }

    @Test
    void producerThrowingKeepsRowPendingWithoutPropagating() {
        when(producer.publish(any(NotifyRequestMessage.class)))
                .thenThrow(new IllegalStateException("broker down"));

        assertDoesNotThrow(() -> publisher.publish(event(DEVICE_ID), "cmd:1", "body"));

        assertEquals(List.of(AlarmEventStatus.PENDING), statusAtSave);
    }

    /** The whole pipeline swallows repository failures too (red line). */
    @Test
    void repositoryFailureIsSwallowedWithoutPropagating() {
        when(alarmEventRepository.save(any(AlarmEvent.class)))
                .thenThrow(new IllegalStateException("db down"));

        assertDoesNotThrow(() -> publisher.publish(event(DEVICE_ID), "cmd:1", "body"));

        verify(producer, never()).publish(any(NotifyRequestMessage.class));
    }

    /** notify-enabled=false = persist-only transition state: no gate, no MQ. */
    @Test
    void notifyDisabledKeepsRowPendingWithoutAnyMqTraffic() {
        properties.setNotifyEnabled(false);

        publisher.publish(event(DEVICE_ID), "cmd:1", "body");

        assertEquals(List.of(AlarmEventStatus.PENDING), statusAtSave);
        verifyNoInteractions(producer);
        verify(alarmEventRepository, never()).countBySourceAndDeviceIdAndIdNotAndCreatedAtAfter(
                any(AlarmEventSource.class), any(), any(), any(Instant.class));
    }

    // ------------------------------------------ NOTIFY_REQUEST wire contract

    /**
     * Acceptance §9.16: payload JSON carries the business fields (source/
     * severity/title/body/dedup-key) + the kernel M6 envelope (eventId UUID/
     * occurredAt/serviceKey); recipient and channel-hints empty; hyphenated
     * wire names via @JsonProperty.
     */
    @Test
    void notifyRequestPayloadMatchesTheSpec56Contract() throws Exception {
        publisher.publish(event(DEVICE_ID), "cmd:1", "body text");

        NotifyRequestMessage m = allMessages(1).get(0);
        assertEquals("COMMAND_TERMINAL", m.source());
        assertEquals("WARN", m.severity());
        assertEquals("command setReportConfig FAILED", m.title());
        assertEquals("body text", m.body());
        assertEquals("cmd:1", m.dedupKey());
        assertNull(m.recipient());
        assertEquals(List.of(), m.channelHints());
        assertNull(m.tenantId());
        assertEquals("devicehub", m.serviceKey());
        assertEquals(T0, m.occurredAt());
        UUID eventId = UUID.fromString(m.eventId()); // parseable = well-formed

        // Wire shape: serialize with Boot-default-equivalent settings.
        ObjectMapper wireMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        JsonNode json = wireMapper.readTree(wireMapper.writeValueAsString(m));
        assertEquals(m.source(), json.path("source").asText());
        assertEquals(m.severity(), json.path("severity").asText());
        assertEquals(m.title(), json.path("title").asText());
        assertEquals(m.body(), json.path("body").asText());
        assertEquals(m.dedupKey(), json.path("dedup-key").asText());
        assertEquals(m.serviceKey(), json.path("serviceKey").asText());
        assertEquals(m.eventId(), json.path("eventId").asText());
        assertTrue(json.has("channel-hints"), "hyphenated wire name must survive");
        assertTrue(json.has("occurredAt"));
    }

    // ------------------------------------------------------ storm aggregation

    /** Plan Task 10 acceptance: 11 same-key events → 10 PUBLISHED + 1 AGGREGATED + 1 summary. */
    @Test
    void elevenSameKeyEventsYieldTenPublishedOneAggregatedOneSummary() {
        publishEvents(11, "cmd:1");

        assertEquals(10, countOf(AlarmEventStatus.PUBLISHED));
        assertEquals(1, countOf(AlarmEventStatus.AGGREGATED));
        // every event saves PENDING first (audit floor); the 11th ends AGGREGATED
        assertEquals(AlarmEventStatus.AGGREGATED, statusAtSave.get(statusAtSave.size() - 1));

        List<NotifyRequestMessage> summaries = summaryMessages(11);
        assertEquals(1, summaries.size());
        NotifyRequestMessage s = summaries.get(0);
        assertEquals("[AGGREGATED] COMMAND_TERMINAL", s.title());
        assertTrue(s.body().contains("10"), "summary body must carry the window count");
        assertEquals("aggregate:cmd:1", s.dedupKey());
        assertEquals("devicehub", s.serviceKey());
    }

    /** Sustained storm: suppression continues, but no extra summaries in-window. */
    @Test
    void sustainedStormKeepsAggregatingWithoutExtraSummaries() {
        publishEvents(13, "cmd:1");

        assertEquals(10, countOf(AlarmEventStatus.PUBLISHED));
        assertEquals(3, countOf(AlarmEventStatus.AGGREGATED));
        assertEquals(1, summaryMessages(11).size(), "one summary per window, not per row");
    }

    /**
     * Sliding-window boundary: 61 s later the window has slid empty, a new
     * event publishes normally again, and a NEW exceedance sends a NEW
     * summary (latch expired).
     */
    @Test
    void windowSlideReallowsPublishingAndRearmsTheSummary() {
        publishEvents(11, "cmd:1"); // 10 published + 1 aggregated + summary #1
        clock.advance(Duration.ofSeconds(61));
        publishEvents(11, "cmd:1"); // 10 published (12..21) + 1 aggregated (22) + summary #2

        assertEquals(20, countOf(AlarmEventStatus.PUBLISHED));
        assertEquals(2, countOf(AlarmEventStatus.AGGREGATED));
        assertEquals(2, summaryMessages(22).size(), "latch expired with the old window → fresh summary");
    }

    /**
     * Restart re-seed: cold in-process window + DB window already holding
     * ≥ threshold rows for the same source+device → keep suppressing (and
     * summarize once), never publish into an ongoing storm.
     */
    @Test
    void coldWindowWithFullDbWindowAggregatesViaReseedCount() {
        when(alarmEventRepository.countBySourceAndDeviceIdAndIdNotAndCreatedAtAfter(
                eq(AlarmEventSource.COMMAND_TERMINAL), eq(DEVICE_ID), any(), any(Instant.class)))
                .thenReturn(10L);

        publisher.publish(event(DEVICE_ID), "cmd:99", "body");

        assertEquals(List.of(AlarmEventStatus.PENDING, AlarmEventStatus.AGGREGATED), statusAtSave);
        assertEquals(1, summaryMessages(1).size());
    }

    /** Below-threshold DB count does not suppress a cold window. */
    @Test
    void coldWindowWithSmallDbCountPublishesNormally() {
        when(alarmEventRepository.countBySourceAndDeviceIdAndIdNotAndCreatedAtAfter(
                any(AlarmEventSource.class), any(), any(), any(Instant.class))).thenReturn(5L);

        publisher.publish(event(DEVICE_ID), "cmd:99", "body");

        assertEquals(List.of(AlarmEventStatus.PENDING, AlarmEventStatus.PUBLISHED), statusAtSave);
    }

    /** Distinct dedup-keys have independent windows (no cross-key suppression). */
    @Test
    void distinctKeysHaveIndependentWindows() {
        for (int i = 1; i <= 11; i++) {
            publisher.publish(event(DEVICE_ID), "cmd:" + i, "body");
        }

        assertEquals(11, countOf(AlarmEventStatus.PUBLISHED));
        assertEquals(0, countOf(AlarmEventStatus.AGGREGATED));
        verify(producer, times(11)).publish(any(NotifyRequestMessage.class));
    }

    // ------------------------------------------ MR-4 review C-group tests

    /**
     * C2: a per-device storm of 11 DIFFERENT commands failing within the
     * window aggregates — 10 published + 1 AGGREGATED + exactly 1 summary
     * (row-keyed dedup-keys made this impossible before the fix).
     */
    @Test
    void elevenDifferentCommandsOnOneDeviceAggregate() {
        RegisteredDevice device = new RegisteredDevice();
        device.setId(DEVICE_ID);
        device.setDevEui(DEV_EUI);
        device.setProject(DeviceProject.LIVESTOCK);
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.of(device));

        for (int i = 1; i <= 11; i++) {
            DeviceCommand row = failedRow();
            row.setId((long) i);
            publisher.onCommandTerminal(row);
        }

        assertEquals(10, countOf(AlarmEventStatus.PUBLISHED));
        assertEquals(1, countOf(AlarmEventStatus.AGGREGATED));
        List<NotifyRequestMessage> messages = allMessages(11);
        assertEquals(1, messages.stream().filter(m -> m.title().startsWith("[AGGREGATED]")).count());
    }

    /** C3: an MQ-degraded PENDING row is retried by the sweep and lands PUBLISHED. */
    @Test
    void pendingRowIsRetriedByTheSweepAndPublished() {
        when(producer.publish(any(NotifyRequestMessage.class))).thenReturn(false);
        AlarmEvent e = event(DEVICE_ID);
        publisher.publish(e, "cmd:7", "body");
        assertEquals(AlarmEventStatus.PENDING, e.getStatus());

        clock.advance(Duration.ofSeconds(61));
        when(producer.publish(any(NotifyRequestMessage.class))).thenReturn(true);
        when(alarmEventRepository.findTop20ByStatusOrderByCreatedAtAsc(AlarmEventStatus.PENDING))
                .thenReturn(List.of(e));

        publisher.retryPending();

        assertEquals(AlarmEventStatus.PUBLISHED, e.getStatus());
    }

    /** C3: a PENDING row older than 1 h that still fails is SUPPRESSED. */
    @Test
    void pendingRowOlderThanAnHourIsSuppressed() throws Exception {
        when(producer.publish(any(NotifyRequestMessage.class))).thenReturn(false);
        AlarmEvent e = event(DEVICE_ID);
        publisher.publish(e, "cmd:7", "body");
        clock.advance(Duration.ofHours(2));
        when(alarmEventRepository.findTop20ByStatusOrderByCreatedAtAsc(AlarmEventStatus.PENDING))
                .thenReturn(List.of(e));

        publisher.retryPending();

        assertEquals(AlarmEventStatus.SUPPRESSED, e.getStatus());
        JsonNode detail = mapper.readTree(e.getDetail());
        assertTrue(detail.has("notifyRetryCount"));
        assertTrue(detail.has("suppressedAt"));
    }

    /** C4: a saturated publish pool leaves the row PENDING and counts a failure. */
    @Test
    void saturatedPoolLeavesRowPendingAndCounts() {
        AlarmEventPublisher rejecting = new AlarmEventPublisher(
                alarmEventRepository, deviceRepository, producer, properties, mapper,
                clock, meterRegistry, task -> { throw new java.util.concurrent.RejectedExecutionException("full"); });

        rejecting.publish(event(DEVICE_ID), "cmd:7", "body");

        assertEquals(List.of(AlarmEventStatus.PENDING), statusAtSave);
        assertTrue(meterRegistry.get("devicehub.alarm.failed").counter().count() >= 1);
    }

    /** C3: the PENDING backlog gauge is registered at construction. */
    @Test
    void pendingBacklogGaugeIsRegistered() {
        assertTrue(meterRegistry.get("devicehub.alarm.pending").gauge().value() >= 0);
    }

    // ------------------------------------------ command terminal event shape

    /** Plan Task 10 field list: source/severity/title/detail/dedup-key/project. */
    @Test
    void onCommandTerminalBuildsTheFullEventAndPublishes() throws Exception {
        RegisteredDevice device = new RegisteredDevice();
        device.setId(DEVICE_ID);
        device.setDevEui(DEV_EUI);
        device.setProject(DeviceProject.LIVESTOCK);
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.of(device));
        DeviceCommand row = failedRow();

        publisher.onCommandTerminal(row);

        ArgumentCaptor<AlarmEvent> captor = ArgumentCaptor.forClass(AlarmEvent.class);
        verify(alarmEventRepository, times(2)).save(captor.capture());
        AlarmEvent e = captor.getValue();
        assertEquals(AlarmEventSource.COMMAND_TERMINAL, e.getSource());
        assertEquals(AlarmSeverity.WARN, e.getSeverity());
        assertEquals(Long.valueOf(DEVICE_ID), e.getDeviceId());
        assertEquals(DeviceProject.LIVESTOCK, e.getProject());
        assertEquals("command setReportConfig FAILED", e.getTitle());

        JsonNode detail = mapper.readTree(e.getDetail());
        assertEquals(7, detail.path("deviceId").asLong());
        assertEquals(DEV_EUI, detail.path("devEui").asText());
        assertEquals("setReportConfig", detail.path("command").asText());
        assertEquals("FAILED", detail.path("status").asText());
        assertEquals("tb rpc timeout", detail.path("failureReason").asText());
        assertEquals("17", detail.path("correlationId").asText());
        assertEquals(RPC_ID.toString(), detail.path("tbRpcId").asText());
        assertTrue(detail.has("occurredAt"));

        NotifyRequestMessage m = allMessages(1).get(0);
        assertEquals("cmd:7", m.dedupKey());
        assertEquals("command setReportConfig FAILED", m.title());
        assertTrue(m.body().contains("FAILED"));
        assertTrue(m.body().contains("tb rpc timeout"));
        assertEquals(AlarmEventStatus.PUBLISHED, e.getStatus());
    }

    /** The publisher resolves the device itself; a missing device must not fail the event. */
    @Test
    void onCommandTerminalWithoutDeviceStillBuildsTheEvent() {
        when(deviceRepository.findById(DEVICE_ID)).thenReturn(Optional.empty());

        publisher.onCommandTerminal(failedRow());

        ArgumentCaptor<AlarmEvent> captor = ArgumentCaptor.forClass(AlarmEvent.class);
        verify(alarmEventRepository, times(2)).save(captor.capture());
        assertNull(captor.getValue().getProject());
        assertTrue(captor.getValue().getTitle().contains("FAILED"));
    }

    /** Red line: any failure inside the event build/save/publish must not propagate. */
    @Test
    void onCommandTerminalSwallowsEveryFailure() {
        when(deviceRepository.findById(DEVICE_ID))
                .thenThrow(new IllegalStateException("db down"));

        assertDoesNotThrow(() -> publisher.onCommandTerminal(failedRow()));

        verify(producer, never()).publish(any(NotifyRequestMessage.class));
    }

    // ------------------------------------------ task 11 monitor entry points

    /** Active tracker-like device for the Task 11 entry-point tests. */
    private RegisteredDevice activeDevice() {
        RegisteredDevice device = new RegisteredDevice();
        device.setId(DEVICE_ID);
        device.setDevEui(DEV_EUI);
        device.setProject(DeviceProject.LIVESTOCK);
        device.setExpectedReportIntervalSeconds(60);
        device.setLastEventAt(T0.minus(Duration.ofHours(6)));
        return device;
    }

    private AlarmEvent lastSavedEvent() {
        ArgumentCaptor<AlarmEvent> captor = ArgumentCaptor.forClass(AlarmEvent.class);
        verify(alarmEventRepository, atLeast(2)).save(captor.capture());
        return captor.getValue();
    }

    /**
     * Plan Task 11 ruling 2: WARN, device+project filled, dedup-key
     * {@code silence:dev:<id>}, detail carries lastEventAt / expectedInterval
     * / over-window duration.
     */
    @Test
    void onDeviceSilentBuildsTheWarnEventWithSilenceDetail() throws Exception {
        Duration threshold = Duration.ofSeconds(21_600);

        publisher.onDeviceSilent(activeDevice(), Duration.ofSeconds(21_601), threshold);

        AlarmEvent e = lastSavedEvent();
        assertEquals(AlarmEventSource.DEVICE_SILENT, e.getSource());
        assertEquals(AlarmSeverity.WARN, e.getSeverity());
        assertEquals(Long.valueOf(DEVICE_ID), e.getDeviceId());
        assertEquals(DeviceProject.LIVESTOCK, e.getProject());
        assertTrue(e.getTitle().startsWith("device silent: " + DEV_EUI));

        JsonNode detail = mapper.readTree(e.getDetail());
        assertEquals(7, detail.path("deviceId").asLong());
        assertEquals(DEV_EUI, detail.path("devEui").asText());
        assertEquals(T0.minus(Duration.ofHours(6)).toString(), detail.path("lastEventAt").asText());
        assertEquals(60, detail.path("expectedReportIntervalSeconds").asInt());
        assertEquals(21_600, detail.path("silenceThresholdSeconds").asLong());
        assertEquals(21_601, detail.path("silentForSeconds").asLong());
        assertEquals(1, detail.path("overWindowSeconds").asLong());
        assertTrue(detail.has("occurredAt"));

        NotifyRequestMessage m = allMessages(1).get(0);
        assertEquals("silence:dev:7", m.dedupKey());
        assertEquals("DEVICE_SILENT", m.source());
        assertEquals("WARN", m.severity());
        assertEquals(AlarmEventStatus.PUBLISHED, e.getStatus());
    }

    /**
     * Plan Task 11 ruling 4: ONE project-level CRITICAL, device_id NULL,
     * dedup-key {@code silence:proj:<project>}.
     */
    @Test
    void onProjectSilentBuildsTheCriticalProjectEvent() throws Exception {
        publisher.onProjectSilent(DeviceProject.LIVESTOCK, 3, 3, Duration.ofHours(9));

        AlarmEvent e = lastSavedEvent();
        assertEquals(AlarmEventSource.DEVICE_SILENT, e.getSource());
        assertEquals(AlarmSeverity.CRITICAL, e.getSeverity());
        assertNull(e.getDeviceId());
        assertEquals(DeviceProject.LIVESTOCK, e.getProject());
        assertTrue(e.getTitle().contains("LIVESTOCK"));
        assertTrue(e.getTitle().contains("3/3"));

        JsonNode detail = mapper.readTree(e.getDetail());
        assertEquals("LIVESTOCK", detail.path("project").asText());
        assertEquals(3, detail.path("judgeableDevices").asInt());
        assertEquals(3, detail.path("silentDevices").asInt());
        assertEquals(Duration.ofHours(9).getSeconds(), detail.path("longestSilenceSeconds").asLong());

        NotifyRequestMessage m = allMessages(1).get(0);
        assertEquals("silence:proj:LIVESTOCK", m.dedupKey());
        assertTrue(m.body().contains("suppressed"), "body states the individual suppression");
    }

    /** Plan Task 11 ruling 5: CRITICAL INTEGRATION, device filled, key {@code integration:dev:<id>}. */
    @Test
    void onIntegrationFailureBuildsTheCriticalEvent() throws Exception {
        publisher.onIntegrationFailure(activeDevice(), 10);

        AlarmEvent e = lastSavedEvent();
        assertEquals(AlarmEventSource.INTEGRATION, e.getSource());
        assertEquals(AlarmSeverity.CRITICAL, e.getSeverity());
        assertEquals(Long.valueOf(DEVICE_ID), e.getDeviceId());
        assertEquals(DeviceProject.LIVESTOCK, e.getProject());

        JsonNode detail = mapper.readTree(e.getDetail());
        assertEquals(10, detail.path("consecutiveFailures").asInt());
        assertEquals(10, detail.path("threshold").asInt());

        NotifyRequestMessage m = allMessages(1).get(0);
        assertEquals("integration:dev:7", m.dedupKey());
        assertEquals("INTEGRATION", m.source());
        assertEquals("CRITICAL", m.severity());
    }

    /** Plan Task 11 ruling 6: INFO RESOLVED, key {@code resolved:dev:<id>}. */
    @Test
    void onDeviceResolvedBuildsTheInfoEvent() throws Exception {
        publisher.onDeviceResolved(activeDevice());

        AlarmEvent e = lastSavedEvent();
        assertEquals(AlarmEventSource.DEVICE_SILENT_RESOLVED, e.getSource());
        assertEquals(AlarmSeverity.INFO, e.getSeverity());
        assertEquals(Long.valueOf(DEVICE_ID), e.getDeviceId());

        JsonNode detail = mapper.readTree(e.getDetail());
        assertEquals(T0.minus(Duration.ofHours(6)).toString(), detail.path("lastEventAt").asText());
        assertTrue(detail.has("resolvedAt"));

        NotifyRequestMessage m = allMessages(1).get(0);
        assertEquals("resolved:dev:7", m.dedupKey());
        assertEquals("DEVICE_SILENT_RESOLVED", m.source());
        assertEquals("INFO", m.severity());
    }

    /** Red line: the monitor entry points swallow everything (Task 10 precedent). */
    @Test
    void monitorEntryPointsSwallowEveryFailure() {
        when(alarmEventRepository.save(any(AlarmEvent.class)))
                .thenThrow(new IllegalStateException("db down"));

        assertDoesNotThrow(() -> publisher.onDeviceSilent(activeDevice(), Duration.ofHours(7), Duration.ofHours(6)));
        assertDoesNotThrow(() -> publisher.onProjectSilent(DeviceProject.LIVESTOCK, 2, 2, Duration.ofHours(7)));
        assertDoesNotThrow(() -> publisher.onIntegrationFailure(activeDevice(), 12));
        assertDoesNotThrow(() -> publisher.onDeviceResolved(activeDevice()));

        verify(producer, never()).publish(any(NotifyRequestMessage.class));
    }

    /** Plan Task 11 ruling 7 ②: publish outcomes land on devicehub.alarm.* counters. */
    @Test
    void publishMetricsCountTheOutcomes() {
        publisher.publish(event(DEVICE_ID), "cmd:1", "body"); // PUBLISHED
        when(producer.publish(any(NotifyRequestMessage.class))).thenReturn(false);
        publisher.publish(event(DEVICE_ID), "cmd:2", "body"); // degraded → FAILED
        when(producer.publish(any(NotifyRequestMessage.class))).thenReturn(true);
        publishEvents(11, "cmd:3"); // 10 PUBLISHED + 1 AGGREGATED

        assertEquals(11.0, meterRegistry.get("devicehub.alarm.published").counter().count());
        assertEquals(1.0, meterRegistry.get("devicehub.alarm.failed").counter().count());
        assertEquals(1.0, meterRegistry.get("devicehub.alarm.aggregated").counter().count());
    }

    // ------------------------------------------------------------- tallying

    private long countOf(AlarmEventStatus status) {
        return statusAtSave.stream().filter(s -> s == status).count();
    }
}

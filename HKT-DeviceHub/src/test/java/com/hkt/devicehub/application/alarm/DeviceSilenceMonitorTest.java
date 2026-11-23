package com.hkt.devicehub.application.alarm;

import com.hkt.devicehub.domain.alarm.AlarmEvent;
import com.hkt.devicehub.domain.alarm.AlarmEventSource;
import com.hkt.devicehub.domain.alarm.AlarmEventStatus;
import com.hkt.devicehub.domain.model.DeviceProject;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.model.RegistrationStatus;
import com.hkt.devicehub.domain.repository.AlarmEventRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.AlarmProperties;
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
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Clock-injected mock coverage of the device silence monitor (plan Task 11,
 * spec §5.6 event-source matrix): the silence threshold boundaries
 * (exactly-at NOT silent / 1 s past IS silent; multiplier term dominating the
 * floor), the never-uplinked exclusion (NULL last_event_at is unjudgeable —
 * silence set AND project denominator), the DB-backed dedup window (restart
 * does not re-raise; the gauge still counts suppressed devices),
 * project-wide silence (one CRITICAL + full individual suppression, keyed on
 * the condition even when the CRITICAL itself is deduped, ≥2 judgeable rule,
 * single-device projects stay individual), the RESOLVED flow (own-row only,
 * "last SILENT outranks last RESOLVED" verdict, no spam on healthy devices),
 * the integration threshold boundary (≥10 fires, 9 stays quiet, DB dedup),
 * failure isolation (repo abort, per-device isolation), and the
 * {@code devicehub.silence.current} gauge.
 */
class DeviceSilenceMonitorTest {

    private static final Instant T0 = Instant.parse("2026-01-05T20:15:30Z");
    /** Floor window with the default properties: max(3×60 s, 6 h) = 6 h. */
    private static final Duration FLOOR = Duration.ofHours(6);
    /** Capsule window: 3 × 14400 s = 12 h — the multiplier dominates the floor. */
    private static final Duration CAPSULE_WINDOW = Duration.ofHours(12);

    private RegisteredDeviceRepository deviceRepository;
    private AlarmEventRepository alarmEventRepository;
    private AlarmEventPublisher publisher;
    private AlarmProperties properties;
    private MutableClock clock;
    private MeterRegistry meterRegistry;
    private DeviceSilenceMonitor monitor;

    @BeforeEach
    void setUp() {
        deviceRepository = mock(RegisteredDeviceRepository.class);
        alarmEventRepository = mock(AlarmEventRepository.class);
        publisher = mock(AlarmEventPublisher.class);
        properties = new AlarmProperties(); // defaults: floor 6 h, multiplier 3, threshold 10
        clock = new MutableClock(T0);
        meterRegistry = new SimpleMeterRegistry();
        monitor = new DeviceSilenceMonitor(deviceRepository, alarmEventRepository,
                publisher, properties, clock, meterRegistry);
        when(deviceRepository.findByStatus(RegistrationStatus.ACTIVE)).thenReturn(List.of());
        when(alarmEventRepository.existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                any(AlarmEventSource.class), any(),
                anyCollection(), any(Instant.class))).thenReturn(false);
        when(alarmEventRepository.existsBySourceAndProjectAndDeviceIdIsNullAndStatusInAndCreatedAtAfter(
                any(AlarmEventSource.class), any(),
                anyCollection(), any(Instant.class))).thenReturn(false);
        when(alarmEventRepository.findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                any(AlarmEventSource.class), any())).thenReturn(Optional.empty());
    }

    // ------------------------------------------------------------- helpers

    /** Advancing clock so the threshold-boundary tests can move time explicitly. */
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

    /** ACTIVE tracker-like device (expected 60 s → floor window 6 h applies). */
    private RegisteredDevice device(long id, DeviceProject project, Instant lastEventAt) {
        return device(id, project, lastEventAt, 60, 0);
    }

    private RegisteredDevice device(long id, DeviceProject project, Instant lastEventAt,
                                    int expectedIntervalSeconds, int consecutiveFailures) {
        RegisteredDevice device = new RegisteredDevice();
        device.setId(id);
        device.setDevEui("001a0102ff00000" + id);
        device.setProject(project);
        device.setStatus(RegistrationStatus.ACTIVE);
        device.setExpectedReportIntervalSeconds(expectedIntervalSeconds);
        device.setLastEventAt(lastEventAt);
        device.setConsecutiveFailures(consecutiveFailures);
        return device;
    }

    private void givenActive(RegisteredDevice... devices) {
        when(deviceRepository.findByStatus(RegistrationStatus.ACTIVE)).thenReturn(List.of(devices));
    }

    private AlarmEvent silentRow(long deviceId, Instant createdAt, long rowId) {
        AlarmEvent event = new AlarmEvent();
        event.setId(rowId);
        event.setSource(AlarmEventSource.DEVICE_SILENT);
        event.setDeviceId(deviceId);
        event.setCreatedAt(createdAt);
        return event;
    }

    private AlarmEvent resolvedRow(long deviceId, Instant createdAt, long rowId) {
        AlarmEvent event = new AlarmEvent();
        event.setId(rowId);
        event.setSource(AlarmEventSource.DEVICE_SILENT_RESOLVED);
        event.setDeviceId(deviceId);
        event.setCreatedAt(createdAt);
        return event;
    }

    private double gaugeValue() {
        return meterRegistry.get("devicehub.silence.current").gauge().value();
    }

    // ------------------------------------------------- threshold boundaries

    /** Ruling: exactly at the window is NOT silent (strictly-past reading). */
    @Test
    void exactlyAtTheWindowIsNotSilent() {
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR)));

        monitor.scan();

        verify(publisher, never()).onDeviceSilent(any(), any(), any());
        assertEquals(0.0, gaugeValue());
    }

    /** Ruling: 1 s past the window IS silent — the whole ruling in one second. */
    @Test
    void oneSecondPastTheWindowIsSilent() {
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(1)));

        monitor.scan();

        ArgumentCaptor<RegisteredDevice> device = ArgumentCaptor.forClass(RegisteredDevice.class);
        ArgumentCaptor<Duration> silentFor = ArgumentCaptor.forClass(Duration.class);
        ArgumentCaptor<Duration> threshold = ArgumentCaptor.forClass(Duration.class);
        verify(publisher).onDeviceSilent(device.capture(), silentFor.capture(), threshold.capture());
        assertEquals(1L, device.getValue().getId());
        assertEquals(FLOOR.plusSeconds(1), silentFor.getValue());
        assertEquals(FLOOR, threshold.getValue());
        assertEquals(1.0, gaugeValue());
    }

    /** Ruling 2 formula: max(3×expected, floor) — the multiplier dominates for a capsule. */
    @Test
    void multiplierTermDominatesTheFloor() {
        // 7 h silent, but the capsule window is 12 h → NOT silent even though
        // the 6 h floor has passed.
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minus(Duration.ofHours(7)), 14_400, 0));

        monitor.scan();

        verify(publisher, never()).onDeviceSilent(any(), any(), any());
        assertEquals(0.0, gaugeValue());
    }

    @Test
    void oneSecondPastTheMultiplierWindowIsSilent() {
        givenActive(device(1, DeviceProject.LIVESTOCK,
                T0.minus(CAPSULE_WINDOW).minusSeconds(1), 14_400, 0));

        monitor.scan();

        ArgumentCaptor<Duration> silentFor = ArgumentCaptor.forClass(Duration.class);
        ArgumentCaptor<Duration> threshold = ArgumentCaptor.forClass(Duration.class);
        verify(publisher).onDeviceSilent(any(), silentFor.capture(), threshold.capture());
        assertEquals(CAPSULE_WINDOW.plusSeconds(1), silentFor.getValue());
        assertEquals(CAPSULE_WINDOW, threshold.getValue());
    }

    /** The dedup cutoff pinned to the ruling: now − 6 h (the floor doubles as dedup window). */
    @Test
    void dedupCutoffIsNowMinusTheFloorWindow() {
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(1)));

        monitor.scan();

        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        verify(alarmEventRepository).existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                eq(AlarmEventSource.DEVICE_SILENT), eq(1L), eq(List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED)), cutoff.capture());
        assertEquals(T0.minus(FLOOR), cutoff.getValue());
    }

    // ---------------------------------------------- never-uplinked devices

    /**
     * Ruling 2: NULL last_event_at = never seen an uplink here — silence
     * cannot be judged; the device is excluded from the silence set.
     */
    @Test
    void deviceWithoutUplinkIsNeverSilent() {
        givenActive(device(1, DeviceProject.LIVESTOCK, null));

        monitor.scan();

        verify(publisher, never()).onDeviceSilent(any(), any(), any());
        verify(publisher, never()).onProjectSilent(any(), eq(1), eq(1), any());
        assertEquals(0.0, gaugeValue());
    }

    /**
     * NULL last_event_at devices leave the judgeable denominator: one silent
     * device next to a never-uplinked one is a 1/1 judgeable project — the
     * ≥2 judgeable rule keeps it individual (ruling 2 + 4).
     */
    @Test
    void neverUplinkedDeviceDoesNotFillTheProjectDenominator() {
        RegisteredDevice silent = device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(1));
        givenActive(silent, device(2, DeviceProject.LIVESTOCK, null));

        monitor.scan();

        verify(publisher).onDeviceSilent(eq(silent), any(), any());
        verify(publisher, never()).onProjectSilent(any(), anyInt(), anyInt(), any());
    }

    // ---------------------------------------------------------- dedup window

    /**
     * Ruling 3: a DEVICE_SILENT row inside the 6 h window skips the alert —
     * restart-safe (DB-backed, no in-memory state). The gauge still counts
     * the device: suppression hides the notification, not the fact.
     */
    @Test
    void dedupedDeviceIsSkippedButStillCounted() {
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(1)));
        when(alarmEventRepository.existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                eq(AlarmEventSource.DEVICE_SILENT), eq(1L), eq(List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED)), any(Instant.class))).thenReturn(true);

        monitor.scan();

        verify(publisher, never()).onDeviceSilent(any(), any(), any());
        assertEquals(1.0, gaugeValue());
    }

    // -------------------------------------------------- project-wide silence

    /**
     * Ruling 4: all judgeable devices of a project over window with ≥2 of
     * them → exactly ONE project CRITICAL, every individual WARN suppressed.
     */
    @Test
    void projectWideSilenceSendsOneCriticalAndSuppressesIndividuals() {
        RegisteredDevice a = device(1, DeviceProject.LIVESTOCK, T0.minus(Duration.ofHours(9)));
        RegisteredDevice b = device(2, DeviceProject.LIVESTOCK, T0.minus(Duration.ofHours(7)));
        givenActive(a, b);

        monitor.scan();

        ArgumentCaptor<DeviceProject> project = ArgumentCaptor.forClass(DeviceProject.class);
        ArgumentCaptor<Integer> judgeable = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> silent = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Duration> longest = ArgumentCaptor.forClass(Duration.class);
        verify(publisher).onProjectSilent(project.capture(), judgeable.capture(),
                silent.capture(), longest.capture());
        assertEquals(DeviceProject.LIVESTOCK, project.getValue());
        assertEquals(2, judgeable.getValue());
        assertEquals(2, silent.getValue());
        assertEquals(Duration.ofHours(9), longest.getValue(), "longest silence feeds the detail");
        verify(publisher, never()).onDeviceSilent(any(), any(), any());
        verify(publisher, never()).onDeviceResolved(any());
        assertEquals(2.0, gaugeValue());
    }

    /**
     * Ruling 4 (the anti-spam reading): the individual suppression is keyed
     * on the project-wide CONDITION, not on whether the CRITICAL passed its
     * own dedup — a sustained outage stays quiet on BOTH channels between
     * re-alerts (50 individual WARNs must not re-fire on round 2 just because
     * the CRITICAL is deduped).
     */
    @Test
    void projectSuppressionHoldsEvenWhenTheCriticalItselfIsDeduped() {
        RegisteredDevice a = device(1, DeviceProject.LIVESTOCK, T0.minus(Duration.ofHours(9)));
        RegisteredDevice b = device(2, DeviceProject.LIVESTOCK, T0.minus(Duration.ofHours(7)));
        givenActive(a, b);
        when(alarmEventRepository.existsBySourceAndProjectAndDeviceIdIsNullAndStatusInAndCreatedAtAfter(
                eq(AlarmEventSource.DEVICE_SILENT), eq(DeviceProject.LIVESTOCK), eq(List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED)), any(Instant.class)))
                .thenReturn(true);

        monitor.scan();

        verify(publisher, never()).onProjectSilent(any(), anyInt(), anyInt(), any());
        verify(publisher, never()).onDeviceSilent(any(), any(), any());
    }

    /** Two projects: the silent one fires CRITICAL, the healthy one stays quiet. */
    @Test
    void projectSilenceIsJudgedPerProject() {
        RegisteredDevice silent = device(1, DeviceProject.PARKING, T0.minus(Duration.ofHours(9)));
        RegisteredDevice healthy = device(2, DeviceProject.LIVESTOCK, T0.minusSeconds(60));
        givenActive(silent, healthy);

        monitor.scan();

        verify(publisher, never()).onProjectSilent(any(), anyInt(), anyInt(), any());
        verify(publisher).onDeviceSilent(eq(silent), any(), any());
        verify(publisher, never()).onDeviceSilent(eq(healthy), any(), any());
    }

    /** A single judgeable device cannot trigger the project rule (≥2 required). */
    @Test
    void singleDeviceProjectOverWindowAlertsIndividually() {
        RegisteredDevice only = device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(1));
        givenActive(only);

        monitor.scan();

        verify(publisher).onDeviceSilent(eq(only), any(), any());
        verify(publisher, never()).onProjectSilent(any(), anyInt(), anyInt(), any());
    }

    /** Partial silence (1 of 2 over window) → individual WARN for the over one only. */
    @Test
    void partialProjectSilenceAlertsOnlyTheOverWindowDevice() {
        RegisteredDevice over = device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(1));
        RegisteredDevice fresh = device(2, DeviceProject.LIVESTOCK, T0.minusSeconds(60));
        givenActive(over, fresh);

        monitor.scan();

        verify(publisher).onDeviceSilent(eq(over), any(), any());
        verify(publisher, never()).onDeviceSilent(eq(fresh), any(), any());
        verify(publisher, never()).onProjectSilent(any(), anyInt(), anyInt(), any());
    }

    // --------------------------------------------------------- RESOLVED flow

    /** Ruling 6: fresh device with its own DEVICE_SILENT row and no RESOLVED → fire once. */
    @Test
    void freshDeviceWithOwnSilentRowResolves() {
        RegisteredDevice fresh = device(1, DeviceProject.LIVESTOCK, T0.minusSeconds(60));
        givenActive(fresh);
        when(alarmEventRepository.findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                eq(AlarmEventSource.DEVICE_SILENT), eq(1L)))
                .thenReturn(Optional.of(silentRow(1, T0.minus(Duration.ofHours(8)), 100)));
        when(alarmEventRepository.findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                eq(AlarmEventSource.DEVICE_SILENT_RESOLVED), eq(1L)))
                .thenReturn(Optional.empty());

        monitor.scan();

        verify(publisher).onDeviceResolved(fresh);
    }

    /** "最后一个 SILENT 之后无 RESOLVED 判": RESOLVED newest → no repeat. */
    @Test
    void resolvedRowNewerThanTheSilentRowDoesNotRepeat() {
        RegisteredDevice fresh = device(1, DeviceProject.LIVESTOCK, T0.minusSeconds(60));
        givenActive(fresh);
        when(alarmEventRepository.findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                eq(AlarmEventSource.DEVICE_SILENT), eq(1L)))
                .thenReturn(Optional.of(silentRow(1, T0.minus(Duration.ofHours(8)), 100)));
        when(alarmEventRepository.findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                eq(AlarmEventSource.DEVICE_SILENT_RESOLVED), eq(1L)))
                .thenReturn(Optional.of(resolvedRow(1, T0.minus(Duration.ofHours(2)), 101)));

        monitor.scan();

        verify(publisher, never()).onDeviceResolved(any());
    }

    /** A new silence episode after the old RESOLVED re-arms the next recovery. */
    @Test
    void newSilenceEpisodeAfterAnOldResolutionFiresAgain() {
        RegisteredDevice fresh = device(1, DeviceProject.LIVESTOCK, T0.minusSeconds(60));
        givenActive(fresh);
        // SILENT (1 h ago) outranks RESOLVED (2 h ago) → one more RESOLVED owed.
        when(alarmEventRepository.findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                eq(AlarmEventSource.DEVICE_SILENT), eq(1L)))
                .thenReturn(Optional.of(silentRow(1, T0.minus(Duration.ofHours(1)), 120)));
        when(alarmEventRepository.findTopBySourceAndDeviceIdOrderByCreatedAtDescIdDesc(
                eq(AlarmEventSource.DEVICE_SILENT_RESOLVED), eq(1L)))
                .thenReturn(Optional.of(resolvedRow(1, T0.minus(Duration.ofHours(2)), 101)));

        monitor.scan();

        verify(publisher).onDeviceResolved(fresh);
    }

    /**
     * No spam on healthy devices: a fresh device with NO own DEVICE_SILENT
     * row (only project-level coverage or plain health) never resolves —
     * ruling 6 simplification ("个体 RESOLVED 只对曾收个体静默告警的设备发").
     */
    @Test
    void deviceWithoutOwnSilentRowNeverResolves() {
        RegisteredDevice fresh = device(1, DeviceProject.LIVESTOCK, T0.minusSeconds(60));
        givenActive(fresh);

        monitor.scan();

        verify(publisher, never()).onDeviceResolved(any());
    }

    // -------------------------------------------------- integration failures

    /** Ruling 5 boundary: failures == threshold (10) fires; below stays quiet. */
    @Test
    void integrationFailuresAtTheThresholdFire() {
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minusSeconds(60), 60, 10));

        monitor.scan();

        ArgumentCaptor<RegisteredDevice> device = ArgumentCaptor.forClass(RegisteredDevice.class);
        ArgumentCaptor<Integer> failures = ArgumentCaptor.forClass(Integer.class);
        verify(publisher).onIntegrationFailure(device.capture(), failures.capture());
        assertEquals(1L, device.getValue().getId());
        assertEquals(10, failures.getValue());
    }

    @Test
    void integrationFailuresBelowTheThresholdStayQuiet() {
        // Boundary: 9 = threshold − 1 → nothing (and the device is healthy on
        // silence too, so the sweep is fully quiet).
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minusSeconds(60), 60, 9));

        monitor.scan();

        verify(publisher, never()).onIntegrationFailure(any(), anyInt());
        verifyNoInteractions(publisher);
    }

    /** INTEGRATION alarm carries the same 6 h DB dedup (ruling 5). */
    @Test
    void integrationAlarmIsDedupedWithinTheWindow() {
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minusSeconds(60), 60, 12));
        when(alarmEventRepository.existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                eq(AlarmEventSource.INTEGRATION), eq(1L), eq(List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED)), any(Instant.class))).thenReturn(true);

        monitor.scan();

        verify(publisher, never()).onIntegrationFailure(any(), anyInt());
    }

    /** Ruling 5 detail: a silent device can ALSO carry an integration alarm (independent sources). */
    @Test
    void silentDeviceWithIntegrationFailuresFiresBothSources() {
        RegisteredDevice device = device(1, DeviceProject.LIVESTOCK,
                T0.minus(FLOOR).minusSeconds(1), 60, 10);
        givenActive(device);

        monitor.scan();

        verify(publisher).onDeviceSilent(eq(device), any(), any());
        verify(publisher).onIntegrationFailure(eq(device), eq(10));
    }

    // ---------------------------------------------------- failure isolation

    /** Repository failure before any judgment: scan swallows, gauge resets, no events. */
    @Test
    void repositoryFailureAbortsTheScanWithoutThrowing() {
        when(deviceRepository.findByStatus(RegistrationStatus.ACTIVE))
                .thenThrow(new IllegalStateException("db down"));

        assertDoesNotThrow(() -> monitor.scan());

        verifyNoInteractions(publisher);
        assertEquals(0.0, gaugeValue());
    }

    /**
     * Per-device isolation (individual path): device 1's dedup query blows
     * up, device 2 still gets alerted. A third FRESH device keeps the
     * project off the project-wide rule (2/3 silent) so the individual
     * branch — and its own per-device catch — is the one exercised.
     */
    @Test
    void oneBrokenDeviceDoesNotHideTheOthers() {
        RegisteredDevice broken = device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(1));
        RegisteredDevice healthy = device(2, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(2));
        RegisteredDevice fresh = device(3, DeviceProject.LIVESTOCK, T0.minusSeconds(60));
        givenActive(broken, healthy, fresh);
        when(alarmEventRepository.existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                eq(AlarmEventSource.DEVICE_SILENT), eq(1L), eq(List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED)), any(Instant.class)))
                .thenThrow(new IllegalStateException("idx gone"));

        assertDoesNotThrow(() -> monitor.scan());

        verify(publisher).onDeviceSilent(eq(healthy), any(), any());
        verify(publisher, never()).onDeviceSilent(eq(broken), any(), any());
        verify(publisher, never()).onProjectSilent(any(), anyInt(), anyInt(), any());
    }

    /** Per-project isolation: a project whose sweep blows up never hides the others. */
    @Test
    void oneBrokenProjectDoesNotHideTheOthers() {
        // PARKING goes project-wide (2 judgeable, both over window) and its
        // project-dedup query blows up — the per-project catch absorbs it.
        RegisteredDevice brokenA = device(1, DeviceProject.PARKING, T0.minus(FLOOR).minusSeconds(1));
        RegisteredDevice brokenB = device(3, DeviceProject.PARKING, T0.minus(FLOOR).minusSeconds(2));
        RegisteredDevice healthy = device(2, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(3));
        givenActive(brokenA, brokenB, healthy);
        when(alarmEventRepository.existsBySourceAndProjectAndDeviceIdIsNullAndStatusInAndCreatedAtAfter(
                eq(AlarmEventSource.DEVICE_SILENT), eq(DeviceProject.PARKING), eq(List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED)), any(Instant.class)))
                .thenThrow(new IllegalStateException("idx gone"));

        assertDoesNotThrow(() -> monitor.scan());

        // The other project still completed its individual alert.
        verify(publisher).onDeviceSilent(eq(healthy), any(), any());
        verify(publisher, never()).onDeviceSilent(eq(brokenA), any(), any());
        verify(publisher, never()).onProjectSilent(any(), anyInt(), anyInt(), any());
    }

    /** The silence sweep itself must never throw into the Reaper round (red line). */
    @Test
    void scanNeverThrowsWhateverBreaksInside() {
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minus(FLOOR).minusSeconds(1)));
        doThrow(new IllegalStateException("boom")).when(publisher)
                .onDeviceSilent(any(), any(), any());

        assertDoesNotThrow(() -> monitor.scan());

        verify(publisher).onDeviceSilent(any(), any(), any());
    }

    /**
     * MR-4 review C1: "先个体 WARN、后全网超窗" — the project CRITICAL must
     * still fire in round 2 even though an individual WARN row exists from
     * round 1 (the project dedup filters device_id IS NULL + delivered
     * statuses, so a device-keyed row cannot suppress it).
     */
    @Test
    void individualWarnThenProjectWideStillFiresCritical() {
        RegisteredDevice a = device(1, DeviceProject.LIVESTOCK, T0.minus(Duration.ofHours(13)));
        RegisteredDevice b = device(2, DeviceProject.LIVESTOCK, T0.minus(Duration.ofMinutes(1)));

        // round 1: only A is silent → individual WARN; project not all-silent
        givenActive(a, b);
        monitor.scan();
        verify(publisher, times(1)).onDeviceSilent(eq(a), any(Duration.class), any(Duration.class));
        verify(publisher, never()).onProjectSilent(any(), anyInt(), anyInt(), any(Duration.class));

        // round 2: B goes silent too → project-wide CRITICAL (the round-1
        // individual row must NOT suppress it); A's repeat is deduped.
        b.setLastEventAt(T0.minus(Duration.ofHours(13)));
        when(alarmEventRepository.existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                eq(AlarmEventSource.DEVICE_SILENT), eq(1L),
                eq(List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED)),
                any(Instant.class))).thenReturn(true);
        monitor.scan();
        verify(publisher, times(1)).onProjectSilent(eq(DeviceProject.LIVESTOCK),
                eq(2), eq(2), any(Duration.class));
        verify(publisher, times(1)).onDeviceSilent(any(), any(), any()); // A deduped, B suppressed
    }

    /** Config knob wiring: raising the floor raises both the window and the dedup cutoff. */
    @Test
    void floorConfigKnobShiftsTheWindow() {
        properties.setSilenceFloorHours(12);
        // 13 h silent → over the 12 h floor window → silent + dedup cutoff now − 12 h.
        givenActive(device(1, DeviceProject.LIVESTOCK, T0.minus(Duration.ofHours(13))));

        monitor.scan();

        ArgumentCaptor<Duration> threshold = ArgumentCaptor.forClass(Duration.class);
        verify(publisher).onDeviceSilent(any(), any(), threshold.capture());
        assertEquals(Duration.ofHours(12), threshold.getValue());
        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        verify(alarmEventRepository).existsBySourceAndDeviceIdAndStatusInAndCreatedAtAfter(
                eq(AlarmEventSource.DEVICE_SILENT), eq(1L), eq(List.of(AlarmEventStatus.PUBLISHED, AlarmEventStatus.AGGREGATED)), cutoff.capture());
        assertEquals(T0.minus(Duration.ofHours(12)), cutoff.getValue());
    }
}

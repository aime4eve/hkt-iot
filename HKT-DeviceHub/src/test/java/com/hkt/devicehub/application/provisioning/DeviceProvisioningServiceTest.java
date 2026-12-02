package com.hkt.devicehub.application.provisioning;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.domain.model.DeviceProject;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.model.RegistrationStatus;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import com.hkt.devicehub.infrastructure.config.DeviceHubProperties;
import com.hkt.devicehub.infrastructure.thingsboard.TbClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Device type correction for already-active registrations; default capabilities
 * applied at registration (2026-12-01 ruling) and their agreement with V11. */
class DeviceProvisioningServiceTest {

    private static final String EUI = "00956906000288cf";
    private static final String TB_ID = "c53883c0-b498-11f1-8ac2-9b57e1be74c1";
    private static final String TRACKER_DEFAULT =
            "{\"downlink\":true,\"deviceClass\":\"A\",\"fPort\":10,"
                    + "\"commands\":[\"setTimeSync\",\"setReportConfig\"]}";
    private static final String OTHER_TYPE_DEFAULT = "{\"downlink\":true,\"deviceClass\":\"A\"}";

    private TbClient tbClient;
    private RegisteredDeviceRepository deviceRepository;
    private DeviceProvisioningService service;

    @BeforeEach
    void setUp() {
        tbClient = mock(TbClient.class);
        deviceRepository = mock(RegisteredDeviceRepository.class);
        service = new DeviceProvisioningService(tbClient, deviceRepository,
                new NoOpNsReconciliation(), new ObjectMapper(), new DeviceHubProperties());
    }

    @Test
    void activeRegistrationBackfillsMissingDeviceType() {
        RegisteredDevice device = new RegisteredDevice();
        device.setDevEui(EUI);
        device.setProject(DeviceProject.PARKING);
        device.setStatus(RegistrationStatus.ACTIVE);
        when(deviceRepository.findByProjectAndDevEui(DeviceProject.PARKING, EUI))
                .thenReturn(Optional.of(device));

        var result = service.register(new DeviceProvisioningService.RegisterCommand(
                EUI, "PARKING", null, "geomagnetic", null));

        assertEquals("ALREADY_REGISTERED", result.result());
        assertEquals("GEOMAGNETIC", device.getDeviceType());
        assertEquals(3600, device.getExpectedReportIntervalSeconds());
        verify(deviceRepository).save(device);
    }

    // ---- default capabilities: applied when the register request carries none (V11 backfills existing rows)

    /** ThingsBoard resolved (mock), repository hands back the same entity it is given. */
    private void stubNewRegistration() {
        when(deviceRepository.findByProjectAndDevEui(DeviceProject.LIVESTOCK, EUI)).thenReturn(Optional.empty());
        when(tbClient.findDevices(EUI)).thenReturn(List.of());
        when(tbClient.createDevice(EUI)).thenReturn(TB_ID);
        when(deviceRepository.save(any(RegisteredDevice.class))).thenAnswer(invocation -> {
            RegisteredDevice device = invocation.getArgument(0);
            device.setId(58L);
            return device;
        });
    }

    private RegisteredDevice existingDevice(RegistrationStatus status, String capabilities) {
        RegisteredDevice device = new RegisteredDevice();
        device.setId(58L);
        device.setDevEui(EUI);
        device.setProject(DeviceProject.LIVESTOCK);
        device.setDeviceType("TRACKER");
        device.setStatus(status);
        device.setCapabilities(capabilities);
        when(deviceRepository.findByProjectAndDevEui(DeviceProject.LIVESTOCK, EUI)).thenReturn(Optional.of(device));
        when(deviceRepository.save(any(RegisteredDevice.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(tbClient.findDevices(EUI)).thenReturn(List.of());
        when(tbClient.createDevice(EUI)).thenReturn(TB_ID);
        return device;
    }

    private static JsonNode json(String text) throws Exception {
        return new ObjectMapper().readTree(text);
    }

    @Test
    void registerWithoutCapabilitiesAppliesTheTrackerDefault() throws Exception {
        stubNewRegistration();

        var result = service.register(new DeviceProvisioningService.RegisterCommand(
                EUI, "LIVESTOCK", null, "tracker", null));

        assertEquals("REGISTERED", result.result());
        ArgumentCaptor<RegisteredDevice> saved = ArgumentCaptor.forClass(RegisteredDevice.class);
        verify(deviceRepository, atLeastOnce()).save(saved.capture());
        assertEquals(RegistrationStatus.ACTIVE, saved.getValue().getStatus());
        assertEquals(json(TRACKER_DEFAULT), json(saved.getValue().getCapabilities()));
    }

    @Test
    void registerWithoutCapabilitiesAppliesTheDownlinkOnlyDefaultToOtherTypes() throws Exception {
        stubNewRegistration();

        service.register(new DeviceProvisioningService.RegisterCommand(
                EUI, "LIVESTOCK", null, "GEOMAGNETIC", null));

        ArgumentCaptor<RegisteredDevice> saved = ArgumentCaptor.forClass(RegisteredDevice.class);
        verify(deviceRepository, atLeastOnce()).save(saved.capture());
        assertEquals(json(OTHER_TYPE_DEFAULT), json(saved.getValue().getCapabilities()));
    }

    @Test
    void callerSuppliedCapabilitiesWinOverTheDefault() throws Exception {
        stubNewRegistration();

        service.register(new DeviceProvisioningService.RegisterCommand(
                EUI, "LIVESTOCK", null, "tracker", Map.of("downlink", false)));

        ArgumentCaptor<RegisteredDevice> saved = ArgumentCaptor.forClass(RegisteredDevice.class);
        verify(deviceRepository, atLeastOnce()).save(saved.capture());
        assertEquals(json("{\"downlink\":false}"), json(saved.getValue().getCapabilities()));
    }

    @Test
    void reRegisterReplacesAnEmptyCapabilitySegmentWithTheDefault() throws Exception {
        RegisteredDevice device = existingDevice(RegistrationStatus.FAILED, "{}");

        service.register(new DeviceProvisioningService.RegisterCommand(
                EUI, "LIVESTOCK", null, null, null));

        assertEquals(RegistrationStatus.ACTIVE, device.getStatus());
        assertEquals(json(TRACKER_DEFAULT), json(device.getCapabilities()));
    }

    @Test
    void reRegisterLeavesAnExistingCapabilitySegmentAlone() throws Exception {
        String seeded = "{\"downlink\":true,\"deviceClass\":\"C\",\"fPort\":10}";
        RegisteredDevice device = existingDevice(RegistrationStatus.FAILED, seeded);

        service.register(new DeviceProvisioningService.RegisterCommand(
                EUI, "LIVESTOCK", null, null, null));

        assertEquals(json(seeded), json(device.getCapabilities()));
    }

    /** V11 backfills existing rows with literals; they must stay the same as what registration applies. */
    @Test
    void backfillMigrationAndRegistrationUseTheSameDefaults() throws Exception {
        Pattern literal = Pattern.compile("SET capabilities = '(\\{.*?})'::jsonb");
        StringBuilder sql = new StringBuilder();
        try (InputStream in = getClass().getClassLoader()
                .getResourceAsStream("db/migration/V11__backfill_default_capabilities.sql")) {
            assertNotNull(in, "V11 must be on the test classpath");
            sql.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        Matcher matcher = literal.matcher(sql.toString());
        assertTrue(matcher.find(), "first literal = TRACKER default");
        String tracker = matcher.group(1);
        assertTrue(matcher.find(), "second literal = every other type");
        String others = matcher.group(1);

        DeviceHubProperties properties = new DeviceHubProperties();
        assertEquals(json(tracker), json(properties.defaultCapabilities("TRACKER")));
        assertEquals(json(others), json(properties.defaultCapabilities("GEOMAGNETIC")));
        assertEquals(json(others), json(properties.defaultCapabilities(null)));
    }
}

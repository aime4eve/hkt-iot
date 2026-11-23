package com.hkt.devicehub.interfaces;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.application.command.CommandService;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web-layer wiring of the V10 operator trace: the optional
 * {@code X-Operator} header is bound on both write endpoints and handed to
 * the service RAW (the service owns the normalization), and the list/detail
 * projections echo the persisted {@code operator} field. The frozen 202 body
 * of the create endpoint is asserted to stay unchanged.
 */
class CommandControllerTest {

    private static final long DEVICE_ID = 7L;
    private static final long COMMAND_ID = 271L;
    private static final UUID RPC_ID = UUID.fromString("4b2c8a86-3bab-4a60-82f5-3b9faed45778");
    private static final Instant NOW = Instant.parse("2026-11-23T08:00:00Z");

    private CommandService commandService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        commandService = mock(CommandService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new CommandController(commandService, new ObjectMapper()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static DeviceCommand row(DeviceCommandStatus status) {
        DeviceCommand row = new DeviceCommand();
        row.setId(COMMAND_ID);
        row.setDeviceId(DEVICE_ID);
        row.setCommand("setTimeSync");
        row.setPayload("{}");
        row.setStatus(status);
        row.setTbRpcId(RPC_ID);
        row.setCorrelationId("0");
        row.setExpectedIntervalAtCreation(1800L);
        row.setCreatedAt(NOW);
        row.setUpdatedAt(NOW);
        return row;
    }

    @Test
    void createBindsTheOperatorHeaderAndHandsItToTheServiceRaw() throws Exception {
        when(commandService.create(eq(DEVICE_ID), eq("LIVESTOCK"), eq("setTimeSync"), any(), eq(true),
                eq(86400), eq(" ops-7 "))).thenReturn(row(DeviceCommandStatus.PENDING));

        mockMvc.perform(post("/api/v1/devices/" + DEVICE_ID + "/commands")
                        .header("X-Project", "LIVESTOCK")
                        .header("X-Operator", " ops-7 ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"command\":\"setTimeSync\",\"ttlSeconds\":86400}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.commandId").value(COMMAND_ID))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.tbRpcId").value(RPC_ID.toString()))
                // frozen 202 shape (contract §1): the operator is echoed on
                // list/detail only, never added to the create body
                .andExpect(jsonPath("$.operator").doesNotExist());
    }

    @Test
    void createWithoutOperatorHeaderPassesNull() throws Exception {
        when(commandService.create(eq(DEVICE_ID), eq("LIVESTOCK"), eq("setTimeSync"), any(), eq(true),
                isNull(), isNull())).thenReturn(row(DeviceCommandStatus.PENDING));

        mockMvc.perform(post("/api/v1/devices/" + DEVICE_ID + "/commands")
                        .header("X-Project", "LIVESTOCK")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"command\":\"setTimeSync\"}"))
                .andExpect(status().isAccepted());
    }

    @Test
    void detailEchoesTheOperatorField() throws Exception {
        DeviceCommand row = row(DeviceCommandStatus.ACKED);
        row.setOperator("ops-7");
        when(commandService.detail(eq(COMMAND_ID), eq("LIVESTOCK"))).thenReturn(row);

        mockMvc.perform(get("/api/v1/commands/" + COMMAND_ID).header("X-Project", "LIVESTOCK"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.commandId").value(COMMAND_ID))
                .andExpect(jsonPath("$.operator").value("ops-7"))
                .andExpect(jsonPath("$.payload").exists());
    }

    @Test
    void detailEchoesNullWhenNoOperatorWasRecorded() throws Exception {
        when(commandService.detail(eq(COMMAND_ID), eq("LIVESTOCK")))
                .thenReturn(row(DeviceCommandStatus.ACKED));

        mockMvc.perform(get("/api/v1/commands/" + COMMAND_ID).header("X-Project", "LIVESTOCK"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operator").value(nullValue()));
    }

    @Test
    void deviceListItemsCarryTheOperatorField() throws Exception {
        when(commandService.list(eq(DEVICE_ID), eq("LIVESTOCK"), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of(withOperator(272L, "ops-7"), row(DeviceCommandStatus.ACKED))));

        mockMvc.perform(get("/api/v1/devices/" + DEVICE_ID + "/commands").header("X-Project", "LIVESTOCK"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].commandId").value(272))
                .andExpect(jsonPath("$.items[0].operator").value("ops-7"))
                .andExpect(jsonPath("$.items[1].commandId").value(COMMAND_ID))
                .andExpect(jsonPath("$.items[1].operator").value(nullValue()));
    }

    @Test
    void globalListItemsCarryTheOperatorField() throws Exception {
        when(commandService.listAll(eq("LIVESTOCK"), isNull(), isNull(), any(), isNull(), isNull(),
                any(), any()))
                .thenReturn(new PageImpl<>(List.of(withOperator(272L, "ops-7"))));

        mockMvc.perform(get("/api/v1/commands").header("X-Project", "LIVESTOCK"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].commandId").value(272))
                .andExpect(jsonPath("$.items[0].operator").value("ops-7"));
    }

    @Test
    void cancelBindsTheOperatorHeaderAndPassesItThrough() throws Exception {
        when(commandService.cancel(eq(COMMAND_ID), eq("LIVESTOCK"), eq("ops-7")))
                .thenReturn(row(DeviceCommandStatus.CANCELLED));

        mockMvc.perform(post("/api/v1/commands/" + COMMAND_ID + "/cancel")
                        .header("X-Project", "LIVESTOCK")
                        .header("X-Operator", "ops-7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.commandId").value(COMMAND_ID))
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        verify(commandService).cancel(COMMAND_ID, "LIVESTOCK", "ops-7");
    }

    private static DeviceCommand withOperator(long id, String operator) {
        DeviceCommand row = row(DeviceCommandStatus.PENDING);
        row.setId(id);
        row.setOperator(operator);
        return row;
    }
}

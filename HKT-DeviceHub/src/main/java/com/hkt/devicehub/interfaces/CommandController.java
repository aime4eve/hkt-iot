package com.hkt.devicehub.interfaces;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.application.command.CommandService;
import com.hkt.devicehub.application.command.CommandType;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import com.hkt.devicehub.interfaces.dto.CancelResponse;
import com.hkt.devicehub.interfaces.dto.CommandDetailResponse;
import com.hkt.devicehub.interfaces.dto.CommandListItemResponse;
import com.hkt.devicehub.interfaces.dto.CreateCommandRequest;
import com.hkt.devicehub.interfaces.dto.CreateCommandResponse;
import com.hkt.devicehub.interfaces.dto.ListResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Downlink command REST surface (spec §4, contract §1): create (202), device
 * command history (200), single command detail (200), cancel (200) — plus
 * the global supervision list {@code GET /api/v1/commands} (plan Task 9
 * option-A ruling: console/ops read-only, not part of the frozen ticket-2
 * contract). All error mapping goes through {@link GlobalExceptionHandler} —
 * every service rejection is a {@code CommandException} carrying one of the
 * eight contract codes; query-parameter parsing errors (unknown
 * {@code status=}/{@code command=} value, non-numeric
 * {@code deviceId}/{@code limit}/{@code offset}, non-ISO-8601
 * {@code from}/{@code to}) surface as
 * {@link IllegalArgumentException} on the pre-existing 400 carrier (no
 * {@code code} field, see contract §8).
 *
 * <p>{@code X-Project} is bound as {@code required = false} and handed to
 * {@link CommandService} verbatim — the service owns the guard so that a
 * missing header, an unknown project value and a project mismatch all shape
 * into the same uniform 404/400 verdicts (contract §2, no existence leak).</p>
 *
 * <p>{@code X-Operator} (optional, contract §1.1) rides the two write
 * endpoints: create persists it as the V10 issuer trace, cancel only logs it
 * (the cancel operator is not recorded this phase).</p>
 */
@RestController
@Tag(name = "Commands", description = "Downlink device commands (TB persistent RPC queue)")
public class CommandController {

    private final CommandService commandService;
    private final ObjectMapper objectMapper;

    public CommandController(CommandService commandService, ObjectMapper objectMapper) {
        this.commandService = commandService;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/api/v1/devices/{deviceId}/commands")
    @Operation(summary = "Create and queue one downlink command (validate → supersede → persist → enqueue)")
    public ResponseEntity<CreateCommandResponse> create(
            @PathVariable long deviceId,
            @RequestHeader(value = "X-Project", required = false) String projectHeader,
            @RequestHeader(value = "X-Operator", required = false) String operator,
            @RequestBody CreateCommandRequest request) {
        // X-Operator is handed over raw — the service owns the normalization
        // (trim / strip control characters / cut to 64), so every caller of
        // create() gets the same persisted shape.
        DeviceCommand saved = commandService.create(deviceId, projectHeader, request.command(),
                request.payload(), request.supersede() == null || request.supersede(),
                request.ttlSeconds(), operator);
        return ResponseEntity.accepted().body(new CreateCommandResponse(
                saved.getId(), saved.getStatus().name(), asString(saved.getTbRpcId())));
    }

    @GetMapping("/api/v1/devices/{deviceId}/commands")
    @Operation(summary = "Command history of one device, newest first (status/limit/offset filters)")
    public ListResponse<CommandListItemResponse> list(
            @PathVariable long deviceId,
            @RequestHeader(value = "X-Project", required = false) String projectHeader,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String limit,
            @RequestParam(required = false) String offset) {
        Page<DeviceCommand> page = commandService.list(deviceId, projectHeader,
                parseStatusFilter(status), parseIntParam(limit, "limit"), parseIntParam(offset, "offset"));
        return new ListResponse<>(
                page.getContent().stream().map(this::toListItem).toList(),
                page.getTotalElements());
    }

    /**
     * Global command list across the {@code X-Project} project's devices
     * (plan Task 9, 2026-11-22 option-A ruling): console/ops supervision
     * endpoint — NOT part of the frozen ticket-2 contract. Same response
     * projection as the per-device list; every query parameter is optional
     * and the X-Project scope is enforced by the repository join, so a
     * {@code deviceId} from another project answers an empty list (never a
     * 404, no existence leak). Malformed query parameters (unknown
     * {@code status}/{@code command} value, non-numeric
     * {@code deviceId}/{@code limit}/{@code offset}, non-ISO-8601
     * {@code from}/{@code to}) surface as
     * {@link IllegalArgumentException} on the pre-existing 400 carrier
     * (no {@code code} field, contract §8).
     */
    @GetMapping("/api/v1/commands")
    @Operation(summary = "Global command list across the X-Project's devices (console/ops only; "
            + "filters: deviceId, status multi-value, command, created-from/to ISO-8601 inclusive window)")
    public ListResponse<CommandListItemResponse> listAll(
            @RequestHeader(value = "X-Project", required = false) String projectHeader,
            @RequestParam(required = false) String deviceId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String command,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String limit,
            @RequestParam(required = false) String offset) {
        Page<DeviceCommand> page = commandService.listAll(projectHeader,
                parseLongParam(deviceId, "deviceId"), parseCommandFilter(command),
                parseStatusFilter(status), parseInstantParam(from, "from"), parseInstantParam(to, "to"),
                parseIntParam(limit, "limit"), parseIntParam(offset, "offset"));
        return new ListResponse<>(
                page.getContent().stream().map(this::toListItem).toList(),
                page.getTotalElements());
    }

    @GetMapping("/api/v1/commands/{commandId}")
    @Operation(summary = "Single command detail with the canonicalized payload echo")
    public CommandDetailResponse detail(
            @PathVariable long commandId,
            @RequestHeader(value = "X-Project", required = false) String projectHeader) {
        return toDetail(commandService.detail(commandId, projectHeader));
    }

    @PostMapping("/api/v1/commands/{commandId}/cancel")
    @Operation(summary = "Cancel one in-flight command (TB DELETE adjudication, SENT answered locally)")
    public CancelResponse cancel(
            @PathVariable long commandId,
            @RequestHeader(value = "X-Project", required = false) String projectHeader,
            @RequestHeader(value = "X-Operator", required = false) String operator) {
        DeviceCommand cancelled = commandService.cancel(commandId, projectHeader, operator);
        return new CancelResponse(cancelled.getId(), cancelled.getStatus().name());
    }

    /** List projection: every scalar column, camelCase (contract §8) — no payload echo. */
    private CommandListItemResponse toListItem(DeviceCommand c) {
        return new CommandListItemResponse(
                c.getId(), c.getDeviceId(), c.getCommand(), c.getStatus().name(),
                asString(c.getTbRpcId()), c.getCorrelationId(), c.getOperator(), c.getFailureReason(),
                c.getSupersededBy(), c.getExpectedIntervalAtCreation(),
                c.getCreatedAt(), c.getUpdatedAt(), c.getSentAt(), c.getAckedAt());
    }

    /** Detail projection: the list scalars plus the canonicalized payload echo (contract §8). */
    private CommandDetailResponse toDetail(DeviceCommand c) {
        return new CommandDetailResponse(
                c.getId(), c.getDeviceId(), c.getCommand(), c.getStatus().name(),
                readPayload(c.getPayload()), asString(c.getTbRpcId()), c.getCorrelationId(),
                c.getOperator(), c.getFailureReason(), c.getSupersededBy(), c.getExpectedIntervalAtCreation(),
                c.getCreatedAt(), c.getUpdatedAt(), c.getSentAt(), c.getAckedAt());
    }

    /**
     * The stored {@code payload} is the canonical JSON written by the service
     * after validation — parse it back into a tree so the echo is a JSON
     * object, not a string-in-JSON. A parse failure here means DB corruption
     * on a jsonb column: surface it loudly instead of masking it.
     */
    private JsonNode readPayload(String payload) {
        try {
            return objectMapper.readTree(payload == null || payload.isBlank() ? "{}" : payload);
        } catch (Exception e) {
            throw new IllegalStateException("stored payload is not valid JSON", e);
        }
    }

    private static String asString(UUID value) {
        return value == null ? null : value.toString();
    }

    /**
     * Parses the comma-separated {@code status=} filter (contract §8). Empty
     * or absent → no filter; blank segments are tolerated; an unknown enum
     * value is a client error → 400 on the legacy carrier (no {@code code}).
     */
    private static List<DeviceCommandStatus> parseStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<DeviceCommandStatus> statuses = new ArrayList<>();
        for (String token : raw.split(",")) {
            String value = token.trim();
            if (value.isEmpty()) {
                continue;
            }
            try {
                statuses.add(DeviceCommandStatus.valueOf(value));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("unknown status filter value: '" + value + "'");
            }
        }
        return statuses;
    }

    /**
     * Parses {@code limit}/{@code offset} as integers (contract §8). Absent →
     * null (service defaults apply); non-numeric → 400 on the legacy carrier,
     * the same verdict as an unknown {@code status=} value. Range handling
     * (limit < 1 → default, > 100 → cap; offset < 0 → 0) stays in
     * {@link CommandService} so the REST layer never duplicates contract rules.
     */
    private static Integer parseIntParam(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer: '" + value + "'");
        }
    }

    /** {@code deviceId} filter on the global list — BIGINT, same 400 carrier as limit/offset. */
    private static Long parseLongParam(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer: '" + value + "'");
        }
    }

    /**
     * {@code command=} filter on the global list (plan Task 9): one of the
     * two phase-1 wire names or absent. An unknown value is a client error
     * on the same 400 legacy carrier as an unknown {@code status=} value —
     * deliberately NOT the 422 COMMAND_NOT_SUPPORTED of the create endpoint
     * (that code is reserved for whitelist violations against a real device).
     */
    private static String parseCommandFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return CommandType.fromWireName(raw.trim()).wireName();
    }

    /**
     * {@code from}/{@code to} of the global list window: ISO-8601 instants
     * bounding {@code createdAt} inclusively on both ends (spec §4 v3.4 row).
     * Unparseable values are a client error on the same 400 legacy carrier.
     */
    private static Instant parseInstantParam(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(name + " must be an ISO-8601 instant (e.g. 2026-11-22T00:00:00Z): '" + value + "'");
        }
    }
}

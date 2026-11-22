package com.hkt.devicehub.interfaces;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkt.devicehub.application.command.CommandService;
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

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Downlink command REST surface (spec §4, contract §1): create (202), device
 * command history (200), single command detail (200) and cancel (200). All
 * error mapping goes through {@link GlobalExceptionHandler} — every service
 * rejection is a {@code CommandException} carrying one of the eight contract
 * codes; query-parameter parsing errors (unknown {@code status=} value,
 * non-numeric {@code limit}/{@code offset}) surface as
 * {@link IllegalArgumentException} on the pre-existing 400 carrier (no
 * {@code code} field, see contract §8).
 *
 * <p>{@code X-Project} is bound as {@code required = false} and handed to
 * {@link CommandService} verbatim — the service owns the guard so that a
 * missing header, an unknown project value and a project mismatch all shape
 * into the same uniform 404/400 verdicts (contract §2, no existence leak).</p>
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
            @RequestBody CreateCommandRequest request) {
        DeviceCommand saved = commandService.create(deviceId, projectHeader, request.command(),
                request.payload(), request.supersede() == null || request.supersede(), request.ttlSeconds());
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
            @RequestHeader(value = "X-Project", required = false) String projectHeader) {
        DeviceCommand cancelled = commandService.cancel(commandId, projectHeader);
        return new CancelResponse(cancelled.getId(), cancelled.getStatus().name());
    }

    /** List projection: every scalar column, camelCase (contract §8) — no payload echo. */
    private CommandListItemResponse toListItem(DeviceCommand c) {
        return new CommandListItemResponse(
                c.getId(), c.getDeviceId(), c.getCommand(), c.getStatus().name(),
                asString(c.getTbRpcId()), c.getCorrelationId(), c.getFailureReason(),
                c.getSupersededBy(), c.getExpectedIntervalAtCreation(),
                c.getCreatedAt(), c.getUpdatedAt(), c.getSentAt(), c.getAckedAt());
    }

    /** Detail projection: the list scalars plus the canonicalized payload echo (contract §8). */
    private CommandDetailResponse toDetail(DeviceCommand c) {
        return new CommandDetailResponse(
                c.getId(), c.getDeviceId(), c.getCommand(), c.getStatus().name(),
                readPayload(c.getPayload()), asString(c.getTbRpcId()), c.getCorrelationId(),
                c.getFailureReason(), c.getSupersededBy(), c.getExpectedIntervalAtCreation(),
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
}

package com.hkt.devicehub.application.command;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hkt.devicehub.application.alarm.AlarmEventPublisher;
import com.hkt.devicehub.application.command.DownlinkQueuePort.CancelResult;
import com.hkt.devicehub.application.command.DownlinkQueuePort.Submission;
import com.hkt.devicehub.domain.model.DeviceCommand;
import com.hkt.devicehub.domain.model.DeviceCommandStatus;
import com.hkt.devicehub.domain.model.DeviceProject;
import com.hkt.devicehub.domain.model.RegisteredDevice;
import com.hkt.devicehub.domain.repository.DeviceCommandRepository;
import com.hkt.devicehub.domain.repository.RegisteredDeviceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.AbstractPageRequest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.hkt.devicehub.domain.model.DeviceCommandStatus.PENDING;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.SENT;
import static com.hkt.devicehub.domain.model.DeviceCommandStatus.SUPERSEDED;

/**
 * Orchestration of downlink device commands (plan Task 4): create (validate →
 * supersede → persist → enqueue), cancel (local verdict for SENT rows per the
 * frozen §4 table; TB DELETE atomic ruling for PENDING rows, spec §5.1) and
 * queries. The REST layer (Task 5) sits on top of these methods and maps the
 * returned {@link DeviceCommand} entities onto the frozen §4 response shapes.
 *
 * <p><b>Return type</b>: entities, not application-layer DTOs — the frozen §4
 * responses ({@code {commandId,status,tbRpcId}} for 202, {@code {items,total}}
 * for the list, payload echo on the detail) are 1:1 projections of fields the
 * entity already carries; a DTO would be a field-for-field copy with zero
 * transformation. View shaping belongs to the interfaces layer (Task 5).</p>
 *
 * <p><b>Transaction boundary</b>: deliberately NO {@code @Transactional} on
 * the write paths (create/cancel). Every DB write is a single
 * repository-save transaction (SimpleJpaRepository commits on return), so no
 * transaction is ever held across a {@link DownlinkQueuePort} (HTTP) call.
 * The durable-before-enqueue ordering means a crash between the insert and
 * {@code port.submit} leaves a PENDING row with {@code tb_rpc_id NULL}, which
 * the Task 6 Reaper zombie sweep re-enqueues once, then marks FAILED
 * (plan §2b ruling).</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CommandService {

    /** spec §4: ttlSeconds defaults to 24h, hard cap 7 days. */
    static final long DEFAULT_TTL_SECONDS = 86400;
    static final long MAX_TTL_SECONDS = 604800;

    /** spec §4 list endpoint: limit defaults to 20, capped at 100. */
    static final int DEFAULT_PAGE_LIMIT = 20;
    static final int MAX_PAGE_LIMIT = 100;

    /** Downlink header seq lives in one byte (spec §8); audit number only. */
    private static final int SEQ_MODULUS = 256;

    /** device_commands.failure_reason column width (V7, spec §5.2). */
    private static final int FAILURE_REASON_MAX = 256;

    /** device_commands.operator column width (V10). */
    static final int OPERATOR_MAX = 64;

    /**
     * TB RPC method name for OC-connector downlinks. M0 (2026-11-23, rule
     * chain v31) proved the shared rule-chain encoder only recognizes its own
     * {@code CmdCodecEnum} methods — {@code "downlink"} had its payload
     * silently dropped (NS never enqueued, TB still flipped SUCCESSFUL).
     * {@code RawDownlink} is the v31 passthrough entry: the full pre-encoded
     * frame hex rides in {@code params.payload}; fPort/confirmed are
     * hardcoded (10 / true) by the rule-chain "构建OC请求参数" node, so they
     * are NOT sent here.
     * Package-visible: the Task 6 Reaper zombie re-submit must build
     * submissions identical in shape to {@link #create}.
     */
    static final String DOWNLINK_METHOD = "RawDownlink";

    /**
     * One constant 404 message for every guard failure on this module —
     * missing device, project mismatch, missing command, unknown X-Project
     * value all answer identically so cross-project existence is never leaked
     * (spec §4 project guard).
     */
    static final String NOT_FOUND_MESSAGE = "resource not found or not accessible for this project";

    private final RegisteredDeviceRepository deviceRepository;
    private final DeviceCommandRepository commandRepository;
    private final DownlinkQueuePort downlinkQueuePort;
    private final DownlinkEncoder downlinkEncoder;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /**
     * Alarm events (plan Task 10, spec §5.6): wired at the enqueue-failure
     * FAILED transition site below. Every publisher entry point swallows its
     * own failures (WARN only), so this call can never affect the command
     * flow — the alarm pipeline must not influence the state machine.
     */
    private final AlarmEventPublisher alarmEventPublisher;

    /**
     * Transition counters (plan Task 11 metrics, ruling 7 ①): incremented
     * AFTER each persisted status change (create PENDING / cancel CANCELLED /
     * supersede SUPERSEDED / enqueue-failure FAILED) so the counter reflects
     * what actually landed in the DB.
     */
    private final CommandMetrics metrics;

    /**
     * Audit seq for the downlink header (spec §5.3): the device ACK does NOT
     * echo the downlink seq (it carries the device's own uplink counter,
     * communicate.c:302-320), so this number is written to
     * {@code correlation_id} for after-the-fact audit only — never a match
     * key. Cycling 0-255 is sufficient for that purpose.
     */
    private final AtomicInteger seqCounter = new AtomicInteger();

    /**
     * Validates and queues one downlink command (spec §4 POST). Order of
     * verdicts is deliberate: project guard → device existence → downlink
     * capability → whitelist → payload → ttl — every rejection happens BEFORE
     * any side effect (no DB write, no queue call).
     *
     * <p>Supersede (default on, spec §4/§7.2): in-flight (PENDING/SENT)
     * commands of the same device and command type are cancelled queue-side
     * and marked SUPERSEDED with {@code superseded_by} = the new command id,
     * BEFORE the new command is submitted — the queue-side DELETE ordering is
     * what guarantees a stale config never lands behind the fresh one. The
     * in-flight lookup deliberately runs before the new row is inserted: once
     * persisted, the new row itself would match the finder.</p>
     *
     * @param payload      raw payload JSON (null allowed for setTimeSync);
     *                     the persisted {@code payload} column and the detail
     *                     echo are the canonical serialization of the VALIDATED
     *                     payload, not the raw input
     * @param supersede    true (default) cancels in-flight same-command rows
     * @param ttlSeconds   queue TTL in seconds; null = 86400, range 1..604800
     * @param operator     raw {@code X-Operator} request header, may be null;
     *                     normalized by {@link #normalizeOperator} before it
     *                     lands on the row (V10 issuer trace, write-once)
     * @return the persisted entity (PENDING with {@code tbRpcId} set on success)
     */
    public DeviceCommand create(Long deviceId, String projectHeader, String command,
                                JsonNode payload, boolean supersede, Integer ttlSeconds,
                                String operator) {
        DeviceProject project = requireProject(projectHeader);
        RegisteredDevice device = deviceRepository.findById(deviceId)
                .filter(d -> d.getProject() == project)
                .orElseThrow(() -> new CommandException(CommandException.Code.DEVICE_NOT_FOUND, NOT_FOUND_MESSAGE));

        CommandType type = parseCommandType(command);
        DeviceCaps caps = parseCaps(device);
        if (!caps.downlink()) {
            throw new CommandException(CommandException.Code.DEVICE_NOT_DOWNLINK_CAPABLE,
                    "device is not downlink capable (capabilities.downlink is not true)");
        }
        if (device.getTbDeviceId() == null) {
            throw new CommandException(CommandException.Code.DEVICE_NOT_DOWNLINK_CAPABLE,
                    "device has no ThingsBoard binding; nothing to submit against");
        }
        if (!caps.commands().contains(type.wireName())) {
            throw new CommandException(CommandException.Code.COMMAND_NOT_SUPPORTED,
                    "command '" + type.wireName() + "' is not in the device capabilities.commands whitelist");
        }
        long ttl = resolveTtlSeconds(ttlSeconds);

        ReportConfigPayload reportPayload = null;
        String canonicalPayload;
        if (type == CommandType.SET_REPORT_CONFIG) {
            if (payload == null || payload.isNull()) {
                throw new CommandException(CommandException.Code.PAYLOAD_INVALID,
                        "payload is required for setReportConfig");
            }
            try {
                reportPayload = objectMapper.treeToValue(payload, ReportConfigPayload.class);
            } catch (Exception e) {
                throw new CommandException(CommandException.Code.PAYLOAD_INVALID,
                        "payload does not satisfy the setReportConfig schema: " + rootMessage(e));
            }
            canonicalPayload = serializePayload(reportPayload);
        } else {
            // setTimeSync carries no business values — the time is generated by
            // the server at encode time (spec §4).
            if (payload != null && !payload.isNull() && !(payload.isObject() && payload.isEmpty())) {
                throw new CommandException(CommandException.Code.PAYLOAD_INVALID,
                        "setTimeSync payload must be an empty object (the time value is generated server-side)");
            }
            canonicalPayload = "{}";
        }

        List<DeviceCommand> inFlight = supersede
                ? commandRepository.findByDeviceIdAndCommandAndStatusIn(
                        deviceId, type.wireName(), List.of(PENDING, SENT))
                : List.of();

        int seq = nextSeq();
        DeviceCommand row = new DeviceCommand();
        row.setDeviceId(deviceId);
        row.setCommand(type.wireName());
        row.setPayload(canonicalPayload);
        row.setStatus(PENDING);
        // v3.2 snapshot column: the ACK window formula (Task 6) reads this
        // snapshot, never the device current column (which the ACKED write-back
        // would drift, spec §5.1/§5.2).
        row.setExpectedIntervalAtCreation((long) device.getExpectedReportIntervalSeconds());
        row.setCorrelationId(String.valueOf(seq));
        // V10 issuer trace: set on the durable row BEFORE the queue call, so
        // a FAILED-by-enqueue row still says who issued it.
        row.setOperator(normalizeOperator(operator));
        // Single short transaction: durable BEFORE any queue call below (see
        // class javadoc for the crash window / Reaper zombie sweep).
        DeviceCommand saved = commandRepository.save(row);
        metrics.transition(PENDING);

        for (DeviceCommand old : inFlight) {
            supersede(old, saved.getId());
        }

        byte[] frame = type == CommandType.SET_REPORT_CONFIG
                ? downlinkEncoder.encodeSetReportConfig(seq, reportPayload)
                : downlinkEncoder.encodeSetTimeSync(seq);
        // M0 rule-chain contract (v31 RawDownlink passthrough): the full
        // frame rides in params.payload; fPort/confirmed are hardcoded by
        // the rule chain (10/true) and must NOT be sent here.
        ObjectNode params = objectMapper.createObjectNode();
        params.put("payload", toHex(frame));
        ObjectNode additionalInfo = objectMapper.createObjectNode();
        additionalInfo.put("correlationId", String.valueOf(seq));

        UUID rpcId;
        try {
            rpcId = downlinkQueuePort.submit(new Submission(
                    device.getTbDeviceId().toString(), DOWNLINK_METHOD, params,
                    clock.millis() + ttl * 1000L, null, additionalInfo));
        } catch (Exception e) {
            // Plan §2b ruling: mark FAILED(failure_reason) and answer 503.
            // FAILED is terminal — the client retry is a NEW command. Old
            // commands already superseded above are NOT rolled back (terminal
            // states never revive; their queue entries were already deleted).
            saved.setStatus(DeviceCommandStatus.FAILED);
            saved.setFailureReason(summarize(e));
            commandRepository.save(saved);
            metrics.transition(DeviceCommandStatus.FAILED);
            // Plan Task 10: FAILED transition fires one COMMAND_TERMINAL alarm
            // (WARN, dedup-key cmd:<id>) — failures are swallowed inside.
            alarmEventPublisher.onCommandTerminal(saved);
            throw new CommandException(CommandException.Code.COMMAND_QUEUE_UNAVAILABLE,
                    "command queue unavailable; command " + saved.getId()
                            + " recorded as FAILED: " + summarize(e), e);
        }
        saved.setTbRpcId(rpcId);
        return commandRepository.save(saved);
    }

    /**
     * Cancels one command (spec §4 POST /cancel, spec §5.1 cancel ruling): the
     * TB DELETE result is the authoritative judge — DeviceHub never guesses
     * the race outcome.
     *
     * <p>Verdicts: a SENT row answers 409 COMMAND_ALREADY_DELIVERED locally
     * without a queue call (spec §4: the frame is already out — TB DELETE
     * could only delete the record, never un-send it). A PENDING row is
     * judged by the TB DELETE atomic result: DELETED → CANCELLED; NOT_FOUND →
     * CANCELLED (idempotent cancel: the target is no longer in the queue —
     * expired or purged — which is exactly the cancel semantics, spec §5.1 /
     * plan Task 4); ALREADY_DELIVERED (defensive: TB reports the queued rpc
     * delivered/irreversible) → 409, row untouched; FAILED (queue side
     * unreachable/5xx) → 503, row untouched and the cancel is safe to retry —
     * the state machine must not be written on an unknown outcome. A PENDING
     * row without {@code tbRpcId} (crash window between insert and submit)
     * has nothing queue-side to delete and cancels locally.</p>
     *
     * @param operator raw {@code X-Operator} header of the cancel request.
     *                Read for the audit log only — the cancel operator is not
     *                recorded this phase (V10 column comment); the row's
     *                {@code operator} stays the issuing operator.
     */
    public DeviceCommand cancel(Long commandId, String projectHeader, String operator) {
        DeviceProject project = requireProject(projectHeader);
        DeviceCommand command = commandRepository.findById(commandId)
                .orElseThrow(() -> new CommandException(CommandException.Code.DEVICE_NOT_FOUND, NOT_FOUND_MESSAGE));
        deviceRepository.findById(command.getDeviceId())
                .filter(d -> d.getProject() == project)
                .orElseThrow(() -> new CommandException(CommandException.Code.DEVICE_NOT_FOUND, NOT_FOUND_MESSAGE));
        // Sanitized before it reaches a log line: a raw header value could
        // otherwise forge log lines with CR/LF.
        final String cancelOperator = normalizeOperator(operator);

        if (command.getStatus() != PENDING && command.getStatus() != SENT) {
            throw new CommandException(CommandException.Code.COMMAND_TERMINAL,
                    "command " + commandId + " is already terminal ("
                            + command.getStatus() + "); terminal states never revive — retry is a new command");
        }
        if (command.getStatus() == SENT) {
            // spec §4 (frozen contract): SENT = TB DELIVERED — the frame is
            // already out and the delivery window at the device is occupied.
            // TB DELETE would only delete the record, never un-send the frame,
            // so the verdict is local and deterministic: no queue call, the
            // row untouched (the Reaper drives it to its natural terminal).
            throw new CommandException(CommandException.Code.COMMAND_ALREADY_DELIVERED,
                    "command " + commandId + " was already delivered; the delivery window at the device "
                            + "is occupied and cannot be withdrawn");
        }
        if (command.getTbRpcId() == null) {
            command.setStatus(DeviceCommandStatus.CANCELLED);
            DeviceCommand saved = commandRepository.save(command);
            metrics.transition(DeviceCommandStatus.CANCELLED);
            logCancelled(saved, cancelOperator);
            return saved;
        }
        CancelResult result = downlinkQueuePort.cancel(command.getTbRpcId());
        return switch (result) {
            case DELETED, NOT_FOUND -> {
                command.setStatus(DeviceCommandStatus.CANCELLED);
                DeviceCommand saved = commandRepository.save(command);
                metrics.transition(DeviceCommandStatus.CANCELLED);
                logCancelled(saved, cancelOperator);
                yield saved;
            }
            case ALREADY_DELIVERED -> throw new CommandException(
                    CommandException.Code.COMMAND_ALREADY_DELIVERED,
                    "command " + commandId + " was already delivered; the delivery window at the device "
                            + "is occupied and cannot be withdrawn (spec §5.1 ⚠M0-2 may rewrite this case)");
            case FAILED -> {
                // Outcome unknown — leave the row exactly as it is (no state
                // machine write on unknown), warn, and let the caller retry.
                log.warn("[Commands] cancel of command {} (rpc {}) could not be judged: queue side failed — row untouched",
                        commandId, command.getTbRpcId());
                throw new CommandException(CommandException.Code.COMMAND_QUEUE_UNAVAILABLE,
                        "cancel outcome unknown (queue side unavailable); command " + commandId
                                + " left untouched — retry later");
            }
        };
    }

    /** Single command detail (spec §4 GET /commands/{id}); payload echo included. */
    @Transactional(readOnly = true)
    public DeviceCommand detail(Long commandId, String projectHeader) {
        DeviceProject project = requireProject(projectHeader);
        DeviceCommand command = commandRepository.findById(commandId)
                .orElseThrow(() -> new CommandException(CommandException.Code.DEVICE_NOT_FOUND, NOT_FOUND_MESSAGE));
        deviceRepository.findById(command.getDeviceId())
                .filter(d -> d.getProject() == project)
                .orElseThrow(() -> new CommandException(CommandException.Code.DEVICE_NOT_FOUND, NOT_FOUND_MESSAGE));
        return command;
    }

    /**
     * Device command history, newest first (spec §4 GET list). {@code limit}
     * defaults to 20 and is capped at 100; {@code offset} is a raw row offset
     * (see {@link OffsetPageRequest}); {@code statuses} null/empty = all.
     */
    @Transactional(readOnly = true)
    public Page<DeviceCommand> list(Long deviceId, String projectHeader,
                                    Collection<DeviceCommandStatus> statuses,
                                    Integer limit, Integer offset) {
        DeviceProject project = requireProject(projectHeader);
        deviceRepository.findById(deviceId)
                .filter(d -> d.getProject() == project)
                .orElseThrow(() -> new CommandException(CommandException.Code.DEVICE_NOT_FOUND, NOT_FOUND_MESSAGE));
        int pageSize = normalizeLimit(limit);
        long rowOffset = offset == null || offset < 0 ? 0 : offset;
        Pageable pageable = new OffsetPageRequest(pageSize, rowOffset,
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id"))); // D1: stable pagination on same-millisecond rows
        return statuses == null || statuses.isEmpty()
                ? commandRepository.findByDeviceIdOrderByCreatedAtDesc(deviceId, pageable)
                : commandRepository.findByDeviceIdAndStatusInOrderByCreatedAtDesc(deviceId, statuses, pageable);
    }

    /**
     * Global command list across every device of the {@code X-Project}
     * project, newest first (plan Task 9, 2026-11-22 option-A ruling:
     * ops/console read-only endpoint {@code GET /api/v1/commands}). The
     * project guard is the shared {@link #requireProject} — a missing header
     * answers 400 MISSING_PROJECT_HEADER, an unknown project value the same
     * uniform 404 as every other command endpoint (never leak which projects
     * exist).
     *
     * <p>{@code deviceId} is a pure LIST-TYPE FILTER, deliberately NOT a
     * guard: no device lookup happens, so an unknown or cross-project device
     * id yields an empty page instead of a 404 (no cross-project existence
     * leak — the project scope is enforced inside the repository join).
     * {@code command} is already resolved to a wire name or {@code null} by
     * the REST layer (an invalid value is a query-parameter 400 on the
     * legacy carrier, never a 422). {@code statuses} null/empty = no status
     * filter; {@code from}/{@code to} bound the {@code createdAt} window
     * inclusively on both ends; pagination identical to {@link #list}
     * (limit defaults 20 / caps 100, {@code offset} raw rows, see
     * {@link OffsetPageRequest}).</p>
     */
    @Transactional(readOnly = true)
    public Page<DeviceCommand> listAll(String projectHeader, Long deviceId, String command,
                                       Collection<DeviceCommandStatus> statuses,
                                       Instant from, Instant to,
                                       Integer limit, Integer offset) {
        DeviceProject project = requireProject(projectHeader);
        int pageSize = normalizeLimit(limit);
        long rowOffset = offset == null || offset < 0 ? 0 : offset;
        // D1: stable pagination on same-millisecond rows. The per-device
        // derived queries are JPQL — the Pageable sort translates properly.
        // The global-list queries are NATIVE: Spring appends the Pageable
        // sort verbatim (camelCase -> PG folds to a nonexistent column), so
        // they get an UNSORTED pageable and their own SQL ORDER BY governs.
        Sort stable = Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id"));
        Pageable pageable = new OffsetPageRequest(pageSize, rowOffset, stable);
        Pageable unsorted = new OffsetPageRequest(pageSize, rowOffset, Sort.unsorted());
        // native queries take the project as a string (bound alongside the
        // explicit CASTs — D3 real-DB gate: JPQL null-bound timestamps broke
        // Postgres with 42P18)
        Collection<String> statusNames = statuses == null || statuses.isEmpty()
                ? null : statuses.stream().map(Enum::name).toList();
        return statusNames == null
                ? commandRepository.searchAll(project.name(), deviceId, command, from, to, unsorted)
                : commandRepository.searchAllWithStatuses(project.name(), deviceId, command, from, to,
                        statusNames, unsorted);
    }

    /**
     * Supersede one in-flight command (plan Task 4 supersedes in-flight
     * PENDING/SENT alike; spec §7.2's DELETE-before-submit ordering applies to
     * what can still be deleted). Verdicts:
     * <ul>
     *   <li>PENDING with a queue entry — TB DELETE adjudication: DELETED or
     *       NOT_FOUND → SUPERSEDED + superseded_by; ALREADY_DELIVERED
     *       (defensive: TB reports the queued rpc delivered/irreversible) and
     *       FAILED (queue verdict unknown) leave the row untouched and do NOT
     *       block the new command — the delivery window is already occupied
     *       and cannot be withdrawn; with TB's per-device FIFO the fresh
     *       config lands right behind the old one, and 0x39/0x80 are
     *       idempotent device-side writes, so the device converges to the
     *       newest config — which is precisely the supersede business intent
     *       ("latest setting wins"). The row keeps its state; the Reaper
     *       (Task 6) reconciles it from queue-side truth.</li>
     *   <li>SENT — superseded locally WITHOUT a queue call: the frame is
     *       already out and TB DELETE is record-only, it cannot un-send the
     *       delivery.</li>
     *   <li>PENDING without {@code tbRpcId} (never enqueued) — superseded
     *       locally, nothing exists queue-side to delete.</li>
     * </ul>
     */
    private void supersede(DeviceCommand old, Long newCommandId) {
        // Only a PENDING row with a queue entry goes through the TB DELETE
        // adjudication — a successfully deleted entry can no longer
        // surprise-deliver a stale config behind the fresh one.
        if (old.getStatus() != SENT && old.getTbRpcId() != null) {
            CancelResult result = downlinkQueuePort.cancel(old.getTbRpcId());
            if (result == CancelResult.ALREADY_DELIVERED || result == CancelResult.FAILED) {
                log.warn("[Commands] supersede of command {} (rpc {}) left the queue entry in place: {} "
                                + "— new command proceeds; row left for the Reaper to reconcile",
                        old.getId(), old.getTbRpcId(), result);
                return;
            }
            // DELETED or NOT_FOUND: the rpc is out of the queue (NOT_FOUND =
            // already gone — expired/purged; the supersede semantics are met).
        }
        // A SENT old command is superseded locally: its frame is already out
        // and TB DELETE is record-only — it cannot un-send the delivery.
        // Same for a PENDING row without tbRpcId: nothing exists queue-side.
        old.setStatus(SUPERSEDED);
        old.setSupersededBy(newCommandId);
        commandRepository.save(old);
        metrics.transition(SUPERSEDED);
    }

    /**
     * X-Project guard (spec §4): blank/absent header → 400
     * MISSING_PROJECT_HEADER; an unknown project value cannot match any
     * device and answers the same uniform 404 as every other guard failure —
     * never leak which projects exist.
     */
    private static DeviceProject requireProject(String projectHeader) {
        if (projectHeader == null || projectHeader.isBlank()) {
            throw new CommandException(CommandException.Code.MISSING_PROJECT_HEADER,
                    "X-Project header is required (LIVESTOCK|PARKING)");
        }
        try {
            return DeviceProject.valueOf(projectHeader.trim());
        } catch (IllegalArgumentException e) {
            throw new CommandException(CommandException.Code.DEVICE_NOT_FOUND, NOT_FOUND_MESSAGE);
        }
    }

    private static CommandType parseCommandType(String command) {
        if (command == null || command.isBlank()) {
            throw new CommandException(CommandException.Code.COMMAND_NOT_SUPPORTED,
                    "command is required (setTimeSync|setReportConfig)");
        }
        try {
            return CommandType.fromWireName(command.trim());
        } catch (IllegalArgumentException e) {
            throw new CommandException(CommandException.Code.COMMAND_NOT_SUPPORTED, e.getMessage());
        }
    }

    /** Parses the capabilities downlink segment (spec §6); parse failure → 422. */
    private DeviceCaps parseCaps(RegisteredDevice device) {
        String raw = device.getCapabilities();
        try {
            JsonNode caps = objectMapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
            boolean downlink = caps.path("downlink").asBoolean(false);
            Set<String> commands = new HashSet<>();
            JsonNode whitelist = caps.path("commands");
            if (whitelist.isArray()) {
                whitelist.forEach(n -> commands.add(n.asText()));
            }
            return new DeviceCaps(downlink, commands);
        } catch (Exception e) {
            throw new CommandException(CommandException.Code.DEVICE_NOT_DOWNLINK_CAPABLE,
                    "device capabilities are not parseable; downlink state unknown");
        }
    }

    private record DeviceCaps(boolean downlink, Set<String> commands) {}

    private static long resolveTtlSeconds(Integer ttlSeconds) {
        long ttl = ttlSeconds == null ? DEFAULT_TTL_SECONDS : ttlSeconds;
        if (ttl < 1 || ttl > MAX_TTL_SECONDS) {
            // Fail fast instead of silently clamping — a wrongly-scaled TTL
            // (ms vs s) would otherwise expire on the queue unnoticed.
            throw new CommandException(CommandException.Code.PAYLOAD_INVALID,
                    "ttlSeconds must be 1-" + MAX_TTL_SECONDS + " (7d cap, default "
                            + DEFAULT_TTL_SECONDS + "): " + ttl);
        }
        return ttl;
    }

    /**
     * Normalizes the optional {@code X-Operator} header into the
     * {@code device_commands.operator} column (V10): absent/blank →
     * {@code null}; otherwise trimmed, ISO control characters removed (they
     * would otherwise land in an audit column and in log lines), and cut to
     * the column width of 64 code points — never through a surrogate pair,
     * because an unpaired surrogate is not encodable as UTF-8 and would fail
     * the INSERT. The format is deliberately NOT validated: the value is an
     * audit hint supplied by the caller (the console percent-encodes it, API
     * clients may send it raw), not an identity.
     */
    static String normalizeOperator(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder clean = new StringBuilder(raw.length());
        raw.codePoints()
                .filter(cp -> !Character.isISOControl(cp))
                .forEach(clean::appendCodePoint);
        String value = clean.toString().strip();
        if (value.isEmpty()) {
            return null;
        }
        if (value.codePointCount(0, value.length()) <= OPERATOR_MAX) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, OPERATOR_MAX));
    }

    private static void logCancelled(DeviceCommand saved, String cancelOperator) {
        log.info("[Commands] command {} cancelled (requested by: {})",
                saved.getId(), cancelOperator == null ? "unknown operator" : cancelOperator);
    }

    private static int normalizeLimit(Integer limit) {
        if (limit == null || limit < 1) {
            return DEFAULT_PAGE_LIMIT;
        }
        return Math.min(limit, MAX_PAGE_LIMIT);
    }

    private int nextSeq() {
        return Math.floorMod(seqCounter.getAndIncrement(), SEQ_MODULUS);
    }

    private String serializePayload(ReportConfigPayload payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            // Unreachable for a validated record — surfaced as 500 if it ever is.
            throw new IllegalStateException("serializing a validated payload failed", e);
        }
    }

    /** Unwraps Jackson wrapper exceptions down to the informative root message. */
    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.toString();
    }

    private static String summarize(Throwable t) {
        String summary = t.getClass().getSimpleName() + ": "
                + (t.getMessage() != null ? t.getMessage() : t.toString());
        return summary.length() > FAILURE_REASON_MAX
                ? summary.substring(0, FAILURE_REASON_MAX)
                : summary;
    }

    /** Uppercase hex matches the spec §8 notation and the TB payload convention. */
    private static String toHex(byte[] bytes) {
        return HexFormat.of().withUpperCase().formatHex(bytes);
    }

    /**
     * Pageable carrying a raw row offset (spec §4 pagination is offset-based;
     * {@link org.springframework.data.domain.PageRequest} derives the offset
     * from page×size and cannot express offsets that are not a multiple of
     * the page size). The derived query only consumes getOffset/getPageSize/
     * getSort; the page-number plumbing below satisfies the Pageable contract
     * and stays consistent where it is cheap to do so.
     */
    static final class OffsetPageRequest extends AbstractPageRequest {

        private final long offset;
        private final Sort sort;

        OffsetPageRequest(int limit, long offset, Sort sort) {
            super((int) (Math.max(0, offset) / limit), limit);
            this.offset = Math.max(0, offset);
            this.sort = sort == null ? Sort.unsorted() : sort;
        }

        @Override
        public long getOffset() {
            return offset;
        }

        @Override
        public Sort getSort() {
            return sort;
        }

        @Override
        public Pageable next() {
            return new OffsetPageRequest(getPageSize(), offset + getPageSize(), sort);
        }

        @Override
        public Pageable previous() {
            return hasPrevious()
                    ? new OffsetPageRequest(getPageSize(), offset - getPageSize(), sort)
                    : first();
        }

        @Override
        public Pageable previousOrFirst() {
            return previous();
        }

        @Override
        public Pageable first() {
            return new OffsetPageRequest(getPageSize(), 0, sort);
        }

        @Override
        public Pageable withPage(int pageNumber) {
            // Raw-offset semantics: page numbers are not meaningful; keep the
            // offset untouched.
            return this;
        }
    }
}

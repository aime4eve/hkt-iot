package com.hkt.devicehub.application.command;

/**
 * Boundary failure of the command module (plan Task 4). Carries one of the
 * eight machine codes of the frozen REST contract (spec section 4) plus the
 * HTTP status it maps to; the REST layer (Task 5) turns it into the unified
 * {@code {"code","message"}} error carrier — until Task 5 lands, nothing
 * throws it across a controller boundary.
 *
 * <p>Trigger points of every code (spec section 4, plan Task 4):</p>
 * <ul>
 *   <li>{@link Code#DEVICE_NOT_FOUND} (404) — target device missing, device
 *       project differs from the {@code X-Project} header, or (on the
 *       command-id endpoints) the command is missing or belongs to a device
 *       of another project; all shape into one identical 404 so cross-project
 *       existence is never leaked.</li>
 *   <li>{@link Code#COMMAND_NOT_SUPPORTED} (422) — the {@code command} string
 *       is not a known phase-1 command, or it is known but not in the
 *       device's {@code capabilities.commands} whitelist.</li>
 *   <li>{@link Code#DEVICE_NOT_DOWNLINK_CAPABLE} (422) — capabilities JSON
 *       unparseable, {@code downlink} missing/false, or the device has no
 *       ThingsBoard binding (nothing to submit against).</li>
 *   <li>{@link Code#PAYLOAD_INVALID} (422) — payload violates the command's
 *       schema ({@code setReportConfig} validation, non-empty
 *       {@code setTimeSync} payload, runMode=0 carrying slots), or
 *       {@code ttlSeconds} is out of range (1..604800).</li>
 *   <li>{@link Code#COMMAND_ALREADY_DELIVERED} (409) — cancel targeted a
 *       SENT row (local verdict, no TB call — the frame is already out and
 *       cannot be un-sent), or a PENDING row whose TB DELETE defensively
 *       reports the persistent RPC as delivered/irreversible.</li>
 *   <li>{@link Code#COMMAND_TERMINAL} (409) — cancel targeted a command
 *       already in a terminal state; terminal states never revive.</li>
 *   <li>{@link Code#MISSING_PROJECT_HEADER} (400) — the {@code X-Project}
 *       header is absent or blank.</li>
 *   <li>{@link Code#COMMAND_QUEUE_UNAVAILABLE} (503) — queue-side call
 *       failed: on create, the row is already marked FAILED and the client
 *       retries with a NEW command; on cancel, the delete outcome is unknown
 *       and the row stays untouched — cancelling again later is safe.</li>
 * </ul>
 */
public class CommandException extends RuntimeException {

    private final Code code;

    public CommandException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public CommandException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public Code getCode() {
        return code;
    }

    /** HTTP status the REST layer (Task 5) must answer with. */
    public int getHttpStatus() {
        return code.httpStatus;
    }

    /** The eight contract codes (spec section 4); each pins its HTTP status. */
    public enum Code {
        DEVICE_NOT_FOUND(404),
        COMMAND_NOT_SUPPORTED(422),
        DEVICE_NOT_DOWNLINK_CAPABLE(422),
        PAYLOAD_INVALID(422),
        COMMAND_ALREADY_DELIVERED(409),
        COMMAND_TERMINAL(409),
        MISSING_PROJECT_HEADER(400),
        COMMAND_QUEUE_UNAVAILABLE(503);

        private final int httpStatus;

        Code(int httpStatus) {
            this.httpStatus = httpStatus;
        }

        public int httpStatus() {
            return httpStatus;
        }
    }
}

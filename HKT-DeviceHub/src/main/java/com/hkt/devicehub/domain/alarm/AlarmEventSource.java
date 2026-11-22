package com.hkt.devicehub.domain.alarm;

/**
 * Where an alarm event originates (spec §5.6 event-source matrix, V8 CHECK).
 *
 * <ul>
 *   <li>{@link #COMMAND_TERMINAL} — a downlink command reached the terminal
 *       FAILED/EXPIRED state (wired at the transition sites in CommandReaper
 *       and CommandService; UNACKED is deliberately NOT a source — it means
 *       "outcome unknown", not failure, spec §5.1).</li>
 *   <li>{@link #DEVICE_SILENT} — a device stopped reporting (Task 11 silence
 *       monitor; WARN, or CRITICAL for a project-wide silence).</li>
 *   <li>{@link #DEVICE_SILENT_RESOLVED} — a previously-alarming device
 *       received an uplink again (RESOLVED, INFO).</li>
 *   <li>{@link #INTEGRATION} — southbound integration health (e.g.
 *       consecutive_failures threshold, Task 11; CRITICAL).</li>
 * </ul>
 *
 * <p>This set must stay exactly in sync with the CHECK constraint in
 * {@code V8__alarm_events.sql}; AlarmEventStatusTest pins that
 * reconciliation.</p>
 */
public enum AlarmEventSource {
    COMMAND_TERMINAL,
    DEVICE_SILENT,
    DEVICE_SILENT_RESOLVED,
    INTEGRATION
}

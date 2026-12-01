package com.hkt.devicehub.application.command;

import java.util.ArrayList;
import java.util.List;

/**
 * Structured payload of the {@code setReportConfig} (0x39) downlink command
 * (spec section 4 — schema fields are part of the frozen REST contract).
 * Validation runs in the compact constructors so an invalid state is
 * unrepresentable; violations throw {@link IllegalArgumentException} (ticket
 * 4 later wraps it as the {@code PAYLOAD_INVALID} error code).
 * <p>
 * Interval bounds (2026-12-01 user ruling): the platform previously narrowed
 * the firmware's 1–1440 minutes to 10–1440 for battery-life reasons; the
 * floor is now lifted to the firmware range — 1–1440 minutes, hardware
 * confirmed to support 1-minute reporting.
 * <p>
 * runMode=0 with a non-empty {@code slots} list is rejected outright
 * (platform-side rule supplementing the ticket-2 contract, to be recorded in
 * command-api-contract.md): the firmware runMode=0 branch ignores slots
 * entirely, and silently swallowing user-provided fields would make a
 * half-applied payload look successful. Prefer rejection over silent drop.
 */
public record ReportConfigPayload(int runMode, int idleReportIntervalMinutes, List<Slot> slots) {

    /** Firmware-valid and platform-valid run modes (spec section 8). */
    private static final int RUN_MODE_IDLE = 0;
    private static final int RUN_MODE_SCHEDULED = 1;

    /** Platform-narrowed interval bounds; firmware accepts 1–1440 (spec section 8). */
    static final int MIN_INTERVAL_MINUTES = 1;
    static final int MAX_INTERVAL_MINUTES = 1440;

    private static final int MINUTES_PER_DAY = 1440;

    /** A single report window: wall-clock {@code HH:mm} bounds and a report interval. */
    public record Slot(String start, String end, int intervalMinutes) {

        public Slot {
            int startMinutes = parseMinutes(start, "start");
            int endMinutes = parseMinutes(end, "end");
            // Firmware semantics of start==end is a permanent switch that never
            // falls back to idle — the platform rejects it (spec section 8).
            if (startMinutes == endMinutes) {
                throw new IllegalArgumentException(
                        "slot.start must differ from slot.end (firmware treats start==end as a "
                                + "never-fall-back permanent switch): '" + start + "'");
            }
            if (intervalMinutes < MIN_INTERVAL_MINUTES || intervalMinutes > MAX_INTERVAL_MINUTES) {
                throw new IllegalArgumentException(
                        "slot.intervalMinutes must be " + MIN_INTERVAL_MINUTES + "-"
                                + MAX_INTERVAL_MINUTES + " (platform narrowing of firmware 1-1440): "
                                + intervalMinutes);
            }
        }

        /** Minutes of day, computed on demand — format is guaranteed by the constructor. */
        public int startMinutes() {
            return parseMinutes(start, "start");
        }

        public int endMinutes() {
            return parseMinutes(end, "end");
        }

        /**
         * Parses a strict {@code HH:mm} wall-clock string (HH 00–23, MM 00–59,
         * two digits each — the contract field format) into minutes of day.
         * Hand-parsed on purpose: {@code LocalTime.parse} would also accept
         * loose forms like {@code 6:00} or {@code 06:00:30} that the frozen
         * schema does not allow.
         */
        static int parseMinutes(String time, String field) {
            if (time == null || time.length() != 5 || time.charAt(2) != ':') {
                throw new IllegalArgumentException(
                        "slot." + field + " must be a strict HH:mm string: '" + time + "'");
            }
            int hh = parseTwoDigits(time, 0, field);
            int mm = parseTwoDigits(time, 3, field);
            if (hh > 23) {
                throw new IllegalArgumentException(
                        "slot." + field + " hour must be 00-23: '" + time + "'");
            }
            if (mm > 59) {
                throw new IllegalArgumentException(
                        "slot." + field + " minute must be 00-59: '" + time + "'");
            }
            return hh * 60 + mm;
        }

        private static int parseTwoDigits(String time, int off, String field) {
            char hi = time.charAt(off);
            char lo = time.charAt(off + 1);
            if (hi < '0' || hi > '9' || lo < '0' || lo > '9') {
                throw new IllegalArgumentException(
                        "slot." + field + " must be a strict HH:mm string: '" + time + "'");
            }
            return (hi - '0') * 10 + (lo - '0');
        }
    }

    public ReportConfigPayload {
        if (runMode != RUN_MODE_IDLE && runMode != RUN_MODE_SCHEDULED) {
            throw new IllegalArgumentException("runMode must be 0 (idle) or 1 (scheduled): " + runMode);
        }
        if (idleReportIntervalMinutes < MIN_INTERVAL_MINUTES
                || idleReportIntervalMinutes > MAX_INTERVAL_MINUTES) {
            throw new IllegalArgumentException(
                    "idleReportIntervalMinutes must be " + MIN_INTERVAL_MINUTES + "-"
                            + MAX_INTERVAL_MINUTES + " (platform narrowing of firmware 1-1440): "
                            + idleReportIntervalMinutes);
        }
        List<Slot> given = slots == null ? List.of() : slots;
        for (Slot slot : given) {
            if (slot == null) {
                throw new IllegalArgumentException("slots must not contain null elements");
            }
        }
        // Platform-side supplement to the ticket-2 contract (class javadoc):
        // reject instead of silently dropping fields the firmware would ignore.
        if (runMode == RUN_MODE_IDLE && !given.isEmpty()) {
            throw new IllegalArgumentException(
                    "slots must be empty when runMode=0 (firmware ignores slots in idle mode): "
                            + given.size() + " given");
        }
        if (runMode == RUN_MODE_SCHEDULED) {
            if (given.isEmpty()) {
                throw new IllegalArgumentException(
                        "slots is required with 1-2 entries when runMode=1");
            }
            if (given.size() > 2) {
                throw new IllegalArgumentException(
                        "slots accepts at most 2 entries (two hardware slots): " + given.size());
            }
            validateNoOverlap(given);
        }
        // Compact-constructor normalization: reassign the parameter (not
        // this.slots — the field copy is implicit at the end of the compact form).
        slots = List.copyOf(given);
    }

    /**
     * True when the payload carries an explicit second slot; a single slot is
     * replicated into slot 2 by the encoder (same-value slot never re-triggers
     * — firmware dispatches slot 2 in an else-if branch).
     */
    public boolean hasSecondSlot() {
        return runMode == RUN_MODE_SCHEDULED && slots.size() == 2;
    }

    /**
     * Expands each slot across midnight into half-open [from, to) segments on
     * the 0..1440 minute line and rejects any cross-slot overlap. A wrap slot
     * (start &gt; end, e.g. 20:00-06:00) contributes [start,1440) and [0,end);
     * the two segments of one wrap slot never overlap each other because the
     * slot itself has start &gt; end. Touching endpoints are half-open and
     * therefore legal (spec section 4 example: 06:00-20:00 next to
     * 20:00-06:00).
     */
    private static void validateNoOverlap(List<Slot> slots) {
        List<int[]> segments = new ArrayList<>();
        for (Slot slot : slots) {
            int startMinutes = slot.startMinutes();
            int endMinutes = slot.endMinutes();
            if (startMinutes < endMinutes) {
                segments.add(new int[]{startMinutes, endMinutes});
            } else {
                segments.add(new int[]{startMinutes, MINUTES_PER_DAY});
                segments.add(new int[]{0, endMinutes});
            }
        }
        for (int i = 0; i < segments.size(); i++) {
            for (int j = i + 1; j < segments.size(); j++) {
                int[] a = segments.get(i);
                int[] b = segments.get(j);
                if (a[0] < b[1] && b[0] < a[1]) {
                    throw new IllegalArgumentException(
                            "slots overlap after midnight expansion: '" + slots.get(0).start()
                                    + "-" + slots.get(0).end() + "' vs '" + slots.get(1).start()
                                    + "-" + slots.get(1).end() + "'");
                }
            }
        }
    }
}

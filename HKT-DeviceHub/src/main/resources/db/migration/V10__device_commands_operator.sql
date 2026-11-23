-- Operator trace for downlink commands (console-command-send design §8 #2).
-- Written once at creation from the optional X-Operator request header.
-- Nullable on purpose: ticket-2 clients do not send the header yet and the
-- REST surface has no authentication (spec §10.1) — the value is an audit
-- hint supplied by the caller, not an identity proof.
ALTER TABLE device_commands ADD COLUMN operator VARCHAR(64) NULL;
COMMENT ON COLUMN device_commands.operator IS
    'operator = X-Operator header at creation (auditable issuer); cancel operator not recorded this phase';

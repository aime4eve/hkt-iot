-- Device downlink commands (spec §5.2, golden source — applied verbatim).
-- State machine (spec §5.1): PENDING → SENT → ACKED/UNACKED; PENDING →
-- FAILED/EXPIRED/CANCELLED/SUPERSEDED. Terminal states are final; retry is a
-- new command. UNACKED means "outcome unknown", not failure.
-- P-1: registered_devices is NOT altered here — expected_report_interval_seconds
-- already exists (V3, INT NOT NULL DEFAULT 3600).
CREATE TABLE device_commands (
    id             BIGSERIAL PRIMARY KEY,
    device_id      BIGINT NOT NULL REFERENCES registered_devices(id),
    command        VARCHAR(64) NOT NULL,
    payload        JSONB NOT NULL DEFAULT '{}',
    status         VARCHAR(16) NOT NULL DEFAULT 'PENDING'
                   CHECK (status IN ('PENDING','SENT','ACKED','UNACKED','FAILED','EXPIRED','CANCELLED','SUPERSEDED')),
    tb_rpc_id      UUID,                -- ThingsBoard persistent RPC id (source of truth for the online queue)
    correlation_id VARCHAR(64),         -- audit id: downlink frame seq, for after-the-fact checks (not a match key, see spec 5.3)
    scheduled_at   TIMESTAMPTZ,         -- NULL = immediate (reserved for later phases)
    expected_interval_at_creation BIGINT NOT NULL,  -- snapshot of the device expected interval (s) at command creation; first term of the ACK window formula (v3.2)
    sent_at        TIMESTAMPTZ,         -- TB DELIVERED timestamp
    acked_at       TIMESTAMPTZ,
    failure_reason VARCHAR(256),
    superseded_by  BIGINT REFERENCES device_commands(id),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_device_commands_device ON device_commands (device_id, created_at DESC);
CREATE INDEX idx_device_commands_tbrpc  ON device_commands (tb_rpc_id);
-- No per-device unique active-command index (spec v2 removed it): several
-- commands may be in flight per device; delivery ordering is TB actor's job.

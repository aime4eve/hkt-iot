-- Alarm events single table (spec §5.6 v3.1/v3.2, plan Task 10) — the
-- DeviceHub side of the layered notification design: DeviceHub PRODUCES and
-- persists alarm events and publishes NOTIFY_REQUEST to RocketMQ; severity
-- routing, at-least-once delivery and channel plugins belong to the L2
-- svc-base notification center (l2/svc-suite#2). Every alarm is persisted
-- FIRST (audit floor: "先落库再发布"), then published.
--
-- status semantics (spec §5.6 v3.2):
--   PENDING    = persisted, not yet published — includes the MQ-degraded
--                state (broker down / notify disabled): the row is the
--                durable trace a later reconciliation can pick up.
--   PUBLISHED  = NOTIFY_REQUEST publish succeeded. IM reachability is L2's
--                concern and is unknowable here by design.
--   AGGREGATED = merged by the publish-side storm aggregation (dedup-key +
--                max-per-minute=10, spec §5.6); row kept, message suppressed.
--   SUPPRESSED = rate-limit suppression — schema-reserved only; Task 10 has
--                no SUPPRESSED producer (aggregation produces AGGREGATED).
--
-- No dedup_key column (plan Task 10, P-3 single-instance ruling): the storm
-- aggregation window lives in the publisher's process memory, keyed by the
-- NOTIFY_REQUEST dedup-key; idx_alarm_events_source_device below serves the
-- recent-count query that re-seeds that window after a restart.
--
-- device_id carries NO foreign key on purpose: alarm rows are audit records
-- and must outlive device lifecycle actions (registered_devices is otherwise
-- soft-deleted via status, but an audit trail must not depend on that).
CREATE TABLE alarm_events (
    id         BIGSERIAL PRIMARY KEY,
    source     VARCHAR(32) NOT NULL
               CHECK (source IN ('COMMAND_TERMINAL','DEVICE_SILENT','DEVICE_SILENT_RESOLVED','INTEGRATION')),
    severity   VARCHAR(16) NOT NULL CHECK (severity IN ('INFO','WARN','CRITICAL')),
    device_id  BIGINT,             -- nullable: platform-scoped sources (INTEGRATION) have no device
    project    VARCHAR(16)         -- nullable: denormalized owner project, when known
               CHECK (project IN ('LIVESTOCK','PARKING')),
    title      VARCHAR(256) NOT NULL,
    detail     JSONB,              -- structured per-source context (see AlarmEventPublisher)
    status     VARCHAR(16) NOT NULL DEFAULT 'PENDING'
               CHECK (status IN ('PENDING','PUBLISHED','AGGREGATED','SUPPRESSED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_alarm_events_source_device ON alarm_events (source, device_id, created_at DESC);
-- MR-4 review C1: the project-wide CRITICAL dedup query filters
-- source+project+created_at (device_id IS NULL) — served by this index.
CREATE INDEX idx_alarm_events_source_project ON alarm_events (source, project, created_at DESC);

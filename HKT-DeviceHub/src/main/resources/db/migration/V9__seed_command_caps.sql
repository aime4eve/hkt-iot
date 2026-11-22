-- Dev seed for the downlink command module (plan Task 8): one test TRACKER
-- carrying a full capabilities downlink segment so the command flows can be
-- exercised right after deployment (spec §6; plan §6 smoke prerequisite).
--
-- Environment neutrality — this row is a DEMO object, not a real device:
--   - dev_eui is an explicit test value; unique on (project, dev_eui) per V1.
--   - tb_device_id stays NULL ON PURPOSE: a migration must never couple to a
--     real TB device UUID. The dev runbook (docs/runbook-device-commands.md
--     §9) holds the one-line UPDATE that binds this row to the real test
--     device; that binding is a hard prerequisite of the plan §6 smoke (the
--     API answers 422 DEVICE_NOT_DOWNLINK_CAPABLE on an unbound device).
--   - expected_report_interval_seconds = 60 keeps the TRACKER default that
--     provisioning would seed (R-06, V3 header comment: tracker 60). For a
--     seed row this is the "wrong value" of plan §2 P-1 — intentional: the
--     first ACKED setReportConfig write-back corrects it, which is exactly
--     the correction flow this demo object exists to show.
--   - status = ACTIVE is the literal DeviceProvisioningService sets on a
--     successful registration (RegistrationStatus: PENDING/ACTIVE/FAILED/
--     DECOMMISSIONED) — the shape of a legally provisioned row.
--   - capabilities is the spec §6 downlink segment; fPort 10 is the D2=B
--     default, M0 final ruling updates the seed with one UPDATE (plan §4).
INSERT INTO registered_devices
    (dev_eui, tb_device_id, project, device_type,
     expected_report_interval_seconds, capabilities, status)
VALUES
    ('TESTTRACKER00000001',
     NULL,
     'LIVESTOCK',
     'TRACKER',
     60,
     '{"downlink":true,"deviceClass":"A","fPort":10,"commands":["setTimeSync","setReportConfig"]}'::jsonb,
     'ACTIVE')
ON CONFLICT (project, dev_eui) DO NOTHING;

-- Version-order note (plan Task 8 ruling): V8 (alarm_events) is added later
-- by plan Task 10. A FRESH database applies Flyway migrations in version
-- order V8 → V9 normally. A database that has ALREADY applied V9 and only
-- then receives V8 triggers a Flyway out-of-order rejection (out-of-order is
-- disabled by default). Therefore this repository's migrations are applied
-- exactly ONCE — at deployment time after all plan tasks are complete — and
-- never incrementally against a database that already ran this file.

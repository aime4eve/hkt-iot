-- 2026-12-01 ruling: every device is downlink-capable by default. Backfill
-- existing rows whose capabilities is the empty object (or NULL) with the
-- same defaults DeviceProvisioningService now applies at registration:
-- TRACKER gets the full downlink segment incl. the phase-1 command
-- whitelist; every other type gets the downlink segment without commands.
-- Caller-supplied / previously-seeded segments are never touched.
UPDATE registered_devices
SET capabilities = '{"downlink":true,"deviceClass":"A","fPort":10,"commands":["setTimeSync","setReportConfig"]}'::jsonb
WHERE device_type = 'TRACKER'
  AND (capabilities IS NULL OR capabilities = '{}'::jsonb);

UPDATE registered_devices
SET capabilities = '{"downlink":true,"deviceClass":"A"}'::jsonb
WHERE (device_type IS NULL OR device_type <> 'TRACKER')
  AND (capabilities IS NULL OR capabilities = '{}'::jsonb);

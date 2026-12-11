-- December 2026: the condor has used 75% of its monthly loss limit; no new condors until January.
UPDATE core_settings
SET value = (COALESCE(NULLIF(value, ''), '{}')::jsonb || '{"pausedUntil": "2027-01-01"}'::jsonb)::text,
    updated_at = now()
WHERE setting_key = 'RANGE_EXPIRY_CONDOR';

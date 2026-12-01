-- Earlier seeds insert explicit ids, leaving the id sequence behind, so the next insert without an
-- id (V31) fails on a fresh database. Existing databases are already past V31 and skip this.
SELECT setval(pg_get_serial_sequence('strategies', 'id'), GREATEST((SELECT COALESCE(MAX(id), 1) FROM strategies), 1));

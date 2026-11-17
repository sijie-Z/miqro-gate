-- #1394: startup recovery used to sweep every PENDING/RUNNING reconciliation
-- report into FAILED with no ownership test. The single-process premise behind
-- that ("runs execute only in this process", #451) breaks the moment a second
-- control-plane replica boots: its recovery marked the first replica's live run
-- FAILED, the re-upload dedupe (which excludes FAILED so a truly failed bill
-- stays re-runnable) then treated the bill as never imported, and one upload
-- identity landed as two reports / doubled detail rows.
--
-- Ownership is now the session-level pg_advisory_lock each run holds for its
-- whole lifetime (class id 'RECO', per-run component derived from report_id —
-- a different key space from the single-arg pg_advisory_xact_lock used by
-- findOrCreateReport / the audit chain). Startup recovery probes the lock:
-- acquiring it = true zombie (the owning session is gone, released server-side),
-- failing to acquire = a neighbour replica is actively running it, leave alone.
--
-- This column stores each report's lock key at creation so recovery can probe
-- per row without recomputing anything from row contents. bigint: the two-arg
-- form takes int4/int4, and the packed (class, crc32(report_id)) pair is
-- re-derived from the UUID at probe time — the column only carries what the
-- row was created with, so recovery reads a value, not a truth.
--
-- Backfill: rows written before this migration have no key and no possible live
-- owner (every pre-upgrade run died with the old process), so NULL keys recover
-- as zombies exactly like pre-#1394 recovery did. An explicit legacy constant
-- is NOT used: a future run could legitimately hold that key and would then be
-- wrongly spared, whereas NULL means "never owned, always a zombie".
ALTER TABLE reconciliation_reports ADD COLUMN run_lock_key bigint;

COMMENT ON COLUMN reconciliation_reports.run_lock_key IS
    '#1394 session-level advisory run-lock key ((class, crc32(report_id)) packed); NULL = row predates run ownership, recovery treats it as a zombie';

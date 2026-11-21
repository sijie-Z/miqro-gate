#!/usr/bin/env bash
# MiQroKey backup-job entrypoint (#479): resolves the *_FILE secret convention
# for the database password, then runs the backup once per day at/after 02:00
# local time (TZ comes from the environment; compose sets Asia/Shanghai).
#
# Stamp & retry (#1390): the stamp file records the day a backup SUCCEEDED and
# is written only after the backup script exits 0 — the pre-#1390 entrypoint
# stamped before running, so the 02:00 attempt was the only chance a failed
# day ever got while its comment claimed the stamp "marks the day as done".
# A failed day is retried on a stepped backoff: first retry after
# MIQROKEY_BACKUP_RETRY_STEP seconds (default 600), doubling per further
# failure, capped at 1h, reset by the next success — a persistent failure
# costs at most one pg_dump and one webhook post per hour, and the next day's
# 02:00 window starts fresh regardless of how the previous day went. #1396
# separately fixed the log line collapsing every failure to rc=0; the rc
# capture below stays first in the failure branch, before any command
# substitution, so that fix keeps holding.
#
# Overrides (test seams for test-backup-entrypoint-retry.sh; compose sets
# none of them, so production paths are exactly the literals below):
#   MIQROKEY_BACKUP_STAMP      stamp file (default /var/backups/miqrokey/.last_success)
#   MIQROKEY_BACKUP_SCRIPT     backup script (default /opt/miqrokey/backup/miqrokey-backup.sh)
#   MIQROKEY_BACKUP_RETRY_STEP first retry delay in seconds (default 600)
#
# The stamp was named .last_run under the old write-first policy; nothing
# reads that name anymore and a leftover file from a pre-#1390 deployment is
# inert (an upgrade day gets one extra attempt at worst, never a skipped one).
set -euo pipefail

resolve_secret() {
  local base="$1" file
  file="$(eval "printf '%s' \"\${${base}_FILE:-}\"")"
  if [ -n "$file" ] && [ -f "$file" ]; then
    eval "export ${base}=\"\$(cat \"$file\")\""
  fi
}
resolve_secret MIQROKEY_DB_PASSWORD

STAMP="${MIQROKEY_BACKUP_STAMP:-/var/backups/miqrokey/.last_success}"
BACKUP_SCRIPT="${MIQROKEY_BACKUP_SCRIPT:-/opt/miqrokey/backup/miqrokey-backup.sh}"

RETRY_STEP="${MIQROKEY_BACKUP_RETRY_STEP:-600}"
case "$RETRY_STEP" in ''|*[!0-9]*) RETRY_STEP=600 ;; esac
RETRY_BASE="$RETRY_STEP"

last_day=""
while true; do
  today="$(date +%F)"
  if [ "$today" != "$last_day" ]; then
    RETRY_STEP="$RETRY_BASE"
    last_day="$today"
  fi
  if [ "$(date +%H%M)" -ge 0200 ] && [ "$(cat "$STAMP" 2>/dev/null || true)" != "$today" ]; then
    echo "[backup] $(date) starting daily backup"
    rc=0
    bash "$BACKUP_SCRIPT" || rc=$?
    if [ "$rc" -eq 0 ]; then
      echo "$today" > "$STAMP"
      echo "[backup] $(date) done"
      RETRY_STEP="$RETRY_BASE"
    else
      echo "[backup] $(date) FAILED rc=$rc (webhook notification handled by the script)"
      sleep "$RETRY_STEP"
      RETRY_STEP=$((RETRY_STEP * 2))
      if [ "$RETRY_STEP" -gt 3600 ]; then RETRY_STEP=3600; fi
      continue
    fi
  fi
  sleep 60
done

#!/usr/bin/env bash
# Behavioural test for deploy/docker/backup-entrypoint.sh — the stamp/retry
# policy (#1390). No docker needed: the entrypoint is a plain shell script and
# its policy under test — which day gets stamped, and how soon a failed day is
# retried — is pure bash, driven here by a scripted clock and a recording
# sleep shim instead of real time.
#
# The sibling test-backup-entrypoint.sh (docker) pins the log wording against
# the real image; it answered "#1390 collapsed rc to 0". This one answers
# "when does the stamp land, and does a failed day get another try" —
# questions ShellCheck cannot ask (all of it is valid syntax) and docker does
# not help with (the clock is the subject).
#
# Mechanics: the date shim pops one epoch per call from a queue file and
# computes the output with the real date binary (date -u -d "@$epoch"), so
# +%F/%H%M/log strings behave exactly like production. A gated loop iteration
# consumes 4 ticks (date +%F, date +%H%M, and one free-form date in each log
# line); a closed-gate iteration consumes 2. When the queue runs dry the shim
# writes a sentinel and blocks; the harness kills the entrypoint the moment it
# sees the sentinel, so every case stops at an exact tick. The sleep shim only
# records its argument — the backoff schedule is asserted from what was slept,
# never from wall time.
#
# Run: bash deploy/docker/test-backup-entrypoint-retry.sh
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
SCRIPT="$HERE/backup-entrypoint.sh"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

REAL_DATE_BIN=$(command -v date)
REAL_SLEEP_BIN=$(command -v sleep)

FAILURES=0
CASES=0

check() {  # <description> <1 = passed>
  CASES=$((CASES + 1))
  if [ "$2" = 1 ]; then
    echo "  PASS  $1"
  else
    echo "  FAIL  $1"
    FAILURES=$((FAILURES + 1))
  fi
}

# count_in <file> <anchored-pattern>: match count, 0 when absent
count_in() {
  local n
  n=$(grep -c "$2" "$1" 2>/dev/null || true)
  printf '%s' "${n:-0}"
}

# run_case <name> <queue-file> <stub-pass-from> [stamp-path]
# Launches the real entrypoint with the shimmed clock, waits until it has
# consumed the whole queue, kills it, and leaves $WORK/{sleeps,log,stamp,
# stub-called} for the assertions.
run_case() {
  local name="$1" queue="$2" pass_from="$3" stamp="${4:-$WORK/stamp}" i

  : > "$WORK/sleeps"
  : > "$WORK/log"
  : > "$WORK/stub-called"
  # The stamp under test must start absent every time — a leftover from the
  # previous case would keep the daily gate shut for the whole day it names.
  # (A case seeding its own files, like the .last_run of the upgrade case,
  # creates them after this line.)
  rm -f "$WORK/done" "$stamp" "$WORK/stamp"

  # Clock shim: one epoch per call, real date semantics. Called without a
  # format (the free-form date inside the log lines) it prints the default
  # ctime form, same as production.
  cat > "$WORK/shim/date" <<SHIM
#!/usr/bin/env bash
line=\$(head -n 1 "$queue" 2>/dev/null || true)
if [ -n "\$line" ]; then
  tail -n +2 "$queue" > "$queue.next" && mv -f "$queue.next" "$queue"
  if [ \$# -gt 0 ]; then
    exec "$REAL_DATE_BIN" -u -d "@\$line" "\$1"
  fi
  exec "$REAL_DATE_BIN" -u -d "@\$line"
fi
if [ ! -e "$WORK/done" ]; then : > "$WORK/done"; fi
exec "$REAL_SLEEP_BIN" 15
SHIM

  # Sleep shim: record only.
  cat > "$WORK/shim/sleep" <<SHIM
#!/usr/bin/env bash
printf '%s\n' "\$1" >> "$WORK/sleeps"
SHIM

  # Backup stub: fails until its STUB_PASS_FROM-th call, then succeeds.
  cat > "$WORK/stub" <<STUB
#!/usr/bin/env bash
n=\$((\$(wc -l < "$WORK/stub-called" 2>/dev/null || echo 0) + 1))
printf 'called\n' >> "$WORK/stub-called"
if [ "\$n" -ge "\${STUB_PASS_FROM:-1}" ]; then exit 0; fi
exit 1
STUB

  env TZ=UTC STUB_PASS_FROM="$pass_from" \
    MIQROKEY_BACKUP_STAMP="$stamp" \
    MIQROKEY_BACKUP_SCRIPT="$WORK/stub" \
    PATH="$WORK/shim:$PATH" \
    bash "$SCRIPT" >> "$WORK/log" 2>&1 &
  EP_PID=$!

  # The entrypoint reaches the empty queue in well under a second on Linux;
  # Windows process spawn is ~10x slower, so allow 30s before calling it lost.
  # shellcheck disable=SC2034  # loop counter, only tested for exhaustion
  for i in $(seq 1 150); do
    [ -e "$WORK/done" ] && break
    sleep 0.2
  done
  if [ ! -e "$WORK/done" ]; then
    kill "$EP_PID" 2>/dev/null || true
    wait "$EP_PID" 2>/dev/null || true
    echo "  FAIL  $name: entrypoint never consumed the clock queue (log below)" >&2
    cat "$WORK/log" >&2
    FAILURES=$((FAILURES + 1))
    return 1
  fi
  # Grace: the sentinel means the queue is drained; give the entrypoint a
  # beat to flush its last log line before the kill.
  sleep 0.3
  kill "$EP_PID" 2>/dev/null || true
  wait "$EP_PID" 2>/dev/null || true
  # The blocked date shim is orphaned by the kill; shorten its life if pkill
  # exists (it would otherwise linger up to 15s).
  if command -v pkill >/dev/null 2>&1; then
    pkill -f "$WORK/shim/date" 2>/dev/null || true
  fi
}

# make_queue <file> <epoch>... — each epoch becomes one tick; repeat an epoch
# once per date call that should see it (4 per gated iteration, 2 per idle one).
make_queue() {
  local f="$1"; shift
  : > "$f"
  local e
  for e in "$@"; do printf '%s\n' "$e" >> "$f"; done
}

mkdir -p "$WORK/shim"

# UTC epochs behind the fixtures:
#   1790043000 = 2026-09-22 02:10   1790043600 = 2026-09-22 02:20
#   1790044800 = 2026-09-22 02:40   1790121000 = 2026-09-22 23:50
#   1790128200 = 2026-09-23 01:50   1790129400 = 2026-09-23 02:10

echo "== stamp only after success: fail 02:10, retry 02:20 (backoff 600), ok =="
Q="$WORK/q1"
make_queue "$Q" \
  1790043000 1790043000 1790043000 1790043000 \
  1790043600 1790043600 1790043600 1790043600
run_case "stamp-after-success" "$Q" 2 || true
check "the backup ran exactly twice (initial + retry)" \
  "$([ "$(count_in "$WORK/stub-called" called)" = 2 ] && echo 1 || echo 0)"
check "the stamp records the day of the successful attempt" \
  "$([ -f "$WORK/stamp" ] && grep -qFx '2026-09-22' "$WORK/stamp" && echo 1 || echo 0)"
check "the first retry waited 600s (the default RETRY_STEP)" \
  "$([ "$(count_in "$WORK/sleeps" '^600$')" = 1 ] && echo 1 || echo 0)"
check "the failed attempt logged its real code (FAILED rc=1)" \
  "$([ "$(count_in "$WORK/log" 'FAILED rc=1')" = 1 ] && echo 1 || echo 0)"
check "the success logged done" \
  "$([ "$(count_in "$WORK/log" ' done$')" = 1 ] && echo 1 || echo 0)"

echo "== backoff doubles within a day: fail 02:10, fail 02:20, ok 02:40 =="
Q="$WORK/q2"
make_queue "$Q" \
  1790043000 1790043000 1790043000 1790043000 \
  1790043600 1790043600 1790043600 1790043600 \
  1790044800 1790044800 1790044800 1790044800
run_case "backoff-doubles" "$Q" 3 || true
check "the backup ran exactly three times" \
  "$([ "$(count_in "$WORK/stub-called" called)" = 3 ] && echo 1 || echo 0)"
check "the waits were 600 then 1200" \
  "$([ "$(count_in "$WORK/sleeps" '^600$')" = 1 ] && [ "$(count_in "$WORK/sleeps" '^1200$')" = 1 ] && echo 1 || echo 0)"
check "both failures logged FAILED rc=1" \
  "$([ "$(count_in "$WORK/log" 'FAILED rc=1')" = 2 ] && echo 1 || echo 0)"
check "the stamp records the day" \
  "$([ -f "$WORK/stamp" ] && grep -qFx '2026-09-22' "$WORK/stamp" && echo 1 || echo 0)"

echo "== the backoff resets at the day boundary (no cross-day doubling) =="
Q="$WORK/q3"
# day1 23:50 fail; day2 01:50 poll (closed gate); day2 02:10 fail.
make_queue "$Q" \
  1790121000 1790121000 1790121000 1790121000 \
  1790128200 1790128200 \
  1790129400 1790129400 1790129400 1790129400
run_case "day-rollover" "$Q" 999 || true
check "the backup ran on day1 and again on day2 (2 attempts)" \
  "$([ "$(count_in "$WORK/stub-called" called)" = 2 ] && echo 1 || echo 0)"
check "day2's retry waited 600 again, not the doubled 1200" \
  "$([ "$(count_in "$WORK/sleeps" '^600$')" = 2 ] && [ "$(count_in "$WORK/sleeps" '^1200$')" = 0 ] && echo 1 || echo 0)"
check "the pre-window poll on day2 slept the 60s idle step" \
  "$([ "$(count_in "$WORK/sleeps" '^60$')" = 1 ] && echo 1 || echo 0)"
check "the log shows two gated attempts" \
  "$([ "$(count_in "$WORK/log" 'starting daily backup')" = 2 ] && echo 1 || echo 0)"
check "a never-succeeding day writes no stamp" \
  "$([ ! -f "$WORK/stamp" ] && echo 1 || echo 0)"

echo "== each successful day runs and stamps its own day =="
Q="$WORK/q4"
# day1 02:10 ok; day1 02:20 poll; day1 23:50 poll; day2 02:10 ok.
make_queue "$Q" \
  1790043000 1790043000 1790043000 1790043000 \
  1790043600 1790043600 \
  1790121000 1790121000 \
  1790129400 1790129400 1790129400 1790129400
run_case "two-day-success" "$Q" 1 || true
check "the backup ran once per day (2 runs)" \
  "$([ "$(count_in "$WORK/stub-called" called)" = 2 ] && echo 1 || echo 0)"
check "both successes logged done" \
  "$([ "$(count_in "$WORK/log" ' done$')" = 2 ] && echo 1 || echo 0)"
check "the stamp records the latest successful day" \
  "$([ -f "$WORK/stamp" ] && grep -qFx '2026-09-23' "$WORK/stamp" && echo 1 || echo 0)"
check "no day ran its backup twice" \
  "$([ "$(count_in "$WORK/log" 'starting daily backup')" = 2 ] && echo 1 || echo 0)"

echo "== a pre-#1390 .last_run leftover in the stamp dir is inert =="
Q="$WORK/q5"
# WORK stands in for the backup volume: the upgrade carries a .last_run file
# naming today (written by the old write-first entrypoint), while the new
# stamp (.last_success) does not exist yet. The old name must neither gate nor
# be written: the day runs, and the new stamp lands beside the old file.
make_queue "$Q" 1790043000 1790043000 1790043000 1790043000
printf '2026-09-22\n' > "$WORK/.last_run"
run_case "stale-lastrun" "$Q" 1 "$WORK/.last_success" || true
check "the upgrade day still ran its backup despite the old-name stamp" \
  "$([ "$(count_in "$WORK/stub-called" called)" = 1 ] && echo 1 || echo 0)"
check "the new stamp was written" \
  "$([ -f "$WORK/.last_success" ] && grep -qFx '2026-09-22' "$WORK/.last_success" && echo 1 || echo 0)"
check "the old .last_run file was left untouched" \
  "$([ "$(cat "$WORK/.last_run")" = "2026-09-22" ] && echo 1 || echo 0)"

echo "== before 02:00: nothing runs, nothing stamps =="
Q="$WORK/q6"
make_queue "$Q" 1790128200 1790128200
run_case "before-window" "$Q" 1 || true
check "the backup never ran" \
  "$([ ! -s "$WORK/stub-called" ] && echo 1 || echo 0)"
check "no stamp was written" \
  "$([ ! -f "$WORK/stamp" ] && echo 1 || echo 0)"

if [ "$FAILURES" -eq 0 ]; then
  echo "backup entrypoint stamp/retry policy: $CASES/$CASES checks passed"
else
  echo "backup entrypoint stamp/retry policy: $((CASES - FAILURES))/$CASES checks passed" >&2
  exit 1
fi

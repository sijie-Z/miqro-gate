#!/usr/bin/env bash
# Manifest-integrity tests for miqrokey-backup.sh, no database required.
#
# The manifest write is an external command (busybox sha256sum) whose stdout is
# redirected into $MANIFEST. busybox sha256sum does not notice a failed write
# to stdout — on ENOSPC it returned 0 and left a 0-byte manifest — and `set -e`
# never sees the redirection failure, so a disk-full landing on exactly that
# line used to produce "backup ok", exit 0 and an artifact that verify and
# restore both reject as "checksum mismatch" (#1438).
#
# Simulating ENOSPC on the manifest write with real disk exhaustion needs a
# size-capped filesystem (tmpfs), which this repo's Windows dev hosts do not
# have. The failure surface is the same either way: whatever the cause, the
# manifest on disk does not carry the archive's checksum. So the tests inject
# that surface directly — a sha256sum that writes nothing / writes a truncated
# line / lies about the checksum — and assert the script's contract:
#
#   exit 1, no archive and no manifest left behind, no "backup ok" claim,
#   and the failure path also runs when the webhook is dead (#1402 interplay).
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

KEY_FILE="$WORK/key"
printf '%s' "$(openssl rand -base64 32)" > "$KEY_FILE"
chmod 400 "$KEY_FILE"

# A port nothing listens on; the same guard as test-exit-codes.sh.
DEAD_HOOK="http://127.0.0.1:9/miqrokey-hook"
if curl -s --max-time 5 -o /dev/null "$DEAD_HOOK"; then
  echo "FAIL: $DEAD_HOOK answered; this test needs an unreachable webhook" >&2
  exit 1
fi
echo "control: $DEAD_HOOK confirmed unreachable (curl could not connect)"

# -- mock binaries ----------------------------------------------------------
# Every mock sha256sum shares one honest core: with a file argument it hashes
# that file's bytes, otherwise stdin (the script hashes the archive on stdin
# when it verifies). On top of the core, each variant bends the output:
#
# bin-empty  : writes nothing at all — the ENOSPC result surface on busybox:
#              rc 0, zero-byte manifest.
# bin-trunc  : writes only the first byte of the hash — partial write.
# bin-wrong  : writes a different hash — a lying manifest; guards that the
#              check is by content, not by "the file is there".
# bin-real   : honest — the control case must exercise the healthy path with
#              a genuine manifest.
#
# (The host may not ship sha256sum/pg_dump at all, so the dump is mocked too;
# all cases thus exercise the identical pipeline except the bent output.)
HASHCORE='#!/usr/bin/env bash
if [ $# -ge 1 ]; then
  # Manifest-write side: hash the file, then hand over to the bend.
  HOLDCORE=$(openssl dgst -sha256 -hex -r -- "$1" | cut -d" " -f1); name="$1"
  BEND=1
else
  # Verification side (stdin): the real tool hashes stdin honestly — busybox
  # only lies about *writing its stdout*, never about hashing. Always emit
  # the true hash so the bend only affects the manifest write.
  tmp=$(mktemp)
  cat > "$tmp"
  openssl dgst -sha256 -hex -r -- "$tmp" | cut -d" " -f1 | tr -d "\n"
  printf "  -\n"
  rm -f "$tmp"
  exit 0
fi
'
mksha() { # mksha <dir> <bend-snippet>
  mkdir -p "$1"
  cp "$WORK/bin/pg_dump" "$1/pg_dump"
  {
    printf '%s\n' "$HASHCORE"
    cat <<'BEND'
# bend: $HOLDCORE holds the real hash; emit the variant's output and exit 0.
BEND
    printf '%s\n' "$2"
  } > "$1/sha256sum"
  chmod +x "$1/pg_dump" "$1/sha256sum"
}

mkdir -p "$WORK/bin"
cat > "$WORK/bin/pg_dump" <<'WRAP'
#!/usr/bin/env bash
printf 'MOCK-DUMP-%s\n' "$(date +%s)"
WRAP
chmod +x "$WORK/bin/pg_dump"

mksha "$WORK/bin-empty" 'exit 0'
mksha "$WORK/bin-trunc" 'printf "%s" "${HOLDCORE:0:1}"; exit 0'
mksha "$WORK/bin-wrong" 'printf "%s  lied\n" "${HOLDCORE%?}0"; exit 0'
mksha "$WORK/bin-real"  'printf "%s  %s\n" "$HOLDCORE" "$name"; exit 0'
chmod +x "$WORK"/bin-*/pg_dump "$WORK"/bin-*/sha256sum

# run_backup <bin-dir|-> <out-dir> <webhook-url>
# "-" means: do not touch PATH (use the host's real binaries). Otherwise the
# given dir is prepended to PATH. Prints the script's exit code on stdout;
# output goes to $WORK/run.log.
run_backup() {
  local bindir="$1" out="$2" hook="$3" rc=0
  mkdir -p "$out"
  if [ "$bindir" = "-" ]; then
    MIQROKEY_BACKUP_PATH="$out" \
    MIQROKEY_BACKUP_KEY_FILE="$KEY_FILE" \
    MIQROKEY_DB_URL="jdbc:postgresql://127.0.0.1:5432/miqrokey" \
    MIQROKEY_BACKUP_WEBHOOK_URL="$hook" \
      bash "$HERE/miqrokey-backup.sh" >"$WORK/run.log" 2>&1 || rc=$?
  else
    MIQROKEY_BACKUP_PATH="$out" \
    MIQROKEY_BACKUP_KEY_FILE="$KEY_FILE" \
    MIQROKEY_DB_URL="jdbc:postgresql://127.0.0.1:5432/miqrokey" \
    MIQROKEY_BACKUP_WEBHOOK_URL="$hook" \
    PATH="$bindir:$PATH" \
      bash "$HERE/miqrokey-backup.sh" >"$WORK/run.log" 2>&1 || rc=$?
  fi
  printf '%s' "$rc"
}

fail() {
  echo "FAIL: $1" >&2
  echo "--- miqrokey-backup.sh output ---" >&2
  cat "$WORK/run.log" >&2
  exit 1
}

echo '== case 1: manifest write produces nothing (ENOSPC shape) => rc 1 =='
RC=$(run_backup "$WORK/bin-empty" "$WORK/out1" "")
[ "$RC" = 1 ] || fail "rc=$RC, contract says 1 (manifest failure)"
LEFT=$(ls -A "$WORK/out1")
[ -z "$LEFT" ] || fail "manifest failure left artifacts behind: $LEFT"
if grep -q 'backup ok' "$WORK/run.log"; then fail 'script claimed "backup ok" on a 0-byte manifest'; fi
grep -q 'manifest' "$WORK/run.log" || fail "failure message does not mention the manifest; ops would see an unexplained rc 1"
echo 'case 1 PASS: rc=1, no artifacts, explicit manifest failure message'

echo '== case 2: truncated manifest (partial write) => rc 1 =='
RC=$(run_backup "$WORK/bin-trunc" "$WORK/out2" "")
[ "$RC" = 1 ] || fail "rc=$RC, contract says 1 (manifest failure)"
[ -z "$(ls -A "$WORK/out2")" ] || fail "truncated-manifest failure left artifacts behind: $(ls -A "$WORK/out2")"
echo 'case 2 PASS: rc=1, no artifacts for a truncated manifest'

echo '== case 3: manifest written but hash does not match the archive => rc 1 =='
RC=$(run_backup "$WORK/bin-wrong" "$WORK/out3" "")
[ "$RC" = 1 ] || fail "rc=$RC, contract says 1 (checksum mismatch between manifest and archive)"
[ -z "$(ls -A "$WORK/out3")" ] || fail "mismatched-manifest failure left artifacts behind: $(ls -A "$WORK/out3")"
echo 'case 3 PASS: rc=1, a lying manifest is rejected by content'

echo '== case 4: manifest failure AND webhook unreachable => rc 1 (not curl) =='
RC=$(run_backup "$WORK/bin-empty" "$WORK/out4" "$DEAD_HOOK")
[ "$RC" = 1 ] || fail "rc=$RC, contract says 1 — an unreachable webhook must not replace it"
echo 'case 4 PASS: rc=1 despite the dead webhook'

echo '== case 5: healthy path (control) => rc 0, real manifest kept =='
RC=$(run_backup "$WORK/bin-real" "$WORK/out5" "")
[ "$RC" = 0 ] || fail "rc=$RC, control case must pass"
grep -q 'backup ok' "$WORK/run.log" || fail 'healthy run did not print "backup ok"'
MANIFEST_FILE=$(ls "$WORK"/out5/miqrokey-*.sql.gz.enc.sha256)
HASH=$(cut -d' ' -f1 "$MANIFEST_FILE")
ACTUAL=$(sha256sum < "$(ls "$WORK"/out5/miqrokey-*.sql.gz.enc)" | cut -d' ' -f1)
[ -n "$HASH" ] && [ "$HASH" = "$ACTUAL" ] || fail "kept manifest does not carry the archive's checksum"
echo 'case 5 PASS: rc=0, manifest on disk matches the archive'

echo 'manifest contract PASS: 1/1/1/1/0 as documented'

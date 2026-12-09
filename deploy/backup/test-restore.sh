#!/usr/bin/env bash
# Real restore drill (G6.2): spins up two disposable Postgres containers,
# seeds the source, runs the real backup script, restores into the target
# and asserts row-count consistency. Requires Docker.
set -euo pipefail

IMAGE="postgres:17.12-alpine@sha256:cc4e2396139bef278ab10859a6c70354cdf388d845381a01ca0aadce12f104c0"
PASS="miqrokey-test"
WORK=$(mktemp -d)
KEY_FILE="$WORK/backup.key"
printf '%s' "$(openssl rand -base64 32)" > "$KEY_FILE"
chmod 400 "$KEY_FILE"

cleanup() {
  docker rm -f miqrokey-backup-src miqrokey-backup-dst >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT

echo "== starting source and target postgres =="
docker run -d --name miqrokey-backup-src -e POSTGRES_PASSWORD="$PASS" -e POSTGRES_DB=miqrokey "$IMAGE" >/dev/null
docker run -d --name miqrokey-backup-dst -e POSTGRES_PASSWORD="$PASS" -e POSTGRES_DB=miqrokey "$IMAGE" >/dev/null
for _ in $(seq 1 30); do
  docker exec miqrokey-backup-src pg_isready -U postgres >/dev/null 2>&1 && break
  sleep 1
done
for _ in $(seq 1 30); do
  docker exec miqrokey-backup-dst pg_isready -U postgres >/dev/null 2>&1 && break
  sleep 1
done

echo "== seeding source =="
docker exec -i miqrokey-backup-src psql -U postgres -d miqrokey <<'SQL' >/dev/null
CREATE TABLE accounts (id bigserial PRIMARY KEY, name text NOT NULL);
INSERT INTO accounts (name) SELECT 'user-' || g FROM generate_series(1, 1000) g;
SQL
SRC_COUNT=$(docker exec miqrokey-backup-src psql -U postgres -d miqrokey -tAc \
  "SELECT count(*) FROM accounts")

# The host may lack postgres client tools; wrap the container binaries.
mkdir -p "$WORK/bin"
cat > "$WORK/bin/pg_dump" <<'WRAP'
#!/usr/bin/env bash
exec docker exec -i -e PGUSER="$PGUSER" -e PGPASSWORD="$PGPASSWORD"   -e PGHOST="$PGHOST" -e PGPORT="$PGPORT" -e PGDATABASE="$PGDATABASE"   miqrokey-backup-src pg_dump "$@"
WRAP
cat > "$WORK/bin/pg_restore" <<'WRAP'
#!/usr/bin/env bash
exec docker exec -i -e PGUSER="$PGUSER" -e PGPASSWORD="$PGPASSWORD"   -e PGHOST="$PGHOST" -e PGPORT="$PGPORT" -e PGDATABASE="$PGDATABASE"   miqrokey-backup-dst pg_restore "$@"
WRAP
cat > "$WORK/bin/psql" <<'WRAP'
#!/usr/bin/env bash
exec docker exec -i -e PGUSER="$PGUSER" -e PGPASSWORD="$PGPASSWORD"   -e PGHOST="$PGHOST" -e PGPORT="$PGPORT" -e PGDATABASE="$PGDATABASE"   miqrokey-backup-dst psql "$@"
WRAP
chmod +x "$WORK/bin/pg_dump" "$WORK/bin/pg_restore" "$WORK/bin/psql"
export PATH="$WORK/bin:$PATH"

echo "== running the real backup script =="
MIQROKEY_BACKUP_PATH="$WORK/out" \
MIQROKEY_BACKUP_KEY_FILE="$KEY_FILE" \
MIQROKEY_DB_URL="jdbc:postgresql://$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' miqrokey-backup-src):5432/miqrokey" \
MIQROKEY_DB_USERNAME=postgres MIQROKEY_DB_PASSWORD="$PASS" \
  "$(dirname "$0")/miqrokey-backup.sh"

BACKUP_FILE=$(ls "$WORK"/out/miqrokey-*.sql.gz.enc | head -1)
echo "== verifying the archive =="
MIQROKEY_BACKUP_KEY_FILE="$KEY_FILE" "$(dirname "$0")/miqrokey-verify.sh" "$BACKUP_FILE"

# Off-host leg (#1381): the archive is synced to another machine/directory by
# design and restored from there. Move it out of the directory that produced
# it — then verify and restore from the new location only. Pinning the
# producing path inside the manifest used to make this fail as
# "checksum mismatch" on a perfectly good backup.
echo "== syncing the archive off to another directory =="
mkdir -p "$WORK/offsite"
cp "$BACKUP_FILE" "$BACKUP_FILE.sha256" "$WORK/offsite/"
rm -f "$BACKUP_FILE" "$BACKUP_FILE.sha256"
rmdir "$WORK/out"
BACKUP_FILE="$WORK/offsite/$(basename "$BACKUP_FILE")"
[ -f "$BACKUP_FILE" ] || { echo "FAIL: relocated archive missing" >&2; exit 1; }
[ ! -e "$WORK/out" ] || { echo "FAIL: producing directory still present" >&2; exit 1; }

echo "== verifying the relocated archive =="
MIQROKEY_BACKUP_KEY_FILE="$KEY_FILE" "$(dirname "$0")/miqrokey-verify.sh" "$BACKUP_FILE"

echo "== restoring into the target =="
MIQROKEY_BACKUP_KEY_FILE="$KEY_FILE" \
MIQROKEY_DB_URL="jdbc:postgresql://$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' miqrokey-backup-dst):5432/miqrokey" \
MIQROKEY_DB_USERNAME=postgres MIQROKEY_DB_PASSWORD="$PASS" \
  "$(dirname "$0")/miqrokey-restore.sh" "$BACKUP_FILE"

DST_COUNT=$(docker exec miqrokey-backup-dst psql -U postgres -d miqrokey -tAc \
  "SELECT count(*) FROM accounts")

echo "== asserting consistency =="
[ "$SRC_COUNT" = "$DST_COUNT" ] || { echo "FAIL: source=$SRC_COUNT target=$DST_COUNT" >&2; exit 1; }
echo "restore drill PASS: $SRC_COUNT rows intact"

# Empty-target restores are the easy case. The documented rollback
# (operations-runbook 9b.5) restores over the *live* database, which is never
# empty — exercise that path too (#1423).
DST_URL="jdbc:postgresql://$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' miqrokey-backup-dst):5432/miqrokey"

echo "== rollback leg: lose the data, keep the schema =="
docker exec miqrokey-backup-dst psql -U postgres -d miqrokey -c "DELETE FROM accounts" >/dev/null
LOST_COUNT=$(docker exec miqrokey-backup-dst psql -U postgres -d miqrokey -tAc "SELECT count(*) FROM accounts")
[ "$LOST_COUNT" = "0" ] || { echo "FAIL: could not empty the target, $LOST_COUNT rows left" >&2; exit 1; }

echo "== rollback leg: plain restore must refuse, not dump pg_restore noise =="
set +e
MIQROKEY_BACKUP_KEY_FILE="$KEY_FILE" \
MIQROKEY_DB_URL="$DST_URL" \
MIQROKEY_DB_USERNAME=postgres MIQROKEY_DB_PASSWORD="$PASS" \
  "$(dirname "$0")/miqrokey-restore.sh" "$BACKUP_FILE" > "$WORK/refused.out" 2>&1
REFUSED_RC=$?
set -e
[ "$REFUSED_RC" = "1" ] || { echo "FAIL: restore onto a non-empty database exited $REFUSED_RC, expected 1" >&2; cat "$WORK/refused.out" >&2; exit 1; }
grep -q "already holds" "$WORK/refused.out" || { echo "FAIL: refusal message is not actionable:" >&2; cat "$WORK/refused.out" >&2; exit 1; }
STILL_LOST=$(docker exec miqrokey-backup-dst psql -U postgres -d miqrokey -tAc "SELECT count(*) FROM accounts")
[ "$STILL_LOST" = "0" ] || { echo "FAIL: refused restore changed the target ($STILL_LOST rows)" >&2; exit 1; }

echo "== rollback leg: --replace must actually bring the data back =="
MIQROKEY_BACKUP_KEY_FILE="$KEY_FILE" \
MIQROKEY_RESTORE_CONFIRM=yes \
MIQROKEY_DB_URL="$DST_URL" \
MIQROKEY_DB_USERNAME=postgres MIQROKEY_DB_PASSWORD="$PASS" \
  "$(dirname "$0")/miqrokey-restore.sh" --replace "$BACKUP_FILE" miqrokey
ROLLBACK_COUNT=$(docker exec miqrokey-backup-dst psql -U postgres -d miqrokey -tAc "SELECT count(*) FROM accounts")
[ "$SRC_COUNT" = "$ROLLBACK_COUNT" ] || { echo "FAIL: rollback source=$SRC_COUNT target=$ROLLBACK_COUNT" >&2; exit 1; }
echo "rollback drill PASS: $ROLLBACK_COUNT rows intact after a destructive rollback"

# The rollback runs under pressure, on whatever key the operator can find —
# possibly lost, rotated, or a stale offsite copy. That is exactly when the
# target database must not be dropped: --replace has to prove the archive is
# readable back *before* it destroys anything (#1436).
echo "== rollback leg: a wrong backup key must refuse without dropping the target =="
printf '%s' "$(openssl rand -base64 32)" > "$WORK/wrong.key"
chmod 400 "$WORK/wrong.key"
set +e
MIQROKEY_BACKUP_KEY_FILE="$WORK/wrong.key" \
MIQROKEY_RESTORE_CONFIRM=yes \
MIQROKEY_DB_URL="$DST_URL" \
MIQROKEY_DB_USERNAME=postgres MIQROKEY_DB_PASSWORD="$PASS" \
  "$(dirname "$0")/miqrokey-restore.sh" --replace "$BACKUP_FILE" miqrokey > "$WORK/wrongkey.out" 2>&1
WRONGKEY_RC=$?
set -e
# Assert the substantive invariant -- the target survived -- before the wording
# of the message. If this ordering ever regresses, the failure should name the
# data loss, not a cosmetic phrasing change.
# Read the survivors back without -e: in the broken state this query is what
# fails, and "relation does not exist" is the finding, not a test crash.
set +e
SURVIVORS=$(docker exec miqrokey-backup-dst psql -U postgres -d miqrokey -tAc \
  "SELECT count(*) FROM accounts" 2>/dev/null)
SURVIVORS_RC=$?
set -e
if [ "$SURVIVORS_RC" != "0" ]; then
  echo "FAIL: a failed --replace destroyed the target database (accounts is gone)" >&2
  cat "$WORK/wrongkey.out" >&2; exit 1
fi
[ "$SURVIVORS" = "$SRC_COUNT" ] || { echo "FAIL: a failed --replace lost data ($SURVIVORS of $SRC_COUNT rows left)" >&2; cat "$WORK/wrongkey.out" >&2; exit 1; }
[ "$WRONGKEY_RC" = "1" ] || { echo "FAIL: a wrong backup key exited $WRONGKEY_RC, expected 1" >&2; cat "$WORK/wrongkey.out" >&2; exit 1; }
grep -q "cannot be read back" "$WORK/wrongkey.out" || { echo "FAIL: refusal message is not actionable:" >&2; cat "$WORK/wrongkey.out" >&2; exit 1; }
grep -q "was not touched" "$WORK/wrongkey.out" || { echo "FAIL: refusal does not say the target survived:" >&2; cat "$WORK/wrongkey.out" >&2; exit 1; }
echo "rollback drill PASS: a bad backup key left all $SURVIVORS rows in place"

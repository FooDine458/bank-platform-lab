#!/usr/bin/env bash
# why: proves the backup actually restores. It restores the newest dump into a
# SCRATCH database, compares row counts against the live database, then drops
# the scratch again — the live tables are never touched, so this is safe to run
# against production data.
#
# Usage:
#   restore-test.sh                 # newest backup in $BACKUP_DIR
#   restore-test.sh /path/dump.sql.gz
set -euo pipefail

# --- configuration (mirrors docs/contracts.md sections 2 and 5) -------------
NAMESPACE="${NAMESPACE:-payments-staging}"
DB_DEPLOY="${DB_DEPLOY:-payment-api-postgres}"
DB_USER="${DB_USER:-payments}"
DB_NAME="${DB_NAME:-payments}"
BACKUP_DIR="${BACKUP_DIR:-/opt/bpl-backups}"
SCRATCH_DB="${SCRATCH_DB:-payments_restore_test}"

# --- 1. pick the backup ------------------------------------------------------
if [ "$#" -ge 1 ]; then
  DUMP="$1"
else
  # why: `ls -t` is safe here — the glob only ever matches files that
  # backup.sh created (`payments-YYYYmmdd-HHMMSS.sql.gz`: no spaces, no
  # newlines), so the usual "ls mishandles odd filenames" trap does not apply.
  # shellcheck disable=SC2012
  DUMP="$(ls -t "$BACKUP_DIR"/"${DB_NAME}"-*.sql.gz 2>/dev/null | head -1 || true)"
fi
if [ -z "$DUMP" ] || [ ! -f "$DUMP" ]; then
  echo "[restore] no backup found (looked in $BACKUP_DIR)" >&2
  exit 1
fi

psql_in() {
  # $1 = database, $2 = SQL; returns the value with whitespace stripped
  kubectl exec -n "$NAMESPACE" "deploy/$DB_DEPLOY" -- \
    psql -U "$DB_USER" -d "$1" -tAc "$2" | tr -d '[:space:]'
}

# --- 2. row counts in the LIVE database (what we expect to reproduce) --------
live_account="$(psql_in "$DB_NAME" "SELECT count(*) FROM account;")"
live_tx="$(psql_in "$DB_NAME" "SELECT count(*) FROM transaction;")"
echo "[restore] live counts: account=$live_account transaction=$live_tx"
echo "[restore] using dump: $DUMP"

# --- 3. scratch database, always dropped (even when a step below fails) ------
# why: SC2329 says cleanup is "never invoked" — shellcheck cannot follow the
# `trap cleanup EXIT` below, but that is exactly what invokes it (on success,
# on error, and on Ctrl-C), guaranteeing the scratch database is dropped.
# shellcheck disable=SC2329
cleanup() {
  kubectl exec -n "$NAMESPACE" "deploy/$DB_DEPLOY" -- \
    psql -U "$DB_USER" -d postgres \
    -c "DROP DATABASE IF EXISTS ${SCRATCH_DB} WITH (FORCE);" >/dev/null 2>&1 || true
}
trap cleanup EXIT

kubectl exec -n "$NAMESPACE" "deploy/$DB_DEPLOY" -- \
  psql -U "$DB_USER" -d postgres -c "DROP DATABASE IF EXISTS ${SCRATCH_DB} WITH (FORCE);"
kubectl exec -n "$NAMESPACE" "deploy/$DB_DEPLOY" -- \
  psql -U "$DB_USER" -d postgres -c "CREATE DATABASE ${SCRATCH_DB};"

# why: -v ON_ERROR_STOP=1 so a single bad statement fails the restore instead
# of "succeeding" with missing tables; --no-owner in the dump means the
# payments role can restore everything without superuser.
gzip -dc "$DUMP" | kubectl exec -i -n "$NAMESPACE" "deploy/$DB_DEPLOY" -- \
  psql -U "$DB_USER" -d "$SCRATCH_DB" -v ON_ERROR_STOP=1 -q

# --- 4. compare restored counts against the live ones ------------------------
restored_account="$(psql_in "$SCRATCH_DB" "SELECT count(*) FROM account;")"
restored_tx="$(psql_in "$SCRATCH_DB" "SELECT count(*) FROM transaction;")"
echo "[restore] restored counts: account=$restored_account transaction=$restored_tx"

FAIL=0
if [ "$restored_account" != "$live_account" ]; then
  echo "[restore] MISMATCH: account live=$live_account restored=$restored_account" >&2
  FAIL=1
fi
if [ "$restored_tx" != "$live_tx" ]; then
  echo "[restore] MISMATCH: transaction live=$live_tx restored=$restored_tx" >&2
  FAIL=1
fi

if [ "$FAIL" -eq 0 ]; then
  echo "[restore] PASS: row counts match the live database"
else
  echo "[restore] FAIL: counts differ — do not trust this backup until fixed" >&2
fi
exit "$FAIL"

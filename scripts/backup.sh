#!/usr/bin/env bash
# why: a backup nobody has tested is a hypothesis, not a backup — pair this
# script with bpl-restore-test.sh (scripts/restore-test.sh) after every change.
#
# What it does:
#   1. runs pg_dump INSIDE the postgres pod (the DB is never exposed outside
#      the cluster, so the dump never crosses the network unencrypted)
#   2. streams it through gzip into a timestamped file
#   3. verifies the file is complete (gzip -t + minimum size)
#   4. prunes files older than the retention window
#
# Run it by hand, or let the cron job installed by the backup Ansible role.
set -euo pipefail

# --- configuration (mirrors docs/contracts.md sections 2 and 5) -------------
NAMESPACE="${NAMESPACE:-payments-staging}"
DB_DEPLOY="${DB_DEPLOY:-payment-api-postgres}"
DB_USER="${DB_USER:-payments}"
DB_NAME="${DB_NAME:-payments}"
BACKUP_DIR="${BACKUP_DIR:-/opt/bpl-backups}"
RETENTION_DAYS="${RETENTION_DAYS:-7}"

mkdir -p "$BACKUP_DIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
OUT="$BACKUP_DIR/${DB_NAME}-${STAMP}.sql.gz"

echo "[backup] dumping ${NAMESPACE}/${DB_DEPLOY}:${DB_NAME} -> $OUT"

# why: pipefail is what makes this trustworthy — if pg_dump or kubectl exec
# fails, the pipeline exits non-zero instead of leaving a pretty empty file.
kubectl exec -n "$NAMESPACE" "deploy/$DB_DEPLOY" -- \
  pg_dump -U "$DB_USER" -d "$DB_NAME" --no-owner | gzip > "$OUT"

# why: a truncated dump still looks like a file; gzip -t catches a cut-off
# stream, and the size check catches a silently empty one.
gzip -t "$OUT"

BYTES="$(wc -c < "$OUT" | tr -d ' ')"
if [ "$BYTES" -lt 100 ]; then
  echo "[backup] ERROR: $OUT is only $BYTES bytes — refusing to trust it" >&2
  exit 1
fi

# why: retention lives in the script, not in cron — a forgotten manual run
# still prunes, so backups cannot grow until the disk fills.
find "$BACKUP_DIR" -name "${DB_NAME}-*.sql.gz" -mtime "+$RETENTION_DAYS" -delete

echo "[backup] OK: $OUT ($BYTES bytes, retention ${RETENTION_DAYS}d)"

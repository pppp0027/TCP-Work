#!/usr/bin/env bash
#
# End-to-end smoke test against a running instance.
#   BASE_URL=http://127.0.0.1:8080 ./scripts/smoke-test.sh
#
# Requires curl and python3 (used only to read JSON fields).
set -euo pipefail

BASE_URL="${BASE_URL:-http://127.0.0.1:8080}"
# The service probes itself as a guaranteed-open port; port 1 is normally closed.
OPEN_PORT="${OPEN_PORT:-8080}"
CLOSED_PORT="${CLOSED_PORT:-1}"

section() { printf '\n=== %s ===\n' "$1"; }

json_field() {
    python3 -c 'import json,sys; print(json.load(sys.stdin)[sys.argv[1]])' "$1"
}

section "health"
curl -fsS "${BASE_URL}/healthz"
echo

section "version"
curl -fsS "${BASE_URL}/api/v1/version"
echo

section "sync probe: 127.0.0.1:${OPEN_PORT} (expect SUCCESS)"
curl -fsS -X POST "${BASE_URL}/api/v1/probes" \
    -H 'Content-Type: application/json' \
    -d "{\"targets\":[{\"host\":\"127.0.0.1\",\"port\":${OPEN_PORT}}]}"
echo

section "sync batch: open + closed port (expect 1 SUCCESS, 1 REFUSED)"
curl -fsS -X POST "${BASE_URL}/api/v1/probes" \
    -H 'Content-Type: application/json' \
    -d "{\"targets\":[{\"host\":\"127.0.0.1\",\"port\":${OPEN_PORT}},{\"host\":\"127.0.0.1\",\"port\":${CLOSED_PORT}}]}"
echo

section "async submit"
SUBMIT=$(curl -fsS -X POST "${BASE_URL}/api/v1/tasks" \
    -H 'Content-Type: application/json' \
    -d "{\"targets\":[{\"host\":\"127.0.0.1\",\"port\":${OPEN_PORT}}]}")
echo "${SUBMIT}"
TASK_ID=$(printf '%s' "${SUBMIT}" | json_field taskId)

section "async poll (task ${TASK_ID})"
for _ in $(seq 1 40); do
    TASK=$(curl -fsS "${BASE_URL}/api/v1/tasks/${TASK_ID}")
    STATUS=$(printf '%s' "${TASK}" | json_field status)
    echo "status=${STATUS}"
    case "${STATUS}" in
        COMPLETED|PARTIAL|FAILED) break ;;
    esac
    sleep 0.25
done

section "cancel terminal task (idempotent, expect 200 COMPLETED)"
curl -sS -w '\nHTTP %{http_code}\n' -X DELETE "${BASE_URL}/api/v1/tasks/${TASK_ID}"

section "cancel unknown task (expect 404 TASK_NOT_FOUND)"
curl -sS -w '\nHTTP %{http_code}\n' -X DELETE "${BASE_URL}/api/v1/tasks/does-not-exist"

section "validation error (expect 400 INVALID_ARGUMENT)"
curl -sS -o /tmp/tcp-probe-invalid.json -w 'HTTP %{http_code}\n' \
    -X POST "${BASE_URL}/api/v1/probes" \
    -H 'Content-Type: application/json' \
    -d '{"targets":[]}'
cat /tmp/tcp-probe-invalid.json
echo
rm -f /tmp/tcp-probe-invalid.json

section "smoke test finished"

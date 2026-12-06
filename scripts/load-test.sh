#!/usr/bin/env bash
# Fires concurrent calls through the gateway and verifies that the budget ledger
# stays consistent with the sum of settled ledger entries.
set -euo pipefail

GATEWAY_PORT="${GATEWAY_PORT:-8080}"
TENANT="${TENANT:-team-alpha}"
REQUESTS="${REQUESTS:-60}"
CONCURRENCY="${CONCURRENCY:-20}"

echo "==> $REQUESTS requests with concurrency $CONCURRENCY against tenant=$TENANT"

seq 1 "$REQUESTS" | xargs -P "$CONCURRENCY" -I{} curl -sS -o /dev/null \
  -X POST "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
  -H 'Content-Type: application/json' \
  -H "X-Tenant-Id: $TENANT" \
  -d '{"model":"gpt-4o-mini","max_tokens":40,"messages":[{"role":"user","content":"并发预算测试 {}"}]}'

curl -sS "http://127.0.0.1:$GATEWAY_PORT/admin/overview?ledgerLimit=500" \
  | python3 -c '
import json, sys
data = json.load(sys.stdin)
tenant = "'"$TENANT"'"
budget = next(b for b in data["budgets"] if b["tenantId"] == tenant)
ledger = [e for e in data["recent"] if e["tenantId"] == tenant]
ledger_sum = sum(e["costMicros"] for e in ledger)
print(f"usedMicros={budget[\"usedMicros\"]} reservedMicros={budget[\"reservedMicros\"]} ledgerEntries={len(ledger)} ledgerSum={ledger_sum}")
assert budget["reservedMicros"] == 0, "a reservation leaked"
assert budget["usedMicros"] == ledger_sum, "budget and ledger diverged"
print("OK: budget == sum(ledger), no leaked holds")
'

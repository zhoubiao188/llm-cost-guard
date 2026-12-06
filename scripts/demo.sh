#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

JAVA_HOME="${JAVA_HOME:-/Library/Java/JavaVirtualMachines/temurin-19.jdk/Contents/Home}"
JAVA_BIN="$JAVA_HOME/bin/java"
GATEWAY_PORT="${GATEWAY_PORT:-8080}"
MOCK_PORT="${MOCK_PORT:-8081}"
SKIP_BUILD="${SKIP_BUILD:-0}"

if [[ ! -x "$JAVA_BIN" ]]; then
  JAVA_BIN="$(command -v java)"
fi

if [[ "$SKIP_BUILD" != "1" ]]; then
  echo "==> Building jars (skip with SKIP_BUILD=1)"
  mvn -q -DskipTests package
fi

if [[ ! -f gateway/target/gateway-1.0.0.jar || ! -f mock-llm/target/mock-llm-1.0.0.jar ]]; then
  echo "Jars not found. Run: mvn -DskipTests package" >&2
  exit 1
fi

cleanup() {
  [[ -n "${GATEWAY_PID:-}" ]] && kill "$GATEWAY_PID" 2>/dev/null || true
  [[ -n "${MOCK_PID:-}" ]] && kill "$MOCK_PID" 2>/dev/null || true
}
trap cleanup EXIT

echo "==> Starting mock-llm on :$MOCK_PORT"
"$JAVA_BIN" -jar mock-llm/target/mock-llm-1.0.0.jar --server.port="$MOCK_PORT" \
  > /tmp/costguard-mock.log 2>&1 &
MOCK_PID=$!

echo "==> Starting gateway on :$GATEWAY_PORT (upstream :$MOCK_PORT)"
UPSTREAM_URI="http://127.0.0.1:$MOCK_PORT" \
  "$JAVA_BIN" -jar gateway/target/gateway-1.0.0.jar --server.port="$GATEWAY_PORT" \
  > /tmp/costguard-gateway.log 2>&1 &
GATEWAY_PID=$!

for _ in $(seq 1 40); do
  if curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health" > /dev/null 2>&1; then
    break
  fi
  sleep 0.5
done

if ! curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health" > /dev/null 2>&1; then
  echo "Gateway did not start. See /tmp/costguard-gateway.log" >&2
  exit 1
fi

post() {
  local tenant="$1" body="$2" extra="${3:-}"
  if [[ -n "$extra" ]]; then
    curl -sS -X POST "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
      -H 'Content-Type: application/json' -H "X-Tenant-Id: $tenant" -H "$extra" -d "$body"
  else
    curl -sS -X POST "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
      -H 'Content-Type: application/json' -H "X-Tenant-Id: $tenant" -d "$body"
  fi
}

echo
echo "==> 1. Unary call (team-alpha, gpt-4o)"
curl -sS -D /tmp/costguard-unary.headers -o /tmp/costguard-unary.json \
  -X POST "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
  -H 'Content-Type: application/json' \
  -H 'X-Tenant-Id: team-alpha' \
  -H 'X-Agent-Id: support-agent' \
  -d '{"model":"gpt-4o","max_tokens":100,"messages":[{"role":"user","content":"先预扣后结算有什么好处？"}]}'
grep -iE '^HTTP/|x-cost-micros|x-cost-usd|x-usage-estimated|x-budget-remaining' /tmp/costguard-unary.headers

echo
echo "==> 2. Streaming call (team-alpha)"
curl -sS -N -X POST "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
  -H 'Content-Type: application/json' \
  -H 'X-Tenant-Id: team-alpha' \
  -d '{"model":"gpt-4o","stream":true,"stream_options":{"include_usage":true},"max_tokens":60,"messages":[{"role":"user","content":"流式响应也要精确计费"}]}' \
  | tail -4

echo
echo "==> 3. Budget rejection (team-gamma reduced to 0.000001 USD)"
curl -sS -X PUT "http://127.0.0.1:$GATEWAY_PORT/admin/budgets/team-gamma" \
  -H 'Content-Type: application/json' -d '{"dailyLimitUsd":0.000001}' > /dev/null
curl -sS -o /tmp/costguard-reject.json -w 'HTTP %{http_code}\n' \
  -X POST "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
  -H 'Content-Type: application/json' -H 'X-Tenant-Id: team-gamma' \
  -d '{"model":"gpt-4o","max_tokens":100,"messages":[{"role":"user","content":"hello"}]}'
cat /tmp/costguard-reject.json
echo

echo
echo "==> 4. Upstream failure releases the hold (team-beta)"
curl -sS -o /tmp/costguard-fail.json -w 'HTTP %{http_code}\n' \
  -X POST "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
  -H 'Content-Type: application/json' -H 'X-Tenant-Id: team-beta' \
  -d '{"model":"gpt-4o-mini","max_tokens":50,"messages":[{"role":"user","content":"MOCK_FAIL"}]}'
cat /tmp/costguard-fail.json
echo

echo
echo "==> Overview"
curl -sS "http://127.0.0.1:$GATEWAY_PORT/admin/overview" \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print(json.dumps({"totals": d["totals"], "budgets": [{k: b[k] for k in ("tenantId","usedMicros","reservedMicros","limitMicros")} for b in d["budgets"]]}, ensure_ascii=False, indent=2))'

echo
echo "Dashboard: cd web-react && npm install && VITE_PROXY_TARGET=http://127.0.0.1:$GATEWAY_PORT npm run dev"
echo "Press Ctrl+C to stop the services."
wait "$GATEWAY_PID"

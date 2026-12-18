#!/usr/bin/env bash
# Runs load-tests/brownout-comparison.js once per routing strategy against the Compose stack and prints a
# comparison table. Each run starts from a clean slate: chaos profiles reset, Redis bandit keys deleted,
# breakers closed.
#
#   docker compose -f infra/docker-compose.yml up -d --build
#   ./load-tests/run-comparison.sh                      # 3 x 6 minutes
#   STAGE_DURATION=20s RATE=20 ./load-tests/run-comparison.sh   # quick local run
#
# Env: BASE_URL (http://localhost:8080), PSP_URL (http://localhost:8081), RATE (30), STAGE_DURATION (2m),
#      STRATEGIES ("STATIC VANILLA_TS DISCOUNTED_CTX_TS"), K6 (k6 command; default: grafana/k6:2.4.0 in Docker).
set -euo pipefail

cd "$(dirname "$0")"
BASE_URL=${BASE_URL:-http://localhost:8080}
PSP_URL=${PSP_URL:-http://localhost:8081}
RATE=${RATE:-30}
STAGE_DURATION=${STAGE_DURATION:-2m}
STRATEGIES=${STRATEGIES:-"STATIC VANILLA_TS DISCOUNTED_CTX_TS"}
RESULTS_DIR=results
mkdir -p "$RESULTS_DIR"

command -v jq >/dev/null || { echo "jq is required" >&2; exit 1; }
command -v curl >/dev/null || { echo "curl is required" >&2; exit 1; }

if [[ -n "${K6:-}" ]]; then
  k6_run() { $K6 run "$@"; }
  K6_BASE_URL=$BASE_URL
  K6_PSP_URL=$PSP_URL
else
  # k6 in Docker reaches the host's published ports through host.docker.internal (Linux needs host-gateway).
  k6_run() {
    docker run --rm -u "$(id -u):$(id -g)" --add-host=host.docker.internal:host-gateway \
      -v "$PWD:/scripts" -w /scripts grafana/k6:2.4.0 run "$@"
  }
  K6_BASE_URL=${BASE_URL/localhost/host.docker.internal}
  K6_PSP_URL=${PSP_URL/localhost/host.docker.internal}
fi

curl -fsS "$BASE_URL/actuator/health" >/dev/null || { echo "orchestrator not reachable at $BASE_URL" >&2; exit 1; }

for strategy in $STRATEGIES; do
  echo "=== $strategy: rate ${RATE}/s, 3 x $STAGE_DURATION"
  curl -fsS -X DELETE "$PSP_URL/chaos" >/dev/null
  curl -fsS -X POST "$BASE_URL/v1/admin/reset-routing-state" >/dev/null
  curl -fsS -X PUT "$BASE_URL/v1/admin/routing-strategy" -H 'Content-Type: application/json' \
    -d "{\"strategy\":\"$strategy\"}" >/dev/null
  k6_run --quiet -e BASE_URL="$K6_BASE_URL" -e PSP_URL="$K6_PSP_URL" -e STRATEGY="$strategy" -e RATE="$RATE" \
    -e STAGE_DURATION="$STAGE_DURATION" -e RESULTS_DIR="$RESULTS_DIR" brownout-comparison.js || true
  sleep 5 # let the last telemetry drain before the next reset
done

echo
printf '%-18s %8s %10s %12s %12s %9s %9s %10s\n' strategy TPS 'S2 411111' 'S2 1st-try' 'S2 A share' p95_ms p99_ms 'S3 A share'
printf '%-18s %8s %10s %12s %12s %9s %9s %10s\n' '' '' approval '411111' '411111' '' '' '411111'
for strategy in $STRATEGIES; do
  f="$RESULTS_DIR/brownout-$strategy.json"
  [[ -f $f ]] || { echo "$strategy: no result ($f)"; continue; }
  jq -r --arg s "$strategy" '[ $s, .tps,
      (.stages["2"]["411111"].approvalRate * 100 | floor | tostring + "%"),
      (.stages["2"]["411111"].firstAttemptSuccess * 100 | floor | tostring + "%"),
      (.stages["2"]["411111"].firstPspShare.PSP_A * 100 | floor | tostring + "%"),
      .latencyMs.p95, .latencyMs.p99,
      (.stages["3"]["411111"].firstPspShare.PSP_A * 100 | floor | tostring + "%") ] | @tsv' "$f" |
    awk -F'\t' '{ printf "%-18s %8s %10s %12s %12s %9s %9s %10s\n", $1, $2, $3, $4, $5, $6, $7, $8 }'
done
echo
echo "Per-stage, per-BIN detail: $PWD/$RESULTS_DIR/brownout-<strategy>.json"

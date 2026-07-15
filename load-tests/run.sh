#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

run_id="$(date -u +%Y%m%dt%H%M%Sz | tr '[:upper:]' '[:lower:]')-$$"
export QUEUEGATE_BENCH_RESULTS="${QUEUEGATE_BENCH_RESULTS:-$PWD/docs/benchmarks/raw/$run_id}"
mkdir -p "$QUEUEGATE_BENCH_RESULTS"
QUEUEGATE_BENCH_RESULTS="$(realpath "$QUEUEGATE_BENCH_RESULTS")"
export QUEUEGATE_HTTP_PORT="${QUEUEGATE_BENCH_HTTP_PORT:-18080}"
export QUEUEGATE_PROMETHEUS_PORT="${QUEUEGATE_BENCH_PROMETHEUS_PORT:-19090}"
export QUEUEGATE_GRAFANA_PORT="${QUEUEGATE_BENCH_GRAFANA_PORT:-13000}"
export QUEUEGATE_BIND_ADDRESS=127.0.0.1
export QUEUEGATE_SEED_DEMO=true
export QUEUEGATE_SECURE_COOKIES=false
export QUEUEGATE_API_IMAGE="${QUEUEGATE_BENCH_API_IMAGE:-queuegate-api:benchmark}"
export QUEUEGATE_WEB_IMAGE="queuegate-web:benchmark"

compose=(docker compose --project-name "queuegate-bench-$run_id" --profile monitoring --profile benchmark)
results="$QUEUEGATE_BENCH_RESULTS"
stats_pid=''
chaos_pid=''
gate_pid=''
container=''
source load-tests/chaos.sh
buildx_dir=''
if [[ -z "${BUILDX_CONFIG:-}" ]]; then
  buildx_dir="$(mktemp -d)"
  export BUILDX_CONFIG="$buildx_dir"
fi

cleanup() {
  if [[ -n "$stats_pid" ]]; then
    kill "$stats_pid" 2>/dev/null || true
    wait "$stats_pid" 2>/dev/null || true
  fi
  for pid in "$chaos_pid" "$gate_pid"; do
    if [[ -n "$pid" ]]; then
      kill "$pid" 2>/dev/null || true
      wait "$pid" 2>/dev/null || true
    fi
  done
  if [[ -n "$container" ]]; then
    docker rm -f "$container" >/dev/null 2>&1 || true
  fi
  if [[ -n "$buildx_dir" ]]; then
    rm -rf -- "$buildx_dir"
  fi
  "${compose[@]}" logs --no-color > "$results/compose.log" 2>&1 || true
  if [[ "${QUEUEGATE_BENCH_KEEP_STACK:-false}" != true ]]; then
    "${compose[@]}" down --volumes --remove-orphans
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

{
  date -u
  git rev-parse HEAD 2>/dev/null || echo 'Commit unavailable in this workspace'
  printf 'Source digest: '
  find backend frontend infra load-tests -type d \( -name target -o -name node_modules -o -name dist \) -prune \
    -o -type f ! -name '*.tsbuildinfo' -print0 | sort -z | xargs -0 sha256sum | sha256sum
  sha256sum compose.yaml .dockerignore
  uname -srm
  lscpu | awk -F: '/Architecture:|CPU\(s\):|Model name:/ {print}'
  free -h
  docker version --format 'Docker server {{.Server.Version}}'
  docker compose version
  printf 'Baseline duration: %s\n' "${BASELINE_DURATION:-30s}"
  printf 'Sustained step duration: %s\n' "${STEP_DURATION:-2m}"
} > "$results/environment.txt"

"${compose[@]}" build k6 api web postgres prometheus grafana
"${compose[@]}" up --no-build --wait --wait-timeout 240 web prometheus grafana
gateway="http://127.0.0.1:$QUEUEGATE_HTTP_PORT"
curl -fsS "$gateway/" > "$results/gateway.html"
asset="$(sed -nE 's/.*<script[^>]+src="(\/assets\/[^"]+\.js)".*/\1/p' "$results/gateway.html")"
[[ -n "$asset" ]]
curl -fsS -o /dev/null "$gateway$asset"
printf '%s\n' "$asset" > "$results/gateway-asset.txt"
for ((attempt = 0; attempt < 30; attempt++)); do
  curl -fsS "http://127.0.0.1:$QUEUEGATE_PROMETHEUS_PORT/api/v1/targets" > "$results/prometheus-targets.json"
  if python3 -c 'import json, sys; targets = json.load(sys.stdin)["data"]["activeTargets"]
assert {t["labels"]["instance"] for t in targets if t["health"] == "up"} == {"api:8081", "api-2:8081"}' \
    < "$results/prometheus-targets.json" 2>/dev/null; then
    break
  fi
  sleep 1
done
if (( attempt == 30 )); then
  echo 'Prometheus could not scrape both API replicas on port 8081' >&2
  exit 1
fi
"${compose[@]}" images --format json > "$results/images.json"

mapfile -t containers < <("${compose[@]}" ps -q api api-2 web postgres redis)
(
  while true; do
    printf '{"time":"%s"}\n' "$(date -u +%FT%TZ)"
    docker stats --no-stream --format '{{json .}}' "${containers[@]}"
    sleep 5
  done
) > "$results/resources.jsonl" &
stats_pid=$!

workloads=("$@")
if (( ${#workloads[@]} == 0 )); then
  workloads=(baseline burst sustained confirm chaos)
fi

failed=0
for workload in "${workloads[@]}"; do
  case "$workload" in baseline|burst|sustained|confirm|chaos) ;; *) echo "Unknown workload $workload" >&2; exit 2 ;; esac
  printf 'Running %s benchmark\n' "$workload"
  started="$(date +%s)"
  container="queuegate-k6-$run_id-$workload"
  if [[ "$workload" == chaos ]]; then
    arm_chaos
    kill_replica_under_load &
    chaos_pid=$!
  fi
  if ! "${compose[@]}" run --no-deps --name "$container" \
    -e "WORKLOAD=$workload" \
    -e "BASELINE_DURATION=${BASELINE_DURATION:-30s}" \
    -e "STEP_DURATION=${STEP_DURATION:-2m}" \
    -e "BASELINE_RPS=${BASELINE_RPS:-5}" \
    k6 run --log-format raw --out "json=/results/$workload.samples.json.gz" --summary-export "/results/$workload.summary.json" \
      /scripts/queuegate.js 2>&1 | tee "$results/$workload.log"; then
    failed=1
  fi
  if [[ -n "$chaos_pid" ]]; then
    wait "$chaos_pid" || failed=1
    chaos_pid=""
    wait "$gate_pid" 2>/dev/null || true
    gate_pid=""
    "${compose[@]}" logs --no-color --no-log-prefix web > "$results/chaos.gateway.log"
  fi
  finished="$(date +%s)"
  docker cp "$container:/results/." "$results" || failed=1
  docker rm "$container" >/dev/null
  container=""
  "${compose[@]}" exec -T postgres psql -X -v ON_ERROR_STOP=1 -U queuegate -d queuegate \
    < load-tests/check-inventory.sql > "$results/$workload.inventory.txt" || failed=1
  if [[ "$workload" == confirm || "$workload" == chaos ]]; then
    bench_sql -c "SELECT b.hold_id, b.id FROM bookings b JOIN events e ON e.id = b.event_id
      WHERE e.name LIKE 'Benchmark $workload %' ORDER BY b.hold_id" > "$results/$workload.bookings.txt"
  fi
  python3 load-tests/summarize.py "$results" "$workload" || failed=1
  sleep 6
  python3 load-tests/capture-metrics.py "$started" "$((finished + 5))" > "$results/$workload.prometheus.json" || failed=1
done

printf 'Benchmark output is in %s\n' "$results"
exit "$failed"

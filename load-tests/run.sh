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
export QUEUEGATE_WEB_IMAGE="${QUEUEGATE_BENCH_PREBUILT_WEB_IMAGE:-queuegate-web:benchmark}"

compose=(docker compose --project-name "queuegate-bench-$run_id" --profile monitoring --profile benchmark)
results="$QUEUEGATE_BENCH_RESULTS"
stats_pid=''
container=''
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
  printf 'Prebuilt gateway image: %s\n' "${QUEUEGATE_BENCH_PREBUILT_WEB_IMAGE:-none}"
  printf 'Baseline duration: %s\n' "${BASELINE_DURATION:-30s}"
  printf 'Sustained step duration: %s\n' "${STEP_DURATION:-2m}"
} > "$results/environment.txt"

"${compose[@]}" build k6
if [[ -n "${QUEUEGATE_BENCH_PREBUILT_WEB_IMAGE:-}" ]]; then
  "${compose[@]}" build api postgres prometheus grafana
  "${compose[@]}" up --no-build --wait --wait-timeout 240 web prometheus grafana
else
  "${compose[@]}" up --build --wait --wait-timeout 240 web prometheus grafana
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
  workloads=(baseline burst sustained confirm)
fi

failed=0
for workload in "${workloads[@]}"; do
  case "$workload" in baseline|burst|sustained|confirm) ;; *) echo "Unknown workload $workload" >&2; exit 2 ;; esac
  printf 'Running %s benchmark\n' "$workload"
  started="$(date +%s)"
  container="queuegate-k6-$run_id-$workload"
  if ! "${compose[@]}" run --no-deps --name "$container" \
    -e "WORKLOAD=$workload" \
    -e "BASELINE_DURATION=${BASELINE_DURATION:-30s}" \
    -e "STEP_DURATION=${STEP_DURATION:-2m}" \
    -e "INCREASE_DURATION=${INCREASE_DURATION:-10s}" \
    -e "BASELINE_RPS=${BASELINE_RPS:-5}" \
    -e "PARTICIPANTS=${PARTICIPANTS:-}" \
    k6 run --log-format raw --out "json=/results/$workload.samples.json.gz" --summary-export "/results/$workload.summary.json" \
      /scripts/queuegate.js 2>&1 | tee "$results/$workload.log"; then
    failed=1
  fi
  finished="$(date +%s)"
  docker cp "$container:/results/." "$results" || failed=1
  docker rm "$container" >/dev/null
  container=""
  "${compose[@]}" exec -T postgres psql -X -v ON_ERROR_STOP=1 -U queuegate -d queuegate \
    < load-tests/check-inventory.sql > "$results/$workload.inventory.txt" || failed=1
  sleep 6
  python3 load-tests/capture-metrics.py "$started" "$((finished + 5))" > "$results/$workload.prometheus.json" || failed=1
done

printf 'Benchmark output is in %s\n' "$results"
exit "$failed"

# QueueGate benchmarks

[Measured local run, 28 November 2026](local-2026-11-28.md)

## Reproduce the workloads

Run from a local Docker host with Compose, Python 3 and available ports 18080, 19090 and 13000. The harness creates a unique Compose project with a new database and Redis volume. It starts the gateway, two APIs, PostgreSQL, Redis, Prometheus and Grafana, then uses the project's k6 container. It removes its own stack and volumes at the end.

```sh
load-tests/run.sh
load-tests/run.sh burst confirm
```

Set `QUEUEGATE_BENCH_HTTP_PORT`, `QUEUEGATE_BENCH_PROMETHEUS_PORT` and `QUEUEGATE_BENCH_GRAFANA_PORT` if those host ports conflict. Set `QUEUEGATE_BENCH_KEEP_STACK=true` to retain the test project for inspection. Use `QUEUEGATE_BENCH_RESULTS` to choose an output directory. Run again on fresh projects to compare repeated trials.

| Workload | Timed requests | Acceptance |
| --- | --- | --- |
| Baseline | 5 authenticated status reads per second for 30 seconds after real joins and admission | All status requests succeed and inventory matches SQL rows |
| Burst | 200 distinct participant accounts each issue one queue join using their own session | All joins succeed and each participant receives one durable hold. The SQL counters match durable rows |
| Sustained | Ramp from 5 to 12 status reads/s, hold for 2 minutes, then ramp to 32/s and hold for 2 minutes | Target rate reached with no dropped iterations, status requests succeed, and inventory matches SQL rows |
| Confirmation contention | 25 simultaneous requests against five admitted holds, with five retries sharing each hold's idempotency key and identity | All requests return a booking, five distinct bookings persist, and capacity is conserved |

Each run writes the container versions, host CPU and memory, k6 summary and compressed samples, and PostgreSQL inventory rows to `raw/<run>/` by default. Per-workload Prometheus captures include per-replica requests and dependency metrics made available by the application. Resource snapshots use Docker's CPU/memory accounting and include the database and Redis. k6 output includes setup/teardown HTTP metrics. Use the custom `workload_latency`, `workload_requests`, `workload_failures` and timing from raw samples when isolating the timed endpoint. The custom admission timer measures time from setup join to the observed hold and includes the poll interval. Host and container resource telemetry covers setup and teardown as well.

The runner defaults to a co-located load generator and app. Record that limitation when reporting latency or throughput. The baseline and sustained phases exercise authenticated status reads, while the join burst and same-hold confirmation cases exercise independent paths. Report them separately.

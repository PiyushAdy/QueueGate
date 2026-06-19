# QueueGate initial local benchmark

Published evidence uses elapsed time from the start of the run.

The run used k6 1.5.0, two QueueGate API containers on Java 25 and Spring Boot 4.0.10, PostgreSQL 16.14, Redis 7.4.9, nginx 1.28.0 and Prometheus 3.5.1. They shared a Linux workstation with a 16-logical-CPU AMD Ryzen 7 7735HS and 12 GiB of RAM. Docker stats sampled the app, gateway and dependencies. [Host and build metadata](evidence/initial-run/environment.txt) · [Container images](evidence/initial-run/images.json)

The measured requests crossed the project’s nginx gateway, including its normal load balancing and request handling. The checked-in nginx configuration was built into a temporary gateway image with default static content because the React TypeScript build was still in progress. The load scripts exercised only the API. The normal benchmark command builds the React bundle in the gateway image. The measured Redis container ran under the base image’s root shell entrypoint. The release runs Redis as its named user, which was checked separately with a fresh volume and password authentication.

This was one local trial with a fresh Compose project. Test setup created distinct accounts, signed in, and created the event; baseline, sustained and confirmation setup also obtained holds. These requests and cleanup contribute to HTTP totals in raw k6 output but do not enter the timed operation percentiles below. Application startup and scenario setup provided the only warmup. The workload and dependencies shared host CPU and memory, and the run did not isolate the application on its own machine.

## Timed requests

| Workload | Successful / attempted | Measured throughput | p50 | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Authenticated status baseline | 151 / 151 | 5.03/s over 30.01 s | 13.18 ms | 16.85 ms | 18.65 ms |
| 200-client queue join burst | 200 / 200 | 641/s over 0.312 s | 159.70 ms | 236.19 ms | 245.62 ms |
| Stepped authenticated status | 5,584 / 5,584 | 21.50/s overall, 12.00/s and 31.94/s on the plateaus | 8.22 ms | 10.83 ms | 12.75 ms |
| Concurrent confirmation retries | 25 / 25 | 134/s over 0.187 s | 122.18 ms | 179.17 ms | 184.31 ms |

Each workload had zero timed request failures and zero dropped iterations. Throughput uses the approximate active span from the first request start to the last response. The sustained test used two 120-second plateaus with 10-second ramps. The short join and confirmation rates describe their specific bursts.

All 200 join requests were accepted. PostgreSQL recorded the last of the 200 unique active holds 20.91 seconds after the first timed join request. nginx forwarded 100 joins to each replica. For the confirmation test it forwarded 13 requests to one replica and 12 to the other. All 25 responses represented five distinct durable bookings, with zero active holds for that event. Inventory counters matched the durable rows after every workload. A PostgreSQL dump restored to a scratch database also passed the inventory checks with those same five bookings. [Join inventory](evidence/initial-run/burst.inventory.txt) · [Confirmation inventory](evidence/initial-run/confirm.inventory.txt) · [Restored inventory](evidence/initial-run/restore.inventory.txt)

## Sampled operational metrics

Both replicas were scraped by Prometheus and served workload requests. The maximum sampled Redis waiting count was 191 and the largest observed mean Redis `EVALSHA` latency over a 30-second window was 4.83 ms, both during the burst. PostgreSQL pool pending connections stayed at zero at scrape time. The highest sampled mean connection acquisition and usage times were 1.27 ms and 2.12 ms. Connection usage measures the time a connection is borrowed. The peak sampled overdue hold delay was 0.849 s. The outbox reached 10 pending records, with the oldest pending record at 0.187 s. These values come from five-second samples. [Burst Prometheus samples](evidence/initial-run/burst.prometheus.json) · [Sustained Prometheus samples](evidence/initial-run/sustained.prometheus.json)

Docker stats recorded peak CPU and memory of 116% and 364 MiB on one API, 92% and 351 MiB on the other, 31% and 97 MiB on PostgreSQL, and 9% and 8 MiB on Redis. CPU percentages use Docker's per-core convention. The snapshots include scenario setup and teardown. [Docker resource samples](evidence/initial-run/resources.jsonl)

## Evidence

- [Baseline summary](evidence/initial-run/baseline.summary.json)
- [Burst summary](evidence/initial-run/burst.summary.json)
- [Sustained summary](evidence/initial-run/sustained.summary.json)
- [Confirmation summary](evidence/initial-run/confirm.summary.json)

I edited the runner's provenance output during this invocation. Bash exited with code 2 while reading the modified script after all four k6 workloads, database assertions and Prometheus exports had completed. The workload and database results come from those completed artifacts.

A subsequent run of the unchanged runner completed a three-second baseline with 16 successful status requests, zero dropped iterations and exit code 0.


## Publication note

Authentication setup data, raw request samples and service logs
are excluded from the public evidence. Benchmark summary metrics
remain unchanged.

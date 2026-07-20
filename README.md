# QueueGate

![Java 25](https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white)
![TypeScript](https://img.shields.io/badge/TypeScript-3178C6?logo=typescript&logoColor=white)
![Lua](https://img.shields.io/badge/Lua-2C2D72?logo=lua&logoColor=white)
[![CI](https://github.com/PiyushAdy/QueueGate/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/PiyushAdy/QueueGate/actions/workflows/ci.yml)

QueueGate is a waiting room for free events with limited tickets. Join the queue, get a timed hold when a ticket opens up, then confirm it before it expires.

## Quick start

Run with Docker Compose.

```bash
git clone https://github.com/PiyushAdy/QueueGate.git
cd QueueGate
cp .env.example .env
docker compose --profile monitoring up -d --build --wait
```

Open [QueueGate](http://localhost:8080) and register to join a demo event. For the [organizer console](http://localhost:8080/organizer), sign in with `organizer@queuegate.test` and `QueueGateDemo2026!` (local demo only).

[API docs](http://localhost:8080/swagger-ui/index.html) · [Screenshots](docs/screenshots/) · [Compose guide](docs/runbooks/compose.md)

## Architecture

```mermaid
flowchart TD
    U[Participant / Organizer] --> W[Nginx gateway + React SPA]
    W --> A1[Spring Boot replica 1]
    W --> A2[Spring Boot replica 2]
    A1 --> P[(PostgreSQL)]
    A2 --> P
    A1 --> R[(Redis)]
    A2 --> R
    M[Prometheus] -. scrape .-> A1
    M -. scrape .-> A2
    G[Grafana] --> M
```

Redis stores the queue and shared sessions. Both replicas use Lua scripts to claim queue entries. PostgreSQL tracks holds and bookings, locks the event before the hold, and enforces one booking per person per event. Retrying a confirmation returns the same receipt.

## Benchmarks

k6 and both API replicas ran on the same machine (Ryzen 7 7735HS, 12 GiB RAM). Each sustained status test ran for two minutes.

| Workload | Successful / attempted | Req/s | p50 (ms) | p95 (ms) | p99 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Status, baseline | 151 / 151 | 5.03 | 6.90 | 9.70 | 11.85 |
| Join burst, 200 VUs | 200 / 200 | 600.16 | 109.73 | 220.70 | 233.64 |
| Join burst, 1,000 VUs | 1,000 / 1,000 | 644.30 | 203.17 | 524.63 | 593.02 |
| Status, 200 req/s target | 24,001 / 24,001 | 200.01 | 2.48 | 3.81 | 4.60 |
| Status, 240 req/s target | 28,801 / 28,801 | 240.01 | 2.39 | 3.69 | 4.42 |
| Confirmation race, 50 VUs | 50 / 50 | 187.71 | 205.28 | 259.21 | 262.00 |
| Replica kill, joins | 30 / 30 | 2.07 | 4.00 | 6.10 | 715.58 |
| Replica kill, confirmation retries | 451 / 451 | 10.02 | 6.00 | 9.00 | 1006.50 |

The confirmation race produced 5 distinct bookings from 50 requests. The replica kill test lost 0 confirmed bookings.

Run `./load-tests/run.sh` with Docker Compose, Python 3 and curl. [Recorded results](docs/benchmarks/evidence/five-workload-run/) · [Apache 2.0](LICENSE)

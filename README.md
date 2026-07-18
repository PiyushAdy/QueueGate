# QueueGate

**A distributed virtual waiting room and reservation system for high-contention event ticketing.**

![Java 25](https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.0-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7.4-DC382D?logo=redis&logoColor=white)
![React](https://img.shields.io/badge/React-TypeScript-61DAFB?logo=react&logoColor=black)
[![CI](https://github.com/PiyushAdy/QueueGate/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/PiyushAdy/QueueGate/actions/workflows/ci.yml)

QueueGate manages flash crowds for limited-capacity, free general-admission events. Participants enter a virtual queue, receive time-limited ticket holds when inventory becomes available, and confirm reservations without overselling. Organizers manage the event lifecycle and monitor reservation activity through a dedicated console.

The system separates fast, Redis-backed admission control from durable PostgreSQL-backed inventory management. Two Spring Boot replicas share state and coordinate background work without relying on sticky sessions.

[Architecture](#architecture) · [Quick start](#quick-start) · [Benchmarks](#performance) · [API](#api) · [Testing](#testing-and-ci)

## Application preview

![QueueGate event discovery](docs/screenshots/discovery.png)

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/event-details.png" width="100%" alt="Event details">
      <br><b>Event discovery and availability</b>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/reservation.png" width="100%" alt="Timed reservation">
      <br><b>Time-limited reservation hold</b>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/confirmation.png" width="100%" alt="Confirmed booking">
      <br><b>Durable booking confirmation</b>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/organizer.png" width="100%" alt="Organizer dashboard">
      <br><b>Organizer inventory dashboard</b>
    </td>
  </tr>
</table>

## Engineering highlights

- Reservation writes lock the event before the hold and check expiry against the PostgreSQL clock after taking the locks. Database constraints enforce one booking per participant per event.
- Redis Lua scripts make queue operations atomic. Admission leases let another replica pick up a claim when a worker stops.
- Confirmation retries recover the same booking receipt. A transactional outbox lets a surviving replica resume delivery, and clients fetch a fresh snapshot after an SSE reconnect.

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

Both API replicas can serve HTTP requests and execute admission, expiry, reconciliation and outbox jobs. Nginx serves the frontend and load-balances API traffic, including unbuffered SSE. PostgreSQL, Redis and the management interfaces are internal to the Compose network by default.

| Component | Responsibility |
| --- | --- |
| PostgreSQL | Event inventory, holds, bookings, accounts, idempotency and outbox |
| Redis | Shared sessions and CSRF state, waiting-room order, admission claims and rate limits |
| Spring Boot workers | Bounded admission, expiry, outbox delivery and reconciliation |
| Nginx + React | Same-origin application, load balancing and participant and organizer interfaces |
| Prometheus + Grafana | Internal metrics on port 8081 and dashboards for traffic, queue depth, expiry lag and outbox backlog |

### Reservation lifecycle

```mermaid
stateDiagram-v2
    [*] --> Waiting: Join open event
    Waiting --> Held: Admission and inventory check
    Waiting --> Left: Leave queue
    Held --> Booked: Confirm before deadline
    Held --> Expired: Deadline passes and worker releases hold
    Held --> Released: Cancel hold
    Booked --> [*]
    Left --> [*]
    Expired --> [*]
    Released --> [*]
```

The inventory invariant is `available = capacity - held_count - booked_count`. Overdue holds remain counted until the expiry transaction releases them. A published event can be scheduled for a future opening; closing an event stops new joins and admissions, but valid existing holds can still confirm before their deadline.

Read the [architecture decision record](docs/adr/001-reservation-authority.md) for lock ordering, queue replay, failure handling and reconciliation details.

## Performance

k6 ran against Nginx serving the production React build. The load generator and stack shared a Linux workstation with a 16-thread Ryzen 7 7735HS and 12 GiB of RAM. The stack ran two API replicas, PostgreSQL 16.14 and Redis 7.4.9. [Run environment](docs/benchmarks/evidence/five-workload-run/environment.txt)

| Workload | Successful / attempted | Throughput (req/s) | p50 (ms) | p95 (ms) | p99 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: |
| Authenticated status baseline | 151 / 151 | 5.03 | 6.90 | 9.70 | 11.85 |
| Queue join burst, 200 VUs | 200 / 200 | 600.16 | 109.73 | 220.70 | 233.64 |
| Queue join burst, 1,000 VUs | 1,000 / 1,000 | 644.30 | 203.17 | 524.63 | 593.02 |
| Sustained status, 200 req/s target | 24,001 / 24,001 | 200.01 | 2.48 | 3.81 | 4.60 |
| Sustained status, 240 req/s target | 28,801 / 28,801 | 240.01 | 2.39 | 3.69 | 4.42 |
| Confirmation race, 50 VUs | 50 / 50 | 187.71 | 205.28 | 259.21 | 262.00 |
| Replica kill, queue joins | 30 / 30 | 2.07 | 4.00 | 6.10 | 715.58 |
| Replica kill, confirmation retries | 451 / 451 | 10.02 | 6.00 | 9.00 | 1006.50 |

Throughput spans the first request start to the last response in each row. Latency excludes setup and teardown and includes retries during the replica-kill workload. The two sustained plateaus ran for two minutes each. The 200- and 1,000-client bursts lasted 0.333 and 1.552 seconds.

All timed operations succeeded with zero dropped iterations. The 50 concurrent confirmation requests returned five distinct durable bookings, and receipt recovery matched those bookings. After `api-2` was killed, the surviving replica served 28 joins and 450 confirmation requests, recovered one admission claim and published four leased outbox records. The inventory checks showed zero oversell and zero lost confirmed bookings.

Run all five workloads with Docker Compose, Python 3 and curl installed.

```bash
./load-tests/run.sh
```

The runner builds the gateway, uses an isolated Compose project, and writes raw results to `docs/benchmarks/raw/`. It uses host ports 18080, 19090 and 13000 by default. When selecting individual workloads, run `chaos` last.

Evidence timestamps are shown as elapsed time from the start of each run.

[Measured evidence](docs/benchmarks/evidence/five-workload-run/) · [Confirmation inventory](docs/benchmarks/evidence/five-workload-run/confirm.inventory.txt) · [Replica-kill results](docs/benchmarks/evidence/five-workload-run/chaos.measured.json)

The [initial benchmark](docs/benchmarks/evidence/initial-run/) covers four workloads, including a 200-client burst and a database restore check.

## Quick start

**Prerequisites:** Docker Engine with the Docker Compose plugin. Java, Maven and Node.js are built into the container workflow; local installations are not required for this path.

```bash
git clone https://github.com/PiyushAdy/QueueGate.git
cd QueueGate
cp .env.example .env
docker compose --profile monitoring up -d --build --wait
```

| Service | Local URL |
| --- | --- |
| QueueGate | http://localhost:8080 |
| Organizer console | http://localhost:8080/organizer |
| Swagger UI | http://localhost:8080/swagger-ui/index.html |
| OpenAPI JSON | http://localhost:8080/v3/api-docs |
| Grafana | http://localhost:3000 |
| Prometheus | http://localhost:9090 |

The default configuration seeds fictional events and a demo organizer. For **local development only**, use the organizer email `organizer@queuegate.test` and password `QueueGateDemo2026!`. Grafana defaults to `admin` / `queuegate-local`. Register a participant using a separate browser profile, since the application maintains one signed-in identity per browser session.

Verify startup:

```bash
docker compose --profile monitoring ps
curl -i http://localhost:8080/healthz  # HTTP 204 from the gateway
curl -fsS http://localhost:8080/api/events
```

For a smaller stack without monitoring, omit `--profile monitoring`. Stop the stack while retaining persistent volumes:

```bash
docker compose --profile monitoring down
```

Before deploying to a public host, replace demo credentials, disable demo seeding, enable secure cookies, configure Redis authentication, use TLS, and keep monitoring and database interfaces private. See the [deployment and operations runbook](docs/runbooks/compose.md).

## User workflows

| Participant | Organizer |
| --- | --- |
| Discover and join open events | Create and edit event drafts |
| Track approximate queue position | Configure capacity, opening time and hold duration |
| Confirm a hold or release it | Publish or close events |
| Retrieve durable booking receipts | Monitor event and reservation activity |

## API

The REST API uses Redis-backed sessions, role-based access control and CSRF protection. Start with `GET /api/auth/csrf`, then register or sign in and refresh the CSRF token. Include the returned CSRF header in write requests.

| Method | Endpoint | Purpose |
| --- | --- | --- |
| GET | `/api/events` | Discover published events |
| POST | `/api/auth/register` | Register a participant |
| POST | `/api/auth/login` | Sign in |
| POST | `/api/events/{id}/queue` | Join waiting room |
| DELETE | `/api/events/{id}/queue` | Leave waiting room |
| GET | `/api/events/{id}/me` | Read participant state |
| GET | `/api/events/{id}/me/events` | Stream status invalidations (SSE) |
| POST | `/api/holds/{id}/confirm` | Confirm a hold with `Idempotency-Key` |
| POST | `/api/holds/{id}/cancel` | Release a hold |
| GET | `/api/me/bookings` | Retrieve bookings |
| POST | `/api/events/{id}/publish` | Publish an event (organizer) |
| POST | `/api/events/{id}/close` | Close an event (organizer) |

Confirmation has no request body. On an uncertain response, retry with the same hold and idempotency key or retrieve the existing receipt. API errors include a machine-readable `code`, a `message`, and a response request ID (`X-Request-ID`). Rate-limited requests return HTTP 429 with `Retry-After`.

Explore the complete contract using [Swagger UI](http://localhost:8080/swagger-ui/index.html) when the stack is running.

## Technology stack

| Layer | Technologies |
| --- | --- |
| Backend | Java 25, Spring Boot 4.0.10, Spring MVC, Spring Security, Spring JDBC, Spring Session |
| Frontend | React, TypeScript, Vite, SSE |
| Persistence | PostgreSQL 16, Flyway |
| Admission | Redis 7.4, Lua |
| Infrastructure | Docker Compose, Nginx |
| Observability | Spring Boot Actuator, Micrometer, Prometheus, Grafana |
| Quality | JUnit, Testcontainers, k6, GitHub Actions |

## Repository structure

```text
backend/       Spring Boot application, migrations, Lua scripts and tests
frontend/      React application and Vite configuration
infra/         Dockerfiles, Nginx, database and monitoring configuration
load-tests/    k6 workloads, inventory checks and benchmark runner
docs/          Architecture decisions, operations, screenshots and benchmark evidence
.github/       Continuous integration workflow
compose.yaml   Multi-service local deployment
```

## Testing and CI

For development outside containers, use Java 25, Maven 3.9+, Node.js 24 and Docker for Testcontainers.

```bash
mvn -B -f backend/pom.xml verify
npm --prefix frontend ci
npm --prefix frontend run build
```

GitHub Actions runs backend verification, the frontend build and a Compose smoke test. The backend tests cover concurrency, expiry after lock waits, Redis recovery, outbox replay and cross-replica session behavior.

## Documentation

- [Architecture decisions and recovery](docs/adr/001-reservation-authority.md)
- [Benchmark results and reproduction](#performance)
- [Benchmark evidence](docs/benchmarks/evidence/)
- [Deployment, backup and recovery runbook](docs/runbooks/compose.md)

## License

[Apache License 2.0](LICENSE)

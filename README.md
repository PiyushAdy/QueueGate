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

- **Concurrency-safe inventory:** PostgreSQL transactions, consistent row-lock ordering and database constraints protect capacity and enforce one booking per participant per event.
- **Distributed admission control:** Redis Lua scripts provide atomic queue operations, best-effort FIFO ordering, claim leases and request rate limiting.
- **Idempotent confirmation:** Repeated confirmation requests recover the same durable booking receipt, even after an uncertain response.
- **Time-limited reservations:** Expiry workers reclaim unused holds. Confirmation checks the database clock after acquiring locks to reject overdue holds.
- **Recoverable event delivery:** A transactional outbox, leased publishing and reconciliation handle interrupted work; delivery may repeat, so consumers refresh authoritative state.
- **Real-time updates:** Server-Sent Events (SSE) with snapshot refresh and polling support recovery after disconnected streams or missed notifications.
- **Operational visibility:** Prometheus metrics, Grafana dashboards, structured logs and request IDs expose system behavior across replicas.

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
| PostgreSQL | Authoritative event inventory, holds, bookings, accounts, shared sessions, idempotency and outbox |
| Redis | Waiting-room ordering, atomic queue operations, claim leases, rate limits and status hints |
| Spring Boot workers | Bounded admission, expiry, outbox delivery and reconciliation |
| Nginx + React | Same-origin application, load balancing and participant/organizer experience |
| Prometheus + Grafana | Request latency, throughput, dependency health, queue depth, expiry lag and outbox backlog |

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

Measured on **28 November 2026** using k6 through the Nginx gateway, two API replicas, PostgreSQL and Redis. These are operation-specific results from one local trial, not a production capacity guarantee.

| Workload | Successful requests | Throughput | p95 latency |
| --- | ---: | ---: | ---: |
| Authenticated status baseline | 151 / 151 | 5.03 req/s | 16.85 ms |
| 200-client queue join burst | 200 / 200 | 641 req/s | 236.19 ms |
| Sustained authenticated status | 5,584 / 5,584 | 21.50 req/s overall | 10.83 ms |
| Concurrent confirmation retries | 25 / 25 | 134 req/s | 179.17 ms |

- All four workloads recorded zero timed request failures and zero dropped iterations.
- The 200-client burst was split evenly across the two replicas; the last of 200 unique active holds was recorded after 20.91 seconds.
- 25 concurrent confirmation requests against five holds produced exactly five distinct durable bookings, with no active holds remaining for that event.
- Inventory counters matched durable rows after each workload; a restored database also passed the inventory checks.

**Test environment:** AMD Ryzen 7 7735HS (16 logical CPUs), 12 GiB RAM, with the load generator and services sharing one Linux workstation. The burst rate is measured over approximately 0.312 seconds; it is not sustained throughput. The trial exercised the API through a gateway with temporary static content, not the final React bundle. The runner exited after the four workloads and evidence captures completed; a subsequent short baseline completed successfully.

[Full benchmark report](docs/benchmarks/local-2026-11-28.md) · [Methodology and reproduction](docs/benchmarks/README.md)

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

The REST API uses PostgreSQL-backed session cookies, role-based access control and CSRF protection. Start with `GET /api/auth/csrf`, then register or sign in and refresh the CSRF token. Include the returned CSRF header in write requests.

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
docs/          Architecture decisions, benchmark evidence and runbooks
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

To reproduce performance workloads (requires Python 3 and Docker):

```bash
./load-tests/run.sh
./load-tests/run.sh burst confirm
```

The benchmark harness creates an isolated Compose project using ports 18080, 19090 and 13000 by default. GitHub Actions runs backend verification, the frontend build and a Compose smoke test. The backend tests cover concurrency, expiry after lock waits, Redis recovery, outbox replay and cross-replica session behavior.

## Scope and limitations

- The reference deployment has two API replicas but a single PostgreSQL and Redis instance on one host; it is not a multi-host high-availability cluster.
- Queue position is approximate and ordering is based on Redis-observed joins. Waiting entries lost during Redis data loss may need to rejoin at the tail.
- Redis notification delivery is not guaranteed exactly once. Clients resynchronize against authoritative snapshots.
- Idempotency and outbox history are currently retained; a production deployment needs a retention policy.
- The application models free general-admission reservations, not payments or assigned seating.

## Documentation

- [Architecture decisions and recovery](docs/adr/001-reservation-authority.md)
- [Benchmark methodology](docs/benchmarks/README.md)
- [Measured performance results](docs/benchmarks/local-2026-11-28.md)
- [Deployment, backup and recovery runbook](docs/runbooks/compose.md)

## License

[Apache License 2.0](LICENSE)

# QueueGate

![Java 25](https://img.shields.io/badge/Java-25-ED8B00?logo=openjdk&logoColor=white)
![TypeScript](https://img.shields.io/badge/TypeScript-3178C6?logo=typescript&logoColor=white)
![Lua](https://img.shields.io/badge/Lua-2C2D72?logo=lua&logoColor=white)
[![CI](https://github.com/PiyushAdy/QueueGate/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/PiyushAdy/QueueGate/actions/workflows/ci.yml)

QueueGate is a virtual waiting room for general admission events. It handles the rush when ticket registration opens and more people show up than there are spots available.

Organizers set the capacity, opening time and how long each person has to claim a ticket. Once registration opens, participants join the queue and can see their approximate position. When it's their turn, QueueGate holds a ticket for them while they confirm. If they cancel or let the timer run out, the ticket goes back to the queue.

For example, if an event has 100 spots, 90 confirmed bookings and 10 active holds, everyone else waits. If one of those holds expires, the next person in line gets a chance to book. The organizer can follow those counts in the dashboard as registration unfolds.

## Screenshots

![QueueGate event discovery](docs/screenshots/discovery.png)

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/event-details.png" width="100%" alt="Event details">
      <br><b>Event details and availability</b>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/reservation.png" width="100%" alt="Timed reservation">
      <br><b>Timed ticket hold</b>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/confirmation.png" width="100%" alt="Confirmed booking">
      <br><b>Booking confirmation</b>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/organizer.png" width="100%" alt="Organizer dashboard">
      <br><b>Organizer dashboard</b>
    </td>
  </tr>
</table>

## Quick start

You'll need Docker with the Compose plugin. The containers build the React frontend and Spring Boot API and start the database, queue and monitoring services.

```bash
git clone https://github.com/PiyushAdy/QueueGate.git
cd QueueGate
cp .env.example .env
docker compose --profile monitoring up -d --build --wait
```

Open [QueueGate](http://localhost:8080), register an account and join an open demo event. Once you get a hold, confirm it to see your booking receipt.

To watch the same event from the organizer's side, open the [organizer console](http://localhost:8080/organizer) in a private window. The local demo login is `organizer@queuegate.test` with password `QueueGateDemo2026!`.

[API docs](http://localhost:8080/swagger-ui/index.html) · [Screenshots](#screenshots) · [Compose guide](docs/runbooks/compose.md)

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

Nginx serves the React app and routes API requests to either Spring Boot replica. Both share sessions in Redis, so a participant can join through one replica and confirm through the other.

**Queue admission.** Redis keeps a separate queue for each event. Workers use a Lua script to claim a batch of entries from the front of the queue. Each claim has a short lease. If a worker stops midway, another can pick up the unfinished work once the lease expires.

**Ticket holds and bookings.** Before issuing a hold, the worker locks the event row in PostgreSQL and checks how many tickets are still available. Confirmation, cancellation and expiry all lock the event before the hold. That order matters when someone clicks confirm just as the timer runs out. The API checks the deadline against the database clock after acquiring both locks. If confirmation already succeeded, a retry returns the original receipt.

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

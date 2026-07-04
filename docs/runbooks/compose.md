# QueueGate Compose operations

## Start and check the stack

```sh
docker compose up --build --wait
curl -fsS http://127.0.0.1:8080/healthz
curl -fsS http://127.0.0.1:8080/api/events
docker compose ps
```

The browser uses one origin on port 8080. Nginx serves React and sends `/api/` to both API replicas, including unbuffered SSE. Both replicas share HTTP sessions in Redis. The gateway starts after both APIs pass readiness. PostgreSQL, Redis and the API management interfaces use the Compose network. Container health and Prometheus use management port 8081.

For a local demo, Compose seeds test events and the organizer `organizer@queuegate.test` with password `QueueGateDemo2026!`. Sign up through the site for a participant account. Use the matching role account when verifying organizer and participant flows.

## Monitoring and replica verification

```sh
docker compose --profile monitoring up --build --wait
curl -fsS 'http://127.0.0.1:9090/api/v1/query?query=up%7Bjob%3D%22queuegate%22%7D'
docker compose exec -T api curl -fsS http://localhost:8081/actuator/health/readiness
docker compose exec -T api-2 curl -fsS http://localhost:8081/actuator/health/readiness
```

Both targets should return `up=1`. Grafana is at `http://127.0.0.1:3000`, with the **QueueGate operations** dashboard preloaded. The local default login is `admin` / `queuegate-local`. The dashboard includes throughput, HTTP errors and latency, pool saturation, Redis waiting depth, hold expiry lag, outbox backlog, and durable counter discrepancies. Alerts surface in Prometheus. API logs use Logstash JSON by default. Set `QUEUEGATE_LOG_FORMAT` to override the Spring Boot console format. For remote access to these local-only interfaces, use an authenticated SSH tunnel.

To verify session continuity during disposable testing, sign in as a participant, load an event and open its stream. Stop `api-2`, check that state refresh and booking still work, then restart `api-2` and repeat with `api`. After restarting both services, each Prometheus target should recover. A single host has one failure domain. The benchmark harness demonstrates both replicas handled workload requests through the gateway.

## Release and rollback

1. Build and tag the API and web release together, using an immutable revision such as a Git SHA. Set `QUEUEGATE_API_IMAGE` and `QUEUEGATE_WEB_IMAGE` in a private host environment file to those tags. Both files and backups should be readable only by the deployment operator.
2. Configure unique `QUEUEGATE_DB_ADMIN_PASSWORD`, `QUEUEGATE_DB_PASSWORD`, `QUEUEGATE_REDIS_PASSWORD`, `QUEUEGATE_ORGANIZER_EMAIL` and `QUEUEGATE_ORGANIZER_PASSWORD`. Set `QUEUEGATE_SEED_DEMO=false` and `QUEUEGATE_SECURE_COOKIES=true`. When enabling monitoring, provision a unique `QUEUEGATE_GRAFANA_PASSWORD` before the first start with an empty Grafana volume. Changing its environment value does not reset the password stored in an existing database.
3. Keep `QUEUEGATE_BIND_ADDRESS=127.0.0.1` and route HTTPS from your host TLS gateway to `127.0.0.1:8080`. Keep stream buffering disabled and choose a read timeout longer than the SSE heartbeat on the outer gateway. Prune public firewall access to the intended host ports. Use an HTTPS browser origin for secure session cookies.
4. Take and verify a PostgreSQL backup before an upgrade. The new APIs apply Flyway migrations at startup with the database migration lock. Build from the release source with `docker compose --env-file host.env build`, or load all matching app and infrastructure images. Start with `docker compose --env-file host.env up --no-build --wait`. Add `--profile monitoring` to both commands when using Prometheus and Grafana. Check both readiness endpoints, Prometheus targets, and one real participant and organizer flow.
5. To roll back a compatible release, restore both previous image tags and run `docker compose up --no-build --wait`. For a schema change incompatible with the prior API, stop gateway traffic and stop both APIs before restoring the matching backup to a fresh database. Confirm the permitted data-loss window before selecting that recovery path. Record whether any writes occurred since the backup.

For the Redis-session cutover, stop the gateway and both JDBC-session API replicas before starting the V4 release. V4 drops both JDBC session tables, and participants and organizers sign in again after the upgrade.

PostgreSQL uses a named volume. Both passwords are initialized when its volume is empty. The API uses a non-superuser account scoped to the application database, where it owns tables for Flyway migrations. The admin account is reserved for backups and role management. Rotate credentials in PostgreSQL before changing them on the replicas. Redis is configured with an append-only file on its own named volume. Account and booking recovery depends on restoring PostgreSQL. Queue indexes can be rebuilt from durable state where supported, and participants with missing waiting entries can rejoin.

## Backup and restore rehearsal

Run backups from the deployment directory in a private shell with the same Compose project and host environment used for the release. Transfer encrypted copies to the configured backup destination and record retention separately.

```sh
umask 077
docker compose exec -T postgres pg_dump -U postgres -d queuegate -Fc > queuegate.dump
docker compose exec -T postgres pg_restore -l < queuegate.dump
```

For a restore rehearsal on a Compose project you control, create a new scratch database in the PostgreSQL container, restore the dump and read its inventory. Use a unique scratch database name per run.

```sh
docker compose exec -T postgres createdb -U postgres -O queuegate queuegate_restore_check
docker compose exec -T postgres pg_restore -U postgres --role=queuegate -d queuegate_restore_check \
  --no-owner --exit-on-error < queuegate.dump
docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U queuegate \
  -d queuegate_restore_check < load-tests/check-inventory.sql
```

Record restore elapsed time and counts, then clean up the scratch database after verification.

For a release recovery, keep the verified restored database. Stop the gateway and both API replicas before switching the database used for writes. Create a local `restore.override.yaml` on the deployment host with the database you verified.

```yaml
services:
  api:
    environment:
      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/queuegate_restore_check
  api-2:
    environment:
      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/queuegate_restore_check
```

Run `docker compose --env-file host.env -f compose.yaml -f restore.override.yaml up --no-build --wait api api-2` with the selected image versions. Check both internal readiness endpoints, then bring up the gateway with the same Compose arguments. Verify a booking receipt for a known account before reopening external traffic. Use the same override in future Compose operations until the recovered database is promoted. Record the backup timestamp and any expected loss of later writes.

## Triage

| Symptom | Checks and recovery |
| --- | --- |
| Gateway returns 502 or 503 | Inspect `docker compose ps`, API readiness on 8081 and the logs from both replicas. Check Docker network resolution and PostgreSQL availability before restarting the gateway. |
| Join or authenticated status reports temporary unavailability | Inspect Redis health and logs. After Redis recovers, use SQL-backed status to recover holds and bookings. Entries missing from Redis may require rejoining. |
| Confirmation response is lost | Fetch the participant state and retry with the original idempotency key while in doubt. Inspect the existing receipt after a booking appears. |
| Pending events or expiry lag climbs | Check worker logs, database pool waits and replica health. Use the dashboard to identify whether PostgreSQL or Redis is saturated. |
| Inventory discrepancy alert | Preserve the database and logs, close admissions for the affected event and inspect durable active holds and bookings. Use an audited recovery change for any counter correction. |

Docker Compose dependencies expedite startup. They do not provide failover between hosts or automatic cluster recovery.

## Replay one terminal outbox event

Repair the publishing dependency first, then choose an exact outbox UUID from the incident evidence. Record the event type, aggregate, original attempts, failure timestamp, incident ID and approving operator in the incident record. The reset below selects and locks one terminal row and returns the result for the same record. Replace the example UUID with the affected row before running it.

```sh
docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U queuegate -d queuegate \
  -v outbox_id='11111111-1111-1111-1111-111111111111' <<'SQL'
BEGIN;
SELECT id, event_type, aggregate_id, attempts, failed_at
FROM outbox
WHERE id = :'outbox_id'::uuid AND failed_at IS NOT NULL AND published_at IS NULL
FOR UPDATE;

UPDATE outbox
SET failed_at = NULL, retry_at = clock_timestamp(), attempts = 0,
    lease_token = NULL, leased_until = NULL
WHERE id = :'outbox_id'::uuid AND failed_at IS NOT NULL AND published_at IS NULL
RETURNING id, attempts, retry_at;
COMMIT;
SQL
```

Check that exactly one row was printed and updated. Observe its `published_at` timestamp, outbox metrics and application logs. If it fails again, record the new evidence before choosing any further retry. Outbox delivery can send a signal more than once. Consumers refresh their authoritative state after receiving a signal.

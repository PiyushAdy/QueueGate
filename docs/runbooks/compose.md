# Running QueueGate with Compose

After the [quick start](../../README.md#quick-start), check the gateway and both API replicas.

```sh
curl -fsS http://localhost:8080/healthz
docker compose ps
docker compose logs --tail=50 api api-2
```

[Grafana](http://localhost:3000) uses `admin` / `queuegate-local` locally. Check both API replicas in [Prometheus](http://localhost:9090/targets).

Stop the stack with `docker compose --profile monitoring down`. This keeps the data volumes.

## Deployment

- Copy [.env.example](../../.env.example) to a private file and set unique database, Redis, organizer and Grafana credentials.
- Set `QUEUEGATE_SEED_DEMO=false` and `QUEUEGATE_SECURE_COOKIES=true`. Keep the loopback binding and proxy HTTPS to port 8080 with buffering off for event streams.
- Back up PostgreSQL before upgrading. If migrating from JDBC sessions, stop the gateway and both APIs first. Flyway V4 drops the session tables and users must sign in again.

## Backup and restore check

Use the same Compose project and environment as the running stack. Choose a fresh database name for each restore check.

```sh
umask 077
dump="$HOME/queuegate-$(date +%Y%m%d-%H%M%S).dump"
docker compose exec -T postgres pg_dump -U postgres -d queuegate -Fc > "$dump"

check_db="restore_$(date +%s)"
docker compose exec -T postgres createdb -U postgres -O queuegate "$check_db"
docker compose exec -T postgres pg_restore -U postgres --role=queuegate \
  --no-owner --exit-on-error -d "$check_db" < "$dump"
docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U queuegate \
  -d "$check_db" < load-tests/check-inventory.sql
```

For a rollback across incompatible schemas, stop the gateway and both APIs before switching to a verified restore. Writes after the backup will be missing.

# Sourced by run.sh. All gates and kills target the runner's isolated Compose project.
bench_sql() {
  "${compose[@]}" exec -T postgres psql -X -qAt -v ON_ERROR_STOP=1 -U queuegate -d queuegate "$@"
}

redis_cli() {
  local reply status
  reply="$("${compose[@]}" exec -T redis sh -c '
    if [ -n "$QUEUEGATE_REDIS_PASSWORD" ]; then
      export REDISCLI_AUTH="$QUEUEGATE_REDIS_PASSWORD"
    else
      unset REDISCLI_AUTH
    fi
    # redis-cli can report a failed handshake on stderr and still run the command.
    { diagnostic=$(redis-cli -e --raw "$@" 2>&1 >&3); status=$?; } 3>&1
    if [ -n "$diagnostic" ]; then
      printf "%s\n" "$diagnostic" >&2
      exit 1
    fi
    exit "$status"
  ' redis-cli "$@")" || {
    status=$?
    if [[ -n "$reply" ]]; then
      printf '%s\n' "$reply" >&2
    fi
    return "$status"
  }
  printf '%s\n' "$reply"
}

container_ip() {
  docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$1"
}

arm_chaos() {
  victim="$("${compose[@]}" ps -q api-2)"
  survivor="$("${compose[@]}" ps -q api)"
  victim_ip="$(container_ip "$victim")"
  survivor_ip="$(container_ip "$survivor")"
  docker update --restart=no "$victim" >/dev/null

  # Stop api-2 after real lease acquisition. The survivor may handle other
  # events as usual, but leaves this event's booking deliveries to api-2.
  bench_sql -v victim_ip="$victim_ip" <<'SQL'
CREATE TABLE benchmark_chaos_gate (victim inet, armed boolean);
INSERT INTO benchmark_chaos_gate VALUES (:'victim_ip', true);

-- Let api-2 claim this event before the kill, even when the shared cadence
-- consistently favors api. HTTP queries and all other events remain visible.
ALTER TABLE events ENABLE ROW LEVEL SECURITY;
ALTER TABLE events FORCE ROW LEVEL SECURITY;
CREATE POLICY benchmark_chaos_admission ON events USING (
    name NOT LIKE 'Benchmark chaos-joins %'
    OR current_query() NOT LIKE '%GREATEST(0, capacity - held_count - booked_count) AS available%'
    OR NOT EXISTS (SELECT 1 FROM benchmark_chaos_gate WHERE armed AND victim <> inet_client_addr())
);

CREATE FUNCTION benchmark_chaos_hold_gate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM benchmark_chaos_gate WHERE armed AND victim = inet_client_addr())
       AND EXISTS (SELECT 1 FROM events WHERE id = NEW.event_id AND name LIKE 'Benchmark chaos-joins %') THEN
        RAISE LOG 'benchmark-victim-claim % % %', NEW.event_id, NEW.user_id, NEW.queue_entry_id;
        PERFORM pg_advisory_xact_lock(738412);
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION benchmark_chaos_outbox_gate() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE victim_address inet;
BEGIN
    SELECT victim INTO victim_address FROM benchmark_chaos_gate WHERE armed;
    IF victim_address IS NOT NULL AND NEW.event_type = 'BOOKING_CONFIRMED'
       AND EXISTS (SELECT 1 FROM events WHERE id = NEW.aggregate_id AND name LIKE 'Benchmark chaos %') THEN
        IF NEW.lease_token IS DISTINCT FROM OLD.lease_token AND NEW.lease_token IS NOT NULL
           AND inet_client_addr() <> victim_address THEN
            RETURN NULL;
        END IF;
        IF NEW.published_at IS NOT NULL AND OLD.published_at IS NULL AND inet_client_addr() = victim_address THEN
            PERFORM pg_advisory_xact_lock(738412);
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER benchmark_chaos_hold_gate BEFORE INSERT ON holds
FOR EACH ROW EXECUTE FUNCTION benchmark_chaos_hold_gate();
CREATE TRIGGER benchmark_chaos_outbox_gate BEFORE UPDATE ON outbox
FOR EACH ROW EXECUTE FUNCTION benchmark_chaos_outbox_gate();
SQL

  bench_sql -c "SET application_name = 'queuegate-benchmark-gate';
    SELECT pg_advisory_lock(738412); SELECT pg_sleep(120)" > "$results/chaos.gate.log" 2>&1 &
  gate_pid=$!
  for ((attempt = 0; attempt < 50; attempt++)); do
    if [[ "$(bench_sql -c "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND objid = 738412 AND granted)")" == t ]]; then
      return 0
    fi
    sleep 0.2
  done
  return 1
}

kill_replica_under_load() {
  local event user entry prefix token expiry outbox command_started
  for ((attempt = 0; attempt < 180; attempt++)); do
    read -r event user entry <<< "$("${compose[@]}" logs --no-color --no-log-prefix postgres |
      awk '/LOG:.*benchmark-victim-claim/ {line = $(NF-2) " " $(NF-1) " " $NF} END {print line}')"
    if [[ -n "$entry" ]]; then
      prefix="queuegate:event:{$event}"
      token="$(redis_cli HGET "$prefix:tokens" "$user")" || return 1
      expiry="$(redis_cli ZSCORE "$prefix:claimed" "$user")" || return 1
      outbox="$(bench_sql -c "SELECT string_agg(o.id::text, ',' ORDER BY o.id)
        FROM outbox o JOIN events e ON e.id = o.aggregate_id
        WHERE e.name LIKE 'Benchmark chaos %' AND o.event_type = 'BOOKING_CONFIRMED'
          AND o.published_at IS NULL AND o.leased_until > clock_timestamp()")"
      if [[ -n "$token" && -n "$outbox" && "${expiry:-0}" -gt "$(date +%s%3N)" ]]; then
        break
      fi
    fi
    sleep 0.2
  done
  if (( attempt == 180 )); then
    echo 'Timed out waiting for api-2 to acquire the admission and outbox leases' >&2
    bench_sql -c "UPDATE benchmark_chaos_gate SET armed = false;
      SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'queuegate-benchmark-gate'" >/dev/null
    return 1
  fi

  command_started="$(date +%s%3N)"
  docker kill "$victim" >/dev/null
  # PostgreSQL can finish an already-running autocommit statement after its
  # client dies. Close the victim's backends before releasing the test gate.
  bench_sql -v victim_ip="$victim_ip" > "$results/chaos.disconnected-backends.txt" <<'SQL'
SELECT pid, pg_terminate_backend(pid, 5000)
FROM pg_stat_activity
WHERE datname = current_database() AND usename = current_user AND client_addr = :'victim_ip'::inet;
SQL
  if [[ "$(bench_sql -c "SELECT count(*) FROM pg_stat_activity WHERE client_addr = '$victim_ip'::inet")" != 0 ]]; then
    echo 'api-2 still has database connections after SIGKILL' >&2
    return 1
  fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$command_started" "$victim_ip" "$survivor_ip" \
    "$event" "$user" "$entry" "$token" "$expiry" > "$results/chaos.kill.tsv"
  bench_sql -c "SELECT id, extract(epoch FROM leased_until) FROM outbox WHERE id IN (
    SELECT unnest(string_to_array('$outbox', ','))::uuid) ORDER BY id" > "$results/chaos.leased-outbox.txt"
  bench_sql -c "UPDATE benchmark_chaos_gate SET armed = false;
    SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'queuegate-benchmark-gate'" >/dev/null

  for ((attempt = 0; attempt < 95; attempt++)); do
    bench_sql -c "SELECT id, extract(epoch FROM published_at) FROM outbox
      WHERE id IN (SELECT unnest(string_to_array('$outbox', ','))::uuid)
        AND published_at IS NOT NULL AND failed_at IS NULL AND lease_token IS NULL ORDER BY id" \
      > "$results/chaos.published-outbox.txt"
    if [[ "$(wc -l < "$results/chaos.published-outbox.txt")" == "$(wc -l < "$results/chaos.leased-outbox.txt")" ]]; then
      break
    fi
    sleep 0.5
  done

  bench_sql -c "SELECT id, extract(epoch FROM created_at) FROM holds WHERE event_id = '$event'
    AND user_id = '$user' AND queue_entry_id = '$entry'" > "$results/chaos.reclaimed-hold.txt"
  token="$(redis_cli HGET "$prefix:tokens" "$user")" || return 1
  [[ -s "$results/chaos.reclaimed-hold.txt" && -z "$token" &&
     "$(docker inspect -f '{{.State.Running}} {{.State.ExitCode}}' "$victim")" == 'false 137' &&
     "$(docker inspect -f '{{.State.Health.Status}}' "$survivor")" == healthy &&
     "$attempt" -lt 95 ]]
}

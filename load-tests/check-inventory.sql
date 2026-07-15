\pset pager off

SELECT e.id, e.name, e.capacity, e.held_count, e.booked_count,
       (SELECT count(*) FROM holds h WHERE h.event_id = e.id AND h.state = 'ACTIVE') AS active_hold_rows,
       (SELECT count(*) FROM bookings b WHERE b.event_id = e.id) AS booking_rows,
       (SELECT min(created_at) FROM holds h WHERE h.event_id = e.id) AS first_hold,
       (SELECT max(created_at) FROM holds h WHERE h.event_id = e.id) AS last_hold
FROM events e
WHERE e.name LIKE 'Benchmark %'
ORDER BY e.name;

DO $check$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM events e
        WHERE e.held_count < 0
           OR e.booked_count < 0
           OR e.held_count + e.booked_count > e.capacity
           OR e.held_count <> (SELECT count(*) FROM holds h WHERE h.event_id = e.id AND h.state = 'ACTIVE')
           OR e.booked_count <> (SELECT count(*) FROM bookings b WHERE b.event_id = e.id)
    ) THEN
        RAISE EXCEPTION 'Inventory counters do not match durable rows';
    END IF;
    IF EXISTS (
        SELECT 1 FROM events
        WHERE (name LIKE 'Benchmark confirm %' OR name LIKE 'Benchmark chaos %')
          AND (booked_count <> 5 OR held_count <> 0)
    ) THEN
        RAISE EXCEPTION 'Confirmation workload did not finish with five bookings and zero active holds';
    END IF;
    IF EXISTS (
        SELECT 1 FROM events
        WHERE (name LIKE 'Benchmark burst_%' OR name LIKE 'Benchmark chaos-joins %')
          AND (held_count <> capacity OR booked_count <> 0)
    ) THEN
        RAISE EXCEPTION 'Queue workload did not finish with one active hold per participant';
    END IF;
END;
$check$;

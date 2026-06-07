CREATE INDEX events_admission_scan_idx ON events (id)
    WHERE status = 'OPEN' AND booked_count < capacity;
DROP INDEX outbox_pending;

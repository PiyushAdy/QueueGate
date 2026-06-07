ALTER TABLE outbox
    ADD COLUMN lease_token uuid,
    ADD COLUMN leased_until timestamptz,
    ADD COLUMN failed_at timestamptz;

CREATE INDEX outbox_deliverable_idx ON outbox (retry_at, created_at)
    WHERE published_at IS NULL AND failed_at IS NULL;

CREATE INDEX outbox_aggregate_activity_idx ON outbox (aggregate_id, version DESC);

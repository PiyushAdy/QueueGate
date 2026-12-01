CREATE TABLE users (
    id uuid PRIMARY KEY,
    email text NOT NULL UNIQUE,
    password_hash text NOT NULL,
    role text NOT NULL CHECK (role IN ('PARTICIPANT', 'ORGANIZER'))
);

CREATE TABLE events (
    id uuid PRIMARY KEY,
    organizer_id uuid NOT NULL REFERENCES users(id),
    name text NOT NULL,
    description text,
    location text,
    category text,
    artwork text,
    event_at timestamptz,
    opens_at timestamptz NOT NULL,
    hold_duration_seconds integer NOT NULL CHECK (hold_duration_seconds > 0),
    capacity integer NOT NULL CHECK (capacity > 0),
    held_count integer NOT NULL DEFAULT 0 CHECK (held_count >= 0),
    booked_count integer NOT NULL DEFAULT 0 CHECK (booked_count >= 0),
    status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'OPEN', 'CLOSED')),
    version bigint NOT NULL DEFAULT 0,
    CHECK (held_count + booked_count <= capacity)
);
CREATE INDEX events_by_organizer ON events (organizer_id, opens_at, id);

CREATE TABLE holds (
    id uuid PRIMARY KEY,
    event_id uuid NOT NULL REFERENCES events(id),
    user_id uuid NOT NULL REFERENCES users(id),
    queue_entry_id uuid NOT NULL UNIQUE,
    state text NOT NULL CHECK (state IN ('ACTIVE', 'CONFIRMED', 'EXPIRED', 'CANCELLED')),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL
);
CREATE UNIQUE INDEX holds_active_by_user_event ON holds (event_id, user_id) WHERE state = 'ACTIVE';
CREATE INDEX holds_due ON holds (expires_at, id) WHERE state = 'ACTIVE';
CREATE INDEX holds_history_by_user_event ON holds (event_id, user_id, created_at DESC, id DESC);

CREATE TABLE bookings (
    id uuid PRIMARY KEY,
    reference text NOT NULL UNIQUE,
    event_id uuid NOT NULL REFERENCES events(id),
    user_id uuid NOT NULL REFERENCES users(id),
    hold_id uuid NOT NULL UNIQUE REFERENCES holds(id),
    confirmed_at timestamptz NOT NULL,
    UNIQUE (event_id, user_id)
);
CREATE INDEX bookings_by_user ON bookings (user_id, confirmed_at DESC, id);

CREATE TABLE idempotency_keys (
    owner_id uuid NOT NULL REFERENCES users(id),
    operation text NOT NULL,
    key text NOT NULL,
    request_hash text NOT NULL,
    result_reference uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (owner_id, operation, key),
    FOREIGN KEY (result_reference) REFERENCES bookings(id) DEFERRABLE INITIALLY DEFERRED
);

CREATE TABLE outbox (
    id uuid PRIMARY KEY,
    event_type text NOT NULL,
    aggregate_id uuid NOT NULL REFERENCES events(id),
    version bigint NOT NULL,
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_at timestamptz,
    attempts integer NOT NULL DEFAULT 0,
    retry_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (aggregate_id, version)
);
CREATE INDEX outbox_pending ON outbox (retry_at, created_at) WHERE published_at IS NULL;

CREATE TABLE spring_session (
    primary_id char(36) PRIMARY KEY,
    session_id char(36) NOT NULL UNIQUE,
    creation_time bigint NOT NULL,
    last_access_time bigint NOT NULL,
    max_inactive_interval integer NOT NULL,
    expiry_time bigint NOT NULL,
    principal_name varchar(100)
);
CREATE INDEX spring_session_expiry ON spring_session (expiry_time);
CREATE INDEX spring_session_principal ON spring_session (principal_name);
CREATE TABLE spring_session_attributes (
    session_primary_id char(36) NOT NULL REFERENCES spring_session(primary_id) ON DELETE CASCADE,
    attribute_name varchar(200) NOT NULL,
    attribute_bytes bytea NOT NULL,
    PRIMARY KEY (session_primary_id, attribute_name)
);

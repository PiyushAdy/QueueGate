# Reservation authority and recovery

## Decision

PostgreSQL is the reservation authority. A Spring Boot replica can accept the HTTP request or run an admission, expiry, reconciliation, or outbox job. The session is shared in PostgreSQL. The Vite frontend and API use one origin through nginx, and unsafe requests require a session CSRF token.

Published event configuration is immutable. The persisted OPEN state represents a published event. Before its opening instant the API returns SCHEDULED. Capacity held but unbooked can reopen on release. An event is fully booked once booked tickets reach capacity. Closing stops new admissions, and a valid hold can still confirm.

## Durable inventory

Mutations lock the event before the hold and compare the hold deadline against the PostgreSQL clock after obtaining the locks. The active hold and confirmed booking constraints backstop the mutation code. Hold expiry, cancellation, and confirmation all require a legal transition out of ACTIVE. Active inventory includes overdue holds until the expiry worker commits their release.

An idempotency key is scoped to caller and operation. For confirmation, the hold in the request path is the request identity. A repeat of the same key and hold returns the committed receipt. A different key for a confirmed hold still resolves to the same booking. The database permanently prevents a second booking for that participant and event.

## Queue and distribution

Redis Lua scripts make join, rank lookup, leave, claim, and acknowledgement atomic within an event. The sequence gives best-effort FIFO for Redis-observed joins. Claimed entries remain in the queue until their SQL outcome is known. A claim lease permits retry. A stale worker token cannot remove a newer claim, and SQL queue-entry uniqueness prevents replay from issuing another hold. Leave is accepted before a claim. During a claim, the participant can check again and cancel a durable hold if one was issued.

Across replicas, a shared Redis cadence key limits one event to the configured admission batch per interval. The inventory shown on a worker's scan is a hint. The transaction validates capacity and lifecycle again. An absent waiting entry after Redis data loss can be recreated by joining at the tail. Durable holds and receipts stay accessible during a Redis outage. Redis-backed joins fail closed, while own-status reads degrade to PostgreSQL and report the waiting-room outage when it affects the result.

## Delivery and reconciliation

The mutation and its outbox event commit in one SQL transaction. Publishers acquire bounded row leases with `SKIP LOCKED` and publish outside the lock. An interrupted delivery can send again after the lease expires. A durable queue acknowledgement matches the original entry ID, so an older replay cannot remove a newer entry. SSE messages are invalidations. Clients resync independently after a dropped notification or connection.

Reconciliation removes queue projections whose exact entry already has a SQL hold and clears queues for terminal events. Inventory reconciliation detects counter mismatches and reports them for operator investigation. It never rewrites authoritative counters automatically. The deployment runbook describes how to inspect and replay terminal outbox records.

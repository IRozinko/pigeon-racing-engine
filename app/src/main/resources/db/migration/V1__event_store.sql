-- Append-only event store. Rows are never updated or deleted by the application.
-- payload keeps the accepted JSON; key columns exist for uniqueness (idempotency) and lookup.

CREATE TABLE timer_event (
    timer_id    TEXT        NOT NULL,
    seq         BIGINT      NOT NULL,
    type        TEXT        NOT NULL CHECK (type IN ('arrival', 'power_on', 'clock_check')),
    race_id     TEXT,
    payload     JSONB       NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (timer_id, seq)          -- protocol: (timer_id, seq) is unique per timer event
);
CREATE INDEX timer_event_arrival_race ON timer_event (race_id) WHERE type = 'arrival';

CREATE TABLE race (
    race_id     TEXT        PRIMARY KEY, -- business identity of a race registration
    payload     JSONB       NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE ring_replacement (
    old_ring    TEXT        NOT NULL,
    new_ring    TEXT        NOT NULL,
    payload     JSONB       NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (old_ring, new_ring)
);

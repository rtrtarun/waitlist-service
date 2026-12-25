-- V2: audit columns. Rows that already exist get the time of this migration.
-- updated_at has a default only: nothing advances it on UPDATE yet.
-- Fail startup, rather than wait without end, if another session holds a table lock.
SET LOCAL lock_timeout = '5s';

ALTER TABLE offerings
    ADD COLUMN created_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN updated_at timestamptz NOT NULL DEFAULT now();

ALTER TABLE learners
    ADD COLUMN created_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN updated_at timestamptz NOT NULL DEFAULT now();

ALTER TABLE registrations
    ADD COLUMN created_at timestamptz NOT NULL DEFAULT now(),
    ADD COLUMN updated_at timestamptz NOT NULL DEFAULT now();

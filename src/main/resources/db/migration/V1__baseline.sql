-- V1: the schema as it stood before Flyway (PostgreSQL 13+). Idempotent: it also runs over a pre-Flyway database.
CREATE SEQUENCE IF NOT EXISTS registration_seq;

CREATE TABLE IF NOT EXISTS offerings (
    offering_id   text PRIMARY KEY,
    capacity      integer NOT NULL CHECK (capacity >= 1),
    prerequisites text[]  NOT NULL DEFAULT '{}'
);

CREATE TABLE IF NOT EXISTS learners (
    learner_id        text PRIMARY KEY,
    completed_courses text[] NOT NULL DEFAULT '{}'
);

-- One row per learner per offering: uniqueness and enrolled/waitlisted disjointness hold by construction.
-- queue_seq orders the waitlist (assigned on join, never changed); enrolled_seq orders enrolled learners.
CREATE TABLE IF NOT EXISTS registrations (
    offering_id  text   NOT NULL REFERENCES offerings (offering_id),
    learner_id   text   NOT NULL,
    state        text   NOT NULL CHECK (state IN ('ENROLLED', 'WAITLISTED')),
    queue_seq    bigint NOT NULL DEFAULT nextval('registration_seq'),
    enrolled_seq bigint,
    PRIMARY KEY (offering_id, learner_id),
    CHECK ((state = 'ENROLLED') = (enrolled_seq IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS idx_registrations_queue ON registrations (offering_id, state, queue_seq);

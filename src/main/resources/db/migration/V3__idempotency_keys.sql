-- V3: responses kept for the Idempotency-Key header (H2-07). Only SHA-256 digests of the scope (subject, operation,
-- learnerId, key) and of the request are stored, never the key or the subject. Rows count for 24 hours; expired rows
-- are deleted in small batches by later keyed requests.
CREATE TABLE idempotency_keys (
    offering_id  text     NOT NULL,
    scope_hash   text     NOT NULL,
    request_hash text     NOT NULL,
    status       smallint NOT NULL,
    body         text     NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (offering_id, scope_hash)
);

CREATE INDEX idx_idempotency_keys_created ON idempotency_keys (offering_id, created_at);

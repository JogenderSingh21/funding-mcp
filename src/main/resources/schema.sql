-- SPEC §3. Every row carries nonprofit_id; cross-nonprofit links are impossible because
-- child rows reference (id, nonprofit_id) pairs through composite foreign keys.
CREATE TABLE nonprofit (
    id   TEXT PRIMARY KEY,
    name TEXT NOT NULL
);

CREATE TABLE staff (
    id           TEXT PRIMARY KEY,
    nonprofit_id TEXT NOT NULL REFERENCES nonprofit (id),
    display_name TEXT NOT NULL,
    role         TEXT NOT NULL CHECK (role IN ('CASE_WORKER', 'PROGRAM_MANAGER', 'FINANCE')),
    active       INTEGER NOT NULL CHECK (active IN (0, 1)),
    UNIQUE (id, nonprofit_id)
);

CREATE TABLE participant (
    id           TEXT PRIMARY KEY,
    nonprofit_id TEXT NOT NULL REFERENCES nonprofit (id),
    display_name TEXT NOT NULL,
    UNIQUE (id, nonprofit_id)
);

CREATE TABLE fund (
    id               TEXT PRIMARY KEY,
    nonprofit_id     TEXT NOT NULL REFERENCES nonprofit (id),
    name             TEXT NOT NULL,
    allocation_cents INTEGER NOT NULL CHECK (allocation_cents > 0),
    committed_cents  INTEGER NOT NULL DEFAULT 0 CHECK (committed_cents >= 0),
    paid_cents       INTEGER NOT NULL DEFAULT 0 CHECK (paid_cents >= 0),
    CHECK (committed_cents + paid_cents <= allocation_cents),
    UNIQUE (id, nonprofit_id)
);

CREATE TABLE assistance_request (
    id             TEXT PRIMARY KEY,
    nonprofit_id   TEXT NOT NULL REFERENCES nonprofit (id),
    participant_id TEXT NOT NULL,
    fund_id        TEXT NOT NULL,
    purpose        TEXT NOT NULL CHECK (length(purpose) BETWEEN 1 AND 500),
    amount_cents   INTEGER NOT NULL CHECK (amount_cents > 0 AND amount_cents <= 999999999),
    status         TEXT NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'PAID')),
    created_by     TEXT NOT NULL,
    created_at     TEXT NOT NULL,
    decided_by     TEXT,
    decided_at     TEXT,
    decision_note  TEXT CHECK (decision_note IS NULL OR length(decision_note) <= 500),
    CHECK ((status = 'PENDING') = (decided_by IS NULL)),
    UNIQUE (id, nonprofit_id),
    FOREIGN KEY (participant_id, nonprofit_id) REFERENCES participant (id, nonprofit_id),
    FOREIGN KEY (fund_id, nonprofit_id) REFERENCES fund (id, nonprofit_id),
    FOREIGN KEY (created_by, nonprofit_id) REFERENCES staff (id, nonprofit_id),
    FOREIGN KEY (decided_by, nonprofit_id) REFERENCES staff (id, nonprofit_id)
);

CREATE INDEX idx_request_np_created ON assistance_request (nonprofit_id, created_at);

CREATE TABLE payment (
    id                TEXT PRIMARY KEY,
    nonprofit_id      TEXT NOT NULL,
    request_id        TEXT NOT NULL UNIQUE,
    payment_reference TEXT NOT NULL,
    amount_cents      INTEGER NOT NULL CHECK (amount_cents > 0),
    paid_by           TEXT NOT NULL,
    paid_at           TEXT NOT NULL,
    FOREIGN KEY (request_id, nonprofit_id) REFERENCES assistance_request (id, nonprofit_id),
    FOREIGN KEY (paid_by, nonprofit_id) REFERENCES staff (id, nonprofit_id)
);

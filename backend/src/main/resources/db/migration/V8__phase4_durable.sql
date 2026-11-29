-- Phase 5.7 (audit §22 P1 #5): what Phase 4 kept in server memory is stored here, so it survives restarts and runs
-- on several instances. Each row belongs to one person and goes with their account (ON DELETE CASCADE).
-- Rows are changed under a row lock (SELECT … FOR UPDATE) by one instance at a time. "state" holds the rest of each
-- record as JSON; the columns are what queries and the audit need. JSON (not JSONB) keeps the text as written, so a
-- replayed answer is byte-for-byte the same.

-- A comparison: its engine input (lines and every provider's reading), which providers the phone reads, and the
-- provider the person confirmed. Figures are recomputed from it on every read.
CREATE TABLE quotes (
    quote_id           TEXT        PRIMARY KEY,
    user_id            TEXT        NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    created_at         TIMESTAMPTZ NOT NULL,
    expires_at         TIMESTAMPTZ NOT NULL,
    device_deadline    TIMESTAMPTZ NOT NULL,
    confirmed_provider TEXT,
    confirmed_at       TIMESTAMPTZ,
    state              JSON        NOT NULL
);
CREATE INDEX quotes_user_time ON quotes (user_id, created_at DESC);

-- A cart task, bound to the comparison snapshot it was made from (A-07); the snapshot's lines and total are copied
-- into "state" when the task is created and never change. Approval columns record who approved, and when.
CREATE TABLE cart_tasks (
    task_id             TEXT        PRIMARY KEY,
    user_id             TEXT        NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    quote_id            TEXT        NOT NULL REFERENCES quotes(quote_id) ON DELETE CASCADE,
    provider            TEXT        NOT NULL,
    status              TEXT        NOT NULL,
    approved_by_session TEXT,
    approved_at         TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL,
    updated_at          TIMESTAMPTZ NOT NULL,
    state               JSON        NOT NULL
);
CREATE INDEX cart_tasks_user_time ON cart_tasks (user_id, created_at DESC);
CREATE INDEX cart_tasks_quote ON cart_tasks (quote_id);

-- Handoff links (A-08): only a keyed hash of each token is kept. A newer link for a task replaces the older.
CREATE TABLE handoff_grants (
    key_hash     TEXT        PRIMARY KEY,
    user_id      TEXT        NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    task_id      TEXT        NOT NULL,
    provider     TEXT        NOT NULL,
    package_name TEXT,
    issued_at    TIMESTAMPTZ NOT NULL,
    expires_at   TIMESTAMPTZ NOT NULL,
    used_at      TIMESTAMPTZ
);
CREATE INDEX handoff_grants_task ON handoff_grants (task_id);

-- History imports (CR-007): each session's progress, and the orders a person synced.
CREATE TABLE history_imports (
    session_id TEXT        PRIMARY KEY,
    user_id    TEXT        NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    status     TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    state      JSON        NOT NULL
);
CREATE INDEX history_imports_user ON history_imports (user_id);

CREATE TABLE history_orders (
    order_id    TEXT        PRIMARY KEY,
    user_id     TEXT        NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    ref_hash    TEXT        NOT NULL UNIQUE, -- keyed hash of the phone's salted reference; the provider's order ID never arrives
    provider    TEXT        NOT NULL,
    ordered_at  TIMESTAMPTZ NOT NULL,
    uploaded_at TIMESTAMPTZ NOT NULL,
    body        JSON        NOT NULL
);
CREATE INDEX history_orders_user_time ON history_orders (user_id, ordered_at DESC);

-- "Not useful" on a suggestion.
CREATE TABLE recommendation_feedback (
    user_id           TEXT        NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    recommendation_id TEXT        NOT NULL,
    useful            BOOLEAN     NOT NULL,
    at                TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, recommendation_id)
);

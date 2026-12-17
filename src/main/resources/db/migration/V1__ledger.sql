-- All money is bigint minor units (cents). Never floating point.

CREATE TABLE accounts (
    id            uuid PRIMARY KEY,
    name          text        NOT NULL,
    currency      char(3)     NOT NULL CHECK (currency IN ('CAD', 'USD')),
    type          text        NOT NULL CHECK (type IN ('CUSTOMER', 'EXTERNAL')),
    balance_minor bigint      NOT NULL DEFAULT 0,
    held_minor    bigint      NOT NULL DEFAULT 0 CHECK (held_minor >= 0),
    created_at    timestamptz NOT NULL DEFAULT now(),
    -- Last line of defence for invariant 3. EXTERNAL stands for the outside world and may go negative.
    CONSTRAINT available_not_negative CHECK (type = 'EXTERNAL' OR balance_minor - held_minor >= 0)
);

-- At most one EXTERNAL account per currency.
CREATE UNIQUE INDEX one_external_per_currency ON accounts (currency) WHERE type = 'EXTERNAL';

INSERT INTO accounts (id, name, currency, type) VALUES
    ('00000000-0000-0000-0000-000000000001', 'External CAD', 'CAD', 'EXTERNAL'),
    ('00000000-0000-0000-0000-000000000002', 'External USD', 'USD', 'EXTERNAL');

CREATE TABLE holds (
    id              uuid PRIMARY KEY,
    from_account_id uuid        NOT NULL REFERENCES accounts (id),
    to_account_id   uuid        NOT NULL REFERENCES accounts (id),
    amount_minor    bigint      NOT NULL CHECK (amount_minor > 0),
    currency        char(3)     NOT NULL,
    status          text        NOT NULL CHECK (status IN ('ACTIVE', 'CAPTURED', 'RELEASED')),
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX holds_from_account ON holds (from_account_id) WHERE status = 'ACTIVE';

CREATE TABLE transfers (
    id                   uuid PRIMARY KEY,
    kind                 text        NOT NULL CHECK (kind IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'CAPTURE', 'REVERSAL')),
    from_account_id      uuid        NOT NULL REFERENCES accounts (id),
    to_account_id        uuid        NOT NULL REFERENCES accounts (id),
    amount_minor         bigint      NOT NULL CHECK (amount_minor > 0),
    currency             char(3)     NOT NULL,
    -- unique: a transfer can be reversed once, and a hold captured once
    reverses_transfer_id uuid UNIQUE REFERENCES transfers (id),
    hold_id              uuid UNIQUE REFERENCES holds (id),
    created_at           timestamptz NOT NULL DEFAULT now(),
    CHECK (from_account_id <> to_account_id)
);

CREATE TABLE entries (
    id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id         uuid        NOT NULL REFERENCES transfers (id),
    account_id          uuid        NOT NULL REFERENCES accounts (id),
    amount_minor        bigint      NOT NULL CHECK (amount_minor <> 0),
    balance_after_minor bigint      NOT NULL,
    created_at          timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX entries_account_id_id ON entries (account_id, id);
CREATE INDEX entries_transfer ON entries (transfer_id);

-- response_status and response_body stay null until the request finishes; they are written in the same
-- transaction as the money movement, so a committed key always has a response.
CREATE TABLE idempotency_keys (
    key             text PRIMARY KEY,
    request_hash    text        NOT NULL,
    response_status int,
    response_body   jsonb,
    created_at      timestamptz NOT NULL DEFAULT now()
);

-- Invariant 7: entries and transfers are append-only.
CREATE FUNCTION forbid_change() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION '% on % is not allowed: ledger rows are append-only', TG_OP, TG_TABLE_NAME;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER entries_no_change BEFORE UPDATE OR DELETE ON entries
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER entries_no_truncate BEFORE TRUNCATE ON entries
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();
CREATE TRIGGER transfers_no_change BEFORE UPDATE OR DELETE ON transfers
    FOR EACH ROW EXECUTE FUNCTION forbid_change();
CREATE TRIGGER transfers_no_truncate BEFORE TRUNCATE ON transfers
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

-- Invariant 1 per transfer, checked at COMMIT (deferred) so the transfer row and its two entries
-- can be inserted one after the other. Fires from inserts on both tables.
CREATE FUNCTION check_transfer_balanced() RETURNS trigger AS $$
DECLARE
    tid uuid;
    n   int;
    s   bigint;
BEGIN
    IF TG_TABLE_NAME = 'transfers' THEN tid := NEW.id; ELSE tid := NEW.transfer_id; END IF;
    SELECT count(*), COALESCE(sum(amount_minor), 0) INTO n, s FROM entries WHERE transfer_id = tid;
    IF n <> 2 OR s <> 0 THEN
        RAISE EXCEPTION 'transfer % must have exactly two entries summing to zero (has %, sum %)', tid, n, s;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER transfers_balanced AFTER INSERT ON transfers
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_transfer_balanced();
CREATE CONSTRAINT TRIGGER entries_balanced AFTER INSERT ON entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_transfer_balanced();

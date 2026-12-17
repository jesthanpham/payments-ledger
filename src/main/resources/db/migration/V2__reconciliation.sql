-- One row per uploaded bank file that was compared with the ledger. Reconciliation only reports; it never moves money.
CREATE TABLE reconciliation_runs (
    id          uuid PRIMARY KEY,
    run_date    date        NOT NULL,   -- the UTC day that was compared
    created_at  timestamptz NOT NULL,
    ledger_rows int         NOT NULL,   -- DEPOSIT and WITHDRAWAL transfers we made that day
    bank_rows   int         NOT NULL,   -- data lines in the bank file
    matched     int         NOT NULL    -- references present once on each side with no differences
);

-- One row per difference found. ledger_value / bank_value are null where that side has nothing to show.
CREATE TABLE reconciliation_items (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id       uuid NOT NULL REFERENCES reconciliation_runs (id),
    type         text NOT NULL CHECK (type IN ('MISSING_AT_BANK', 'MISSING_IN_LEDGER', 'AMOUNT_MISMATCH',
                                               'CURRENCY_MISMATCH', 'KIND_MISMATCH', 'DUPLICATE_AT_BANK')),
    reference    text NOT NULL,
    ledger_value text,
    bank_value   text,
    likely_cause text NOT NULL
);
CREATE INDEX reconciliation_items_run ON reconciliation_items (run_id, id);

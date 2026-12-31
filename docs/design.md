# Payments ledger: design

## Why
A small bank backend that moves (simulated) money and can prove it never loses or duplicates a cent, even when the
app or the database is killed mid-transfer.

Goals: correct under crashes, retries and concurrency; a repeatable crash test with measured results; small enough
for one person to explain every line.
Non-goals: real money, card networks, login/auth, currency conversion, a UI, horizontal scaling, surviving disk loss.

## Approaches considered
- **Plain SQL through Spring `JdbcClient` (chosen).** Locks and transactions are visible in the code.
- JPA/Hibernate: less SQL, but hides when rows are locked and written, which is the whole point here.
- Event sourcing with Kafka: more moving parts, and one Postgres transaction already gives the guarantee.

## Stack
Java 25, Spring Boot 4.2, PostgreSQL 17, Flyway, Docker Compose, JUnit + Testcontainers, GitHub Actions.
The crash test is a Python 3.9+ standard-library script, because it must live outside the process it kills.

## Invariants
1. All entries sum to zero per currency, and per transfer.
2. An account's `balance_minor` equals the sum of its entries.
3. A customer account's available money (`balance_minor - held_minor`) is never below zero.
4. `held_minor` equals the sum of that account's ACTIVE holds.
5. One idempotency key moves money at most once.
6. Any transfer the API confirmed is still there after a crash.
7. Entries and transfers are never updated or deleted.

## Data model (all money is `bigint` minor units, i.e. cents; never floating point)
- `accounts(id uuid pk, name, currency char(3), type CUSTOMER|EXTERNAL, balance_minor, held_minor, created_at)`.
  CHECK `held_minor >= 0`; CHECK `type = 'EXTERNAL' OR balance_minor - held_minor >= 0`.
  One EXTERNAL account per currency (CAD, USD) is seeded by migration with fixed ids. It stands for the outside world, so
  it goes negative when money is deposited. A partial unique index allows only one per currency.
- `transfers(id uuid pk, kind DEPOSIT|WITHDRAWAL|TRANSFER|CAPTURE|REVERSAL, from_account_id, to_account_id,
  amount_minor > 0, currency, reverses_transfer_id unique null, hold_id unique null, created_at)`. CHECK from <> to.
- `entries(id bigint identity pk, transfer_id, account_id, amount_minor <> 0, balance_after_minor, created_at)`.
  Two per transfer: negative for the sender, positive for the receiver. Index on (account_id, id) and (transfer_id).
- `holds(id uuid pk, from_account_id, to_account_id, amount_minor > 0, currency, status ACTIVE|CAPTURED|RELEASED, created_at, updated_at)`.
- `idempotency_keys(key text pk, request_hash, response_status int, response_body jsonb null until done, created_at)`.
- `reconciliation_runs` and `reconciliation_items` (see Reconciliation).

```mermaid
erDiagram
  accounts {
    uuid id PK
    text name
    char3 currency "CAD or USD"
    text type "CUSTOMER or EXTERNAL"
    bigint balance_minor
    bigint held_minor
    timestamptz created_at
  }
  holds {
    uuid id PK
    uuid from_account_id FK
    uuid to_account_id FK
    bigint amount_minor
    char3 currency
    text status "ACTIVE, CAPTURED or RELEASED"
    timestamptz created_at
    timestamptz updated_at
  }
  transfers {
    uuid id PK
    text kind "DEPOSIT, WITHDRAWAL, TRANSFER, CAPTURE or REVERSAL"
    uuid from_account_id FK
    uuid to_account_id FK
    bigint amount_minor
    char3 currency
    uuid reverses_transfer_id FK "unique, null unless a reversal"
    uuid hold_id FK "unique, null unless a capture"
    timestamptz created_at
  }
  entries {
    bigint id PK
    uuid transfer_id FK
    uuid account_id FK
    bigint amount_minor
    bigint balance_after_minor
    timestamptz created_at
  }
  idempotency_keys {
    text key PK
    text request_hash
    int response_status "null until done"
    jsonb response_body "null until done"
    timestamptz created_at
  }
  reconciliation_runs {
    uuid id PK
    date run_date
    timestamptz created_at
    int ledger_rows
    int bank_rows
    int matched
  }
  reconciliation_items {
    bigint id PK
    uuid run_id FK
    text type
    text reference
    text ledger_value "null if none"
    text bank_value "null if none"
    text likely_cause
  }
  accounts ||--o{ holds : "from_account_id, to_account_id"
  accounts ||--o{ transfers : "from_account_id, to_account_id"
  accounts ||--o{ entries : account_id
  transfers ||--|{ entries : "transfer_id (exactly two)"
  transfers |o--o| transfers : "reverses_transfer_id"
  holds |o--o| transfers : "hold_id (a capture)"
  reconciliation_runs ||--o{ reconciliation_items : run_id
```

`idempotency_keys` has no foreign keys: a key is just text. Its `response_body` is `jsonb`, which does not keep the
original field order or spacing, so a replayed reply is equal in content to the first one, not byte-identical.

Database-level backstops: triggers reject UPDATE/DELETE/TRUNCATE on `entries` and `transfers`; a DEFERRABLE INITIALLY
DEFERRED constraint trigger rejects, at commit, any transfer whose entries are not exactly two summing to zero, or do not match the transfer's accounts and amount
(fire it from inserts on both `transfers` and `entries`).

## How one money request runs (a single READ COMMITTED transaction)
1. `INSERT` the idempotency key `ON CONFLICT DO NOTHING`. A concurrent duplicate blocks here until the first finishes.
2. If nothing was inserted, the key already committed: same request hash returns the stored status and body (equal in content, not byte-identical, because `jsonb` reorders fields) with header
   `Idempotent-Replayed: true`; a different hash returns 422 `IDEMPOTENCY_KEY_REUSED`.
3. Lock the hold or original transfer row if there is one, then lock both account rows `FOR UPDATE` in id order,
   so two opposite transfers cannot deadlock. A wait for one lock ends after 1.5 seconds (`lock_timeout`) with a 503,
   so requests for one stuck account do not hold every pooled connection for long.
4. Check rules (currency, available money, hold state).
5. Insert the transfer and its two entries, update both balances.
6. Store the response on the key row. Commit. Only then answer the client.
Any error rolls everything back, including the key, so failures are not remembered and a retry is judged afresh.
The request hash covers operation, path ids and the parsed fields (not raw JSON, so whitespace does not matter).

## API (JSON; amounts are integer cents)
| Call | Result |
|---|---|
| `POST /accounts {name, currency}` | 201 customer account |
| `GET /accounts/{id}` | balanceMinor, heldMinor, availableMinor |
| `GET /accounts/{id}/entries?limit=50&beforeId=` | newest first, limit 1..200 |
| `POST /deposits {accountId, amountMinor, currency}` | 201 transfer, from EXTERNAL |
| `POST /withdrawals {accountId, amountMinor, currency}` | 201 transfer, to EXTERNAL |
| `POST /transfers {fromAccountId, toAccountId, amountMinor, currency}` | 201 transfer, customer to customer only |
| `GET /transfers/{id}` | transfer |
| `POST /transfers/{id}/reversal` | 201 new REVERSAL transfer; once only; a REVERSAL cannot be reversed |
| `POST /holds {fromAccountId, toAccountId, amountMinor, currency}` | 201 reserves money |
| `POST /holds/{id}/capture` | 201 CAPTURE transfer for the full amount |
| `POST /holds/{id}/release` | 200 hold, money available again |
| `GET /integrity` | checks invariants 1-4 with SQL, and that entries match their transfer and `balance_after_minor` the running sum; `{ok, checks:[{name, violations}]}`; 200 either way |
Every POST except `/accounts` and `/reconciliations` requires an `Idempotency-Key` header (1..128 chars), else 400
`IDEMPOTENCY_KEY_REQUIRED`. Errors are RFC 9457 problem details with a `code` property: `VALIDATION_FAILED` 400,
`ACCOUNT_NOT_FOUND`/`TRANSFER_NOT_FOUND`/`HOLD_NOT_FOUND`/`RECONCILIATION_NOT_FOUND` 404, `INSUFFICIENT_FUNDS`,
`CURRENCY_MISMATCH`, `SAME_ACCOUNT`, `NOT_REVERSIBLE` 422, `ALREADY_REVERSED`, `HOLD_NOT_ACTIVE` 409,
`FILE_TOO_LARGE` 413 (a bank file over 5 MiB). A database outage returns 503
`TEMPORARILY_UNAVAILABLE`, meaning "outcome unknown, retry with the same key". Any other unexpected failure returns 500
`INTERNAL_ERROR` with a fixed message; the details go to the log only. Errors raised by Spring itself (unknown path,
wrong method or media type) use the codes `NOT_FOUND`, `METHOD_NOT_ALLOWED` and `UNSUPPORTED_MEDIA_TYPE`, and any
other status gets `ERROR`. Amount cap: 1..1_000_000_000_00.

## Reconciliation
The bank's daily file is CSV: `reference,kind,amount_minor,currency`, where reference is our transfer id.
It covers DEPOSIT and WITHDRAWAL transfers, the only ones that touch the outside world, for one UTC day.
`POST /reconciliations?date=YYYY-MM-DD` (body `text/csv`) compares and stores a run. `GET /reconciliations/{id}` reads it.
Mismatch types, each with a plain-English likely cause: `MISSING_AT_BANK` (if within 15 minutes of day end, the cause says
it probably lands in tomorrow's file), `MISSING_IN_LEDGER`, `AMOUNT_MISMATCH`, `CURRENCY_MISMATCH`, `KIND_MISMATCH`,
`DUPLICATE_AT_BANK`. A malformed file is rejected whole with its line number (400 `BAD_BANK_FILE`).
A reversed deposit is an internal correction and is not expected in the bank file. Reconciliation only reports; it never moves money.
A daily scheduled job (off unless `ledger.reconciliation.directory` is set) reads `<directory>/<yesterday>.csv`.

## Crash test (`crashtest/crashtest.py`)
Runs against its own Compose project so it never touches other data. It makes accounts, deposits money, then many worker
threads send random transfers, reversals, holds, captures and deliberate duplicate requests, while a killer thread
`SIGKILL`s the app or Postgres container at random moments and starts it again. A client that gets no answer, or a 503,
retries with the same key until it gets a definite one. At the end it checks from outside, with SQL through `psql`:
invariants 1-4; every confirmed transfer exists exactly once with the right amount; every key moved money at most once;
no unexplained transfer exists; total customer money equals deposits minus withdrawals.
It also records how many requests were in flight at each kill, so "killed mid-transfer" is measured, not assumed.
It prints a summary, writes `out/crashtest-<seed>.json`, and exits non-zero on any violation.
Limit: SIGKILL tests process crashes, not power cuts or failed disks.
The test must be shown able to fail: `--sabotage` makes the script's clients retry with a *new* key each time, as a client
without idempotency would. That double-pays, and the checks must catch it. The app itself has no broken mode.

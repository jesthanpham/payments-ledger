# Crash-Safe Payments Ledger

A small bank backend that moves simulated money, and a test that keeps killing it to prove no cent is lost or
paid twice.

> **Crash test result:** 200 forced crashes during live traffic, 256,959 transfers, **0 lost and 0 duplicated**.

![Demo: the database is killed halfway through a $5 payment. After a restart no money is missing, and retrying pays Mia exactly once.](docs/img/demo.gif)

*Output from a real run, with the waiting cut. The payment is frozen on purpose so the crash lands at the worst moment.
Run it yourself with `./demo/demo.sh` (needs Docker and Python 3).*

It is a simulation: no real money, cards or bank connections.

## The problem

Sam sends Mia $5. That is two writes: take $5 from Sam, add $5 to Mia. Two things can go wrong:

- **The server dies between the writes.** Sam's $5 is gone and Mia never gets it.
- **The payment works, but the reply is lost.** Sam's app can't tell, so it tries again, and Mia is paid twice.

The fix for both is to save everything in **one database transaction**: the money, the history and a unique ID for the
request. After a crash, either all of it is there or none of it is, so trying again with the same ID is always safe.

## The techniques

| Technique | What it stops |
|---|---|
| **Atomic transaction** | A crash leaving a payment half done |
| **Idempotency key** (the unique ID), saved in the same transaction as the money | A retry paying twice |
| **Row locks**, taken before the balance is checked | Two requests spending the same $5 |
| **Lock ordering**, always by account ID | A→B and B→A waiting for each other forever (deadlock) |
| **Double-entry bookkeeping**, checked by Postgres at commit | A bug writing half a transfer: every minus needs a matching plus |
| **Append-only history**, enforced by triggers | Anyone editing the past: mistakes are undone with a new, opposite transfer |
| **Fault injection** | Taking all of the above on trust: a script kills the system and checks every cent |

The lock and the key do different jobs. The lock makes requests *wait their turn*. The key *remembers* that a request
was already done.

## How one transfer works

```mermaid
sequenceDiagram
  participant C as Client
  participant A as App
  participant P as Postgres
  C->>A: POST /transfers (Idempotency-Key: abc)
  A->>P: BEGIN, then claim key abc
  Note over P: A second request with abc waits here
  A->>P: Lock both accounts, in a fixed order
  A->>A: Check currency and available money
  A->>P: Write transfer, -$5 entry, +$5 entry, new balances
  A->>P: Save the reply on key abc, then COMMIT
  A->>C: 201 Created
  Note over C,A: Reply lost? Retry with abc and get the saved reply
```

## Questions people ask

**Doesn't TCP already make sure the message arrives?**
The app already runs on TCP. TCP resends lost packets, but it can't say whether the payment *happened*. If the server saves
the payment and dies before replying, a retry is a brand new request to TCP. Only the idempotency key shows it's a repeat.

**Why not just use a mutex in the code?**
An ordinary mutex lives in one program's memory. It disappears in a crash, can't undo half a payment, and a second copy of
the app wouldn't see it. These locks are on rows in Postgres, so every copy of the app waits for them, and a crash undoes
the unfinished work.

**Why save the key in the same transaction as the money?**
Saved before, a crash could mark a payment done that never happened. Saved after, a crash could let a retry pay
again. Saved together, there is no gap.

**Would it be faster in C?**
For deposits, the limit is a lock, not the language. In the [load test](#load-test), deposits ran about six times slower than
transfers because they all wait for the same database row. The fix for that is splitting the row, not changing language.

## Try it

Needs Docker.

```bash
docker compose up --build -d
```

Then create two accounts and move some money:

```bash
new_account() { curl -s localhost:8080/accounts -H 'Content-Type: application/json' -d "{\"name\":\"$1\",\"currency\":\"CAD\"}" | sed 's/.*"id":"\([^"]*\)".*/\1/'; }
SAM=$(new_account Sam); MIA=$(new_account Mia)
curl -s localhost:8080/deposits  -H 'Content-Type: application/json' -H 'Idempotency-Key: pay-1' -d "{\"accountId\":\"$SAM\",\"amountMinor\":1000,\"currency\":\"CAD\"}"; echo
# Send the same transfer twice: the money moves once
for i in 1 2; do curl -s localhost:8080/transfers -H 'Content-Type: application/json' -H 'Idempotency-Key: pay-2' -d "{\"fromAccountId\":\"$SAM\",\"toAccountId\":\"$MIA\",\"amountMinor\":500,\"currency\":\"CAD\"}"; echo; done
curl -s localhost:8080/accounts/$MIA; echo
curl -s localhost:8080/integrity; echo
```

Amounts are whole cents (`500` is $5.00), never decimals.

### API at a glance

| Endpoint | What it does |
|---|---|
| `POST /accounts`, `GET /accounts/{id}` | Open an account (CAD or USD), read its balance, held and available money |
| `GET /accounts/{id}/entries` | The account's ledger lines, newest first |
| `POST /deposits`, `POST /withdrawals` | Money in from, or out to, the outside world |
| `POST /transfers`, `GET /transfers/{id}` | Move money between two customers |
| `POST /transfers/{id}/reversal` | Send a transfer's money back, once, as a new transfer |
| `POST /holds`, `.../{id}/capture`, `.../{id}/release` | Reserve money, then pay it or free it |
| `GET /integrity` | Re-check the ledger's rules straight from the tables |

Every call that moves money needs an `Idempotency-Key` header. A repeat with the same key gets the saved reply and an
`Idempotent-Replayed: true` header; the same key with a different request is refused. The replay has the same content
as the first reply but is not byte for byte identical, because Postgres `jsonb` may reorder the fields. Errors are
[RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem documents with a `code` such as `INSUFFICIENT_FUNDS`. The
full list is in [docs/design.md](docs/design.md#api-json-amounts-are-integer-cents), and every endpoint is described in
[docs/openapi.yaml](docs/openapi.yaml), which a test keeps in step with the code.

## Try to break it

Needs Docker and Python 3.9+. It uses its own containers and removes them afterwards.

```bash
python3 crashtest/crashtest.py --kills 10
```

Many clients send transfers, holds, reversals and duplicates while the script kills the app, the database or both
with `SIGKILL`. It then asks Postgres directly what happened and compares that with what each client was told.

A test that can't fail proves nothing, so `--sabotage` makes clients retry with a *new* key. That causes real double
payments, and the run must fail:

```bash
python3 crashtest/crashtest.py --kills 20 --sabotage
```

### Latest recorded run

200 crashes in 14 minutes, with 8 client threads ([full report](docs/results/crashtest-20261216.json)):

| | |
|---|---|
| Crashes | 69 app, 86 database, 45 both |
| Requests in progress at each crash | 3 to 10, average 4.2 |
| Operations attempted | 320,562 |
| Transfers stored | 256,959, exactly the ones clients were told about |
| Lost / duplicated transfers | 0 / 0 |
| Account balances matching the clients' own records | 22 of 22, to the cent |
| Payments that went through but whose confirmation never arrived | 131, all resolved by retrying with the same key |

In CI, a shorter run (5 kills) must pass on every pull request and push to main, and a 5-kill `--sabotage` run must
fail with "sabotage caught" ([workflow](.github/workflows/crash-smoke.yml)).

A separate 20-crash `--sabotage` run (16 client threads, commit `ded5e3c`, [full report](docs/results/crashtest-20261218.json))
failed as it should: it found 48 transfers no client knew about.

## Load test

32 clients, 30 seconds per workload, with the clients, app and Postgres all on one Apple M4 laptop
([full report](docs/results/loadtest-20261219.json)):

| Workload | Requests/s | New writes/s | p50 | p95 | p99 | Errors |
|---|---|---|---|---|---|---|
| `transfers` | 6,446 | 6,446 | 4.5 ms | 7.6 ms | 12.3 ms | 0 |
| `deposits` | 1,080 | 1,080 | 22.6 ms | 69.7 ms | 114.6 ms | 0 |
| `mix` | 7,056 | 4,942 | 4.2 ms | 8.4 ms | 13.5 ms | 0 |

`deposits` is slow because every deposit updates the same "outside world" account row. `mix` is transfers where 30% of
requests repeat an earlier key. Two longer runs the same night were slower, at 4,586 and 4,967 transfers per second, so read these as
results from one laptop, not a capacity figure.

After two longer runs, the first `GET /integrity` got no answer. The likely cause is a 10 second database limit, but that was not
confirmed. In the run that was looked at more closely, it answered minutes later with no violations.

```bash
python3 loadtest/loadtest.py --concurrency 32 --duration 60 --warmup 15
```

How it measures, and what the numbers leave out: [docs/load-test.md](docs/load-test.md).

## Reconciliation

Banks compare their own records with a partner's every day. Upload a bank file for a past day, and the app reports
what is missing, duplicated or different, with a likely cause for each. It only reports and never moves money.

```bash
curl -s "localhost:8080/reconciliations?date=2026-01-31" -H 'Content-Type: text/csv' --data-binary @bank-file.csv
```

The file has four columns: `reference,kind,amount_minor,currency`. Set `ledger.reconciliation.directory` to have
yesterday's file checked daily at 06:00 UTC.

## Tests

```bash
./mvnw verify
python3 -m unittest discover -s crashtest
python3 -m unittest discover -s loadtest
```

Line coverage is 99.0% and branch coverage 94.9% (JaCoCo, measured at commit `00d7b53`). CI
fails the build if line coverage drops below 97% or branch coverage below 92%, and keeps the report as a download.

118 Java tests run against a real Postgres (through Testcontainers, so Docker must be running), including 30
threads sending the same payment at once. Another 26 tests cover the crash test's own checks and 35 the load test's arithmetic.

## Limits

- `SIGKILL` simulates a crashed process, not a power cut or a failed disk.
- One Postgres is the single source of truth. There is no replica or failover: while it is down, the API answers 503.
- All deposits in one currency lock the same "outside world" account, so they run one at a time.
- There is no login, so it must not be exposed to the internet.
- No currency conversion, fees or partial captures.
- A deposit or withdrawal gets its `created_at` when its transaction starts, not when it commits. One that starts before midnight UTC and commits after a reconciliation of that day has run is reported as missing from that run, and matches when the day is reconciled again.

The full design and the alternatives considered are in [docs/design.md](docs/design.md).

**Built with:** Java 25, Spring Boot, PostgreSQL, Flyway, Docker, JUnit, Testcontainers, GitHub Actions, Python

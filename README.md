# Crash-Safe Payments Ledger

A small bank backend that moves simulated money, plus a test that keeps killing it to check that no cent is lost or
paid twice.

Crash test result: 200 forced crashes during live traffic, 256,959 transfers, 0 lost and 0 duplicated.

![Demo: the database is killed halfway through a $5 payment. After a restart no money is missing, and retrying pays Mia exactly once.](docs/img/demo.gif)

Output from a real run, with the waiting cut. The payment is frozen on purpose so the crash lands at the worst moment.
Run it yourself with `./demo/demo.sh` (needs Docker and Python 3).

It is a simulation: no real money, cards or bank connections.

## The problem

Sam sends Mia $5. That is two writes: take $5 from Sam, add $5 to Mia. Two things can go wrong. The server can die
between the writes, so Sam's $5 is gone and Mia never gets it. Or the payment works but the reply is lost, Sam's app
can't tell, and it tries again, so Mia is paid twice.

The fix for both is to save the money, the history and a unique ID for the request in one database transaction. After a
crash either all of it is there or none of it is, so retrying with the same ID is safe.

Other pieces the ledger relies on:

- Row locks, taken before the balance is checked, so two requests can't spend the same $5. The lock makes requests wait
  their turn; the idempotency key remembers that a request was already done.
- Locks are always taken in account ID order, so A to B and B to A can't wait on each other forever.
- Double-entry bookkeeping: every minus needs a matching plus, and Postgres checks this at commit.
- Append-only history, enforced by triggers. Mistakes are undone with a new, opposite transfer.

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

## Why not just TCP or a mutex

TCP resends lost packets, but it can't say whether the payment
happened. If the server saves the payment and dies before replying, a retry is a brand new request to TCP. Only the
idempotency key shows it's a repeat.

A mutex in the code would not do it either. A mutex lives in one program's memory. It disappears in a crash, can't undo half a payment,
and a second copy of the app wouldn't see it. These locks are on Postgres rows, so every copy of the app waits for them,
and a crash undoes the unfinished work.

The key is saved in the same transaction as the money. Saved before, a crash could mark a payment done that never
happened. Saved after, a crash could let a retry pay again. Saved together, there is no gap.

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

### API

Accounts (CAD or USD), deposits, withdrawals, transfers, reversals (once, as a new transfer), holds with capture or
release, and `GET /integrity`, which re-checks the ledger's rules straight from the tables. Every endpoint is in
[docs/openapi.yaml](docs/openapi.yaml), which a test keeps in step with the code.

Every call that moves money needs an `Idempotency-Key` header. A repeat with the same key gets the saved reply and an
`Idempotent-Replayed: true` header; the same key with a different request is refused. Errors are
[RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem documents with a `code` such as `INSUFFICIENT_FUNDS`; the
full list is in [docs/design.md](docs/design.md#api-json-amounts-are-integer-cents).

## Try to break it

Needs Docker and Python 3.9+. It uses its own containers and removes them afterwards.

```bash
python3 crashtest/crashtest.py --kills 10
```

Many clients send transfers, holds, reversals and duplicates while the script kills the app, the database or both
with `SIGKILL`. It then asks Postgres what happened and compares that with what each client was told.

A test that can't fail proves nothing, so `--sabotage` makes clients retry with a new key. That causes real double
payments, and the run must fail:

```bash
python3 crashtest/crashtest.py --kills 20 --sabotage
```

### Latest recorded run

200 crashes in 14 minutes, 8 client threads ([full report](docs/results/crashtest-20261216.json)). 69 crashes hit the
app, 86 the database and 45 both, with 3 to 10 requests in progress at each (average 4.2). Of 320,562 operations
attempted, 256,959 transfers were stored, exactly the ones clients were told about: 0 lost, 0 duplicated. All 22
account balances matched the clients' own records to the cent. 131 payments went through but their confirmation never
arrived, and retrying with the same key resolved all of them.

In CI, a 5-kill run must pass on every pull request and push to main, and a 5-kill `--sabotage` run must fail with
"sabotage caught" ([workflow](.github/workflows/crash-smoke.yml)). A separate 20-crash `--sabotage` run (16 client
threads, commit `ded5e3c`, [full report](docs/results/crashtest-20261218.json)) failed as it should: it found 48
transfers no client knew about.

## Load test

32 clients, 30 seconds per workload, with the clients, app and Postgres all on one Apple M4 laptop. The lowest and highest
of three runs on 31 December 2026, with nothing else heavy running ([reports](docs/results/loadtest-20261231-quiet)):

| Workload | Do clients compete for the same rows? | Requests/s | p50 | p99 | Errors |
|---|---|---|---|---|---|
| `transfers` | No: every client has its own accounts | 7,161 to 8,101 | 3.7 to 4.1 ms | 8.3 to 12.2 ms | 0 |
| `shared` | Yes: all clients use the same 10 accounts | 2,661 to 2,983 | 6.5 to 7.2 ms | 70 to 80 ms | 0 |
| `deposits` | Yes: every deposit updates the one "outside world" row | 1,303 to 1,540 | 15.6 to 16.2 ms | 79 to 154 ms | 0 |
| `mix` | No: `transfers`, but 30% of requests repeat an earlier key | 8,413 to 9,871 (5,885 to 6,919 new) | 3.2 to 3.3 ms | 7.2 to 17.7 ms | 0 |

When clients share accounts, throughput drops to a bit over a third, because they wait for each other's row locks.

Read these as results from one laptop, not a capacity figure. Earlier the same day, with the laptop busy with other work, the
same code managed only 2,491 to 3,744 `transfers` per second ([reports](docs/results/loadtest-20261231)). The lock timeout
and stricter checks added that day cost about 8% of `transfers` throughput
([comparison](docs/load-test.md#what-the-lock-timeout-and-stricter-checks-cost)).

After two longer runs on 19 December the first `GET /integrity` got no answer. The likely cause is a 10 second database
limit, but that isn't confirmed. On 31 December, with more checks and over 550,000 transfers stored, it answered in 7 seconds
([report](docs/results/loadtest-20261231/long.json)).

```bash
python3 loadtest/loadtest.py --concurrency 32 --duration 60 --warmup 15
```

How it measures, and what the numbers leave out: [docs/load-test.md](docs/load-test.md).

## Reconciliation

Upload a bank file for a past day and the app reports what is missing, duplicated or different, with a likely cause
for each. It only reports and never moves money.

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

Line coverage is 99.0% and branch coverage 95.0% (JaCoCo, at commit `baf7e1f`); CI fails below 97% and 92%. There are
125 Java tests. 93 of them run against a real Postgres (Testcontainers, so Docker must be running), including 30 threads
sending the same payment at once. There are also 26 tests for the crash test's own checks and 38 for the load test's arithmetic.

## Limits

- `SIGKILL` simulates a crashed process, not a power cut or a failed disk.
- One Postgres is the single source of truth. There is no replica or failover: while it is down, the API answers 503.
- All deposits in one currency lock the same "outside world" account, so they run one at a time.
- If one account's row gets stuck, requests for it give up after 1.5 seconds with a 503. That limits the damage to other
  accounts but doesn't rule it out: about 40 requests at once for the stuck account still use up all 20 database
  connections. A full fix would cap how many requests can wait for one account.
- The app connects to Postgres as the owner of the tables, so the append-only triggers stop bugs, not an attacker with
  the app's password. In production the app would get its own login with fewer rights.
- A failed request is not remembered. The same key can be used again, even with a different amount.
- Idempotency keys are shared by all callers and never expire.
- There is no login, so it must not be exposed to the internet.
- No currency conversion, fees or partial captures.
- A deposit or withdrawal gets its `created_at` when its transaction starts, not when it commits. One that starts before midnight UTC and commits after a reconciliation of that day has run is reported as missing from that run, and matches when the day is reconciled again.

The full design and the alternatives considered are in [docs/design.md](docs/design.md).

Built with Java 25, Spring Boot, PostgreSQL, Flyway, Docker, JUnit, Testcontainers, GitHub Actions, Python

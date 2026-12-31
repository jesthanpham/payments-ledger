# Load test

Needs Docker and Python 3.9+. It builds the app, starts it with Postgres in its own Compose project
(`ledger-loadtest`) on free ports, and removes the containers, volume and image afterwards.

```bash
python3 loadtest/loadtest.py --concurrency 32 --duration 60 --warmup 15
```

## How it works

Each workload runs for a fixed time after a warm-up that is thrown away, with keep-alive connections:

- `transfers`: transfers between many different account pairs. Each client owns its own accounts, so no two clients
  touch the same rows.
- `shared`: the same transfers, but all clients use the same 10 accounts (`--shared-accounts`), so they wait for each
  other's row locks.
- `deposits`: every deposit updates the one "outside world" account row, so they queue on it (see [Limits](../README.md#limits)).
- `mix`: transfers, where 30% of the requests (`--repeat-share`) repeat an earlier `Idempotency-Key`. A repeat must
  come back with the stored reply and `Idempotent-Replayed: true`.

For each workload it reports requests per second, new writes per second, p50, p95 and p99 latency (from sending a
request to reading the whole reply) and error counts. Requests per second counts every answered request, so in `mix`
it includes the replays; new writes per second counts only the first time a key is accepted. The percentiles pool all
requests, replays included.

This is a closed-loop test: a fixed number of clients, each sending its next request when the previous reply arrives.
It measures latency at that concurrency. It does not correct for coordinated omission, so a stall delays the requests
behind it instead of being counted against them, and the tail is understated compared with a fixed arrival rate.
The result is "throughput and latency at N concurrent clients on this machine", not a capacity figure.

## Result, 31 December 2026

Three runs of commit `baf7e1f` (Apple M4 laptop, 16 GB, clients, app and Postgres on the same machine, 32 clients, 30 s per
workload), alternated with three runs of the code before the lock timeout and the stricter checks (commit `3199ecd`).
All reports are in [results/loadtest-20261231](results/loadtest-20261231).

| Workload | Run 1 | Run 2 | Run 3 | Earlier code, runs 1 to 3 |
|---|---|---|---|---|
| `transfers` | 3,744/s, p99 55 ms | 2,491/s, p99 42 ms | 3,220/s, p99 56 ms | 4,104, 3,957 and 3,066/s |
| `shared` | 881/s, p99 312 ms | 562/s, p99 366 ms | 991/s, p99 304 ms | not measured |
| `deposits` | 272/s, p99 701 ms | 276/s, p99 509 ms | 715/s, p99 235 ms | 599, 734 and 750/s |
| `mix` (new writes) | 2,459/s, p99 43 ms | 3,231/s, p99 32 ms | 992/s, p99 95 ms | not measured |

The laptop was busy with other work throughout (load average 8 to 16), so the spread between runs is large and small
differences mean nothing. The newer code was slower in most rounds. The stricter trigger does not explain that: timed on its own,
with one client writing deposits straight to Postgres, a deposit took 0.172 ms before and 0.174 ms after (medians of five
alternating runs). A run on a quiet machine is still needed to say whether anything else got slower.

The comparison to read is `transfers` against `shared` within one run: three to four times slower when clients share accounts.

## Result, 19 December 2026

Run on an earlier version of the code (Apple M4 laptop, 16 GB, clients, app and Postgres on the same machine, 32 clients, 30 s per
workload, commit `1a8f0ee`, [full report](results/loadtest-20261219.json)):

| Workload | Requests/s | New writes/s | p50 | p95 | p99 | Errors |
|---|---|---|---|---|---|---|
| `transfers` | 6,446 | 6,446 | 4.5 ms | 7.6 ms | 12.3 ms | 0 |
| `deposits` | 1,080 | 1,080 | 22.6 ms | 69.7 ms | 114.6 ms | 0 |
| `mix` | 7,056 | 4,942 | 4.2 ms | 8.4 ms | 13.5 ms | 0 |

Deposits are about six times slower than transfers because they all wait for the same row. Figures move with whatever else the
laptop is doing: two longer runs the same night gave 4,586 and 4,967 transfers per second, and one of them 742 deposits.

In both of those runs, which stored roughly 0.7 and 1 million transfers, the first `GET /integrity` straight after the load got no
answer. In the one that was kept for a closer look, it answered minutes later in 3 to 6 seconds with no violations, and the same
checks run directly in SQL found none either. The likely cause is the app's 10 second limit on a database call, but that was
not confirmed. The script now asks again when it gets no answer, and records every attempt.

After each run it checks that the number of transfers in the ledger equals the number
of distinct requests answered with success (a run in which nothing succeeded fails), and at the end that `GET /integrity` is ok. The run exits with 1 if any
check fails. It writes a JSON report (settings, machine, versions, git commit, results) to `docs/results/` and prints a
markdown table. Use `--out` to write the report elsewhere.

The clients run in several processes (`--processes`), because one Python process cannot drive a fast server. The
report shows how much of one core each client process used while a run was timed. If one used 80% or more, the report
says the client may be the limit and the figures understate the server. The clients and the server share the machine,
so run it with nothing else heavy going on. `--workloads transfers,mix` runs a subset.

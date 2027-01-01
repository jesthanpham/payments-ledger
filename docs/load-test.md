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

Three runs of commit `baf7e1f` with nothing else heavy running (Apple M4 laptop, 16 GB, on battery, clients, app and Postgres on
the same machine, 32 clients, 30 s per workload). All reports are in
[results/loadtest-20261231-quiet](results/loadtest-20261231-quiet).

| Workload | Run 1 | Run 2 | Run 3 |
|---|---|---|---|
| `transfers` | 7,161/s, p99 12.2 ms | 8,101/s, p99 8.3 ms | 8,071/s, p99 8.6 ms |
| `shared` | 2,661/s, p99 80 ms | 2,943/s, p99 72 ms | 2,983/s, p99 70 ms |
| `deposits` | 1,303/s, p99 154 ms | 1,540/s, p99 79 ms | 1,532/s, p99 81 ms |
| `mix` (new writes) | 5,885/s, p99 17.7 ms | 6,919/s, p99 7.2 ms | 6,635/s, p99 8.4 ms |

`transfers` against `shared` within one run shows what waiting for row locks costs: about 2.7 times slower when clients share
10 accounts.

### What the lock timeout and stricter checks cost

Straight after, three runs of the code before the lock timeout and the stricter checks (commit `3199ecd`) against three of
`baf7e1f`, in the order before, after, after, before, before, after:

| Workload | Before | After | Difference between the means |
|---|---|---|---|
| `transfers` | 8,776, 8,877 and 8,732/s | 8,113, 8,138 and 8,015/s | 8% slower |
| `deposits` | 1,662, 1,586 and 1,691/s | 1,538, 1,550 and 1,566/s | 6% slower |

Every "after" run was slower than every "before" run, so the cost looks real, if small. Which of the changes causes it was not
measured under load. With a single client writing deposits straight to Postgres, the stricter trigger made almost no difference
(0.172 ms before, 0.174 ms after, medians of five alternating runs).

### The same day on a busy laptop

An earlier set of runs, with other work going on throughout (load average 8 to 16), gave 2,491 to 3,744 `transfers` and
562 to 991 `shared` per second, and varied too much to compare versions ([reports](results/loadtest-20261231)).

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

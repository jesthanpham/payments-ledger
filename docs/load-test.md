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

## Result

Result on 19 December 2026 (Apple M4 laptop, 16 GB, clients, app and Postgres on the same machine, 32 clients, 30 s per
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

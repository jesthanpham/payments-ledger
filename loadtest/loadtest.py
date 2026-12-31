#!/usr/bin/env python3
"""Load test for the payments ledger (Python 3.9, standard library only).

What it does, in plain words:
  1. Starts the ledger (app + Postgres) in its own Docker Compose project on free ports.
  2. Creates accounts and funds them.
  3. For each workload, runs a warm-up (thrown away) and then a timed run with a fixed number of
     concurrent clients over keep-alive connections, and records throughput and latency percentiles:
       transfers  between many distinct account pairs, so no two clients touch the same rows
       shared     transfers in which all clients use the same few accounts, so they queue for them
       deposits   every deposit updates the one EXTERNAL account row, so they queue on it
       mix        transfers where a share of the requests repeat an earlier Idempotency-Key
  4. After each run it checks that the number of transfers stored equals the number of distinct
     requests that were answered with success, and at the end that GET /integrity is ok.
  5. Writes a JSON report (configuration, machine, versions, git commit, results) and prints a
     markdown table.

This is a closed-loop test: a fixed number of clients, each sending its next request when the previous reply
arrives. It measures latency at that concurrency; it does not correct for coordinated omission (a slow reply delays
the requests that would have followed it, so the tail is understated compared with a fixed arrival rate).

The clients run in several processes, because one Python process cannot drive a fast server. Each
process reports how much of one core it used while the run was timed. If one is close to a full core
the report says the client may be the limit, and the numbers are then a floor for the server, not a
measure of it.

Exit codes: 0 all checks passed, 1 a check failed, 2 the test itself could not run.
The arithmetic is in plain functions (percentile, summarize, merge_results, check_transfer_count...)
so test_loadtest.py can test it without Docker.
"""
import argparse
import datetime
import http.client
import json
import math
import multiprocessing
import os
import platform
import random
import signal
import socket
import subprocess
import sys
import threading
import time
from collections import Counter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "crashtest"))
import crashtest  # noqa: E402  reused: the docker compose handling, InfraError and ports_free

InfraError = crashtest.InfraError
DEFAULT_PROJECT = "ledger-loadtest"
EXTERNAL_CAD = crashtest.EXTERNAL["CAD"]
FUND_AMOUNT = 1_000_000_000      # cents given to every account, far more than a run can move
CLIENT_BOUND_THRESHOLD = 0.8     # a client process busy for this share of one core is probably the limit
REQUEST_TIMEOUT = 30
WORKLOADS = ("transfers", "shared", "deposits", "mix")
DESCRIPTIONS = {
    "transfers": "transfers between distinct account pairs, one pool of accounts per client",
    "shared": "transfers between the same few accounts for every client, so they wait for each other's row locks",
    "deposits": "deposits, all updating the single EXTERNAL account row",
    "mix": "transfers, where a share of the requests repeat an earlier Idempotency-Key",
}


# ----------------------------------------------------------------------------------------------
# Pure functions: numbers in, numbers out. Tested in test_loadtest.py.
# ----------------------------------------------------------------------------------------------

def percentile(sorted_values, p):
    """Nearest-rank percentile (the smallest value with at least p percent of the values at or below it).
    The input must be sorted. An empty list gives None."""
    if not sorted_values:
        return None
    if not 0 < p <= 100:
        raise ValueError("p must be in (0, 100]")
    rank = math.ceil(p / 100.0 * len(sorted_values))
    return sorted_values[rank - 1]


def summarize_latencies(seconds):
    """Latencies in seconds -> a dict in milliseconds. An empty list gives all None."""
    if not seconds:
        return {"count": 0, "mean": None, "p50": None, "p95": None, "p99": None, "max": None}
    s = sorted(seconds)
    ms = lambda x: round(x * 1000.0, 3)  # noqa: E731
    return {"count": len(s), "mean": ms(sum(s) / len(s)), "p50": ms(percentile(s, 50)),
            "p95": ms(percentile(s, 95)), "p99": ms(percentile(s, 99)), "max": ms(s[-1])}


def empty_result():
    return {"latencies": {"fresh": [], "repeat": []}, "statuses": Counter(), "no_answer": Counter(),
            "distinct_success_keys": 0, "unknown_keys": 0, "repeats_sent": 0, "replay_mismatches": 0,
            "first_start": None, "last_end": None, "cpu_seconds": 0.0, "wall_seconds": 0.0}


def merge_results(parts):
    """Combine the results of several worker threads or processes into one."""
    out = empty_result()
    for r in parts:
        for kind in ("fresh", "repeat"):
            out["latencies"][kind].extend(r["latencies"][kind])
        out["statuses"].update(r["statuses"])
        out["no_answer"].update(r["no_answer"])
        for k in ("distinct_success_keys", "unknown_keys", "repeats_sent", "replay_mismatches"):
            out[k] += r[k]
        if r["first_start"] is not None:
            out["first_start"] = r["first_start"] if out["first_start"] is None else min(out["first_start"], r["first_start"])
        if r["last_end"] is not None:
            out["last_end"] = r["last_end"] if out["last_end"] is None else max(out["last_end"], r["last_end"])
    return out


def window_seconds(merged):
    """Time from the first request sent to the last answer received."""
    if merged["first_start"] is None or merged["last_end"] is None:
        return 0.0
    return max(merged["last_end"] - merged["first_start"], 0.0)


def count_status(statuses, lo, hi):
    return sum(n for s, n in statuses.items() if lo <= s <= hi)


def throughput(requests, seconds):
    return round(requests / seconds, 1) if seconds > 0 else 0.0


def cpu_busy(cpu_seconds, wall_seconds):
    """Share of one core a process used. Close to 1.0 means the process itself was the limit."""
    return round(cpu_seconds / wall_seconds, 3) if wall_seconds > 0 else 0.0


def client_bound(busy_fractions, threshold=CLIENT_BOUND_THRESHOLD):
    return bool(busy_fractions) and max(busy_fractions) >= threshold


def check_transfer_count(before, after, distinct_success, unknown):
    """Transfers stored during a run must equal the distinct requests answered with success. A request
    with no answer (or a 5xx) may or may not have been stored, so it widens the upper bound only."""
    delta = after - before
    if distinct_success == 0:
        # 0 stored and 0 successful is "equal" but proves nothing (every request may have been rejected)
        return False, "no request succeeded (%d transfers stored), so the count check proves nothing" % delta
    ok = distinct_success <= delta <= distinct_success + unknown
    detail = "%d transfers stored, %d distinct successful requests" % (delta, distinct_success)
    if unknown:
        detail += ", %d requests of unknown outcome" % unknown
    return ok, detail


def phase_result(name, merged, cpu_busy_fractions, config, db_delta, count_ok, count_detail):
    """The report entry for one timed run."""
    window = window_seconds(merged)
    all_lat = merged["latencies"]["fresh"] + merged["latencies"]["repeat"]
    requests = len(all_lat) + sum(merged["no_answer"].values())
    ok = count_status(merged["statuses"], 200, 299)
    result = {
        "workload": name,
        "description": DESCRIPTIONS[name],
        "window_seconds": round(window, 2),
        "requests": requests,
        "succeeded": ok,
        "rejected_4xx": count_status(merged["statuses"], 400, 499),
        "server_errors_5xx": count_status(merged["statuses"], 500, 599),
        "no_answer": dict(merged["no_answer"]),
        "errors": requests - ok,
        "throughput_rps": throughput(requests, window),
        "success_rps": throughput(ok, window),
        "new_success_rps": throughput(merged["distinct_success_keys"], window),  # replays left out
        "latency_ms": summarize_latencies(all_lat),
        "distinct_successful_requests": merged["distinct_success_keys"],
        "transfers_stored_during_run": db_delta,
        "transfer_count_check": {"ok": count_ok, "detail": count_detail},
        "client": {"processes": len(cpu_busy_fractions), "threads_total": config["concurrency"],
                   "cpu_busy_per_process": cpu_busy_fractions,
                   "cpu_busy_max": max(cpu_busy_fractions) if cpu_busy_fractions else None,
                   "possibly_client_bound": client_bound(cpu_busy_fractions)},
    }
    if name == "mix":
        result["repeats_sent"] = merged["repeats_sent"]
        result["replay_mismatches"] = merged["replay_mismatches"]
        result["latency_ms_fresh"] = summarize_latencies(merged["latencies"]["fresh"])
        result["latency_ms_repeat"] = summarize_latencies(merged["latencies"]["repeat"])
    return result


def markdown_table(results, config):
    """A table ready to paste into the README."""
    lines = ["| Workload | Requests/s | New writes/s | p50 ms | p95 ms | p99 ms | Errors | Client busy (max) |",
             "|---|---|---|---|---|---|---|---|"]
    for r in results:
        lat = r["latency_ms"]
        lines.append("| %s | %s | %s | %s | %s | %s | %d | %s |" % (
            r["workload"], r["throughput_rps"], r["new_success_rps"], lat["p50"], lat["p95"], lat["p99"], r["errors"],
            "%.0f%%" % (100 * r["client"]["cpu_busy_max"]) if r["client"]["cpu_busy_max"] is not None else "n/a"))
    lines.append("")
    lines.append("%d concurrent clients, %d s per workload after a %d s warm-up." % (
        config["concurrency"], config["duration"], config["warmup"]))
    lines.append("")
    lines.append("Closed loop: each client sends its next request when the previous reply arrives, so latencies are "
                 "for this concurrency, not for a fixed arrival rate, and a stall delays the requests behind it "
                 "instead of being counted against them. Requests/s counts every answered request, including "
                 "replays of an earlier Idempotency-Key; New writes/s counts only the first time a key is "
                 "accepted. Percentiles pool all requests, replays included. One machine runs clients and server.")
    return "\n".join(lines)


def account_pools(workload, accounts, concurrency, per_client, shared):
    """The accounts each client uses: its own slice, or for `shared` the same first few accounts for everyone."""
    if workload == "shared":
        return [accounts[:shared]] * concurrency
    return [accounts[i * per_client:(i + 1) * per_client] for i in range(concurrency)]


def split_threads(total, processes):
    """Spread `total` threads over `processes` processes as evenly as possible, no empty process."""
    processes = max(1, min(processes, total))
    base, extra = divmod(total, processes)
    return [base + (1 if i < extra else 0) for i in range(processes)]


# ----------------------------------------------------------------------------------------------
# The clients. One process per entry in split_threads(), one thread per concurrent client.
# ----------------------------------------------------------------------------------------------

def _send(state, port, path, payload, key):
    """One request on this thread's keep-alive connection. Returns (status or None, replayed, seconds, reason)."""
    headers = {"Content-Type": "application/json", "Idempotency-Key": key}
    t0 = time.perf_counter()
    try:
        if state["conn"] is None:
            state["conn"] = http.client.HTTPConnection("127.0.0.1", port, timeout=REQUEST_TIMEOUT)
        state["conn"].request("POST", path, body=payload, headers=headers)
        resp = state["conn"].getresponse()
        resp.read()  # the whole body, or the connection could not be reused
        status, replayed = resp.status, resp.getheader("Idempotent-Replayed") == "true"
        if resp.will_close:
            state["conn"].close()
            state["conn"] = None
        return status, replayed, time.perf_counter() - t0, None
    except (OSError, http.client.HTTPException) as e:
        if state["conn"] is not None:
            state["conn"].close()
            state["conn"] = None
        return None, False, time.perf_counter() - t0, type(e).__name__


def client_thread(port, workload, accounts, key_prefix, repeat_share, seed, start_at, end_at, out):
    """One client: sends requests back to back until end_at. `accounts` is what account_pools() gave this client."""
    rng = random.Random(seed)
    res = empty_result()
    state = {"conn": http.client.HTTPConnection("127.0.0.1", port, timeout=REQUEST_TIMEOUT)}
    state["conn"].connect()  # connect before the clock starts
    history = []  # (path, payload, key, status) of earlier successes, for repeats
    seq = 0
    while time.time() < start_at:
        time.sleep(0.001)
    while time.time() < end_at:
        repeat = workload == "mix" and history and rng.random() < repeat_share
        if repeat:
            path, payload, key, first_status = history[rng.randrange(len(history))]
            res["repeats_sent"] += 1
        else:
            seq += 1
            key = "%s-%d" % (key_prefix, seq)
            if workload == "deposits":
                path = "/deposits"
                payload = json.dumps({"accountId": rng.choice(accounts), "amountMinor": rng.randint(1, 1000),
                                      "currency": "CAD"}).encode()
            else:
                a, b = rng.sample(accounts, 2)
                path = "/transfers"
                payload = json.dumps({"fromAccountId": a, "toAccountId": b, "amountMinor": rng.randint(1, 100),
                                      "currency": "CAD"}).encode()
        t_wall = time.time()
        status, replayed, secs, reason = _send(state, port, path, payload, key)
        if res["first_start"] is None:
            res["first_start"] = t_wall
        res["last_end"] = time.time()
        if status is None:
            res["no_answer"][reason] += 1
            if not repeat:
                res["unknown_keys"] += 1
            continue
        res["statuses"][status] += 1
        res["latencies"]["repeat" if repeat else "fresh"].append(secs)
        if repeat:
            if status != first_status or not replayed:
                res["replay_mismatches"] += 1
        elif 200 <= status < 300:
            res["distinct_success_keys"] += 1
            history.append((path, payload, key, status))
            if len(history) > 2000:
                history.pop(0)
        elif status >= 500:
            res["unknown_keys"] += 1
    if state["conn"] is not None:
        state["conn"].close()
    out.append(res)


def client_process(port, workload, slices, key_prefix, repeat_share, seed, start_at, end_at, queue):
    """Runs len(slices) client threads and puts one merged result (plus its own CPU use) on the queue."""
    outs = []
    threads = [threading.Thread(target=client_thread,
                                args=(port, workload, accounts, "%s-%d" % (key_prefix, i), repeat_share,
                                      seed + i, start_at, end_at, outs))
               for i, accounts in enumerate(slices)]
    for t in threads:
        t.start()
    while time.time() < start_at:
        time.sleep(0.001)
    cpu0 = time.process_time()  # user + system time of this process, all threads
    t0 = time.time()
    for t in threads:
        t.join()
    merged = merge_results(outs)
    merged["cpu_seconds"] = time.process_time() - cpu0
    merged["wall_seconds"] = time.time() - t0
    queue.put(merged)


def run_clients(port, workload, slices, key_prefix, repeat_share, seed, duration, processes):
    """Runs the clients for `duration` seconds. Returns (merged result, cpu busy fraction per process)."""
    ctx = multiprocessing.get_context("spawn")
    queue = ctx.Queue()
    start_at = time.time() + 1.5 + 0.1 * len(slices)  # time for every thread to connect first
    end_at = start_at + duration
    procs, i = [], 0
    for n, count in enumerate(split_threads(len(slices), processes)):
        mine = slices[i:i + count]
        p = ctx.Process(target=client_process, args=(port, workload, mine, "%s-p%d" % (key_prefix, n),
                                                     repeat_share, seed + 1000 * n, start_at, end_at, queue))
        p.start()
        procs.append(p)
        i += count
    results = []
    deadline = end_at + REQUEST_TIMEOUT + 30
    try:
        for _ in procs:
            remaining = deadline - time.time()
            try:
                results.append(queue.get(timeout=max(remaining, 1)))
            except Exception:
                raise InfraError("a client process returned nothing")
        for p in procs:
            p.join(timeout=30)
    finally:
        for p in procs:  # on Ctrl-C, SIGTERM or failure, leave no client running against a stack about to go
            if p.is_alive():
                p.terminate()
                p.join(timeout=5)
    busy = [cpu_busy(r["cpu_seconds"], r["wall_seconds"]) for r in results]
    return merge_results(results), busy


# ----------------------------------------------------------------------------------------------
# Docker, setup and checks
# ----------------------------------------------------------------------------------------------

class LoadStack(crashtest.Stack):
    """The crash test's Stack, scoped to this test's own Compose project."""

    def __init__(self, project, app_port, db_port):
        super().__init__(app_port, db_port)
        self.project = project
        self.owned = False  # set once we know the project was empty, so down() never touches anyone else's

    def claim_project(self):
        """Refuses a Compose project that already has containers (running or stopped): they are not ours."""
        if self.compose("ps", "-aq"):
            raise InfraError("Compose project %r already has containers; pick another --project, or remove them "
                             "(docker compose -p %s down -v)" % (self.project, self.project))
        self.owned = True

    def compose(self, *args, **kw):
        return self._run(["docker", "compose", "-p", self.project, "-f", crashtest.COMPOSE_FILE] + list(args), **kw)

    def down(self):
        if not self.owned:
            return
        # -v removes the database volume and --rmi local the image this project built; nothing else is touched
        self.compose("down", "-v", "--remove-orphans", "--rmi", "local", timeout=300, check=False)

    def transfer_count(self):
        return int(self.psql("SELECT count(*) FROM transfers"))


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def api(port, method, path, body=None, key=None):
    """A one-off call for setup and checks. Returns (status, parsed JSON or None)."""
    status, parsed, _, _ = crashtest.http_call(port, method, path, body, key, timeout=30)
    return status, parsed


def wait_until_ready(port, seconds, log):
    """Waits for a request that needs the database (opening an account) to succeed."""
    end = time.time() + seconds
    while time.time() < end:
        status, body = api(port, "POST", "/accounts", {"name": "loadtest-probe", "currency": "CAD"})
        if status == 201:
            return body["id"]
        time.sleep(1)
    raise InfraError("the app never became ready within %d s" % seconds)


def create_accounts(port, n):
    ids = []
    for i in range(n):
        status, body = api(port, "POST", "/accounts", {"name": "load-%d" % i, "currency": "CAD"})
        if status != 201:
            raise InfraError("could not create account %d: %s %s" % (i, status, body))
        ids.append(body["id"])
    return ids


def fund_accounts(port, ids, run_id):
    for i, acc in enumerate(ids):
        status, body = api(port, "POST", "/deposits", {"accountId": acc, "amountMinor": FUND_AMOUNT, "currency": "CAD"},
                           "lt-%s-fund-%d" % (run_id, i))
        if status != 201:
            raise InfraError("could not fund account %s: %s %s" % (acc, status, body))


def check_integrity(call, tries=8, pause=5, sleep=time.sleep, clock=time.time):
    """Asks for /integrity until it answers. call() returns (status, body, failure reason).
    No answer or a 503 is retried, and every attempt goes in the report: on a big ledger straight after heavy writes
    a check can run into the app's 10 second database timeout. An answer that is not ok is final."""
    attempts = []
    for i in range(tries):
        start = clock()
        status, body, reason = call()
        attempts.append({"status": status, "reason": reason, "seconds": round(clock() - start, 2)})
        if status is not None:
            return status == 200 and isinstance(body, dict) and body.get("ok") is True, body, attempts
        if i < tries - 1:
            sleep(pause)
    return False, "no answer in %d attempts" % tries, attempts


def integrity_call(port):
    status, body, _, reason = crashtest.http_call(port, "GET", "/integrity", None, None, timeout=60)
    return status, body, reason


def machine_info():
    info = {"system": platform.system(), "release": platform.release(), "machine": platform.machine(),
            "logical_cpus": os.cpu_count(), "load_average_at_start": [round(x, 2) for x in os.getloadavg()]}

    def run(cmd):
        try:
            return subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, universal_newlines=True,
                                  timeout=10).stdout.strip()
        except (OSError, subprocess.TimeoutExpired):
            return ""

    if platform.system() == "Darwin":
        info["cpu"] = run(["sysctl", "-n", "machdep.cpu.brand_string"])
        mem = run(["sysctl", "-n", "hw.memsize"])
        if mem.isdigit():
            info["memory_gib"] = round(int(mem) / 2 ** 30, 1)
        info["on_battery"] = "Battery Power" in run(["pmset", "-g", "batt"])
    else:
        try:
            with open("/proc/cpuinfo") as f:
                names = [l.split(":", 1)[1].strip() for l in f if l.startswith("model name")]
            info["cpu"] = names[0] if names else ""
            with open("/proc/meminfo") as f:
                info["memory_gib"] = round(int(f.readline().split()[1]) / 2 ** 20, 1)
        except (OSError, ValueError, IndexError):
            pass
    docker = run(["docker", "info", "--format", "{{.NCPU}} {{.MemTotal}}"]).split()
    if len(docker) == 2 and docker[1].isdigit():
        info["docker_cpus"] = int(docker[0]) if docker[0].isdigit() else None
        info["docker_memory_gib"] = round(int(docker[1]) / 2 ** 30, 1)
    return info


def git_state():
    def git(*a):
        return subprocess.run(["git", "-C", ROOT] + list(a), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                              universal_newlines=True).stdout.strip()
    try:
        return {"commit": git("rev-parse", "--short", "HEAD"), "uncommitted_changes": bool(git("status", "--porcelain"))}
    except OSError:
        return {"commit": "unknown", "uncommitted_changes": None}


# ----------------------------------------------------------------------------------------------
# The run
# ----------------------------------------------------------------------------------------------

def parse_args(argv):
    p = argparse.ArgumentParser(description="Measure the ledger's throughput and latency under load.")
    p.add_argument("--duration", type=int, default=30, help="seconds per timed run (default 30)")
    p.add_argument("--warmup", type=int, default=10, help="seconds of warm-up before each timed run (default 10)")
    p.add_argument("--concurrency", type=int, default=16, help="concurrent clients (default 16)")
    p.add_argument("--processes", type=int, default=None,
                   help="client processes (default: one per 8 clients, at most 4 and at most the CPU count)")
    p.add_argument("--accounts-per-client", type=int, default=10, help="accounts owned by each client (default 10)")
    p.add_argument("--shared-accounts", type=int, default=10, help="accounts all clients share in the shared workload (default 10)")
    p.add_argument("--repeat-share", type=float, default=0.3, help="share of requests in the mix that repeat a key (default 0.3)")
    p.add_argument("--workloads", default=",".join(WORKLOADS), help="comma separated, from: " + ", ".join(WORKLOADS))
    p.add_argument("--seed", type=int, default=None, help="random seed (default: random, always printed)")
    p.add_argument("--project", default=DEFAULT_PROJECT, help="Docker Compose project name (default %s)" % DEFAULT_PROJECT)
    p.add_argument("--app-port", type=int, default=None, help="default: a free port")
    p.add_argument("--db-port", type=int, default=None, help="default: a free port")
    p.add_argument("--out", default=None, help="report path (default docs/results/loadtest-YYYYMMDD.json)")
    p.add_argument("--keep", action="store_true", help="leave the containers running afterwards")
    args = p.parse_args(argv)
    args.workloads = [w for w in args.workloads.split(",") if w]
    for w in args.workloads:
        if w not in WORKLOADS:
            p.error("unknown workload %r" % w)
    if args.duration < 1 or args.warmup < 0 or args.concurrency < 1:
        p.error("--duration and --concurrency must be at least 1 and --warmup at least 0")
    if args.accounts_per_client < 2:
        p.error("--accounts-per-client must be at least 2")
    if not 2 <= args.shared_accounts <= args.concurrency * args.accounts_per_client:
        p.error("--shared-accounts must be at least 2 and at most --concurrency x --accounts-per-client")
    if not 0 <= args.repeat_share < 1:
        p.error("--repeat-share must be in [0, 1)")
    if args.processes is None:
        args.processes = max(1, min(4, os.cpu_count() or 1, math.ceil(args.concurrency / 8)))
    if args.seed is None:
        args.seed = random.SystemRandom().randrange(1, 2 ** 31)
    return args


def execute(args, stack, log):
    started = datetime.datetime.now(datetime.timezone.utc)
    run_id = "%08x" % random.Random(args.seed).getrandbits(32)
    machine = machine_info()
    stack.claim_project()
    log("building and starting project %s (app :%d, db :%d)" % (stack.project, stack.app_port, stack.db_port))
    stack.up()
    wait_until_ready(stack.app_port, 120, log)
    versions = stack.versions()

    n_accounts = args.concurrency * args.accounts_per_client
    log("creating and funding %d accounts" % n_accounts)
    accounts = create_accounts(stack.app_port, n_accounts)
    fund_accounts(stack.app_port, accounts, run_id)

    config = {"duration": args.duration, "warmup": args.warmup, "concurrency": args.concurrency,
              "processes": args.processes, "accounts": n_accounts, "accounts_per_client": args.accounts_per_client,
              "shared_accounts": args.shared_accounts, "repeat_share": args.repeat_share, "workloads": args.workloads, "seed": args.seed,
              "app_port": stack.app_port, "db_port": stack.db_port, "compose_project": stack.project,
              "request_timeout_seconds": REQUEST_TIMEOUT,
              "connection": "keep-alive, one connection per client, no retries",
              "latency": "request sent until response body fully read, nearest-rank percentiles"}
    results, failures = [], []
    for name in args.workloads:
        slices = account_pools(name, accounts, args.concurrency, args.accounts_per_client, args.shared_accounts)
        for timed in (False, True):
            seconds = args.duration if timed else args.warmup
            if seconds == 0:
                continue
            log("%s %s for %d s" % ("running" if timed else "warming up", name, seconds))
            load = [round(x, 2) for x in os.getloadavg()]
            before = stack.transfer_count()
            merged, busy = run_clients(stack.app_port, name, slices, "lt-%s-%s%s" % (run_id, name, "t" if timed else "w"),
                                       args.repeat_share, args.seed, seconds, args.processes)
            after = stack.transfer_count()
            ok, detail = check_transfer_count(before, after, merged["distinct_success_keys"], merged["unknown_keys"])
            if not ok:
                failures.append("%s%s: %s" % (name, "" if timed else " (warm-up)", detail))
            if merged["replay_mismatches"]:
                failures.append("%s: %d repeated keys were not answered with the stored reply" % (name, merged["replay_mismatches"]))
            if timed:
                r = phase_result(name, merged, busy, config, after - before, ok, detail)
                r["load_average_at_start"] = load
                results.append(r)
                log("%s: %s req/s, p50 %s ms, p99 %s ms, %d errors, client busy %s" % (
                    name, r["throughput_rps"], r["latency_ms"]["p50"], r["latency_ms"]["p99"], r["errors"],
                    max(busy) if busy else "n/a"))
    ok, body, integrity_attempts = check_integrity(lambda: integrity_call(stack.app_port))
    log("integrity: ok=%s after %d attempt(s): %s" % (ok, len(integrity_attempts), integrity_attempts))
    if not ok:
        failures.append("GET /integrity is not ok: %s" % body)
    outcome = "PASS" if not failures else "FAIL"
    report = {"outcome": outcome, "failures": failures, "configuration": config, "machine": machine,
              "versions": dict(versions, python=platform.python_version()),
              "git": git_state(), "started_utc": started.strftime("%Y-%m-%dT%H:%M:%SZ"),
              "integrity_ok": ok, "integrity_attempts": integrity_attempts, "results": results,
              "notes": ["Clients and server share one machine, so they compete for CPU.",
                        "possibly_client_bound is true when a client process used 80% or more of one core while timed."]}
    path = args.out or os.path.join(ROOT, "docs", "results", "loadtest-%s.json" % started.strftime("%Y%m%d"))
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w") as f:
        json.dump(report, f, indent=2)
        f.write("\n")
    print()
    print(markdown_table(results, config))
    print()
    if any(r["client"]["possibly_client_bound"] for r in results):
        print("WARNING: a client process was busy for 80%% or more of a core in at least one run, so the client may be the "
              "limit. Raise --processes and run again.")
    else:
        print("The client was not the limit: no client process used 80% of a core in any timed run.")
    if any(r["errors"] for r in results):
        print("WARNING: some requests failed (see errors in the report).")
    print("%s. report: %s" % (outcome, path))
    for f in failures:
        print("FAILED: %s" % f)
    return 0 if not failures else 1


def main(argv=None):
    args = parse_args(argv if argv is not None else sys.argv[1:])
    print("seed %d" % args.seed)

    def log(msg):
        print("[%s] %s" % (time.strftime("%H:%M:%S"), msg), flush=True)

    def on_sigterm(signum, frame):
        raise KeyboardInterrupt()

    signal.signal(signal.SIGTERM, on_sigterm)
    app_port = args.app_port or free_port()
    db_port = args.db_port or free_port()
    while db_port == app_port:
        db_port = free_port()
    stack = LoadStack(args.project, app_port, db_port)
    code = 2
    try:
        if not crashtest.ports_free(app_port, db_port):
            raise InfraError("port %d or %d is in use" % (app_port, db_port))
        code = execute(args, stack, log)
    except InfraError as e:
        print("TEST COULD NOT RUN: %s" % e, file=sys.stderr)
    except KeyboardInterrupt:
        print("interrupted", file=sys.stderr)
    finally:
        if args.keep:
            print("--keep: containers left running in project %s (remove with: docker compose -p %s down -v --rmi local)"
                  % (stack.project, stack.project))
        else:
            stack.down()
    return code


if __name__ == "__main__":
    sys.exit(main())

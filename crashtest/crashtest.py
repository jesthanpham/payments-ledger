#!/usr/bin/env python3
"""Crash test for the payments ledger (Python 3.9, standard library only).

What it does, in plain words:
  1. Starts the ledger (app + Postgres) in its own Docker Compose project.
  2. Many threads send random money requests while a killer thread SIGKILLs the app
     and/or the database at random moments and starts them again.
  3. A client that gets no answer retries with the SAME Idempotency-Key until it gets a
     definite answer. We record every request and its final answer.
  4. At the end we ask Postgres directly (through psql) what is really stored and
     compare it with what the clients were told. Any difference is a violation.

Exit codes: 0 all checks passed, 1 a check failed, 2 the test itself could not run.
The checking logic is in plain functions (check_*) so test_checks.py can test it without Docker.
"""
import argparse
import errno
import http.client
import json
import os
import platform
import random
import signal
import socket
import subprocess
import sys
import threading
import time
from collections import Counter, defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
COMPOSE_FILE = os.path.join(ROOT, "docker-compose.yml")
PROJECT = "ledger-crashtest"  # every docker command below is scoped to this project name

EXTERNAL = {"CAD": "00000000-0000-0000-0000-000000000001",
            "USD": "00000000-0000-0000-0000-000000000002"}
START_BALANCE = 100_000  # cents given to every account before the chaos starts
MONEY_KINDS = ("deposit", "withdrawal", "transfer", "reversal", "capture")  # these create a transfer row
# Rejections the traffic can legitimately cause. Anything else (500, VALIDATION_FAILED...) is a test failure.
EXPECTED_REJECTIONS = {"INSUFFICIENT_FUNDS", "CURRENCY_MISMATCH", "NOT_REVERSIBLE", "ALREADY_REVERSED",
                       "HOLD_NOT_ACTIVE"}


class InfraError(Exception):
    """The test itself could not run (docker problem, stack never became healthy...). Exit code 2."""


# ----------------------------------------------------------------------------------------------
# Records: what the clients sent and what they were finally told
# ----------------------------------------------------------------------------------------------

class Answer:
    """One definite answer to one call. status None means the client gave up without any answer."""

    def __init__(self, key, status, body, replayed, attempts, t_start, t_end):
        self.key = key              # the key of the attempt that was answered
        self.status = status
        self.body = body            # parsed JSON or None
        self.replayed = replayed    # True if the Idempotent-Replayed header was present
        self.attempts = attempts    # 1 = answered at first try
        self.t_start = t_start      # start of the answered attempt
        self.t_end = t_end

    def code(self):
        return (self.body or {}).get("code") if isinstance(self.body, dict) else None

    def ok(self):
        return self.status is not None and 200 <= self.status < 300


class Op:
    """One logical operation: a request, its key and every answer received for it."""

    def __init__(self, kind, method, path, body, key, expected=None, orig=None, hold_op=None):
        self.kind = kind            # deposit withdrawal transfer reversal hold capture release
        self.method = method
        self.path = path
        self.body = body
        self.key = key
        # What the transfer must look like if the request succeeds: {kind, from, to, amount, currency, reverses, hold}
        self.expected = expected
        self.orig = orig            # for reversals: the Op being reversed
        self.hold_op = hold_op      # for capture/release: the Op that placed the hold
        self.dup = False            # True when the same request was fired by two threads at once
        self.answers = []

    def confirmed_answer(self):
        for a in self.answers:
            if a.ok():
                return a
        return None

    def told_answer(self):
        return self.confirmed_answer() or (self.answers[-1] if self.answers else None)

    def is_confirmed(self):
        return self.confirmed_answer() is not None

    def told_id(self):
        a = self.confirmed_answer()
        return a.body.get("id") if a and isinstance(a.body, dict) else None

    def result_label(self):
        a = self.told_answer()
        if a is None or a.status is None:
            return "no_answer"
        if a.ok():
            return "confirmed"
        return "rejected:%s" % (a.code() or a.status)


# ----------------------------------------------------------------------------------------------
# The checks. Pure functions: records + database snapshot in, (ok, detail) out.
# ----------------------------------------------------------------------------------------------

def _first(items, n=5):
    items = sorted(items)
    return items[:n] + (["... %d more" % (len(items) - n)] if len(items) > n else [])


def confirmed_money_ops(ops):
    return [o for o in ops if o.kind in MONEY_KINDS and o.is_confirmed()]


def compute_expected(ops):
    """Recompute, from client records alone, what every balance and hold should be."""
    balance = defaultdict(int)
    for op in confirmed_money_ops(ops):
        e = op.expected
        balance[e["from"]] -= e["amount"]
        balance[e["to"]] += e["amount"]
    hold_status = {}
    for op in ops:
        if op.kind == "hold" and op.is_confirmed():
            hold_status[op.told_id()] = "ACTIVE"
    for op in ops:
        if op.kind in ("capture", "release") and op.is_confirmed():
            hold_status[op.hold_op.told_id()] = "CAPTURED" if op.kind == "capture" else "RELEASED"
    held = defaultdict(int)
    for op in ops:
        if op.kind == "hold" and op.is_confirmed() and hold_status[op.told_id()] == "ACTIVE":
            held[op.body["fromAccountId"]] += op.body["amountMinor"]
    return dict(balance), dict(held), hold_status


def check_invariants(snap):
    """Invariants 1-4, each counted by SQL run from outside the app."""
    bad = {k: v for k, v in snap["violations"].items() if v != 0}
    names = ", ".join(sorted(snap["violations"]))
    return (not bad, ("violations: %s" % bad) if bad else "all zero (%s)" % names)


def check_answers(ops):
    """Every operation got a definite answer, and every answer is a documented one."""
    problems = []
    for op in ops:
        if not op.answers:
            problems.append("%s %s: never ran" % (op.kind, op.key))
        for a in op.answers:
            if a.status is None:
                problems.append("%s %s: no definite answer before the deadline" % (op.kind, a.key))
            elif a.status >= 500:
                problems.append("%s %s: HTTP %s %s" % (op.kind, a.key, a.status, a.body))
            elif not a.ok() and a.code() not in EXPECTED_REJECTIONS:
                problems.append("%s %s: undocumented answer %s %s" % (op.kind, a.key, a.status, a.code()))
    return (not problems, "; ".join(_first(problems)) if problems else "%d operations, all answers documented" % len(ops))


def check_transfers_exist_once(ops, snap):
    """Each confirmed money movement is in the database once, with the right kind, accounts, amount, currency."""
    rows = defaultdict(list)
    for t in snap["transfers"]:
        rows[t["id"]].append(t)
    problems = []
    for op in confirmed_money_ops(ops):
        e, tid = op.expected, op.told_id()
        found = rows.get(tid, [])
        if len(found) != 1:
            problems.append("%s %s: found %d times" % (op.kind, tid, len(found)))
            continue
        t = found[0]
        actual = (t["kind"].lower(), t["from_account_id"], t["to_account_id"], t["amount_minor"], t["currency"],
                  t["reverses_transfer_id"], t["hold_id"])
        wanted = (e["kind"], e["from"], e["to"], e["amount"], e["currency"], e.get("reverses"), e.get("hold"))
        if actual != wanted:
            problems.append("%s %s: database has %s but clients asked for %s" % (op.kind, tid, actual, wanted))
    n = len(confirmed_money_ops(ops))
    return (not problems, "; ".join(_first(problems)) if problems else "%d confirmed transfers each exist exactly once" % n)


def check_transfer_set(ops, snap):
    """Transfers in the database == transfers clients were told about. Nothing missing, nothing unexplained."""
    told = {op.told_id() for op in confirmed_money_ops(ops)}
    stored = {t["id"] for t in snap["transfers"]}
    missing, unexplained = told - stored, stored - told
    detail = "%d told, %d stored, missing %d, unexplained %d" % (len(told), len(stored), len(missing), len(unexplained))
    if missing or unexplained:
        detail += " | missing: %s | unexplained: %s" % (_first(missing, 3), _first(unexplained, 3))
    return (not missing and not unexplained, detail), len(unexplained)


def check_keys(ops, snap):
    """One key moves money at most once; different keys never share a transfer; the key table matches the clients."""
    db_keys = {k["key"]: k for k in snap["keys"]}
    problems = []
    keys_by_transfer = defaultdict(set)
    confirmed_keys = set()
    for op in ops:
        for a in op.answers:
            if a.ok():
                confirmed_keys.add(a.key)
                k = db_keys.get(a.key)
                if k is None:
                    problems.append("confirmed key %s missing in database" % a.key)
                elif k["id"] != (a.body or {}).get("id"):
                    problems.append("key %s: database says %s, client was told %s" % (a.key, k["id"], (a.body or {}).get("id")))
                if op.kind in MONEY_KINDS:
                    keys_by_transfer[a.body.get("id")].add(a.key)
    for tid, keys in keys_by_transfer.items():
        if len(keys) > 1:
            problems.append("transfer %s was returned for %d different keys" % (tid, len(keys)))
    unfinished = [k["key"] for k in snap["keys"] if k["response_status"] is None]
    if unfinished:
        problems.append("keys without a stored response: %s" % _first(unfinished, 3))
    unexplained = [k for k in db_keys if k not in confirmed_keys]
    if unexplained:
        problems.append("%d keys in the database that no client saw confirmed, e.g. %s" % (len(unexplained), _first(unexplained, 3)))
    return (not problems, "; ".join(_first(problems)) if problems else "%d keys, each matches what its client was told" % len(confirmed_keys))


def check_duplicates(ops):
    """Deliberate duplicates (same key, two threads at once) all agree on one transfer."""
    problems, n = [], 0
    for op in ops:
        if not op.dup:
            continue
        n += 1
        oks = [a for a in op.answers if a.ok()]
        if len({a.body.get("id") for a in oks}) > 1:
            problems.append("duplicates of %s got different ids" % op.key)
        if len([a for a in oks if not a.replayed]) > 1:
            problems.append("duplicates of %s were both executed" % op.key)
        if oks:
            first_ok_end = min(a.t_end for a in oks)
            for a in op.answers:
                # A rejection that STARTED after a success was already delivered would mean the key was forgotten.
                if a.status is not None and 400 <= a.status < 500 and a.t_start > first_ok_end:
                    problems.append("duplicate of %s rejected (%s) after the key was confirmed" % (op.key, a.code()))
    return (not problems, "; ".join(_first(problems)) if problems else "%d duplicated requests, all agree" % n)


def check_replays(replays):
    """Re-sending an already confirmed key returns the same stored answer, flagged as a replay."""
    problems = []
    for op, a in replays:
        orig = op.confirmed_answer()
        if a.status is None:
            problems.append("replay of %s got no answer" % a.key)
        elif a.status != orig.status or not a.replayed or a.body != orig.body:
            problems.append("replay of %s: status %s replayed=%s, original %s" % (a.key, a.status, a.replayed, orig.status))
    return (not problems, "; ".join(_first(problems)) if problems else "%d replays returned the stored answer" % len(replays))


def check_rejected(ops, snap):
    """A rejected operation leaves no trace: no stored key for it (the money checks cover the rest)."""
    db_keys = {k["key"] for k in snap["keys"]}
    problems, n = [], 0
    for op in ops:
        confirmed = op.confirmed_answer()
        for a in op.answers:
            if a.status is not None and 400 <= a.status < 500:
                n += 1
                # Two threads sending the same duplicate can legitimately see a rejection by one and a success
                # by the other (the rejection rolled back, then the state changed). The key then belongs to the success.
                if confirmed is not None and confirmed.key == a.key:
                    continue
                if a.key in db_keys:
                    problems.append("rejected %s %s (%s) has a stored key" % (op.kind, a.key, a.code()))
    return (not problems, "; ".join(_first(problems)) if problems else "%d rejections, none left a key behind" % n)


def check_holds(ops, snap):
    """Holds in the database == holds clients were told about, with the expected final status."""
    _, _, want = compute_expected(ops)
    have = {h["id"]: h["status"] for h in snap["holds"]}
    problems = []
    for hid, status in want.items():
        if have.get(hid) != status:
            problems.append("hold %s: database %s, expected %s" % (hid, have.get(hid), status))
    for hid in set(have) - set(want):
        problems.append("hold %s exists but no client was told" % hid)
    return (not problems, "; ".join(_first(problems)) if problems else "%d holds match" % len(want))


def check_balances(ops, snap):
    """Balance and held amount of EVERY account, recomputed from client records, equals the database."""
    balance, held, _ = compute_expected(ops)
    problems = []
    for acc in snap["accounts"]:
        if acc["balance_minor"] != balance.get(acc["id"], 0):
            problems.append("account %s balance: database %s, clients say %s" % (acc["id"], acc["balance_minor"], balance.get(acc["id"], 0)))
        if acc["held_minor"] != held.get(acc["id"], 0):
            problems.append("account %s held: database %s, clients say %s" % (acc["id"], acc["held_minor"], held.get(acc["id"], 0)))
    return (not problems, "; ".join(_first(problems)) if problems else "%d accounts match to the cent" % len(snap["accounts"]))


def check_total_money(ops, snap):
    """Customer money per currency = deposits - withdrawals, corrected for reversals of those."""
    expected = defaultdict(int)
    for op in confirmed_money_ops(ops):
        cur, amt = op.expected["currency"], op.expected["amount"]
        if op.kind == "deposit":
            expected[cur] += amt
        elif op.kind == "withdrawal":
            expected[cur] -= amt
        elif op.kind == "reversal" and op.orig.kind == "deposit":
            expected[cur] -= amt        # a reversed deposit takes the money back out
        elif op.kind == "reversal" and op.orig.kind == "withdrawal":
            expected[cur] += amt        # a reversed withdrawal gives the money back
    actual = defaultdict(int)
    for acc in snap["accounts"]:
        if acc["type"] == "CUSTOMER":
            actual[acc["currency"]] += acc["balance_minor"]
    problems = ["%s: database %s, expected %s" % (c, actual.get(c, 0), expected.get(c, 0))
                for c in sorted(set(actual) | set(expected)) if actual.get(c, 0) != expected.get(c, 0)]
    return (not problems, "; ".join(problems) if problems else "customer money %s" % dict(sorted(actual.items())))


def run_checks(ops, replays, snap, app_integrity_ok):
    """Returns (list of {name, ok, detail}, number of unexplained transfers)."""
    set_result, unexplained = check_transfer_set(ops, snap)
    named = [
        ("app_integrity_endpoint", (app_integrity_ok, "GET /integrity ok=%s" % app_integrity_ok)),
        ("invariants_1_to_4_sql", check_invariants(snap)),
        ("answers_definite_and_documented", check_answers(ops)),
        ("confirmed_transfers_exist_once", check_transfers_exist_once(ops, snap)),
        ("transfers_equal_what_clients_were_told", set_result),
        ("keys_match_and_never_share_a_transfer", check_keys(ops, snap)),
        ("duplicates_agree", check_duplicates(ops)),
        ("replays_return_stored_answer", check_replays(replays)),
        ("rejected_operations_moved_nothing", check_rejected(ops, snap)),
        ("holds_match", check_holds(ops, snap)),
        ("balances_match_client_records", check_balances(ops, snap)),
        ("total_customer_money", check_total_money(ops, snap)),
    ]
    return [{"name": n, "ok": bool(r[0]), "detail": r[1]} for n, r in named], unexplained


# ----------------------------------------------------------------------------------------------
# Talking to Docker. Everything is scoped to the Compose project "ledger-crashtest".
# ----------------------------------------------------------------------------------------------

class Stack:
    def __init__(self, app_port, db_port):
        self.app_port, self.db_port = app_port, db_port
        self.env = dict(os.environ, APP_PORT=str(app_port), DB_PORT=str(db_port))
        self.ids = {}

    def _run(self, cmd, timeout=60, check=True):
        try:
            p = subprocess.run(cmd, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                               universal_newlines=True, timeout=timeout)
        except (OSError, subprocess.TimeoutExpired) as e:
            raise InfraError("command failed: %s (%s)" % (" ".join(cmd[:6]), e))
        if check and p.returncode != 0:
            raise InfraError("command failed: %s\n%s" % (" ".join(cmd[:8]), p.stderr.strip()[-800:]))
        return p.stdout.strip()

    def compose(self, *args, **kw):
        return self._run(["docker", "compose", "-p", PROJECT, "-f", COMPOSE_FILE] + list(args), **kw)

    def down(self):
        # -v also removes the database volume, so every run starts empty and leaves nothing behind
        self.compose("down", "-v", "--remove-orphans", timeout=180, check=False)

    def up(self):
        self.compose("up", "-d", "--build", timeout=1500)
        for service in ("app", "db"):
            cid = self.compose("ps", "-q", "-a", service)
            if not cid:
                raise InfraError("no %s container in project %s" % (service, PROJECT))
            self.ids[service] = cid.splitlines()[0]  # ids stay the same across docker kill/start

    def kill(self, service):
        self._run(["docker", "kill", "-s", "KILL", self.ids[service]], timeout=30)

    def start(self, service):
        self._run(["docker", "start", self.ids[service]], timeout=60)

    def inspect(self, service, fmt):
        return self._run(["docker", "inspect", "-f", fmt, self.ids[service]], timeout=20, check=False)

    def running(self, service):
        return self.inspect(service, "{{.State.Running}}") == "true"

    def db_healthy(self):
        return self.inspect("db", "{{.State.Health.Status}}") == "healthy"

    def psql(self, sql):
        return self.compose("exec", "-T", "db", "psql", "-U", "ledger", "-d", "ledger", "-X", "-A", "-t", "-c", sql, timeout=120)

    def rows(self, sql):
        """Run a SELECT and get a list of dicts back (Postgres builds the JSON for us)."""
        out = self.psql("SELECT coalesce(json_agg(t), '[]'::json) FROM (%s) t" % sql)
        return json.loads(out)

    def versions(self):
        v = {"python": platform.python_version(), "docker_server": self._run(["docker", "version", "--format", "{{.Server.Version}}"], check=False)}
        try:
            v["postgres"] = self.psql("SELECT version()")
        except InfraError:
            v["postgres"] = "unknown"
        v["git_commit"] = self._run(["git", "-C", ROOT, "rev-parse", "--short", "HEAD"], check=False)
        return v


def ports_free(*ports):
    for p in ports:
        s = socket.socket()
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)  # lingering closed connections are not "in use"
        try:
            s.bind(("127.0.0.1", p))
        except OSError:
            return False
        finally:
            s.close()
    return True


# ----------------------------------------------------------------------------------------------
# The HTTP client: retries with the same key until it gets a definite answer
# ----------------------------------------------------------------------------------------------

# A small pool of keep-alive connections shared by all threads, so we do not burn a socket per request
# (that exhausted the Mac's ephemeral ports). A thread borrows one for one request and hands it back.
_pool = []
_pool_lock = threading.Lock()
LOCAL_ERRNOS = (errno.EADDRNOTAVAIL, errno.EMFILE, errno.ENFILE)  # our own machine is out of sockets, not a kill


def _borrow(port, timeout):
    with _pool_lock:
        for i, (p, t, conn) in enumerate(_pool):
            if p == port and t == timeout:
                del _pool[i]
                return conn
    return http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)


def _give_back(port, timeout, conn):
    with _pool_lock:
        _pool.append((port, timeout, conn))


def http_call(port, method, path, body, key, timeout=15):
    """One HTTP attempt. Returns (status, parsed_body, replayed, failure_reason). status None = no answer.
    http.client never re-sends a request by itself: after any error we close the connection and report
    "no answer", so any re-send goes through our own counted retry loop."""
    conn = _borrow(port, timeout)
    try:
        return _attempt(conn, method, path, body, key)
    finally:
        _give_back(port, timeout, conn)  # a closed connection reopens itself on its next use


def _attempt(conn, method, path, body, key):
    headers = {"Content-Type": "application/json", "Accept": "application/json"}
    if key:
        headers["Idempotency-Key"] = key
    try:
        conn.request(method, path, body=json.dumps(body) if body is not None else None, headers=headers)
        resp = conn.getresponse()
        raw = resp.read()  # read the whole body so the connection can be reused
        status, replayed = resp.status, resp.getheader("Idempotent-Replayed") == "true"
    except (OSError, http.client.HTTPException) as e:  # refused, reset, timeout (all OSError) or a cut-off reply
        conn.close()
        if isinstance(e, OSError) and e.errno in LOCAL_ERRNOS:
            raise InfraError("client machine problem, not a kill: %r" % e)
        return None, None, False, type(e).__name__
    if resp.will_close:
        conn.close()
    try:
        parsed = json.loads(raw) if raw else None
    except ValueError:
        parsed = None
    if 200 <= status < 300 and parsed is None:
        conn.close()
        return None, None, False, "BadBody"       # a cut-off success reply is as good as no answer
    if status == 503:
        return None, None, False, "HTTP503"       # documented: "outcome unknown, retry with the same key"
    return status, parsed, replayed, None


class Stats:
    """Thread-safe counters."""

    def __init__(self):
        self.lock = threading.Lock()
        self.c = Counter()

    def inc(self, name, n=1):
        with self.lock:
            self.c[name] += n


class Client:
    def __init__(self, port, sabotage, stats):
        self.port, self.sabotage, self.stats = port, sabotage, stats
        self.inflight = 0
        self.lock = threading.Lock()
        self.give_up_at = float("inf")  # set when draining, so nothing can hang forever

    def inflight_now(self):
        with self.lock:
            return self.inflight

    def send(self, method, path, body, key, rng, rekey_on_retry):
        """Retry until a definite answer (2xx or 4xx). With rekey_on_retry (sabotage) every retry gets a NEW key."""
        attempts, backoff = 0, 0.05
        while True:
            attempts += 1
            t_start = time.time()
            with self.lock:
                self.inflight += 1
            try:
                status, parsed, replayed, reason = http_call(self.port, method, path, body, key)
            finally:
                with self.lock:
                    self.inflight -= 1
            if status is not None:
                return Answer(key, status, parsed, replayed, attempts, t_start, time.time())
            self.stats.inc("no_answer:" + reason)
            if time.time() > self.give_up_at:
                return Answer(key, None, None, False, attempts, t_start, time.time())
            time.sleep(backoff + rng.random() * 0.05)
            backoff = min(backoff * 2, 0.5)
            if rekey_on_retry:
                key = new_key(rng)


def new_key(rng):
    return "ct-%032x" % rng.getrandbits(128)


# ----------------------------------------------------------------------------------------------
# The workload
# ----------------------------------------------------------------------------------------------

class Run:
    """Everything the worker threads share."""

    def __init__(self, client, accounts, seed):
        self.client, self.accounts, self.seed = client, accounts, seed
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.ops, self.replays = [], []         # replays: list of (op, Answer)
        self.reversible, self.reversals = [], []  # confirmed ops that may be reversed / reversal ops
        self.confirmed = []                     # any confirmed op, candidates for a later replay
        self.lost_answers = []                  # (kind, amount, currency) of ops committed before the client saw the answer
        self.errors = []                        # bugs in this script itself
        self.by_currency = defaultdict(list)
        for a in accounts:
            self.by_currency[a["currency"]].append(a["id"])

    # -- building requests ----------------------------------------------------------------
    def amount(self, rng):
        r = rng.random()
        if r < 0.08:
            return 2 * START_BALANCE            # deliberately more than any account has: INSUFFICIENT_FUNDS
        if r < 0.25:
            return rng.randint(5000, 60000)
        return rng.randint(1, 5000)

    def make_deposit(self, rng):
        acc = rng.choice(self.accounts)
        amt = rng.randint(1000, 50000)
        body = {"accountId": acc["id"], "amountMinor": amt, "currency": acc["currency"]}
        exp = {"kind": "deposit", "from": EXTERNAL[acc["currency"]], "to": acc["id"], "amount": amt, "currency": acc["currency"]}
        return Op("deposit", "POST", "/deposits", body, new_key(rng), exp)

    def make_withdrawal(self, rng):
        acc = rng.choice(self.accounts)
        amt = self.amount(rng)
        body = {"accountId": acc["id"], "amountMinor": amt, "currency": acc["currency"]}
        exp = {"kind": "withdrawal", "from": acc["id"], "to": EXTERNAL[acc["currency"]], "amount": amt, "currency": acc["currency"]}
        return Op("withdrawal", "POST", "/withdrawals", body, new_key(rng), exp)

    def pick_pair(self, rng):
        """Two different accounts; rarely of different currencies so CURRENCY_MISMATCH is exercised too."""
        currencies = [c for c, ids in self.by_currency.items() if len(ids) >= 2]
        if len(self.by_currency) > 1 and rng.random() < 0.03:
            c1, c2 = rng.sample(sorted(self.by_currency), 2)
            return rng.choice(self.by_currency[c1]), rng.choice(self.by_currency[c2]), c1
        c = rng.choice(currencies)
        a, b = rng.sample(self.by_currency[c], 2)
        return a, b, c

    def make_transfer(self, rng):
        a, b, cur = self.pick_pair(rng)
        amt = self.amount(rng)
        body = {"fromAccountId": a, "toAccountId": b, "amountMinor": amt, "currency": cur}
        exp = {"kind": "transfer", "from": a, "to": b, "amount": amt, "currency": cur}
        return Op("transfer", "POST", "/transfers", body, new_key(rng), exp)

    def make_hold(self, rng):
        a, b, cur = self.pick_pair(rng)
        body = {"fromAccountId": a, "toAccountId": b, "amountMinor": rng.randint(1, 8000), "currency": cur}
        return Op("hold", "POST", "/holds", body, new_key(rng))

    def make_hold_followup(self, kind, hold_op, rng):
        hid, hb = hold_op.told_id(), hold_op.body
        exp = None
        if kind == "capture":
            exp = {"kind": "capture", "from": hb["fromAccountId"], "to": hb["toAccountId"], "amount": hb["amountMinor"],
                   "currency": hb["currency"], "hold": hid}
        return Op(kind, "POST", "/holds/%s/%s" % (hid, kind), None, new_key(rng), exp, hold_op=hold_op)

    def make_reversal(self, rng):
        with self.lock:
            r = rng.random()
            if self.reversals and r < 0.03:
                orig = rng.choice(self.reversals)           # reversing a reversal: must be NOT_REVERSIBLE
            elif self.reversible and r < 0.12:
                orig = rng.choice(self.reversible)          # maybe already reversed: ALREADY_REVERSED
            elif self.reversible:
                orig = self.reversible.pop(rng.randrange(len(self.reversible)))
            else:
                return None
        o = orig.expected
        exp = {"kind": "reversal", "from": o["to"], "to": o["from"], "amount": o["amount"], "currency": o["currency"],
               "reverses": orig.told_id()}
        return Op("reversal", "POST", "/transfers/%s/reversal" % orig.told_id(), None, new_key(rng), exp, orig=orig)

    # -- running them ---------------------------------------------------------------------
    def _send_into(self, op, rng):
        try:
            ans = self.client.send(op.method, op.path, op.body, op.key, rng, self.client.sabotage)
        except InfraError as e:  # e.g. this machine ran out of sockets: abort the whole run (exit 2)
            self.errors.append(str(e))
            self.stop.set()
            return
        with self.lock:
            op.answers.append(ans)

    def run_op(self, op, rng, duplicate=False):
        if duplicate:
            # Same request, same key, two threads at the same moment.
            op.dup = True
            other = threading.Thread(target=self._send_into, args=(op, random.Random(rng.random())))
            other.start()
            self._send_into(op, rng)
            other.join()
        else:
            self._send_into(op, rng)
        self._finish(op)

    def _finish(self, op):
        with self.lock:
            self.ops.append(op)
            if op.is_confirmed():
                self.confirmed.append(op)
                if op.kind in MONEY_KINDS:
                    (self.reversals if op.kind == "reversal" else self.reversible).append(op)
            # A retried, non-duplicated op whose retry came back as a replay was already committed before the crash.
            a = op.confirmed_answer()
            if a and not op.dup and a.attempts > 1 and a.replayed:
                e = op.expected or {}
                self.lost_answers.append((op.kind, e.get("amount", 0), e.get("currency")))

    def do_replay(self, rng):
        """Later re-send of an already confirmed request with the same key."""
        with self.lock:
            if not self.confirmed:
                return
            op = rng.choice(self.confirmed)
        ans = self.client.send(op.method, op.path, op.body, op.confirmed_answer().key, rng, False)
        with self.lock:
            self.replays.append((op, ans))

    def do_hold(self, rng):
        hold = self.make_hold(rng)
        self.run_op(hold, rng)
        if not hold.is_confirmed():
            return
        r = rng.random()
        if r < 0.9:
            self.run_op(self.make_hold_followup("capture" if r < 0.45 else "release", hold, rng), rng)
        # else: leave the hold ACTIVE, so held money is still there at the end

    def one_step(self, rng):
        names = ["transfer", "deposit", "withdrawal", "reversal", "hold", "duplicate", "replay"]
        pick = rng.choices(names, [34, 10, 10, 12, 12, 10, 8])[0]
        if pick == "transfer":
            self.run_op(self.make_transfer(rng), rng)
        elif pick == "deposit":
            self.run_op(self.make_deposit(rng), rng)
        elif pick == "withdrawal":
            self.run_op(self.make_withdrawal(rng), rng)
        elif pick == "reversal":
            op = self.make_reversal(rng)
            if op:
                self.run_op(op, rng)
        elif pick == "hold":
            self.do_hold(rng)
        elif pick == "duplicate":
            maker = rng.choice([self.make_transfer, self.make_deposit, self.make_withdrawal, self.make_reversal])
            op = maker(rng)
            if op:
                self.run_op(op, rng, duplicate=True)
        else:
            self.do_replay(rng)

    def worker(self, rng):
        try:
            while not self.stop.is_set():   # finish the current operation, then stop
                self.one_step(rng)
                time.sleep(rng.uniform(0, 0.01))  # light pacing keeps memory and final check time bounded on long runs
        except Exception as e:  # a bug in this script, not in the app
            self.errors.append(repr(e))
            self.stop.set()


# ----------------------------------------------------------------------------------------------
# Killer
# ----------------------------------------------------------------------------------------------

def probe(port, account_id):
    """A real database-backed request: reading an account row."""
    status, _, _, _ = http_call(port, "GET", "/accounts/%s" % account_id, None, None, timeout=5)
    return status == 200


def wait_healthy(stack, account_id, deadline_s, log):
    """After a kill: restart what is dead (db first, app second) and wait until a DB-backed request works."""
    end = time.time() + deadline_s
    while time.time() < end:
        if not stack.running("db"):
            stack.start("db")
        elif stack.db_healthy() and not stack.running("app"):
            stack.start("app")   # the app needs a ready database at boot, so it only starts after the db is healthy
        elif stack.running("app") and probe(stack.app_port, account_id):
            return
        time.sleep(0.5)
    raise InfraError("stack not healthy %ds after a kill" % deadline_s)


def killer(stack, run, kills, rng, account_id, args, log):
    records = []
    for i in range(kills):
        # let traffic flow for a random moment
        time.sleep(rng.uniform(0.5, 3.0))
        # the kill must land mid-request: wait until several requests are on the wire
        wait_until = time.time() + 10
        while run.client.inflight_now() < 3 and time.time() < wait_until and not run.errors:
            time.sleep(0.005)
        target = rng.choices(["app", "db", "both"], [40, 40, 20])[0]
        inflight = run.client.inflight_now()   # counted immediately before the kill
        t0 = time.time()
        victims = ["app", "db"] if target == "both" else [target]
        rng.shuffle(victims)
        for v in victims:
            stack.kill(v)
        wait_healthy(stack, account_id, args.health_deadline, log)
        records.append({"n": i + 1, "target": target, "inflight_at_kill": inflight, "recovery_seconds": round(time.time() - t0, 1)})
        log("kill %d/%d: %-4s in flight %2d, back after %.1fs" % (i + 1, kills, target, inflight, time.time() - t0))
        if run.errors:
            break
    return records


# ----------------------------------------------------------------------------------------------
# Main flow
# ----------------------------------------------------------------------------------------------

def setup_accounts(stack, client, n, rng):
    """Create n accounts (80% CAD, rest USD). POST /accounts has no key, so this runs before any kill."""
    accounts = []
    deadline = time.time() + 240
    for i in range(n):
        currency = "CAD" if i < max(2, int(n * 0.8)) else "USD"
        while True:
            status, body, _, _ = http_call(client.port, "POST", "/accounts", {"name": "crash-%d" % i, "currency": currency}, None)
            if status == 201:
                accounts.append({"id": body["id"], "currency": currency})
                break
            if time.time() > deadline:
                raise InfraError("app never accepted POST /accounts")
            time.sleep(1)
    return accounts


def take_snapshot(stack, client):
    t = "SELECT id, kind, from_account_id, to_account_id, amount_minor, currency, reverses_transfer_id, hold_id FROM transfers"
    snap = {
        "transfers": stack.rows(t),
        "accounts": stack.rows("SELECT id, type, currency, balance_minor, held_minor FROM accounts"),
        "keys": stack.rows("SELECT key, response_status, response_body->>'id' AS id FROM idempotency_keys"),
        "holds": stack.rows("SELECT id, status FROM holds"),
    }
    one = {
        "inv1_entries_sum_zero_per_transfer": "SELECT count(*) FROM (SELECT transfer_id FROM entries GROUP BY transfer_id HAVING sum(amount_minor) <> 0 OR count(*) <> 2) x"
                                              " UNION ALL SELECT count(*) FROM transfers t WHERE NOT EXISTS (SELECT 1 FROM entries e WHERE e.transfer_id = t.id)",
        "inv1_entries_sum_zero_per_currency": "SELECT count(*) FROM (SELECT t.currency FROM entries e JOIN transfers t ON t.id = e.transfer_id GROUP BY t.currency HAVING sum(e.amount_minor) <> 0) x",
        "inv2_balance_equals_sum_of_entries": "SELECT count(*) FROM accounts a WHERE a.balance_minor <> coalesce((SELECT sum(amount_minor) FROM entries WHERE account_id = a.id), 0)",
        "inv2_balance_after_matches_running_sum": "SELECT count(*) FROM (SELECT balance_after_minor, sum(amount_minor) OVER (PARTITION BY account_id ORDER BY id) AS run FROM entries) x WHERE balance_after_minor <> run",
        "inv3_no_negative_available_money": "SELECT count(*) FROM accounts WHERE type = 'CUSTOMER' AND balance_minor - held_minor < 0",
        "inv4_held_equals_active_holds": "SELECT count(*) FROM accounts a WHERE a.held_minor <> coalesce((SELECT sum(amount_minor) FROM holds WHERE from_account_id = a.id AND status = 'ACTIVE'), 0)",
    }
    snap["violations"] = {}
    for name, sql in one.items():
        snap["violations"][name] = sum(int(x) for x in stack.psql(sql).split())
    # also ask the app's own /integrity (the spec wants it ok, in addition to our own SQL)
    ok = False
    for _ in range(10):
        status, body, _, _ = http_call(client.port, "GET", "/integrity", None, None)
        if status == 200:
            ok = bool(body.get("ok"))
            break
        time.sleep(1)
    return snap, ok


def build_report(args, versions, started, duration, kill_records, run, stats, checks, unexplained, snap_summary, outcome):
    inflight = [k["inflight_at_kill"] for k in kill_records]
    by_target = Counter(k["target"] for k in kill_records)
    kinds = Counter("%s:%s" % (o.kind, o.result_label()) for o in run.ops)
    lost_money = defaultdict(int)
    for kind, amt, cur in run.lost_answers:
        if cur:
            lost_money[cur] += amt
    primary = [o for o in run.ops if not o.dup]
    retried_primary = sum(1 for o in primary for a in o.answers if a.attempts > 1)
    return {
        "settings": {"kills": args.kills, "workers": args.workers, "accounts": args.accounts, "seed": args.seed,
                     "sabotage": args.sabotage, "app_port": args.app_port, "db_port": args.db_port},
        "versions": versions,
        "started_utc": started,
        "duration_seconds": round(duration, 1),
        "kills_by_target": dict(by_target),
        "kills": kill_records,
        "inflight_at_kill": {"min": min(inflight) if inflight else None, "max": max(inflight) if inflight else None,
                             "avg": round(sum(inflight) / len(inflight), 1) if inflight else None,
                             "kills_with_none_in_flight": sum(1 for x in inflight if x == 0)},
        "operations_total": len(run.ops),
        "operations_by_kind_and_result": dict(sorted(kinds.items())),
        "retries": {"operations_retried": sum(1 for o in run.ops if any(a.attempts > 1 for a in o.answers)),
                    "retried_not_duplicates": retried_primary,
                    "lost_answer_commits": len(run.lost_answers),
                    "lost_answer_money_minor_by_currency": dict(lost_money),
                    "lost_answer_by_kind": dict(Counter(k for k, _, _ in run.lost_answers)),
                    "deliberate_duplicates": sum(1 for o in run.ops if o.dup),
                    "replays_of_confirmed_keys": len(run.replays)},
        "client_counters": dict(stats.c),
        "database": snap_summary,
        "checks": checks,
        "unexplained_transfers": unexplained,
        "outcome": outcome,
    }


def print_summary(report, checks, outcome):
    r = report
    print()
    print("=== crash test summary (seed %s) ===" % r["settings"]["seed"])
    print("duration %.0fs, kills %s, in flight at kill min/avg/max %s/%s/%s" % (
        r["duration_seconds"], r["kills_by_target"], r["inflight_at_kill"]["min"], r["inflight_at_kill"]["avg"], r["inflight_at_kill"]["max"]))
    print("operations %d: %s" % (r["operations_total"], ", ".join("%s=%d" % kv for kv in r["operations_by_kind_and_result"].items())))
    rt = r["retries"]
    print("operations retried: %d | duplicates %d | replays %d" % (rt["operations_retried"], rt["deliberate_duplicates"], rt["replays_of_confirmed_keys"]))
    print("LOST-ANSWER COMMITS (already committed before the crash, found by replay): %d, money %s" % (
        rt["lost_answer_commits"], rt["lost_answer_money_minor_by_currency"]))
    print()
    for c in checks:
        print("[%s] %s: %s" % ("PASS" if c["ok"] else "FAIL", c["name"], c["detail"][:300]))
    print()
    print("RESULT: %s" % outcome)


def parse_args(argv):
    p = argparse.ArgumentParser(description="Kill the ledger at random while it handles money, then prove nothing was lost or duplicated.")
    p.add_argument("--kills", type=int, default=50)
    p.add_argument("--workers", type=int, default=16)
    p.add_argument("--accounts", type=int, default=20)
    p.add_argument("--seed", type=int, default=None, help="random seed (default: random, always printed)")
    p.add_argument("--keep", action="store_true", help="leave the containers running afterwards")
    p.add_argument("--sabotage", action="store_true", help="clients retry with a NEW key; the run must then FAIL")
    p.add_argument("--app-port", type=int, default=18081)
    p.add_argument("--db-port", type=int, default=15435)
    p.add_argument("--health-deadline", type=int, default=120, help="seconds to wait for health after a kill")
    p.add_argument("--drain-deadline", type=int, default=180, help="seconds to let workers finish after the last kill")
    args = p.parse_args(argv)
    if args.accounts < 4:
        p.error("--accounts must be at least 4")
    if args.seed is None:
        args.seed = random.SystemRandom().randrange(1, 10 ** 9)
    return args


def execute(args, stack, log):
    """Start, attack, drain, check. Returns exit code."""
    started = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    t_begin = time.time()
    stack.down()
    if not ports_free(args.app_port, args.db_port):
        raise InfraError("port %d or %d is already in use" % (args.app_port, args.db_port))
    log("starting stack (docker compose project %s)..." % PROJECT)
    stack.up()

    rng = random.Random(args.seed)
    stats = Stats()
    client = Client(args.app_port, args.sabotage, stats)
    accounts = setup_accounts(stack, client, args.accounts, rng)
    run = Run(client, accounts, args.seed)
    versions = stack.versions()
    log("%d accounts created, depositing %d cents into each" % (len(accounts), START_BALANCE))
    for acc in accounts:
        body = {"accountId": acc["id"], "amountMinor": START_BALANCE, "currency": acc["currency"]}
        exp = {"kind": "deposit", "from": EXTERNAL[acc["currency"]], "to": acc["id"], "amount": START_BALANCE, "currency": acc["currency"]}
        run.run_op(Op("deposit", "POST", "/deposits", body, new_key(rng), exp), rng)

    workers = [threading.Thread(target=run.worker, args=(random.Random(args.seed * 1000 + i),)) for i in range(args.workers)]
    for w in workers:
        w.start()
    kill_records = []
    try:
        kill_records = killer(stack, run, args.kills, rng, accounts[0]["id"], args, log)
        time.sleep(2)  # a last moment of traffic on the recovered stack
    finally:
        # drain: workers finish what they are doing; nothing is allowed to wait forever
        run.stop.set()
        client.give_up_at = time.time() + args.drain_deadline
        for w in workers:
            w.join(max(0.1, client.give_up_at - time.time() + 5))
    if any(w.is_alive() for w in workers):
        raise InfraError("workers did not finish within the drain deadline")
    if run.errors:
        raise InfraError("bug in the test script: %s" % run.errors[0])
    log("traffic finished: %d operations. Checking the database from outside..." % len(run.ops))

    snap, integrity_ok = take_snapshot(stack, client)
    checks, unexplained = run_checks(run.ops, run.replays, snap, integrity_ok)
    in_flight_ok = all(k["inflight_at_kill"] > 0 for k in kill_records)
    checks.append({"name": "every_kill_landed_with_requests_in_flight", "ok": in_flight_ok,
                   "detail": "in flight at kill: %s" % [k["inflight_at_kill"] for k in kill_records]})
    all_ok = all(c["ok"] for c in checks)

    if args.sabotage:
        if unexplained > 0:
            outcome = "FAIL (exit 1): sabotage caught, %d transfers no client was ever told about (double payments)" % unexplained
            code = 1
        else:
            outcome = "INCONCLUSIVE (exit 2): sabotage produced no double payment this time, nothing was proven"
            code = 2
    elif all_ok:
        outcome, code = "PASS (exit 0)", 0
    elif not in_flight_ok and all(c["ok"] for c in checks if c["name"] != "every_kill_landed_with_requests_in_flight"):
        outcome, code = "INCONCLUSIVE (exit 2): a kill landed with nothing in flight, so the test did not do its job", 2
    else:
        outcome, code = "FAIL (exit 1): at least one check found a violation", 1

    snap_summary = {"transfers": len(snap["transfers"]), "accounts": len(snap["accounts"]), "keys": len(snap["keys"]), "holds": len(snap["holds"])}
    report = build_report(args, versions, started, time.time() - t_begin, kill_records, run, stats, checks, unexplained, snap_summary, outcome)
    out_dir = os.path.join(ROOT, "out")
    os.makedirs(out_dir, exist_ok=True)
    path = os.path.join(out_dir, "crashtest-%s.json" % args.seed)
    with open(path, "w") as f:
        json.dump(report, f, indent=2)
    print_summary(report, checks, outcome)
    print("report: %s" % path)
    return code


def main(argv=None):
    args = parse_args(argv if argv is not None else sys.argv[1:])
    print("seed %d (re-run with --seed %d; thread timing still differs between runs)" % (args.seed, args.seed))

    def log(msg):
        print("[%s] %s" % (time.strftime("%H:%M:%S"), msg), flush=True)

    # Ctrl-C and `kill` both unwind through the finally below, so the containers are always removed.
    def on_sigterm(signum, frame):
        raise KeyboardInterrupt()

    signal.signal(signal.SIGTERM, on_sigterm)
    stack = Stack(args.app_port, args.db_port)
    code = 2
    try:
        code = execute(args, stack, log)
    except InfraError as e:
        print("TEST COULD NOT RUN: %s" % e, file=sys.stderr)
    except KeyboardInterrupt:
        print("interrupted", file=sys.stderr)
    finally:
        if args.keep:
            print("--keep: containers left running in project %s (remove with: docker compose -p %s down -v)" % (PROJECT, PROJECT))
        else:
            stack.down()
    return code


if __name__ == "__main__":
    sys.exit(main())

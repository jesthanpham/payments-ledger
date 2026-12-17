"""Unit tests for the checking logic only. No Docker needed: python3 -m unittest discover -s crashtest
Each test builds a small, correct history, then breaks one thing and expects exactly the right check to fail."""
import importlib.util
import os
import unittest

# Load crashtest.py by file path: the folder is also called "crashtest", so a plain import could pick the folder.
_spec = importlib.util.spec_from_file_location("crashtest_script", os.path.join(os.path.dirname(os.path.abspath(__file__)), "crashtest.py"))
ct = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ct)

A, B, C = "a" * 8, "b" * 8, "c" * 8
EXT = ct.EXTERNAL["CAD"]
CAD = "CAD"


def answer(key, status=201, body=None, replayed=False, attempts=1, t=0.0):
    return ct.Answer(key, status, body, replayed, attempts, t, t + 0.1)


def money_op(kind, key, tid, frm, to, amount, orig=None, dup=False):
    exp = {"kind": kind, "from": frm, "to": to, "amount": amount, "currency": CAD}
    if kind == "reversal":
        exp["reverses"] = orig.told_id()
    body = {"accountId": to, "amountMinor": amount, "currency": CAD}
    op = ct.Op(kind, "POST", "/x", body, key, exp, orig=orig)
    op.dup = dup
    op.answers.append(answer(key, 201, {"id": tid}))
    return op


def history():
    """deposit 1000 to A, deposit 500 to B, A pays B 300, then that payment is reversed."""
    d1 = money_op("deposit", "k1", "t1", EXT, A, 1000)
    d2 = money_op("deposit", "k2", "t2", EXT, B, 500)
    tr = money_op("transfer", "k3", "t3", A, B, 300)
    rv = money_op("reversal", "k4", "t4", B, A, 300, orig=tr)
    return [d1, d2, tr, rv]


def snapshot_for(ops):
    """What a correct database would contain for these ops (written independently of compute_expected)."""
    transfers, keys, bal = [], [], {A: 0, B: 0, EXT: 0}
    for op in ops:
        e = op.expected
        transfers.append({"id": op.told_id(), "kind": e["kind"].upper(), "from_account_id": e["from"],
                          "to_account_id": e["to"], "amount_minor": e["amount"], "currency": CAD,
                          "reverses_transfer_id": e.get("reverses"), "hold_id": e.get("hold")})
        keys.append({"key": op.key, "response_status": 201, "id": op.told_id()})
        bal[e["from"]] = bal.get(e["from"], 0) - e["amount"]
        bal[e["to"]] = bal.get(e["to"], 0) + e["amount"]
    accounts = [{"id": i, "type": "EXTERNAL" if i == EXT else "CUSTOMER", "currency": CAD,
                 "balance_minor": bal[i], "held_minor": 0} for i in (A, B, EXT)]
    return {"transfers": transfers, "keys": keys, "accounts": accounts, "holds": [],
            "violations": {"inv1": 0, "inv2": 0, "inv3": 0, "inv4": 0}}


def failed(ops, snap, replays=()):
    checks, _ = ct.run_checks(ops, list(replays), snap, True)
    return {c["name"] for c in checks if not c["ok"]}


class CleanRun(unittest.TestCase):
    def test_correct_history_passes_everything(self):
        ops = history()
        self.assertEqual(failed(ops, snapshot_for(ops)), set())

    def test_total_money_accounts_for_reversals(self):
        ops = history()
        self.assertTrue(ct.check_total_money(ops, snapshot_for(ops))[0])


class BrokenDatabase(unittest.TestCase):
    def test_missing_transfer(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["transfers"] = [t for t in snap["transfers"] if t["id"] != "t3"]
        self.assertIn("transfers_equal_what_clients_were_told", failed(ops, snap))
        self.assertIn("confirmed_transfers_exist_once", failed(ops, snap))

    def test_unexplained_transfer_is_counted(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["transfers"].append({"id": "ghost", "kind": "TRANSFER", "from_account_id": A, "to_account_id": B,
                                  "amount_minor": 50, "currency": CAD, "reverses_transfer_id": None, "hold_id": None})
        _, unexplained = ct.run_checks(ops, [], snap, True)
        self.assertEqual(unexplained, 1)
        self.assertIn("transfers_equal_what_clients_were_told", failed(ops, snap))

    def test_wrong_amount(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["transfers"][2]["amount_minor"] = 301
        self.assertIn("confirmed_transfers_exist_once", failed(ops, snap))

    def test_wrong_kind(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["transfers"][0]["kind"] = "WITHDRAWAL"
        self.assertIn("confirmed_transfers_exist_once", failed(ops, snap))

    def test_balance_off_by_one_cent(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["accounts"][0]["balance_minor"] += 1
        self.assertIn("balances_match_client_records", failed(ops, snap))

    def test_total_money_mismatch(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["accounts"][1]["balance_minor"] += 7
        self.assertIn("total_customer_money", failed(ops, snap))

    def test_invariant_violation_from_sql(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["violations"]["inv2"] = 2
        self.assertIn("invariants_1_to_4_sql", failed(ops, snap))

    def test_app_integrity_not_ok(self):
        ops = history()
        checks, _ = ct.run_checks(ops, [], snapshot_for(ops), False)
        self.assertIn("app_integrity_endpoint", {c["name"] for c in checks if not c["ok"]})

    def test_key_without_stored_response(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["keys"].append({"key": "stray", "response_status": None, "id": None})
        self.assertIn("keys_match_and_never_share_a_transfer", failed(ops, snap))

    def test_key_for_unseen_money_movement(self):
        ops = history()
        snap = snapshot_for(ops)
        snap["keys"].append({"key": "retry-with-new-key", "response_status": 201, "id": "ghost"})
        self.assertIn("keys_match_and_never_share_a_transfer", failed(ops, snap))


class ClientSideProblems(unittest.TestCase):
    def test_two_keys_one_transfer(self):
        d1 = money_op("deposit", "k1", "same", EXT, A, 100)
        d2 = money_op("deposit", "k2", "same", EXT, A, 100)
        self.assertFalse(ct.check_keys([d1, d2], snapshot_for([d1]))[0])

    def test_duplicates_must_agree(self):
        op = money_op("deposit", "k1", "t1", EXT, A, 100, dup=True)
        op.answers.append(answer("k1", 201, {"id": "t9"}, replayed=True))
        self.assertFalse(ct.check_duplicates([op])[0])

    def test_duplicates_executed_twice(self):
        op = money_op("deposit", "k1", "t1", EXT, A, 100, dup=True)
        op.answers.append(answer("k1", 201, {"id": "t1"}, replayed=False))
        self.assertFalse(ct.check_duplicates([op])[0])

    def test_duplicates_one_executed_one_replayed_is_fine(self):
        op = money_op("deposit", "k1", "t1", EXT, A, 100, dup=True)
        op.answers.append(answer("k1", 201, {"id": "t1"}, replayed=True))
        self.assertTrue(ct.check_duplicates([op])[0])

    def test_rejection_after_confirmation_is_a_violation(self):
        op = money_op("deposit", "k1", "t1", EXT, A, 100, dup=True)
        op.answers.append(ct.Answer("k1", 422, {"code": "INSUFFICIENT_FUNDS"}, False, 1, 5.0, 5.1))
        self.assertFalse(ct.check_duplicates([op])[0])

    def test_replay_must_be_flagged_and_identical(self):
        op = money_op("deposit", "k1", "t1", EXT, A, 100)
        good = answer("k1", 201, {"id": "t1"}, replayed=True)
        self.assertTrue(ct.check_replays([(op, good)])[0])
        not_flagged = answer("k1", 201, {"id": "t1"}, replayed=False)
        self.assertFalse(ct.check_replays([(op, not_flagged)])[0])
        other_body = answer("k1", 201, {"id": "t2"}, replayed=True)
        self.assertFalse(ct.check_replays([(op, other_body)])[0])

    def test_server_error_fails(self):
        op = ct.Op("transfer", "POST", "/transfers", {}, "k")
        op.answers.append(answer("k", 500, {"code": "INTERNAL"}))
        self.assertFalse(ct.check_answers([op])[0])

    def test_undocumented_rejection_fails_documented_passes(self):
        op = ct.Op("transfer", "POST", "/transfers", {}, "k")
        op.answers.append(answer("k", 400, {"code": "VALIDATION_FAILED"}))
        self.assertFalse(ct.check_answers([op])[0])
        ok = ct.Op("transfer", "POST", "/transfers", {}, "k")
        ok.answers.append(answer("k", 422, {"code": "INSUFFICIENT_FUNDS"}))
        self.assertTrue(ct.check_answers([ok])[0])

    def test_no_answer_fails(self):
        op = ct.Op("transfer", "POST", "/transfers", {}, "k")
        op.answers.append(ct.Answer("k", None, None, False, 40, 0, 1))
        self.assertFalse(ct.check_answers([op])[0])

    def test_rejected_operation_must_leave_no_key(self):
        rejected = ct.Op("transfer", "POST", "/transfers", {}, "kr")
        rejected.answers.append(answer("kr", 422, {"code": "INSUFFICIENT_FUNDS"}))
        snap = snapshot_for([])
        self.assertTrue(ct.check_rejected([rejected], snap)[0])
        snap["keys"].append({"key": "kr", "response_status": 422, "id": None})
        self.assertFalse(ct.check_rejected([rejected], snap)[0])


    def test_duplicate_rejected_by_one_thread_and_confirmed_by_other_is_fine(self):
        op = money_op("reversal", "kd", "t7", B, A, 5, orig=money_op("transfer", "k0", "t0", A, B, 5), dup=True)
        op.answers.append(answer("kd", 422, {"code": "INSUFFICIENT_FUNDS"}, t=-1.0))
        snap = snapshot_for([op])
        self.assertTrue(ct.check_rejected([op], snap)[0])


class Holds(unittest.TestCase):
    def hold_ops(self, capture):
        hold = ct.Op("hold", "POST", "/holds", {"fromAccountId": A, "toAccountId": B, "amountMinor": 200, "currency": CAD}, "kh")
        hold.answers.append(answer("kh", 201, {"id": "h1"}))
        follow = ct.Op("capture" if capture else "release", "POST", "/x", None, "kf", hold_op=hold)
        follow.answers.append(answer("kf", 201, {"id": "t5"}))
        return hold, follow

    def test_active_hold_expects_held_money(self):
        hold, _ = self.hold_ops(True)
        _, held, status = ct.compute_expected([hold])
        self.assertEqual(held, {A: 200})
        self.assertEqual(status, {"h1": "ACTIVE"})

    def test_released_hold_holds_nothing(self):
        hold, release = self.hold_ops(False)
        _, held, status = ct.compute_expected([hold, release])
        self.assertEqual(held, {})
        self.assertEqual(status, {"h1": "RELEASED"})

    def test_hold_missing_in_database(self):
        hold, _ = self.hold_ops(True)
        snap = snapshot_for([])
        self.assertFalse(ct.check_holds([hold], snap)[0])
        snap["holds"].append({"id": "h1", "status": "ACTIVE"})
        self.assertTrue(ct.check_holds([hold], snap)[0])


if __name__ == "__main__":
    unittest.main()

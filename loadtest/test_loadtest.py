"""Tests for the arithmetic in loadtest.py. No Docker, no network."""
import os
import sys
import unittest
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import loadtest as lt  # noqa: E402


def result(fresh=(), repeat=(), statuses=None, no_answer=None, keys=0, unknown=0, repeats=0, mismatches=0,
           first=None, last=None):
    r = lt.empty_result()
    r["latencies"]["fresh"] = list(fresh)
    r["latencies"]["repeat"] = list(repeat)
    r["statuses"] = Counter(statuses or {})
    r["no_answer"] = Counter(no_answer or {})
    r.update(distinct_success_keys=keys, unknown_keys=unknown, repeats_sent=repeats, replay_mismatches=mismatches,
             first_start=first, last_end=last)
    return r


class PercentileTests(unittest.TestCase):
    def test_nearest_rank_on_one_to_hundred(self):
        values = list(range(1, 101))
        self.assertEqual(lt.percentile(values, 50), 50)
        self.assertEqual(lt.percentile(values, 95), 95)
        self.assertEqual(lt.percentile(values, 99), 99)
        self.assertEqual(lt.percentile(values, 100), 100)

    def test_rounds_the_rank_up(self):
        self.assertEqual(lt.percentile([10, 20, 30, 40], 50), 20)   # rank 2
        self.assertEqual(lt.percentile([10, 20, 30, 40], 51), 30)   # rank 3
        self.assertEqual(lt.percentile([10, 20, 30, 40], 1), 10)

    def test_single_value_and_empty(self):
        self.assertEqual(lt.percentile([7], 99), 7)
        self.assertIsNone(lt.percentile([], 50))

    def test_rejects_p_out_of_range(self):
        for p in (0, -1, 100.5):
            with self.assertRaises(ValueError):
                lt.percentile([1, 2, 3], p)


class SummarizeTests(unittest.TestCase):
    def test_converts_seconds_to_milliseconds_and_sorts(self):
        s = lt.summarize_latencies([0.004, 0.001, 0.003, 0.002])
        self.assertEqual(s["count"], 4)
        self.assertEqual(s["p50"], 2.0)
        self.assertEqual(s["max"], 4.0)
        self.assertEqual(s["mean"], 2.5)

    def test_tail_percentiles_see_the_slow_requests(self):
        s = lt.summarize_latencies([0.001] * 98 + [0.5, 1.0])
        self.assertEqual(s["p50"], 1.0)
        self.assertEqual(s["p95"], 1.0)
        self.assertEqual(s["p99"], 500.0)
        self.assertEqual(s["max"], 1000.0)

    def test_empty(self):
        self.assertEqual(lt.summarize_latencies([])["p50"], None)
        self.assertEqual(lt.summarize_latencies([])["count"], 0)


class MergeTests(unittest.TestCase):
    def test_adds_counts_and_joins_latencies(self):
        a = result(fresh=[1, 2], repeat=[3], statuses={201: 2, 200: 1}, keys=2, repeats=1, first=10.0, last=20.0)
        b = result(fresh=[4], statuses={201: 1, 422: 1}, no_answer={"timeout": 1}, keys=1, unknown=1,
                   mismatches=2, first=9.0, last=25.0)
        m = lt.merge_results([a, b])
        self.assertEqual(m["latencies"]["fresh"], [1, 2, 4])
        self.assertEqual(m["latencies"]["repeat"], [3])
        self.assertEqual(m["statuses"], Counter({201: 3, 200: 1, 422: 1}))
        self.assertEqual(m["no_answer"], Counter({"timeout": 1}))
        self.assertEqual((m["distinct_success_keys"], m["unknown_keys"], m["repeats_sent"], m["replay_mismatches"]),
                         (3, 1, 1, 2))
        self.assertEqual((m["first_start"], m["last_end"]), (9.0, 25.0))
        self.assertEqual(lt.window_seconds(m), 16.0)

    def test_merging_nothing_or_idle_workers(self):
        m = lt.merge_results([result(), result()])
        self.assertIsNone(m["first_start"])
        self.assertEqual(lt.window_seconds(m), 0.0)
        self.assertEqual(lt.merge_results([])["distinct_success_keys"], 0)

    def test_does_not_change_its_inputs(self):
        a = result(fresh=[1], statuses={201: 1})
        lt.merge_results([a, a])
        self.assertEqual(a["latencies"]["fresh"], [1])
        self.assertEqual(a["statuses"], Counter({201: 1}))


class RateTests(unittest.TestCase):
    def test_throughput(self):
        self.assertEqual(lt.throughput(1500, 30), 50.0)
        self.assertEqual(lt.throughput(10, 0), 0.0)

    def test_count_status_range(self):
        c = Counter({200: 3, 201: 4, 404: 1, 503: 2})
        self.assertEqual(lt.count_status(c, 200, 299), 7)
        self.assertEqual(lt.count_status(c, 400, 499), 1)
        self.assertEqual(lt.count_status(c, 500, 599), 2)

    def test_split_threads_even_and_uneven(self):
        self.assertEqual(lt.split_threads(16, 4), [4, 4, 4, 4])
        self.assertEqual(lt.split_threads(10, 4), [3, 3, 2, 2])
        self.assertEqual(lt.split_threads(2, 4), [1, 1])
        self.assertEqual(lt.split_threads(5, 0), [5])


class ClientBoundTests(unittest.TestCase):
    def test_cpu_busy(self):
        self.assertEqual(lt.cpu_busy(15.0, 30.0), 0.5)
        self.assertEqual(lt.cpu_busy(1.0, 0), 0.0)

    def test_flags_a_process_near_one_core(self):
        self.assertTrue(lt.client_bound([0.3, 0.85]))
        self.assertTrue(lt.client_bound([0.8]))
        self.assertFalse(lt.client_bound([0.3, 0.79]))
        self.assertFalse(lt.client_bound([]))


class TransferCountTests(unittest.TestCase):
    def test_exact_match_passes(self):
        self.assertTrue(lt.check_transfer_count(100, 150, 50, 0)[0])

    def test_missing_transfer_fails(self):
        self.assertFalse(lt.check_transfer_count(100, 149, 50, 0)[0])

    def test_extra_transfer_fails(self):
        ok, detail = lt.check_transfer_count(100, 151, 50, 0)
        self.assertFalse(ok)
        self.assertIn("51 transfers stored, 50 distinct", detail)

    def test_unknown_outcome_widens_only_the_upper_bound(self):
        self.assertTrue(lt.check_transfer_count(0, 52, 50, 2)[0])
        self.assertTrue(lt.check_transfer_count(0, 50, 50, 2)[0])
        self.assertFalse(lt.check_transfer_count(0, 53, 50, 2)[0])
        self.assertFalse(lt.check_transfer_count(0, 49, 50, 2)[0])


class VacuousCheckTests(unittest.TestCase):
    def test_zero_successes_cannot_pass(self):
        # Every request rejected and nothing stored is 0 == 0, which must not count as a pass.
        ok, detail = lt.check_transfer_count(10, 10, 0, 0)
        self.assertFalse(ok)
        self.assertIn("no request succeeded", detail)

    def test_zero_successes_with_unknown_outcomes_cannot_pass(self):
        self.assertFalse(lt.check_transfer_count(10, 12, 0, 5)[0])


class ReportTests(unittest.TestCase):
    CONFIG = {"concurrency": 8, "duration": 30, "warmup": 10}

    def build(self, name="transfers"):
        merged = lt.merge_results([result(fresh=[0.01, 0.02, 0.03, 0.04], repeat=[0.005], statuses={201: 4, 200: 1},
                                          keys=4, repeats=1, first=100.0, last=102.5)])
        return lt.phase_result(name, merged, [0.4, 0.5], self.CONFIG, 4, True, "4 transfers stored")

    def test_phase_result_numbers(self):
        r = self.build()
        self.assertEqual(r["requests"], 5)
        self.assertEqual(r["throughput_rps"], 2.0)
        self.assertEqual(r["errors"], 0)
        self.assertEqual(r["latency_ms"]["count"], 5)
        self.assertEqual(r["client"]["cpu_busy_max"], 0.5)
        self.assertFalse(r["client"]["possibly_client_bound"])
        self.assertNotIn("latency_ms_repeat", r)

    def test_errors_count_rejections_and_missing_answers(self):
        merged = lt.merge_results([result(fresh=[0.01, 0.01], statuses={201: 1, 422: 1}, no_answer={"timeout": 1},
                                          keys=1, unknown=1, first=0.0, last=1.0)])
        r = lt.phase_result("deposits", merged, [0.9], self.CONFIG, 1, True, "")
        self.assertEqual((r["requests"], r["succeeded"], r["errors"]), (3, 1, 2))
        self.assertTrue(r["client"]["possibly_client_bound"])

    def test_mix_reports_fresh_and_repeat_separately(self):
        r = self.build("mix")
        self.assertEqual(r["latency_ms_repeat"]["count"], 1)
        self.assertEqual(r["latency_ms_fresh"]["count"], 4)
        self.assertEqual(r["repeats_sent"], 1)

    def test_new_writes_per_second_leaves_out_replays(self):
        r = self.build("mix")  # 5 requests answered, 4 of them new, in 2.5 s
        self.assertEqual(r["throughput_rps"], 2.0)
        self.assertEqual(r["new_success_rps"], 1.6)

    def test_table_says_it_is_a_closed_loop_and_shows_new_writes(self):
        table = lt.markdown_table([self.build("mix")], self.CONFIG)
        self.assertIn("New writes/s", table.splitlines()[0])
        self.assertIn("Closed loop", table)
        self.assertIn("replay", table)

    def test_markdown_table_has_a_row_per_workload(self):
        table = lt.markdown_table([self.build("transfers"), self.build("mix")], self.CONFIG)
        lines = table.splitlines()
        self.assertTrue(lines[0].startswith("| Workload"))
        self.assertTrue(lines[2].startswith("| transfers | 2.0 | 1.6 |"))
        self.assertTrue(lines[3].startswith("| mix |"))
        self.assertIn("8 concurrent clients, 30 s per workload after a 10 s warm-up.", table)


class ArgumentTests(unittest.TestCase):
    def test_defaults_and_derived_values(self):
        a = lt.parse_args(["--concurrency", "32"])
        self.assertEqual(a.workloads, ["transfers", "shared", "deposits", "mix"])
        self.assertGreaterEqual(a.processes, 1)
        self.assertLessEqual(a.processes, 4)
        self.assertIsNotNone(a.seed)

    def test_project_guard_refuses_a_project_that_already_has_containers(self):
        class Fake(lt.LoadStack):
            def _run(self, cmd, **kw):
                return "abc123\n"
        with self.assertRaises(lt.InfraError):
            Fake("someone-elses", 1, 2).claim_project()

    def test_project_guard_accepts_an_empty_project(self):
        class Fake(lt.LoadStack):
            def _run(self, cmd, **kw):
                return ""
        stack = Fake("mine", 1, 2)
        stack.claim_project()
        self.assertTrue(stack.owned)

    def test_down_does_nothing_for_a_project_it_did_not_claim(self):
        calls = []

        class Fake(lt.LoadStack):
            def _run(self, cmd, **kw):
                calls.append(cmd)
                return ""
        Fake("someone-elses", 1, 2).down()
        self.assertEqual(calls, [])

    def test_rejects_a_shared_pool_that_is_too_small_or_larger_than_all_accounts(self):
        self.assertEqual(lt.parse_args(["--concurrency", "2", "--accounts-per-client", "10", "--shared-accounts", "20"]).shared_accounts, 20)
        for n in ("1", "21"):
            with self.assertRaises(SystemExit):
                lt.parse_args(["--concurrency", "2", "--accounts-per-client", "10", "--shared-accounts", n])

    def test_rejects_unknown_workload(self):
        with self.assertRaises(SystemExit):
            lt.parse_args(["--workloads", "nope"])


class AccountPoolTests(unittest.TestCase):
    ACCOUNTS = ["a", "b", "c", "d", "e", "f"]

    def test_transfers_give_every_client_its_own_accounts(self):
        pools = lt.account_pools("transfers", self.ACCOUNTS, concurrency=3, per_client=2, shared=2)
        self.assertEqual(pools, [["a", "b"], ["c", "d"], ["e", "f"]])

    def test_shared_gives_every_client_the_same_few_accounts(self):
        pools = lt.account_pools("shared", self.ACCOUNTS, concurrency=3, per_client=2, shared=2)
        self.assertEqual(pools, [["a", "b"]] * 3)


class IntegrityCheckTest(unittest.TestCase):
    def check(self, *answers):
        answers = list(answers)
        return lt.check_integrity(lambda: answers.pop(0), tries=3, sleep=lambda s: None)

    def test_no_answer_is_retried_and_recorded(self):
        ok, _, attempts = self.check((None, None, "HTTP503"), (200, {"ok": True}, None))
        self.assertTrue(ok)
        self.assertEqual(["HTTP503", None], [a["reason"] for a in attempts])

    def test_a_broken_rule_fails_at_once(self):
        ok, _, attempts = self.check((200, {"ok": False}, None), (200, {"ok": True}, None))
        self.assertFalse(ok)
        self.assertEqual(1, len(attempts))

    def test_never_answering_fails(self):
        ok, _, attempts = self.check(*[(None, None, "timeout")] * 3)
        self.assertFalse(ok)
        self.assertEqual(3, len(attempts))


if __name__ == "__main__":
    unittest.main()

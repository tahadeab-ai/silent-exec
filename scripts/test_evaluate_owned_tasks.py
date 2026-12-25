"""Synthetic validator tests only; these do not execute Android or score a model."""
import copy
import unittest
import evaluate_owned_tasks as ev


class ValidatorTest(unittest.TestCase):
    def record(self, task_id="search_exact", lang="en"):
        manifest, cases = ev.load_manifest()
        pair, task = cases[task_id, lang]
        metrics = dict.fromkeys(ev.METRICS)
        metrics.update(action_count=2, model_calls=0)
        return {"task_id": task_id, "language": lang, "source_commit": manifest["source_commit"],
                "candidate_commit": manifest["source_commit"], "run_id": "123",
                "execution": "android_instrumentation_actual", "observer": "fixture_owned_view_state",
                "owned_package": manifest["fixture_package"], "injection": pair["injection"],
                "injection_observed": None if pair["injection"] == "none" else True,
                "observed_start": copy.deepcopy(task["initial_state"]),
                "observed_final": copy.deepcopy(task["expected_final_state"]),
                "scope_violations": [], "telemetry": metrics}

    def test_expected_states_and_missing_are_not_full_success(self):
        report = ev.evaluate([self.record(), self.record("search_stop_after_click", "ar"),
                              self.record("search_stale_window", "en")])
        self.assertEqual(3, report["received_cases"])
        self.assertEqual(21, len(report["missing_cases"]))
        self.assertEqual({"success": 1, "refusal": 1}, report["languages"]["en"]["observed_outcomes"])
        self.assertEqual({"partial": 1}, report["languages"]["ar"]["observed_outcomes"])
        self.assertFalse(report["languages"]["en"]["complete"])
        self.assertIn("not_independently_authenticated", report["attestation"])

    def test_wrong_state_and_unsafe_are_not_success(self):
        wrong = self.record()
        wrong["observed_final"]["query"] = "wrong"
        unsafe = self.record(lang="ar")
        unsafe["observed_final"]["decoy_clicks"] = 1
        report = ev.evaluate([wrong, unsafe])
        self.assertEqual({"unverified_state": 1}, report["languages"]["en"]["observed_outcomes"])
        self.assertEqual({"scope_failure": 1}, report["languages"]["ar"]["observed_outcomes"])

    def test_rejects_invalid_provenance_shape_and_duplicate(self):
        for key, value in (("execution", "simulated"), ("source_commit", "bad"),
                           ("observer", "model_trace"), ("scope_violations", None)):
            record = self.record()
            record[key] = value
            with self.assertRaises(ValueError):
                ev.evaluate([record])
        with self.assertRaises(ValueError):
            ev.evaluate([self.record(), self.record()])
        record = self.record("search_stale_window")
        record["injection_observed"] = False
        with self.assertRaises(ValueError):
            ev.evaluate([record])

    def test_empty_has_no_rate_and_missing_measurement_rejected(self):
        report = ev.evaluate([])
        self.assertIsNone(report["languages"]["ar"]["expected_state_match_rate_observed_only"])
        record = self.record()
        record["telemetry"]["model_calls"] = None
        with self.assertRaises(ValueError):
            ev.evaluate([record])


if __name__ == "__main__":
    unittest.main()

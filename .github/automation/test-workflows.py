"""Regression cases for the CI contract. Run using /usr/bin/python3."""
import copy
import importlib.util
import os
from pathlib import Path
import sys
import subprocess
import unittest

sys.dont_write_bytecode = True
FILE = Path(__file__).with_name("check-workflows.py")
spec = importlib.util.spec_from_file_location("contract", FILE)
contract = importlib.util.module_from_spec(spec)
spec.loader.exec_module(contract)
ROOT = Path(os.environ["WEATHER_CI_FIXTURE_ROOT"]) if "WEATHER_CI_FIXTURE_ROOT" in os.environ else Path(__file__).resolve().parents[2]


class WorkflowContractTest(unittest.TestCase):
    def setUp(self):
        self.ci = contract.workflow(ROOT, "android.yml")
        self.merge = contract.workflow(ROOT, "trusted-pr-merge.yml")

    def test_current_contract(self):
        contract.check_ci(self.ci)
        contract.check_merge(self.merge)

    def test_no_test_job_can_receive_a_deployment_or_write_token(self):
        for config in ({"environment": "release"}, {"permissions": {"contents": "write"}},
                       {"env": {"KEY": "${{ secrets.TEST_SECRET }}"}}):
            with self.subTest(config=config):
                candidate = copy.deepcopy(self.ci)
                candidate["jobs"]["extra"] = config
                with self.assertRaises(ValueError):
                    contract.check_ci(candidate)

    def test_instrumentation_is_required(self):
        self.ci["jobs"]["instrumented"]["continue-on-error"] = True
        with self.assertRaises(ValueError):
            contract.check_ci(self.ci)

    def test_mandatory_unit_test_command_cannot_be_replaced(self):
        step = next(step for step in self.ci["jobs"]["build"]["steps"] if step.get("name") == "Run unit tests")
        step["run"] = "true"
        with self.assertRaises(ValueError):
            contract.check_ci(self.ci)

    def test_ci_request_inputs_fail_closed(self):
        run = self.ci["jobs"]["request"]["steps"][0]["run"]
        head = "a" * 40
        base = "b" * 40
        for event, ref, number, candidate, expected, actual, status in (
            ("pull_request", "refs/pull/2/merge", "", "", "", head, 0),
            ("workflow_dispatch", "refs/heads/main", "2", head, "", head, 0),
            ("workflow_dispatch", "refs/heads/main", "", "", base, base, 0),
            ("workflow_dispatch", "refs/heads/main", "", "", head, base, 1),
            ("workflow_dispatch", "refs/heads/feature", "2", head, "", head, 1),
            ("workflow_dispatch", "refs/heads/main", "2", head, base, head, 1),
            ("pull_request", "refs/pull/2/merge", "2", head, "", head, 1),
            ("pull_request", "refs/pull/2/merge", "", "", "", "bad", 1),
        ):
            with self.subTest(event=event, ref=ref, number=number, expected=expected, actual=actual):
                env = dict(os.environ, GITHUB_EVENT_NAME=event, GITHUB_REF=ref, GITHUB_SHA=actual,
                           TESTED_SHA=actual, CANDIDATE_PR=number, CANDIDATE_SHA=candidate, EXPECTED_MAIN_SHA=expected)
                result = subprocess.run(["bash", "-c", run], env=env, capture_output=True)
                self.assertEqual(status, result.returncode, result.stderr)

    def test_candidate_cannot_install_its_own_trusted_contract(self):
        check = self.ci["jobs"]["policy"]["steps"][-1]
        check["env"]["CONTRACT_ROOT"] = "candidate"
        with self.assertRaises(ValueError):
            contract.check_ci(self.ci)

    def test_merge_uses_main_and_serializes(self):
        self.merge["jobs"]["merge"]["steps"][0]["with"]["ref"] = "feature"
        with self.assertRaises(ValueError):
            contract.check_merge(self.merge)
        self.merge["jobs"]["merge"]["steps"][0]["with"]["ref"] = "${{ github.sha }}"
        self.merge["jobs"]["merge"]["concurrency"]["cancel-in-progress"] = True
        with self.assertRaises(ValueError):
            contract.check_merge(self.merge)

    def test_release_requires_checked_artifact(self):
        spec = contract.workflow(ROOT, "release.yml")
        contract.check_release(spec)
        job = spec["jobs"]["release"]
        job.pop("environment", None)
        job["steps"] = [step for step in job["steps"] if step.get("name") != "Verify signed Debug APK"]
        with self.assertRaises(ValueError):
            contract.check_release(spec)

    def test_debug_publisher_cannot_use_secrets_or_an_environment(self):
        for config in ({"environment": "release"}, {"env": {"KEY": "${{ secrets.TEST_SECRET }}"}}):
            spec = contract.workflow(ROOT, "release.yml")
            spec["jobs"]["release"].update(config)
            with self.assertRaises(ValueError):
                contract.check_release(spec)

    def test_release_cannot_skip_instrumentation(self):
        self.ci["jobs"]["release"]["needs"].remove("instrumented")
        with self.assertRaises(ValueError):
            contract.check_ci(self.ci)


if __name__ == "__main__":
    unittest.main()

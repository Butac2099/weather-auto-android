"""Regression cases for the CI contract. Run using /usr/bin/python3."""
import copy
import importlib.util
import os
from pathlib import Path
import sys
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
                       {"env": {"KEY": "${{ secrets.WEATHER_AUTO_KEYSTORE_BASE64 }}"}}):
            with self.subTest(config=config):
                candidate = copy.deepcopy(self.ci)
                candidate["jobs"]["extra"] = config
                with self.assertRaises(ValueError):
                    contract.check_ci(candidate)

    def test_instrumentation_is_required(self):
        self.ci["jobs"]["instrumented"]["continue-on-error"] = True
        with self.assertRaises(ValueError):
            contract.check_ci(self.ci)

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

    def test_release_cannot_skip_instrumentation(self):
        self.ci["jobs"]["release"]["needs"].remove("instrumented")
        with self.assertRaises(ValueError):
            contract.check_ci(self.ci)


if __name__ == "__main__":
    unittest.main()

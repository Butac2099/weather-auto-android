"""Check candidate workflow invariants as data, using the contract from main."""
import argparse
from pathlib import Path
import re

import yaml


def require(condition, message):
    if not condition:
        raise ValueError(message)


def workflow(root, name):
    path = root / ".github" / "workflows" / name
    require(path.is_file() and path.resolve() == root.resolve() / ".github" / "workflows" / name,
            f"{name}: workflow missing or outside candidate checkout")
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def triggers(doc):
    return doc.get("on", doc.get(True, {}))


def required_steps(job, names, *, conditional=()):
    require(not job.get("continue-on-error"), f"{job.get('name')}: errors are ignored")
    steps = job.get("steps", [])
    for name in names:
        matching = [step for step in steps if step.get("name") == name]
        require(len(matching) == 1, f"Missing or duplicate required step: {name}")
        require(not matching[0].get("continue-on-error"), f"Errors suppressed: {name}")
        require(not matching[0].get("if") or name in conditional, f"Required step made conditional: {name}")


def checkout_is_pinned(step):
    return re.fullmatch(r"actions/checkout@[a-f0-9]{40}", step.get("uses", "")) is not None


def check_ci(ci):
    require(set(triggers(ci)) >= {"pull_request", "workflow_dispatch", "push"}, "Android CI events removed")
    require(ci.get("permissions") == {"contents": "read"}, "CI token must be read-only by default")
    require(ci.get("env", {}).get("TESTED_SHA") ==
            "${{ inputs.candidate_sha || github.event.pull_request.head.sha || github.sha }}",
            "Android CI must target the exact checked SHA")
    jobs = ci["jobs"]
    steps = {
        "request": ("Verify CI inputs",),
        "policy": ("Check out candidate configuration", "Check out trusted CI contract", "Verify candidate CI contract"),
        "build": ("Check out tested commit", "Verify tested commit", "Test automation policies", "Build APK",
                  "Verify APK compatibility", "Verify manifest and security", "Verify dependency resolution",
                  "Run unit tests", "Run Android Lint"),
        "instrumented": ("Check out tested commit", "Verify tested commit", "Run Android instrumented tests"),
    }
    for job_id, job in jobs.items():
        if job_id == "release":
            continue
        require(job.get("permissions", ci["permissions"]) in ({}, {"contents": "read"}),
                f"Excess token permissions: {job_id}")
        require(not any(key in job for key in ("environment", "secrets", "uses")),
                f"Candidate job requested a deployment or reusable workflow: {job_id}")
        require(not re.search(r"\bsecrets\s*[.\[]", repr(job)), f"Secrets referenced by {job_id}")
    for job_id, names in steps.items():
        job = jobs[job_id]
        require("if" not in job, f"Required job made conditional: {job_id}")
        required_steps(job, names, conditional=("Check out trusted CI contract",))
        if job_id in ("build", "instrumented"):
            require(set(job.get("needs", [])) >= {"request", "policy"}, f"Missing policy gate: {job_id}")
            checkout = next(step for step in job["steps"] if step.get("name") == "Check out tested commit")
            require(checkout_is_pinned(checkout) and
                    checkout.get("with") == {"ref": "${{ env.TESTED_SHA }}", "persist-credentials": False},
                    f"Candidate checkout changed in {job_id}")
    build_commands = {
        "Test automation policies": "node --test .github/automation/*.test.cjs",
        "Build APK": ".github/automation/run-gradle.sh assembleDebug",
        "Verify APK compatibility": ".github/automation/verify-apk.sh app/build/outputs/apk/debug/app-debug.apk dev.weatherauto.app.debug",
        "Verify manifest and security": "python3 .github/automation/check-project.py",
        "Run unit tests": "./gradlew testDebugUnitTest",
        "Run Android Lint": "./gradlew lintDebug",
    }
    for step in jobs["build"]["steps"]:
        if step.get("name") in build_commands:
            require(step.get("run") == build_commands[step["name"]],
                    f"Required Android command changed: {step['name']}")
    instrumented = next(step for step in jobs["instrumented"]["steps"] if step.get("name") == "Run Android instrumented tests")
    require(re.fullmatch(r"reactivecircus/android-emulator-runner@[a-f0-9]{40}", instrumented.get("uses", "")),
            "Instrumented tests require a pinned emulator runner")
    emulator = instrumented.get("with", {})
    require(emulator.get("target") == "google_apis_ps16k" and
            "./gradlew --no-daemon :app:connectedDebugAndroidTest &&" in emulator.get("script", ""),
            "Required 16 KiB instrumented tests were changed")
    policy = jobs["policy"]
    trusted = next(step for step in policy["steps"] if step.get("name") == "Check out trusted CI contract")
    require(checkout_is_pinned(trusted) and trusted.get("if") == "inputs.candidate_pr != ''" and
            trusted.get("with") == {"ref": "${{ github.sha }}", "path": "policy",
                                    "persist-credentials": False, "sparse-checkout": ".github/automation"},
            "Candidate CI must load the contract from main on trusted runs")
    check = next(step for step in policy["steps"] if step.get("name") == "Verify candidate CI contract")
    require(check.get("env", {}).get("CONTRACT_ROOT") == "${{ inputs.candidate_pr && 'policy' || 'candidate' }}" and
            'python3 "$CONTRACT_ROOT/.github/automation/check-workflows.py" candidate' in check.get("run", ""),
            "Candidate policy check was redirected")
    release = jobs["release"]
    require(set(release.get("needs", [])) >= {"build", "instrumented"}, "Release can skip required tests")
    require(release.get("uses") == "./.github/workflows/release.yml" and "secrets" not in release,
            "Release workflow boundary changed")
    rule = release.get("if", "")
    require(all(fragment in rule for fragment in ("github.ref == 'refs/heads/main'",
             "github.event_name != 'pull_request'", "!inputs.candidate_pr", "!inputs.candidate_sha")),
            "Release must be restricted to validated main")


def check_merge(doc):
    require(triggers(doc).get("workflow_run") == {"workflows": ["Android CI"], "types": ["completed"]},
            "Trusted validation must listen for completed Android CI runs")
    require(doc.get("permissions") == {}, "Trusted workflow must opt in to permissions by job")
    jobs = doc["jobs"]
    merge = jobs["merge"]
    require("github.event.workflow_run.event == 'pull_request'" in jobs["validate"].get("if", "") and
            "github.event.workflow_run.event == 'workflow_dispatch'" in merge.get("if", ""),
            "PR events may request validation while only dispatch runs may authorize merge")
    require(merge.get("permissions") == {"actions": "read", "contents": "write", "pull-requests": "read"},
            "Unexpected merge permissions")
    require(merge.get("concurrency") == {"group": "trusted-pr-merge-main", "cancel-in-progress": False},
            "Merges must be serialized")
    for identifier, step_name in (("validate", "Dispatch validation against trusted CI"),
                                  ("merge", "Verify and merge the checked PR")):
        job = jobs[identifier]
        require("refs/heads/main" in job.get("if", ""), f"{identifier}: main ref required")
        required_steps(job, ("Check out trusted main policy", step_name))
        checkout = next(step for step in job["steps"] if step.get("name") == "Check out trusted main policy")
        require(checkout_is_pinned(checkout) and
                checkout.get("with") == {"ref": "${{ github.sha }}", "persist-credentials": False,
                                         "sparse-checkout": ".github/automation"},
                f"{identifier}: must load automation from main")
    dispatch = jobs["verify-main"]
    require(dispatch.get("needs") == "merge" and dispatch.get("permissions") == {"actions": "write"},
            "Post-merge dispatch must depend on merge and have only Actions write permission")
    required_steps(dispatch, ("Dispatch Android CI for the merged commit",))


def check_release(spec):
    require(set(triggers(spec)) == {"workflow_call"}, "Release requires the main CI workflow")
    job = spec["jobs"]["release"]
    require("refs/heads/main" in job.get("if", ""), "Release requires main")
    common = ("Pin the checked commit", "Verify version and publication state")
    publish = "Publish verified APK and checksum"
    if "environment" in job:
        # Keep the protected signing policy until the Debug publisher lands.
        require(job["environment"] == "release", "Unexpected deployment environment")
        actions = ("Build unsigned release", "Sign and verify release APK", publish)
    else:
        require(set(spec["jobs"]) == {"release"} and spec.get("permissions") == {},
                "Unexpected release jobs or default permissions")
        require(job.get("permissions") == {"contents": "write", "actions": "read"}
                and not re.search(r"\bsecrets\s*[.\[]", repr(spec)), "Debug release requires no secrets")
        actions = ("Download checked Debug APK", "Verify signed Debug APK", publish)
        commands = {
            actions[0]: 'gh run download "$GITHUB_RUN_ID" --name "WeatherAuto-debug-$GITHUB_RUN_ID" --dir checked',
            actions[1]: '.github/automation/prepare-debug.sh checked/app-debug.apk "dist/$APK_NAME"',
        }
        order = [step.get("name") for step in job["steps"]]
        for step in job["steps"]:
            name = step.get("name")
            if name in commands:
                require(step.get("run") == commands[name] and step.get("if") == "steps.plan.outputs.skip == 'false'",
                        f"Unexpected command or condition: {name}")
        require([name for name in order if name in common + actions] == list(common + actions),
                "Verify the exact Debug artifact before publication")
    required_steps(job, common + actions, conditional=actions)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("candidate", nargs="?", type=Path, default=Path("."))
    args = parser.parse_args()
    check_ci(workflow(args.candidate, "android.yml"))
    check_merge(workflow(args.candidate, "trusted-pr-merge.yml"))
    spec = workflow(args.candidate, "release.yml")
    check_release(spec)
    print("Candidate workflow contract verified.")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, TypeError, OSError, yaml.YAMLError) as error:
        raise SystemExit(f"Workflow contract rejected: {error}") from error

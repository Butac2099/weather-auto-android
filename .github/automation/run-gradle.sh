#!/usr/bin/env bash
set -euo pipefail

output=$(mktemp)
trap 'rm -f "$output"' EXIT
if ./gradlew "$@" 2>&1 | tee "$output"; then
    exit 0
else
    status=$?
fi
# Retry only transient plugin resolution failures, never tests or compilation.
if [[ "${GITHUB_ACTIONS:-}" == true ]] && grep -Fq "Plugin [id: 'org.jetbrains.kotlin.plugin.compose'" "$output" &&
    grep -Fq "was not found in any of the following sources" "$output"; then
    sleep 5
    if ./gradlew --refresh-dependencies "$@" 2>&1 | tee "$output"; then
        exit 0
    else
        status=$?
    fi
fi

# Surface dependency diagnostics even when Actions log storage is unreachable.
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
    python3 - "$output" <<'PY'
import re
import sys
from pathlib import Path

patterns = ("FAILURE:", "Plugin [", "Could not ", "Could not find", "Could not resolve",
            "HTTP ", "status code", "Searched in", "Searched in the following", "Required by:",
            "Execution failed for task", "e: ", "timed out", "BUILD FAILED", "https://")
lines = Path(sys.argv[1]).read_text(errors="replace").splitlines()
errors = [line.strip() for line in lines if line.lstrip().startswith(patterns)]
message = "\n".join(errors[-22:])[:6500] if errors else "See the Gradle step log for the build failure."
message = re.sub(r"(https?://[^\s?]+)\?[^\s]+", r"\1", message)
message = message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
print(f"::error title=Gradle failure::{message}")
PY
fi
exit "$status"

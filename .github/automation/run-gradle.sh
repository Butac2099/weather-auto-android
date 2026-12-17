#!/usr/bin/env bash
# The trusted main contract pins the Build APK command to this path.
set -euo pipefail
exec ./gradlew "$@"

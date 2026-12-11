#!/usr/bin/env bash
# End-to-end check against the REAL running stack (HTTP API + PostgreSQL).
# Starts the stack if needed, then runs scripts/verify_scenario.py inside the simulator image
# (so the host needs only Docker). The scenario uses a fresh VERIFY-<timestamp>- id prefix, so it does not
# depend on, or interfere with, simulator traffic (SIM-...) or previous runs. Exit code != 0 on any mismatch.
set -euo pipefail
cd "$(dirname "$0")/.."
export MSYS_NO_PATHCONV=1   # Git Bash on Windows: do not rewrite /app/... container paths
docker compose up -d --build --wait db app
docker compose build -q simulator
docker compose run --rm --no-deps -e TARGET_URL=http://app:8080 simulator python /app/verify_scenario.py "$@"

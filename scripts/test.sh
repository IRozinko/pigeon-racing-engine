#!/usr/bin/env bash
# Runs all unit + integration tests inside Docker (Java 21, Maven Wrapper, throwaway PostgreSQL on tmpfs).
# Needs only Docker. Uses its own compose project, so it never touches the main application's data.
set -euo pipefail
cd "$(dirname "$0")/.."
PROJECT=${TEST_PROJECT:-pigeon-racing-tests}
cleanup() { docker compose -p "$PROJECT" -f compose.test.yaml down --remove-orphans >/dev/null 2>&1 || true; }
trap cleanup EXIT
docker compose -p "$PROJECT" -f compose.test.yaml build tests
docker compose -p "$PROJECT" -f compose.test.yaml run --rm tests

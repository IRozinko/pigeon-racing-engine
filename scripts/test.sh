#!/usr/bin/env bash
# Runs all unit + integration tests inside Docker (Java 21, Maven Wrapper, throwaway PostgreSQL on tmpfs).
# Needs only Docker. Every run uses its own compose project (override with TEST_PROJECT=...), so parallel runs
# do not share containers, and the main application's data is never touched. Cleanup removes only this
# run's containers and image (the Docker build cache stays, so the next build is fast).
set -euo pipefail
cd "$(dirname "$0")/.."
PROJECT=${TEST_PROJECT:-pigeon-racing-tests-$(date +%s)-$$}
cleanup() { docker compose -p "$PROJECT" -f compose.test.yaml down -v --rmi local --remove-orphans >/dev/null 2>&1 || true; }
trap cleanup EXIT
echo "test project: $PROJECT"
docker compose -p "$PROJECT" -f compose.test.yaml build tests
docker compose -p "$PROJECT" -f compose.test.yaml run --rm tests

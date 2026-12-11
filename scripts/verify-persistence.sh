#!/usr/bin/env bash
# Proves that data survives an ordinary `docker compose down` + `up`.
# Uses an ISOLATED compose project per run (own containers, own volume, random free host port) and removes only
# that project's resources at the end. Your main `pigeon-racing` project and its data are not touched, and
# concurrent runs do not interfere (override the project name with PERSIST_PROJECT=...).
set -euo pipefail
cd "$(dirname "$0")/.."
export COMPOSE_PROJECT_NAME=${PERSIST_PROJECT:-pigeon-racing-persistence-$(date +%s)-$$}
export APP_PORT= SIM_ENABLED=false   # empty APP_PORT -> random host port; the client talks in-network anyway
echo "persistence project: $COMPOSE_PROJECT_NAME"
trap 'docker compose down -v --rmi local --remove-orphans >/dev/null 2>&1 || true' EXIT

client() { docker compose run --rm --no-deps -e TARGET_URL=http://app:8080 simulator python -c "$1"; }

PY_COMMON='
import json, os, urllib.request
U = os.environ["TARGET_URL"]
def post(e):
    r = urllib.request.urlopen(urllib.request.Request(U + "/events", json.dumps(e).encode(), {"Content-Type": "application/json"}))
    return r.status
def results(rid):
    return json.load(urllib.request.urlopen(U + "/races/" + rid + "/results"))
'
echo "== start isolated stack"
docker compose up -d --build --wait db app
client "$PY_COMMON
post({'type':'race','race_id':'PERSIST-R1','release_at':'2026-06-01T06:00:00Z','entries':[{'ring':'PERSIST-A','loft_id':'PERSIST-L1'}],'distances_m':{'PERSIST-L1':60000}})
post({'type':'arrival','timer_id':'PERSIST-T1','seq':1,'race_id':'PERSIST-R1','ring':'PERSIST-A','clock':'2026-06-01T06:20:00Z'})
print('before down:', results('PERSIST-R1'))"

echo "== docker compose down (volume kept) and up again"
docker compose down
docker compose up -d --wait db app

client "$PY_COMMON
r = results('PERSIST-R1')
print('after up:   ', r)
assert r == [{'ring':'PERSIST-A','speed_m_per_min':3000.0}], r
print('PERSISTENCE OK')"

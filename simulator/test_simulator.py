"""Delivery-failure and exit-code tests for simulator.py (standard library unittest only).

Run from the repository root:  python3 -m unittest discover -s simulator -v

Each test starts a tiny HTTP stub on 127.0.0.1:0. The stub's answers are scripted per test, so
the expected outcome is fixed by the test itself, not computed by the simulator.
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True   # do not leave simulator/__pycache__ behind
sys.path.insert(0, HERE)
import simulator  # noqa: E402

SIMULATOR = os.path.join(HERE, "simulator.py")


class Stub:
    """HTTP stub. `post_statuses` is consumed one status per POST (the last one repeats).
    GET /health -> 200. GET /races/... -> 404 until the first POST, then `results` (200) if set."""

    def __init__(self, post_statuses: list[int], results: list[dict] | None = None):
        self.post_statuses = list(post_statuses)
        self.results = results
        self.posts = 0
        self.lock = threading.Lock()
        stub = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):  # keep test output quiet
                pass

            def reply(self, status: int, body: bytes = b"") -> None:
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                if self.path == "/health":
                    self.reply(200, b'{"status":"UP"}')
                elif self.path.startswith("/races/"):
                    with stub.lock:
                        posted = stub.posts > 0
                    if posted and stub.results is not None:
                        self.reply(200, json.dumps(stub.results).encode())
                    else:
                        self.reply(404, b'{"error":"race not found"}')
                else:
                    self.reply(404)

            def do_POST(self):
                self.rfile.read(int(self.headers.get("Content-Length", 0)))
                with stub.lock:
                    i = stub.posts
                    stub.posts += 1
                status = stub.post_statuses[min(i, len(stub.post_statuses) - 1)]
                self.reply(status, json.dumps({"status": status, "detail": "x" * 1000}).encode())

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_address[1]}"
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self) -> "Stub":
        self.thread.start()
        return self

    def __exit__(self, *exc) -> None:
        self.server.shutdown()
        self.server.server_close()


EVENT = {"type": "clock_check", "timer_id": "SIM-S42-T-L01", "seq": 1,
         "clock": "2026-05-02T06:00:00.000Z", "true_time": "2026-05-02T06:00:00.000Z"}


class SendEventTest(unittest.TestCase):
    def setUp(self):
        self._backoff = simulator.Client.BACKOFF_BASE
        simulator.Client.BACKOFF_BASE = 0.01   # keep transient retries fast

    def tearDown(self):
        simulator.Client.BACKOFF_BASE = self._backoff

    def test_202_is_accepted(self):
        with Stub([202]) as stub:
            accepted, status, _ = simulator.Client(stub.url).send_event(EVENT)
        self.assertEqual((accepted, status, stub.posts), (True, 202, 1))

    def test_409_is_permanent_and_not_retried(self):
        with Stub([409]) as stub:
            accepted, status, _ = simulator.Client(stub.url).send_event(EVENT)
        self.assertEqual((accepted, status, stub.posts), (False, 409, 1))

    def test_400_is_permanent_and_not_retried(self):
        with Stub([400]) as stub:
            accepted, status, _ = simulator.Client(stub.url).send_event(EVENT)
        self.assertEqual((accepted, status, stub.posts), (False, 400, 1))

    def test_503_then_201_is_retried_and_accepted(self):
        with Stub([503, 201]) as stub:
            accepted, status, _ = simulator.Client(stub.url).send_event(EVENT)
        self.assertEqual((accepted, status, stub.posts), (True, 201, 2))


def run_simulator(url: str, **extra: str) -> subprocess.CompletedProcess:
    env = dict(os.environ, TARGET_URL=url, SIM_SEED="42", SIM_MAX_RACES="1",
               SIM_EVENT_DELAY_SECONDS="0", SIM_RACE_PAUSE_SECONDS="0", SIM_DRY_RUN="false",
               SIM_ENABLED="true", PYTHONDONTWRITEBYTECODE="1")
    env.update(extra)
    return subprocess.run([sys.executable, SIMULATOR], env=env, capture_output=True, text=True, timeout=60)


class ExitCodeTest(unittest.TestCase):
    def test_disabled_exits_0(self):
        proc = run_simulator("http://127.0.0.1:9", SIM_ENABLED="false")
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)

    def test_every_post_400_exits_3(self):
        with Stub([400]) as stub:
            proc = run_simulator(stub.url)
        out = proc.stdout
        n = len(simulator.Season(42).next_race().deliveries)
        self.assertEqual(proc.returncode, 3, out + proc.stderr)
        # Each event is sent once (no retry of a 4xx), the whole batch is attempted, then it stops.
        self.assertEqual(stub.posts, n)
        self.assertEqual(out.count("DELIVERY FAILED race=SIM-S42-R0001 status=400"), n)
        self.assertIn(f"race SIM-S42-R0001 FAILED: {n} permanent delivery errors", out)
        self.assertNotIn(" check OK", out)
        self.assertTrue(out.rstrip().splitlines()[-1].endswith("-> exit 3"), out)
        self.assertIn("...(+", out)   # the 1000-char response body is truncated

    def test_wrong_results_exit_2(self):
        # The stub accepts everything but always answers with an empty result list.
        # Race 1 has entries with recorded arrivals, so the oracle cannot expect [].
        self.assertTrue(simulator.Season(42).next_race().expected)
        with Stub([201], results=[]) as stub:
            proc = run_simulator(stub.url)
        out = proc.stdout
        self.assertEqual(proc.returncode, 2, out + proc.stderr)
        self.assertIn("race SIM-S42-R0001 check MISMATCH", out)
        self.assertEqual(out.rstrip().splitlines()[-1].split(" ", 1)[1],
                         "simulator finished: races=1 ok=0 mismatch=1 -> exit 2")

    def test_correct_results_exit_0(self):
        # Serves the simulator's own expectation for race 1: this checks the exit-code plumbing,
        # not the oracle (the oracle is checked against the real app in live runs).
        race = simulator.Season(42).next_race()
        rows = [{"ring": r, "speed_m_per_min": float(s)} for r, s in race.expected]
        with Stub([201, 200, 202], results=rows) as stub:
            proc = run_simulator(stub.url)
        out = proc.stdout
        self.assertEqual(proc.returncode, 0, out + proc.stderr)
        self.assertEqual(out.rstrip().splitlines()[-1].split(" ", 1)[1],
                         "simulator finished: races=1 ok=1 mismatch=0 -> exit 0")


if __name__ == "__main__":
    unittest.main()

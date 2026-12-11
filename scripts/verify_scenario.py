#!/usr/bin/env python3
"""Independent end-to-end verification of the race results protocol.

Every expected result below is computed BY HAND from TASK.md and the documented
policies in docs/REQUIREMENTS.md; the arithmetic is written next to each value.
Nothing here imports or mirrors the production code.

Usage:
    TARGET_URL=http://localhost:8080 python3 scripts/verify_scenario.py
    python3 scripts/verify_scenario.py --self-test   # no server needed

The --self-test flag re-derives every expected array with an independent,
deliberately naive reference model (Decimal arithmetic) and checks that it agrees
with the hand-written tables, so a typo in the hand arithmetic is caught offline.

Python 3.12 standard library only.
"""

from __future__ import annotations

import json
import os
import random
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime
from decimal import ROUND_HALF_EVEN, ROUND_HALF_UP, Decimal

TARGET_URL = os.environ.get("TARGET_URL", "http://localhost:8080").rstrip("/")
SEED = 20261211
DUPLICATE_RATIO = 0.30
HEALTH_TIMEOUT_S = 120


# --------------------------------------------------------------------------- #
# Event builders                                                              #
# --------------------------------------------------------------------------- #

def race(race_id, release_at, entries, distances):
    return {
        "type": "race",
        "race_id": race_id,
        "release_at": release_at,
        "entries": [{"ring": r, "loft_id": l} for r, l in entries],
        "distances_m": dict(distances),
    }


def arrival(timer_id, seq, race_id, ring, clock):
    return {"type": "arrival", "timer_id": timer_id, "seq": seq,
            "race_id": race_id, "ring": ring, "clock": clock}


def power_on(timer_id, seq, clock):
    return {"type": "power_on", "timer_id": timer_id, "seq": seq, "clock": clock}


def clock_check(timer_id, seq, clock, true_time):
    return {"type": "clock_check", "timer_id": timer_id, "seq": seq,
            "clock": clock, "true_time": true_time}


def ring_replaced(old, new):
    return {"type": "ring_replaced", "old_ring": old, "new_ring": new}


class Scenario:
    def __init__(self, name, events, expected, tail=None):
        self.name = name
        self.events = events          # shuffled on delivery
        self.tail = tail or []        # delivered after the shuffled body, in order
        self.expected = expected      # {race_id: [(ring, "speed")]}


# --------------------------------------------------------------------------- #
# Scenarios. `p` is the id prefix (e.g. "VERIFY-1765400000-").                 #
# --------------------------------------------------------------------------- #

def s1_basic(p):
    # release 2026-06-01T06:00:00Z
    rid, t = p + "S1", p + "T1"
    A, B, C = p + "R-0001", p + "R-0002", p + "R-0003"
    events = [
        race(rid, "2026-06-01T06:00:00Z",
             [(A, p + "L-A"), (B, p + "L-B"), (C, p + "L-C")],
             {p + "L-A": 50000, p + "L-B": 246913, p + "L-C": 120000}),
        # epoch 0 (no power_on ever) -> offset 0, clock == true time
        arrival(t, 1, rid, A, "2026-06-01T06:16:40Z"),    # 1000 s, first to arrive
        arrival(t, 2, rid, C, "2026-06-01T06:33:20.5Z"),  # 2000.5 s (subsecond)
        arrival(t, 3, rid, B, "2026-06-01T09:20:00Z"),    # 12000 s
    ]
    expected = {rid: [
        # C: 120000 m in 2000.5 s -> 7200000/2000.5 = 3599.100224... -> 3599.10
        #    (arrived after A but is faster: ranking is by speed, not arrival time)
        (C, "3599.10"),
        # A: 50000 m in 1000 s -> 50000*60/1000 = 3000.00
        (A, "3000.00"),
        # B: 246913 m in 12000 s -> 14814780/12000 = 1234.565 exactly
        #    HALF_UP -> 1234.57 (HALF_EVEN / binary float would give 1234.56)
        (B, "1234.57"),
    ]}
    return Scenario("s1_basic", events, expected)


def s2_repeats_noise(p):
    # release 2026-06-02T06:00:00Z
    rid, t = p + "S2", p + "T2"
    D, E, U = p + "R-0101", p + "R-0102", p + "R-0199"
    events = [
        race(rid, "2026-06-02T06:00:00Z",
             [(D, p + "L-D"), (E, p + "L-E")],
             {p + "L-D": 60000, p + "L-E": 45000}),
        arrival(t, 1, rid, D, "2026-06-02T05:50:00Z"),  # before release -> ignored
        arrival(t, 2, rid, D, "2026-06-02T06:00:00Z"),  # exactly at release -> ignored
        arrival(t, 3, rid, U, "2026-06-02T06:05:00Z"),  # unregistered ring -> ignored
        arrival(t, 4, p + "S2X", D, "2026-06-02T06:10:00Z"),  # other race_id -> ignored
        arrival(t, 5, rid, E, "2026-06-02T06:12:30Z"),  # 750 s
        arrival(t, 6, rid, D, "2026-06-02T06:20:00Z"),  # 1200 s, D's first valid entry
        arrival(t, 7, rid, D, "2026-06-02T06:25:00Z"),  # repeat entry -> ignored
    ]
    expected = {rid: [
        # E: 45000 m in 750 s -> 45000*60/750 = 3600.00
        (E, "3600.00"),
        # D: 60000 m in 1200 s -> 60000*60/1200 = 3000.00
        #    (06:10 arrival belongs to S2X -> would have been 6000.00; must not count)
        (D, "3000.00"),
    ]}
    return Scenario("s2_repeats_noise", events, expected)


def s3_clock(p):
    # release 2026-06-03T06:00:00Z
    rid = p + "S3"
    ta, tb, tc = p + "TA", p + "TB", p + "TC"
    L, F, G = p + "R-0206", p + "R-0201", p + "R-0202"
    H, J, K = p + "R-0203", p + "R-0204", p + "R-0205"
    events = [
        race(rid, "2026-06-03T06:00:00Z",
             [(F, p + "L-F"), (G, p + "L-G"), (H, p + "L-H"),
              (J, p + "L-J"), (K, p + "L-K"), (L, p + "L-L")],
             {p + "L-F": 72000, p + "L-G": 50000, p + "L-H": 96000,
              p + "L-J": 90000, p + "L-K": 30000, p + "L-L": 81000}),

        # --- timer TA: epoch 0 then one reset with a LATER clock_check ---
        # seq1 epoch 0, offset 0: L true 06:45:00 -> 2700 s
        arrival(ta, 1, rid, L, "2026-06-03T06:45:00Z"),
        power_on(ta, 2, "2000-01-01T00:00:00Z"),
        # seq3 before the check, same epoch -> corrected with the seq4 offset
        arrival(ta, 3, rid, F, "2000-01-01T01:20:00Z"),
        # offset = 2026-06-03T07:00 - 2000-01-01T02:00, i.e. clock 2000-01-01T00:00 == 2026-06-03T05:00
        # F: 01:20 -> 06:20 true -> 1200 s
        clock_check(ta, 4, "2000-01-01T02:00:00Z", "2026-06-03T07:00:00Z"),

        # --- timer TB: negative offset (clock 2 h ahead after reset) ---
        power_on(tb, 1, "2026-06-03T08:00:00Z"),
        # raw 07:30 is after release, corrected 05:30 is before release -> ignored
        arrival(tb, 2, rid, G, "2026-06-03T07:30:00Z"),
        # raw 08:25 -> corrected 06:25 -> 1500 s
        arrival(tb, 3, rid, G, "2026-06-03T08:25:00Z"),
        # offset = 07:00 - 09:00 = -2 h
        clock_check(tb, 4, "2026-06-03T09:00:00Z", "2026-06-03T07:00:00Z"),

        # --- timer TC: three epochs; offsets must not leak between them ---
        power_on(tc, 1, "2000-01-01T00:00:00Z"),                         # epoch 1
        # epoch 1: clock 00:00 == true 05:00
        clock_check(tc, 2, "2000-01-01T00:10:00Z", "2026-06-03T05:10:00Z"),
        arrival(tc, 3, rid, H, "2000-01-01T01:40:00Z"),  # -> 06:40 true -> 2400 s
        power_on(tc, 4, "2000-01-01T00:00:00Z"),                         # epoch 2
        # epoch 2 has no clock_check -> unresolved -> J withheld.
        # (epoch-1 leak would give 06:30 -> 3000.00; epoch-3 leak would give 07:30 -> 1000.00)
        arrival(tc, 5, rid, J, "2000-01-01T01:30:00Z"),
        power_on(tc, 6, "2000-01-01T00:00:00Z"),                         # epoch 3
        # seq7 precedes its epoch's check -> uses it: clock 00:00 == true 06:00
        # K: 00:20 -> 06:20 true -> 1200 s (epoch-1 leak would give 05:20 -> pre-release)
        arrival(tc, 7, rid, K, "2000-01-01T00:20:00Z"),
        clock_check(tc, 8, "2000-01-01T01:00:00Z", "2026-06-03T07:00:00Z"),
    ]
    expected = {rid: [
        # F: 72000 m in 1200 s -> 72000*60/1200 = 3600.00
        (F, "3600.00"),
        # H: 96000 m in 2400 s -> 96000*60/2400 = 2400.00
        (H, "2400.00"),
        # G: 50000 m in 1500 s -> 50000*60/1500 = 2000.00
        (G, "2000.00"),
        # L: 81000 m in 2700 s -> 81000*60/2700 = 1800.00
        (L, "1800.00"),
        # K: 30000 m in 1200 s -> 30000*60/1200 = 1500.00
        (K, "1500.00"),
        # J: absent (only arrival is in an epoch without clock_check)
    ]}
    return Scenario("s3_clock", events, expected)


def s4_ring_identity(p):
    # release 2026-06-04T06:00:00Z
    rid, t = p + "S4", p + "T4"
    A, B, C = p + "R-0301", p + "R-0302", p + "R-0303"
    X, Y = p + "R-0311", p + "R-0312"
    events = [
        race(rid, "2026-06-04T06:00:00Z",
             [(A, p + "L-A"), (Y, p + "L-Y")],
             {p + "L-A": 40000, p + "L-Y": 30000}),
        arrival(t, 1, rid, C, "2026-06-04T06:10:00Z"),  # bird A under ring C, 600 s
        arrival(t, 2, rid, X, "2026-06-04T06:20:00Z"),  # bird Y under old ring X, 1200 s
        arrival(t, 3, rid, B, "2026-06-04T06:30:00Z"),  # bird A again under B -> repeat, ignored
    ]
    # Replacements arrive after all arrivals, chain in reverse order, one duplicate.
    tail = [
        ring_replaced(B, C),
        ring_replaced(X, Y),
        ring_replaced(A, B),
        ring_replaced(B, C),
    ]
    expected = {rid: [
        # A (A->B->C, arrival under C): 40000 m in 600 s -> 40000*60/600 = 4000.00
        (A, "4000.00"),
        # Y (X->Y, arrival under old ring X): 30000 m in 1200 s -> 30000*60/1200 = 1500.00
        (Y, "1500.00"),
    ]}
    return Scenario("s4_ring_identity", events, expected, tail)


def s5_tie(p):
    # release 2026-06-05T06:00:00Z
    rid, t = p + "S5", p + "T5"
    R399, R401, R402, R404 = p + "R-0399", p + "R-0401", p + "R-0402", p + "R-0404"
    events = [
        race(rid, "2026-06-05T06:00:00Z",
             [(R402, p + "L-1"), (R401, p + "L-2"), (R404, p + "L-3"), (R399, p + "L-4")],
             {p + "L-1": 60000, p + "L-2": 30000, p + "L-3": 60000, p + "L-4": 60000}),
        arrival(t, 1, rid, R401, "2026-06-05T06:10:00Z"),      # 600 s
        arrival(t, 2, rid, R404, "2026-06-05T06:19:59.999Z"),  # 1199.999 s
        arrival(t, 3, rid, R402, "2026-06-05T06:20:00Z"),      # 1200 s
        arrival(t, 4, rid, R399, "2026-06-05T06:20:00.001Z"),  # 1200.001 s
    ]
    expected = {rid: [
        # R404: 3600000/1199.999 = 3000.0025000... -> 3000.00 (unrounded fastest)
        (R404, "3000.00"),
        # R401: 30000*60/600 = 3000 exactly  } exact tie -> ring ascending
        (R401, "3000.00"),
        # R402: 60000*60/1200 = 3000 exactly  }
        (R402, "3000.00"),
        # R399: 3600000/1200.001 = 2999.9975000... -> 3000.00, but unrounded slowest,
        #       so it is last even though its ring sorts first
        (R399, "3000.00"),
    ]}
    return Scenario("s5_tie", events, expected)


def s6_empty(p):
    # release 2026-06-06T06:00:00Z
    rid, t = p + "S6", p + "T6"
    M, N = p + "R-0501", p + "R-0502"
    events = [
        race(rid, "2026-06-06T06:00:00Z",
             [(M, p + "L-M"), (N, p + "L-N")],
             {p + "L-M": 10000, p + "L-N": 10000}),
        arrival(t, 1, rid, M, "2026-06-06T05:59:59Z"),   # pre-release -> ignored
        power_on(t, 2, "2000-01-01T00:00:00Z"),
        arrival(t, 3, rid, N, "2000-01-01T00:10:00Z"),   # unresolved epoch -> ignored
    ]
    return Scenario("s6_empty", events, {rid: []})


MIXED_BUILDERS = [s1_basic, s2_repeats_noise, s3_clock, s4_ring_identity, s5_tie, s6_empty]


# --------------------------------------------------------------------------- #
# HTTP                                                                        #
# --------------------------------------------------------------------------- #

def http(method, path, body=None, raw=None):
    data = None
    if raw is not None:
        data = raw if isinstance(raw, bytes) else raw.encode()
    elif body is not None:
        data = json.dumps(body).encode()
    req = urllib.request.Request(TARGET_URL + path, data=data, method=method,
                                 headers={"Content-Type": "application/json",
                                          "Accept": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return resp.status, resp.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(errors="replace")


def post_event(ev=None, raw=None):
    return http("POST", "/events", body=ev, raw=raw)[0]


def get_results(race_id):
    return http("GET", "/races/" + urllib.request.quote(race_id, safe="") + "/results")


def wait_for_health():
    deadline = time.time() + HEALTH_TIMEOUT_S
    while time.time() < deadline:
        try:
            if http("GET", "/health")[0] == 200:
                return True
        except (urllib.error.URLError, OSError):
            pass
        time.sleep(2)
    return False


# --------------------------------------------------------------------------- #
# Checking                                                                    #
# --------------------------------------------------------------------------- #

class Report:
    def __init__(self):
        self.passed = 0
        self.failed = 0

    def ok(self, name):
        self.passed += 1
        print("PASS " + name, flush=True)

    def fail(self, name, expected, actual):
        self.failed += 1
        print(f"FAIL {name}: expected={expected} actual={actual}", flush=True)

    def check(self, name, cond, expected, actual):
        (self.ok(name) if cond else self.fail(name, expected, actual))


def normalize_results(text):
    """Validate the body shape; return [(ring, Decimal)] or raise ValueError."""
    body = json.loads(text, parse_float=Decimal)
    if not isinstance(body, list):
        raise ValueError(f"body is not a bare JSON array: {text[:200]}")
    out = []
    for item in body:
        if not isinstance(item, dict) or set(item) != {"ring", "speed_m_per_min"}:
            raise ValueError(f"item must have exactly keys ring, speed_m_per_min: {item}")
        ring, speed = item["ring"], item["speed_m_per_min"]
        if not isinstance(ring, str):
            raise ValueError(f"ring is not a string: {item}")
        if isinstance(speed, bool) or not isinstance(speed, (int, Decimal)):
            raise ValueError(f"speed_m_per_min is not a JSON number: {item}")
        out.append((ring, Decimal(str(speed))))
    return out


def check_results(rep, name, race_id, expected):
    status, text = get_results(race_id)
    if status != 200:
        rep.fail(name, "HTTP 200", f"HTTP {status} {text[:200]}")
        return
    try:
        actual = normalize_results(text)
    except ValueError as e:
        rep.fail(name, "array of {ring, speed_m_per_min}", str(e))
        return
    exp = [(r, Decimal(s)) for r, s in expected]
    same = len(actual) == len(exp) and all(
        ar == er and asp == esp for (ar, asp), (er, esp) in zip(actual, exp))
    fmt = lambda rows: [(r, str(s)) for r, s in rows]
    rep.check(name, same, fmt(exp), fmt(actual))


def delivery_order(events, rng, reverse=False):
    order = list(reversed(events)) if reverse else events[:]
    if not reverse:
        rng.shuffle(order)
    dups = [ev for ev in events if rng.random() < DUPLICATE_RATIO]
    for ev in dups:
        if reverse:
            order.append(ev)
        else:
            order.insert(rng.randint(0, len(order)), ev)
    return order


def deliver(rep, name, scenarios, rng, reverse=False):
    body = [ev for s in scenarios for ev in s.events]
    tail = [ev for s in scenarios for ev in s.tail]
    if reverse:
        order = delivery_order(body + tail, rng, reverse=True)
    else:
        order = delivery_order(body, rng) + tail
    bad = []
    for ev in order:
        st = post_event(ev)
        if not 200 <= st < 300:
            bad.append((st, ev.get("type"), ev.get("timer_id"), ev.get("seq")))
    rep.check(f"{name} delivery ({len(order)} posts, all 2xx)", not bad, "all 2xx", bad[:5])


# --------------------------------------------------------------------------- #
# Scenario 7: protocol behaviour (ordered steps, not shuffled)                #
# --------------------------------------------------------------------------- #

def s7_protocol(rep, p):
    rid, t, R = p + "S7", p + "T7", p + "R-0601"
    rc = race(rid, "2026-06-07T06:00:00Z", [(R, p + "L-P")], {p + "L-P": 54000})
    arr = arrival(t, 1, rid, R, "2026-06-07T06:15:00Z")  # 900 s
    # R: 54000 m in 900 s -> 54000*60/900 = 3600.00
    expected = [(R, "3600.00")]

    def expect(name, st, codes):
        rep.check(f"s7_protocol {name}", st in codes, codes, st)

    two = range(200, 300)
    expect("arrival before its race -> 2xx", post_event(arr), two)
    expect("race -> 2xx", post_event(rc), two)
    expect("identical arrival retry -> 2xx", post_event(arr), two)
    expect("identical race retry -> 2xx", post_event(rc), two)
    conflicting = dict(arr, clock="2026-06-07T06:10:00Z")  # would be 5400.00 if it won
    expect("same (timer_id,seq) different clock -> 409", post_event(conflicting), [409])
    expect("same race_id different release_at -> 409",
           post_event(dict(rc, release_at="2026-06-07T05:00:00Z")), [409])
    expect("malformed JSON -> 400", post_event(raw='{"type": "arrival", "timer_id": '), [400])
    expect("unknown type -> 400",
           post_event({"type": "teleport", "timer_id": t, "seq": 99, "clock": "2026-06-07T06:00:00Z"}),
           [400])
    expect("arrival missing seq -> 400",
           post_event({k: v for k, v in arrival(t, 2, rid, R, "2026-06-07T06:30:00Z").items()
                       if k != "seq"}), [400])
    expect("unparsable clock -> 400",
           post_event(arrival(t, 3, rid, R, "not-a-timestamp")), [400])
    expect("race missing distances_m -> 400",
           post_event({k: v for k, v in race(p + "S7BAD", "2026-06-07T06:00:00Z", [(R, p + "L-P")],
                                             {p + "L-P": 1}).items() if k != "distances_m"}),
           [400])
    expect("ring_replaced missing new_ring -> 400",
           post_event({"type": "ring_replaced", "old_ring": R}), [400])
    expect("ring_replaced old == new -> 400 (REQUIREMENTS policy)",
           post_event(ring_replaced(R, R)), [400])
    check_results(rep, "s7_protocol results unchanged after conflicts/rejections", rid, expected)

    st, _ = get_results(p + "NO-SUCH-RACE")
    rep.check("s6_empty unknown race -> 404", st == 404, 404, st)


# --------------------------------------------------------------------------- #
# Self-test: independent naive reference model (never used for live checks)  #
# --------------------------------------------------------------------------- #

def _ts(s):
    return datetime.fromisoformat(s)


def _secs(a, b):
    d = b - a
    return Decimal(d.days * 86400 + d.seconds) + Decimal(d.microseconds) / Decimal(10**6)


def reference_results(events):
    """Straightforward model of TASK.md + REQUIREMENTS.md, for --self-test only.

    Simplification: a bird with ANY unresolved arrival in the race is withheld
    (sufficient for these scenarios: no bird mixes resolved and unresolved arrivals).
    """
    races, timers, parent = {}, {}, {}

    def find(x):
        parent.setdefault(x, x)
        while parent[x] != x:
            x = parent[x]
        return x

    for ev in events:
        if ev["type"] == "race":
            races[ev["race_id"]] = ev
        elif ev["type"] == "ring_replaced":
            parent[find(ev["old_ring"])] = find(ev["new_ring"])
        else:
            timers.setdefault(ev["timer_id"], {})[ev["seq"]] = ev

    resolved = []  # (race_id, ring, true_time or None)
    for tid, by_seq in timers.items():
        epoch, epochs = 0, []
        for seq in sorted(by_seq):
            ev = by_seq[seq]
            if ev["type"] == "power_on":
                epoch += 1
            epochs.append((seq, epoch, ev))
        for seq, ep, ev in epochs:
            if ev["type"] != "arrival":
                continue
            if ep == 0:
                resolved.append((ev["race_id"], ev["ring"], _ts(ev["clock"])))
                continue
            checks = [(s, c) for s, e, c in epochs if e == ep and c["type"] == "clock_check"]
            before = [c for s, c in checks if s < seq]
            after = [c for s, c in checks if s > seq]
            chk = before[-1] if before else (after[0] if after else None)
            if chk is None:
                resolved.append((ev["race_id"], ev["ring"], None))
            else:
                off = _ts(chk["true_time"]) - _ts(chk["clock"])
                resolved.append((ev["race_id"], ev["ring"], _ts(ev["clock"]) + off))

    out = {}
    for rid, rc in races.items():
        rel = _ts(rc["release_at"])
        rows = []
        for e in rc["entries"]:
            mine = [tt for r_id, ring, tt in resolved
                    if r_id == rid and find(ring) == find(e["ring"])]
            if any(tt is None for tt in mine):
                continue
            after = [tt for tt in mine if tt > rel]
            if not after:
                continue
            exact = Decimal(rc["distances_m"][e["loft_id"]]) * 60 / _secs(rel, min(after))
            rows.append((e["ring"], exact))
        rows.sort(key=lambda x: (-x[1], x[0]))
        out[rid] = [(r, str(s.quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))) for r, s in rows]
    return out


def self_test():
    rep = Report()
    p = "VERIFY-0-"
    for b in MIXED_BUILDERS:
        s = b(p)
        ref = reference_results(s.events + s.tail)
        for rid, exp in s.expected.items():
            rep.check(f"self-test {s.name} hand table == reference model",
                      ref.get(rid) == exp, exp, ref.get(rid))
    # Rounding sanity: the HALF_UP case really is a tie at the 3rd decimal.
    x = Decimal(246913) * 60 / Decimal(12000)
    rep.check("self-test 1234.565 exact", x == Decimal("1234.565"), "1234.565", x)
    rep.check("self-test HALF_UP differs from HALF_EVEN",
              x.quantize(Decimal("0.01"), ROUND_HALF_UP) == Decimal("1234.57")
              and x.quantize(Decimal("0.01"), ROUND_HALF_EVEN) == Decimal("1234.56"),
              "1234.57 vs 1234.56", None)
    # Mixed scenario must also be invariant in the reference model.
    evs = [ev for b in MIXED_BUILDERS for ev in b(p).events + b(p).tail]
    base = reference_results(evs)
    for i in range(3):
        rng = random.Random(SEED + i)
        perm = evs[:]
        rng.shuffle(perm)
        rep.check(f"self-test reference permutation {i}", reference_results(perm) == base, "same", "differs")
    # Shape validator sanity.
    try:
        normalize_results('[{"ring":"x","speed_m_per_min":"1.00"}]')
        rep.fail("self-test validator rejects string speed", "ValueError", "accepted")
    except ValueError:
        rep.ok("self-test validator rejects string speed")
    print(f"{rep.passed} passed, {rep.failed} failed")
    return 1 if rep.failed else 0


# --------------------------------------------------------------------------- #
# Main                                                                        #
# --------------------------------------------------------------------------- #

def main():
    if "--self-test" in sys.argv[1:]:
        return self_test()

    prefix = f"VERIFY-{int(time.time())}-"
    print(f"TARGET_URL={TARGET_URL} SEED={SEED} prefix={prefix}", flush=True)
    rep = Report()
    if not wait_for_health():
        rep.fail("health", f"GET /health -> 200 within {HEALTH_TIMEOUT_S}s", "no 200")
        print(f"{rep.passed} passed, {rep.failed} failed")
        return 1
    rep.ok("health")

    # 1) each named scenario on its own, shuffled with duplicates
    rng = random.Random(SEED)
    for b in MIXED_BUILDERS:
        s = b(prefix)
        deliver(rep, s.name, [s], rng)
        for rid, exp in s.expected.items():
            check_results(rep, f"{s.name} results", rid, exp)

    # 2) protocol behaviour + unknown race
    s7_protocol(rep, prefix)

    # 3) permutation invariance of the whole mixed scenario
    for i, reverse in ((1, False), (2, False), (3, True)):
        sub = f"{prefix}p{i}-"
        scen = [b(sub) for b in MIXED_BUILDERS]
        label = f"mixed-p{i}" + (" (reverse order)" if reverse else f" (seed {SEED + i})")
        deliver(rep, label, scen, random.Random(SEED + i), reverse=reverse)
        for s in scen:
            for rid, exp in s.expected.items():
                check_results(rep, f"mixed-p{i} {s.name} results", rid, exp)

    print(f"{rep.passed} passed, {rep.failed} failed")
    return 1 if rep.failed else 0


if __name__ == "__main__":
    sys.exit(main())

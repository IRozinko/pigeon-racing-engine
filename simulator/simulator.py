#!/usr/bin/env python3
"""Pigeon-race timer simulator (Python 3.12, standard library only).

The whole season is a pure function of SIM_SEED: every race, timer event, seq number and
delivery order is regenerated identically on every start. Events are delivered to the app
one JSON object per `POST /events`; after each race the simulator compares
`GET /races/{id}/results` with an oracle computed from its own ground truth (true arrival
times), never from timer clocks. The simulator talks to the app only over HTTP.
See simulator/README.md for the model and the restart strategy.
"""
from __future__ import annotations

import hashlib
import http.client
import json
import math
import os
import random
import signal
import sys
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from decimal import ROUND_HALF_UP, Decimal

MINUTE = 60_000
HOUR = 60 * MINUTE
DAY = 24 * HOUR
UNIX = datetime(1970, 1, 1, tzinfo=timezone.utc)


def to_ms(dt: datetime) -> int:
    return (dt - UNIX) // timedelta(milliseconds=1)


SEASON_START_MS = to_ms(datetime(2026, 5, 2, 6, 0, tzinfo=timezone.utc))
Y2K_MS = to_ms(datetime(2000, 1, 1, tzinfo=timezone.utc))


def iso(ms: int) -> str:
    """ISO 8601 UTC with millisecond precision, e.g. 2026-06-01T07:12:30.250Z."""
    return (UNIX + timedelta(milliseconds=ms)).strftime("%Y-%m-%dT%H:%M:%S.") + f"{ms % 1000:03d}Z"


def parse_iso(s: str) -> int:
    return to_ms(datetime.strptime(s, "%Y-%m-%dT%H:%M:%S.%fZ").replace(tzinfo=timezone.utc))


def log(msg: str) -> None:
    print(f"{time.strftime('%H:%M:%S')} {msg}", flush=True)


# --------------------------------------------------------------------------- season model

@dataclass
class Bird:
    num: int
    loft: str
    ability: float        # typical speed, m/min
    reliability: float    # probability of returning home from a race
    ring: str = ""        # ring physically on the bird (what the timer reads)
    club_ring: str = ""   # ring the club writes into `entries`
    club_ring_next: str | None = None  # club switches to this ring from the next race on
    gen: int = 0


@dataclass
class Race:
    k: int
    race_id: str
    release_ms: int
    entries: list[tuple[str, str]]                 # (ring, loft_id)
    distances: dict[str, int]
    arrivals: list[tuple[str, int]]                # ground truth: recorded (ring, true_ms)
    timer_events: list[tuple[dict, int]]           # (payload, true_ms), for dry-run checks
    deliveries: list[dict]                         # exact delivery order, duplicates included
    links: list[tuple[str, str]]                   # all ring_replaced sent up to the end of this batch
    late_links: list[tuple[str, str]]              # late ring_replaced delivered at the end of this batch
    stats: Counter = field(default_factory=Counter)
    notes: list[str] = field(default_factory=list)

    @property
    def expected(self) -> list[tuple[str, Decimal]]:
        return expected_results(self, self.links)


class Season:
    N_LOFTS = 6
    # Early races force each fault type so that even a short run exercises all of them.
    FORCED_REPLACEMENT = {2: "prompt", 3: "late", 4: "forgot"}
    FORCED_OUTAGES = {1: (1, 1), 2: (2, 2)}  # race k -> (loft index, number of outages)

    def __init__(self, seed: int):
        self.seed = seed
        self.p = f"SIM-S{seed}-"
        rng = random.Random(f"{seed}-season")
        self.lofts: list[str] = []
        self.timer_of: dict[str, str] = {}
        self.pos: dict[str, tuple[float, float]] = {}
        self.birds: list[Bird] = []
        for i in range(1, self.N_LOFTS + 1):
            loft = f"{self.p}L{i:02d}"
            self.lofts.append(loft)
            self.timer_of[loft] = f"{self.p}T-L{i:02d}"
            self.pos[loft] = (rng.uniform(-4000, 4000), rng.uniform(-4000, 4000))
            for _ in range(rng.randint(4, 6)):
                b = Bird(len(self.birds) + 1, loft, rng.uniform(1050, 1450), rng.uniform(0.82, 0.97))
                b.ring = b.club_ring = self.ring(b)
                self.birds.append(b)
        timers = self.timer_of.values()
        self.seq = {t: 0 for t in timers}           # last seq used by each timer (continues across races)
        self.skew = {t: 0 for t in timers}          # clock - true time in the timer's current epoch
        self.reset_ever = {t: False for t in timers}
        self.links: list[tuple[str, str]] = []      # every ring_replaced delivered so far
        self.pending_late: list[dict] = []          # ring_replaced to deliver at the end of the next race
        self.k = 0

    def ring(self, b: Bird) -> str:
        return f"{self.p}B{b.num:03d}-{b.gen}"

    def race_id(self, k: int) -> str:
        return f"{self.p}R{k:04d}"

    # ------------------------------------------------------------------ one race
    def next_race(self) -> Race:
        self.k += 1
        k = self.k
        rng = random.Random(f"{self.seed}-{k}")
        race_id = self.race_id(k)
        release = SEASON_START_MS + (k - 1) * DAY
        stats: Counter = Counter()
        notes: list[str] = []

        late_now, self.pending_late = self.pending_late, []
        for b in self.birds:
            if b.club_ring_next:
                b.club_ring, b.club_ring_next = b.club_ring_next, None
        prompt_events, replaced = self._replace_rings(rng, k, stats, notes)

        # Release point: 80-600 km from the village in a random direction.
        base = rng.randint(80_000, 600_000)
        angle = rng.uniform(0, 2 * math.pi)
        rx, ry = base * math.cos(angle), base * math.sin(angle)
        distances = {l: int(round(math.hypot(rx - x, ry - y))) for l, (x, y) in self.pos.items()}
        weather = rng.uniform(0.9, 1.08)

        entries: list[tuple[str, str]] = []
        raw: dict[str, list[tuple[int, str]]] = {t: [] for t in self.timer_of.values()}
        for b in self.birds:
            t = self.timer_of[b.loft]
            forced = b.num in replaced
            if forced or rng.random() < 0.85:
                entries.append((b.club_ring, b.loft))
                if rng.random() < 0.10:
                    raw[t].append((release - rng.randint(HOUR, 4 * HOUR), b.ring))
                    stats["pre_release"] += 1
                if forced or rng.random() < b.reliability:
                    speed = min(1600.0, max(900.0, b.ability * weather * rng.uniform(0.9, 1.1)))
                    arrive = release + round(distances[b.loft] * MINUTE / speed)
                    raw[t].append((arrive, b.ring))
                    if rng.random() < 0.25:
                        raw[t].append((arrive + rng.randint(2 * MINUTE, 40 * MINUTE), b.ring))
                        stats["repeat"] += 1
                else:
                    stats["not_returned"] += 1
            elif rng.random() < 0.6:
                raw[t].append((release + rng.randint(-4 * HOUR, 6 * HOUR), b.ring))
                stats["unregistered"] += 1

        timer_events: list[tuple[dict, int]] = []
        for i, loft in enumerate(self.lofts):
            fl, fn = self.FORCED_OUTAGES.get(k, (-1, 0))
            n_out = fn if i == fl else (0 if rng.random() >= 0.12 else (2 if rng.random() < 0.25 else 1))
            timer_events += self._timer_stream(rng, self.timer_of[loft], raw[self.timer_of[loft]],
                                               race_id, release, n_out, stats, notes)
        arrivals = [(ev["ring"], ms) for ev, ms in timer_events if ev["type"] == "arrival"]

        race_ev = {"type": "race", "race_id": race_id, "release_at": iso(release),
                   "entries": [{"ring": r, "loft_id": l} for r, l in entries],
                   "distances_m": distances}
        burst = rng.choice(sorted(self.timer_of.values()))
        body = [race_ev] + [ev for ev, _ in timer_events if ev["timer_id"] != burst] + prompt_events
        held = [ev for ev, _ in timer_events if ev["timer_id"] == burst]

        def disorder(events: list[dict]) -> list[dict]:
            dups = [e for e in events if rng.random() < 0.10]
            stats["duplicates"] += len(dups)
            out = events + dups
            rng.shuffle(out)
            return out

        deliveries = disorder(body) + disorder(held) + late_now
        notes.append(f"burst={burst[len(self.p):]}")
        late_links = [(e["old_ring"], e["new_ring"]) for e in late_now]
        self.links += [(e["old_ring"], e["new_ring"]) for e in prompt_events] + late_links
        for ev in deliveries:
            stats["ev_" + ev["type"]] += 1
        return Race(k, race_id, release, entries, distances, arrivals, timer_events, deliveries,
                    list(self.links), late_links, stats, notes)

    def _replace_rings(self, rng, k, stats, notes):
        """Ring losses between races. prompt: event sent now, club uses the new ring.
        late: club still enters the old ring this race, event sent at the end of the next race.
        forgot: club still enters the old ring this race, event never sent."""
        eligible = [b for b in self.birds if b.club_ring == b.ring and b.club_ring_next is None]
        chosen: list[tuple[Bird, str]] = []
        if k in self.FORCED_REPLACEMENT:
            chosen.append((rng.choice(eligible), self.FORCED_REPLACEMENT[k]))
        elif k > max(self.FORCED_REPLACEMENT):
            for b in eligible:
                if rng.random() < 0.03:
                    chosen.append((b, rng.choices(["prompt", "late", "forgot"], [5, 3, 2])[0]))
        events = []
        for b, case in chosen:
            old = b.ring
            b.gen += 1
            b.ring = self.ring(b)
            ev = {"type": "ring_replaced", "old_ring": old, "new_ring": b.ring}
            if case == "prompt":
                b.club_ring = b.ring
                events.append(ev)
            else:
                b.club_ring_next = b.ring
                if case == "late":
                    self.pending_late.append(ev)
            stats["ring_" + case] += 1
            notes.append(f"ring_{case}:{old[len(self.p):]}->{b.ring[len(self.p):]}")
        return events, {b.num for b, _ in chosen}

    def _timer_stream(self, rng, t, raw, race_id, release, n_out, stats, notes):
        """Build the timer's real-time event list, drop arrivals during outages, then assign
        seq in true-time order (before any delivery disorder) and clocks from the epoch skew."""
        items = [(ms, 1, "arrival", ring) for ms, ring in raw]
        if self.reset_ever[t]:  # clock still wrong from an earlier reset: judge re-checks it early
            items.append((release - 5 * HOUR + rng.randint(0, 30 * MINUTE), 1, "check", None))
            stats["carried_check"] += 1
        outages = []
        if n_out:
            post = sorted(ms for ms, _ in raw if ms > release)
            t_out = (rng.choice(post) - rng.randint(0, 4 * MINUTE)) if post \
                else release + rng.randint(30 * MINUTE, 3 * HOUR)
            for _ in range(n_out):
                t_on = t_out + rng.randint(5 * MINUTE, 60 * MINUTE)
                check = t_on + rng.randint(10 * MINUTE, 90 * MINUTE)
                if rng.random() < 0.5:   # factory default clock
                    new_skew = Y2K_MS + rng.randint(0, 30_000) - t_on
                else:                    # arbitrary wrong time, hours off
                    new_skew = rng.choice((-1, 1)) * rng.randint(HOUR, 6 * HOUR)
                outages.append((t_out, t_on))
                items += [(t_on, 0, "power_on", new_skew), (check, 1, "check", None)]
                t_out = check + rng.randint(5 * MINUTE, 60 * MINUTE)
            stats["outage"] += n_out
            notes.append(f"outage{n_out}x:{t[len(self.p):]}")
        lost = [it for it in items if it[2] == "arrival" and any(a <= it[0] <= b for a, b in outages)]
        stats["lost_in_outage"] += len(lost)
        items = [it for it in items if it not in lost]
        items.sort(key=lambda it: (it[0], it[1]))

        skew, out = self.skew[t], []
        for ms, _, kind, extra in items:
            self.seq[t] += 1
            ev: dict = {"type": kind if kind != "check" else "clock_check", "timer_id": t, "seq": self.seq[t]}
            if kind == "power_on":
                skew = extra
                self.reset_ever[t] = True
            elif kind == "arrival":
                ev.update(race_id=race_id, ring=extra)
            ev["clock"] = iso(ms + skew)
            if kind == "check":
                ev["true_time"] = iso(ms)
            out.append((ev, ms))
        self.skew[t] = skew
        return out


# --------------------------------------------------------------------------- oracle

def expected_results(race: Race, links: list[tuple[str, str]]) -> list[tuple[str, Decimal]]:
    """Expected results from ground truth: first recorded entry strictly after release of any
    ring linked (via sent ring_replaced) to the entry ring; Decimal speed, HALF_UP to 2 dp."""
    parent: dict[str, str] = {}

    def find(x: str) -> str:
        parent.setdefault(x, x)
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    for a, b in links:
        ra, rb = find(a), find(b)
        if ra != rb:
            parent[ra] = rb
    rows = []
    for ring, loft in race.entries:
        root = find(ring)
        times = [ms for r, ms in race.arrivals if ms > race.release_ms and find(r) == root]
        if times:
            seconds = Decimal(min(times) - race.release_ms) / Decimal(1000)
            rows.append((Decimal(race.distances[loft]) * 60 / seconds, ring))
    rows.sort(key=lambda r: (-r[0], r[1]))
    return [(ring, speed.quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)) for speed, ring in rows]


def fmt_results(res) -> str:
    if isinstance(res, str):
        return res
    return "[" + ", ".join(f"{r}={s}" for r, s in res) + "]"


# --------------------------------------------------------------------------- HTTP

EXIT_OK = 0                # finished normally (SIM_MAX_RACES reached without mismatch, or disabled)
EXIT_CRASH = 1             # unexpected crash (uncaught exception); also dry-run consistency problems
EXIT_MISMATCH = 2          # finite run finished, but the self-check oracle saw at least one MISMATCH
EXIT_DELIVERY_FAILED = 3   # the app permanently rejected at least one event (4xx)


def truncate(text: str, limit: int) -> str:
    return text if len(text) <= limit else f"{text[:limit]}...(+{len(text) - limit} chars)"


class Client:
    BACKOFF_BASE = 0.5     # seconds; first retry waits 2 x BACKOFF_BASE, doubling, capped at 30 s

    def __init__(self, base: str):
        self.base = base.rstrip("/")

    def request(self, method: str, path: str, body: dict | None = None) -> tuple[int, bytes]:
        data = json.dumps(body).encode() if body is not None else None
        headers = {"Content-Type": "application/json"} if data else {}
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, r.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()

    def call(self, method: str, path: str, body: dict | None = None) -> tuple[int, bytes]:
        """Retries network errors, timeouts and 5xx with exponential backoff (forever);
        returns any status below 500."""
        attempt = 0
        while True:
            try:
                status, data = self.request(method, path, body)
                if status < 500:
                    return status, data
                err = f"HTTP {status}"
            except (OSError, http.client.HTTPException) as e:
                err = f"{type(e).__name__}: {e}"
            attempt += 1
            delay = min(30.0, self.BACKOFF_BASE * 2 ** min(attempt, 6))
            if attempt >= 3:
                log(f"retry #{attempt} {method} {path} ({err}); next in {delay:.1f}s")
            time.sleep(delay)

    def send_event(self, ev: dict) -> tuple[bool, int, bytes]:
        """POST one event. Transient failures (network, timeout, 5xx) are retried by `call`.
        Returns (accepted, status, body): any 2xx is accepted (TASK.md: "2xx means accepted");
        anything else that comes back (4xx, e.g. 400 or 409) is a permanent failure, not retried."""
        status, data = self.call("POST", "/events", ev)
        return 200 <= status < 300, status, data

    def wait_healthy(self) -> None:
        log(f"waiting for {self.base}/health")
        start = time.monotonic()
        last_log = start
        while True:
            try:
                if self.request("GET", "/health")[0] == 200:
                    log(f"app healthy after {time.monotonic() - start:.0f}s")
                    return
            except (OSError, http.client.HTTPException):
                pass
            if time.monotonic() - last_log > 30:
                log("still waiting for /health ...")
                last_log = time.monotonic()
            time.sleep(2)


# --------------------------------------------------------------------------- live mode

def find_resume(client: Client, season: Season) -> int:
    """First race id whose results return 404 = first race never registered.
    Resume by resending the last existing race (idempotent duplicates) and continue."""
    k = 1
    while client.call("GET", f"/races/{season.race_id(k)}/results")[0] == 200:
        k += 1
    if k == 1:
        log("no simulator races found on the server; starting at race 1")
        return 1
    log(f"found races 1..{k - 1} on the server; resending {season.race_id(k - 1)} then continuing")
    return k - 1


def check(client: Client, race: Race, links, totals: Counter, label: str) -> None:
    expected = expected_results(race, links)
    status, data = client.call("GET", f"/races/{race.race_id}/results")
    try:
        actual = (f"HTTP {status}" if status != 200 else
                  [(r["ring"], Decimal(str(r["speed_m_per_min"])))
                   for r in json.loads(data, parse_float=Decimal, parse_int=Decimal)])
    except (ValueError, KeyError, TypeError) as e:
        actual = f"unparseable response ({e})"
    if actual == expected:
        totals["ok"] += 1
        log(f"race {race.race_id} {label} OK ({len(expected)} results) "
            f"[total ok={totals['ok']} mismatch={totals['mismatch']}]")
    else:
        totals["mismatch"] += 1
        log(f"race {race.race_id} {label} MISMATCH expected={fmt_results(expected)} "
            f"actual={fmt_results(actual)} [total ok={totals['ok']} mismatch={totals['mismatch']}]")


def deliver(client: Client, race: Race, delay: float) -> int:
    """Delivers the whole batch and returns the number of permanent failures (non-2xx after
    transient retries). Failed events are logged and not retried; the caller stops the run."""
    n = len(race.deliveries)
    log(f"race {race.race_id} start: release {iso(race.release_ms)}, {len(race.entries)} entries, "
        f"{n} deliveries ({race.stats['duplicates']} duplicates) {' '.join(race.notes)}")
    codes: Counter = Counter()
    failed = 0
    for i, ev in enumerate(race.deliveries, 1):
        accepted, status, data = client.send_event(ev)
        codes[status] += 1
        if not accepted:
            failed += 1
            body = truncate(data.decode("utf-8", "replace"), 300)
            log(f"DELIVERY FAILED race={race.race_id} status={status} body={body!r} "
                f"event={truncate(json.dumps(ev), 600)}")
        if i % 50 == 0 and i < n:
            log(f"race {race.race_id} progress {i}/{n}")
        time.sleep(delay)
    log(f"race {race.race_id} delivered {n} events, responses {dict(sorted(codes.items()))}")
    return failed


def run_live(seed: int, url: str, delay: float, pause: float, max_races: int) -> int:
    client = Client(url)
    client.wait_healthy()
    season = Season(seed)
    resume = find_resume(client, season)
    totals: Counter = Counter()
    sent = 0

    def finish(code: int, verb: str = "finished") -> int:
        log(f"simulator {verb}: races={sent} ok={totals['ok']} mismatch={totals['mismatch']} -> exit {code}")
        return code

    if max_races and resume > max_races:
        log(f"SIM_MAX_RACES={max_races} already delivered; nothing to do")
        return finish(EXIT_OK)
    prev: Race | None = None
    while not max_races or season.k < max_races:
        race = season.next_race()          # races before `resume` are regenerated, not sent
        if race.k >= resume:
            failed = deliver(client, race, delay)
            sent += 1
            if failed:
                # Finish the batch first (so every rejected event is logged), then stop: a 4xx is
                # deterministic, so carrying on would only pile later races on a broken one.
                log(f"race {race.race_id} FAILED: {failed} permanent delivery errors")
                return finish(EXIT_DELIVERY_FAILED, "stopped")
            check(client, race, race.links, totals, "check")
            if race.late_links and prev is not None:  # late ring_replaced may complete the previous race
                check(client, prev, race.links, totals, "recheck after late ring_replaced")
            if not max_races or race.k < max_races:
                time.sleep(pause)
        prev = race
    return finish(EXIT_MISMATCH if totals["mismatch"] else EXIT_OK)


# --------------------------------------------------------------------------- dry run

def consistency_problems(season: Season, races: list[Race]) -> tuple[list[str], Counter]:
    """Generator self-consistency (not the oracle): seq order equals true-time order, every
    reset epoch with arrivals has a clock_check, clock + check offset == true time, identical
    identities always carry identical payloads, and all identifiers are namespaced."""
    problems: list[str] = []
    c: Counter = Counter()
    by_timer: dict[str, list[tuple[dict, int]]] = defaultdict(list)
    for race in races:
        for ev, ms in race.timer_events:
            by_timer[ev["timer_id"]].append((ev, ms))
    for t, evs in sorted(by_timer.items()):
        evs.sort(key=lambda e: e[0]["seq"])
        for (a, ta), (b, tb) in zip(evs, evs[1:]):
            if not (b["seq"] > a["seq"] and tb >= ta):
                problems.append(f"{t}: seq {a['seq']}->{b['seq']} not in true-time order")
        epochs: list[list[tuple[dict, int]]] = [[]]
        for ev, ms in evs:
            if ev["type"] == "power_on":
                epochs.append([])
            epochs[-1].append((ev, ms))
        for idx, ep in enumerate(epochs):
            offsets = {parse_iso(e["true_time"]) - parse_iso(e["clock"]) for e, _ in ep if e["type"] == "clock_check"}
            has_arrivals = any(e["type"] == "arrival" for e, _ in ep)
            if idx == 0:
                if offsets:
                    problems.append(f"{t}: clock_check in epoch 0")
                offset = 0
            elif len(offsets) != 1:
                if has_arrivals or len(offsets) > 1:
                    problems.append(f"{t}: epoch {idx} has {len(offsets)} distinct check offsets")
                continue
            else:
                offset = offsets.pop()
                c["checked_epochs"] += 1
            for e, ms in ep:
                if parse_iso(e["clock"]) + offset != ms:
                    problems.append(f"{t} seq {e['seq']}: corrected clock != true time")
                elif e["type"] == "arrival":
                    c["arrivals_reconstructed"] += 1
    seen: dict = {}
    for race in races:
        for ev in race.deliveries:
            key = (ev["type"], ev.get("timer_id"), ev.get("seq"), ev.get("race_id") if ev["type"] == "race" else None,
                   ev.get("old_ring"), ev.get("new_ring"))
            body = json.dumps(ev, sort_keys=True)
            if seen.setdefault(key, body) != body:
                problems.append(f"identity {key} carries two payloads")
            ids = [ev.get("timer_id"), ev.get("race_id"), ev.get("ring"), ev.get("old_ring"), ev.get("new_ring")]
            ids += [x for e in ev.get("entries", []) for x in e.values()] + list(ev.get("distances_m", {}))
            if any(i is not None and not i.startswith(season.p) for i in ids):
                problems.append(f"identifier outside namespace in {body}")
    return problems, c


def run_dry(seed: int, n: int) -> int:
    season = Season(seed)
    races: list[Race] = []
    totals: Counter = Counter()
    for _ in range(n):
        race = season.next_race()
        digest = hashlib.sha256("\n".join(json.dumps(e, sort_keys=True) for e in race.deliveries).encode()).hexdigest()
        counts = " ".join(f"{k[3:]}={v}" for k, v in sorted(race.stats.items()) if k.startswith("ev_"))
        other = " ".join(f"{k}={v}" for k, v in sorted(race.stats.items()) if not k.startswith("ev_"))
        print(f"{race.race_id} release={iso(race.release_ms)} deliveries={len(race.deliveries)} sha256={digest[:16]}")
        print(f"  events: {counts}")
        print(f"  faults: {other} {' '.join(race.notes)}")
        print(f"  expected ({len(race.expected)}): {fmt_results(race.expected)}")
        if race.late_links and races:
            prev = races[-1]
            print(f"  recheck {prev.race_id} after late ring_replaced ({len(expected_results(prev, race.links))}): "
                  f"{fmt_results(expected_results(prev, race.links))}")
        totals.update(race.stats)
        races.append(race)
    problems, c = consistency_problems(season, races)
    print(f"season totals: {' '.join(f'{k}={v}' for k, v in sorted(totals.items()))}")
    print(f"consistency: {c['arrivals_reconstructed']} arrivals reconstructed from clock+clock_check, "
          f"{c['checked_epochs']} reset epochs calibrated, problems={len(problems)}")
    for p in problems[:20]:
        print(f"  PROBLEM {p}")
    return 1 if problems else 0


# --------------------------------------------------------------------------- main

def env_bool(name: str, default: str) -> bool:
    return os.environ.get(name, default).strip().lower() in ("1", "true", "yes", "on")


def main() -> int:
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))  # PID 1 in a container ignores SIGTERM otherwise
    seed = int(os.environ.get("SIM_SEED", "42"))
    max_races = int(os.environ.get("SIM_MAX_RACES", "0"))
    if not env_bool("SIM_ENABLED", "true"):
        log("SIM_ENABLED=false: simulator traffic disabled, exiting")
        return 0
    if env_bool("SIM_DRY_RUN", "false"):
        return run_dry(seed, max_races or 10)
    url = os.environ.get("TARGET_URL", "http://app:8080")
    delay = float(os.environ.get("SIM_EVENT_DELAY_SECONDS", "0.2"))
    pause = float(os.environ.get("SIM_RACE_PAUSE_SECONDS", "20"))
    log(f"simulator seed={seed} target={url} delay={delay}s pause={pause}s max_races={max_races or 'infinite'}")
    return run_live(seed, url, delay, pause, max_races)


if __name__ == "__main__":
    sys.exit(main())

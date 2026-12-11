package club.pigeon.domain;

import club.pigeon.domain.Events.Entry;
import club.pigeon.domain.Events.RaceRegistered;
import club.pigeon.domain.Events.RingReplaced;
import club.pigeon.domain.Events.TimerEvent;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Independent oracle: scenarios are generated from GROUND TRUTH (real arrival instants). The timer clocks are
 * derived from that truth (reset epochs with random offsets, judge checks, outages that lose arrivals), and the
 * expected result is computed from the true instants with millisecond integer arithmetic - it never reconstructs
 * clocks. The engine sees only the protocol events, in a shuffled order with duplicates.
 */
class RandomizedOracleTest {

    static final long SEED = 20261211L;
    static final Instant RELEASE = Instant.parse("2026-06-01T06:00:00Z");

    record TrueArrival(String timer, String ring, Instant at) {
    }

    @Test
    void engineMatchesGroundTruthOracleForShuffledDeliveries() {
        Random rnd = new Random(SEED);
        for (int scenario = 0; scenario < 300; scenario++) {
            runScenario(rnd, scenario);
        }
    }

    private void runScenario(Random rnd, int scenario) {
        int lofts = 1 + rnd.nextInt(4);
        Map<String, BigDecimal> distances = new HashMap<>();
        for (int l = 0; l < lofts; l++) {
            distances.put("L" + l, BigDecimal.valueOf(20_000 + rnd.nextInt(400_000)));
        }
        List<Entry> entries = new ArrayList<>();
        List<RingReplaced> replacements = new ArrayList<>();
        List<TrueArrival> recorded = new ArrayList<>();
        Map<String, String> loftOfRing = new HashMap<>();

        int birds = 1 + rnd.nextInt(8);
        for (int b = 0; b < birds; b++) {
            String loft = "L" + rnd.nextInt(lofts);
            String ring = "B" + b;
            entries.add(new Entry(ring, loft));
            loftOfRing.put(ring, loft);
            String worn = ring;
            if (rnd.nextInt(5) == 0) { // ring replaced before the race; club still entered the old ring
                worn = ring + "-new";
                replacements.add(new RingReplaced(ring, worn));
                if (rnd.nextBoolean()) {
                    replacements.add(new RingReplaced(worn, ring + "-newer"));
                    worn = ring + "-newer";
                }
            }
            String timer = "T" + loft;
            if (rnd.nextInt(3) == 0) { // pre-release entry
                recorded.add(new TrueArrival(timer, worn, RELEASE.minusMillis(1 + rnd.nextInt(3_600_000))));
            }
            if (rnd.nextInt(6) == 0) {
                continue; // bird never returns
            }
            Instant first = RELEASE.plusMillis(60_000 + rnd.nextInt(20_000_000));
            recorded.add(new TrueArrival(timer, worn, first));
            if (rnd.nextBoolean()) { // repeated entry
                recorded.add(new TrueArrival(timer, worn, first.plusMillis(1 + rnd.nextInt(600_000))));
            }
        }
        if (rnd.nextBoolean()) { // unregistered bird
            recorded.add(new TrueArrival("TL0", "STRAY", RELEASE.plusMillis(rnd.nextInt(10_000_000))));
        }

        List<TimerEvent> events = new ArrayList<>();
        List<TrueArrival> survived = new ArrayList<>();
        for (int l = 0; l < lofts; l++) {
            events.addAll(timerHistory("TL" + l, recorded, rnd, survived));
        }

        List<String> expected = oracle(entries, distances, survived, loftOfRing);

        for (int delivery = 0; delivery < 3; delivery++) {
            List<TimerEvent> shuffled = new ArrayList<>(events);
            shuffled.addAll(events.subList(0, events.size() / 3)); // duplicates
            Collections.shuffle(shuffled, rnd);
            List<RingReplaced> rings = new ArrayList<>(replacements);
            Collections.shuffle(rings, rnd);
            var actual = ResultEngine.compute(new RaceRegistered("R", RELEASE, entries, distances), shuffled, rings)
                    .results().stream().map(r -> r.ring() + "=" + r.speedMPerMin().toPlainString()).toList();
            assertThat(actual).as("scenario %d delivery %d (seed %d)", scenario, delivery, SEED).isEqualTo(expected);
        }
    }

    /**
     * Builds one timer's protocol events: real timeline with 0-2 outages. Arrivals during an outage are lost.
     * After each outage the clock restarts at an arbitrary value; a judge clock_check follows at a random time.
     */
    private List<TimerEvent> timerHistory(String timer, List<TrueArrival> all, Random rnd, List<TrueArrival> survived) {
        record Point(Instant at, String kind, String ring) {
        }
        List<Point> points = new ArrayList<>();
        all.stream().filter(a -> a.timer().equals(timer)).forEach(a -> points.add(new Point(a.at(), "arrival", a.ring())));

        List<Instant[]> outages = new ArrayList<>();
        int n = rnd.nextInt(3);
        for (int i = 0; i < n; i++) {
            Instant start = RELEASE.plusMillis(rnd.nextInt(14_400_000) - 3_600_000L);
            outages.add(new Instant[]{start, start.plusMillis(60_000 + rnd.nextInt(1_200_000))});
        }
        outages.sort(Comparator.comparing(o -> o[0]));
        // merge overlaps so epochs are well defined
        List<Instant[]> merged = new ArrayList<>();
        for (Instant[] o : outages) {
            if (!merged.isEmpty() && !o[0].isAfter(merged.get(merged.size() - 1)[1])) {
                Instant[] last = merged.get(merged.size() - 1);
                last[1] = o[1].isAfter(last[1]) ? o[1] : last[1];
            } else {
                merged.add(o);
            }
        }
        points.removeIf(p -> merged.stream().anyMatch(o -> !p.at().isBefore(o[0]) && !p.at().isAfter(o[1])));
        for (int i = 0; i < merged.size(); i++) {
            Instant on = merged.get(i)[1];
            Instant nextStart = i + 1 < merged.size() ? merged.get(i + 1)[0] : on.plusSeconds(36_000);
            long window = Duration.between(on, nextStart).toMillis();
            points.add(new Point(on, "power_on", null));
            points.add(new Point(on.plusMillis(1 + (long) (rnd.nextDouble() * (window - 2))), "clock_check", null));
        }
        // seq follows real chronology; power_on sorts before a simultaneous check
        points.sort(Comparator.comparing(Point::at).thenComparing(p -> p.kind().equals("power_on") ? 0 : 1));

        List<TimerEvent> out = new ArrayList<>();
        Duration offset = Duration.ZERO;
        long seq = rnd.nextInt(100);
        for (Point p : points) {
            seq += 1 + rnd.nextInt(3); // gaps are allowed by the protocol
            switch (p.kind()) {
                case "power_on" -> {
                    offset = Duration.ofMillis(rnd.nextLong(-200L * 86_400_000, 200L * 86_400_000));
                    out.add(TimerEvent.powerOn(timer, seq, p.at().plus(offset)));
                }
                case "clock_check" -> out.add(TimerEvent.clockCheck(timer, seq, p.at().plus(offset), p.at()));
                default -> {
                    out.add(TimerEvent.arrival(timer, seq, "R", p.ring(), p.at().plus(offset)));
                    survived.add(new TrueArrival(timer, p.ring(), p.at()));
                }
            }
        }
        return out;
    }

    /** Expected results from true instants: first recorded arrival after release, ms arithmetic. */
    private List<String> oracle(List<Entry> entries, Map<String, BigDecimal> distances, List<TrueArrival> survived,
                                Map<String, String> loftOfRing) {
        record Row(String ring, BigDecimal exact, BigDecimal rounded) {
        }
        List<Row> rows = new ArrayList<>();
        for (Entry e : entries) {
            Instant first = survived.stream()
                    .filter(a -> a.ring().equals(e.ring()) || a.ring().startsWith(e.ring() + "-"))
                    .map(TrueArrival::at)
                    .filter(at -> at.isAfter(RELEASE))
                    .min(Comparator.naturalOrder()).orElse(null);
            if (first == null) {
                continue;
            }
            long ms = first.toEpochMilli() - RELEASE.toEpochMilli();
            BigDecimal metersPerMin = distances.get(loftOfRing.get(e.ring())).multiply(BigDecimal.valueOf(60_000));
            rows.add(new Row(e.ring(),
                    metersPerMin.divide(BigDecimal.valueOf(ms), 40, RoundingMode.HALF_UP),
                    metersPerMin.divide(BigDecimal.valueOf(ms), 2, RoundingMode.HALF_UP)));
        }
        rows.sort(Comparator.comparing(Row::exact).reversed().thenComparing(Row::ring));
        return rows.stream().map(r -> r.ring() + "=" + r.rounded().toPlainString()).toList();
    }
}

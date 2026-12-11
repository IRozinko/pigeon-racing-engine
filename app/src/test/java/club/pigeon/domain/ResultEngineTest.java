package club.pigeon.domain;

import club.pigeon.domain.Events.Entry;
import club.pigeon.domain.Events.RaceRegistered;
import club.pigeon.domain.Events.RingReplaced;
import club.pigeon.domain.Events.TimerEvent;
import club.pigeon.domain.ResultEngine.Outcome;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Expected speeds are calculated by hand in the comments (distance_m * 60 / seconds, HALF_UP to 2 decimals).
 * Release is always 2026-06-01T06:00:00Z.
 */
class ResultEngineTest {

    static final String RACE = "R1";
    static final Instant RELEASE = t("06:00:00");

    static Instant t(String hms) {
        return Instant.parse("2026-06-01T" + hms + "Z");
    }

    static Instant at(String iso) {
        return Instant.parse(iso);
    }

    /** Small builder so each test reads like a scenario. */
    static final class Scenario {
        final List<Entry> entries = new ArrayList<>();
        final Map<String, BigDecimal> distances = new HashMap<>();
        final List<TimerEvent> timer = new ArrayList<>();
        final List<RingReplaced> rings = new ArrayList<>();

        Scenario bird(String ring, String loft, long meters) {
            entries.add(new Entry(ring, loft));
            distances.put(loft, BigDecimal.valueOf(meters));
            return this;
        }

        Scenario arrival(String timerId, long seq, String ring, Instant clock) {
            return arrival(timerId, seq, RACE, ring, clock);
        }

        Scenario arrival(String timerId, long seq, String race, String ring, Instant clock) {
            timer.add(TimerEvent.arrival(timerId, seq, race, ring, clock));
            return this;
        }

        Scenario powerOn(String timerId, long seq, Instant clock) {
            timer.add(TimerEvent.powerOn(timerId, seq, clock));
            return this;
        }

        Scenario check(String timerId, long seq, Instant clock, Instant trueTime) {
            timer.add(TimerEvent.clockCheck(timerId, seq, clock, trueTime));
            return this;
        }

        Scenario replaced(String oldRing, String newRing) {
            rings.add(new RingReplaced(oldRing, newRing));
            return this;
        }

        ResultEngine.Computation compute() {
            return ResultEngine.compute(new RaceRegistered(RACE, RELEASE, entries, distances), timer, rings);
        }

        List<String> results() {
            return compute().results().stream().map(r -> r.ring() + "=" + r.speedMPerMin().toPlainString()).toList();
        }

        Outcome outcomeOf(String ring) {
            return compute().entries().stream().filter(e -> e.ring().equals(ring)).findFirst().orElseThrow().outcome();
        }
    }

    @Nested
    class BasicRace {
        @Test
        void oneBird() {
            // 60000 m in 20 min = 1200 s -> 60000*60/1200 = 3000.00
            var s = new Scenario().bird("A", "L1", 60000).arrival("T1", 1, "A", t("06:20:00"));
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void ranksBySpeedNotByArrivalOrder() {
            // A: 30000 m / 600 s -> 3000.00 (arrives first); B: 90000 m / 1200 s -> 4500.00 (faster)
            var s = new Scenario().bird("A", "L1", 30000).bird("B", "L2", 90000)
                    .arrival("T1", 1, "A", t("06:10:00")).arrival("T2", 1, "B", t("06:20:00"));
            assertThat(s.results()).containsExactly("B=4500.00", "A=3000.00");
        }

        @Test
        void firstEntryStrictlyAfterReleaseCounts() {
            // pre-release 05:50 and exactly 06:00:00 are ignored; first after release 06:15 (900 s), repeat 06:16 ignored
            // 45000*60/900 = 3000.00
            var s = new Scenario().bird("A", "L1", 45000)
                    .arrival("T1", 1, "A", t("05:50:00")).arrival("T1", 2, "A", t("06:00:00"))
                    .arrival("T1", 3, "A", t("06:15:00")).arrival("T1", 4, "A", t("06:16:00"));
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void onlyPreReleaseOrExactReleaseMeansNoResult() {
            var s = new Scenario().bird("A", "L1", 45000)
                    .arrival("T1", 1, "A", t("05:50:00")).arrival("T1", 2, "A", t("06:00:00"));
            assertThat(s.results()).isEmpty();
            assertThat(s.outcomeOf("A")).isEqualTo(Outcome.NO_ARRIVAL);
        }

        @Test
        void unregisteredRingsAndOtherRacesAreIgnored() {
            var s = new Scenario().bird("A", "L1", 60000)
                    .arrival("T1", 1, "X", t("06:05:00"))              // not entered
                    .arrival("T1", 2, "OTHER", "A", t("06:10:00"))     // other race
                    .arrival("T1", 3, "A", t("06:20:00"));             // 1200 s -> 3000.00
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void raceWithoutArrivals() {
            assertThat(new Scenario().bird("A", "L1", 60000).results()).isEmpty();
        }

        @Test
        void subsecondTimestampAndHalfUpRounding() {
            // 246913 m in 12000 s -> 246913*60/12000 = 1234.565 exactly -> HALF_UP 1234.57 (HALF_EVEN would give .56)
            // B: 10000 m in 3.5 s -> 600000/3.5 = 171428.5714... -> 171428.57
            var s = new Scenario().bird("A", "L1", 246913).bird("B", "L2", 10000)
                    .arrival("T1", 1, "A", t("09:20:00")).arrival("T2", 1, "B", at("2026-06-01T06:00:03.500Z"));
            assertThat(s.results()).containsExactly("B=171428.57", "A=1234.57");
        }

        @Test
        void rankingUsesUnroundedSpeedNotRingOrder_exactTieByRing() {
            // All four serialize as 3000.00, but the correct order is NOT alphabetical:
            // Z: 60000 m / 1199.999 s = 3000.0025.. -> first
            // B, C: 30000 m / 600 s = 3000 exactly -> exact tie, ring ascending
            // A: 60000 m / 1200.001 s = 2999.9975.. -> last
            // A comparator on the rounded speed (then ring) would give A, B, C, Z.
            var s = new Scenario().bird("C", "L1", 30000).bird("B", "L1", 30000)
                    .bird("A", "L2", 60000).bird("Z", "L2", 60000)
                    .arrival("T1", 1, "C", t("06:10:00")).arrival("T1", 2, "B", t("06:10:00"))
                    .arrival("T2", 1, "Z", at("2026-06-01T06:19:59.999Z"))
                    .arrival("T2", 2, "A", at("2026-06-01T06:20:00.001Z"));
            assertThat(s.results()).containsExactly("Z=3000.00", "B=3000.00", "C=3000.00", "A=3000.00");
        }

        @Test
        void missingDistanceExcludesBird() {
            var s = new Scenario().bird("A", "L1", 60000).arrival("T1", 1, "A", t("06:20:00"));
            s.entries.add(new Entry("B", "L9"));
            s.arrival("T1", 2, "B", t("06:21:00"));
            assertThat(s.results()).containsExactly("A=3000.00");
            assertThat(s.outcomeOf("B")).isEqualTo(Outcome.NO_DISTANCE);
        }

        @Test
        void duplicateEntryProducesOneRow() {
            var s = new Scenario().bird("A", "L1", 60000).bird("A", "L1", 60000).arrival("T1", 1, "A", t("06:20:00"));
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void inputOrderDoesNotMatter() {
            var s = new Scenario().bird("A", "L1", 60000)
                    .powerOn("T1", 2, at("2000-01-01T00:00:00Z"))
                    .arrival("T1", 3, "A", at("2000-01-01T00:20:00Z"))
                    .check("T1", 4, at("2000-01-01T01:00:00Z"), t("07:00:00"));
            List<TimerEvent> reversed = new ArrayList<>(s.timer);
            java.util.Collections.reverse(reversed);
            s.timer.clear();
            s.timer.addAll(reversed);
            assertThat(s.results()).containsExactly("A=3000.00");
        }
    }

    @Nested
    class ClockReconstruction {
        @Test
        void clockBeforeFirstResetIsTrusted() {
            // epoch 0: raw clock 06:20 is real time even though a later epoch has a big offset
            var s = new Scenario().bird("A", "L1", 60000)
                    .arrival("T1", 1, "A", t("06:20:00"))
                    .powerOn("T1", 2, at("2000-01-01T00:00:00Z"))
                    .check("T1", 3, at("2000-01-01T01:00:00Z"), t("08:00:00"));
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void calibrationAfterArrivalCorrectsEarlierEventOfSameEpoch_positiveOffset() {
            // reset to 2000-01-01; check: clock 01:00 = true 07:00 -> offset +(26y..)+6h; arrival clock 00:20 -> 06:20
            // 60000 m / 1200 s = 3000.00
            var s = new Scenario().bird("A", "L1", 60000)
                    .powerOn("T1", 10, at("2000-01-01T00:00:00Z"))
                    .arrival("T1", 11, "A", at("2000-01-01T00:20:00Z"))
                    .check("T1", 12, at("2000-01-01T01:00:00Z"), t("07:00:00"));
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void calibrationBeforeArrival_negativeOffset() {
            // clock 2 h ahead: check clock 09:00 = true 07:00 (offset -2h); arrival clock 08:25 -> 06:25 (1500 s)
            // 50000*60/1500 = 2000.00
            var s = new Scenario().bird("A", "L1", 50000)
                    .powerOn("T1", 1, t("07:50:00"))
                    .check("T1", 2, t("09:00:00"), t("07:00:00"))
                    .arrival("T1", 3, "A", t("08:25:00"));
            assertThat(s.results()).containsExactly("A=2000.00");
        }

        @Test
        void correctedTimeBeforeReleaseIsExcludedEvenIfRawClockIsAfter() {
            // offset -2h: raw 07:30 -> 05:30 (before release) ; raw 08:25 -> 06:25 counts -> 2000.00
            var s = new Scenario().bird("A", "L1", 50000)
                    .powerOn("T1", 1, t("07:00:00"))
                    .arrival("T1", 2, "A", t("07:30:00"))
                    .check("T1", 3, t("09:00:00"), t("07:00:00"))
                    .arrival("T1", 4, "A", t("08:25:00"));
            assertThat(s.results()).containsExactly("A=2000.00");
        }

        @Test
        void epochWithoutCalibrationIsUnresolvedNotGuessed() {
            var s = new Scenario().bird("A", "L1", 60000)
                    .powerOn("T1", 1, at("2000-01-01T00:00:00Z"))
                    .arrival("T1", 2, "A", t("06:20:00")); // looks plausible, but the clock is unknown
            assertThat(s.results()).isEmpty();
            assertThat(s.outcomeOf("A")).isEqualTo(Outcome.UNDETERMINED_UNRESOLVED_CLOCK);
        }

        @Test
        void unresolvedOnlyArrivalProvablyBeforeReleaseIsNoArrival() {
            // seq 2 is unresolved, but seq 4 (resolved, 05:55 via the check of epoch 2) is later by seq -> seq 2 < 05:55
            var s = new Scenario().bird("A", "L1", 60000)
                    .powerOn("T1", 1, at("2000-01-01T00:00:00Z"))
                    .arrival("T1", 2, "A", at("2000-01-01T00:01:00Z"))
                    .powerOn("T1", 3, at("2000-01-01T00:00:00Z"))
                    .check("T1", 4, at("2000-01-01T00:00:00Z"), t("05:55:00"));
            assertThat(s.results()).isEmpty();
            assertThat(s.outcomeOf("A")).isEqualTo(Outcome.NO_ARRIVAL);
        }

        @Test
        void largeUncalibratedEpochIsReconstructedInOnePass() {
            // 100 000 arrivals in one epoch whose only check is the LAST event: every arrival must use it.
            // Check: raw 2000-01-01T00:00 + 100000 s = true 06:00 + 100000 s, i.e. offset maps raw 00:00 -> 06:00.
            // Bird A's arrival is the first one (raw +1200 s) -> 06:20 -> 60000/1200 s = 3000.00.
            var s = new Scenario().bird("A", "L1", 60000).powerOn("T1", 0, at("2000-01-01T00:00:00Z"));
            Instant base = at("2000-01-01T00:00:00Z");
            s.arrival("T1", 1, "A", base.plusSeconds(1200));
            for (int i = 2; i <= 100_000; i++) {
                s.arrival("T1", i, "X", base.plusSeconds(1200 + i));
            }
            s.check("T1", 100_001, base.plusSeconds(100_000), t("06:00:00").plusSeconds(100_000));
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void offsetNeverCrossesPowerOn() {
            // epoch 1 calibrated (+6h vs 2000-01-01 base); epoch 2 has no check -> arrival there unresolved
            var s = new Scenario().bird("A", "L1", 60000).bird("B", "L2", 60000)
                    .powerOn("T1", 1, at("2000-01-01T00:00:00Z"))
                    .check("T1", 2, at("2000-01-01T00:10:00Z"), t("06:10:00"))
                    .arrival("T1", 3, "A", at("2000-01-01T00:20:00Z"))   // 06:20 -> 3000.00
                    .powerOn("T1", 4, at("2000-01-01T00:00:00Z"))
                    .arrival("T1", 5, "B", at("2000-01-01T00:30:00Z"));  // would be 06:30 if offset leaked
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void multipleResetsEachUseOwnCheck() {
            // epoch1: offset maps 2000-01-01T00:00 -> 06:00 ; A arrives raw 00:20 -> 06:20 (60000/1200 s -> 3000.00)
            // epoch2: reset again, check raw 00:05 = 06:45 ; B arrives raw 00:00 (before check) -> 06:40 (2400 s)
            //         96000*60/2400 = 2400.00
            var s = new Scenario().bird("A", "L1", 60000).bird("B", "L2", 96000)
                    .powerOn("T1", 1, at("2000-01-01T00:00:00Z"))
                    .arrival("T1", 2, "A", at("2000-01-01T00:20:00Z"))
                    .check("T1", 3, at("2000-01-01T00:30:00Z"), t("06:30:00"))
                    .powerOn("T1", 4, at("1999-12-31T23:59:00Z"))
                    .arrival("T1", 5, "B", at("2000-01-01T00:00:00Z"))
                    .check("T1", 6, at("2000-01-01T00:05:00Z"), t("06:45:00"));
            assertThat(s.results()).containsExactly("A=3000.00", "B=2400.00");
        }

        @Test
        void timersAreIndependent() {
            // T2's calibration must not affect T1's uncalibrated epoch
            var s = new Scenario().bird("A", "L1", 60000).bird("B", "L2", 60000)
                    .powerOn("T1", 1, at("2000-01-01T00:00:00Z"))
                    .arrival("T1", 2, "A", at("2000-01-01T00:20:00Z"))
                    .powerOn("T2", 1, at("2000-01-01T00:00:00Z"))
                    .check("T2", 2, at("2000-01-01T00:00:00Z"), t("06:00:00"))
                    .arrival("T2", 3, "B", at("2000-01-01T00:20:00Z"));
            assertThat(s.results()).containsExactly("B=3000.00");
        }

        @Test
        void seqOrderNotClockOrderDefinesEpochs() {
            // Raw clocks go backwards at the reset; only seq says which epoch an event is in.
            // seq 1 raw 06:20 is epoch 0 (trusted). Check seq 4: raw 05:10 = true 06:40 -> offset +1h30,
            // so seq 3 raw 05:00 -> 06:30, a repeat after 06:20. Sorting by raw clock would wrongly make 05:00 "first".
            // First entry 06:20 -> 60000/1200 s = 3000.00
            var s = new Scenario().bird("A", "L1", 60000)
                    .arrival("T1", 1, "A", t("06:20:00"))
                    .powerOn("T1", 2, t("04:55:00"))
                    .arrival("T1", 3, "A", t("05:00:00"))
                    .check("T1", 4, t("05:10:00"), t("06:40:00"));
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void disagreeingChecksUseNearestPrecedingCheck() {
            // check seq 2: offset maps raw 00:00 -> 06:00 ; check seq 4: says raw 00:30 = 06:50 (+20 min disagreement)
            // A at seq 3 raw 00:20 uses preceding check -> 06:20 -> 3000.00
            // B at seq 5 raw 00:40 uses check seq 4 -> 07:00 -> 3600 s, 90000*60/3600 = 1500.00
            var s = new Scenario().bird("A", "L1", 60000).bird("B", "L2", 90000)
                    .powerOn("T1", 1, at("2000-01-01T00:00:00Z"))
                    .check("T1", 2, at("2000-01-01T00:00:00Z"), t("06:00:00"))
                    .arrival("T1", 3, "A", at("2000-01-01T00:20:00Z"))
                    .check("T1", 4, at("2000-01-01T00:30:00Z"), t("06:50:00"))
                    .arrival("T1", 5, "B", at("2000-01-01T00:40:00Z"));
            assertThat(s.results()).containsExactly("A=3000.00", "B=1500.00");
            assertThat(s.compute().anomalies()).anyMatch(a -> a.contains("disagree"));
        }

        @Test
        void unresolvedArrivalThatMayBeFirstMakesResultProvisional() {
            // T1 (never reset) records A at 06:30. T2 was reset and never calibrated; it also recorded A.
            // That unresolved arrival could be earlier -> scored on 06:30 (60000/1800 s = 2000.00), flagged provisional.
            var s = new Scenario().bird("A", "L1", 60000)
                    .arrival("T1", 1, "A", t("06:30:00"))
                    .powerOn("T2", 1, at("2000-01-01T00:00:00Z"))
                    .arrival("T2", 2, "A", at("2000-01-01T00:10:00Z"));
            assertThat(s.results()).containsExactly("A=2000.00");
            assertThat(s.outcomeOf("A")).isEqualTo(Outcome.ARRIVED_PROVISIONAL);
        }

        @Test
        void unresolvedArrivalProvablyAfterFirstIsNotProvisional() {
            // T2 resolved event at 06:40 (epoch 0) precedes the reset by seq -> its later unresolved arrival is >= 06:40,
            // so it cannot beat A's first entry 06:20 -> 60000/1200 s = 3000.00
            var s = new Scenario().bird("A", "L1", 60000)
                    .arrival("T1", 1, "A", t("06:20:00"))
                    .arrival("T2", 1, "X", t("06:40:00"))
                    .powerOn("T2", 2, at("2000-01-01T00:00:00Z"))
                    .arrival("T2", 3, "A", at("2000-01-01T00:10:00Z"));
            assertThat(s.results()).containsExactly("A=3000.00");
            assertThat(s.outcomeOf("A")).isEqualTo(Outcome.ARRIVED);
        }

        @Test
        void unresolvedArrivalProvablyBeforeReleaseIsNotProvisional() {
            // T1: reset (uncalibrated) arrival of A, then a later epoch calibrated with an event at 05:55 (< release)
            // -> the unresolved arrival happened before 05:55, i.e. before release. A's 06:20 counts.
            var s = new Scenario().bird("A", "L1", 60000)
                    .powerOn("T1", 1, at("2000-01-01T00:00:00Z"))
                    .arrival("T1", 2, "A", at("2000-01-01T00:01:00Z"))
                    .powerOn("T1", 3, at("2000-01-01T00:00:00Z"))
                    .check("T1", 4, at("2000-01-01T00:00:00Z"), t("05:55:00"))
                    .arrival("T1", 5, "A", at("2000-01-01T00:25:00Z")); // 06:20
            assertThat(s.results()).containsExactly("A=3000.00");
            assertThat(s.outcomeOf("A")).isEqualTo(Outcome.ARRIVED);
        }
    }

    @Nested
    class RingIdentityRules {
        @Test
        void arrivalUnderNewRingCountsForRegisteredOldRing_chainInAnyOrder() {
            // entered as A; timer reads C; replacements arrive reversed and duplicated
            var s = new Scenario().bird("A", "L1", 60000)
                    .arrival("T1", 1, "C", t("06:20:00"))
                    .replaced("B", "C").replaced("A", "B").replaced("B", "C");
            assertThat(s.results()).containsExactly("A=3000.00");
        }

        @Test
        void entryWithNewRingMatchesArrivalUnderOldRing() {
            var s = new Scenario().bird("B", "L1", 60000)
                    .arrival("T1", 1, "A", t("06:20:00")).replaced("A", "B");
            assertThat(s.results()).containsExactly("B=3000.00");
        }

        @Test
        void missingReplacementMeansNoMatch() {
            var s = new Scenario().bird("A", "L1", 60000).arrival("T1", 1, "B", t("06:20:00"));
            assertThat(s.results()).isEmpty();
        }

        @Test
        void cycleDoesNotBreakAndIsReported() {
            var s = new Scenario().bird("A", "L1", 60000)
                    .arrival("T1", 1, "B", t("06:20:00"))
                    .replaced("A", "B").replaced("B", "A");
            assertThat(s.results()).containsExactly("A=3000.00");
            assertThat(s.compute().anomalies()).isNotEmpty();
        }

        @Test
        void twoEntriesOfSameBirdNeverShareAnArrival() {
            // A and B are linked; both entered. Exact-ring arrivals go to their own entry; C (linked to both) is ambiguous.
            var s = new Scenario().bird("A", "L1", 60000).bird("B", "L2", 30000)
                    .arrival("T1", 1, "C", t("06:05:00"))
                    .arrival("T1", 2, "A", t("06:20:00"))   // 3000.00
                    .arrival("T2", 1, "B", t("06:20:00"))   // 30000/1200 s -> 1500.00
                    .replaced("A", "B").replaced("B", "C");
            assertThat(s.results()).containsExactly("A=3000.00", "B=1500.00");
        }
    }
}

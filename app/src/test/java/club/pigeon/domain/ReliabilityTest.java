package club.pigeon.domain;

import club.pigeon.domain.Events.Entry;
import club.pigeon.domain.Events.RaceRegistered;
import club.pigeon.domain.Events.RingReplaced;
import club.pigeon.domain.Events.TimerEvent;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ReliabilityTest {

    static Instant at(String iso) {
        return Instant.parse(iso);
    }

    static ResultEngine.Computation race(String id, String day, List<Entry> entries, List<TimerEvent> timer,
                                         List<RingReplaced> rings) {
        Map<String, BigDecimal> distances = Map.of("L1", BigDecimal.valueOf(60000));
        return ResultEngine.compute(new RaceRegistered(id, at(day + "T06:00:00Z"), entries, distances), timer, rings);
    }

    @Test
    void ringReplacementAcrossRacesKeepsOneHistory() {
        // Race 1: bird entered as OLD, arrives 06:20 -> 3000.00. Race 2: entered as NEW, arrives 06:30 -> 2000.00.
        // Race 3: entered as NEW, no arrival. One bird: 3 races, 2 arrived, 1 not observed, avg (3000+2000)/2 = 2500.00
        List<RingReplaced> rings = List.of(new RingReplaced("OLD", "NEW"));
        var r1 = race("R1", "2026-06-01", List.of(new Entry("OLD", "L1")),
                List.of(TimerEvent.arrival("T", 1, "R1", "OLD", at("2026-06-01T06:20:00Z"))), rings);
        var r2 = race("R2", "2026-06-02", List.of(new Entry("NEW", "L1")),
                List.of(TimerEvent.arrival("T", 2, "R2", "NEW", at("2026-06-02T06:30:00Z"))), rings);
        var r3 = race("R3", "2026-06-03", List.of(new Entry("NEW", "L1")), List.of(), rings);

        var all = Reliability.summarise(List.of(r1, r2, r3), rings);
        assertThat(all).hasSize(1);
        var b = all.get(0);
        assertThat(b.rings()).containsExactly("NEW", "OLD");
        assertThat(b.racesEntered()).isEqualTo(3);
        assertThat(b.racesArrived()).isEqualTo(2);
        assertThat(b.racesNoArrivalObserved()).isEqualTo(1);
        assertThat(b.racesUndetermined()).isZero();
        assertThat(b.arrivalRate()).isEqualByComparingTo("0.67");
        assertThat(b.averageSpeedMPerMin()).isEqualByComparingTo("2500.00");
    }

    @Test
    void linkedRingsEnteredTwiceInOneRaceCountOnce() {
        // OLD and NEW are the same bird; both entered in R1. Only OLD has an arrival -> one participation, arrived.
        List<RingReplaced> rings = List.of(new RingReplaced("OLD", "NEW"));
        var r1 = race("R1", "2026-06-01", List.of(new Entry("OLD", "L1"), new Entry("NEW", "L1")),
                List.of(TimerEvent.arrival("T", 1, "R1", "OLD", at("2026-06-01T06:20:00Z"))), rings);
        var b = Reliability.summarise(List.of(r1), rings).get(0);
        assertThat(b.racesEntered()).isEqualTo(1);
        assertThat(b.racesArrived()).isEqualTo(1);
        assertThat(b.racesNoArrivalObserved()).isZero();
        assertThat(b.racesWithLinkedDuplicateEntries()).isEqualTo(1);
        assertThat(b.averageSpeedMPerMin()).isEqualByComparingTo("3000.00");
    }

    @Test
    void twoScoredFlightsForOneBirdInOneRaceAreConflictingNotTwoFlights() {
        // Both linked entries got exact-ring arrivals (3000.00 and 2000.00): conflicting evidence ->
        // one participation, undetermined, no speed averaged.
        List<RingReplaced> rings = List.of(new RingReplaced("OLD", "NEW"));
        var r1 = race("R1", "2026-06-01", List.of(new Entry("OLD", "L1"), new Entry("NEW", "L1")),
                List.of(TimerEvent.arrival("T", 1, "R1", "OLD", at("2026-06-01T06:20:00Z")),
                        TimerEvent.arrival("T", 2, "R1", "NEW", at("2026-06-01T06:30:00Z"))), rings);
        var b = Reliability.summarise(List.of(r1), rings).get(0);
        assertThat(b.racesEntered()).isEqualTo(1);
        assertThat(b.racesArrived()).isZero();
        assertThat(b.racesUndetermined()).isEqualTo(1);
        assertThat(b.averageSpeedMPerMin()).isNull();
    }

    @Test
    void unresolvedClockIsUndeterminedNotNoArrival_andProvisionalIsCountedSeparately() {
        // R1: only arrival is in an uncalibrated epoch -> undetermined.
        // R2: resolved 06:30 (2000.00) plus an unresolved arrival that may be earlier -> provisional arrival.
        List<TimerEvent> t1 = new ArrayList<>(List.of(
                TimerEvent.powerOn("T1", 1, at("2000-01-01T00:00:00Z")),
                TimerEvent.arrival("T1", 2, "R1", "A", at("2000-01-01T00:20:00Z"))));
        var r1 = race("R1", "2026-06-01", List.of(new Entry("A", "L1")), t1, List.of());
        var r2 = race("R2", "2026-06-02", List.of(new Entry("A", "L1")), List.of(
                TimerEvent.arrival("T2", 1, "R2", "A", at("2026-06-02T06:30:00Z")),
                TimerEvent.powerOn("T3", 1, at("2000-01-01T00:00:00Z")),
                TimerEvent.arrival("T3", 2, "R2", "A", at("2000-01-01T00:10:00Z"))), List.of());
        var b = Reliability.summarise(List.of(r1, r2), List.of()).get(0);
        assertThat(b.racesEntered()).isEqualTo(2);
        assertThat(b.racesUndetermined()).isEqualTo(1);
        assertThat(b.racesNoArrivalObserved()).isZero();
        assertThat(b.racesArrived()).isEqualTo(1);
        assertThat(b.racesArrivedProvisional()).isEqualTo(1);
        assertThat(b.averageSpeedMPerMin()).isEqualByComparingTo("2000.00");
    }
}

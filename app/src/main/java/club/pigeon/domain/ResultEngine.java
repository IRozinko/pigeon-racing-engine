package club.pigeon.domain;

import club.pigeon.domain.Events.Entry;
import club.pigeon.domain.Events.RaceRegistered;
import club.pigeon.domain.Events.RingReplaced;
import club.pigeon.domain.Events.TimerEvent;
import club.pigeon.domain.Events.TimerEventType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Pure, deterministic race result calculation from the full set of accepted events.
 * No I/O; the result depends only on the event set, never on delivery order.
 */
public final class ResultEngine {

    private static final BigDecimal NANOS_PER_MINUTE = BigDecimal.valueOf(60_000_000_000L);
    /** Scale used for ranking. Far beyond any distinguishable difference for nanosecond durations. */
    private static final int RANKING_SCALE = 30;

    public enum Outcome {
        /** Has a valid first arrival after release. */
        ARRIVED,
        /**
         * No arrival evidence after release: nothing recorded for this race, or only entries that are resolved or
         * provably (by seq bounds) at/before release. Not proof that the bird is lost.
         */
        NO_ARRIVAL,
        /**
         * Arrivals were recorded, but none has a resolved time after release and at least one has an unresolved
         * clock that may be after release. Eligibility cannot be established yet; not in results.
         */
        UNDETERMINED_UNRESOLVED_CLOCK,
        /**
         * Deliberate best-available-evidence policy: scored on the earliest resolved arrival after release although
         * an arrival with an unresolved clock might be earlier. The mandatory result schema cannot carry uncertainty,
         * so the flag is visible only in diagnostics. A later clock_check can change the speed.
         */
        ARRIVED_PROVISIONAL,
        /** The entry's loft has no positive distance in distances_m. */
        NO_DISTANCE,
        /** Same ring entered twice in the race; only the first entry is scored. */
        DUPLICATE_ENTRY
    }

    public record EntryOutcome(String ring, String loftId, String bird, Outcome outcome, Instant arrivalTime,
                               BigDecimal speedExact, BigDecimal speedRounded, String detail) {
    }

    public record RaceResult(String ring, BigDecimal speedMPerMin) {
    }

    public record Computation(String raceId, List<RaceResult> results, List<EntryOutcome> entries,
                              List<String> anomalies) {
    }

    public static Computation compute(RaceRegistered race, List<TimerEvent> timerEvents,
                                      List<RingReplaced> replacements) {
        RingIdentity identity = new RingIdentity(replacements);
        List<String> anomalies = new ArrayList<>(identity.anomalies());

        Map<String, List<TimerEvent>> byTimer = timerEvents.stream()
                .collect(Collectors.groupingBy(TimerEvent::timerId, LinkedHashMap::new, Collectors.toList()));
        Map<String, ClockModel> clocks = new LinkedHashMap<>();
        byTimer.forEach((timer, events) -> {
            ClockModel model = new ClockModel(events);
            clocks.put(timer, model);
            anomalies.addAll(model.anomalies());
        });

        // Distinct entries in registration order; a repeated ring is scored once.
        Map<String, Entry> entries = new LinkedHashMap<>();
        List<EntryOutcome> outcomes = new ArrayList<>();
        for (Entry e : race.entries()) {
            if (entries.putIfAbsent(e.ring(), e) != null) {
                outcomes.add(new EntryOutcome(e.ring(), e.loftId(), identity.birdOf(e.ring()),
                        Outcome.DUPLICATE_ENTRY, null, null, null, "ring already entered in this race"));
            }
        }
        Map<String, List<String>> entriesByBird = new LinkedHashMap<>();
        entries.keySet().forEach(r -> entriesByBird.computeIfAbsent(identity.birdOf(r), k -> new ArrayList<>()).add(r));
        entriesByBird.forEach((bird, rings) -> {
            if (rings.size() > 1) {
                anomalies.add("entries %s are the same bird by ring replacements; only exact-ring arrivals are used for them"
                        .formatted(rings));
            }
        });

        // Assign every arrival of this race to at most one entry.
        Map<String, List<ClockModel.Resolved>> arrivalsByEntry = new LinkedHashMap<>();
        for (TimerEvent e : timerEvents) {
            if (e.type() != TimerEventType.ARRIVAL || !race.raceId().equals(e.raceId())) {
                continue;
            }
            String entryRing = matchEntry(e.ring(), entries, entriesByBird, identity);
            if (entryRing != null) {
                arrivalsByEntry.computeIfAbsent(entryRing, k -> new ArrayList<>())
                        .add(clocks.get(e.timerId()).get(e.seq()));
            }
        }

        Instant release = race.releaseAt();
        for (Entry entry : entries.values()) {
            List<ClockModel.Resolved> arrivals = arrivalsByEntry.getOrDefault(entry.ring(), List.of());
            outcomes.add(scoreEntry(entry, identity.birdOf(entry.ring()), arrivals, release, race.distances()));
        }

        List<RaceResult> results = outcomes.stream()
                .filter(o -> o.outcome() == Outcome.ARRIVED || o.outcome() == Outcome.ARRIVED_PROVISIONAL)
                .sorted(Comparator.comparing(EntryOutcome::speedExact).reversed()
                        .thenComparing(EntryOutcome::ring))
                .map(o -> new RaceResult(o.ring(), o.speedRounded()))
                .toList();
        return new Computation(race.raceId(), results, outcomes, List.copyOf(new TreeSet<>(anomalies)));
    }

    private static String matchEntry(String ring, Map<String, Entry> entries, Map<String, List<String>> entriesByBird,
                                     RingIdentity identity) {
        if (entries.containsKey(ring)) {
            return ring;
        }
        List<String> candidates = entriesByBird.getOrDefault(identity.birdOf(ring), List.of());
        return candidates.size() == 1 ? candidates.get(0) : null; // 0: unregistered, >1: ambiguous -> ignore
    }

    /** An unresolved event is provably at/before {@code t} if a later-seq resolved event of its timer is. */
    private static boolean provablyAtOrBefore(ClockModel.Resolved u, Instant t) {
        return u.upperBound() != null && !u.upperBound().isAfter(t);
    }

    private static EntryOutcome scoreEntry(Entry entry, String bird, List<ClockModel.Resolved> arrivals,
                                           Instant release, Map<String, BigDecimal> distances) {
        ClockModel.Resolved first = null;
        for (ClockModel.Resolved a : arrivals) {
            if (a.isResolved() && a.time().isAfter(release)
                    && (first == null || a.time().isBefore(first.time()))) {
                first = a;
            }
        }
        if (first == null) {
            long open = arrivals.stream().filter(a -> !a.isResolved() && !provablyAtOrBefore(a, release)).count();
            if (open > 0) {
                return new EntryOutcome(entry.ring(), entry.loftId(), bird, Outcome.UNDETERMINED_UNRESOLVED_CLOCK,
                        null, null, null, open + " arrival(s) with unresolved clock (no clock_check in their epoch)"
                        + " that may be after release");
            }
            return new EntryOutcome(entry.ring(), entry.loftId(), bird, Outcome.NO_ARRIVAL, null, null, null,
                    arrivals.isEmpty() ? "no arrival recorded for this race"
                            : "no arrival after release (recorded entries are at/before release)");
        }
        String doubt = null;
        for (ClockModel.Resolved u : arrivals) {
            if (u.isResolved()) {
                continue;
            }
            boolean provablyBeforeRelease = provablyAtOrBefore(u, release);
            boolean provablyAfterFirst = u.lowerBound() != null && !u.lowerBound().isBefore(first.time());
            if (!provablyBeforeRelease && !provablyAfterFirst) {
                doubt = "; PROVISIONAL: timer %s seq %d has an unresolved clock and might be an earlier first entry"
                        .formatted(u.event().timerId(), u.event().seq());
                break;
            }
        }
        BigDecimal distance = distances.get(entry.loftId());
        if (distance == null || distance.signum() <= 0) {
            return new EntryOutcome(entry.ring(), entry.loftId(), bird, Outcome.NO_DISTANCE, first.time(), null, null,
                    "no positive distance for loft " + entry.loftId());
        }
        Duration flight = Duration.between(release, first.time()); // > 0: arrival strictly after release
        BigDecimal denominator = BigDecimal.valueOf(flight.getSeconds()).multiply(BigDecimal.valueOf(1_000_000_000L))
                .add(BigDecimal.valueOf(flight.getNano())); // nanoseconds, no long overflow
        BigDecimal numerator = distance.multiply(NANOS_PER_MINUTE);
        BigDecimal exact = numerator.divide(denominator, RANKING_SCALE, RoundingMode.HALF_UP);
        BigDecimal rounded = numerator.divide(denominator, 2, RoundingMode.HALF_UP);
        return new EntryOutcome(entry.ring(), entry.loftId(), bird,
                doubt == null ? Outcome.ARRIVED : Outcome.ARRIVED_PROVISIONAL, first.time(), exact, rounded,
                "first entry after release via timer %s seq %d%s".formatted(first.event().timerId(),
                        first.event().seq(), doubt == null ? "" : doubt));
    }
}

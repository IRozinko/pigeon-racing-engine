package club.pigeon.domain;

import club.pigeon.domain.Events.RingReplaced;
import club.pigeon.domain.ResultEngine.Computation;
import club.pigeon.domain.ResultEngine.EntryOutcome;
import club.pigeon.domain.ResultEngine.Outcome;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Seasonal dispute "which bird is reliable and which one keeps getting lost".
 *
 * <p>Participation is counted once per (race_id, bird), where bird = ring identity reconciled through ring
 * replacements, so a bird that changed rings keeps one history and two linked entries in one race count once.
 * Per (race, bird) the outcomes of its entries are collapsed deterministically:
 * <ul>
 *   <li>exactly one arrived/provisional outcome: that flight;</li>
 *   <li>two or more arrived outcomes (linked rings entered twice, both scored): conflicting evidence -
 *       counted as undetermined, no speed used;</li>
 *   <li>otherwise undetermined (unresolved clock / no distance) wins over "no arrival observed".</li>
 * </ul>
 * Statistics are provisional: the protocol has no race-closing event, so "no arrival observed" never means "lost".
 * Provisional arrivals (ARRIVED_PROVISIONAL) count as arrivals and their speed enters the average; they are also
 * reported separately.
 */
public final class Reliability {

    private Reliability() {
    }

    public record BirdReliability(String bird, List<String> rings, int racesEntered, int racesArrived,
                                  int racesArrivedProvisional, int racesNoArrivalObserved, int racesUndetermined,
                                  int racesWithLinkedDuplicateEntries, BigDecimal arrivalRate,
                                  BigDecimal averageSpeedMPerMin) {
    }

    private enum Participation { ARRIVED, ARRIVED_PROVISIONAL, NO_ARRIVAL, UNDETERMINED }

    public static List<BirdReliability> summarise(List<Computation> races, List<RingReplaced> replacements) {
        RingIdentity identity = new RingIdentity(replacements);
        // bird -> race -> outcomes of that bird's entries in that race
        Map<String, Map<String, List<EntryOutcome>>> byBird = new TreeMap<>();
        for (Computation race : races) {
            for (EntryOutcome o : race.entries()) {
                if (o.outcome() != Outcome.DUPLICATE_ENTRY) {
                    byBird.computeIfAbsent(identity.birdOf(o.ring()), k -> new TreeMap<>())
                            .computeIfAbsent(race.raceId(), k -> new ArrayList<>()).add(o);
                }
            }
        }
        List<BirdReliability> out = new ArrayList<>();
        byBird.forEach((bird, perRace) -> {
            TreeSet<String> rings = new TreeSet<>();
            int arrived = 0, provisional = 0, missing = 0, undetermined = 0, linkedDuplicates = 0;
            BigDecimal speedSum = BigDecimal.ZERO;
            for (List<EntryOutcome> outcomes : perRace.values()) {
                outcomes.forEach(o -> rings.add(o.ring()));
                if (outcomes.size() > 1) {
                    linkedDuplicates++;
                }
                List<EntryOutcome> flights = outcomes.stream()
                        .filter(o -> o.outcome() == Outcome.ARRIVED || o.outcome() == Outcome.ARRIVED_PROVISIONAL)
                        .toList();
                Participation p;
                if (flights.size() == 1) {
                    p = flights.get(0).outcome() == Outcome.ARRIVED ? Participation.ARRIVED
                            : Participation.ARRIVED_PROVISIONAL;
                    speedSum = speedSum.add(flights.get(0).speedExact());
                } else if (flights.size() > 1
                        || outcomes.stream().anyMatch(o -> o.outcome() != Outcome.NO_ARRIVAL)) {
                    p = Participation.UNDETERMINED;
                } else {
                    p = Participation.NO_ARRIVAL;
                }
                switch (p) {
                    case ARRIVED -> arrived++;
                    case ARRIVED_PROVISIONAL -> {
                        arrived++;
                        provisional++;
                    }
                    case NO_ARRIVAL -> missing++;
                    case UNDETERMINED -> undetermined++;
                }
            }
            int entered = perRace.size();
            BigDecimal rate = BigDecimal.valueOf(arrived).divide(BigDecimal.valueOf(entered), 2, RoundingMode.HALF_UP);
            BigDecimal avg = arrived == 0 ? null
                    : speedSum.divide(BigDecimal.valueOf(arrived), 2, RoundingMode.HALF_UP);
            out.add(new BirdReliability(bird, List.copyOf(rings), entered, arrived, provisional, missing, undetermined,
                    linkedDuplicates, rate, avg));
        });
        out.sort(Comparator.comparing(BirdReliability::arrivalRate).reversed()
                .thenComparing(BirdReliability::racesEntered, Comparator.reverseOrder())
                .thenComparing(BirdReliability::bird));
        return out;
    }
}

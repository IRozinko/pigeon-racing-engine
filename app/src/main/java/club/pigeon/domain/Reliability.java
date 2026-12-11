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
 * Statistics are provisional: the protocol has no race-closing event, so a bird without a known arrival is
 * "not observed", never "lost". Birds are grouped by ring identity (ring replacements), so a bird that changed
 * rings keeps one history.
 */
public final class Reliability {

    private Reliability() {
    }

    public record BirdReliability(String bird, List<String> rings, int racesEntered, int racesArrived,
                                  int racesNoArrivalObserved, int racesUndetermined, BigDecimal arrivalRate,
                                  BigDecimal averageSpeedMPerMin) {
    }

    public static List<BirdReliability> summarise(List<Computation> races, List<RingReplaced> replacements) {
        RingIdentity identity = new RingIdentity(replacements);
        Map<String, List<EntryOutcome>> byBird = new TreeMap<>();
        for (Computation race : races) {
            for (EntryOutcome o : race.entries()) {
                if (o.outcome() != Outcome.DUPLICATE_ENTRY) {
                    byBird.computeIfAbsent(identity.birdOf(o.ring()), k -> new ArrayList<>()).add(o);
                }
            }
        }
        List<BirdReliability> out = new ArrayList<>();
        byBird.forEach((bird, outcomes) -> {
            TreeSet<String> rings = new TreeSet<>();
            outcomes.forEach(o -> rings.add(o.ring()));
            int arrived = 0, missing = 0, undetermined = 0;
            BigDecimal speedSum = BigDecimal.ZERO;
            for (EntryOutcome o : outcomes) {
                switch (o.outcome()) {
                    case ARRIVED, ARRIVED_PROVISIONAL -> {
                        arrived++;
                        speedSum = speedSum.add(o.speedExact());
                    }
                    case NO_ARRIVAL -> missing++;
                    default -> undetermined++;
                }
            }
            int entered = outcomes.size();
            BigDecimal rate = BigDecimal.valueOf(arrived).divide(BigDecimal.valueOf(entered), 2, RoundingMode.HALF_UP);
            BigDecimal avg = arrived == 0 ? null
                    : speedSum.divide(BigDecimal.valueOf(arrived), 2, RoundingMode.HALF_UP);
            out.add(new BirdReliability(bird, List.copyOf(rings), entered, arrived, missing, undetermined, rate, avg));
        });
        out.sort(Comparator.comparing(BirdReliability::arrivalRate).reversed()
                .thenComparing(BirdReliability::racesEntered, Comparator.reverseOrder())
                .thenComparing(BirdReliability::bird));
        return out;
    }
}

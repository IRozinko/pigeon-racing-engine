package club.pigeon.store;

import club.pigeon.domain.Events.RaceRegistered;
import club.pigeon.domain.Events.RingReplaced;
import club.pigeon.domain.Events.TimerEvent;
import club.pigeon.domain.Reliability;
import club.pigeon.domain.ResultEngine;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Loads events inside one REPEATABLE READ snapshot and hands them to the pure domain engine.
 * Nothing is cached or projected: every query reflects exactly the set of accepted events.
 */
@Service
public class RaceQueryService {

    private final EventStore store;

    public RaceQueryService(EventStore store) {
        this.store = store;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<ResultEngine.Computation> computeRace(String raceId) {
        return store.findRace(raceId).map(race -> ResultEngine.compute(race,
                store.timerHistoriesForRace(raceId), store.allRingReplacements()));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Reliability.BirdReliability> seasonReliability() {
        List<RingReplaced> replacements = store.allRingReplacements();
        List<TimerEvent> all = store.allTimerEvents();
        Map<String, List<TimerEvent>> byTimer = all.stream()
                .collect(Collectors.groupingBy(TimerEvent::timerId));
        List<ResultEngine.Computation> computations = new ArrayList<>();
        for (RaceRegistered race : store.allRaces()) {
            List<TimerEvent> relevant = byTimer.values().stream()
                    .filter(events -> events.stream().anyMatch(e -> race.raceId().equals(e.raceId())))
                    .flatMap(List::stream)
                    .toList();
            computations.add(ResultEngine.compute(race, relevant, replacements));
        }
        return Reliability.summarise(computations, replacements);
    }
}

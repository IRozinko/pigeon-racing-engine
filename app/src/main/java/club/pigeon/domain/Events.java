package club.pigeon.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Protocol events after structural validation. Value equality is the semantic idempotency rule. */
public final class Events {
    private Events() {
    }

    public sealed interface Event permits RaceRegistered, TimerEvent, RingReplaced {
    }

    public record Entry(String ring, String loftId) {
        public Entry {
            Objects.requireNonNull(ring);
            Objects.requireNonNull(loftId);
        }
    }

    /** {@code distances} values are normalised with {@link BigDecimal#stripTrailingZeros()} so 1000 equals 1000.0. */
    public record RaceRegistered(String raceId, Instant releaseAt, List<Entry> entries,
                                 Map<String, BigDecimal> distances) implements Event {
        public RaceRegistered {
            entries = List.copyOf(entries);
            distances = Map.copyOf(distances);
        }
    }

    public enum TimerEventType { ARRIVAL, POWER_ON, CLOCK_CHECK }

    /**
     * Any event emitted by a timer. {@code raceId}/{@code ring} are set for arrivals only,
     * {@code trueTime} for clock checks only. {@code clock} is the timer's own (possibly wrong) clock.
     */
    public record TimerEvent(TimerEventType type, String timerId, long seq, String raceId, String ring,
                             Instant clock, Instant trueTime) implements Event {
        public static TimerEvent arrival(String timerId, long seq, String raceId, String ring, Instant clock) {
            return new TimerEvent(TimerEventType.ARRIVAL, timerId, seq, raceId, ring, clock, null);
        }

        public static TimerEvent powerOn(String timerId, long seq, Instant clock) {
            return new TimerEvent(TimerEventType.POWER_ON, timerId, seq, null, null, clock, null);
        }

        public static TimerEvent clockCheck(String timerId, long seq, Instant clock, Instant trueTime) {
            return new TimerEvent(TimerEventType.CLOCK_CHECK, timerId, seq, null, null, clock, trueTime);
        }
    }

    public record RingReplaced(String oldRing, String newRing) implements Event {
    }
}

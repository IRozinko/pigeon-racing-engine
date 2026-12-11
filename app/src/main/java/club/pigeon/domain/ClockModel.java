package club.pigeon.domain;

import club.pigeon.domain.Events.TimerEvent;
import club.pigeon.domain.Events.TimerEventType;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reconstructs real time for the events of ONE timer.
 *
 * <ul>
 *   <li>Chronology is {@code seq} order. HTTP order and raw clock values are never used for ordering.</li>
 *   <li>Epoch 0 = events before the first {@code power_on}; the protocol says the clock is correct there (offset 0).</li>
 *   <li>Each {@code power_on} starts a new epoch (it belongs to the epoch it opens).</li>
 *   <li>In epoch &gt;= 1 an event uses the offset {@code true_time - clock} of the nearest {@code clock_check} of the
 *       same epoch preceding it by seq (or itself), else the nearest following one. No check: unresolved.</li>
 * </ul>
 *
 * Unresolved events still get bounds: since seq is chronological, the real time lies between the latest
 * resolved time before it and the earliest resolved time after it (same timer).
 */
public final class ClockModel {

    /** {@code time} is null when unresolved. {@code lowerBound}/{@code upperBound} may be null (unbounded). */
    public record Resolved(TimerEvent event, int epoch, Instant time, Instant lowerBound, Instant upperBound) {
        public boolean isResolved() {
            return time != null;
        }
    }

    private final Map<Long, Resolved> bySeq = new HashMap<>();
    private final List<String> anomalies = new ArrayList<>();

    public ClockModel(List<TimerEvent> timerEvents) {
        List<TimerEvent> events = new ArrayList<>(timerEvents);
        events.sort(Comparator.comparingLong(TimerEvent::seq));

        int n = events.size();
        int[] epochOf = new int[n];
        int epoch = 0;
        for (int i = 0; i < n; i++) {
            if (events.get(i).type() == TimerEventType.POWER_ON) {
                epoch++;
            }
            epochOf[i] = epoch;
        }

        // Nearest check by seq inside the same epoch, in two linear passes (O(n) after the O(n log n) sort):
        // preceding (or the event itself) wins, otherwise the nearest following one.
        Duration[] precedingOffset = new Duration[n];
        Duration current = null;
        for (int i = 0; i < n; i++) {
            if (i > 0 && epochOf[i] != epochOf[i - 1]) {
                current = null;
            }
            if (events.get(i).type() == TimerEventType.CLOCK_CHECK) {
                current = offset(events.get(i));
            }
            precedingOffset[i] = current;
        }
        Duration[] followingOffset = new Duration[n];
        current = null;
        for (int i = n - 1; i >= 0; i--) {
            followingOffset[i] = current;
            if (events.get(i).type() == TimerEventType.CLOCK_CHECK) {
                current = offset(events.get(i));
            }
            if (i > 0 && epochOf[i] != epochOf[i - 1]) {
                current = null;
            }
        }

        Instant[] time = new Instant[n];
        for (int i = 0; i < n; i++) {
            TimerEvent e = events.get(i);
            if (epochOf[i] == 0) {
                time[i] = e.clock();
                if (e.type() == TimerEventType.CLOCK_CHECK && !e.clock().equals(e.trueTime())) {
                    anomalies.add("timer %s seq %d: clock_check before any power_on shows offset %s; protocol says the clock is correct before the first power loss (possible undelivered power_on)"
                            .formatted(e.timerId(), e.seq(), offset(e)));
                }
                continue;
            }
            Duration off = precedingOffset[i] != null ? precedingOffset[i] : followingOffset[i];
            time[i] = off == null ? null : e.clock().plus(off);
        }
        reportDisagreeingChecks(events, epochOf);

        // prefix max / suffix min of resolved times give bounds for unresolved events
        Instant[] lower = new Instant[n];
        Instant running = null;
        for (int i = 0; i < n; i++) {
            lower[i] = running;
            if (time[i] != null && (running == null || time[i].isAfter(running))) {
                running = time[i];
            }
        }
        Instant[] upper = new Instant[n];
        running = null;
        for (int i = n - 1; i >= 0; i--) {
            upper[i] = running;
            if (time[i] != null && (running == null || time[i].isBefore(running))) {
                running = time[i];
            }
        }
        for (int i = 0; i < n; i++) {
            TimerEvent e = events.get(i);
            bySeq.put(e.seq(), new Resolved(e, epochOf[i], time[i], lower[i], upper[i]));
        }
    }

    private static Duration offset(TimerEvent check) {
        return Duration.between(check.clock(), check.trueTime());
    }

    private void reportDisagreeingChecks(List<TimerEvent> events, int[] epochOf) {
        Map<Integer, Duration> first = new HashMap<>();
        for (int i = 0; i < events.size(); i++) {
            TimerEvent e = events.get(i);
            if (e.type() != TimerEventType.CLOCK_CHECK || epochOf[i] == 0) {
                continue;
            }
            Duration prev = first.putIfAbsent(epochOf[i], offset(e));
            if (prev != null && !prev.equals(offset(e))) {
                anomalies.add("timer %s epoch %d: clock_checks disagree (%s vs %s at seq %d); nearest preceding check is used"
                        .formatted(e.timerId(), epochOf[i], prev, offset(e), e.seq()));
            }
        }
    }

    public Resolved get(long seq) {
        return bySeq.get(seq);
    }

    public List<String> anomalies() {
        return List.copyOf(anomalies);
    }
}

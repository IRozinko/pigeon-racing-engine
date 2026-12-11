package club.pigeon.store;

import club.pigeon.domain.Events.Event;
import club.pigeon.domain.Events.RaceRegistered;
import club.pigeon.domain.Events.RingReplaced;
import club.pigeon.domain.Events.TimerEvent;
import club.pigeon.ingest.EventParser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Append-only PostgreSQL event store. Uniqueness is enforced by primary keys; {@code ON CONFLICT DO NOTHING}
 * makes concurrent identical submissions safe without application-level locking.
 */
@Repository
public class EventStore {

    public enum InsertOutcome { CREATED, DUPLICATE, CONFLICT }

    private final JdbcTemplate jdbc;
    private final EventParser parser;

    public EventStore(JdbcTemplate jdbc, EventParser parser) {
        this.jdbc = jdbc;
        this.parser = parser;
    }

    /** Each insert is its own auto-committed statement: the event is durable before the caller returns. */
    public InsertOutcome append(Event event, String payload) {
        return switch (event) {
            case TimerEvent t -> insert(t,
                    "INSERT INTO timer_event (timer_id, seq, type, race_id, payload) VALUES (?, ?, ?, ?, ?::jsonb) ON CONFLICT DO NOTHING",
                    "SELECT payload::text FROM timer_event WHERE timer_id = ? AND seq = ?",
                    new Object[]{t.timerId(), t.seq(), t.type().name().toLowerCase(), t.raceId(), payload},
                    new Object[]{t.timerId(), t.seq()});
            case RaceRegistered r -> insert(r,
                    "INSERT INTO race (race_id, payload) VALUES (?, ?::jsonb) ON CONFLICT DO NOTHING",
                    "SELECT payload::text FROM race WHERE race_id = ?",
                    new Object[]{r.raceId(), payload},
                    new Object[]{r.raceId()});
            case RingReplaced rr -> insert(rr,
                    "INSERT INTO ring_replacement (old_ring, new_ring, payload) VALUES (?, ?, ?::jsonb) ON CONFLICT DO NOTHING",
                    "SELECT payload::text FROM ring_replacement WHERE old_ring = ? AND new_ring = ?",
                    new Object[]{rr.oldRing(), rr.newRing(), payload},
                    new Object[]{rr.oldRing(), rr.newRing()});
        };
    }

    private InsertOutcome insert(Event event, String insertSql, String selectSql, Object[] insertArgs,
                                 Object[] keyArgs) {
        if (jdbc.update(insertSql, insertArgs) == 1) {
            return InsertOutcome.CREATED;
        }
        // Key already taken: same semantic content -> idempotent retry; otherwise first accepted wins.
        String existing = jdbc.queryForObject(selectSql, String.class, keyArgs);
        return parser.parse(existing).equals(event) ? InsertOutcome.DUPLICATE : InsertOutcome.CONFLICT;
    }

    public Optional<RaceRegistered> findRace(String raceId) {
        return jdbc.queryForList("SELECT payload::text FROM race WHERE race_id = ?", String.class, raceId)
                .stream().findFirst().map(p -> (RaceRegistered) parser.parse(p));
    }

    public List<RaceRegistered> allRaces() {
        return jdbc.queryForList("SELECT payload::text FROM race ORDER BY race_id", String.class)
                .stream().map(p -> (RaceRegistered) parser.parse(p)).toList();
    }

    /** Full history of every timer that recorded at least one arrival for the race. */
    public List<TimerEvent> timerHistoriesForRace(String raceId) {
        return jdbc.queryForList("""
                        SELECT payload::text FROM timer_event
                        WHERE timer_id IN (SELECT timer_id FROM timer_event WHERE type = 'arrival' AND race_id = ?)
                        ORDER BY timer_id, seq""", String.class, raceId)
                .stream().map(p -> (TimerEvent) parser.parse(p)).toList();
    }

    public List<TimerEvent> allTimerEvents() {
        return jdbc.queryForList("SELECT payload::text FROM timer_event ORDER BY timer_id, seq", String.class)
                .stream().map(p -> (TimerEvent) parser.parse(p)).toList();
    }

    public List<RingReplaced> allRingReplacements() {
        return jdbc.queryForList("SELECT payload::text FROM ring_replacement ORDER BY old_ring, new_ring", String.class)
                .stream().map(p -> (RingReplaced) parser.parse(p)).toList();
    }
}

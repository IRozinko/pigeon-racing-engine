package club.pigeon.api;

import club.pigeon.domain.Events.Event;
import club.pigeon.domain.Reliability;
import club.pigeon.domain.ResultEngine;
import club.pigeon.ingest.EventParser;
import club.pigeon.ingest.EventParser.InvalidEventException;
import club.pigeon.store.EventStore;
import club.pigeon.store.RaceQueryService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class ApiController {

    private final EventParser parser;
    private final EventStore store;
    private final RaceQueryService queries;
    private final JdbcTemplate jdbc;

    public ApiController(EventParser parser, EventStore store, RaceQueryService queries, JdbcTemplate jdbc) {
        this.parser = parser;
        this.store = store;
        this.queries = queries;
        this.jdbc = jdbc;
    }

    /**
     * Mandatory protocol endpoint. The raw body is read from the servlet stream, so any Content-Type works
     * (including curl's default form-urlencoded, which Spring's @RequestBody would rebuild from parameters).
     * 201 new, 200 identical retry, 409 same identity with different content (first accepted wins), 400 malformed.
     */
    @PostMapping("/events")
    public ResponseEntity<Map<String, String>> ingest(HttpServletRequest request) throws IOException {
        String body = new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (body.isBlank()) {
            throw new InvalidEventException("empty body");
        }
        Event event = parser.parse(body);
        return switch (store.append(event, body)) {
            case CREATED -> ResponseEntity.status(HttpStatus.CREATED).body(Map.of("status", "accepted"));
            case DUPLICATE -> ResponseEntity.ok(Map.of("status", "duplicate"));
            case CONFLICT -> ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error",
                    "an event with the same identity but different content was accepted earlier; it is kept"));
        };
    }

    /** Mandatory protocol endpoint: bare array of {ring, speed_m_per_min}, fastest first. */
    @GetMapping("/races/{raceId}/results")
    public ResponseEntity<?> results(@PathVariable String raceId) {
        return queries.computeRace(raceId)
                .<ResponseEntity<?>>map(c -> ResponseEntity.ok(c.results().stream().map(r -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ring", r.ring());
                    row.put("speed_m_per_min", r.speedMPerMin());
                    return row;
                }).toList()))
                .orElseGet(() -> notFound(raceId));
    }

    /** Explains every entry's outcome (arrived, provisional, undetermined because of an unresolved clock, ...). */
    @GetMapping("/races/{raceId}/diagnostics")
    public ResponseEntity<?> diagnostics(@PathVariable String raceId) {
        return queries.computeRace(raceId)
                .<ResponseEntity<?>>map(c -> ResponseEntity.ok(Map.of(
                        "race_id", c.raceId(),
                        "entries", c.entries().stream().map(ApiController::entryView).toList(),
                        "anomalies", c.anomalies())))
                .orElseGet(() -> notFound(raceId));
    }

    /** Seasonal dispute: bird reliability (provisional, see docs/DECISIONS.md). */
    @GetMapping("/birds/reliability")
    public List<Map<String, Object>> reliability() {
        return queries.seasonReliability().stream().map(ApiController::reliabilityView).toList();
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        jdbc.queryForObject("SELECT 1", Integer.class);
        return Map.of("status", "UP");
    }

    @ExceptionHandler(InvalidEventException.class)
    public ResponseEntity<Map<String, String>> invalid(InvalidEventException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    private static ResponseEntity<Map<String, String>> notFound(String raceId) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "unknown race: " + raceId));
    }

    private static Map<String, Object> entryView(ResultEngine.EntryOutcome o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ring", o.ring());
        m.put("loft_id", o.loftId());
        m.put("bird", o.bird());
        m.put("outcome", o.outcome().name());
        m.put("arrival_time", o.arrivalTime() == null ? null : o.arrivalTime().toString());
        m.put("speed_m_per_min", o.speedRounded());
        m.put("detail", o.detail());
        return m;
    }

    private static Map<String, Object> reliabilityView(Reliability.BirdReliability b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bird", b.bird());
        m.put("rings", b.rings());
        m.put("races_entered", b.racesEntered());
        m.put("races_arrived", b.racesArrived());
        m.put("races_arrived_provisional", b.racesArrivedProvisional());
        m.put("races_no_arrival_observed", b.racesNoArrivalObserved());
        m.put("races_undetermined", b.racesUndetermined());
        m.put("races_with_linked_duplicate_entries", b.racesWithLinkedDuplicateEntries());
        m.put("arrival_rate", b.arrivalRate());
        m.put("average_speed_m_per_min", b.averageSpeedMPerMin());
        return m;
    }
}

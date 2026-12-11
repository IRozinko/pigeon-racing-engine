package club.pigeon.ingest;

import club.pigeon.domain.Events.Entry;
import club.pigeon.domain.Events.Event;
import club.pigeon.domain.Events.RaceRegistered;
import club.pigeon.domain.Events.RingReplaced;
import club.pigeon.domain.Events.TimerEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Structural validation of one protocol event. Only fields required by TASK.md are required; unknown fields are
 * ignored. Validation never depends on other events (a race may arrive after its arrivals).
 */
public final class EventParser {

    /** Decimals are read as BigDecimal so that distances are never rounded through binary doubles. */
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Sanity range for timestamps; keeps date arithmetic far from Instant limits. Reset clocks (e.g. 2000) fit. */
    private static final Instant MIN_TIME = Instant.parse("1900-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("2200-01-01T00:00:00Z");

    public static final class InvalidEventException extends RuntimeException {
        public InvalidEventException(String message) {
            super(message);
        }
    }

    public Event parse(String json) {
        JsonNode node;
        try {
            node = mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new InvalidEventException("body is not valid JSON");
        }
        if (node == null || !node.isObject()) {
            throw new InvalidEventException("body must be a JSON object");
        }
        if (json.contains("\\u0000") || json.indexOf('\u0000') >= 0) {
            throw new InvalidEventException("NUL characters are not allowed"); // PostgreSQL jsonb cannot store them
        }
        String type = text(node, "type");
        return switch (type) {
            case "race" -> parseRace(node);
            // race_id null/absent is tolerated (stored, never scored): a timer records entries outside races too
            case "arrival" -> TimerEvent.arrival(text(node, "timer_id"), seq(node), optionalText(node, "race_id"),
                    text(node, "ring"), instant(node, "clock"));
            case "power_on" -> TimerEvent.powerOn(text(node, "timer_id"), seq(node), instant(node, "clock"));
            case "clock_check" -> TimerEvent.clockCheck(text(node, "timer_id"), seq(node), instant(node, "clock"),
                    instant(node, "true_time"));
            case "ring_replaced" -> {
                String oldRing = text(node, "old_ring");
                String newRing = text(node, "new_ring");
                if (oldRing.equals(newRing)) {
                    throw new InvalidEventException("old_ring and new_ring must differ");
                }
                yield new RingReplaced(oldRing, newRing);
            }
            default -> throw new InvalidEventException("unknown event type: " + type);
        };
    }

    private RaceRegistered parseRace(JsonNode node) {
        String raceId = text(node, "race_id");
        Instant releaseAt = instant(node, "release_at");
        JsonNode entriesNode = node.get("entries");
        if (entriesNode == null || !entriesNode.isArray()) {
            throw new InvalidEventException("entries must be an array");
        }
        List<Entry> entries = new ArrayList<>();
        for (JsonNode e : entriesNode) {
            if (!e.isObject()) {
                throw new InvalidEventException("each entry must be an object {ring, loft_id}");
            }
            entries.add(new Entry(text(e, "ring"), text(e, "loft_id")));
        }
        JsonNode distancesNode = node.get("distances_m");
        if (distancesNode == null || !distancesNode.isObject()) {
            throw new InvalidEventException("distances_m must be an object loft_id -> meters");
        }
        Map<String, BigDecimal> distances = new HashMap<>();
        for (Map.Entry<String, JsonNode> d : distancesNode.properties()) {
            JsonNode v = d.getValue();
            BigDecimal meters;
            if (v.isNumber()) {
                meters = v.decimalValue();
            } else if (v.isTextual()) {
                try {
                    meters = new BigDecimal(v.asText().trim());
                } catch (NumberFormatException ex) {
                    throw new InvalidEventException("distances_m." + d.getKey() + " must be a number");
                }
            } else {
                throw new InvalidEventException("distances_m." + d.getKey() + " must be a number");
            }
            distances.put(d.getKey(), meters.stripTrailingZeros());
        }
        return new RaceRegistered(raceId, releaseAt, entries, distances);
    }

    /** Identifiers are accepted as JSON strings or integers (normalised to text). */
    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            throw new InvalidEventException("missing field: " + field);
        }
        if (!(v.isTextual() || v.isIntegralNumber())) {
            throw new InvalidEventException(field + " must be a string");
        }
        String s = v.asText();
        if (s.isBlank()) {
            throw new InvalidEventException(field + " must not be empty");
        }
        return s;
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : text(node, field);
    }

    private static long seq(JsonNode node) {
        JsonNode v = node.get("seq");
        if (v == null || v.isNull()) {
            throw new InvalidEventException("missing field: seq");
        }
        if (v.isIntegralNumber() && v.canConvertToLong()) {
            return v.longValue();
        }
        if (v.isNumber()) { // 4.0 or 1e2: accept integral values only
            try {
                return v.decimalValue().longValueExact();
            } catch (ArithmeticException ignored) {
                // fall through
            }
        }
        if (v.isTextual()) {
            try {
                return Long.parseLong(v.asText().trim());
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        throw new InvalidEventException("seq must be an integer");
    }

    static Instant instant(JsonNode node, String field) {
        String s = text(node, field).trim();
        Instant t;
        try {
            t = Instant.parse(s); // ISO-8601 with Z or offset, any fraction digits
        } catch (DateTimeParseException e) {
            try {
                t = LocalDateTime.parse(s).toInstant(ZoneOffset.UTC); // no offset: protocol says UTC
            } catch (DateTimeParseException e2) {
                throw new InvalidEventException(field + " must be an ISO-8601 UTC timestamp");
            }
        }
        if (t.isBefore(MIN_TIME) || t.isAfter(MAX_TIME)) {
            throw new InvalidEventException(field + " is outside the supported range 1900..2200");
        }
        return t;
    }
}

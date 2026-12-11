package club.pigeon.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real HTTP + real PostgreSQL. Database: TEST_DB_URL (scripts/test.sh provides one in Docker Compose),
 * otherwise a Testcontainers PostgreSQL (needs Docker on the host). Every test uses its own id prefix.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiIntegrationTest {

    static PostgreSQLContainer<?> container;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("TEST_DB_URL");
        if (url != null && !url.isBlank()) {
            registry.add("spring.datasource.url", () -> url);
            registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DB_USER", "test"));
            registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DB_PASSWORD", "test"));
        } else {
            container = new PostgreSQLContainer<>("postgres:17-alpine");
            container.start();
            registry.add("spring.datasource.url", container::getJdbcUrl);
            registry.add("spring.datasource.username", container::getUsername);
            registry.add("spring.datasource.password", container::getPassword);
        }
    }

    @LocalServerPort
    int port;
    @Autowired
    JdbcTemplate jdbc;

    final HttpClient http = HttpClient.newHttpClient();

    record Resp(int status, String body) {
    }

    Resp post(String json) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/events"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(r.statusCode(), r.body());
    }

    Resp get(String path) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return new Resp(r.statusCode(), r.body());
    }

    static String p() {
        return "IT-" + UUID.randomUUID().toString().substring(0, 8) + "-";
    }

    static String race(String p, String release) {
        return """
                {"type":"race","race_id":"%sR","release_at":"%s",
                 "entries":[{"ring":"%sA","loft_id":"%sL1"},{"ring":"%sB","loft_id":"%sL2"}],
                 "distances_m":{"%sL1":60000,"%sL2":90000}}""".formatted(p, release, p, p, p, p, p, p);
    }

    static String arrival(String p, String timer, long seq, String ring, String clock) {
        return """
                {"type":"arrival","timer_id":"%s%s","seq":%d,"race_id":"%sR","ring":"%s%s","clock":"%s"}"""
                .formatted(p, timer, seq, p, p, ring, clock);
    }

    @Test
    void healthIsUp() throws Exception {
        Resp r = get("/health");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains("UP");
    }

    @Test
    void endToEndExactResponseShape() throws Exception {
        String p = p();
        // arrival delivered BEFORE the race registration
        assertThat(post(arrival(p, "T1", 1, "A", "2026-06-01T06:20:00Z")).status()).isEqualTo(201);
        assertThat(post(race(p, "2026-06-01T06:00:00Z")).status()).isEqualTo(201);
        // B: 90000 m in 1800 s -> 3000.00 ; A: 60000 m in 1200 s -> 3000.00 -> exact tie -> ring order A, B
        assertThat(post(arrival(p, "T2", 7, "B", "2026-06-01T06:30:00Z")).status()).isEqualTo(201);
        Resp r = get("/races/" + p + "R/results");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("[{\"ring\":\"%sA\",\"speed_m_per_min\":3000.00},{\"ring\":\"%sB\",\"speed_m_per_min\":3000.00}]"
                .formatted(p, p));
    }

    @Test
    void retriesAreIdempotentAndConflictsKeepTheFirstEvent() throws Exception {
        String p = p();
        assertThat(post(race(p, "2026-06-01T06:00:00Z")).status()).isEqualTo(201);
        assertThat(post(race(p, "2026-06-01T06:00:00Z")).status()).isEqualTo(200);
        assertThat(post(race(p, "2026-06-01T06:00:00.000Z")).status()).as("same instant, other text").isEqualTo(200);
        assertThat(post(race(p, "2026-06-01T07:00:00Z")).status()).isEqualTo(409);

        assertThat(post(arrival(p, "T1", 1, "A", "2026-06-01T06:20:00Z")).status()).isEqualTo(201);
        assertThat(post(arrival(p, "T1", 1, "A", "2026-06-01T06:20:00Z")).status()).isEqualTo(200);
        assertThat(post(arrival(p, "T1", 1, "A", "2026-06-01T06:10:00Z")).status()).isEqualTo(409);

        String repl = "{\"type\":\"ring_replaced\",\"old_ring\":\"%sX\",\"new_ring\":\"%sY\"}".formatted(p, p);
        assertThat(post(repl).status()).isEqualTo(201);
        assertThat(post(repl).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ring_replacement WHERE old_ring = ?", Integer.class, p + "X"))
                .isEqualTo(1);

        // 60000 m / 1200 s = 3000.00, the conflicting 06:10 arrival was not applied
        assertThat(get("/races/" + p + "R/results").body()).isEqualTo("[{\"ring\":\"%sA\",\"speed_m_per_min\":3000.00}]".formatted(p));
    }

    @Test
    void anyContentTypeIsAccepted() throws Exception {
        String p = p();
        for (String type : new String[]{"application/x-www-form-urlencoded", "text/plain", "application/octet-stream"}) {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/events"))
                    .header("Content-Type", type)
                    .POST(HttpRequest.BodyPublishers.ofString(race(p, "2026-06-01T06:00:00Z"))).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).as(type).isBetween(200, 201);
        }
    }

    @Test
    void malformedEventsAreRejectedWith400() throws Exception {
        for (String bad : List.of("not json", "[]", "{\"type\":\"teleport\"}",
                "{\"type\":\"arrival\",\"timer_id\":\"T\",\"race_id\":\"R\",\"ring\":\"A\",\"clock\":\"2026-06-01T06:00:00Z\"}",
                "{\"type\":\"power_on\",\"timer_id\":\"T\",\"seq\":1,\"clock\":\"yesterday\"}",
                "{\"type\":\"ring_replaced\",\"old_ring\":\"A\",\"new_ring\":\"A\"}",
                "{\"type\":\"ring_replaced\",\"old_ring\":\"A\",\"new_ring\":\"B\"} trailing",
                "{\"type\":\"ring_replaced\",\"old_ring\":\"A\\u0000\",\"new_ring\":\"B\"}",
                "{\"type\":\"power_on\",\"timer_id\":\"T\",\"seq\":1,\"clock\":\"+999999-01-01T00:00:00Z\"}")) {
            Resp r = post(bad);
            assertThat(r.status()).as(bad).isEqualTo(400);
            assertThat(r.body()).contains("\"error\"");
        }
    }

    @Test
    void unknownRaceIs404AndEmptyRaceIsEmptyArray() throws Exception {
        String p = p();
        assertThat(get("/races/" + p + "R/results").status()).isEqualTo(404);
        post(race(p, "2026-06-01T06:00:00Z"));
        Resp r = get("/races/" + p + "R/results");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).isEqualTo("[]");
    }

    @Test
    void concurrentDuplicateSubmissionsStoreOneEvent() throws Exception {
        String p = p();
        String event = arrival(p, "T1", 1, "A", "2026-06-01T06:20:00Z");
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Callable<Integer>> calls = Collections.nCopies(32, () -> post(event).status());
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : pool.invokeAll(calls)) {
                statuses.add(f.get());
            }
            assertThat(statuses).allMatch(s -> s == 200 || s == 201);
            assertThat(statuses).filteredOn(s -> s == 201).hasSize(1);
        } finally {
            pool.shutdown();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM timer_event WHERE timer_id = ?", Integer.class, p + "T1"))
                .isEqualTo(1);
    }

    @Test
    void deliveryOrderDoesNotChangeResults_permutationInvariance() throws Exception {
        // Scenario (hand computed): T1 reset to 2000-01-01, check says raw 01:00 = true 07:00.
        //  A: raw 00:20 -> 06:20, 60000 m / 1200 s = 3000.00 (pre-release raw 2026 05:50 in epoch 0 ignored)
        //  B: arrives under new ring BN (replacement delivered in random order), T2 epoch 0, 06:40 -> 90000/2400 s = 2250.00
        long seed = 20261211L;
        Random rnd = new Random(seed);
        String expectedTemplate = "[{\"ring\":\"%sA\",\"speed_m_per_min\":3000.00},{\"ring\":\"%sB\",\"speed_m_per_min\":2250.00}]";
        for (int round = 0; round < 4; round++) {
            String p = p();
            List<String> events = new ArrayList<>(List.of(
                    race(p, "2026-06-01T06:00:00Z"),
                    arrival(p, "T1", 1, "A", "2026-06-01T05:50:00Z"),
                    "{\"type\":\"power_on\",\"timer_id\":\"%sT1\",\"seq\":2,\"clock\":\"2000-01-01T00:00:00Z\"}".formatted(p),
                    arrival(p, "T1", 3, "A", "2000-01-01T00:20:00Z"),
                    "{\"type\":\"clock_check\",\"timer_id\":\"%sT1\",\"seq\":4,\"clock\":\"2000-01-01T01:00:00Z\",\"true_time\":\"2026-06-01T07:00:00Z\"}".formatted(p),
                    arrival(p, "T2", 1, "BN", "2026-06-01T06:40:00Z"),
                    "{\"type\":\"ring_replaced\",\"old_ring\":\"%sB\",\"new_ring\":\"%sBN\"}".formatted(p, p)));
            events.addAll(events.subList(0, 3)); // retries
            if (round == 0) {
                Collections.reverse(events);
            } else {
                Collections.shuffle(events, rnd);
            }
            for (String e : events) {
                assertThat(post(e).status()).isBetween(200, 201);
            }
            assertThat(get("/races/" + p + "R/results").body()).as("round %d seed %d", round, seed)
                    .isEqualTo(expectedTemplate.formatted(p, p));
        }
    }

    static String oneBirdRace(String p) {
        return """
                {"type":"race","race_id":"%sR","release_at":"2026-06-01T06:00:00Z",
                 "entries":[{"ring":"%sA","loft_id":"L1"}],"distances_m":{"L1":60000}}""".formatted(p, p);
    }

    @Test
    void lateCalibrationCorrectsProvisionalResult() throws Exception {
        String p = p();
        String results = "/races/" + p + "R/results";
        String diagnostics = "/races/" + p + "R/diagnostics";
        post(oneBirdRace(p));
        // T1 never reset: A at 06:30 -> 60000 m / 1800 s = 2000.00
        post(arrival(p, "T1", 1, "A", "2026-06-01T06:30:00Z"));
        // T2 was reset; its arrival of A is unresolved and might be earlier than 06:30
        post("{\"type\":\"power_on\",\"timer_id\":\"%sT2\",\"seq\":1,\"clock\":\"2000-01-01T00:00:00Z\"}".formatted(p));
        post(arrival(p, "T2", 2, "A", "2000-01-01T00:20:00Z"));

        assertThat(get(results).body()).as("intermediate, provisional")
                .isEqualTo("[{\"ring\":\"%sA\",\"speed_m_per_min\":2000.00}]".formatted(p));
        assertThat(get(diagnostics).body()).contains("\"outcome\":\"ARRIVED_PROVISIONAL\"");

        // Late judge check: raw 00:30 = true 06:30 -> T2's arrival raw 00:20 = 06:20 -> 1200 s -> 3000.00
        post("{\"type\":\"clock_check\",\"timer_id\":\"%sT2\",\"seq\":3,\"clock\":\"2000-01-01T00:30:00Z\",\"true_time\":\"2026-06-01T06:30:00Z\"}".formatted(p));
        assertThat(get(results).body()).as("after late calibration")
                .isEqualTo("[{\"ring\":\"%sA\",\"speed_m_per_min\":3000.00}]".formatted(p));
        assertThat(get(diagnostics).body()).contains("\"outcome\":\"ARRIVED\"").doesNotContain("PROVISIONAL");
    }

    @Test
    void latePowerOnInvalidatesPreviouslyTrustedTimestamp() throws Exception {
        String p = p();
        String results = "/races/" + p + "R/results";
        String diagnostics = "/races/" + p + "R/diagnostics";
        post(oneBirdRace(p));
        // seq 5 looks like epoch 0 (trusted): 06:20 -> 3000.00
        post(arrival(p, "T1", 5, "A", "2026-06-01T06:20:00Z"));
        assertThat(get(results).body()).isEqualTo("[{\"ring\":\"%sA\",\"speed_m_per_min\":3000.00}]".formatted(p));

        // A power_on with seq 3 arrives late: seq 5 is now in an uncalibrated epoch -> no result, undetermined
        post("{\"type\":\"power_on\",\"timer_id\":\"%sT1\",\"seq\":3,\"clock\":\"2026-06-01T05:00:00Z\"}".formatted(p));
        assertThat(get(results).body()).isEqualTo("[]");
        assertThat(get(diagnostics).body()).contains("\"outcome\":\"UNDETERMINED_UNRESOLVED_CLOCK\"");

        // The judge's check (seq 6): raw 06:40 = true 06:50 (clock 10 min slow) -> seq 5 raw 06:20 = 06:30 -> 2000.00
        post("{\"type\":\"clock_check\",\"timer_id\":\"%sT1\",\"seq\":6,\"clock\":\"2026-06-01T06:40:00Z\",\"true_time\":\"2026-06-01T06:50:00Z\"}".formatted(p));
        assertThat(get(results).body()).isEqualTo("[{\"ring\":\"%sA\",\"speed_m_per_min\":2000.00}]".formatted(p));
    }

    @Test
    void diagnosticsAndReliabilityEndpointsRespond() throws Exception {
        String p = p();
        post(race(p, "2026-06-01T06:00:00Z"));
        post(arrival(p, "T1", 1, "A", "2026-06-01T06:20:00Z"));
        Resp d = get("/races/" + p + "R/diagnostics");
        assertThat(d.status()).isEqualTo(200);
        assertThat(d.body()).contains("ARRIVED").contains("NO_ARRIVAL");
        Resp rel = get("/birds/reliability");
        assertThat(rel.status()).isEqualTo(200);
        assertThat(rel.body()).contains(p + "A");
    }
}

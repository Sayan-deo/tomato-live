package com.tomato.live.rider;

import com.tomato.live.security.jwt.JwtService;
import com.tomato.live.user.entity.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class RiderLocationIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtService jwtService;

    private record RiderActor(UUID riderId, UUID userId, String token) {
    }

    private RiderActor createRider() {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        String email = "rider-" + UUID.randomUUID() + "@test.com";

        jdbcTemplate.update("""
                INSERT INTO users (id, email, password_hash, role, enabled)
                VALUES (?, ?, ?, ?, ?)
                """,
                userId,
                email,
                "$2a$12$test.password.hash.not.used.for.authentication",
                "RIDER",
                true
        );

        jdbcTemplate.update("""
                INSERT INTO riders (id, user_id, full_name, capacity, current_load, online)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                riderId,
                userId,
                "Test Rider",
                2,
                0,
                false
        );

        String token = jwtService.generateAccessToken(userId, email, UserRole.RIDER);
        return new RiderActor(riderId, userId, token);
    }

    private ResultActions postLocation(
            String token,
            UUID riderId,
            double latitude,
            double longitude,
            Instant recordedAt
    ) throws Exception {
        String body = """
                {
                    "latitude": %s,
                    "longitude": %s,
                    "recordedAt": "%s"
                }
                """.formatted(latitude, longitude, recordedAt.toString());

        var builder = post("/api/riders/{riderId}/location", riderId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);

        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }

        return mockMvc.perform(builder);
    }

    private Instant toInstant(Object dbTimestamp) {
        if (dbTimestamp instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (dbTimestamp instanceof Timestamp ts) {
            return ts.toInstant();
        }
        throw new AssertionError("Unexpected timestamp type: " + dbTimestamp);
    }

    @Test
    void shouldUpdateOwnLocationAndPersistLatestStateAndHeartbeat() throws Exception {
        RiderActor rider = createRider();
        Instant t1 = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(10);
        Instant t2 = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(2);

        postLocation(rider.token(), rider.riderId(), 26.9124, 75.7873, t1)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riderId").value(rider.riderId().toString()))
                .andExpect(jsonPath("$.latitude").value(26.9124))
                .andExpect(jsonPath("$.longitude").value(75.7873));

        // Second newer update overwrites the single rider_locations row
        postLocation(rider.token(), rider.riderId(), 26.9200, 75.7950, t2)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.latitude").value(26.9200))
                .andExpect(jsonPath("$.longitude").value(75.7950));

        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_locations WHERE rider_id = ?",
                Integer.class, rider.riderId()));

        Map<String, Object> loc = jdbcTemplate.queryForMap(
                "SELECT latitude, longitude, recorded_at FROM rider_locations WHERE rider_id = ?",
                rider.riderId());
        assertEquals(26.9200, ((Number) loc.get("latitude")).doubleValue(), 0.0001);
        assertEquals(75.7950, ((Number) loc.get("longitude")).doubleValue(), 0.0001);
        assertEquals(t2, toInstant(loc.get("recorded_at")));

        Map<String, Object> riderRow = jdbcTemplate.queryForMap(
                "SELECT online, last_seen_at FROM riders WHERE id = ?",
                rider.riderId());
        assertFalse((Boolean) riderRow.get("online"));
        assertNotNull(riderRow.get("last_seen_at"));
    }

    @Test
    void shouldRejectCustomerAndUnauthenticatedRequests() throws Exception {
        RiderActor rider = createRider();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        String customerToken = jwtService.generateAccessToken(
                UUID.randomUUID(),
                "customer-" + UUID.randomUUID() + "@test.com",
                UserRole.CUSTOMER
        );

        postLocation(customerToken, rider.riderId(), 26.9124, 75.7873, now)
                .andExpect(status().isForbidden());

        postLocation(null, rider.riderId(), 26.9124, 75.7873, now)
                .andExpect(status().isUnauthorized());

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_locations WHERE rider_id = ?",
                Integer.class, rider.riderId()));
    }

    @Test
    void shouldRejectRiderUpdatingAnotherRidersLocation() throws Exception {
        RiderActor riderA = createRider();
        RiderActor riderB = createRider();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        postLocation(riderA.token(), riderB.riderId(), 26.9124, 75.7873, now)
                .andExpect(status().isForbidden());

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_locations WHERE rider_id = ?",
                Integer.class, riderB.riderId()));
    }

    @Test
    void shouldRejectInvalidLatitudeAndLongitude() throws Exception {
        RiderActor rider = createRider();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        postLocation(rider.token(), rider.riderId(), 91.0, 75.7873, now)
                .andExpect(status().isBadRequest());

        postLocation(rider.token(), rider.riderId(), -90.5, 75.7873, now)
                .andExpect(status().isBadRequest());

        postLocation(rider.token(), rider.riderId(), 26.9124, 181.0, now)
                .andExpect(status().isBadRequest());

        postLocation(rider.token(), rider.riderId(), 26.9124, -180.1, now)
                .andExpect(status().isBadRequest());

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_locations WHERE rider_id = ?",
                Integer.class, rider.riderId()));
    }

    @Test
    void shouldRejectFutureTimestampBeyondTolerance() throws Exception {
        RiderActor rider = createRider();
        Instant future = Instant.now().plusSeconds(45).truncatedTo(ChronoUnit.MILLIS);

        postLocation(rider.token(), rider.riderId(), 26.9124, 75.7873, future)
                .andExpect(status().isBadRequest());

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_locations WHERE rider_id = ?",
                Integer.class, rider.riderId()));
    }

    @Test
    void shouldRejectUpdatesOlderThanSixtySeconds() throws Exception {
        RiderActor rider = createRider();
        Instant stale = Instant.now().minusSeconds(65).truncatedTo(ChronoUnit.MILLIS);

        postLocation(rider.token(), rider.riderId(), 26.9124, 75.7873, stale)
                .andExpect(status().isBadRequest());

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_locations WHERE rider_id = ?",
                Integer.class, rider.riderId()));
    }

    @Test
    void shouldRejectOutOfOrderAndDuplicateTimestamps() throws Exception {
        RiderActor rider = createRider();
        Instant newer = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(5);
        Instant older = newer.minusSeconds(10);

        postLocation(rider.token(), rider.riderId(), 26.9200, 75.7950, newer)
                .andExpect(status().isOk());

        // Older timestamp -> 409 Conflict
        postLocation(rider.token(), rider.riderId(), 26.9000, 75.7000, older)
                .andExpect(status().isConflict());

        // Equal timestamp -> 409 Conflict
        postLocation(rider.token(), rider.riderId(), 26.9000, 75.7000, newer)
                .andExpect(status().isConflict());

        Map<String, Object> loc = jdbcTemplate.queryForMap(
                "SELECT latitude, longitude, recorded_at FROM rider_locations WHERE rider_id = ?",
                rider.riderId());
        assertEquals(26.9200, ((Number) loc.get("latitude")).doubleValue(), 0.0001);
        assertEquals(75.7950, ((Number) loc.get("longitude")).doubleValue(), 0.0001);
        assertEquals(newer, toInstant(loc.get("recorded_at")));
    }

    @Test
    void shouldSerializeConcurrentUpdatesAndKeepNewerLocation() throws Exception {
        RiderActor rider = createRider();
        Instant older = Instant.now().truncatedTo(ChronoUnit.MILLIS).minusSeconds(10);
        Instant newer = older.plusSeconds(5);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<MvcResult> olderReq = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return postLocation(rider.token(), rider.riderId(), 26.9100, 75.7800, older).andReturn();
            });

            Future<MvcResult> newerReq = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return postLocation(rider.token(), rider.riderId(), 26.9250, 75.7990, newer).andReturn();
            });

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            int olderStatus = olderReq.get(30, TimeUnit.SECONDS).getResponse().getStatus();
            int newerStatus = newerReq.get(30, TimeUnit.SECONDS).getResponse().getStatus();

            // Newer MUST always succeed (200); older either ran first (200) or ran second (409)
            assertEquals(200, newerStatus);
            assertTrue(olderStatus == 200 || olderStatus == 409,
                    "Unexpected olderStatus: " + olderStatus);

            Map<String, Object> loc = jdbcTemplate.queryForMap(
                    "SELECT latitude, longitude, recorded_at FROM rider_locations WHERE rider_id = ?",
                    rider.riderId());
            assertEquals(26.9250, ((Number) loc.get("latitude")).doubleValue(), 0.0001);
            assertEquals(75.7990, ((Number) loc.get("longitude")).doubleValue(), 0.0001);
            assertEquals(newer, toInstant(loc.get("recorded_at")));
        } finally {
            executor.shutdownNow();
        }
    }
}

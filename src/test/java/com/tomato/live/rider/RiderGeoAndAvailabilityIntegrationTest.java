package com.tomato.live.rider;

import com.tomato.live.rider.service.RiderAvailabilityService;
import com.tomato.live.rider.service.RiderGeoService;
import com.tomato.live.security.jwt.JwtService;
import com.tomato.live.user.entity.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class RiderGeoAndAvailabilityIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private RiderGeoService riderGeoService;

    @Autowired
    private RiderAvailabilityService riderAvailabilityService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Value("${riders.geo.key}")
    private String geoKey;

    private record RiderActor(UUID riderId, UUID userId, String token) {
    }

    @BeforeEach
    void clearTestGeoKey() {
        if (riderGeoService.isEnabled()) {
            redisTemplate.delete(geoKey);
        }
    }

    private RiderActor createRider(boolean online, int capacity, int currentLoad) {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        String email = "geo-rider-" + UUID.randomUUID() + "@test.com";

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
                "Geo Test Rider",
                capacity,
                currentLoad,
                online
        );

        String token = jwtService.generateAccessToken(userId, email, UserRole.RIDER);
        return new RiderActor(riderId, userId, token);
    }

    private String adminToken() {
        return jwtService.generateAccessToken(
                UUID.randomUUID(),
                "admin-" + UUID.randomUUID() + "@test.com",
                UserRole.ADMIN
        );
    }

    private void pingLocation(RiderActor rider, double lat, double lon, Instant recordedAt)
            throws Exception {
        String body = """
                {
                    "latitude": %s,
                    "longitude": %s,
                    "recordedAt": "%s"
                }
                """.formatted(lat, lon, recordedAt.toString());

        mockMvc.perform(
                post("/api/riders/{riderId}/location", rider.riderId())
                        .header("Authorization", "Bearer " + rider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        ).andExpect(status().isOk());
    }

    @Test
    void shouldToggleOwnAvailabilityAndEnforceAuthorization() throws Exception {
        RiderActor rider = createRider(false, 2, 0);
        RiderActor otherRider = createRider(false, 2, 0);
        String customerToken = jwtService.generateAccessToken(
                UUID.randomUUID(),
                "cust-" + UUID.randomUUID() + "@test.com",
                UserRole.CUSTOMER
        );

        // Rider toggles online -> true
        mockMvc.perform(
                patch("/api/riders/{riderId}/availability", rider.riderId())
                        .header("Authorization", "Bearer " + rider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\": true}")
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riderId").value(rider.riderId().toString()))
                .andExpect(jsonPath("$.online").value(true));

        assertEquals(Boolean.TRUE, jdbcTemplate.queryForObject(
                "SELECT online FROM riders WHERE id = ?", Boolean.class, rider.riderId()));

        // Another rider cannot toggle this rider's availability -> 403
        mockMvc.perform(
                patch("/api/riders/{riderId}/availability", rider.riderId())
                        .header("Authorization", "Bearer " + otherRider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\": false}")
        ).andExpect(status().isForbidden());

        // Customer cannot toggle availability or search nearby riders -> 403
        mockMvc.perform(
                patch("/api/riders/{riderId}/availability", rider.riderId())
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\": false}")
        ).andExpect(status().isForbidden());

        mockMvc.perform(
                get("/api/riders/nearby")
                        .header("Authorization", "Bearer " + customerToken)
                        .param("latitude", "26.9124")
                        .param("longitude", "75.7873")
        ).andExpect(status().isForbidden());

        // Rider toggles online -> false
        mockMvc.perform(
                patch("/api/riders/{riderId}/availability", rider.riderId())
                        .header("Authorization", "Bearer " + rider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\": false}")
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.online").value(false));

        assertEquals(Boolean.FALSE, jdbcTemplate.queryForObject(
                "SELECT online FROM riders WHERE id = ?", Boolean.class, rider.riderId()));
    }

    @Test
    void shouldSyncOnlineRidersToRedisAndReturnSortedByDistance() throws Exception {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this test profile");

        RiderActor nearRider = createRider(true, 2, 0);
        RiderActor midRider = createRider(true, 2, 0);
        RiderActor farRider = createRider(true, 2, 0);

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        pingLocation(nearRider, 26.9150, 75.7873, now); // ~0.29 km
        pingLocation(midRider, 26.9300, 75.7873, now);  // ~1.96 km
        pingLocation(farRider, 27.0500, 75.7873, now);  // ~15.3 km (outside 5 km radius)

        mockMvc.perform(
                get("/api/riders/nearby")
                        .header("Authorization", "Bearer " + adminToken())
                        .param("latitude", "26.9124")
                        .param("longitude", "75.7873")
                        .param("radiusKm", "5.0")
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].riderId").value(nearRider.riderId().toString()))
                .andExpect(jsonPath("$[1].riderId").value(midRider.riderId().toString()));
    }

    @Test
    void shouldExcludeOfflineAtCapacityAndStaleRidersFromNearbySearch() throws Exception {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this test profile");

        RiderActor eligible = createRider(true, 2, 1);
        RiderActor atCapacity = createRider(true, 2, 2);
        RiderActor goingOffline = createRider(true, 2, 0);
        RiderActor staleRider = createRider(true, 2, 0);

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        pingLocation(eligible, 26.9124, 75.7873, now);
        pingLocation(atCapacity, 26.9124, 75.7873, now);
        pingLocation(goingOffline, 26.9124, 75.7873, now);
        pingLocation(staleRider, 26.9124, 75.7873, now);

        // Toggle goingOffline -> false (removes from Redis GEO)
        mockMvc.perform(
                patch("/api/riders/{riderId}/availability", goingOffline.riderId())
                        .header("Authorization", "Bearer " + goingOffline.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\": false}")
        ).andExpect(status().isOk());

        assertNull(redisTemplate.opsForZSet().score(geoKey, goingOffline.riderId().toString()));

        // Age staleRider's heartbeat beyond 60s in PostgreSQL while still in Redis GEO
        jdbcTemplate.update(
                "UPDATE riders SET last_seen_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(90)),
                staleRider.riderId()
        );
        assertNotNull(redisTemplate.opsForZSet().score(geoKey, staleRider.riderId().toString()));

        mockMvc.perform(
                get("/api/riders/nearby")
                        .header("Authorization", "Bearer " + adminToken())
                        .param("latitude", "26.9124")
                        .param("longitude", "75.7873")
                        .param("radiusKm", "5.0")
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].riderId").value(eligible.riderId().toString()))
                .andExpect(jsonPath("$[0].currentLoad").value(1))
                .andExpect(jsonPath("$[0].capacity").value(2));

        // Stale rider should have been pruned from Redis GEO during lookup
        assertNull(redisTemplate.opsForZSet().score(geoKey, staleRider.riderId().toString()));
        // At-capacity online rider remains indexed in Redis GEO (just filtered out of eligible results)
        assertNotNull(redisTemplate.opsForZSet().score(geoKey, atCapacity.riderId().toString()));
    }

    @Test
    void shouldSyncFreshLocationWhenOfflineRiderGoesOnline() throws Exception {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this test profile");

        RiderActor rider = createRider(false, 2, 0);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        // Ping while offline -> persisted to PG, not indexed in Redis GEO
        pingLocation(rider, 26.9124, 75.7873, now);
        assertNull(redisTemplate.opsForZSet().score(geoKey, rider.riderId().toString()));

        // Going online with fresh heartbeat syncs stored PG location into Redis GEO
        mockMvc.perform(
                patch("/api/riders/{riderId}/availability", rider.riderId())
                        .header("Authorization", "Bearer " + rider.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\": true}")
        ).andExpect(status().isOk());

        assertNotNull(redisTemplate.opsForZSet().score(geoKey, rider.riderId().toString()));

        mockMvc.perform(
                get("/api/riders/nearby")
                        .header("Authorization", "Bearer " + adminToken())
                        .param("latitude", "26.9124")
                        .param("longitude", "75.7873")
                        .param("radiusKm", "5.0")
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].riderId").value(rider.riderId().toString()));
    }

    @Test
    void shouldPruneStaleRidersFromRedisGeo() throws Exception {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this test profile");

        RiderActor rider = createRider(true, 2, 0);
        pingLocation(rider, 26.9124, 75.7873, Instant.now().truncatedTo(ChronoUnit.MILLIS));
        assertNotNull(redisTemplate.opsForZSet().score(geoKey, rider.riderId().toString()));

        jdbcTemplate.update(
                "UPDATE riders SET last_seen_at = ? WHERE id = ?",
                Timestamp.from(Instant.now().minusSeconds(120)),
                rider.riderId()
        );

        int pruned = riderAvailabilityService.removeStaleRidersFromGeo();
        assertTrue(pruned >= 1);
        assertNull(redisTemplate.opsForZSet().score(geoKey, rider.riderId().toString()));
    }
}

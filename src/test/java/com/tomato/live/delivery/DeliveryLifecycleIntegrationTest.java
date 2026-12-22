package com.tomato.live.delivery;

import com.tomato.live.delivery.dto.DeliveryActionResponse;
import com.tomato.live.delivery.service.DeliveryLifecycleService;
import com.tomato.live.security.jwt.JwtService;
import com.tomato.live.tracking.dto.TrackingUpdate;
import com.tomato.live.tracking.service.TrackingBroadcastScheduler;
import com.tomato.live.tracking.service.TrackingEmitterRegistry;
import com.tomato.live.tracking.service.TrackingService;
import com.tomato.live.user.entity.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class DeliveryLifecycleIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private DeliveryLifecycleService deliveryLifecycleService;

    @Autowired
    private TrackingService trackingService;

    @Autowired
    private TrackingEmitterRegistry trackingEmitterRegistry;

    @Autowired
    private TrackingBroadcastScheduler trackingBroadcastScheduler;

    private record CustomerActor(UUID customerId, UUID userId, String token) {}

    private record RiderActor(UUID riderId, UUID userId, String token) {}

    private record DeliveryFixture(
            CustomerActor customer,
            RiderActor rider,
            UUID orderId,
            UUID deliveryId
    ) {}

    @Test
    void assignedRiderPicksUpDelivery() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryId").value(fixture.deliveryId().toString()))
                .andExpect(jsonPath("$.orderId").value(fixture.orderId().toString()))
                .andExpect(jsonPath("$.riderId").value(fixture.rider().riderId().toString()))
                .andExpect(jsonPath("$.deliveryStatus").value("PICKED_UP"))
                .andExpect(jsonPath("$.orderStatus").value("PICKED_UP"))
                .andExpect(jsonPath("$.capacityReleased").value(false));

        assertEquals("PICKED_UP", fetchOrderStatus(fixture.orderId()));
        assertEquals("PICKED_UP", fetchDeliveryStatus(fixture.deliveryId()));
        assertNotNull(fetchTimestampColumn("deliveries", "picked_up_at", fixture.deliveryId()));
        assertEquals(1, fetchRiderLoad(fixture.rider().riderId()));
        assertEquals(1, countOrderEvents(fixture.orderId(), "ORDER_PICKED_UP"));
    }

    @Test
    void differentRiderAttemptingPickupReturnsForbiddenWithNoStateChange() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);
        RiderActor otherRider = createRider(2, 0);

        // Other rider uses assigned rider's path
        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + otherRider.token())
        ).andExpect(status().isForbidden());

        // Other rider uses their own riderId path
        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup",
                        otherRider.riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + otherRider.token())
        ).andExpect(status().isForbidden());

        assertEquals("READY", fetchOrderStatus(fixture.orderId()));
        assertEquals("ASSIGNED", fetchDeliveryStatus(fixture.deliveryId()));
        assertEquals(0, countOrderEvents(fixture.orderId(), "ORDER_PICKED_UP"));
    }

    @Test
    void customerAttemptingPickupReturnsForbidden() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.customer().token())
        ).andExpect(status().isForbidden());

        assertEquals("ASSIGNED", fetchDeliveryStatus(fixture.deliveryId()));
    }

    @Test
    void pickupBeforeOrderIsReadyReturnsConflict() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("ACCEPTED", 2, 1, 26.9500, 75.7873);

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        ).andExpect(status().isConflict());

        assertEquals("ACCEPTED", fetchOrderStatus(fixture.orderId()));
        assertEquals("ASSIGNED", fetchDeliveryStatus(fixture.deliveryId()));
        assertEquals(0, countOrderEvents(fixture.orderId(), "ORDER_PICKED_UP"));
    }

    @Test
    void repeatPickupIsIdempotentWithNoDuplicateEvent() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        ).andExpect(status().isOk());

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryStatus").value("PICKED_UP"))
                .andExpect(jsonPath("$.orderStatus").value("PICKED_UP"))
                .andExpect(jsonPath("$.capacityReleased").value(false));

        assertEquals(1, fetchRiderLoad(fixture.rider().riderId()));
        assertEquals(1, countOrderEvents(fixture.orderId(), "ORDER_PICKED_UP"));
    }

    @Test
    void assignedRiderCompletesPickedUpDeliveryAndReleasesCapacity() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        ).andExpect(status().isOk());

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/complete",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryStatus").value("DELIVERED"))
                .andExpect(jsonPath("$.orderStatus").value("DELIVERED"))
                .andExpect(jsonPath("$.capacityReleased").value(true));

        assertEquals("DELIVERED", fetchOrderStatus(fixture.orderId()));
        assertEquals("DELIVERED", fetchDeliveryStatus(fixture.deliveryId()));
        assertNotNull(fetchTimestampColumn("deliveries", "delivered_at", fixture.deliveryId()));
        assertEquals(0, fetchRiderLoad(fixture.rider().riderId()));
        assertEquals(1, countOrderEvents(fixture.orderId(), "ORDER_PICKED_UP"));
        assertEquals(1, countOrderEvents(fixture.orderId(), "ORDER_DELIVERED"));
    }

    @Test
    void completeBeforePickupReturnsConflict() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/complete",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        ).andExpect(status().isConflict());

        assertEquals("READY", fetchOrderStatus(fixture.orderId()));
        assertEquals("ASSIGNED", fetchDeliveryStatus(fixture.deliveryId()));
        assertEquals(1, fetchRiderLoad(fixture.rider().riderId()));
        assertEquals(0, countOrderEvents(fixture.orderId(), "ORDER_DELIVERED"));
    }

    @Test
    void differentRiderCompletingDeliveryReturnsForbidden() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);
        RiderActor otherRider = createRider(2, 0);

        deliveryLifecycleService.pickup(
                fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/complete",
                        otherRider.riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + otherRider.token())
        ).andExpect(status().isForbidden());

        assertEquals("PICKED_UP", fetchDeliveryStatus(fixture.deliveryId()));
        assertEquals(1, fetchRiderLoad(fixture.rider().riderId()));
    }

    @Test
    void repeatCompletionDoesNotDecrementCapacityTwice() throws Exception {
        // Rider carries 2 deliveries; completing one leaves load = 1 even on repeat call
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 2, 26.9500, 75.7873);

        deliveryLifecycleService.pickup(
                fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/complete",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.capacityReleased").value(true));

        assertEquals(1, fetchRiderLoad(fixture.rider().riderId()));

        mockMvc.perform(
                post("/api/riders/{riderId}/deliveries/{deliveryId}/complete",
                        fixture.rider().riderId(), fixture.deliveryId())
                        .header("Authorization", "Bearer " + fixture.rider().token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryStatus").value("DELIVERED"))
                .andExpect(jsonPath("$.capacityReleased").value(false));

        assertEquals(1, fetchRiderLoad(fixture.rider().riderId()));
        assertEquals(1, countOrderEvents(fixture.orderId(), "ORDER_DELIVERED"));
    }

    @Test
    void twoConcurrentCompletionRequestsReleaseCapacityExactlyOnce() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);

        deliveryLifecycleService.pickup(
                fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<DeliveryActionResponse> f1 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return deliveryLifecycleService.complete(
                        fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());
            });
            Future<DeliveryActionResponse> f2 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return deliveryLifecycleService.complete(
                        fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            DeliveryActionResponse r1 = f1.get(10, TimeUnit.SECONDS);
            DeliveryActionResponse r2 = f2.get(10, TimeUnit.SECONDS);

            assertEquals("DELIVERED", r1.deliveryStatus());
            assertEquals("DELIVERED", r2.deliveryStatus());
            assertEquals(1, (r1.capacityReleased() ? 1 : 0) + (r2.capacityReleased() ? 1 : 0));

            assertEquals(0, fetchRiderLoad(fixture.rider().riderId()));
            assertEquals("DELIVERED", fetchOrderStatus(fixture.orderId()));
            assertEquals("DELIVERED", fetchDeliveryStatus(fixture.deliveryId()));
            assertEquals(1, countOrderEvents(fixture.orderId(), "ORDER_DELIVERED"));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void completionWithZeroRiderLoadRollsBackTransaction() {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);

        deliveryLifecycleService.pickup(
                fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());

        // Simulate corrupted rider state with current_load = 0
        jdbcTemplate.update(
                "UPDATE riders SET current_load = 0 WHERE id = ?",
                fixture.rider().riderId()
        );

        assertThrows(
                IllegalStateException.class,
                () -> deliveryLifecycleService.complete(
                        fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId())
        );

        // Entire transaction must have rolled back
        assertEquals("PICKED_UP", fetchDeliveryStatus(fixture.deliveryId()));
        assertEquals("PICKED_UP", fetchOrderStatus(fixture.orderId()));
        assertNull(fetchTimestampColumn("deliveries", "delivered_at", fixture.deliveryId()));
        assertEquals(0, fetchRiderLoad(fixture.rider().riderId()));
        assertEquals(0, countOrderEvents(fixture.orderId(), "ORDER_DELIVERED"));
    }

    @Test
    void trackingRequestFromOwningCustomerOpensSseStream() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);

        try {
            MvcResult result = mockMvc.perform(
                    get("/api/orders/{orderId}/track", fixture.orderId())
                            .header("Authorization", "Bearer " + fixture.customer().token())
            )
                    .andExpect(request().asyncStarted())
                    .andReturn();

            assertTrue(trackingEmitterRegistry.activeOrderIds().contains(fixture.orderId()));

            // Complete stream so asyncDispatch flushes the initial SSE event
            trackingEmitterRegistry.complete(fixture.orderId());

            MvcResult completed = mockMvc.perform(asyncDispatch(result))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn();

            String body = completed.getResponse().getContentAsString();
            assertTrue(body.contains("event:tracking"), "Expected tracking SSE event, got: " + body);
            assertTrue(body.contains(fixture.orderId().toString()));
            assertTrue(body.contains("\"orderStatus\":\"READY\""));
        } finally {
            trackingEmitterRegistry.complete(fixture.orderId());
        }
    }

    @Test
    void trackingRequestFromAnotherCustomerReturnsNotFound() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);
        CustomerActor otherCustomer = createCustomer();

        mockMvc.perform(
                get("/api/orders/{orderId}/track", fixture.orderId())
                        .header("Authorization", "Bearer " + otherCustomer.token())
        ).andExpect(status().isNotFound());

        assertFalse(trackingEmitterRegistry.activeOrderIds().contains(fixture.orderId()));
    }

    @Test
    void trackingBeforeRiderAssignmentHasNoRiderCoordinates() {
        CustomerActor customer = createCustomer();
        UUID orderId = createUnassignedOrder(customer.customerId(), "PLACED", 26.9500, 75.7873);

        TrackingUpdate snapshot = trackingService.getSnapshot(orderId);

        assertEquals(orderId, snapshot.orderId());
        assertEquals("PLACED", snapshot.orderStatus());
        assertNull(snapshot.riderId());
        assertNull(snapshot.riderLatitude());
        assertNull(snapshot.riderLongitude());
        assertNull(snapshot.distanceKm());
        assertNull(snapshot.etaMinutes());
        assertNull(snapshot.riderLocationUpdatedAt());
    }

    @Test
    void trackingAfterLocationUpdateReturnsLatestRiderCoordinatesAndUpdatedEta() throws Exception {
        // Destination at (26.9500, 75.7873)
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);
        deliveryLifecycleService.pickup(
                fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());

        // Rider ping #1 (~4.18 km away)
        Instant t1 = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MILLIS);
        pingLocation(fixture.rider(), 26.9124, 75.7873, t1);

        TrackingUpdate first = trackingService.getSnapshot(fixture.orderId());
        assertEquals("PICKED_UP", first.orderStatus());
        assertEquals(fixture.rider().riderId(), first.riderId());
        assertEquals(26.9124, first.riderLatitude(), 0.0001);
        assertEquals(75.7873, first.riderLongitude(), 0.0001);
        assertNotNull(first.distanceKm());
        assertNotNull(first.etaMinutes());
        assertTrue(first.distanceKm() > 3.5);
        assertTrue(first.etaMinutes() >= 10);

        // Open SSE stream, push location update closer (~0.56 km away), broadcast, and verify SSE events
        try {
            MvcResult sse = mockMvc.perform(
                    get("/api/orders/{orderId}/track", fixture.orderId())
                            .header("Authorization", "Bearer " + fixture.customer().token())
            )
                    .andExpect(request().asyncStarted())
                    .andReturn();

            Instant t2 = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            pingLocation(fixture.rider(), 26.9450, 75.7873, t2);

            trackingBroadcastScheduler.broadcastUpdates();

            TrackingUpdate second = trackingService.getSnapshot(fixture.orderId());
            assertEquals(26.9450, second.riderLatitude(), 0.0001);
            assertTrue(second.distanceKm() < first.distanceKm());
            assertTrue(second.etaMinutes() < first.etaMinutes());

            trackingEmitterRegistry.complete(fixture.orderId());

            MvcResult completed = mockMvc.perform(asyncDispatch(sse))
                    .andExpect(status().isOk())
                    .andReturn();

            String sseBody = completed.getResponse().getContentAsString();
            assertTrue(sseBody.contains("26.9124"));
            assertTrue(sseBody.contains("26.945"));
        } finally {
            trackingEmitterRegistry.complete(fixture.orderId());
        }
    }

    @Test
    void deliveredOrderTrackingSendsFinalEventAndClosesStream() throws Exception {
        DeliveryFixture fixture = createAssignedDelivery("READY", 2, 1, 26.9500, 75.7873);
        deliveryLifecycleService.pickup(
                fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());
        deliveryLifecycleService.complete(
                fixture.rider().userId(), fixture.rider().riderId(), fixture.deliveryId());

        MvcResult result = mockMvc.perform(
                get("/api/orders/{orderId}/track", fixture.orderId())
                        .header("Authorization", "Bearer " + fixture.customer().token())
        )
                .andExpect(request().asyncStarted())
                .andReturn();

        // Stream must already be completed and unregistered for terminal DELIVERED orders
        assertFalse(trackingEmitterRegistry.activeOrderIds().contains(fixture.orderId()));

        MvcResult completed = mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();

        String body = completed.getResponse().getContentAsString();
        assertTrue(body.contains("event:tracking"));
        assertTrue(body.contains("\"orderStatus\":\"DELIVERED\""));
        assertTrue(body.contains("\"etaMinutes\":null"));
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

    private DeliveryFixture createAssignedDelivery(
            String orderStatus,
            int capacity,
            int currentLoad,
            double deliveryLat,
            double deliveryLon
    ) {
        CustomerActor customer = createCustomer();
        RiderActor rider = createRider(capacity, currentLoad);
        UUID restaurantId = createRestaurant();
        UUID orderId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO orders (
                    id, customer_id, restaurant_id, status, payment_status,
                    total, idempotency_key, assigned_rider_id,
                    delivery_latitude, delivery_longitude
                )
                VALUES (?, ?, ?, ?, 'SUCCEEDED', ?, ?, ?, ?, ?)
                """,
                orderId,
                customer.customerId(),
                restaurantId,
                orderStatus,
                new BigDecimal("320.00"),
                "stage4-key-" + UUID.randomUUID(),
                rider.riderId(),
                deliveryLat,
                deliveryLon
        );

        jdbcTemplate.update(
                """
                INSERT INTO deliveries (id, order_id, rider_id, status, assigned_at)
                VALUES (?, ?, ?, 'ASSIGNED', CURRENT_TIMESTAMP)
                """,
                deliveryId,
                orderId,
                rider.riderId()
        );

        return new DeliveryFixture(customer, rider, orderId, deliveryId);
    }

    private UUID createUnassignedOrder(
            UUID customerId,
            String orderStatus,
            double deliveryLat,
            double deliveryLon
    ) {
        UUID restaurantId = createRestaurant();
        UUID orderId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO orders (
                    id, customer_id, restaurant_id, status, payment_status,
                    total, idempotency_key, assigned_rider_id,
                    delivery_latitude, delivery_longitude
                )
                VALUES (?, ?, ?, ?, 'PENDING', ?, ?, NULL, ?, ?)
                """,
                orderId,
                customerId,
                restaurantId,
                orderStatus,
                new BigDecimal("190.00"),
                "stage4-unassigned-" + UUID.randomUUID(),
                deliveryLat,
                deliveryLon
        );

        return orderId;
    }

    private CustomerActor createCustomer() {
        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        String email = "stage4-cust-" + UUID.randomUUID() + "@test.com";

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'CUSTOMER', TRUE)",
                userId,
                email,
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, full_name, phone) VALUES (?, ?, 'Stage 4 Customer', '9999999999')",
                customerId,
                userId
        );

        String token = jwtService.generateAccessToken(userId, email, UserRole.CUSTOMER);
        return new CustomerActor(customerId, userId, token);
    }

    private UUID createRestaurant() {
        UUID userId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'RESTAURANT', TRUE)",
                userId,
                "stage4-rest-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude, active) VALUES (?, ?, 'Stage 4 Rest', 26.9124, 75.7873, TRUE)",
                restaurantId,
                userId
        );

        return restaurantId;
    }

    private RiderActor createRider(int capacity, int currentLoad) {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        String email = "stage4-rider-" + UUID.randomUUID() + "@test.com";

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'RIDER', TRUE)",
                userId,
                email,
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                """
                INSERT INTO riders (id, user_id, full_name, capacity, current_load, online, last_seen_at)
                VALUES (?, ?, 'Stage 4 Rider', ?, ?, TRUE, CURRENT_TIMESTAMP)
                """,
                riderId,
                userId,
                capacity,
                currentLoad
        );

        String token = jwtService.generateAccessToken(userId, email, UserRole.RIDER);
        return new RiderActor(riderId, userId, token);
    }

    private String fetchOrderStatus(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM orders WHERE id = ?",
                String.class,
                orderId
        );
    }

    private String fetchDeliveryStatus(UUID deliveryId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM deliveries WHERE id = ?",
                String.class,
                deliveryId
        );
    }

    private Object fetchTimestampColumn(String table, String column, UUID id) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM " + table + " WHERE id = ?",
                Object.class,
                id
        );
    }

    private int fetchRiderLoad(UUID riderId) {
        Integer load = jdbcTemplate.queryForObject(
                "SELECT current_load FROM riders WHERE id = ?",
                Integer.class,
                riderId
        );
        return load != null ? load : -1;
    }

    private int countOrderEvents(UUID orderId, String eventType) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_events WHERE order_id = ? AND event_type = ?",
                Integer.class,
                orderId,
                eventType
        );
        return count != null ? count : -1;
    }
}

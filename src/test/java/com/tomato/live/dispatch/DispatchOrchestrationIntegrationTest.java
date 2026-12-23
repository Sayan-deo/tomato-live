package com.tomato.live.dispatch;

import com.tomato.live.dispatch.scheduler.DispatchRetryScheduler;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.dispatch.service.DispatchService.DispatchResult;
import com.tomato.live.outbox.OutboxPublisher;
import com.tomato.live.outbox.OutboxService;
import com.tomato.live.rider.service.RiderGeoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageListenerContainer;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@SpringBootTest
class DispatchOrchestrationIntegrationTest {

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private DispatchRetryScheduler dispatchRetryScheduler;

    @Autowired
    private RiderGeoService riderGeoService;

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private RabbitListenerEndpointRegistry listenerRegistry;

    @Value("${riders.geo.key}")
    private String geoKey;

    @Value("${outbox.rabbitmq.tests.enabled:false}")
    private boolean rabbitTestsEnabled;

    @Value("${dispatch.exchange}")
    private String dispatchExchange;

    @Value("${dispatch.queue}")
    private String dispatchQueue;

    @Value("${dispatch.routing-key}")
    private String dispatchRoutingKey;

    @Value("${dispatch.dead-letter.queue}")
    private String dispatchDlq;

    @BeforeEach
    void resetGeoAndRabbitState() {
        if (riderGeoService.isEnabled()) {
            redisTemplate.delete(geoKey);
        }
        if (rabbitTestsEnabled) {
            amqpAdmin.initialize();
            amqpAdmin.purgeQueue(dispatchQueue, true);
            amqpAdmin.purgeQueue(dispatchDlq, true);
            jdbcTemplate.update("DELETE FROM outbox_events");
        }
    }

    @Test
    void readyPaidOrderWithOneNearbyRiderCreatesOnePendingOffer() {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        UUID restaurantId = createRestaurant(true, 26.9124, 75.7873);
        UUID orderId = createOrder(restaurantId, "READY", "SUCCEEDED", 26.9250, 75.7900);
        UUID riderId = createOnlineGeoRider(2, 0, 26.9150, 75.7873);

        DispatchResult result = dispatchService.dispatch(orderId);

        assertEquals(DispatchResult.OFFER_CREATED, result);
        assertEquals(List.of(riderId), findPendingOfferRiders(orderId));
        assertEquals(1, fetchRiderLoad(riderId));
    }

    @Test
    void threeRidersAtDifferentDistancesSelectsNearestEligibleRiderAroundRestaurant() {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        // Restaurant at (26.9124, 75.7873); delivery address far away at (27.0500, 75.7873)
        UUID restaurantId = createRestaurant(true, 26.9124, 75.7873);
        UUID orderId = createOrder(restaurantId, "READY", "SUCCEEDED", 27.0500, 75.7873);

        UUID nearestRider = createOnlineGeoRider(2, 0, 26.9140, 75.7873);   // ~0.18 km
        UUID midRider = createOnlineGeoRider(2, 0, 26.9250, 75.7873);       // ~1.40 km
        UUID farRider = createOnlineGeoRider(2, 0, 26.9400, 75.7873);       // ~3.07 km
        UUID nearCustomer = createOnlineGeoRider(2, 0, 27.0500, 75.7873);   // ~15.3 km from restaurant

        DispatchResult result = dispatchService.dispatch(orderId);

        assertEquals(DispatchResult.OFFER_CREATED, result);
        assertEquals(List.of(nearestRider), findPendingOfferRiders(orderId));
        assertEquals(1, fetchRiderLoad(nearestRider));
        assertEquals(0, fetchRiderLoad(midRider));
        assertEquals(0, fetchRiderLoad(farRider));
        assertEquals(0, fetchRiderLoad(nearCustomer));
    }

    @Test
    void nearestRiderBecomingUnavailableFallsThroughToNextEligibleRider() throws Exception {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        UUID restaurantId = createRestaurant(true, 26.9124, 75.7873);
        UUID orderOne = createOrder(restaurantId, "READY", "SUCCEEDED", 26.9200, 75.7900);
        UUID orderTwo = createOrder(restaurantId, "READY", "SUCCEEDED", 26.9210, 75.7910);

        // Nearest rider has capacity 2, load 1 -> only 1 slot left
        UUID nearestRider = createOnlineGeoRider(2, 1, 26.9135, 75.7873);
        UUID backupRider = createOnlineGeoRider(2, 0, 26.9200, 75.7873);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<DispatchResult> f1 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return dispatchService.dispatch(orderOne);
            });
            Future<DispatchResult> f2 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return dispatchService.dispatch(orderTwo);
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            assertEquals(DispatchResult.OFFER_CREATED, f1.get(10, TimeUnit.SECONDS));
            assertEquals(DispatchResult.OFFER_CREATED, f2.get(10, TimeUnit.SECONDS));

            List<UUID> riderForOne = findPendingOfferRiders(orderOne);
            List<UUID> riderForTwo = findPendingOfferRiders(orderTwo);
            assertEquals(1, riderForOne.size());
            assertEquals(1, riderForTwo.size());
            assertEquals(
                    Set.of(nearestRider, backupRider),
                    Set.of(riderForOne.get(0), riderForTwo.get(0))
            );
            assertEquals(2, fetchRiderLoad(nearestRider));
            assertEquals(1, fetchRiderLoad(backupRider));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void allRidersOfflineLeavesOrderReadyWithNoOffer() {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        UUID restaurantId = createRestaurant(true, 26.9124, 75.7873);
        UUID orderId = createOrder(restaurantId, "READY", "SUCCEEDED", 26.9200, 75.7900);

        // Rider present in Redis GEO but offline in PostgreSQL
        UUID offlineRider = createRider(false, 2, 0, Instant.now());
        riderGeoService.upsertLocation(offlineRider, 26.9130, 75.7873);

        DispatchResult result = dispatchService.dispatch(orderId);

        assertEquals(DispatchResult.NO_CANDIDATE_AVAILABLE, result);
        assertEquals(0, countOffersForOrder(orderId));
        assertEquals("READY", fetchOrderStatus(orderId));
    }

    @Test
    void inactiveRestaurantIsNotDispatched() {
        UUID inactiveRestaurantId = createRestaurant(false, 26.9124, 75.7873);
        UUID orderId = createOrder(inactiveRestaurantId, "READY", "SUCCEEDED", 26.9200, 75.7900);

        DispatchResult result = dispatchService.dispatch(orderId);

        assertEquals(DispatchResult.RESTAURANT_UNAVAILABLE, result);
        assertEquals(0, countOffersForOrder(orderId));
    }

    @Test
    void restaurantWithMissingCoordinatesIsNotDispatched() {
        UUID nullCoordRestaurantId = createRestaurant(true, null, null);
        UUID orderId = createOrder(nullCoordRestaurantId, "READY", "SUCCEEDED", 26.9200, 75.7900);

        DispatchResult result = dispatchService.dispatch(orderId);

        assertEquals(DispatchResult.RESTAURANT_UNAVAILABLE, result);
        assertEquals(0, countOffersForOrder(orderId));
    }

    @Test
    void duplicateOrderReadyDispatchDoesNotCreateDuplicateOffer() {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        UUID restaurantId = createRestaurant(true, 26.9124, 75.7873);
        UUID orderId = createOrder(restaurantId, "READY", "SUCCEEDED", 26.9200, 75.7900);
        UUID riderId = createOnlineGeoRider(2, 0, 26.9140, 75.7873);

        assertEquals(DispatchResult.OFFER_CREATED, dispatchService.dispatch(orderId));
        assertEquals(DispatchResult.ALREADY_HAS_PENDING_OFFER, dispatchService.dispatch(orderId));

        assertEquals(1, countOffersForOrder(orderId));
        assertEquals(1, fetchRiderLoad(riderId));
    }

    @Test
    void twoConcurrentConsumersForSameOrderCreateAtMostOnePendingOffer() throws Exception {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        UUID restaurantId = createRestaurant(true, 26.9124, 75.7873);
        UUID orderId = createOrder(restaurantId, "READY", "SUCCEEDED", 26.9200, 75.7900);
        UUID riderOne = createOnlineGeoRider(2, 0, 26.9135, 75.7873);
        UUID riderTwo = createOnlineGeoRider(2, 0, 26.9160, 75.7873);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<DispatchResult> f1 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return dispatchService.dispatch(orderId);
            });
            Future<DispatchResult> f2 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return dispatchService.dispatch(orderId);
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            DispatchResult r1 = f1.get(10, TimeUnit.SECONDS);
            DispatchResult r2 = f2.get(10, TimeUnit.SECONDS);

            long createdCount = (r1 == DispatchResult.OFFER_CREATED ? 1 : 0)
                    + (r2 == DispatchResult.OFFER_CREATED ? 1 : 0);
            assertEquals(1, createdCount, "Exactly one concurrent dispatch may create an offer");
            assertTrue(
                    r1 == DispatchResult.OFFER_CREATED
                            || r1 == DispatchResult.ALREADY_HAS_PENDING_OFFER,
                    "Unexpected result for r1: " + r1
            );
            assertTrue(
                    r2 == DispatchResult.OFFER_CREATED
                            || r2 == DispatchResult.ALREADY_HAS_PENDING_OFFER,
                    "Unexpected result for r2: " + r2
            );
            assertEquals(1, countOffersForOrder(orderId));
            assertEquals(1, fetchRiderLoad(riderOne) + fetchRiderLoad(riderTwo));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void skipsRiderAlreadyOfferedThisOrder() {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        UUID restaurantId = createRestaurant(true, 26.9124, 75.7873);
        UUID orderId = createOrder(restaurantId, "READY", "SUCCEEDED", 26.9300, 75.7900);

        UUID previouslyRejectedRider = createOnlineGeoRider(2, 0, 26.9140, 75.7873);
        UUID nextNearestRider = createOnlineGeoRider(2, 0, 26.9220, 75.7873);

        jdbcTemplate.update(
                """
                INSERT INTO rider_offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'REJECTED', ?)
                """,
                UUID.randomUUID(),
                orderId,
                previouslyRejectedRider,
                Timestamp.from(Instant.now().minusSeconds(10))
        );

        DispatchResult result = dispatchService.dispatch(orderId);

        assertEquals(DispatchResult.OFFER_CREATED, result);
        assertEquals(List.of(nextNearestRider), findPendingOfferRiders(orderId));
        assertEquals(0, fetchRiderLoad(previouslyRejectedRider));
        assertEquals(1, fetchRiderLoad(nextNearestRider));
    }

    @Test
    void schedulerDispatchesOrderWhenRiderBecomesAvailableAndSkipsOrdersWithPendingOffer() {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        // Ensure no leftover synthetic 2020-01-01 orders from prior runs compete for the test rider
        jdbcTemplate.update(
                "UPDATE orders SET status = 'CANCELLED' WHERE status = 'READY' AND updated_at <= ?",
                Timestamp.from(Instant.parse("2020-01-02T00:00:00Z"))
        );

        UUID restaurantId = createRestaurant(true, 12.9716, 77.5946);
        UUID orderId = createOrder(restaurantId, "READY", "SUCCEEDED", 12.9800, 77.6000);
        jdbcTemplate.update(
                "UPDATE orders SET updated_at = ? WHERE id = ?",
                Timestamp.from(Instant.parse("2020-01-01T00:00:00Z")),
                orderId
        );

        try {
            assertEquals(DispatchResult.NO_CANDIDATE_AVAILABLE, dispatchService.dispatch(orderId));
            assertEquals(0, countOffersForOrder(orderId));

            // Rider comes online later -> scheduler picks up order and creates offer
            UUID riderId = createOnlineGeoRider(2, 0, 12.9725, 77.5950);
            dispatchRetryScheduler.retryUnassignedOrders();

            assertEquals(List.of(riderId), findPendingOfferRiders(orderId));
            assertEquals(1, fetchRiderLoad(riderId));

            // Running scheduler again when a PENDING offer already exists must not create another
            UUID secondRiderId = createOnlineGeoRider(2, 0, 12.9726, 77.5951);
            dispatchRetryScheduler.retryUnassignedOrders();

            assertEquals(1, countOffersForOrder(orderId));
            assertEquals(1, fetchRiderLoad(riderId));
            assertEquals(0, fetchRiderLoad(secondRiderId));
        } finally {
            jdbcTemplate.update(
                    "UPDATE orders SET status = 'CANCELLED' WHERE id = ?",
                    orderId
            );
        }
    }

    @Test
    void rabbitMqListenerConsumesOrderReadyAndDeadLettersMessageAfterRetriesExhausted() throws Exception {
        assumeTrue(
                rabbitTestsEnabled && riderGeoService.isEnabled(),
                "RabbitMQ + Redis GEO required for live consumer + DLQ test"
        );

        MessageListenerContainer container =
                listenerRegistry.getListenerContainer("orderReadyListener");
        assertNotNull(container, "Expected orderReadyListener container to be registered");

        UUID restaurantId = createRestaurant(true, 26.9124, 75.7873);
        UUID orderId = createOrder(restaurantId, "READY", "SUCCEEDED", 26.9200, 75.7900);
        UUID riderId = createOnlineGeoRider(2, 0, 26.9145, 75.7873);

        container.start();
        try {
            // 1. Happy path: Outbox -> RabbitMQ -> OrderReadyListener -> Offer created
            outboxService.publishOrderReady(orderId);
            outboxPublisher.publishPendingEvents();

            long deadline = System.currentTimeMillis() + 8_000;
            List<UUID> offeredRiders = List.of();
            while (System.currentTimeMillis() < deadline) {
                offeredRiders = findPendingOfferRiders(orderId);
                if (!offeredRiders.isEmpty()) {
                    break;
                }
                Thread.sleep(100);
            }

            assertEquals(List.of(riderId), offeredRiders);
            assertEquals(1, fetchRiderLoad(riderId));

            // 2. Processing failure -> retried (max-retries=2) -> native DLX routes to tomato.dispatch.dead
            rabbitTemplate.convertAndSend(dispatchExchange, dispatchRoutingKey, "{malformed-json");

            Message dlqMessage = rabbitTemplate.receive(dispatchDlq, 8_000);
            assertNotNull(dlqMessage, "Message should reach dead-letter queue after retries exhaust");
            assertEquals("{malformed-json", new String(dlqMessage.getBody()));
            assertNotNull(
                    dlqMessage.getMessageProperties().getHeaders().get("x-death"),
                    "RabbitMQ native DLX should populate x-death header"
            );
        } finally {
            container.stop();
        }
    }

    private UUID createRestaurant(boolean active, Double latitude, Double longitude) {
        UUID userId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (id, email, password_hash, role, enabled)
                VALUES (?, ?, ?, ?, ?)
                """,
                userId,
                "stage2-rest-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication",
                "RESTAURANT",
                true
        );

        jdbcTemplate.update(
                """
                INSERT INTO restaurants (id, user_id, name, latitude, longitude, active)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                restaurantId,
                userId,
                "Stage 2 Restaurant",
                latitude,
                longitude,
                active
        );

        return restaurantId;
    }

    private UUID createOrder(
            UUID restaurantId,
            String status,
            String paymentStatus,
            Double deliveryLat,
            Double deliveryLon
    ) {
        UUID customerUserId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (id, email, password_hash, role, enabled)
                VALUES (?, ?, ?, ?, ?)
                """,
                customerUserId,
                "stage2-cust-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication",
                "CUSTOMER",
                true
        );

        jdbcTemplate.update(
                """
                INSERT INTO customers (id, user_id, full_name, phone)
                VALUES (?, ?, ?, ?)
                """,
                customerId,
                customerUserId,
                "Stage 2 Customer",
                "9999999999"
        );

        jdbcTemplate.update(
                """
                INSERT INTO orders (
                    id, customer_id, restaurant_id, status, payment_status,
                    total, idempotency_key, assigned_rider_id,
                    delivery_latitude, delivery_longitude
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                """,
                orderId,
                customerId,
                restaurantId,
                status,
                paymentStatus,
                new BigDecimal("300.00"),
                "stage2-key-" + UUID.randomUUID(),
                deliveryLat,
                deliveryLon
        );

        return orderId;
    }

    private UUID createRider(boolean online, int capacity, int currentLoad, Instant lastSeenAt) {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (id, email, password_hash, role, enabled)
                VALUES (?, ?, ?, ?, ?)
                """,
                userId,
                "stage2-rider-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication",
                "RIDER",
                true
        );

        jdbcTemplate.update(
                """
                INSERT INTO riders (id, user_id, full_name, capacity, current_load, online, last_seen_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                riderId,
                userId,
                "Stage 2 Rider",
                capacity,
                currentLoad,
                online,
                lastSeenAt != null ? Timestamp.from(lastSeenAt) : null
        );

        return riderId;
    }

    private UUID createOnlineGeoRider(int capacity, int currentLoad, double lat, double lon) {
        Instant now = Instant.now();
        UUID riderId = createRider(true, capacity, currentLoad, now);

        jdbcTemplate.update(
                """
                INSERT INTO rider_locations (rider_id, latitude, longitude, recorded_at)
                VALUES (?, ?, ?, ?)
                """,
                riderId,
                lat,
                lon,
                Timestamp.from(now)
        );

        riderGeoService.upsertLocation(riderId, lat, lon);
        return riderId;
    }

    private List<UUID> findPendingOfferRiders(UUID orderId) {
        return jdbcTemplate.query(
                "SELECT rider_id FROM rider_offers WHERE order_id = ? AND status = 'PENDING'",
                (rs, rowNum) -> rs.getObject("rider_id", UUID.class),
                orderId
        );
    }

    private String fetchOrderStatus(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM orders WHERE id = ?",
                String.class,
                orderId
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

    private int countOffersForOrder(UUID orderId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_offers WHERE order_id = ?",
                Integer.class,
                orderId
        );
        return count != null ? count : -1;
    }
}

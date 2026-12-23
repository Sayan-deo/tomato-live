package com.tomato.live.dispatch;

import com.tomato.live.dispatch.service.RiderOfferReservationService;
import com.tomato.live.dispatch.service.RiderOfferReservationService.OfferReservation;
import com.tomato.live.dispatch.service.RiderOfferReservationService.ReservationOutcome;
import com.tomato.live.dispatch.service.RiderOfferReservationService.ReservationResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class RiderOfferReservationIntegrationTest {

    @Autowired
    private RiderOfferReservationService reservationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void reservesSlotAndCreatesPendingOfferForReadyPaidOrderAndAvailableRider() {
        UUID orderId = createOrder("READY", "SUCCEEDED", null);
        UUID riderId = createRider(true, 2, 0, Instant.now());

        Instant before = Instant.now();
        ReservationResult result = reservationService.reserve(orderId, riderId);
        Instant after = Instant.now();

        assertEquals(ReservationOutcome.RESERVED, result.outcome());
        OfferReservation reservation = result.reservation();
        assertNotNull(reservation);
        assertEquals(orderId, reservation.orderId());
        assertEquals(riderId, reservation.riderId());
        assertNotNull(reservation.offerId());

        long timeoutSeconds = Duration.between(before, reservation.expiresAt()).getSeconds();
        assertTrue(timeoutSeconds >= 28 && timeoutSeconds <= 32,
                "Expected offer expiry ~30s ahead, got " + timeoutSeconds + "s");
        assertTrue(!reservation.expiresAt().isAfter(after.plusSeconds(31)));

        assertEquals(1, fetchRiderLoad(riderId));

        Map<String, Object> offerRow = jdbcTemplate.queryForMap(
                "SELECT id, order_id, rider_id, status, expires_at FROM rider_offers WHERE id = ?",
                reservation.offerId()
        );
        assertEquals(orderId, offerRow.get("order_id"));
        assertEquals(riderId, offerRow.get("rider_id"));
        assertEquals("PENDING", offerRow.get("status"));
        assertNotNull(toInstant(offerRow.get("expires_at")));
    }

    @Test
    void doesNotReserveForPlacedOrder() {
        UUID orderId = createOrder("PLACED", "SUCCEEDED", null);
        UUID riderId = createRider(true, 2, 0, Instant.now());

        ReservationResult result = reservationService.reserve(orderId, riderId);

        assertEquals(ReservationOutcome.ORDER_NOT_ELIGIBLE, result.outcome());
        assertNull(result.reservation());
        assertEquals(0, fetchRiderLoad(riderId));
        assertEquals(0, countOffersForOrder(orderId));
    }

    @Test
    void doesNotReserveForUnpaidOrder() {
        UUID orderId = createOrder("READY", "PENDING", null);
        UUID riderId = createRider(true, 2, 0, Instant.now());

        ReservationResult result = reservationService.reserve(orderId, riderId);

        assertEquals(ReservationOutcome.ORDER_NOT_ELIGIBLE, result.outcome());
        assertNull(result.reservation());
        assertEquals(0, fetchRiderLoad(riderId));
        assertEquals(0, countOffersForOrder(orderId));
    }

    @Test
    void doesNotReserveForAlreadyAssignedOrder() {
        UUID assignedRiderId = createRider(true, 2, 1, Instant.now());
        UUID orderId = createOrder("READY", "SUCCEEDED", assignedRiderId);
        UUID otherRiderId = createRider(true, 2, 0, Instant.now());

        ReservationResult result = reservationService.reserve(orderId, otherRiderId);

        assertEquals(ReservationOutcome.ORDER_ALREADY_ASSIGNED, result.outcome());
        assertNull(result.reservation());
        assertEquals(0, fetchRiderLoad(otherRiderId));
        assertEquals(0, countOffersForOrder(orderId));
    }

    @Test
    void returnsNotFoundOutcomesForMissingOrderOrRider() {
        UUID riderId = createRider(true, 2, 0, Instant.now());
        ReservationResult missingOrder = reservationService.reserve(UUID.randomUUID(), riderId);
        assertEquals(ReservationOutcome.ORDER_NOT_FOUND, missingOrder.outcome());
        assertNull(missingOrder.reservation());

        UUID orderId = createOrder("READY", "SUCCEEDED", null);
        ReservationResult missingRider = reservationService.reserve(orderId, UUID.randomUUID());
        assertEquals(ReservationOutcome.RIDER_NOT_FOUND, missingRider.outcome());
        assertNull(missingRider.reservation());
    }

    @Test
    void doesNotReserveForOfflineRider() {
        UUID orderId = createOrder("READY", "SUCCEEDED", null);
        UUID riderId = createRider(false, 2, 0, Instant.now());

        ReservationResult result = reservationService.reserve(orderId, riderId);

        assertEquals(ReservationOutcome.RIDER_UNAVAILABLE, result.outcome());
        assertNull(result.reservation());
        assertEquals(0, fetchRiderLoad(riderId));
        assertEquals(0, countOffersForOrder(orderId));
    }

    @Test
    void doesNotReserveForStaleHeartbeatRider() {
        UUID orderId = createOrder("READY", "SUCCEEDED", null);
        UUID riderId = createRider(true, 2, 0, Instant.now().minusSeconds(90));

        ReservationResult result = reservationService.reserve(orderId, riderId);

        assertEquals(ReservationOutcome.RIDER_UNAVAILABLE, result.outcome());
        assertNull(result.reservation());
        assertEquals(0, fetchRiderLoad(riderId));
        assertEquals(0, countOffersForOrder(orderId));
    }

    @Test
    void doesNotReserveForRiderAtCapacity() {
        UUID orderId = createOrder("READY", "SUCCEEDED", null);
        UUID riderId = createRider(true, 2, 2, Instant.now());

        ReservationResult result = reservationService.reserve(orderId, riderId);

        assertEquals(ReservationOutcome.RIDER_UNAVAILABLE, result.outcome());
        assertNull(result.reservation());
        assertEquals(2, fetchRiderLoad(riderId));
        assertEquals(0, countOffersForOrder(orderId));
    }

    @Test
    void doesNotCreateDuplicateOfferWhenOrderAlreadyHasPendingOffer() {
        UUID orderId = createOrder("READY", "SUCCEEDED", null);
        UUID firstRiderId = createRider(true, 2, 0, Instant.now());
        UUID secondRiderId = createRider(true, 2, 0, Instant.now());

        ReservationResult first = reservationService.reserve(orderId, firstRiderId);
        assertEquals(ReservationOutcome.RESERVED, first.outcome());

        ReservationResult second = reservationService.reserve(orderId, secondRiderId);
        assertEquals(ReservationOutcome.PENDING_OFFER_EXISTS, second.outcome());
        assertNull(second.reservation());

        assertEquals(1, fetchRiderLoad(firstRiderId));
        assertEquals(0, fetchRiderLoad(secondRiderId));
        assertEquals(1, countOffersForOrder(orderId));
    }

    @Test
    void doesNotReOfferSameRiderWhoPreviouslyRejectedOrder() {
        UUID orderId = createOrder("READY", "SUCCEEDED", null);
        UUID riderId = createRider(true, 2, 0, Instant.now());

        jdbcTemplate.update(
                """
                INSERT INTO rider_offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'REJECTED', ?)
                """,
                UUID.randomUUID(),
                orderId,
                riderId,
                Timestamp.from(Instant.now().minusSeconds(10))
        );

        ReservationResult result = reservationService.reserve(orderId, riderId);

        assertEquals(ReservationOutcome.RIDER_ALREADY_OFFERED, result.outcome());
        assertNull(result.reservation());
        assertEquals(0, fetchRiderLoad(riderId));
        assertEquals(1, countOffersForOrder(orderId));
    }

    @Test
    void twoConcurrentOrdersCompetingForFinalSlotAllowExactlyOneReservation() throws Exception {
        UUID orderOne = createOrder("READY", "SUCCEEDED", null);
        UUID orderTwo = createOrder("READY", "SUCCEEDED", null);
        // Rider has capacity 2 and current_load 1 -> exactly 1 slot left
        UUID riderId = createRider(true, 2, 1, Instant.now());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<ReservationResult> f1 = executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return reservationService.reserve(orderOne, riderId);
            });
            Future<ReservationResult> f2 = executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return reservationService.reserve(orderTwo, riderId);
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            ReservationResult r1 = f1.get(10, TimeUnit.SECONDS);
            ReservationResult r2 = f2.get(10, TimeUnit.SECONDS);

            long successes = (r1.isReserved() ? 1 : 0) + (r2.isReserved() ? 1 : 0);
            assertEquals(1, successes, "Exactly one order must win the rider's final capacity slot");
            assertTrue(
                    r1.outcome() == ReservationOutcome.RESERVED
                            || r1.outcome() == ReservationOutcome.RIDER_UNAVAILABLE,
                    "Unexpected outcome for r1: " + r1.outcome()
            );
            assertTrue(
                    r2.outcome() == ReservationOutcome.RESERVED
                            || r2.outcome() == ReservationOutcome.RIDER_UNAVAILABLE,
                    "Unexpected outcome for r2: " + r2.outcome()
            );
            assertEquals(2, fetchRiderLoad(riderId), "Rider load must reach capacity and never exceed it");

            Integer offersForRider = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM rider_offers WHERE rider_id = ?",
                    Integer.class,
                    riderId
            );
            assertEquals(1, offersForRider);
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private UUID createOrder(String status, String paymentStatus, UUID assignedRiderId) {
        UUID customerUserId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID restaurantUserId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (id, email, password_hash, role, enabled)
                VALUES (?, ?, ?, ?, ?)
                """,
                customerUserId,
                "dispatch-cust-" + UUID.randomUUID() + "@test.com",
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
                "Dispatch Test Customer",
                "9999999999"
        );

        jdbcTemplate.update(
                """
                INSERT INTO users (id, email, password_hash, role, enabled)
                VALUES (?, ?, ?, ?, ?)
                """,
                restaurantUserId,
                "dispatch-rest-" + UUID.randomUUID() + "@test.com",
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
                restaurantUserId,
                "Dispatch Test Restaurant",
                26.9124,
                75.7873,
                true
        );

        jdbcTemplate.update(
                """
                INSERT INTO orders (
                    id, customer_id, restaurant_id, status, payment_status,
                    total, idempotency_key, assigned_rider_id,
                    delivery_latitude, delivery_longitude
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                orderId,
                customerId,
                restaurantId,
                status,
                paymentStatus,
                new BigDecimal("250.00"),
                "dispatch-key-" + UUID.randomUUID(),
                assignedRiderId,
                26.9200,
                75.7900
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
                "dispatch-rider-" + UUID.randomUUID() + "@test.com",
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
                "Dispatch Test Rider",
                capacity,
                currentLoad,
                online,
                lastSeenAt != null ? Timestamp.from(lastSeenAt) : null
        );

        return riderId;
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

    private Instant toInstant(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (value instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        throw new AssertionError("Unexpected timestamp type: " + value);
    }
}

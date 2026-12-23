package com.tomato.live.dispatch.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class RiderOfferReservationService {

    private final JdbcTemplate jdbcTemplate;
    private final long offerTimeoutSeconds;
    private final long staleAfterSeconds;

    public RiderOfferReservationService(
            JdbcTemplate jdbcTemplate,
            @Value("${dispatch.offer-timeout-seconds:30}")
            long offerTimeoutSeconds,
            @Value("${riders.availability.stale-after-seconds:60}")
            long staleAfterSeconds
    ) {
        if (offerTimeoutSeconds <= 0 || staleAfterSeconds <= 0) {
            throw new IllegalArgumentException(
                    "Timeout values must be positive"
            );
        }

        this.jdbcTemplate = jdbcTemplate;
        this.offerTimeoutSeconds = offerTimeoutSeconds;
        this.staleAfterSeconds = staleAfterSeconds;
    }

    public record OfferReservation(
            UUID offerId,
            UUID orderId,
            UUID riderId,
            Instant expiresAt
    ) {}

    public enum ReservationOutcome {
        RESERVED,
        ORDER_NOT_FOUND,
        ORDER_NOT_ELIGIBLE,
        ORDER_ALREADY_ASSIGNED,
        PENDING_OFFER_EXISTS,
        RIDER_ALREADY_OFFERED,
        RIDER_NOT_FOUND,
        RIDER_UNAVAILABLE
    }

    public record ReservationResult(
            ReservationOutcome outcome,
            OfferReservation reservation
    ) {
        public ReservationResult {
            if (outcome == null) {
                throw new IllegalArgumentException(
                        "Reservation outcome cannot be null"
                );
            }

            if ((outcome == ReservationOutcome.RESERVED)
                    != (reservation != null)) {
                throw new IllegalArgumentException(
                        "Only RESERVED results may contain a reservation"
                );
            }
        }

        public boolean isReserved() {
            return outcome == ReservationOutcome.RESERVED;
        }
    }

    private record LockedOrder(
            UUID id,
            String status,
            String paymentStatus,
            UUID assignedRiderId
    ) {}

    /**
     * Reserves one rider capacity slot and creates a PENDING offer.
     *
     * Lock ordering is always:
     *     order row -> rider row
     *
     * The order lock serializes competing dispatch attempts for the same
     * order. The rider lock serializes capacity reservations across orders.
     * Capacity increment and offer insertion commit or roll back together.
     */
    @Transactional
    public ReservationResult reserve(UUID orderId, UUID riderId) {

        Instant now = Instant.now();
        Instant cutoff = now.minusSeconds(staleAfterSeconds);
        Instant expiresAt = now.plusSeconds(offerTimeoutSeconds);

        // 1. Lock the order regardless of its current state.
        //    Do not filter READY/paid/unassigned in this query: we need
        //    to distinguish the reason reservation cannot proceed.
        List<LockedOrder> orders = jdbcTemplate.query(
                """
                SELECT id, status, payment_status, assigned_rider_id
                FROM orders
                WHERE id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedOrder(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getString("payment_status"),
                        rs.getObject("assigned_rider_id", UUID.class)
                ),
                orderId
        );

        if (orders.isEmpty()) {
            return result(ReservationOutcome.ORDER_NOT_FOUND);
        }

        LockedOrder order = orders.getFirst();

        // 2. Assignment is a distinct terminal outcome.
        if (order.assignedRiderId() != null) {
            return result(ReservationOutcome.ORDER_ALREADY_ASSIGNED);
        }

        // 3. The order must be READY and paid.
        if (!"READY".equals(order.status())
                || !"SUCCEEDED".equals(order.paymentStatus())) {
            return result(ReservationOutcome.ORDER_NOT_ELIGIBLE);
        }

        // 4. Check for an existing pending offer before checking rider
        //    history. The order lock makes this check authoritative among
        //    callers using this reservation service.
        Boolean hasPendingOffer = jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM rider_offers
                    WHERE order_id = ?
                      AND status = 'PENDING'
                )
                """,
                Boolean.class,
                orderId
        );

        if (Boolean.TRUE.equals(hasPendingOffer)) {
            return result(ReservationOutcome.PENDING_OFFER_EXISTS);
        }

        // 5. A rider who has already received an offer for this order
        //    must not receive it again, even if the previous offer ended.
        Boolean riderAlreadyOffered = jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM rider_offers
                    WHERE order_id = ?
                      AND rider_id = ?
                )
                """,
                Boolean.class,
                orderId,
                riderId
        );

        if (Boolean.TRUE.equals(riderAlreadyOffered)) {
            return result(ReservationOutcome.RIDER_ALREADY_OFFERED);
        }

        // 6. Lock the rider only after the order lock.
        List<UUID> riders = jdbcTemplate.query(
                """
                SELECT id
                FROM riders
                WHERE id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                riderId
        );

        if (riders.isEmpty()) {
            return result(ReservationOutcome.RIDER_NOT_FOUND);
        }

        // 7. Atomically reserve one capacity slot.
        //    Keep the predicates in the UPDATE as a final safety check.
        int updated = jdbcTemplate.update(
                """
                UPDATE riders
                SET current_load = current_load + 1
                WHERE id = ?
                  AND online = TRUE
                  AND current_load < capacity
                  AND last_seen_at >= ?
                """,
                riderId,
                Timestamp.from(cutoff)
        );

        if (updated != 1) {
            return result(ReservationOutcome.RIDER_UNAVAILABLE);
        }

        // 8. Insert the offer in the same transaction as the capacity
        //    increment. Any insert failure rolls the increment back.
        UUID offerId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO rider_offers (
                    id,
                    order_id,
                    rider_id,
                    status,
                    expires_at
                )
                VALUES (?, ?, ?, 'PENDING', ?)
                """,
                offerId,
                orderId,
                riderId,
                Timestamp.from(expiresAt)
        );

        OfferReservation reservation = new OfferReservation(
                offerId,
                orderId,
                riderId,
                expiresAt
        );

        return new ReservationResult(
                ReservationOutcome.RESERVED,
                reservation
        );
    }

    private ReservationResult result(ReservationOutcome outcome) {
        return new ReservationResult(outcome, null);
    }
}

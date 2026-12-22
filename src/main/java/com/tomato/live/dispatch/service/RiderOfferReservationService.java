package com.tomato.live.dispatch.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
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

    /**
     * Reserves one rider slot and creates a pending offer.
     *
     * Returns empty if the order or rider is not eligible,
     * if the order already has a pending offer, or if this rider
     * already has an offer record for this order.
     *
     * All database changes commit or roll back together.
     */
    @Transactional
    public Optional<OfferReservation> reserve(
            UUID orderId,
            UUID riderId
    ) {
        Instant now = Instant.now();
        Instant cutoff = now.minusSeconds(staleAfterSeconds);
        Instant expiresAt = now.plusSeconds(offerTimeoutSeconds);

        // 1. Lock the order first (consistent lock order: order -> rider).
        List<UUID> orders = jdbcTemplate.query(
                """
                SELECT id
                FROM orders
                WHERE id = ?
                  AND status = 'READY'
                  AND payment_status = 'SUCCEEDED'
                  AND assigned_rider_id IS NULL
                FOR UPDATE
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                orderId
        );

        if (orders.isEmpty()) {
            return Optional.empty();
        }

        // 2. Do not create multiple simultaneous pending offers for an order,
        //    and do not re-offer the same order to a rider already offered it.
        Boolean hasExistingConflict = jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM rider_offers
                    WHERE order_id = ?
                      AND (status = 'PENDING' OR rider_id = ?)
                )
                """,
                Boolean.class,
                orderId,
                riderId
        );

        if (Boolean.TRUE.equals(hasExistingConflict)) {
            return Optional.empty();
        }

        // 3. Lock the rider row.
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
            return Optional.empty();
        }

        // 4. Atomically reserve capacity under the row lock.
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
            return Optional.empty();
        }

        // 5. Create the pending offer.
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

        return Optional.of(
                new OfferReservation(
                        offerId,
                        orderId,
                        riderId,
                        expiresAt
                )
        );
    }
}

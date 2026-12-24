package com.tomato.live.dispatch.service;

import com.tomato.live.dispatch.dto.OfferActionResponse;
import com.tomato.live.tracking.service.TrackingEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class RiderOfferService {

    private static final Logger log =
            LoggerFactory.getLogger(RiderOfferService.class);

    private final JdbcTemplate jdbcTemplate;
    private final DispatchService dispatchService;
    private final TrackingEventPublisher trackingEventPublisher;

    public RiderOfferService(
            JdbcTemplate jdbcTemplate,
            DispatchService dispatchService,
            TrackingEventPublisher trackingEventPublisher
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.dispatchService = dispatchService;
        this.trackingEventPublisher = trackingEventPublisher;
    }

    private record OfferReference(
            UUID orderId,
            UUID riderId
    ) {}

    private record LockedOffer(
            UUID id,
            UUID orderId,
            UUID riderId,
            String status,
            Instant expiresAt
    ) {}

    private record LockedOrder(
            String status,
            String paymentStatus,
            UUID assignedRiderId
    ) {}

    private void verifyOwnership(
            UUID authenticatedUserId,
            UUID riderId
    ) {
        Boolean owned = jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1
                    FROM riders
                    WHERE id = ?
                      AND user_id = ?
                )
                """,
                Boolean.class,
                riderId,
                authenticatedUserId
        );

        if (!Boolean.TRUE.equals(owned)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You are not authorized to access this rider"
            );
        }
    }

    private OfferReference findReference(UUID offerId) {

        List<OfferReference> references = jdbcTemplate.query(
                """
                SELECT order_id, rider_id
                FROM rider_offers
                WHERE id = ?
                """,
                (rs, rowNum) -> new OfferReference(
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class)
                ),
                offerId
        );

        if (references.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Offer not found"
            );
        }

        return references.get(0);
    }

    private LockedOrder lockOrder(UUID orderId) {

        List<LockedOrder> orders = jdbcTemplate.query(
                """
                SELECT status, payment_status, assigned_rider_id
                FROM orders
                WHERE id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedOrder(
                        rs.getString("status"),
                        rs.getString("payment_status"),
                        rs.getObject("assigned_rider_id", UUID.class)
                ),
                orderId
        );

        if (orders.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Order not found"
            );
        }

        return orders.get(0);
    }

    private void lockRider(UUID riderId) {

        List<UUID> riders = jdbcTemplate.query(
                """
                SELECT id
                FROM riders
                WHERE id = ?
                FOR UPDATE
                """,
                (rs, rowNum) ->
                        rs.getObject("id", UUID.class),
                riderId
        );

        if (riders.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Rider not found"
            );
        }
    }

    private LockedOffer lockOffer(UUID offerId) {

        List<LockedOffer> offers = jdbcTemplate.query(
                """
                SELECT id, order_id, rider_id, status, expires_at
                FROM rider_offers
                WHERE id = ?
                FOR UPDATE
                """,
                (rs, rowNum) -> new LockedOffer(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getTimestamp("expires_at").toInstant()
                ),
                offerId
        );

        if (offers.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Offer not found"
            );
        }

        return offers.get(0);
    }

    private OfferActionResponse response(
            LockedOffer offer,
            String status,
            boolean capacityReleased,
            boolean deliveryCreated
    ) {
        return new OfferActionResponse(
                offer.id(),
                offer.orderId(),
                offer.riderId(),
                status,
                offer.expiresAt(),
                capacityReleased,
                deliveryCreated
        );
    }

    private boolean releaseCapacity(UUID riderId) {

        int updated = jdbcTemplate.update(
                """
                UPDATE riders
                SET current_load = current_load - 1
                WHERE id = ?
                  AND current_load > 0
                """,
                riderId
        );

        if (updated != 1) {
            throw new IllegalStateException(
                    "Cannot release rider capacity: invalid current_load "
                            + "for rider " + riderId
            );
        }

        return true;
    }

    private void scheduleRedispatch(UUID orderId) {

        if (!TransactionSynchronizationManager
                .isSynchronizationActive()) {
            log.warn(
                    "No transaction synchronization available for "
                            + "redispatch of order {}",
                    orderId
            );
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {

                    @Override
                    public void afterCommit() {
                        try {
                            DispatchService.DispatchResult result =
                                    dispatchService.dispatch(orderId);

                            log.info(
                                    "Post-offer redispatch: order={}, result={}",
                                    orderId,
                                    result
                            );

                        } catch (RuntimeException exception) {
                            log.error(
                                    "Post-offer redispatch failed for order {}. "
                                            + "Recovery scheduler will retry.",
                                    orderId,
                                    exception
                            );
                        }
                    }
                }
        );
    }

    @Transactional
    public OfferActionResponse accept(
            UUID authenticatedUserId,
            UUID riderId,
            UUID offerId
    ) {
        verifyOwnership(authenticatedUserId, riderId);

        OfferReference reference = findReference(offerId);

        if (!reference.riderId().equals(riderId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "This offer belongs to another rider"
            );
        }

        // Consistent lock order: order -> rider -> offer.
        LockedOrder order = lockOrder(reference.orderId());
        lockRider(riderId);

        LockedOffer offer = lockOffer(offerId);

        // Idempotent acceptance.
        if ("ACCEPTED".equals(offer.status())) {

            Boolean deliveryExists = jdbcTemplate.queryForObject(
                    """
                    SELECT EXISTS (
                        SELECT 1
                        FROM deliveries
                        WHERE order_id = ?
                          AND rider_id = ?
                    )
                    """,
                    Boolean.class,
                    offer.orderId(),
                    riderId
            );

            if (!Boolean.TRUE.equals(deliveryExists)) {
                throw new IllegalStateException(
                        "Accepted offer has no matching delivery"
                );
            }

            return response(offer, "ACCEPTED", false, false);
        }

        if (!"PENDING".equals(offer.status())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Offer is no longer pending"
            );
        }

        Instant now = Instant.now();

        if (!offer.expiresAt().isAfter(now)) {

            jdbcTemplate.update(
                    """
                    UPDATE rider_offers
                    SET status = 'EXPIRED'
                    WHERE id = ?
                      AND status = 'PENDING'
                    """,
                    offerId
            );

            releaseCapacity(riderId);
            scheduleRedispatch(offer.orderId());

            return response(offer, "EXPIRED", true, false);
        }

        if (!"READY".equals(order.status())
                || !"SUCCEEDED".equals(order.paymentStatus())
                || order.assignedRiderId() != null) {

            jdbcTemplate.update(
                    """
                    UPDATE rider_offers
                    SET status = 'CANCELLED'
                    WHERE id = ?
                      AND status = 'PENDING'
                    """,
                    offerId
            );

            releaseCapacity(riderId);
            scheduleRedispatch(offer.orderId());

            // Return normally so the transaction commits.
            // The controller translates this outcome to HTTP 409.
            return response(offer, "CANCELLED", true, false);
        }

        int accepted = jdbcTemplate.update(
                """
                UPDATE rider_offers
                SET status = 'ACCEPTED'
                WHERE id = ?
                  AND status = 'PENDING'
                  AND expires_at > ?
                """,
                offerId,
                Timestamp.from(now)
        );

        if (accepted != 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Offer could not be accepted"
            );
        }

        int assigned = jdbcTemplate.update(
                """
                UPDATE orders
                SET assigned_rider_id = ?,
                    updated_at = ?
                WHERE id = ?
                  AND status = 'READY'
                  AND payment_status = 'SUCCEEDED'
                  AND assigned_rider_id IS NULL
                """,
                riderId,
                Timestamp.from(now),
                offer.orderId()
        );

        if (assigned != 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Order was assigned to another rider"
            );
        }

        jdbcTemplate.update(
                """
                INSERT INTO deliveries (
                    id,
                    order_id,
                    rider_id,
                    status,
                    assigned_at
                )
                VALUES (?, ?, ?, 'ASSIGNED', ?)
                """,
                UUID.randomUUID(),
                offer.orderId(),
                riderId,
                Timestamp.from(now)
        );

        trackingEventPublisher.publishOrderUpdateAfterCommit(offer.orderId());

        return response(offer, "ACCEPTED", false, true);
    }

    @Transactional
    public OfferActionResponse reject(
            UUID authenticatedUserId,
            UUID riderId,
            UUID offerId
    ) {
        verifyOwnership(authenticatedUserId, riderId);

        OfferReference reference = findReference(offerId);

        if (!reference.riderId().equals(riderId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "This offer belongs to another rider"
            );
        }

        lockOrder(reference.orderId());
        lockRider(riderId);

        LockedOffer offer = lockOffer(offerId);

        if ("REJECTED".equals(offer.status())) {
            return response(offer, "REJECTED", false, false);
        }

        if ("EXPIRED".equals(offer.status())) {
            return response(offer, "EXPIRED", false, false);
        }

        if ("ACCEPTED".equals(offer.status())
                || "CANCELLED".equals(offer.status())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Offer cannot be rejected in its current state"
            );
        }

        if (!"PENDING".equals(offer.status())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Offer is no longer pending"
            );
        }

        Instant now = Instant.now();

        String finalStatus = offer.expiresAt().isAfter(now)
                ? "REJECTED"
                : "EXPIRED";

        int updated = jdbcTemplate.update(
                """
                UPDATE rider_offers
                SET status = ?
                WHERE id = ?
                  AND status = 'PENDING'
                """,
                finalStatus,
                offerId
        );

        if (updated != 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Offer state changed concurrently"
            );
        }

        releaseCapacity(riderId);
        scheduleRedispatch(offer.orderId());

        return response(
                offer,
                finalStatus,
                true,
                false
        );
    }

    @Transactional
    public boolean expire(UUID offerId) {

        OfferReference reference = findReference(offerId);

        lockOrder(reference.orderId());
        lockRider(reference.riderId());

        LockedOffer offer = lockOffer(offerId);

        if (!"PENDING".equals(offer.status())) {
            return false;
        }

        Instant now = Instant.now();

        if (offer.expiresAt().isAfter(now)) {
            return false;
        }

        int updated = jdbcTemplate.update(
                """
                UPDATE rider_offers
                SET status = 'EXPIRED'
                WHERE id = ?
                  AND status = 'PENDING'
                  AND expires_at <= ?
                """,
                offerId,
                Timestamp.from(now)
        );

        if (updated != 1) {
            return false;
        }

        releaseCapacity(offer.riderId());
        scheduleRedispatch(offer.orderId());

        log.info(
                "Offer expired and rider capacity released: "
                        + "offer={}, order={}, rider={}",
                offer.id(),
                offer.orderId(),
                offer.riderId()
        );

        return true;
    }

    @Transactional(readOnly = true)
    public List<OfferActionResponse> getPendingOffers(
            UUID authenticatedUserId,
            UUID riderId
    ) {
        verifyOwnership(authenticatedUserId, riderId);

        return jdbcTemplate.query(
                """
                SELECT id, order_id, rider_id, status,
                       expires_at
                FROM rider_offers
                WHERE rider_id = ?
                  AND status = 'PENDING'
                  AND expires_at > CURRENT_TIMESTAMP
                ORDER BY created_at ASC
                """,
                (rs, rowNum) -> new OfferActionResponse(
                        rs.getObject("id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        rs.getString("status"),
                        rs.getTimestamp("expires_at").toInstant(),
                        false,
                        false
                ),
                riderId
        );
    }
}

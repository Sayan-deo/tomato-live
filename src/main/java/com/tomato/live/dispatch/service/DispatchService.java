package com.tomato.live.dispatch.service;

import com.tomato.live.dispatch.service.RiderOfferReservationService.OfferReservation;
import com.tomato.live.dispatch.service.RiderOfferReservationService.ReservationOutcome;
import com.tomato.live.dispatch.service.RiderOfferReservationService.ReservationResult;
import com.tomato.live.rider.dto.NearbyRiderResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class DispatchService {

    private static final Logger log =
            LoggerFactory.getLogger(DispatchService.class);

    private final JdbcTemplate jdbcTemplate;
    private final DispatchCandidateService candidateService;
    private final RiderOfferReservationService reservationService;
    private final double radiusKm;
    private final int candidateLimit;

    public DispatchService(
            JdbcTemplate jdbcTemplate,
            DispatchCandidateService candidateService,
            RiderOfferReservationService reservationService,
            @Value("${dispatch.search-radius-km:5.0}")
            double radiusKm,
            @Value("${dispatch.candidate-limit:100}")
            int candidateLimit
    ) {
        if (radiusKm <= 0 || candidateLimit <= 0 || candidateLimit > 100) {
            throw new IllegalArgumentException(
                    "Invalid dispatch search configuration"
            );
        }

        this.jdbcTemplate = jdbcTemplate;
        this.candidateService = candidateService;
        this.reservationService = reservationService;
        this.radiusKm = radiusKm;
        this.candidateLimit = candidateLimit;
    }

    private record DispatchOrder(
            UUID id,
            String status,
            String paymentStatus,
            UUID assignedRiderId,
            Double restaurantLatitude,
            Double restaurantLongitude,
            boolean restaurantActive
    ) {}

    public enum DispatchResult {
        OFFER_CREATED,
        ALREADY_ASSIGNED,
        ALREADY_HAS_PENDING_OFFER,
        ORDER_NOT_ELIGIBLE,
        RESTAURANT_UNAVAILABLE,
        NO_CANDIDATE_AVAILABLE
    }

    public DispatchResult dispatch(UUID orderId) {

        // This read is for routing and candidate discovery only.
        // ReservationService performs the authoritative locked checks.
        Optional<DispatchOrder> optionalOrder = jdbcTemplate.query(
                """
                SELECT
                    o.id,
                    o.status,
                    o.payment_status,
                    o.assigned_rider_id,
                    r.latitude,
                    r.longitude,
                    r.active
                FROM orders o
                LEFT JOIN restaurants r
                    ON r.id = o.restaurant_id
                WHERE o.id = ?
                """,
                (rs, rowNum) -> new DispatchOrder(
                        rs.getObject("id", UUID.class),
                        rs.getString("status"),
                        rs.getString("payment_status"),
                        rs.getObject("assigned_rider_id", UUID.class),
                        rs.getObject("latitude") == null
                                ? null
                                : rs.getDouble("latitude"),
                        rs.getObject("longitude") == null
                                ? null
                                : rs.getDouble("longitude"),
                        rs.getObject("active") != null
                                && rs.getBoolean("active")
                ),
                orderId
        ).stream().findFirst();

        if (optionalOrder.isEmpty()) {
            log.warn("Dispatch skipped: order {} was not found", orderId);
            return DispatchResult.ORDER_NOT_ELIGIBLE;
        }

        DispatchOrder order = optionalOrder.get();

        if (order.assignedRiderId() != null) {
            return DispatchResult.ALREADY_ASSIGNED;
        }

        if (!"READY".equals(order.status())
                || !"SUCCEEDED".equals(order.paymentStatus())) {
            return DispatchResult.ORDER_NOT_ELIGIBLE;
        }

        // Fast path only. A concurrent worker may create an offer after
        // this check, so reserve() must still handle that race.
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
            return DispatchResult.ALREADY_HAS_PENDING_OFFER;
        }

        if (!order.restaurantActive()
                || order.restaurantLatitude() == null
                || order.restaurantLongitude() == null) {
            log.warn(
                    "Dispatch skipped: restaurant unavailable or has no "
                            + "coordinates for order {}",
                    orderId
            );
            return DispatchResult.RESTAURANT_UNAVAILABLE;
        }

        List<NearbyRiderResponse> candidates =
                candidateService.findCandidates(
                        orderId,
                        order.restaurantLatitude(),
                        order.restaurantLongitude(),
                        radiusKm,
                        candidateLimit
                );

        if (candidates.isEmpty()) {
            return DispatchResult.NO_CANDIDATE_AVAILABLE;
        }

        for (NearbyRiderResponse candidate : candidates) {

            ReservationResult result = reservationService.reserve(
                    orderId,
                    candidate.riderId()
            );

            ReservationOutcome outcome = result.outcome();

            if (outcome == ReservationOutcome.RESERVED) {
                OfferReservation offer = result.reservation();

                log.info(
                        "Dispatch offer created: order={}, rider={}, "
                                + "offer={}, distance={}km, expiresAt={}",
                        orderId,
                        candidate.riderId(),
                        offer.offerId(),
                        candidate.distanceKm(),
                        offer.expiresAt()
                );

                return DispatchResult.OFFER_CREATED;
            }

            // These outcomes concern the order, not this candidate.
            // Stop immediately rather than scanning more riders.
            switch (outcome) {
                case ORDER_ALREADY_ASSIGNED:
                    return DispatchResult.ALREADY_ASSIGNED;

                case PENDING_OFFER_EXISTS:
                    return DispatchResult.ALREADY_HAS_PENDING_OFFER;

                case ORDER_NOT_FOUND:
                case ORDER_NOT_ELIGIBLE:
                    return DispatchResult.ORDER_NOT_ELIGIBLE;

                // These outcomes concern only this rider. Try the next
                // candidate in distance order.
                case RIDER_ALREADY_OFFERED:
                case RIDER_NOT_FOUND:
                case RIDER_UNAVAILABLE:
                    log.debug(
                            "Skipping rider {} for order {}: {}",
                            candidate.riderId(),
                            orderId,
                            outcome
                    );
                    break;

                case RESERVED:
                    // Handled above.
                    throw new IllegalStateException(
                            "Unexpected reservation outcome handling"
                    );
            }
        }

        return DispatchResult.NO_CANDIDATE_AVAILABLE;
    }
}

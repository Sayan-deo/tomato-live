package com.tomato.live.dispatch.service;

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
        if (radiusKm <= 0 || candidateLimit <= 0
                || candidateLimit > 100) {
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

        Optional<DispatchOrder> optionalOrder =
                jdbcTemplate.query(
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
                        JOIN restaurants r
                            ON r.id = o.restaurant_id
                        WHERE o.id = ?
                        """,
                        (rs, rowNum) -> new DispatchOrder(
                                rs.getObject("id", UUID.class),
                                rs.getString("status"),
                                rs.getString("payment_status"),
                                rs.getObject(
                                        "assigned_rider_id", UUID.class
                                ),
                                rs.getObject("latitude") == null
                                        ? null
                                        : rs.getDouble("latitude"),
                                rs.getObject("longitude") == null
                                        ? null
                                        : rs.getDouble("longitude"),
                                rs.getBoolean("active")
                        ),
                        orderId
                ).stream().findFirst();

        if (optionalOrder.isEmpty()) {
            log.warn("Dispatch skipped: order {} was not found", orderId);
            return DispatchResult.ORDER_NOT_ELIGIBLE;
        }

        DispatchOrder order = optionalOrder.get();

        if (!"READY".equals(order.status())
                || !"SUCCEEDED".equals(order.paymentStatus())) {
            return DispatchResult.ORDER_NOT_ELIGIBLE;
        }

        if (order.assignedRiderId() != null) {
            return DispatchResult.ALREADY_ASSIGNED;
        }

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

            Optional<RiderOfferReservationService.OfferReservation>
                    reservation = reservationService.reserve(
                            orderId,
                            candidate.riderId()
                    );

            if (reservation.isPresent()) {

                var offer = reservation.get();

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
        }

        return DispatchResult.NO_CANDIDATE_AVAILABLE;
    }
}

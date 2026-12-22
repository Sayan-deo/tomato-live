package com.tomato.live.dispatch.service;

import com.tomato.live.rider.dto.NearbyRiderResponse;
import com.tomato.live.rider.service.RiderAvailabilityService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class DispatchCandidateService {

    private final RiderAvailabilityService availabilityService;
    private final JdbcTemplate jdbcTemplate;

    public DispatchCandidateService(
            RiderAvailabilityService availabilityService,
            JdbcTemplate jdbcTemplate
    ) {
        this.availabilityService = availabilityService;
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<NearbyRiderResponse> findCandidates(
            UUID orderId,
            double latitude,
            double longitude,
            double radiusKm,
            int limit
    ) {
        List<NearbyRiderResponse> nearby =
                availabilityService.findAvailableNearbyRiders(
                        latitude,
                        longitude,
                        radiusKm,
                        limit
                );

        if (nearby.isEmpty()) {
            return List.of();
        }

        Set<UUID> previouslyAttempted = new HashSet<>(
                jdbcTemplate.query(
                        """
                        SELECT rider_id
                        FROM rider_offers
                        WHERE order_id = ?
                        """,
                        (rs, rowNum) ->
                                rs.getObject("rider_id", UUID.class),
                        orderId
                )
        );

        return nearby.stream()
                .filter(candidate ->
                        !previouslyAttempted.contains(candidate.riderId()))
                .toList();
    }
}

package com.tomato.live.rider.dto;

import java.time.Instant;
import java.util.UUID;

public record NearbyRiderResponse(
        UUID riderId,
        double distanceKm,
        int capacity,
        int currentLoad,
        Instant lastSeenAt
) {
}

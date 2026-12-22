package com.tomato.live.rider.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderAvailabilityResponse(
        UUID riderId,
        boolean online,
        int capacity,
        int currentLoad,
        Instant lastSeenAt
) {
}

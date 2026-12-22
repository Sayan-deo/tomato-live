package com.tomato.live.rider.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationResponse(
        UUID riderId,
        double latitude,
        double longitude,
        Instant recordedAt
) {
}

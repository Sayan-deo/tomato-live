package com.tomato.live.tracking.dto;

import java.time.Instant;
import java.util.UUID;

public record TrackingUpdate(
        UUID orderId,
        String orderStatus,
        UUID riderId,
        Double riderLatitude,
        Double riderLongitude,
        Double destinationLatitude,
        Double destinationLongitude,
        Double distanceKm,
        Integer etaMinutes,
        Instant riderLocationUpdatedAt,
        Instant generatedAt
) {}

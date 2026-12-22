package com.tomato.live.dispatch.dto;

import java.time.Instant;
import java.util.UUID;

public record OfferActionResponse(
        UUID offerId,
        UUID orderId,
        UUID riderId,
        String status,
        Instant expiresAt,
        boolean capacityReleased,
        boolean deliveryCreated
) {
}

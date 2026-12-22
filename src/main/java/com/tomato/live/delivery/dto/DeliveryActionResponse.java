package com.tomato.live.delivery.dto;

import java.time.Instant;
import java.util.UUID;

public record DeliveryActionResponse(
        UUID deliveryId,
        UUID orderId,
        UUID riderId,
        String deliveryStatus,
        String orderStatus,
        Instant actionAt,
        boolean capacityReleased
) {}

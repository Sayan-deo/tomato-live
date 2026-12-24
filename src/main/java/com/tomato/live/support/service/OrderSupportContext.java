package com.tomato.live.support.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record OrderSupportContext(
        UUID orderId,
        String orderStatus,
        String paymentStatus,
        BigDecimal total,
        Instant createdAt,
        Instant updatedAt,
        String restaurantName,
        String deliveryStatus,
        String riderName,
        Instant lastEventAt,
        String lastEventType,
        Double riderLatitude,
        Double riderLongitude,
        Instant riderLocationAt,
        Double destinationLatitude,
        Double destinationLongitude
) {}

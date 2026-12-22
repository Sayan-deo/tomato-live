package com.tomato.live.order.dto;

import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.PaymentStatus;

import java.time.OffsetDateTime;
import java.util.UUID;

public record OrderLifecycleResponse(
        UUID id,
        OrderStatus status,
        PaymentStatus paymentStatus,
        OffsetDateTime updatedAt
) {
    public static OrderLifecycleResponse from(Order order) {
        return new OrderLifecycleResponse(
                order.getId(),
                order.getStatus(),
                order.getPaymentStatus(),
                order.getUpdatedAt()
        );
    }
}

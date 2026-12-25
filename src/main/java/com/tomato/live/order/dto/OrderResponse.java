package com.tomato.live.order.dto;

import com.tomato.live.order.entity.Order;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        String status,
        String paymentStatus,
        BigDecimal total,
        UUID assignedRiderId,
        OffsetDateTime createdAt,
        List<OrderItemResponse> items
) {
    public record OrderItemResponse(
            UUID menuItemId,
            String itemName,
            int quantity,
            BigDecimal unitPrice,
            BigDecimal lineTotal
    ) {
    }

    public static OrderResponse from(Order order) {
        List<OrderItemResponse> itemResponses =
                order.getItems().stream()
                        .map(item -> new OrderItemResponse(
                                item.getMenuItem() == null
                                        ? null
                                        : item.getMenuItem().getId(),
                                item.getItemName(),
                                item.getQuantity(),
                                item.getUnitPrice(),
                                item.getLineTotal()
                        ))
                        .toList();

        return new OrderResponse(
                order.getId(),
                order.getStatus().name(),
                order.getPaymentStatus().name(),
                order.getTotal(),
                order.getAssignedRiderId(),
                order.getCreatedAt(),
                itemResponses
        );
    }
}

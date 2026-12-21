package com.tomato.live.order.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

public record CreateOrderRequest(

        @NotNull
        UUID restaurantId,

        @NotNull
        @DecimalMin("-90.0")
        @DecimalMax("90.0")
        Double deliveryLatitude,

        @NotNull
        @DecimalMin("-180.0")
        @DecimalMax("180.0")
        Double deliveryLongitude,

        @NotEmpty
        @Size(max = 50)
        List<@Valid OrderItemRequest> items

) {
    public record OrderItemRequest(

            @NotNull
            UUID menuItemId,

            @NotNull
            @Positive
            Integer quantity

    ) {
    }
}

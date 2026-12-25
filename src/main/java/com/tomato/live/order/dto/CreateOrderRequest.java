package com.tomato.live.order.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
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
        @JsonAlias("restaurant_id")
        UUID restaurantId,

        @NotNull
        @DecimalMin("-90.0")
        @DecimalMax("90.0")
        @JsonAlias({"delivery_latitude", "delivery_lat"})
        Double deliveryLatitude,

        @NotNull
        @DecimalMin("-180.0")
        @DecimalMax("180.0")
        @JsonAlias({"delivery_longitude", "delivery_lng"})
        Double deliveryLongitude,

        @NotEmpty
        @Size(max = 50)
        List<@Valid OrderItemRequest> items

) {
    public record OrderItemRequest(

            @NotNull
            @JsonAlias("menu_item_id")
            UUID menuItemId,

            @NotNull
            @Positive
            Integer quantity

    ) {
    }
}

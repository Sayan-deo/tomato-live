package com.tomato.live.eval.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public record CreateEvalActorsResponse(
        List<CustomerActor> customers,
        List<RestaurantActor> restaurants,
        List<RiderActor> riders
) {
    public record CustomerActor(
            UUID id,
            @JsonProperty("user_id") UUID userId,
            String email,
            String token
    ) {}

    public record MenuItemSummary(
            UUID id,
            String name,
            BigDecimal price
    ) {}

    public record RestaurantActor(
            UUID id,
            @JsonProperty("user_id") UUID userId,
            String email,
            String name,
            double lat,
            double lng,
            String token,
            @JsonProperty("menu_items") List<MenuItemSummary> menuItems
    ) {}

    public record RiderActor(
            UUID id,
            @JsonProperty("user_id") UUID userId,
            String email,
            int capacity,
            double lat,
            double lng,
            String token
    ) {}
}

package com.tomato.live.rider.dto;

import jakarta.validation.constraints.NotNull;

public record RiderAvailabilityRequest(
        @NotNull Boolean online
) {
}

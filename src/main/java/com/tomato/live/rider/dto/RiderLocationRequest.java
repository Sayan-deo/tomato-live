package com.tomato.live.rider.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;

public record RiderLocationRequest(

        @NotNull
        @DecimalMin("-90.0")
        @DecimalMax("90.0")
        @JsonAlias("lat")
        BigDecimal latitude,

        @NotNull
        @DecimalMin("-180.0")
        @DecimalMax("180.0")
        @JsonAlias("lng")
        BigDecimal longitude,

        @JsonAlias("recorded_at")
        Instant recordedAt

) {
}

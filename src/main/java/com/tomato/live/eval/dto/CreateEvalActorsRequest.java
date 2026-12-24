package com.tomato.live.eval.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record CreateEvalActorsRequest(
        @NotNull
        @Min(0)
        @Max(100)
        Integer riders,

        @NotNull
        @Min(0)
        @Max(50)
        Integer restaurants,

        @NotNull
        @Min(0)
        @Max(100)
        Integer customers,

        @NotNull
        @Valid
        Location near,

        @JsonProperty("rider_capacity")
        @Min(1)
        @Max(20)
        Integer riderCapacity
) {
    public int resolvedRiderCapacity() {
        return riderCapacity != null ? riderCapacity : 2;
    }

    public record Location(
            @NotNull
            @DecimalMin("-90.0")
            @DecimalMax("90.0")
            Double lat,

            @NotNull
            @DecimalMin("-180.0")
            @DecimalMax("180.0")
            Double lng
    ) {}
}

package com.tomato.live.support.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public record SupportAskRequest(
        @NotNull
        @JsonAlias("order_id")
        UUID orderId,
        @NotBlank
        @Size(max = 2000)
        String question
) {}

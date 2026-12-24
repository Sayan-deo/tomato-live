package com.tomato.live.support.dto;

import java.time.Instant;
import java.util.UUID;

public record SupportAskResponse(
        UUID orderId,
        String answer,
        String orderStatus,
        String paymentStatus,
        String deliveryStatus,
        Integer etaMinutes,
        Instant lastUpdatedAt,
        String answerSource
) {}

package com.tomato.live.dispatch.event;

import java.time.Instant;
import java.util.UUID;

public record OrderReadyEvent(
        UUID eventId,
        UUID orderId,
        Instant occurredAt
) {
}

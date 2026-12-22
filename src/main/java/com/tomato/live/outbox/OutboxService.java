package com.tomato.live.outbox;

import com.tomato.live.dispatch.event.OrderReadyEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.UUID;

@Service
public class OutboxService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public OutboxService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public UUID publishOrderReady(UUID orderId) {

        UUID eventId = UUID.randomUUID();

        OrderReadyEvent event = new OrderReadyEvent(
                eventId,
                orderId,
                Instant.now()
        );

        try {
            String payload = objectMapper.writeValueAsString(event);

            jdbcTemplate.update(
                    """
                    INSERT INTO outbox_events (
                        id,
                        aggregate_type,
                        aggregate_id,
                        event_type,
                        payload,
                        created_at,
                        published_at,
                        attempts
                    )
                    VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP, NULL, 0)
                    """,
                    eventId,
                    "ORDER",
                    orderId,
                    "ORDER_READY",
                    payload
            );

        } catch (Exception exception) {
            throw new IllegalStateException(
                    "Could not serialize ORDER_READY event",
                    exception
            );
        }

        return eventId;
    }
}

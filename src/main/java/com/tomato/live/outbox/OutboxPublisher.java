package com.tomato.live.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
public class OutboxPublisher {

    private static final Logger log =
            LoggerFactory.getLogger(OutboxPublisher.class);

    private final JdbcTemplate jdbcTemplate;
    private final RabbitTemplate rabbitTemplate;
    private final TransactionTemplate transactionTemplate;

    private final String exchange;
    private final String routingKey;
    private final int batchSize;

    public OutboxPublisher(
            JdbcTemplate jdbcTemplate,
            RabbitTemplate rabbitTemplate,
            TransactionTemplate transactionTemplate,
            @Value("${dispatch.exchange}") String exchange,
            @Value("${dispatch.routing-key}") String routingKey,
            @Value("${outbox.publisher.batch-size:50}") int batchSize
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.rabbitTemplate = rabbitTemplate;
        this.transactionTemplate = transactionTemplate;
        this.exchange = exchange;
        this.routingKey = routingKey;
        this.batchSize = batchSize;
    }

    public void publishPendingEvents() {

        try {
            transactionTemplate.executeWithoutResult(status -> {
                List<OutboxMessage> messages = jdbcTemplate.query(
                        """
                        SELECT id, payload
                        FROM outbox_events
                        WHERE published_at IS NULL
                        ORDER BY created_at, id
                        LIMIT ?
                        FOR UPDATE SKIP LOCKED
                        """,
                        (rs, rowNum) -> new OutboxMessage(
                                rs.getObject("id", UUID.class),
                                rs.getString("payload")
                        ),
                        batchSize
                );

                for (OutboxMessage message : messages) {
                    publishAndConfirm(message);

                    jdbcTemplate.update(
                            """
                            UPDATE outbox_events
                            SET published_at = CURRENT_TIMESTAMP,
                                attempts = attempts + 1
                            WHERE id = ?
                            """,
                            message.id()
                    );
                }
            });
        } catch (Exception exception) {
            // Transaction rolls back. Events remain unpublished
            // and will be retried by the next scheduled execution.
            log.warn("Outbox publishing failed: {}", exception.getMessage());
        }
    }

    private void publishAndConfirm(OutboxMessage message) {

        CorrelationData correlationData =
                new CorrelationData(message.id().toString());

        rabbitTemplate.convertAndSend(
                exchange,
                routingKey,
                message.payload(),
                correlationData
        );

        try {
            CorrelationData.Confirm confirm =
                    correlationData.getFuture().get(5, TimeUnit.SECONDS);

            if (!confirm.ack()) {
                throw new IllegalStateException(
                        "RabbitMQ rejected event " + message.id()
                                + ": " + confirm.reason()
                );
            }

            if (correlationData.getReturned() != null) {
                throw new IllegalStateException(
                        "RabbitMQ returned unroutable event " + message.id()
                                + ": " + correlationData.getReturned().getReplyText()
                );
            }

        } catch (Exception exception) {
            throw new IllegalStateException(
                    "RabbitMQ confirmation failed for event "
                            + message.id(),
                    exception
            );
        }
    }

    private record OutboxMessage(
            UUID id,
            String payload
    ) {
    }
}

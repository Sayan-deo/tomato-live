package com.tomato.live.tracking.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;

@Component
public class TrackingEventPublisher {

    private static final Logger log =
            LoggerFactory.getLogger(TrackingEventPublisher.class);

    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final boolean enabled;
    private final String channel;

    public TrackingEventPublisher(
            StringRedisTemplate redisTemplate,
            JdbcTemplate jdbcTemplate,
            @Value("${riders.geo.enabled:true}") boolean redisEnabled,
            @Value("${tracking.pubsub.enabled:true}") boolean pubSubEnabled,
            @Value("${tracking.pubsub.channel:tomato:tracking:updates}") String channel
    ) {
        this.redisTemplate = redisTemplate;
        this.jdbcTemplate = jdbcTemplate;
        this.enabled = redisEnabled && pubSubEnabled;
        this.channel = channel;
    }

    public void publishOrderUpdateAfterCommit(UUID orderId) {
        if (!enabled || orderId == null) {
            return;
        }
        runAfterCommit(() -> sendNotification(orderId));
    }

    public void publishActiveOrdersForRiderAfterCommit(UUID riderId) {
        if (!enabled || riderId == null) {
            return;
        }
        List<UUID> activeOrderIds = jdbcTemplate.query(
                """
                SELECT id
                  FROM orders
                 WHERE assigned_rider_id = ?
                   AND status IN ('READY', 'PICKED_UP')
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                riderId
        );
        if (activeOrderIds.isEmpty()) {
            return;
        }
        runAfterCommit(() -> {
            for (UUID orderId : activeOrderIds) {
                sendNotification(orderId);
            }
        });
    }

    private void sendNotification(UUID orderId) {
        try {
            redisTemplate.convertAndSend(channel, orderId.toString());
        } catch (RuntimeException exception) {
            log.warn(
                    "Failed to publish tracking update to Redis channel {} for order {}",
                    channel,
                    orderId,
                    exception
            );
        }
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    }
            );
        } else {
            action.run();
        }
    }
}

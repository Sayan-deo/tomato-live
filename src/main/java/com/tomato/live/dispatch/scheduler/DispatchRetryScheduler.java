package com.tomato.live.dispatch.scheduler;

import com.tomato.live.dispatch.service.DispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "tomato.worker.enabled", havingValue = "true", matchIfMissing = true)
public class DispatchRetryScheduler {

    private static final Logger log =
            LoggerFactory.getLogger(DispatchRetryScheduler.class);

    private final JdbcTemplate jdbcTemplate;
    private final DispatchService dispatchService;
    private final int batchSize;
    private final boolean enabled;

    public DispatchRetryScheduler(
            JdbcTemplate jdbcTemplate,
            DispatchService dispatchService,
            @Value("${dispatch.retry.batch-size:50}")
            int batchSize,
            @Value("${dispatch.retry.enabled:true}")
            boolean enabled
    ) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException(
                    "Dispatch retry batch size must be positive"
            );
        }

        this.jdbcTemplate = jdbcTemplate;
        this.dispatchService = dispatchService;
        this.batchSize = batchSize;
        this.enabled = enabled;
    }

    @Scheduled(
            fixedDelayString = "${dispatch.retry.fixed-delay-ms:5000}"
    )
    public void scheduledRetryUnassignedOrders() {
        if (!enabled) {
            return;
        }
        retryUnassignedOrders();
    }

    public void retryUnassignedOrders() {

        long startNanos = System.nanoTime();
        List<UUID> orderIds = jdbcTemplate.query(
                """
                SELECT o.id
                FROM orders o
                WHERE o.status = 'READY'
                  AND o.payment_status = 'SUCCEEDED'
                  AND o.assigned_rider_id IS NULL
                  AND NOT EXISTS (
                      SELECT 1
                      FROM rider_offers ro
                      WHERE ro.order_id = o.id
                        AND ro.status = 'PENDING'
                  )
                ORDER BY o.updated_at ASC
                LIMIT ?
                """,
                (rs, rowNum) ->
                        rs.getObject("id", UUID.class),
                batchSize
        );

        if (orderIds.isEmpty()) {
            return;
        }

        int offersCreated = 0;
        for (UUID orderId : orderIds) {
            try {
                DispatchService.DispatchResult result =
                        dispatchService.dispatch(orderId);

                if (result == DispatchService.DispatchResult.OFFER_CREATED) {
                    offersCreated++;
                    log.info(
                            "Retry dispatch successfully created an offer "
                                    + "for order {}",
                            orderId
                    );
                }

            } catch (RuntimeException exception) {
                log.error(
                        "Retry dispatch failed for order {}",
                        orderId,
                        exception
                );
            }
        }

        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
        log.info(
                "Retry dispatch batch completed: candidates={}, offersCreated={}, durationMs={}",
                orderIds.size(),
                offersCreated,
                durationMs
        );
    }
}

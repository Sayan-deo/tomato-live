package com.tomato.live.tracking.service;

import com.tomato.live.tracking.dto.TrackingUpdate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;

@Component
@ConditionalOnExpression("${tomato.api.enabled:true} and ${tracking.broadcast.enabled:true}")
public class TrackingBroadcastScheduler {

    private final TrackingService trackingService;
    private final TrackingEmitterRegistry registry;

    public TrackingBroadcastScheduler(
            TrackingService trackingService,
            TrackingEmitterRegistry registry) {
        this.trackingService = trackingService;
        this.registry = registry;
    }

    @Scheduled(fixedDelayString =
            "${tracking.broadcast.fixed-delay-ms:2000}")
    public void broadcastUpdates() {
        Set<UUID> orderIds = registry.activeOrderIds();

        for (UUID orderId : orderIds) {
            try {
                TrackingUpdate update =
                        trackingService.getSnapshot(orderId);

                registry.publish(orderId, update);

                if ("DELIVERED".equals(update.orderStatus())
                        || "CANCELLED".equals(update.orderStatus())) {
                    registry.complete(orderId);
                }

            } catch (Exception exception) {
                // An individual tracking stream must not stop
                // updates for other customers.
                registry.complete(orderId);
            }
        }
    }

    @Scheduled(fixedDelayString =
            "${tracking.heartbeat.fixed-delay-ms:15000}")
    public void sendHeartbeats() {
        for (UUID orderId : registry.activeOrderIds()) {
            registry.sendHeartbeat(orderId);
        }
    }
}

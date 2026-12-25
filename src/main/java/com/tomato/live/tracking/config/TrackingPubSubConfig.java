package com.tomato.live.tracking.config;

import com.tomato.live.tracking.dto.TrackingUpdate;
import com.tomato.live.tracking.service.TrackingEmitterRegistry;
import com.tomato.live.tracking.service.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

@Configuration
@ConditionalOnExpression(
        "${tomato.api.enabled:true} and ${riders.geo.enabled:true} and ${tracking.pubsub.enabled:true}"
)
public class TrackingPubSubConfig {

    private static final Logger log =
            LoggerFactory.getLogger(TrackingPubSubConfig.class);

    @Bean
    public RedisMessageListenerContainer trackingRedisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            TrackingService trackingService,
            TrackingEmitterRegistry registry,
            @Value("${tracking.pubsub.channel:tomato:tracking:updates}") String channel
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        // Start Redis Pub/Sub before Tomcat binds its HTTP port (WebServerStartStopLifecycle
        // uses Integer.MAX_VALUE - 1) so /actuator/health does not serve 503 during cold start.
        container.setPhase(0);

        MessageListener listener = (message, pattern) -> {
            String rawOrderId = new String(message.getBody(), StandardCharsets.UTF_8).trim();
            UUID orderId;
            try {
                orderId = UUID.fromString(rawOrderId);
            } catch (IllegalArgumentException exception) {
                log.debug("Ignoring malformed tracking pub/sub payload: {}", rawOrderId);
                return;
            }

            if (!registry.hasSubscribers(orderId)) {
                return;
            }

            try {
                TrackingUpdate update = trackingService.getSnapshot(orderId);
                registry.publish(orderId, update);

                if ("DELIVERED".equals(update.orderStatus())
                        || "CANCELLED".equals(update.orderStatus())) {
                    registry.complete(orderId);
                }
            } catch (RuntimeException exception) {
                log.warn(
                        "Failed to push distributed tracking update for order {}",
                        orderId,
                        exception
                );
            }
        };

        container.addMessageListener(listener, new ChannelTopic(channel));
        return container;
    }
}

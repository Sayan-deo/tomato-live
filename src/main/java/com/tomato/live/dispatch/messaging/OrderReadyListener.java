package com.tomato.live.dispatch.messaging;

import com.tomato.live.dispatch.event.OrderReadyEvent;
import com.tomato.live.dispatch.service.DispatchService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "tomato.worker.enabled", havingValue = "true", matchIfMissing = true)
public class OrderReadyListener {

    private static final Logger log =
            LoggerFactory.getLogger(OrderReadyListener.class);

    private static final String PUBLISH_STARTED_HEADER =
            "x-tomato-publish-started-at";

    private final ObjectMapper objectMapper;
    private final DispatchService dispatchService;

    public OrderReadyListener(
            ObjectMapper objectMapper,
            DispatchService dispatchService
    ) {
        this.objectMapper = objectMapper;
        this.dispatchService = dispatchService;
    }

    @RabbitListener(
            id = "orderReadyListener",
            queues = "${dispatch.queue}",
            concurrency = "${dispatch.listener.concurrency:2}",
            autoStartup = "${dispatch.listener.auto-startup:true}"
    )
    public void onOrderReady(Message message) throws Exception {

        long receivedAtEpochMs = System.currentTimeMillis();

        OrderReadyEvent event = objectMapper.readValue(
                message.getBody(),
                OrderReadyEvent.class
        );

        if (event == null || event.orderId() == null) {
            throw new IllegalArgumentException(
                    "Invalid ORDER_READY event"
            );
        }

        Long publishStartedAt = readPublishTimestamp(message);

        Long brokerDeliveryDelayMs = publishStartedAt == null
                ? null
                : receivedAtEpochMs - publishStartedAt;

        Long eventAgeMs = event.occurredAt() == null
                ? null
                : receivedAtEpochMs
                        - event.occurredAt().toEpochMilli();

        long dispatchStartedNanos = System.nanoTime();

        log.info(
                "ORDER_READY consumed: eventId={}, orderId={}, "
                        + "receivedAt={}, brokerDeliveryDelayMs={}, "
                        + "eventAgeMs={}",
                event.eventId(),
                event.orderId(),
                Instant.ofEpochMilli(receivedAtEpochMs),
                brokerDeliveryDelayMs,
                eventAgeMs
        );

        DispatchService.DispatchResult result =
                dispatchService.dispatch(event.orderId());

        long dispatchDurationMs = TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - dispatchStartedNanos
        );

        log.info(
                "Dispatch timing: eventId={}, orderId={}, "
                        + "result={}, dispatchDurationMs={}, "
                        + "brokerDeliveryDelayMs={}",
                event.eventId(),
                event.orderId(),
                result,
                dispatchDurationMs,
                brokerDeliveryDelayMs
        );
    }

    private Long readPublishTimestamp(Message message) {

        Object header = message.getMessageProperties()
                .getHeader(PUBLISH_STARTED_HEADER);

        if (header instanceof Number number) {
            return number.longValue();
        }

        if (header instanceof String value) {
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException exception) {
                log.warn(
                        "Invalid publisher timestamp header: {}",
                        value
                );
            }
        }

        return null;
    }
}

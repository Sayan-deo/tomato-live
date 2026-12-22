package com.tomato.live.dispatch.messaging;

import com.tomato.live.dispatch.event.OrderReadyEvent;
import com.tomato.live.dispatch.service.DispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class OrderReadyListener {

    private static final Logger log =
            LoggerFactory.getLogger(OrderReadyListener.class);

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

        OrderReadyEvent event = objectMapper.readValue(
                message.getBody(),
                OrderReadyEvent.class
        );

        if (event == null || event.orderId() == null) {
            throw new IllegalArgumentException(
                    "Invalid ORDER_READY event"
            );
        }

        log.info(
                "Received ORDER_READY event: eventId={}, orderId={}",
                event.eventId(),
                event.orderId()
        );

        DispatchService.DispatchResult result =
                dispatchService.dispatch(event.orderId());

        log.info(
                "Dispatch completed: order={}, result={}",
                event.orderId(),
                result
        );
    }
}

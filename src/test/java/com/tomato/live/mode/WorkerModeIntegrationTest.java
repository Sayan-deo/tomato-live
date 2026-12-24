package com.tomato.live.mode;

import com.tomato.live.auth.controller.AuthController;
import com.tomato.live.delivery.controller.DeliveryController;
import com.tomato.live.dispatch.config.DispatchRabbitConfig;
import com.tomato.live.dispatch.controller.RiderOfferController;
import com.tomato.live.dispatch.messaging.OrderReadyListener;
import com.tomato.live.dispatch.scheduler.DispatchRetryScheduler;
import com.tomato.live.dispatch.scheduler.OfferExpiryScheduler;
import com.tomato.live.order.controller.OrderController;
import com.tomato.live.outbox.OutboxPublisher;
import com.tomato.live.outbox.OutboxPublisherScheduler;
import com.tomato.live.payment.controller.PaymentWebhookController;
import com.tomato.live.rider.controller.RiderLocationController;
import com.tomato.live.support.controller.SupportController;
import com.tomato.live.tracking.controller.TrackingController;
import com.tomato.live.tracking.service.TrackingBroadcastScheduler;
import com.tomato.live.web.controller.RootController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "dispatch.listener.auto-startup=false",
        "outbox.publisher.enabled=true",
        "outbox.publisher.initial-delay-ms=600000",
        "dispatch.retry.enabled=false",
        "dispatch.expiry.enabled=false",
        "management.health.rabbit.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("worker")
class WorkerModeIntegrationTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void workerModeLoadsWorkerComponentsAndExcludesPublicHttpControllers() throws Exception {
        assertEquals(1, context.getBeansOfType(DispatchRabbitConfig.class).size());
        assertEquals(1, context.getBeansOfType(OrderReadyListener.class).size());
        assertEquals(1, context.getBeansOfType(OutboxPublisher.class).size());
        assertEquals(1, context.getBeansOfType(OutboxPublisherScheduler.class).size());
        assertEquals(1, context.getBeansOfType(DispatchRetryScheduler.class).size());
        assertEquals(1, context.getBeansOfType(OfferExpiryScheduler.class).size());

        // Public REST API controllers & SSE broadcaster MUST NOT be loaded in Worker mode
        assertEquals(0, context.getBeansOfType(AuthController.class).size());
        assertEquals(0, context.getBeansOfType(OrderController.class).size());
        assertEquals(0, context.getBeansOfType(PaymentWebhookController.class).size());
        assertEquals(0, context.getBeansOfType(RiderLocationController.class).size());
        assertEquals(0, context.getBeansOfType(RiderOfferController.class).size());
        assertEquals(0, context.getBeansOfType(DeliveryController.class).size());
        assertEquals(0, context.getBeansOfType(TrackingController.class).size());
        assertEquals(0, context.getBeansOfType(SupportController.class).size());
        assertEquals(0, context.getBeansOfType(RootController.class).size());
        assertEquals(0, context.getBeansOfType(TrackingBroadcastScheduler.class).size());

        // Health probe remains accessible for container orchestrators
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        // Non-health endpoints (including GET /) are denied in worker mode
        mockMvc.perform(get("/"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login"))
                .andExpect(status().isUnauthorized());
    }
}

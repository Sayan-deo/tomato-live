package com.tomato.live.mode;

import com.tomato.live.auth.controller.AuthController;
import com.tomato.live.dispatch.config.DispatchRabbitConfig;
import com.tomato.live.dispatch.messaging.OrderReadyListener;
import com.tomato.live.dispatch.scheduler.DispatchRetryScheduler;
import com.tomato.live.dispatch.scheduler.OfferExpiryScheduler;
import com.tomato.live.order.controller.OrderController;
import com.tomato.live.outbox.OutboxPublisher;
import com.tomato.live.outbox.OutboxPublisherScheduler;
import com.tomato.live.tracking.controller.TrackingController;
import com.tomato.live.web.controller.RootController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("api")
class ApiModeIntegrationTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void apiModeLoadsHttpControllersAndExcludesAllWorkerComponents() throws Exception {
        assertTrue(context.getBeansOfType(AuthController.class).size() == 1);
        assertTrue(context.getBeansOfType(OrderController.class).size() == 1);
        assertTrue(context.getBeansOfType(TrackingController.class).size() == 1);
        assertTrue(context.getBeansOfType(RootController.class).size() == 1);

        // Worker-only beans MUST NOT be loaded in API mode
        assertEquals(0, context.getBeansOfType(DispatchRabbitConfig.class).size());
        assertEquals(0, context.getBeansOfType(OrderReadyListener.class).size());
        assertEquals(0, context.getBeansOfType(OutboxPublisher.class).size());
        assertEquals(0, context.getBeansOfType(OutboxPublisherScheduler.class).size());
        assertEquals(0, context.getBeansOfType(DispatchRetryScheduler.class).size());
        assertEquals(0, context.getBeansOfType(OfferExpiryScheduler.class).size());

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.application").value("Tomato Live"))
                .andExpect(jsonPath("$.status").value("UP"));
    }
}

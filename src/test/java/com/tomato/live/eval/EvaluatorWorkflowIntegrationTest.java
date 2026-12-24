package com.tomato.live.eval;

import com.tomato.live.outbox.OutboxPublisher;
import com.tomato.live.rider.service.RiderGeoService;
import com.tomato.live.tracking.service.TrackingEmitterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.MessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.UUID;

import static org.hamcrest.Matchers.greaterThan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "eval.api.enabled=true")
class EvaluatorWorkflowIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RiderGeoService riderGeoService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private OutboxPublisher outboxPublisher;

    @Autowired
    private AmqpAdmin amqpAdmin;

    @Autowired
    private RabbitListenerEndpointRegistry listenerRegistry;

    @Autowired
    private TrackingEmitterRegistry trackingEmitterRegistry;

    @Value("${riders.geo.key}")
    private String geoKey;

    @Value("${outbox.rabbitmq.tests.enabled:false}")
    private boolean rabbitTestsEnabled;

    @Value("${dispatch.queue}")
    private String dispatchQueue;

    @Value("${payments.webhook.secret}")
    private String webhookSecret;

    @BeforeEach
    void resetState() {
        if (riderGeoService.isEnabled()) {
            redisTemplate.delete(geoKey);
        }
        if (rabbitTestsEnabled) {
            amqpAdmin.initialize();
            amqpAdmin.purgeQueue(dispatchQueue, true);
            jdbcTemplate.update("DELETE FROM outbox_events");
        }
    }

    @Test
    void provisionsValidActorsAndRejectsInvalidRequests() throws Exception {
        // Negative riders -> 400
        mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "riders": -1,
                                    "restaurants": 1,
                                    "customers": 1,
                                    "near": { "lat": 26.9124, "lng": 75.7873 },
                                    "rider_capacity": 2
                                }
                                """)
        ).andExpect(status().isBadRequest());

        // Zero capacity -> 400
        mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "riders": 1,
                                    "restaurants": 1,
                                    "customers": 1,
                                    "near": { "lat": 26.9124, "lng": 75.7873 },
                                    "rider_capacity": 0
                                }
                                """)
        ).andExpect(status().isBadRequest());

        // Missing coordinates -> 400
        mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "riders": 1,
                                    "restaurants": 1,
                                    "customers": 1,
                                    "rider_capacity": 2
                                }
                                """)
        ).andExpect(status().isBadRequest());

        // Out-of-range latitude -> 400
        mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "riders": 1,
                                    "restaurants": 1,
                                    "customers": 1,
                                    "near": { "lat": 120.0, "lng": 75.7873 },
                                    "rider_capacity": 2
                                }
                                """)
        ).andExpect(status().isBadRequest());

        // Valid provisioning request
        MvcResult result = mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "riders": 4,
                                    "restaurants": 2,
                                    "customers": 3,
                                    "near": {
                                        "lat": 26.9124,
                                        "lng": 75.7873
                                    },
                                    "rider_capacity": 3
                                }
                                """)
        )
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customers.length()").value(3))
                .andExpect(jsonPath("$.restaurants.length()").value(2))
                .andExpect(jsonPath("$.riders.length()").value(4))
                .andExpect(jsonPath("$.riders[0].capacity").value(3))
                .andExpect(jsonPath("$.restaurants[0].menu_items.length()").value(2))
                .andReturn();

        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());

        // Verify returned rider JWT authenticates cleanly against GET /api/riders/{id}/offers
        String riderId = root.path("riders").get(0).path("id").asString();
        String riderToken = root.path("riders").get(0).path("token").asString();
        double riderLat = root.path("riders").get(0).path("lat").asDouble();
        double riderLng = root.path("riders").get(0).path("lng").asDouble();

        assertTrue(Math.abs(riderLat - 26.9124) < 0.05);
        assertTrue(Math.abs(riderLng - 75.7873) < 0.05);

        mockMvc.perform(
                get("/api/riders/{riderId}/offers", riderId)
                        .header("Authorization", "Bearer " + riderToken)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers").isArray());

        // Verify returned customer JWT authenticates and creates an order via POST /api/orders
        String customerToken = root.path("customers").get(0).path("token").asString();
        String restaurantId = root.path("restaurants").get(0).path("id").asString();
        String menuItemId = root.path("restaurants").get(0).path("menu_items").get(0).path("id").asString();

        mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "eval-smoke-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "restaurantId": "%s",
                                    "deliveryLatitude": 26.9300,
                                    "deliveryLongitude": 75.7950,
                                    "items": [
                                        { "menuItemId": "%s", "quantity": 2 }
                                    ]
                                }
                                """.formatted(restaurantId, menuItemId))
        )
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.paymentStatus").value("PENDING"))
                .andExpect(jsonPath("$.total").value(300.00));
    }

    @Test
    void executesCompleteEvaluatorWorkflowEndToEnd() throws Exception {
        assumeTrue(
                rabbitTestsEnabled && riderGeoService.isEnabled(),
                "PostgreSQL + Redis GEO + RabbitMQ required for end-to-end evaluator workflow"
        );

        // 1. Provision actors via POST /api/eval/actors
        MvcResult provisionResult = mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "riders": 3,
                                    "restaurants": 1,
                                    "customers": 1,
                                    "near": {
                                        "lat": 26.9124,
                                        "lng": 75.7873
                                    },
                                    "rider_capacity": 2
                                }
                                """)
        ).andExpect(status().isCreated()).andReturn();

        JsonNode actors = objectMapper.readTree(provisionResult.getResponse().getContentAsString());
        String customerToken = actors.path("customers").get(0).path("token").asString();
        JsonNode restaurant = actors.path("restaurants").get(0);
        String restaurantId = restaurant.path("id").asString();
        String restaurantToken = restaurant.path("token").asString();
        String menuItemId = restaurant.path("menu_items").get(0).path("id").asString();

        // 2. Customer creates order with Idempotency-Key
        MvcResult orderResult = mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", "eval-e2e-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "restaurantId": "%s",
                                    "deliveryLatitude": 26.9400,
                                    "deliveryLongitude": 75.7950,
                                    "items": [
                                        { "menuItemId": "%s", "quantity": 2 }
                                    ]
                                }
                                """.formatted(restaurantId, menuItemId))
        ).andExpect(status().isCreated()).andReturn();

        JsonNode orderJson = objectMapper.readTree(orderResult.getResponse().getContentAsString());
        UUID orderId = UUID.fromString(orderJson.path("id").asString());
        String orderTotal = orderJson.path("total").asString();

        // 3. Restaurant cannot accept before payment succeeds -> 409
        mockMvc.perform(
                patch("/api/orders/{orderId}/status", orderId)
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}")
        ).andExpect(status().isConflict());

        // 4. Send signed payment webhook
        String webhookBody = """
                {
                    "id": "evt_eval_%s",
                    "type": "payment.succeeded",
                    "data": {
                        "order_id": "%s",
                        "amount": %s,
                        "provider_reference": "pay_eval_%s"
                    }
                }
                """.formatted(UUID.randomUUID(), orderId, orderTotal, UUID.randomUUID());

        String signature = signWebhook(webhookBody, Instant.now().getEpochSecond());

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        // 5. Restaurant marks order ACCEPTED, then READY (writes outbox event)
        mockMvc.perform(
                patch("/api/orders/{orderId}/status", orderId)
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}")
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));

        MessageListenerContainer container =
                listenerRegistry.getListenerContainer("orderReadyListener");
        assertNotNull(container);

        container.start();
        try {
            mockMvc.perform(
                    patch("/api/orders/{orderId}/status", orderId)
                            .header("Authorization", "Bearer " + restaurantToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\": \"READY\"}")
            )
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("READY"));

            // 6. Publish outbox -> RabbitMQ -> OrderReadyListener -> Dispatch -> Rider offer
            outboxPublisher.publishPendingEvents();

            // 7. Poll GET /api/riders/{riderId}/offers across provisioned riders
            String winningRiderId = null;
            String winningRiderToken = null;
            String winningOfferId = null;

            long deadline = System.currentTimeMillis() + 8_000;
            while (System.currentTimeMillis() < deadline && winningOfferId == null) {
                for (JsonNode riderNode : actors.path("riders")) {
                    String candidateId = riderNode.path("id").asString();
                    String candidateToken = riderNode.path("token").asString();

                    MvcResult offersRes = mockMvc.perform(
                            get("/api/riders/{riderId}/offers", candidateId)
                                    .header("Authorization", "Bearer " + candidateToken)
                    ).andExpect(status().isOk()).andReturn();

                    JsonNode offers = objectMapper.readTree(
                            offersRes.getResponse().getContentAsString()
                    ).path("offers");

                    for (JsonNode offer : offers) {
                        if (orderId.toString().equals(offer.path("order_id").asString())) {
                            winningRiderId = candidateId;
                            winningRiderToken = candidateToken;
                            winningOfferId = offer.path("offer_id").asString();
                            break;
                        }
                    }
                    if (winningOfferId != null) {
                        break;
                    }
                }
                if (winningOfferId == null) {
                    Thread.sleep(100);
                }
            }

            assertNotNull(winningOfferId, "A provisioned rider should receive a PENDING offer for the READY order");

            // 8. Winning rider accepts offer
            mockMvc.perform(
                    post("/api/riders/{riderId}/offers/{offerId}/accept", winningRiderId, winningOfferId)
                            .header("Authorization", "Bearer " + winningRiderToken)
            )
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACCEPTED"))
                    .andExpect(jsonPath("$.deliveryCreated").value(true));

            // 9. Rider retrieves assigned delivery via GET /api/riders/{riderId}/deliveries and confirms pickup
            MvcResult deliveriesRes = mockMvc.perform(
                    get("/api/riders/{riderId}/deliveries", winningRiderId)
                            .header("Authorization", "Bearer " + winningRiderToken)
            ).andExpect(status().isOk()).andReturn();

            JsonNode deliveries = objectMapper.readTree(deliveriesRes.getResponse().getContentAsString());
            String deliveryId = null;
            for (JsonNode delivery : deliveries) {
                if (orderId.toString().equals(delivery.path("orderId").asString())) {
                    deliveryId = delivery.path("deliveryId").asString();
                    break;
                }
            }
            assertNotNull(deliveryId, "Accepted offer must appear in rider deliveries");

            mockMvc.perform(
                    post("/api/riders/{riderId}/deliveries/{deliveryId}/pickup", winningRiderId, deliveryId)
                            .header("Authorization", "Bearer " + winningRiderToken)
            )
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.deliveryStatus").value("PICKED_UP"))
                    .andExpect(jsonPath("$.orderStatus").value("PICKED_UP"));

            // 10. Rider sends a fresh location update
            Instant pingTime = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            mockMvc.perform(
                    post("/api/riders/{riderId}/location", winningRiderId)
                            .header("Authorization", "Bearer " + winningRiderToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                        "latitude": 26.9250,
                                        "longitude": 75.7900,
                                        "recordedAt": "%s"
                                    }
                                    """.formatted(pingTime))
            ).andExpect(status().isOk());

            // 11. Customer tracks order via SSE & queries support endpoint
            MvcResult trackResult = mockMvc.perform(
                    get("/api/orders/{orderId}/track", orderId)
                            .header("Authorization", "Bearer " + customerToken)
            ).andExpect(request().asyncStarted()).andReturn();

            trackingEmitterRegistry.complete(orderId);
            MvcResult completedTrack = mockMvc.perform(asyncDispatch(trackResult))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                    .andReturn();

            String sseBody = completedTrack.getResponse().getContentAsString();
            assertTrue(sseBody.contains("\"orderStatus\":\"PICKED_UP\""));
            assertTrue(sseBody.contains("26.925"));

            mockMvc.perform(
                    post("/api/support/ask")
                            .header("Authorization", "Bearer " + customerToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                        "orderId": "%s",
                                        "question": "Where is my order?"
                                    }
                                    """.formatted(orderId))
            )
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.orderStatus").value("PICKED_UP"))
                    .andExpect(jsonPath("$.etaMinutes").value(greaterThan(0)));

            // 12. Rider completes delivery -> releases capacity back to 0
            mockMvc.perform(
                    post("/api/riders/{riderId}/deliveries/{deliveryId}/complete", winningRiderId, deliveryId)
                            .header("Authorization", "Bearer " + winningRiderToken)
            )
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.deliveryStatus").value("DELIVERED"))
                    .andExpect(jsonPath("$.orderStatus").value("DELIVERED"))
                    .andExpect(jsonPath("$.capacityReleased").value(true));

            Integer finalLoad = jdbcTemplate.queryForObject(
                    "SELECT current_load FROM riders WHERE id = ?",
                    Integer.class,
                    UUID.fromString(winningRiderId)
            );
            assertEquals(0, finalLoad);
        } finally {
            trackingEmitterRegistry.complete(orderId);
            container.stop();
        }
    }

    private String signWebhook(String rawBody, long timestampSeconds) throws Exception {
        String signedPayload = timestampSeconds + "." + rawBody;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] hmac = mac.doFinal(signedPayload.getBytes(StandardCharsets.UTF_8));
        return "t=" + timestampSeconds + ",v1=" + HexFormat.of().formatHex(hmac);
    }
}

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
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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

        // 2. Customer creates order with Idempotency-Key and repeats same key (idempotent)
        String idempotencyKey = "eval-e2e-" + UUID.randomUUID();
        String createOrderBody = """
                {
                    "restaurantId": "%s",
                    "deliveryLatitude": 26.9400,
                    "deliveryLongitude": 75.7950,
                    "items": [
                        { "menuItemId": "%s", "quantity": 2 }
                    ]
                }
                """.formatted(restaurantId, menuItemId);

        MvcResult orderResult = mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderBody)
        ).andExpect(status().isCreated()).andReturn();

        JsonNode orderJson = objectMapper.readTree(orderResult.getResponse().getContentAsString());
        UUID orderId = UUID.fromString(orderJson.path("id").asString());
        String orderTotal = orderJson.path("total").asString();

        // Repeat same Idempotency-Key -> 200 OK with exact same order ID
        mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + customerToken)
                        .header("Idempotency-Key", idempotencyKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createOrderBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.total").value(300.00));

        // Verify GET /api/orders/{id} returns id, status, total for owner
        mockMvc.perform(
                get("/api/orders/{orderId}", orderId)
                        .header("Authorization", "Bearer " + customerToken)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(300.00));

        // 3. Restaurant cannot accept before payment succeeds -> 409 (using POST /api/orders/{id}/status)
        mockMvc.perform(
                post("/api/orders/{orderId}/status", orderId)
                        .header("Authorization", "Bearer " + restaurantToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"ACCEPTED\"}")
        ).andExpect(status().isConflict());

        // 4. Send signed payment webhook (reject bad signature first, then valid, then duplicate)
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

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=0000000000000000000000000000000000000000000000000000000000000000")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody)
        ).andExpect(status().isUnauthorized());

        String signature = signWebhook(webhookBody, Instant.now().getEpochSecond());

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        // Duplicate webhook event is idempotent
        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("duplicate"));

        // 5. Restaurant marks order ACCEPTED, then READY via POST /api/orders/{id}/status
        mockMvc.perform(
                post("/api/orders/{orderId}/status", orderId)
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
                    post("/api/orders/{orderId}/status", orderId)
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

            // 8. Winning rider accepts offer; verify GET /api/orders/{id} shows assignedRiderId
            mockMvc.perform(
                    post("/api/riders/{riderId}/offers/{offerId}/accept", winningRiderId, winningOfferId)
                            .header("Authorization", "Bearer " + winningRiderToken)
            )
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACCEPTED"))
                    .andExpect(jsonPath("$.deliveryCreated").value(true));

            mockMvc.perform(
                    get("/api/orders/{orderId}", orderId)
                            .header("Authorization", "Bearer " + customerToken)
            )
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(orderId.toString()))
                    .andExpect(jsonPath("$.assignedRiderId").value(winningRiderId));

            // Assigned rider can also inspect GET /api/orders/{id}
            mockMvc.perform(
                    get("/api/orders/{orderId}", orderId)
                            .header("Authorization", "Bearer " + winningRiderToken)
            )
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(orderId.toString()));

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

    @Test
    void enforcesOrderReadAuthorizationPostStatusAndSecurityRejections() throws Exception {
        // 1. Register & login a real customer via /api/auth
        String regEmail = "eval-reg-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        mockMvc.perform(
                post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "fullName": "Auth Flow Customer",
                                    "email": "%s",
                                    "phone": "+919999888877",
                                    "password": "Password#2026"
                                }
                                """.formatted(regEmail))
        ).andExpect(status().isCreated());

        MvcResult loginRes = mockMvc.perform(
                post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "email": "%s",
                                    "password": "Password#2026"
                                }
                                """.formatted(regEmail))
        ).andExpect(status().isOk()).andReturn();
        String registeredCustomerToken = objectMapper.readTree(
                loginRes.getResponse().getContentAsString()
        ).path("accessToken").asString();
        assertNotNull(registeredCustomerToken);

        // 2. Provision actors (2 customers, 1 restaurant, 2 riders)
        MvcResult provision = mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "riders": 2,
                                    "restaurants": 1,
                                    "customers": 2,
                                    "near": { "lat": 26.9124, "lng": 75.7873 },
                                    "rider_capacity": 2
                                }
                                """)
        ).andExpect(status().isCreated()).andReturn();

        JsonNode actors = objectMapper.readTree(provision.getResponse().getContentAsString());
        String ownerCustomerToken = actors.path("customers").get(0).path("token").asString();
        String otherCustomerToken = actors.path("customers").get(1).path("token").asString();
        String restaurantId = actors.path("restaurants").get(0).path("id").asString();
        String restaurantToken = actors.path("restaurants").get(0).path("token").asString();
        String menuItemId = actors.path("restaurants").get(0).path("menu_items").get(0).path("id").asString();
        String rider0Id = actors.path("riders").get(0).path("id").asString();
        String rider0Token = actors.path("riders").get(0).path("token").asString();
        String rider1Token = actors.path("riders").get(1).path("token").asString();

        // 3. Create order with snake_case aliases as well
        MvcResult orderRes = mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + ownerCustomerToken)
                        .header("Idempotency-Key", "eval-sec-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "restaurant_id": "%s",
                                    "delivery_latitude": 26.9200,
                                    "delivery_longitude": 75.7900,
                                    "items": [{ "menu_item_id": "%s", "quantity": 1 }]
                                }
                                """.formatted(restaurantId, menuItemId))
        ).andExpect(status().isCreated()).andReturn();

        UUID orderId = UUID.fromString(
                objectMapper.readTree(orderRes.getResponse().getContentAsString()).path("id").asString()
        );

        // 4. GET /api/orders/{id}: anonymous -> 401, other customer -> 403, unassigned rider -> 403, owner & restaurant -> 200
        mockMvc.perform(get("/api/orders/{orderId}", orderId))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(
                get("/api/orders/{orderId}", orderId)
                        .header("Authorization", "Bearer " + otherCustomerToken)
        ).andExpect(status().isForbidden());

        mockMvc.perform(
                get("/api/orders/{orderId}", orderId)
                        .header("Authorization", "Bearer " + rider0Token)
        ).andExpect(status().isForbidden());

        mockMvc.perform(
                get("/api/orders/{orderId}", orderId)
                        .header("Authorization", "Bearer " + ownerCustomerToken)
        ).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(150.00));

        mockMvc.perform(
                get("/api/orders/{orderId}", orderId)
                        .header("Authorization", "Bearer " + restaurantToken)
        ).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()));

        // 5. Rider location update works with lat/lng aliases and omitted recordedAt
        Thread.sleep(5);
        mockMvc.perform(
                post("/api/riders/{riderId}/location", rider0Id)
                        .header("Authorization", "Bearer " + rider0Token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                { "lat": 26.9126, "lng": 75.7875 }
                                """)
        ).andExpect(status().isOk());

        // 6. Expired offer acceptance rejected with 409 Conflict; another rider attempting acceptance rejected with 403
        UUID expiredOfferId = UUID.randomUUID();
        jdbcTemplate.update(
                "UPDATE riders SET current_load = 1 WHERE id = ?",
                UUID.fromString(rider0Id)
        );
        jdbcTemplate.update(
                """
                INSERT INTO rider_offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'PENDING', ?)
                """,
                expiredOfferId,
                orderId,
                UUID.fromString(rider0Id),
                Timestamp.from(Instant.now().minusSeconds(5))
        );

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", rider0Id, expiredOfferId)
                        .header("Authorization", "Bearer " + rider1Token)
        ).andExpect(status().isForbidden());

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", rider0Id, expiredOfferId)
                        .header("Authorization", "Bearer " + rider0Token)
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.capacityReleased").value(true));
    }

    @Test
    void dispatches300OrdersAcross100RidersWithinTwoMinutesWithoutViolations() throws Exception {
        assumeTrue(
                rabbitTestsEnabled && riderGeoService.isEnabled(),
                "PostgreSQL + Redis GEO + RabbitMQ required for 100-rider / 300-order concurrency test"
        );

        long startNanos = System.nanoTime();

        // Provision 100 riders (capacity 3 = 300 slots), 5 restaurants, 20 customers via POST /api/eval/actors
        MvcResult provisionResult = mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "riders": 100,
                                    "restaurants": 5,
                                    "customers": 20,
                                    "near": { "lat": 26.9124, "lng": 75.7873 },
                                    "rider_capacity": 3
                                }
                                """)
        )
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.riders.length()").value(100))
                .andReturn();

        JsonNode actors = objectMapper.readTree(provisionResult.getResponse().getContentAsString());
        JsonNode customers = actors.path("customers");
        JsonNode restaurants = actors.path("restaurants");
        JsonNode riders = actors.path("riders");

        // Verify ALL 100 provisioned riders are within 5 km of base coordinates
        for (int i = 0; i < riders.size(); i++) {
            double rLat = riders.get(i).path("lat").asDouble();
            double rLng = riders.get(i).path("lng").asDouble();
            assertTrue(Math.abs(rLat - 26.9124) < 0.02, "Rider " + i + " latitude too far from base");
            assertTrue(Math.abs(rLng - 75.7873) < 0.02, "Rider " + i + " longitude too far from base");
        }

        final int totalOrders = 300;
        final String batchPrefix = "eval300-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        Set<UUID> createdOrderIds = ConcurrentHashMap.newKeySet();

        MessageListenerContainer container =
                listenerRegistry.getListenerContainer("orderReadyListener");
        assertNotNull(container);

        ExecutorService pool = Executors.newFixedThreadPool(16);
        container.start();
        try {
            // Create, pay, accept, and mark READY 300 orders concurrently
            List<Future<?>> orderFutures = new ArrayList<>(totalOrders);
            for (int i = 0; i < totalOrders; i++) {
                final int idx = i;
                orderFutures.add(pool.submit(() -> {
                    try {
                        String customerToken = customers.get(idx % customers.size()).path("token").asString();
                        JsonNode restaurant = restaurants.get(idx % restaurants.size());
                        String restaurantId = restaurant.path("id").asString();
                        String restaurantToken = restaurant.path("token").asString();
                        String menuItemId = restaurant.path("menu_items").get(0).path("id").asString();

                        MvcResult orderRes = mockMvc.perform(
                                post("/api/orders")
                                        .header("Authorization", "Bearer " + customerToken)
                                        .header("Idempotency-Key", batchPrefix + idx)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("""
                                                {
                                                    "restaurantId": "%s",
                                                    "deliveryLatitude": 26.9250,
                                                    "deliveryLongitude": 75.7920,
                                                    "items": [{ "menuItemId": "%s", "quantity": 1 }]
                                                }
                                                """.formatted(restaurantId, menuItemId))
                        ).andExpect(status().isCreated()).andReturn();

                        JsonNode orderNode = objectMapper.readTree(orderRes.getResponse().getContentAsString());
                        UUID orderId = UUID.fromString(orderNode.path("id").asString());
                        String total = orderNode.path("total").asString();

                        String whBody = """
                                {"id":"evt_300_%d_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":%s}}
                                """.formatted(idx, UUID.randomUUID(), orderId, total).trim();
                        String sig = signWebhook(whBody, Instant.now().getEpochSecond());

                        mockMvc.perform(
                                post("/api/payments/webhook")
                                        .header("X-Signature", sig)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(whBody)
                        ).andExpect(status().isOk());

                        mockMvc.perform(
                                post("/api/orders/{orderId}/status", orderId)
                                        .header("Authorization", "Bearer " + restaurantToken)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"status\": \"ACCEPTED\"}")
                        ).andExpect(status().isOk());

                        mockMvc.perform(
                                post("/api/orders/{orderId}/status", orderId)
                                        .header("Authorization", "Bearer " + restaurantToken)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"status\": \"READY\"}")
                        ).andExpect(status().isOk());

                        createdOrderIds.add(orderId);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }

            for (Future<?> f : orderFutures) {
                f.get(90, TimeUnit.SECONDS);
            }
            assertEquals(totalOrders, createdOrderIds.size());

            // Drain all 300 outbox batches into RabbitMQ
            for (int b = 0; b < 20; b++) {
                outboxPublisher.publishPendingEvents();
                Integer remaining = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL",
                        Integer.class
                );
                if (remaining == null || remaining == 0) {
                    break;
                }
            }

            // Wait until all 300 orders have a PENDING offer created by RabbitMQ workers
            long offerDeadline = System.currentTimeMillis() + 60_000;
            int offeredCount = 0;
            while (System.currentTimeMillis() < offerDeadline) {
                Integer pending = jdbcTemplate.queryForObject(
                        """
                        SELECT COUNT(*)
                        FROM rider_offers
                        WHERE status = 'PENDING'
                          AND order_id IN (SELECT id FROM orders WHERE idempotency_key LIKE ?)
                        """,
                        Integer.class,
                        batchPrefix + "%"
                );
                offeredCount = pending != null ? pending : 0;
                if (offeredCount >= totalOrders) {
                    break;
                }
                Thread.sleep(200);
            }
            assertEquals(totalOrders, offeredCount, "All 300 orders must receive a dispatched PENDING offer");

            // Concurrently accept all pending offers across the 100 riders via HTTP API
            List<Future<?>> acceptFutures = new ArrayList<>(riders.size());
            for (int r = 0; r < riders.size(); r++) {
                final String riderId = riders.get(r).path("id").asString();
                final String riderToken = riders.get(r).path("token").asString();
                acceptFutures.add(pool.submit(() -> {
                    try {
                        MvcResult offersRes = mockMvc.perform(
                                get("/api/riders/{riderId}/offers", riderId)
                                        .header("Authorization", "Bearer " + riderToken)
                        ).andExpect(status().isOk()).andReturn();

                        JsonNode offerNodes = objectMapper.readTree(
                                offersRes.getResponse().getContentAsString()
                        ).path("offers");

                        for (JsonNode offer : offerNodes) {
                            String offerId = offer.path("offer_id").asString();
                            mockMvc.perform(
                                    post("/api/riders/{riderId}/offers/{offerId}/accept", riderId, offerId)
                                            .header("Authorization", "Bearer " + riderToken)
                            ).andExpect(status().isOk());
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }

            for (Future<?> f : acceptFutures) {
                f.get(60, TimeUnit.SECONDS);
            }

            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs < 120_000, "300-order / 100-rider run exceeded 2 minutes: " + elapsedMs + " ms");

            // Verify ALL concurrency invariants directly in PostgreSQL
            Integer assignedOrders = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM orders
                    WHERE idempotency_key LIKE ?
                      AND assigned_rider_id IS NOT NULL
                    """,
                    Integer.class,
                    batchPrefix + "%"
            );
            Integer duplicateDeliveries = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*) FROM (
                        SELECT order_id FROM deliveries GROUP BY order_id HAVING COUNT(*) > 1
                    ) dup
                    """,
                    Integer.class
            );
            Integer duplicateAcceptedOffers = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*) FROM (
                        SELECT order_id FROM rider_offers WHERE status = 'ACCEPTED' GROUP BY order_id HAVING COUNT(*) > 1
                    ) dup
                    """,
                    Integer.class
            );
            Integer capacityViolations = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM riders WHERE current_load > capacity OR current_load < 0",
                    Integer.class
            );

            assertEquals(totalOrders, assignedOrders, "All 300 orders must be assigned");
            assertEquals(0, duplicateDeliveries, "Zero duplicate deliveries allowed");
            assertEquals(0, duplicateAcceptedOffers, "Zero duplicate accepted offers allowed");
            assertEquals(0, capacityViolations, "Zero rider capacity violations allowed");
        } finally {
            container.stop();
            pool.shutdownNow();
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

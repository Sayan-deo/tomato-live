package com.tomato.live.payment;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class PaymentWebhookIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Value("${payments.webhook.secret}")
    private String webhookSecret;

    private record OrderFixture(UUID orderId, BigDecimal total) {
    }

    private OrderFixture createOrderFixture(BigDecimal unitPrice, int quantity) throws Exception {
        String email = "pay-customer-" + UUID.randomUUID() + "@test.com";
        String phone = "9" + UUID.randomUUID().toString().replace("-", "").substring(0, 9);

        String registerPayload = """
                {
                    "fullName": "Payment Test Customer",
                    "email": "%s",
                    "phone": "%s",
                    "password": "StrongPassword123"
                }
                """.formatted(email, phone);

        MvcResult regResult = mockMvc.perform(
                post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerPayload)
        ).andExpect(status().isCreated()).andReturn();

        String token = extractJsonString(regResult.getResponse().getContentAsString(), "accessToken");

        UUID restaurantUserId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID menuItemId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO users (id, email, password_hash, role, enabled)
                VALUES (?, ?, ?, ?, ?)
                """,
                restaurantUserId,
                "pay-rest-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication",
                "RESTAURANT",
                true
        );

        jdbcTemplate.update("""
                INSERT INTO restaurants (id, user_id, name, latitude, longitude, active)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                restaurantId,
                restaurantUserId,
                "Payment Test Kitchen",
                26.9124,
                75.7873,
                true
        );

        jdbcTemplate.update("""
                INSERT INTO menu_items (id, restaurant_id, name, price, available)
                VALUES (?, ?, ?, ?, ?)
                """,
                menuItemId,
                restaurantId,
                "Paneer Bowl",
                unitPrice,
                true
        );

        String orderPayload = """
                {
                    "restaurantId": "%s",
                    "deliveryLatitude": 26.9124,
                    "deliveryLongitude": 75.7873,
                    "items": [
                        {
                            "menuItemId": "%s",
                            "quantity": %d
                        }
                    ]
                }
                """.formatted(restaurantId, menuItemId, quantity);

        MvcResult orderResult = mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderPayload)
        ).andExpect(status().isCreated()).andReturn();

        UUID orderId = UUID.fromString(
                extractJsonString(orderResult.getResponse().getContentAsString(), "id")
        );

        BigDecimal total = unitPrice.multiply(BigDecimal.valueOf(quantity));
        return new OrderFixture(orderId, total);
    }

    private String webhookBody(String eventId, String eventType, UUID orderId, BigDecimal amount) {
        return "{\"id\":\"%s\",\"type\":\"%s\",\"data\":{\"order_id\":\"%s\",\"amount\":%s}}"
                .formatted(eventId, eventType, orderId, amount.toPlainString());
    }

    private String sign(long timestampSeconds, String rawBody) throws Exception {
        String signedPayload = timestampSeconds + "." + rawBody;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String hex = HexFormat.of().formatHex(mac.doFinal(signedPayload.getBytes(StandardCharsets.UTF_8)));
        return "t=" + timestampSeconds + ",v1=" + hex;
    }

    private String extractJsonString(String json, String field) {
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(field) + "\"\\s*:\\s*\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(json);
        if (!matcher.find()) {
            throw new AssertionError("Could not find JSON field: " + field + " in " + json);
        }
        return matcher.group(1);
    }

    @Test
    void shouldProcessValidWebhookAndMarkOrderPaid() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("125.00"), 2);
        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = webhookBody(eventId, "payment.succeeded", fixture.orderId(), fixture.total());
        String signature = sign(Instant.now().getEpochSecond(), rawBody);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"))
                .andExpect(jsonPath("$.order_id").value(fixture.orderId().toString()));

        String orderStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM orders WHERE id = ?", String.class, fixture.orderId());
        String paymentStatus = jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, fixture.orderId());

        assertEquals("PLACED", orderStatus);
        assertEquals("SUCCEEDED", paymentStatus);

        Integer paymentCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ? AND status = 'SUCCEEDED'",
                Integer.class, fixture.orderId());
        assertEquals(1, paymentCount);

        UUID paymentId = jdbcTemplate.queryForObject(
                "SELECT id FROM payments WHERE order_id = ?", UUID.class, fixture.orderId());
        UUID eventPaymentId = jdbcTemplate.queryForObject(
                "SELECT payment_id FROM payment_events WHERE id = ? AND order_id = ?",
                UUID.class, eventId, fixture.orderId());

        assertNotNull(paymentId);
        assertEquals(paymentId, eventPaymentId);
    }

    @Test
    void shouldRejectInvalidSignatureWithoutDatabaseChanges() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("100.00"), 1);
        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = webhookBody(eventId, "payment.succeeded", fixture.orderId(), fixture.total());
        String invalidSignature = "t=" + Instant.now().getEpochSecond() + ",v1=" + "0".repeat(64);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", invalidSignature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        ).andExpect(status().isUnauthorized());

        mockMvc.perform(
                post("/api/payments/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        ).andExpect(status().isUnauthorized());

        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE id = ?", Integer.class, eventId));
    }

    @Test
    void shouldRejectExpiredTimestampWithoutDatabaseChanges() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("100.00"), 1);
        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = webhookBody(eventId, "payment.succeeded", fixture.orderId(), fixture.total());
        long expiredTimestamp = Instant.now().getEpochSecond() - 301;
        String signature = sign(expiredTimestamp, rawBody);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        ).andExpect(status().isUnauthorized());

        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE id = ?", Integer.class, eventId));
    }

    @Test
    void shouldHandleDuplicateEventIdIdempotently() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("90.00"), 2);
        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = webhookBody(eventId, "payment.succeeded", fixture.orderId(), fixture.total());
        String signature = sign(Instant.now().getEpochSecond(), rawBody);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("duplicate"))
                .andExpect(jsonPath("$.order_id").value(fixture.orderId().toString()));

        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, fixture.orderId()));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE id = ?", Integer.class, eventId));
    }

    @Test
    void shouldRejectIncorrectAmountWithConflict() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("100.00"), 2);
        String eventId = "evt_" + UUID.randomUUID();
        BigDecimal wrongAmount = fixture.total().add(new BigDecimal("1.00"));
        String rawBody = webhookBody(eventId, "payment.succeeded", fixture.orderId(), wrongAmount);
        String signature = sign(Instant.now().getEpochSecond(), rawBody);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        ).andExpect(status().isConflict());

        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE id = ?", Integer.class, eventId));
    }

    @Test
    void shouldRejectUnknownOrderIdWithNotFound() throws Exception {
        UUID unknownOrderId = UUID.randomUUID();
        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = webhookBody(eventId, "payment.succeeded", unknownOrderId, new BigDecimal("50.00"));
        String signature = sign(Instant.now().getEpochSecond(), rawBody);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        ).andExpect(status().isNotFound());

        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, unknownOrderId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE id = ?", Integer.class, eventId));
    }

    @Test
    void shouldRejectUnsupportedEventTypeWithBadRequest() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("75.00"), 1);
        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = webhookBody(eventId, "payment.created", fixture.orderId(), fixture.total());
        String signature = sign(Instant.now().getEpochSecond(), rawBody);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        ).andExpect(status().isBadRequest());

        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE id = ?", Integer.class, eventId));
    }

    @Test
    void shouldRejectCancelledOrderWithConflict() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("80.00"), 1);
        jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", fixture.orderId());

        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = webhookBody(eventId, "payment.succeeded", fixture.orderId(), fixture.total());
        String signature = sign(Instant.now().getEpochSecond(), rawBody);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawBody)
        ).andExpect(status().isConflict());

        assertEquals("CANCELLED", jdbcTemplate.queryForObject(
                "SELECT status FROM orders WHERE id = ?", String.class, fixture.orderId()));
        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?", String.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, fixture.orderId()));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE id = ?", Integer.class, eventId));
    }

    @Test
    void shouldHandleConcurrentWebhookDeliveriesForSameOrder() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("150.00"), 2);
        String eventId = "evt_" + UUID.randomUUID();
        String rawBody = webhookBody(eventId, "payment.succeeded", fixture.orderId(), fixture.total());
        String signature = sign(Instant.now().getEpochSecond(), rawBody);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<MvcResult> first = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return mockMvc.perform(
                        post("/api/payments/webhook")
                                .header("X-Signature", signature)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawBody)
                ).andReturn();
            });

            Future<MvcResult> second = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return mockMvc.perform(
                        post("/api/payments/webhook")
                                .header("X-Signature", signature)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(rawBody)
                ).andReturn();
            });

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            MvcResult result1 = first.get(30, TimeUnit.SECONDS);
            MvcResult result2 = second.get(30, TimeUnit.SECONDS);

            assertEquals(200, result1.getResponse().getStatus());
            assertEquals(200, result2.getResponse().getStatus());

            String status1 = extractJsonString(result1.getResponse().getContentAsString(), "status");
            String status2 = extractJsonString(result2.getResponse().getContentAsString(), "status");

            assertEquals(Set.of("processed", "duplicate"), Set.of(status1, status2));

            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM payments WHERE order_id = ?", Integer.class, fixture.orderId()));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM payment_events WHERE id = ?", Integer.class, eventId));
            assertEquals("SUCCEEDED", jdbcTemplate.queryForObject(
                    "SELECT payment_status FROM orders WHERE id = ?", String.class, fixture.orderId()));
            assertEquals("PLACED", jdbcTemplate.queryForObject(
                    "SELECT status FROM orders WHERE id = ?", String.class, fixture.orderId()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldRejectSameEventIdUsedForDifferentOrders() throws Exception {
        OrderFixture firstOrder = createOrderFixture(new BigDecimal("150.00"), 1);
        OrderFixture secondOrder = createOrderFixture(new BigDecimal("150.00"), 1);

        String eventId = "evt_" + UUID.randomUUID();
        String firstBody = webhookBody(eventId, "payment.succeeded", firstOrder.orderId(), firstOrder.total());
        String secondBody = webhookBody(eventId, "payment.succeeded", secondOrder.orderId(), secondOrder.total());

        String firstSignature = sign(Instant.now().getEpochSecond(), firstBody);
        String secondSignature = sign(Instant.now().getEpochSecond(), secondBody);

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", firstSignature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(firstBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"));

        mockMvc.perform(
                post("/api/payments/webhook")
                        .header("X-Signature", secondSignature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(secondBody)
        ).andExpect(status().isConflict());

        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_events WHERE id = ?",
                Integer.class,
                eventId
        ));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?",
                Integer.class,
                firstOrder.orderId()
        ));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE order_id = ?",
                Integer.class,
                secondOrder.orderId()
        ));
        assertEquals("SUCCEEDED", jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?",
                String.class,
                firstOrder.orderId()
        ));
        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT payment_status FROM orders WHERE id = ?",
                String.class,
                secondOrder.orderId()
        ));
    }

    @Test
    void shouldRejectConcurrentSameEventIdUsedForDifferentOrders() throws Exception {
        OrderFixture firstOrder = createOrderFixture(new BigDecimal("150.00"), 1);
        OrderFixture secondOrder = createOrderFixture(new BigDecimal("150.00"), 1);

        String eventId = "evt_" + UUID.randomUUID();
        String firstBody = webhookBody(eventId, "payment.succeeded", firstOrder.orderId(), firstOrder.total());
        String secondBody = webhookBody(eventId, "payment.succeeded", secondOrder.orderId(), secondOrder.total());

        String firstSignature = sign(Instant.now().getEpochSecond(), firstBody);
        String secondSignature = sign(Instant.now().getEpochSecond(), secondBody);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<MvcResult> first = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return mockMvc.perform(
                        post("/api/payments/webhook")
                                .header("X-Signature", firstSignature)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(firstBody)
                ).andReturn();
            });

            Future<MvcResult> second = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return mockMvc.perform(
                        post("/api/payments/webhook")
                                .header("X-Signature", secondSignature)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(secondBody)
                ).andReturn();
            });

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            MvcResult result1 = first.get(30, TimeUnit.SECONDS);
            MvcResult result2 = second.get(30, TimeUnit.SECONDS);

            assertEquals(
                    Set.of(200, 409),
                    Set.of(result1.getResponse().getStatus(), result2.getResponse().getStatus())
            );

            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM payment_events WHERE id = ?",
                    Integer.class,
                    eventId
            ));

            UUID winningOrderId = jdbcTemplate.queryForObject(
                    "SELECT order_id FROM payment_events WHERE id = ?",
                    UUID.class,
                    eventId
            );
            UUID losingOrderId = winningOrderId.equals(firstOrder.orderId())
                    ? secondOrder.orderId()
                    : firstOrder.orderId();

            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM payments WHERE order_id = ?",
                    Integer.class,
                    winningOrderId
            ));
            assertEquals("SUCCEEDED", jdbcTemplate.queryForObject(
                    "SELECT payment_status FROM orders WHERE id = ?",
                    String.class,
                    winningOrderId
            ));
            assertEquals(0, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM payments WHERE order_id = ?",
                    Integer.class,
                    losingOrderId
            ));
            assertEquals("PENDING", jdbcTemplate.queryForObject(
                    "SELECT payment_status FROM orders WHERE id = ?",
                    String.class,
                    losingOrderId
            ));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldHandleConcurrentDifferentEventsForSameOrderWithoutDuplicatePayments() throws Exception {
        OrderFixture fixture = createOrderFixture(new BigDecimal("120.00"), 2);
        String eventIdOne = "evt_" + UUID.randomUUID();
        String eventIdTwo = "evt_" + UUID.randomUUID();
        String bodyOne = webhookBody(eventIdOne, "payment.succeeded", fixture.orderId(), fixture.total());
        String bodyTwo = webhookBody(eventIdTwo, "payment.succeeded", fixture.orderId(), fixture.total());

        String sigOne = sign(Instant.now().getEpochSecond(), bodyOne);
        String sigTwo = sign(Instant.now().getEpochSecond(), bodyTwo);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<MvcResult> first = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return mockMvc.perform(
                        post("/api/payments/webhook")
                                .header("X-Signature", sigOne)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(bodyOne)
                ).andReturn();
            });

            Future<MvcResult> second = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return mockMvc.perform(
                        post("/api/payments/webhook")
                                .header("X-Signature", sigTwo)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(bodyTwo)
                ).andReturn();
            });

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            MvcResult result1 = first.get(30, TimeUnit.SECONDS);
            MvcResult result2 = second.get(30, TimeUnit.SECONDS);

            assertEquals(200, result1.getResponse().getStatus());
            assertEquals(200, result2.getResponse().getStatus());

            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM payments WHERE order_id = ?",
                    Integer.class,
                    fixture.orderId()
            ));
            assertEquals("SUCCEEDED", jdbcTemplate.queryForObject(
                    "SELECT payment_status FROM orders WHERE id = ?",
                    String.class,
                    fixture.orderId()
            ));
            assertEquals(2, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM payment_events WHERE order_id = ?",
                    Integer.class,
                    fixture.orderId()
            ));
        } finally {
            executor.shutdownNow();
        }
    }
}

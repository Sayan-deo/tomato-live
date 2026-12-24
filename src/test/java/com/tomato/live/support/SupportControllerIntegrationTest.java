package com.tomato.live.support;

import com.tomato.live.security.jwt.JwtService;
import com.tomato.live.user.entity.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class SupportControllerIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtService jwtService;

    private record CustomerActor(UUID customerId, UUID userId, String token) {}

    @Test
    void customerCanAskAboutOwnedOrderAndReceivesFactualFallbackWhenAiUnconfigured()
            throws Exception {
        CustomerActor customer = createCustomer();
        UUID orderId = createOrder(customer.customerId(), "ACCEPTED", "SUCCEEDED", null, null, null);

        String body = """
                {
                    "orderId": "%s",
                    "question": "What is happening with my order?"
                }
                """.formatted(orderId);

        mockMvc.perform(
                post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.orderStatus").value("ACCEPTED"))
                .andExpect(jsonPath("$.paymentStatus").value("SUCCEEDED"))
                .andExpect(jsonPath("$.deliveryStatus").value(nullValue()))
                .andExpect(jsonPath("$.etaMinutes").value(nullValue()))
                .andExpect(jsonPath("$.answerSource").value("FALLBACK"))
                .andExpect(jsonPath("$.lastUpdatedAt").isNotEmpty());
    }

    @Test
    void pickedUpOrderReturnsEtaOnlyForFreshLocationAndNullForStaleLocation()
            throws Exception {
        CustomerActor customer = createCustomer();
        UUID riderId = createRider();

        UUID freshOrderId = createOrder(
                customer.customerId(),
                "PICKED_UP",
                "SUCCEEDED",
                riderId,
                "PICKED_UP",
                Instant.now().minusSeconds(10)
        );

        String freshBody = """
                {
                    "orderId": "%s",
                    "question": "How long until my food arrives?"
                }
                """.formatted(freshOrderId);

        mockMvc.perform(
                post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(freshBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderStatus").value("PICKED_UP"))
                .andExpect(jsonPath("$.deliveryStatus").value("PICKED_UP"))
                .andExpect(jsonPath("$.etaMinutes").value(greaterThan(0)))
                .andExpect(jsonPath("$.answerSource").value("FALLBACK"));

        // Age rider location beyond 60s -> ETA must become null
        jdbcTemplate.update(
                "UPDATE rider_locations SET recorded_at = ? WHERE rider_id = ?",
                Timestamp.from(Instant.now().minusSeconds(120)),
                riderId
        );

        mockMvc.perform(
                post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(freshBody)
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.etaMinutes").value(nullValue()));
    }

    @Test
    void anotherCustomerReceivesNotFound() throws Exception {
        CustomerActor owner = createCustomer();
        CustomerActor otherCustomer = createCustomer();
        UUID orderId = createOrder(owner.customerId(), "ACCEPTED", "SUCCEEDED", null, null, null);

        String body = """
                {
                    "orderId": "%s",
                    "question": "Where is this order?"
                }
                """.formatted(orderId);

        mockMvc.perform(
                post("/api/support/ask")
                        .header("Authorization", "Bearer " + otherCustomer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        ).andExpect(status().isNotFound());
    }

    @Test
    void invalidOrOversizedQuestionsReturnBadRequest() throws Exception {
        CustomerActor customer = createCustomer();
        UUID orderId = createOrder(customer.customerId(), "ACCEPTED", "SUCCEEDED", null, null, null);

        // Blank question -> 400
        mockMvc.perform(
                post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "orderId": "%s",
                                    "question": "   "
                                }
                                """.formatted(orderId))
        ).andExpect(status().isBadRequest());

        // Missing orderId -> 400
        mockMvc.perform(
                post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "question": "Where is my order?"
                                }
                                """)
        ).andExpect(status().isBadRequest());

        // Oversized question (>2000 chars) -> 400
        String oversized = "a".repeat(2001);
        mockMvc.perform(
                post("/api/support/ask")
                        .header("Authorization", "Bearer " + customer.token())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "orderId": "%s",
                                    "question": "%s"
                                }
                                """.formatted(orderId, oversized))
        ).andExpect(status().isBadRequest());
    }

    @Test
    void enforcesRoleAndAuthentication() throws Exception {
        UUID orderId = UUID.randomUUID();
        String body = """
                {
                    "orderId": "%s",
                    "question": "Status?"
                }
                """.formatted(orderId);

        // Unauthenticated -> 401
        mockMvc.perform(
                post("/api/support/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        ).andExpect(status().isUnauthorized());

        // Rider role -> 403
        String riderToken = jwtService.generateAccessToken(
                UUID.randomUUID(),
                "support-rider-" + UUID.randomUUID() + "@test.com",
                UserRole.RIDER
        );

        mockMvc.perform(
                post("/api/support/ask")
                        .header("Authorization", "Bearer " + riderToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        ).andExpect(status().isForbidden());
    }

    private CustomerActor createCustomer() {
        UUID userId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        String email = "support-cust-" + UUID.randomUUID() + "@test.com";

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'CUSTOMER', TRUE)",
                userId,
                email,
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, full_name, phone) VALUES (?, ?, 'Support Customer', '9999999999')",
                customerId,
                userId
        );

        String token = jwtService.generateAccessToken(userId, email, UserRole.CUSTOMER);
        return new CustomerActor(customerId, userId, token);
    }

    private UUID createRider() {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'RIDER', TRUE)",
                userId,
                "support-rider-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                """
                INSERT INTO riders (id, user_id, full_name, capacity, current_load, online, last_seen_at)
                VALUES (?, ?, 'Support Rider', 2, 1, TRUE, CURRENT_TIMESTAMP)
                """,
                riderId,
                userId
        );
        return riderId;
    }

    private UUID createOrder(
            UUID customerId,
            String status,
            String paymentStatus,
            UUID riderId,
            String deliveryStatus,
            Instant riderLocationAt
    ) {
        UUID restUserId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'RESTAURANT', TRUE)",
                restUserId,
                "support-rest-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude, active) VALUES (?, ?, 'Support Rest', 26.9124, 75.7873, TRUE)",
                restaurantId,
                restUserId
        );
        jdbcTemplate.update(
                """
                INSERT INTO orders (
                    id, customer_id, restaurant_id, status, payment_status,
                    total, idempotency_key, assigned_rider_id,
                    delivery_latitude, delivery_longitude
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 26.9500, 75.7873)
                """,
                orderId,
                customerId,
                restaurantId,
                status,
                paymentStatus,
                new BigDecimal("250.00"),
                "support-key-" + UUID.randomUUID(),
                riderId
        );

        if (riderId != null && deliveryStatus != null) {
            jdbcTemplate.update(
                    "INSERT INTO deliveries (id, order_id, rider_id, status, assigned_at) VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)",
                    UUID.randomUUID(),
                    orderId,
                    riderId,
                    deliveryStatus
            );
        }

        if (riderId != null && riderLocationAt != null) {
            jdbcTemplate.update(
                    "INSERT INTO rider_locations (rider_id, latitude, longitude, recorded_at) VALUES (?, 26.9124, 75.7873, ?)",
                    riderId,
                    Timestamp.from(riderLocationAt)
            );
        }

        jdbcTemplate.update(
                "INSERT INTO order_events (id, order_id, event_type, description, created_at) VALUES (?, ?, 'ORDER_UPDATED', 'Test event', CURRENT_TIMESTAMP)",
                UUID.randomUUID(),
                orderId
        );

        return orderId;
    }
}

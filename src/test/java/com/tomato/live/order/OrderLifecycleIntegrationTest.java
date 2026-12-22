package com.tomato.live.order;

import com.tomato.live.security.jwt.JwtService;
import com.tomato.live.user.entity.UserRole;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class OrderLifecycleIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtService jwtService;

    private record RestaurantActor(
            UUID id,
            UUID userId,
            String email,
            String token
    ) {}

    private record Fixture(
            String customerToken,
            UUID customerUserId,
            RestaurantActor restaurant,
            UUID menuItemId
    ) {}

    private Fixture createFixture() throws Exception {
        String email = "customer-" + UUID.randomUUID() + "@test.com";
        String phone = "9" + UUID.randomUUID()
                .toString().replace("-", "").substring(0, 9);

        String request = """
                {
                    "fullName": "Lifecycle Test Customer",
                    "email": "%s",
                    "phone": "%s",
                    "password": "StrongPassword123"
                }
                """.formatted(email, phone);

        MvcResult registration = mockMvc.perform(
                post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request)
        ).andExpect(status().isCreated()).andReturn();

        String response = registration.getResponse().getContentAsString();

        String customerToken = extract(response, "accessToken");
        UUID customerUserId = UUID.fromString(
                extract(response, "userId")
        );

        RestaurantActor restaurant = createRestaurant();

        UUID menuItemId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO menu_items
                    (id, restaurant_id, name, price, available)
                VALUES (?, ?, ?, ?, ?)
                """,
                menuItemId,
                restaurant.id(),
                "Lifecycle Burger",
                new BigDecimal("125.00"),
                true
        );

        return new Fixture(
                customerToken,
                customerUserId,
                restaurant,
                menuItemId
        );
    }

    private RestaurantActor createRestaurant() {
        UUID userId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        String email = "restaurant-" + UUID.randomUUID() + "@test.com";

        jdbcTemplate.update("""
                INSERT INTO users
                    (id, email, password_hash, role, enabled)
                VALUES (?, ?, ?, ?, ?)
                """,
                userId,
                email,
                "$2a$12$test.password.hash.not.used.for.authentication",
                "RESTAURANT",
                true
        );

        jdbcTemplate.update("""
                INSERT INTO restaurants
                    (id, user_id, name, latitude, longitude, active)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                restaurantId,
                userId,
                "Lifecycle Test Restaurant",
                26.9124,
                75.7873,
                true
        );

        String token = jwtService.generateAccessToken(
                userId,
                email,
                UserRole.RESTAURANT
        );

        return new RestaurantActor(
                restaurantId,
                userId,
                email,
                token
        );
    }

    private String createOrder(Fixture fixture) throws Exception {
        String request = """
                {
                    "restaurantId": "%s",
                    "deliveryLatitude": 26.9124,
                    "deliveryLongitude": 75.7873,
                    "items": [
                        {
                            "menuItemId": "%s",
                            "quantity": 1
                        }
                    ]
                }
                """.formatted(
                fixture.restaurant().id(),
                fixture.menuItemId()
        );

        MvcResult result = mockMvc.perform(
                post("/api/orders")
                        .header(
                                "Authorization",
                                "Bearer " + fixture.customerToken()
                        )
                        .header(
                                "Idempotency-Key",
                                UUID.randomUUID().toString()
                        )
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request)
        ).andExpect(status().isCreated()).andReturn();

        return extract(
                result.getResponse().getContentAsString(),
                "id"
        );
    }

    private void markPaymentSuccessful(String orderId) {
        jdbcTemplate.update("""
                UPDATE orders
                SET payment_status = 'SUCCEEDED'
                WHERE id = ?
                """,
                UUID.fromString(orderId)
        );
    }

    private ResultActions updateStatus(
            String token,
            String orderId,
            String requestedStatus
    ) throws Exception {
        String body = """
                {
                    "status": "%s"
                }
                """.formatted(requestedStatus);

        return mockMvc.perform(
                patch("/api/orders/{orderId}/status", orderId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
        );
    }

    private ResultActions cancelOrder(
            String token,
            String orderId
    ) throws Exception {
        return mockMvc.perform(
                post("/api/orders/{orderId}/cancel", orderId)
                        .header("Authorization", "Bearer " + token)
        );
    }

    private String orderStatus(String orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM orders WHERE id = ?",
                String.class,
                UUID.fromString(orderId)
        );
    }

    private int eventCount(String orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_events WHERE order_id = ?",
                Integer.class,
                UUID.fromString(orderId)
        );
    }

    private String extract(String json, String field) {
        Pattern pattern = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*\"([^\"]+)\""
        );

        Matcher matcher = pattern.matcher(json);

        if (!matcher.find()) {
            throw new AssertionError(
                    "Missing JSON field: " + field + " in " + json
            );
        }

        return matcher.group(1);
    }

    @Test
    void shouldCompletePaidOrderLifecycle() throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        markPaymentSuccessful(orderId);

        updateStatus(
                fixture.restaurant().token(),
                orderId,
                "ACCEPTED"
        ).andExpect(status().isOk());

        assertEquals("ACCEPTED", orderStatus(orderId));
        assertEquals(1, eventCount(orderId));

        updateStatus(
                fixture.restaurant().token(),
                orderId,
                "READY"
        ).andExpect(status().isOk());

        assertEquals("READY", orderStatus(orderId));
        assertEquals(2, eventCount(orderId));
    }

    @Test
    void shouldRejectAcceptingUnpaidOrder() throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        updateStatus(
                fixture.restaurant().token(),
                orderId,
                "ACCEPTED"
        ).andExpect(status().isConflict());

        assertEquals("PLACED", orderStatus(orderId));
        assertEquals(0, eventCount(orderId));
    }

    @Test
    void shouldRejectSkippingLifecycleTransition() throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        markPaymentSuccessful(orderId);

        updateStatus(
                fixture.restaurant().token(),
                orderId,
                "READY"
        ).andExpect(status().isConflict());

        assertEquals("PLACED", orderStatus(orderId));
        assertEquals(0, eventCount(orderId));
    }

    @Test
    void shouldRejectRestaurantUpdatingAnotherRestaurantsOrder()
            throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        RestaurantActor anotherRestaurant = createRestaurant();

        updateStatus(
                anotherRestaurant.token(),
                orderId,
                "ACCEPTED"
        ).andExpect(status().isForbidden());

        assertEquals("PLACED", orderStatus(orderId));
        assertEquals(0, eventCount(orderId));
    }

    @Test
    void shouldAllowCustomerToCancelUnpaidPlacedOrder()
            throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        cancelOrder(
                fixture.customerToken(),
                orderId
        ).andExpect(status().isOk());

        assertEquals("CANCELLED", orderStatus(orderId));
        assertEquals(1, eventCount(orderId));
    }

    @Test
    void shouldRejectCancellationOfPaidOrder() throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        markPaymentSuccessful(orderId);

        cancelOrder(
                fixture.customerToken(),
                orderId
        ).andExpect(status().isConflict());

        assertEquals("PLACED", orderStatus(orderId));
        assertEquals(0, eventCount(orderId));
    }

    @Test
    void shouldRejectCustomerCancellingAnotherCustomersOrder()
            throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        String email = "other-" + UUID.randomUUID() + "@test.com";
        String phone = "9" + UUID.randomUUID()
                .toString().replace("-", "").substring(0, 9);

        String request = """
                {
                    "fullName": "Another Customer",
                    "email": "%s",
                    "phone": "%s",
                    "password": "StrongPassword123"
                }
                """.formatted(email, phone);

        MvcResult registration = mockMvc.perform(
                post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(request)
        ).andExpect(status().isCreated()).andReturn();

        String otherToken = extract(
                registration.getResponse().getContentAsString(),
                "accessToken"
        );

        cancelOrder(otherToken, orderId)
                .andExpect(status().isForbidden());

        assertEquals("PLACED", orderStatus(orderId));
        assertEquals(0, eventCount(orderId));
    }

    @Test
    void shouldRejectCustomerUsingRestaurantStatusEndpoint()
            throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        updateStatus(
                fixture.customerToken(),
                orderId,
                "ACCEPTED"
        ).andExpect(status().isForbidden());

        assertEquals("PLACED", orderStatus(orderId));
        assertEquals(0, eventCount(orderId));
    }

    @Test
    void shouldReturnNotFoundForUnknownOrder() throws Exception {
        Fixture fixture = createFixture();

        updateStatus(
                fixture.restaurant().token(),
                UUID.randomUUID().toString(),
                "ACCEPTED"
        ).andExpect(status().isNotFound());
    }

    @Test
    void shouldAllowOnlyOneConcurrentAcceptance() throws Exception {
        Fixture fixture = createFixture();
        String orderId = createOrder(fixture);

        markPaymentSuccessful(orderId);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<MvcResult> first = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }

                return updateStatus(
                        fixture.restaurant().token(),
                        orderId,
                        "ACCEPTED"
                ).andReturn();
            });

            Future<MvcResult> second = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }

                return updateStatus(
                        fixture.restaurant().token(),
                        orderId,
                        "ACCEPTED"
                ).andReturn();
            });

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            int status1 = first.get(30, TimeUnit.SECONDS)
                    .getResponse().getStatus();

            int status2 = second.get(30, TimeUnit.SECONDS)
                    .getResponse().getStatus();

            assertTrue(
                    (status1 == 200 && status2 == 409)
                            || (status1 == 409 && status2 == 200),
                    "Expected one success and one conflict, got: "
                            + status1 + ", " + status2
            );

            assertEquals("ACCEPTED", orderStatus(orderId));
            assertEquals(1, eventCount(orderId));

        } finally {
            executor.shutdownNow();
        }
    }
}

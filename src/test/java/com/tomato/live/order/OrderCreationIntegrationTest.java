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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class OrderCreationIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtService jwtService;

    private record Fixture(
            String token,
            String customerEmail,
            UUID customerUserId,
            UUID restaurantId,
            UUID menuItemId,
            UUID foreignMenuItemId
    ) {}

    private Fixture createFixture() throws Exception {

        String email = "customer-" + UUID.randomUUID() + "@test.com";
        String phone = "9" + UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 9);

        String registrationRequest = """
                {
                    "fullName": "Order Test Customer",
                    "email": "%s",
                    "phone": "%s",
                    "password": "StrongPassword123"
                }
                """.formatted(email, phone);

        MvcResult registration = mockMvc.perform(
                post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registrationRequest)
        ).andExpect(status().isCreated()).andReturn();

        String registrationBody =
                registration.getResponse().getContentAsString();

        String token = extractJsonString(registrationBody, "accessToken");
        UUID customerUserId = UUID.fromString(
                extractJsonString(registrationBody, "userId")
        );

        UUID restaurantId = createRestaurant("restaurant-" + UUID.randomUUID());
        UUID otherRestaurantId = createRestaurant(
                "restaurant-" + UUID.randomUUID()
        );

        UUID menuItemId = createMenuItem(
                restaurantId, "Test Burger", "12.50", true
        );

        UUID foreignMenuItemId = createMenuItem(
                otherRestaurantId, "Foreign Pizza", "18.00", true
        );

        return new Fixture(
                token,
                email,
                customerUserId,
                restaurantId,
                menuItemId,
                foreignMenuItemId
        );
    }

    private UUID createRestaurant(String email) {

        UUID userId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();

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
                "Test Restaurant",
                26.9124,
                75.7873,
                true
        );

        return restaurantId;
    }

    private UUID createMenuItem(
            UUID restaurantId,
            String name,
            String price,
            boolean available
    ) {
        UUID menuItemId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO menu_items
                    (id, restaurant_id, name, price, available)
                VALUES (?, ?, ?, ?, ?)
                """,
                menuItemId,
                restaurantId,
                name,
                new BigDecimal(price),
                available
        );

        return menuItemId;
    }

    private String orderRequest(
            UUID restaurantId,
            UUID menuItemId,
            int quantity
    ) {
        return """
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
    }

    private MvcResult submitOrder(
            Fixture fixture,
            String key,
            UUID menuItemId,
            int quantity
    ) throws Exception {

        return mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + fixture.token())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderRequest(
                                fixture.restaurantId(),
                                menuItemId,
                                quantity
                        ))
        ).andReturn();
    }

    private String extractJsonString(String json, String field) {

        Pattern pattern = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*\"([^\"]+)\""
        );

        Matcher matcher = pattern.matcher(json);

        if (!matcher.find()) {
            throw new AssertionError(
                    "Could not find JSON field: " + field + " in " + json
            );
        }

        return matcher.group(1);
    }

    @Test
    void shouldCreateOrderUsingDatabaseMenuPrice() throws Exception {

        Fixture fixture = createFixture();

        mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + fixture.token())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderRequest(
                                fixture.restaurantId(),
                                fixture.menuItemId(),
                                2
                        ))
        )
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.paymentStatus").value("PENDING"))
                .andExpect(jsonPath("$.total").value(25.00))
                .andExpect(jsonPath("$.items[0].itemName").value("Test Burger"))
                .andExpect(jsonPath("$.items[0].quantity").value(2))
                .andExpect(jsonPath("$.items[0].unitPrice").value(12.50))
                .andExpect(jsonPath("$.items[0].lineTotal").value(25.00));
    }

    @Test
    void shouldReturnExistingOrderForSameIdempotencyKey() throws Exception {

        Fixture fixture = createFixture();
        String key = UUID.randomUUID().toString();

        MvcResult first = submitOrder(
                fixture, key, fixture.menuItemId(), 2
        );

        MvcResult second = submitOrder(
                fixture, key, fixture.menuItemId(), 2
        );

        assertEquals(201, first.getResponse().getStatus());
        assertEquals(200, second.getResponse().getStatus());

        String firstId = extractJsonString(
                first.getResponse().getContentAsString(), "id"
        );

        String secondId = extractJsonString(
                second.getResponse().getContentAsString(), "id"
        );

        assertEquals(firstId, secondId);
    }

    @Test
    void shouldRejectSameIdempotencyKeyWithDifferentPayload()
            throws Exception {

        Fixture fixture = createFixture();
        String key = UUID.randomUUID().toString();

        submitOrder(fixture, key, fixture.menuItemId(), 1)
                .getResponse();

        MvcResult second = submitOrder(
                fixture, key, fixture.menuItemId(), 3
        );

        assertEquals(409, second.getResponse().getStatus());
    }

    @Test
    void shouldRejectUnavailableMenuItem() throws Exception {

        Fixture fixture = createFixture();

        UUID unavailableItem = createMenuItem(
                fixture.restaurantId(),
                "Unavailable Item",
                "15.00",
                false
        );

        MvcResult result = submitOrder(
                fixture,
                UUID.randomUUID().toString(),
                unavailableItem,
                1
        );

        assertEquals(409, result.getResponse().getStatus());
    }

    @Test
    void shouldRejectMenuItemFromAnotherRestaurant() throws Exception {

        Fixture fixture = createFixture();

        MvcResult result = submitOrder(
                fixture,
                UUID.randomUUID().toString(),
                fixture.foreignMenuItemId(),
                1
        );

        assertEquals(400, result.getResponse().getStatus());
    }

    @Test
    void shouldRejectOrderWithoutAuthentication() throws Exception {

        Fixture fixture = createFixture();

        mockMvc.perform(
                post("/api/orders")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderRequest(
                                fixture.restaurantId(),
                                fixture.menuItemId(),
                                1
                        ))
        ).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldRejectOrderFromRestaurantAccount() throws Exception {

        Fixture fixture = createFixture();
        String restaurantToken = jwtService.generateAccessToken(
                UUID.randomUUID(),
                "restaurant-" + UUID.randomUUID() + "@test.com",
                UserRole.RESTAURANT
        );

        mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + restaurantToken)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderRequest(
                                fixture.restaurantId(),
                                fixture.menuItemId(),
                                1
                        ))
        ).andExpect(status().isForbidden());
    }

    @Test
    void shouldRejectOrderFromRiderAccount() throws Exception {

        Fixture fixture = createFixture();
        String riderToken = jwtService.generateAccessToken(
                UUID.randomUUID(),
                "rider-" + UUID.randomUUID() + "@test.com",
                UserRole.RIDER
        );

        mockMvc.perform(
                post("/api/orders")
                        .header("Authorization", "Bearer " + riderToken)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(orderRequest(
                                fixture.restaurantId(),
                                fixture.menuItemId(),
                                1
                        ))
        ).andExpect(status().isForbidden());
    }

    @Test
    void shouldHandleConcurrentRequestsWithSameIdempotencyKey()
            throws Exception {

        Fixture fixture = createFixture();
        String key = UUID.randomUUID().toString();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<MvcResult> first = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return submitOrder(
                        fixture, key, fixture.menuItemId(), 2
                );
            });

            Future<MvcResult> second = executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Start timed out");
                }
                return submitOrder(
                        fixture, key, fixture.menuItemId(), 2
                );
            });

            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            MvcResult result1 = first.get(30, TimeUnit.SECONDS);
            MvcResult result2 = second.get(30, TimeUnit.SECONDS);

            int status1 = result1.getResponse().getStatus();
            int status2 = result2.getResponse().getStatus();

            assertTrue(
                    (status1 == 201 || status1 == 200)
                    && (status2 == 201 || status2 == 200),
                    "Unexpected statuses: " + status1 + ", " + status2
            );

            String id1 = extractJsonString(
                    result1.getResponse().getContentAsString(), "id"
            );

            String id2 = extractJsonString(
                    result2.getResponse().getContentAsString(), "id"
            );

            assertEquals(id1, id2);

            Integer orderCount = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*)
                    FROM orders
                    WHERE customer_id = (
                        SELECT id FROM customers WHERE user_id = ?
                    )
                    AND idempotency_key = ?
                    """,
                    Integer.class,
                    fixture.customerUserId(),
                    key
            );

            assertEquals(1, orderCount);

        } finally {
            executor.shutdownNow();
        }
    }
}

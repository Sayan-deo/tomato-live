package com.tomato.live.dispatch;

import com.tomato.live.dispatch.dto.OfferActionResponse;
import com.tomato.live.dispatch.scheduler.OfferExpiryScheduler;
import com.tomato.live.dispatch.service.DispatchService;
import com.tomato.live.dispatch.service.DispatchService.DispatchResult;
import com.tomato.live.dispatch.service.RiderOfferReservationService;
import com.tomato.live.dispatch.service.RiderOfferReservationService.OfferReservation;
import com.tomato.live.dispatch.service.RiderOfferReservationService.ReservationOutcome;
import com.tomato.live.dispatch.service.RiderOfferReservationService.ReservationResult;
import com.tomato.live.dispatch.service.RiderOfferService;
import com.tomato.live.rider.service.RiderGeoService;
import com.tomato.live.security.jwt.JwtService;
import com.tomato.live.user.entity.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class RiderOfferLifecycleIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private RiderOfferReservationService reservationService;

    @Autowired
    private RiderOfferService riderOfferService;

    @Autowired
    private OfferExpiryScheduler offerExpiryScheduler;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private RiderGeoService riderGeoService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Value("${riders.geo.key}")
    private String geoKey;

    private record RiderActor(UUID riderId, UUID userId, String token) {}

    @BeforeEach
    void clearGeoKey() {
        if (riderGeoService.isEnabled()) {
            redisTemplate.delete(geoKey);
        }
    }

    @Test
    void riderListsPendingOffersAndAcceptsValidPendingOffer() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());

        mockMvc.perform(
                get("/api/riders/{riderId}/offers", rider.riderId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers.length()").value(1))
                .andExpect(jsonPath("$.offers[0].offer_id").value(offer.offerId().toString()))
                .andExpect(jsonPath("$.offers[0].order_id").value(orderId.toString()));

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.capacityReleased").value(false))
                .andExpect(jsonPath("$.deliveryCreated").value(true));

        assertEquals("ACCEPTED", fetchOfferStatus(offer.offerId()));
        assertEquals(rider.riderId(), fetchAssignedRiderId(orderId));
        assertEquals(1, countDeliveriesForOrder(orderId));
        assertEquals(1, fetchRiderLoad(rider.riderId()));
    }

    @Test
    void riderAcceptsSameOfferTwiceIsIdempotentWithOneDeliveryAndNoExtraLoad() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.deliveryCreated").value(true));

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.deliveryCreated").value(false))
                .andExpect(jsonPath("$.capacityReleased").value(false));

        assertEquals(1, countDeliveriesForOrder(orderId));
        assertEquals(1, fetchRiderLoad(rider.riderId()));
    }

    @Test
    void riderRejectsPendingOfferAndReleasesCapacityOnce() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());
        assertEquals(1, fetchRiderLoad(rider.riderId()));

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/reject", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.capacityReleased").value(true))
                .andExpect(jsonPath("$.deliveryCreated").value(false));

        assertEquals("REJECTED", fetchOfferStatus(offer.offerId()));
        assertEquals(0, fetchRiderLoad(rider.riderId()));
        assertEquals(0, countDeliveriesForOrder(orderId));
    }

    @Test
    void riderRejectsSameOfferTwiceLeavesLoadUnchangedOnSecondRequest() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 1, Instant.now()); // starts with 1 existing delivery
        OfferReservation offer = reserveOffer(orderId, rider.riderId());
        assertEquals(2, fetchRiderLoad(rider.riderId()));

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/reject", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.capacityReleased").value(true));

        assertEquals(1, fetchRiderLoad(rider.riderId()));

        // Second rejection must not decrement the other active delivery's load
        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/reject", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.capacityReleased").value(false));

        assertEquals(1, fetchRiderLoad(rider.riderId()));
    }

    @Test
    void offerExpiresAndReleasesCapacityOnce() {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());
        assertEquals(1, fetchRiderLoad(rider.riderId()));

        setOfferExpiresAt(offer.offerId(), Instant.now().minusSeconds(10));

        assertTrue(riderOfferService.expire(offer.offerId()));
        assertEquals("EXPIRED", fetchOfferStatus(offer.offerId()));
        assertEquals(0, fetchRiderLoad(rider.riderId()));

        // Second direct expire call is a no-op
        assertFalse(riderOfferService.expire(offer.offerId()));
        assertEquals(0, fetchRiderLoad(rider.riderId()));
    }

    @Test
    void expirySchedulerRunningTwiceDoesNotDoubleDecrement() {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 1, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());
        assertEquals(2, fetchRiderLoad(rider.riderId()));

        // Oldest timestamp ensures deterministic selection in LIMIT 100
        setOfferExpiresAt(offer.offerId(), Instant.parse("2020-01-01T00:00:00Z"));

        offerExpiryScheduler.expirePendingOffers();
        assertEquals("EXPIRED", fetchOfferStatus(offer.offerId()));
        assertEquals(1, fetchRiderLoad(rider.riderId()));

        offerExpiryScheduler.expirePendingOffers();
        assertEquals("EXPIRED", fetchOfferStatus(offer.offerId()));
        assertEquals(1, fetchRiderLoad(rider.riderId()));
    }

    @Test
    void riderAcceptingExpiredOfferReturnsConflictAndReleasesCapacity() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());
        setOfferExpiresAt(offer.offerId(), Instant.now().minusSeconds(5));

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.capacityReleased").value(true))
                .andExpect(jsonPath("$.deliveryCreated").value(false));

        assertEquals("EXPIRED", fetchOfferStatus(offer.offerId()));
        assertEquals(0, fetchRiderLoad(rider.riderId()));
        assertEquals(0, countDeliveriesForOrder(orderId));
    }

    @Test
    void riderRejectingExpiredOfferReturnsConflictAndReleasesCapacity() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());
        setOfferExpiresAt(offer.offerId(), Instant.now().minusSeconds(5));

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/reject", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("EXPIRED"))
                .andExpect(jsonPath("$.capacityReleased").value(true));

        assertEquals("EXPIRED", fetchOfferStatus(offer.offerId()));
        assertEquals(0, fetchRiderLoad(rider.riderId()));
    }

    @Test
    void wrongRiderAttemptingAcceptanceReturnsForbidden() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor ownerRider = createRider(true, 2, 0, Instant.now());
        RiderActor otherRider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, ownerRider.riderId());

        // Other rider calls with owner's riderId path
        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", ownerRider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + otherRider.token())
        ).andExpect(status().isForbidden());

        // Other rider calls with their own riderId path against owner's offerId
        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", otherRider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + otherRider.token())
        ).andExpect(status().isForbidden());

        assertEquals("PENDING", fetchOfferStatus(offer.offerId()));
        assertEquals(1, fetchRiderLoad(ownerRider.riderId()));
        assertEquals(0, countDeliveriesForOrder(orderId));
    }

    @Test
    void customerAttemptingAcceptanceReturnsForbidden() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());

        String customerToken = jwtService.generateAccessToken(
                UUID.randomUUID(),
                "cust-" + UUID.randomUUID() + "@test.com",
                UserRole.CUSTOMER
        );

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + customerToken)
        ).andExpect(status().isForbidden());

        assertEquals("PENDING", fetchOfferStatus(offer.offerId()));
    }

    @Test
    void rejectingAlreadyAcceptedOfferReturnsConflict() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        ).andExpect(status().isOk());

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/reject", rider.riderId(), offer.offerId())
                        .header("Authorization", "Bearer " + rider.token())
        ).andExpect(status().isConflict());

        assertEquals("ACCEPTED", fetchOfferStatus(offer.offerId()));
        assertEquals(1, fetchRiderLoad(rider.riderId()));
        assertEquals(1, countDeliveriesForOrder(orderId));
    }

    @Test
    void orderAlreadyAssignedCancelsPendingOfferAndCommitsCapacityRelease() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor assignedRider = createRider(true, 2, 1, Instant.now());
        RiderActor pendingRider = createRider(true, 2, 0, Instant.now());

        OfferReservation pendingOffer = reserveOffer(orderId, pendingRider.riderId());
        assertEquals(1, fetchRiderLoad(pendingRider.riderId()));

        // Simulate order already assigned to another rider
        jdbcTemplate.update(
                "UPDATE orders SET assigned_rider_id = ? WHERE id = ?",
                assignedRider.riderId(),
                orderId
        );

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept",
                        pendingRider.riderId(), pendingOffer.offerId())
                        .header("Authorization", "Bearer " + pendingRider.token())
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.capacityReleased").value(true))
                .andExpect(jsonPath("$.deliveryCreated").value(false));

        // Cleanup MUST have committed despite HTTP 409 response
        assertEquals("CANCELLED", fetchOfferStatus(pendingOffer.offerId()));
        assertEquals(0, fetchRiderLoad(pendingRider.riderId()));
        assertEquals(0, countDeliveriesForOrder(orderId));
    }

    @Test
    void twoConcurrentAcceptanceRequestsCreateExactlyOneDelivery() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<OfferActionResponse> f1 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return riderOfferService.accept(rider.userId(), rider.riderId(), offer.offerId());
            });
            Future<OfferActionResponse> f2 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return riderOfferService.accept(rider.userId(), rider.riderId(), offer.offerId());
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            OfferActionResponse r1 = f1.get(10, TimeUnit.SECONDS);
            OfferActionResponse r2 = f2.get(10, TimeUnit.SECONDS);

            assertEquals("ACCEPTED", r1.status());
            assertEquals("ACCEPTED", r2.status());

            long deliveriesCreatedResponses =
                    (r1.deliveryCreated() ? 1 : 0) + (r2.deliveryCreated() ? 1 : 0);
            assertEquals(1, deliveriesCreatedResponses);
            assertEquals(1, countDeliveriesForOrder(orderId));
            assertEquals(1, fetchRiderLoad(rider.riderId()));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void acceptanceRacingWithExpiryProducesExactlyOneTerminalTransition() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());

        // Set deadline right at current instant so accept and expire genuinely race
        setOfferExpiresAt(offer.offerId(), Instant.now().plusMillis(5));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<String> acceptFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                try {
                    return riderOfferService.accept(
                            rider.userId(), rider.riderId(), offer.offerId()
                    ).status();
                } catch (ResponseStatusException conflict) {
                    assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
                    return "CONFLICT";
                }
            });
            Future<Boolean> expireFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return riderOfferService.expire(offer.offerId());
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            acceptFuture.get(10, TimeUnit.SECONDS);
            expireFuture.get(10, TimeUnit.SECONDS);

            String finalOfferStatus = fetchOfferStatus(offer.offerId());
            assertTrue(
                    Set.of("ACCEPTED", "EXPIRED").contains(finalOfferStatus),
                    "Expected ACCEPTED or EXPIRED, got " + finalOfferStatus
            );

            int expectedCount = "ACCEPTED".equals(finalOfferStatus) ? 1 : 0;
            assertEquals(expectedCount, countDeliveriesForOrder(orderId));
            assertEquals(expectedCount, fetchRiderLoad(rider.riderId()));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectionRacingWithExpiryReleasesCapacityExactlyOnce() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createRider(true, 2, 0, Instant.now());
        OfferReservation offer = reserveOffer(orderId, rider.riderId());
        setOfferExpiresAt(offer.offerId(), Instant.now().minusMillis(1));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<OfferActionResponse> rejectFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return riderOfferService.reject(rider.userId(), rider.riderId(), offer.offerId());
            });
            Future<Boolean> expireFuture = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return riderOfferService.expire(offer.offerId());
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            OfferActionResponse rejectResponse = rejectFuture.get(10, TimeUnit.SECONDS);
            boolean expiredByWorker = expireFuture.get(10, TimeUnit.SECONDS);

            String finalOfferStatus = fetchOfferStatus(offer.offerId());
            assertTrue(
                    Set.of("REJECTED", "EXPIRED").contains(finalOfferStatus),
                    "Expected REJECTED or EXPIRED, got " + finalOfferStatus
            );
            assertEquals(0, fetchRiderLoad(rider.riderId()));
            // Exactly one of the two transitions released capacity
            assertTrue(rejectResponse.capacityReleased() ^ expiredByWorker);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void twoRidersCompetingToAcceptSameOrderAssignsExactlyOneRider() throws Exception {
        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor riderOne = createRider(true, 2, 1, Instant.now());
        RiderActor riderTwo = createRider(true, 2, 1, Instant.now());

        UUID offerOne = insertPendingOfferDirectly(orderId, riderOne.riderId(), Instant.now().plusSeconds(30));
        UUID offerTwo = insertPendingOfferDirectly(orderId, riderTwo.riderId(), Instant.now().plusSeconds(30));

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        try {
            Future<OfferActionResponse> f1 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return riderOfferService.accept(riderOne.userId(), riderOne.riderId(), offerOne);
            });
            Future<OfferActionResponse> f2 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return riderOfferService.accept(riderTwo.userId(), riderTwo.riderId(), offerTwo);
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            OfferActionResponse r1 = f1.get(10, TimeUnit.SECONDS);
            OfferActionResponse r2 = f2.get(10, TimeUnit.SECONDS);

            assertEquals(Set.of("ACCEPTED", "CANCELLED"), Set.of(r1.status(), r2.status()));
            assertEquals(1, countDeliveriesForOrder(orderId));

            UUID assignedRider = fetchAssignedRiderId(orderId);
            assertTrue(Set.of(riderOne.riderId(), riderTwo.riderId()).contains(assignedRider));

            if (assignedRider.equals(riderOne.riderId())) {
                assertEquals(1, fetchRiderLoad(riderOne.riderId()));
                assertEquals(0, fetchRiderLoad(riderTwo.riderId()));
            } else {
                assertEquals(0, fetchRiderLoad(riderOne.riderId()));
                assertEquals(1, fetchRiderLoad(riderTwo.riderId()));
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectedRiderIsNotOfferedSameOrderAgain() throws Exception {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor rider = createOnlineGeoRider(2, 0, 26.9140, 75.7873);

        assertEquals(DispatchResult.OFFER_CREATED, dispatchService.dispatch(orderId));
        UUID offerId = findSinglePendingOfferId(orderId, rider.riderId());

        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/reject", rider.riderId(), offerId)
                        .header("Authorization", "Bearer " + rider.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.capacityReleased").value(true));

        // After-commit redispatch and any manual redispatch must not re-offer the rejected rider
        assertEquals(DispatchResult.NO_CANDIDATE_AVAILABLE, dispatchService.dispatch(orderId));
        assertEquals(1, countAllOffersForOrder(orderId));
        assertEquals(0, fetchRiderLoad(rider.riderId()));
    }

    @Test
    void rejectionTriggersPostCommitRedispatchToNextEligibleRider() throws Exception {
        assumeTrue(riderGeoService.isEnabled(), "Redis GEO disabled in this profile");

        UUID orderId = createReadyPaidOrder(26.9124, 75.7873);
        RiderActor riderA = createOnlineGeoRider(2, 0, 26.9135, 75.7873); // nearest
        RiderActor riderB = createOnlineGeoRider(2, 0, 26.9200, 75.7873); // second nearest

        assertEquals(DispatchResult.OFFER_CREATED, dispatchService.dispatch(orderId));
        UUID offerA = findSinglePendingOfferId(orderId, riderA.riderId());
        assertEquals(1, fetchRiderLoad(riderA.riderId()));
        assertEquals(0, fetchRiderLoad(riderB.riderId()));

        // Rider A rejects -> capacity released -> afterCommit dispatches to Rider B
        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/reject", riderA.riderId(), offerA)
                        .header("Authorization", "Bearer " + riderA.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.capacityReleased").value(true));

        assertEquals(0, fetchRiderLoad(riderA.riderId()));
        assertEquals(1, fetchRiderLoad(riderB.riderId()));

        UUID offerB = findSinglePendingOfferId(orderId, riderB.riderId());

        // Rider B accepts -> delivery assigned to Rider B, load stays 1
        mockMvc.perform(
                post("/api/riders/{riderId}/offers/{offerId}/accept", riderB.riderId(), offerB)
                        .header("Authorization", "Bearer " + riderB.token())
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.deliveryCreated").value(true));

        assertEquals(riderB.riderId(), fetchAssignedRiderId(orderId));
        assertEquals(1, countDeliveriesForOrder(orderId));
        assertEquals(0, fetchRiderLoad(riderA.riderId()));
        assertEquals(1, fetchRiderLoad(riderB.riderId()));
    }

    private UUID createReadyPaidOrder(double restLat, double restLon) {
        UUID customerUserId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID restaurantUserId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'CUSTOMER', TRUE)",
                customerUserId,
                "stage3-cust-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                "INSERT INTO customers (id, user_id, full_name, phone) VALUES (?, ?, 'Stage 3 Customer', '9999999999')",
                customerId,
                customerUserId
        );

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'RESTAURANT', TRUE)",
                restaurantUserId,
                "stage3-rest-" + UUID.randomUUID() + "@test.com",
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                "INSERT INTO restaurants (id, user_id, name, latitude, longitude, active) VALUES (?, ?, 'Stage 3 Rest', ?, ?, TRUE)",
                restaurantId,
                restaurantUserId,
                restLat,
                restLon
        );

        jdbcTemplate.update(
                """
                INSERT INTO orders (
                    id, customer_id, restaurant_id, status, payment_status,
                    total, idempotency_key, assigned_rider_id,
                    delivery_latitude, delivery_longitude
                )
                VALUES (?, ?, ?, 'READY', 'SUCCEEDED', ?, ?, NULL, ?, ?)
                """,
                orderId,
                customerId,
                restaurantId,
                new BigDecimal("250.00"),
                "stage3-key-" + UUID.randomUUID(),
                restLat + 0.01,
                restLon + 0.01
        );

        return orderId;
    }

    private RiderActor createRider(boolean online, int capacity, int currentLoad, Instant lastSeenAt) {
        UUID userId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        String email = "stage3-rider-" + UUID.randomUUID() + "@test.com";

        jdbcTemplate.update(
                "INSERT INTO users (id, email, password_hash, role, enabled) VALUES (?, ?, ?, 'RIDER', TRUE)",
                userId,
                email,
                "$2a$12$test.password.hash.not.used.for.authentication"
        );
        jdbcTemplate.update(
                """
                INSERT INTO riders (id, user_id, full_name, capacity, current_load, online, last_seen_at)
                VALUES (?, ?, 'Stage 3 Rider', ?, ?, ?, ?)
                """,
                riderId,
                userId,
                capacity,
                currentLoad,
                online,
                lastSeenAt != null ? Timestamp.from(lastSeenAt) : null
        );

        String token = jwtService.generateAccessToken(userId, email, UserRole.RIDER);
        return new RiderActor(riderId, userId, token);
    }

    private RiderActor createOnlineGeoRider(int capacity, int currentLoad, double lat, double lon) {
        Instant now = Instant.now();
        RiderActor rider = createRider(true, capacity, currentLoad, now);
        jdbcTemplate.update(
                "INSERT INTO rider_locations (rider_id, latitude, longitude, recorded_at) VALUES (?, ?, ?, ?)",
                rider.riderId(),
                lat,
                lon,
                Timestamp.from(now)
        );
        riderGeoService.upsertLocation(rider.riderId(), lat, lon);
        return rider;
    }

    private UUID insertPendingOfferDirectly(UUID orderId, UUID riderId, Instant expiresAt) {
        UUID offerId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO rider_offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'PENDING', ?)
                """,
                offerId,
                orderId,
                riderId,
                Timestamp.from(expiresAt)
        );
        return offerId;
    }

    private void setOfferExpiresAt(UUID offerId, Instant expiresAt) {
        jdbcTemplate.update(
                "UPDATE rider_offers SET expires_at = ? WHERE id = ?",
                Timestamp.from(expiresAt),
                offerId
        );
    }

    private UUID findSinglePendingOfferId(UUID orderId, UUID riderId) {
        List<UUID> ids = jdbcTemplate.query(
                "SELECT id FROM rider_offers WHERE order_id = ? AND rider_id = ? AND status = 'PENDING'",
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                orderId,
                riderId
        );
        assertEquals(1, ids.size(), "Expected 1 PENDING offer for order " + orderId + " and rider " + riderId);
        return ids.get(0);
    }

    private String fetchOfferStatus(UUID offerId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM rider_offers WHERE id = ?",
                String.class,
                offerId
        );
    }

    private UUID fetchAssignedRiderId(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT assigned_rider_id FROM orders WHERE id = ?",
                UUID.class,
                orderId
        );
    }

    private int fetchRiderLoad(UUID riderId) {
        Integer load = jdbcTemplate.queryForObject(
                "SELECT current_load FROM riders WHERE id = ?",
                Integer.class,
                riderId
        );
        return load != null ? load : -1;
    }

    private int countDeliveriesForOrder(UUID orderId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM deliveries WHERE order_id = ?",
                Integer.class,
                orderId
        );
        return count != null ? count : -1;
    }

    private OfferReservation reserveOffer(UUID orderId, UUID riderId) {
        ReservationResult result = reservationService.reserve(orderId, riderId);
        assertEquals(ReservationOutcome.RESERVED, result.outcome());
        return result.reservation();
    }

    private int countAllOffersForOrder(UUID orderId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM rider_offers WHERE order_id = ?",
                Integer.class,
                orderId
        );
        return count != null ? count : -1;
    }
}

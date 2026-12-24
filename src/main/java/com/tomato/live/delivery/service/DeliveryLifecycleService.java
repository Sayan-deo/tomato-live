package com.tomato.live.delivery.service;

import com.tomato.live.delivery.dto.DeliveryActionResponse;
import com.tomato.live.tracking.service.TrackingEventPublisher;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class DeliveryLifecycleService {

    private final JdbcTemplate jdbcTemplate;
    private final TrackingEventPublisher trackingEventPublisher;

    public DeliveryLifecycleService(
            JdbcTemplate jdbcTemplate,
            TrackingEventPublisher trackingEventPublisher
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.trackingEventPublisher = trackingEventPublisher;
    }

    @Transactional(readOnly = true)
    public List<DeliveryActionResponse> listDeliveries(UUID riderUserId, UUID riderId) {
        Boolean owned = jdbcTemplate.queryForObject(
                """
                SELECT EXISTS (
                    SELECT 1
                      FROM riders
                     WHERE id = ?
                       AND user_id = ?
                )
                """,
                Boolean.class,
                riderId,
                riderUserId
        );
        if (!Boolean.TRUE.equals(owned)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "You do not own this rider account");
        }

        return jdbcTemplate.query(
                """
                SELECT d.id, d.order_id, d.rider_id, d.status AS delivery_status,
                       o.status AS order_status, d.assigned_at, d.picked_up_at, d.delivered_at
                  FROM deliveries d
                  JOIN orders o ON o.id = d.order_id
                 WHERE d.rider_id = ?
                 ORDER BY d.assigned_at DESC
                """,
                (rs, rowNum) -> {
                    Timestamp delivered = rs.getTimestamp("delivered_at");
                    Timestamp pickedUp = rs.getTimestamp("picked_up_at");
                    Timestamp assigned = rs.getTimestamp("assigned_at");
                    Timestamp actionTs = delivered != null ? delivered
                            : (pickedUp != null ? pickedUp : assigned);
                    return new DeliveryActionResponse(
                            rs.getObject("id", UUID.class),
                            rs.getObject("order_id", UUID.class),
                            rs.getObject("rider_id", UUID.class),
                            rs.getString("delivery_status"),
                            rs.getString("order_status"),
                            actionTs == null ? null : actionTs.toInstant(),
                            false
                    );
                },
                riderId
        );
    }

    @Transactional
    public DeliveryActionResponse pickup(UUID riderUserId,
                                         UUID riderId,
                                         UUID deliveryId) {

        UUID orderId = lockOrderForDelivery(deliveryId);

        lockAndVerifyRider(riderUserId, riderId);

        DeliveryRow delivery = lockDelivery(deliveryId);

        if (!delivery.riderId().equals(riderId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Delivery belongs to another rider");
        }

        if ("PICKED_UP".equals(delivery.status())) {
            return response(delivery, "PICKED_UP", false);
        }

        if (!"ASSIGNED".equals(delivery.status())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Delivery cannot be picked up from status " + delivery.status());
        }

        String orderStatus = getOrderStatus(orderId);

        if (!"READY".equals(orderStatus)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Order must be READY before pickup");
        }

        Instant now = Instant.now();

        int deliveryUpdated = jdbcTemplate.update("""
                UPDATE deliveries
                   SET status = 'PICKED_UP',
                       picked_up_at = ?
                 WHERE id = ?
                   AND status = 'ASSIGNED'
                """, Timestamp.from(now), deliveryId);

        if (deliveryUpdated != 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Delivery pickup could not be completed");
        }

        int orderUpdated = jdbcTemplate.update("""
                UPDATE orders
                   SET status = 'PICKED_UP',
                       updated_at = ?
                 WHERE id = ?
                   AND status = 'READY'
                   AND assigned_rider_id = ?
                """, Timestamp.from(now), orderId, riderId);

        if (orderUpdated != 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Order pickup transition failed");
        }

        recordOrderEvent(orderId, "ORDER_PICKED_UP",
                "Rider picked up the order");
        trackingEventPublisher.publishOrderUpdateAfterCommit(orderId);

        return new DeliveryActionResponse(
                deliveryId, orderId, riderId,
                "PICKED_UP", "PICKED_UP", now, false
        );
    }

    @Transactional
    public DeliveryActionResponse complete(UUID riderUserId,
                                           UUID riderId,
                                           UUID deliveryId) {

        UUID orderId = lockOrderForDelivery(deliveryId);

        lockAndVerifyRider(riderUserId, riderId);

        DeliveryRow delivery = lockDelivery(deliveryId);

        if (!delivery.riderId().equals(riderId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "Delivery belongs to another rider");
        }

        // Idempotency: a previously completed delivery must never
        // decrement rider capacity again.
        if ("DELIVERED".equals(delivery.status())) {
            return response(delivery, "DELIVERED", false);
        }

        if (!"PICKED_UP".equals(delivery.status())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Delivery must be PICKED_UP before completion");
        }

        String orderStatus = getOrderStatus(orderId);

        if (!"PICKED_UP".equals(orderStatus)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Order must be PICKED_UP before completion");
        }

        Instant now = Instant.now();

        int deliveryUpdated = jdbcTemplate.update("""
                UPDATE deliveries
                   SET status = 'DELIVERED',
                       delivered_at = ?
                 WHERE id = ?
                   AND status = 'PICKED_UP'
                """, Timestamp.from(now), deliveryId);

        if (deliveryUpdated != 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Delivery completion failed");
        }

        int orderUpdated = jdbcTemplate.update("""
                UPDATE orders
                   SET status = 'DELIVERED',
                       updated_at = ?
                 WHERE id = ?
                   AND status = 'PICKED_UP'
                   AND assigned_rider_id = ?
                """, Timestamp.from(now), orderId, riderId);

        if (orderUpdated != 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Order completion transition failed");
        }

        // The rider row is already locked. The guarded update ensures
        // capacity cannot become negative.
        int capacityUpdated = jdbcTemplate.update("""
                UPDATE riders
                   SET current_load = current_load - 1
                 WHERE id = ?
                   AND current_load > 0
                """, riderId);

        if (capacityUpdated != 1) {
            throw new IllegalStateException(
                    "Rider capacity could not be released; investigate data integrity");
        }

        recordOrderEvent(orderId, "ORDER_DELIVERED",
                "Order successfully delivered");
        trackingEventPublisher.publishOrderUpdateAfterCommit(orderId);

        return new DeliveryActionResponse(
                deliveryId, orderId, riderId,
                "DELIVERED", "DELIVERED", now, true
        );
    }

    private UUID lockOrderForDelivery(UUID deliveryId) {
        UUID orderId;

        try {
            orderId = jdbcTemplate.queryForObject(
                    "SELECT order_id FROM deliveries WHERE id = ?",
                    UUID.class,
                    deliveryId
            );
        } catch (EmptyResultDataAccessException ex) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Delivery not found");
        }

        try {
            return jdbcTemplate.queryForObject(
                    "SELECT id FROM orders WHERE id = ? FOR UPDATE",
                    UUID.class,
                    orderId
            );
        } catch (EmptyResultDataAccessException ex) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Order not found");
        }
    }

    private void lockAndVerifyRider(UUID riderUserId, UUID riderId) {
        UUID actualUserId = jdbcTemplate.query("""
                SELECT user_id
                  FROM riders
                 WHERE id = ?
                 FOR UPDATE
                """,
                rs -> {
                    if (!rs.next()) {
                        throw new ResponseStatusException(
                                HttpStatus.NOT_FOUND, "Rider not found");
                    }
                    return rs.getObject("user_id", UUID.class);
                }, riderId);

        if (!actualUserId.equals(riderUserId)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN, "You do not own this rider account");
        }
    }

    private DeliveryRow lockDelivery(UUID deliveryId) {
        return jdbcTemplate.query("""
                SELECT id, order_id, rider_id, status, picked_up_at, delivered_at
                  FROM deliveries
                 WHERE id = ?
                 FOR UPDATE
                """,
                rs -> {
                    if (!rs.next()) {
                        throw new ResponseStatusException(
                                HttpStatus.NOT_FOUND, "Delivery not found");
                    }

                    Timestamp pickedUp = rs.getTimestamp("picked_up_at");
                    Timestamp delivered = rs.getTimestamp("delivered_at");

                    return new DeliveryRow(
                            rs.getObject("id", UUID.class),
                            rs.getObject("order_id", UUID.class),
                            rs.getObject("rider_id", UUID.class),
                            rs.getString("status"),
                            pickedUp == null ? null : pickedUp.toInstant(),
                            delivered == null ? null : delivered.toInstant()
                    );
                }, deliveryId);
    }

    private String getOrderStatus(UUID orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM orders WHERE id = ?",
                String.class, orderId);
    }

    private void recordOrderEvent(UUID orderId,
                                  String eventType,
                                  String description) {
        jdbcTemplate.update("""
                INSERT INTO order_events
                    (id, order_id, event_type, description, created_at)
                VALUES (?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                orderId,
                eventType,
                description,
                Timestamp.from(Instant.now()));
    }

    private DeliveryActionResponse response(DeliveryRow delivery,
                                            String orderStatus,
                                            boolean capacityReleased) {
        Instant actionAt = "DELIVERED".equals(delivery.status())
                ? delivery.deliveredAt()
                : delivery.pickedUpAt();

        return new DeliveryActionResponse(
                delivery.id(),
                delivery.orderId(),
                delivery.riderId(),
                delivery.status(),
                orderStatus,
                actionAt,
                capacityReleased
        );
    }

    private record DeliveryRow(
            UUID id,
            UUID orderId,
            UUID riderId,
            String status,
            Instant pickedUpAt,
            Instant deliveredAt
    ) {}
}

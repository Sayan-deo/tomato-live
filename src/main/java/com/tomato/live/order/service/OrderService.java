package com.tomato.live.order.service;

import com.tomato.live.customer.repository.CustomerRepository;
import com.tomato.live.order.dto.CreateOrderRequest;
import com.tomato.live.order.dto.OrderResponse;
import com.tomato.live.order.entity.Order;
import com.tomato.live.order.repository.OrderRepository;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderCreationWriter writer;
    private final CustomerRepository customerRepository;
    private final JdbcTemplate jdbcTemplate;

    public OrderService(
            OrderRepository orderRepository,
            OrderCreationWriter writer,
            CustomerRepository customerRepository,
            JdbcTemplate jdbcTemplate
    ) {
        this.orderRepository = orderRepository;
        this.writer = writer;
        this.customerRepository = customerRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(
            UUID requesterUserId,
            Collection<String> roles,
            UUID orderId
    ) {
        Order order = orderRepository.findDetailedById(orderId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Order not found"
                ));

        boolean isAdmin = roles != null && roles.contains("ROLE_ADMIN");
        boolean isCustomerOwner = order.getCustomer().getUser().getId().equals(requesterUserId);
        boolean isRestaurantOwner = order.getRestaurant().getUser().getId().equals(requesterUserId);
        boolean isAssignedRider = false;

        if (!isAdmin && !isCustomerOwner && !isRestaurantOwner && order.getAssignedRiderId() != null) {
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
                    order.getAssignedRiderId(),
                    requesterUserId
            );
            isAssignedRider = Boolean.TRUE.equals(owned);
        }

        if (!isAdmin && !isCustomerOwner && !isRestaurantOwner && !isAssignedRider) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You are not authorized to view this order"
            );
        }

        return OrderResponse.from(order);
    }

    public record ItemInput(UUID menuItemId, int quantity) {
    }

    public record CreationResult(OrderResponse order, boolean created) {
    }

    public CreationResult createOrder(
            UUID customerUserId,
            String idempotencyKey,
            CreateOrderRequest request
    ) {
        validateIdempotencyKey(idempotencyKey);

        UUID customerId = customerRepository.findByUserId(customerUserId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "Customer profile not found"
                )).getId();

        List<ItemInput> items = request.items().stream()
                .map(item -> new ItemInput(
                        item.menuItemId(),
                        item.quantity()
                ))
                .sorted(Comparator.comparing(ItemInput::menuItemId))
                .toList();

        if (items.stream()
                .map(ItemInput::menuItemId)
                .distinct()
                .count() != items.size()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Duplicate menu item IDs are not allowed"
            );
        }

        String requestHash = calculateRequestHash(
                request.restaurantId(),
                request.deliveryLatitude(),
                request.deliveryLongitude(),
                items
        );

        // Fast path: same customer + key already exists.
        var existing = orderRepository
                .findByCustomer_IdAndIdempotencyKey(
                        customerId,
                        idempotencyKey
                );

        if (existing.isPresent()) {
            return replayOrReject(existing.get(), requestHash);
        }

        UUID orderId;

        try {
            orderId = writer.create(
                    customerUserId,
                    request.restaurantId(),
                    idempotencyKey,
                    requestHash,
                    request.deliveryLatitude(),
                    request.deliveryLongitude(),
                    items
            );
        } catch (DataIntegrityViolationException exception) {
            // Another concurrent request may have inserted this key.
            var concurrentOrder = orderRepository
                    .findByCustomer_IdAndIdempotencyKey(
                            customerId,
                            idempotencyKey
                    );

            if (concurrentOrder.isEmpty()) {
                throw exception;
            }

            return replayOrReject(concurrentOrder.get(), requestHash);
        }

        Order savedOrder = orderRepository.findWithItemsById(orderId)
                .orElseThrow(() -> new IllegalStateException(
                        "Created order could not be reloaded"
                ));

        return new CreationResult(OrderResponse.from(savedOrder), true);
    }

    private CreationResult replayOrReject(
            Order existing,
            String requestHash
    ) {
        if (existing.getRequestHash() == null
                || !MessageDigest.isEqual(
                        existing.getRequestHash()
                                .getBytes(StandardCharsets.US_ASCII),
                        requestHash.getBytes(StandardCharsets.US_ASCII)
                )) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Idempotency key was already used with a different request"
            );
        }

        Order loaded = orderRepository.findWithItemsById(existing.getId())
                .orElseThrow(() -> new IllegalStateException(
                        "Existing order could not be reloaded"
                ));

        return new CreationResult(OrderResponse.from(loaded), false);
    }

    private void validateIdempotencyKey(String key) {
        if (key == null || key.isBlank() || key.length() > 255) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "A valid Idempotency-Key header is required"
            );
        }
    }

    private String calculateRequestHash(
            UUID restaurantId,
            Double latitude,
            Double longitude,
            List<ItemInput> items
    ) {
        StringBuilder canonical = new StringBuilder();

        canonical.append(restaurantId).append('|')
                .append(Double.toString(latitude)).append('|')
                .append(Double.toString(longitude));

        for (ItemInput item : items) {
            canonical.append('|')
                    .append(item.menuItemId())
                    .append(':')
                    .append(item.quantity());
        }

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(
                    digest.digest(
                            canonical.toString()
                                    .getBytes(StandardCharsets.UTF_8)
                    )
            );
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(
                    "SHA-256 is unavailable", exception
            );
        }
    }
}

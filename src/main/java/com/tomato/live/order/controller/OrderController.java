package com.tomato.live.order.controller;

import com.tomato.live.order.dto.CreateOrderRequest;
import com.tomato.live.order.dto.OrderLifecycleResponse;
import com.tomato.live.order.dto.OrderResponse;
import com.tomato.live.order.dto.UpdateOrderStatusRequest;
import com.tomato.live.order.service.OrderLifecycleService;
import com.tomato.live.order.service.OrderService;

import jakarta.validation.Valid;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@ConditionalOnProperty(name = "tomato.api.enabled", havingValue = "true", matchIfMissing = true)
public class OrderController {

    private final OrderService orderService;
    private final OrderLifecycleService orderLifecycleService;

    public OrderController(
            OrderService orderService,
            OrderLifecycleService orderLifecycleService
    ) {
        this.orderService = orderService;
        this.orderLifecycleService = orderLifecycleService;
    }

    @PostMapping
    @PreAuthorize("hasRole('CUSTOMER')")
    public ResponseEntity<OrderResponse> createOrder(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = "Idempotency-Key", required = false)
            String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request
    ) {
        UUID userId = UUID.fromString(jwt.getSubject());

        OrderService.CreationResult result =
                orderService.createOrder(
                        userId,
                        idempotencyKey,
                        request
                );

        return ResponseEntity
                .status(result.created()
                        ? HttpStatus.CREATED
                        : HttpStatus.OK)
                .body(result.order());
    }

    @GetMapping("/{orderId}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<OrderResponse> getOrder(
            @AuthenticationPrincipal Jwt jwt,
            Authentication authentication,
            @PathVariable UUID orderId
    ) {
        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .toList();

        OrderResponse response = orderService.getOrder(
                UUID.fromString(jwt.getSubject()),
                roles,
                orderId
        );

        return ResponseEntity.ok(response);
    }

    @RequestMapping(
            value = "/{orderId}/status",
            method = {RequestMethod.PATCH, RequestMethod.POST}
    )
    @PreAuthorize("hasRole('RESTAURANT')")
    public ResponseEntity<OrderLifecycleResponse> updateStatus(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID orderId,
            @Valid @RequestBody UpdateOrderStatusRequest request
    ) {
        OrderLifecycleResponse response =
                orderLifecycleService.updateRestaurantStatus(
                        UUID.fromString(jwt.getSubject()),
                        orderId,
                        request.status()
                );

        return ResponseEntity.ok(response);
    }

    @PostMapping("/{orderId}/cancel")
    @PreAuthorize("hasRole('CUSTOMER')")
    public ResponseEntity<OrderLifecycleResponse> cancelOrder(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID orderId
    ) {
        OrderLifecycleResponse response =
                orderLifecycleService.cancelCustomerOrder(
                        UUID.fromString(jwt.getSubject()),
                        orderId
                );

        return ResponseEntity.ok(response);
    }
}

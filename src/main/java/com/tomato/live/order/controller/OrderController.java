package com.tomato.live.order.controller;

import com.tomato.live.order.dto.CreateOrderRequest;
import com.tomato.live.order.dto.OrderResponse;
import com.tomato.live.order.service.OrderService;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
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
}

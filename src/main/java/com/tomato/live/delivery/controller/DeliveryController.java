package com.tomato.live.delivery.controller;

import com.tomato.live.delivery.dto.DeliveryActionResponse;
import com.tomato.live.delivery.service.DeliveryLifecycleService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders/{riderId}/deliveries")
@PreAuthorize("hasRole('RIDER')")
@ConditionalOnProperty(name = "tomato.api.enabled", havingValue = "true", matchIfMissing = true)
public class DeliveryController {

    private final DeliveryLifecycleService deliveryLifecycleService;

    public DeliveryController(DeliveryLifecycleService deliveryLifecycleService) {
        this.deliveryLifecycleService = deliveryLifecycleService;
    }

    @GetMapping
    public ResponseEntity<List<DeliveryActionResponse>> listDeliveries(
            @PathVariable UUID riderId,
            @AuthenticationPrincipal Jwt jwt) {

        return ResponseEntity.ok(
                deliveryLifecycleService.listDeliveries(
                        UUID.fromString(jwt.getSubject()), riderId));
    }

    @PostMapping("/{deliveryId}/pickup")
    public ResponseEntity<DeliveryActionResponse> pickup(
            @PathVariable UUID riderId,
            @PathVariable UUID deliveryId,
            @AuthenticationPrincipal Jwt jwt) {

        return ResponseEntity.ok(
                deliveryLifecycleService.pickup(
                        UUID.fromString(jwt.getSubject()), riderId, deliveryId));
    }

    @PostMapping("/{deliveryId}/complete")
    public ResponseEntity<DeliveryActionResponse> complete(
            @PathVariable UUID riderId,
            @PathVariable UUID deliveryId,
            @AuthenticationPrincipal Jwt jwt) {

        return ResponseEntity.ok(
                deliveryLifecycleService.complete(
                        UUID.fromString(jwt.getSubject()), riderId, deliveryId));
    }
}

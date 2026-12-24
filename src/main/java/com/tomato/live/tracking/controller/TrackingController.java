package com.tomato.live.tracking.controller;

import com.tomato.live.tracking.dto.TrackingUpdate;
import com.tomato.live.tracking.service.TrackingEmitterRegistry;
import com.tomato.live.tracking.service.TrackingService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@ConditionalOnProperty(name = "tomato.api.enabled", havingValue = "true", matchIfMissing = true)
public class TrackingController {

    private final TrackingService trackingService;
    private final TrackingEmitterRegistry registry;

    public TrackingController(
            TrackingService trackingService,
            TrackingEmitterRegistry registry) {
        this.trackingService = trackingService;
        this.registry = registry;
    }

    @GetMapping(
            value = "/{orderId}/track",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("hasRole('CUSTOMER')")
    public SseEmitter trackOrder(
            @PathVariable UUID orderId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletResponse response) {

        UUID customerUserId = UUID.fromString(jwt.getSubject());

        trackingService.assertCustomerOwnsOrder(
                customerUserId, orderId);

        // Disable reverse-proxy / CDN buffering so SSE events flush immediately.
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");

        SseEmitter emitter = registry.subscribe(orderId);

        // Always emit the authoritative latest snapshot on connect or reconnect
        // (including EventSource reconnects carrying Last-Event-ID).
        TrackingUpdate initial =
                trackingService.getSnapshot(orderId);

        registry.sendInitial(orderId, emitter, initial);

        if ("DELIVERED".equals(initial.orderStatus())
                || "CANCELLED".equals(initial.orderStatus())) {
            registry.complete(orderId);
        }

        return emitter;
    }
}

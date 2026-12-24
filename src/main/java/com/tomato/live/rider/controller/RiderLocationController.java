package com.tomato.live.rider.controller;

import com.tomato.live.rider.dto.NearbyRiderResponse;
import com.tomato.live.rider.dto.RiderAvailabilityRequest;
import com.tomato.live.rider.dto.RiderAvailabilityResponse;
import com.tomato.live.rider.dto.RiderLocationRequest;
import com.tomato.live.rider.dto.RiderLocationResponse;
import com.tomato.live.rider.service.RiderAvailabilityService;
import com.tomato.live.rider.service.RiderLocationService;

import jakarta.validation.Valid;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@ConditionalOnProperty(name = "tomato.api.enabled", havingValue = "true", matchIfMissing = true)
public class RiderLocationController {

    private final RiderLocationService riderLocationService;
    private final RiderAvailabilityService riderAvailabilityService;

    public RiderLocationController(
            RiderLocationService riderLocationService,
            RiderAvailabilityService riderAvailabilityService
    ) {
        this.riderLocationService = riderLocationService;
        this.riderAvailabilityService = riderAvailabilityService;
    }

    @PostMapping("/{riderId}/location")
    @PreAuthorize("hasRole('RIDER')")
    public ResponseEntity<RiderLocationResponse> updateLocation(
            @PathVariable UUID riderId,
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody RiderLocationRequest request
    ) {
        UUID authenticatedUserId =
                UUID.fromString(jwt.getSubject());

        RiderLocationResponse response =
                riderLocationService.updateLocation(
                        authenticatedUserId,
                        riderId,
                        request
                );

        return ResponseEntity.ok(response);
    }

    @PatchMapping("/{riderId}/availability")
    @PreAuthorize("hasRole('RIDER')")
    public ResponseEntity<RiderAvailabilityResponse> updateAvailability(
            @PathVariable UUID riderId,
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody RiderAvailabilityRequest request
    ) {
        UUID authenticatedUserId =
                UUID.fromString(jwt.getSubject());

        RiderAvailabilityResponse response =
                riderAvailabilityService.setAvailability(
                        authenticatedUserId,
                        riderId,
                        request.online()
                );

        return ResponseEntity.ok(response);
    }

    @GetMapping("/nearby")
    @PreAuthorize("hasAnyRole('ADMIN', 'RESTAURANT')")
    public ResponseEntity<List<NearbyRiderResponse>> findNearbyRiders(
            @RequestParam double latitude,
            @RequestParam double longitude,
            @RequestParam(required = false) Double radiusKm,
            @RequestParam(required = false) Integer limit
    ) {
        return ResponseEntity.ok(
                riderAvailabilityService.findAvailableNearbyRiders(
                        latitude, longitude, radiusKm, limit
                )
        );
    }
}

package com.tomato.live.dispatch.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.dispatch.dto.OfferActionResponse;
import com.tomato.live.dispatch.service.RiderOfferService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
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
@RequestMapping("/api/riders/{riderId}/offers")
@PreAuthorize("hasRole('RIDER')")
@ConditionalOnProperty(name = "tomato.api.enabled", havingValue = "true", matchIfMissing = true)
public class RiderOfferController {

    private final RiderOfferService riderOfferService;

    public RiderOfferController(
            RiderOfferService riderOfferService
    ) {
        this.riderOfferService = riderOfferService;
    }

    public record RiderOfferSummary(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId
    ) {}

    public record RiderOffersResponse(
            List<RiderOfferSummary> offers
    ) {}

    @GetMapping
    public RiderOffersResponse getPendingOffers(
            @PathVariable UUID riderId,
            @AuthenticationPrincipal Jwt jwt
    ) {
        UUID userId = UUID.fromString(jwt.getSubject());

        List<RiderOfferSummary> offers =
                riderOfferService.getPendingOffers(userId, riderId)
                        .stream()
                        .map(offer -> new RiderOfferSummary(
                                offer.offerId(),
                                offer.orderId()
                        ))
                        .toList();

        return new RiderOffersResponse(offers);
    }

    @PostMapping("/{offerId}/accept")
    public ResponseEntity<OfferActionResponse> accept(
            @PathVariable UUID riderId,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal Jwt jwt
    ) {
        UUID userId = UUID.fromString(jwt.getSubject());

        OfferActionResponse result =
                riderOfferService.accept(userId, riderId, offerId);

        if ("EXPIRED".equals(result.status())
                || "CANCELLED".equals(result.status())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(result);
        }

        return ResponseEntity.ok(result);
    }

    @PostMapping("/{offerId}/reject")
    public ResponseEntity<OfferActionResponse> reject(
            @PathVariable UUID riderId,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal Jwt jwt
    ) {
        UUID userId = UUID.fromString(jwt.getSubject());

        OfferActionResponse result =
                riderOfferService.reject(userId, riderId, offerId);

        if ("EXPIRED".equals(result.status())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(result);
        }

        return ResponseEntity.ok(result);
    }
}

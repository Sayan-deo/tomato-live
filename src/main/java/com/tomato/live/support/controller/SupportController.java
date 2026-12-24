package com.tomato.live.support.controller;

import com.tomato.live.support.dto.SupportAskRequest;
import com.tomato.live.support.dto.SupportAskResponse;
import com.tomato.live.support.service.SupportService;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/support")
@ConditionalOnProperty(name = "tomato.api.enabled", havingValue = "true", matchIfMissing = true)
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @PreAuthorize("hasRole('CUSTOMER')")
    public ResponseEntity<SupportAskResponse> ask(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody SupportAskRequest request
    ) {
        UUID customerUserId = UUID.fromString(jwt.getSubject());

        SupportAskResponse response = supportService.ask(
                customerUserId,
                request.orderId(),
                request.question().trim()
        );

        return ResponseEntity.ok(response);
    }
}

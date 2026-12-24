package com.tomato.live.web.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@ConditionalOnProperty(name = "tomato.api.enabled", havingValue = "true", matchIfMissing = true)
public class RootController {

    private final String version;

    public RootController(
            @Value("${spring.application.version:0.0.1-SNAPSHOT}") String version
    ) {
        this.version = version;
    }

    @GetMapping(value = "/", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> root() {
        Map<String, String> response = new LinkedHashMap<>();
        response.put("application", "Tomato Live");
        response.put("description", "Real-time food ordering and delivery dispatch platform");
        response.put("status", "UP");
        response.put("version", version);
        response.put("health", "/actuator/health");
        response.put("authentication", "/api/auth");
        return response;
    }
}

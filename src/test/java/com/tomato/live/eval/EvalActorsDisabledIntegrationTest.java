package com.tomato.live.eval;

import com.tomato.live.security.jwt.JwtService;
import com.tomato.live.user.entity.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class EvalActorsDisabledIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    private static final String VALID_BODY = """
            {
                "riders": 2,
                "restaurants": 1,
                "customers": 1,
                "near": {
                    "lat": 26.9124,
                    "lng": 75.7873
                },
                "rider_capacity": 2
            }
            """;

    @Test
    void evalActorsEndpointIsDisabledByDefault() throws Exception {
        // Unauthenticated -> 401 (never publicly permitted when eval.api.enabled=false)
        mockMvc.perform(
                post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY)
        ).andExpect(status().isUnauthorized());

        // Even authenticated ADMIN -> 404 (EvalController bean is not registered)
        String adminToken = jwtService.generateAccessToken(
                UUID.randomUUID(),
                "admin-eval-disabled@test.com",
                UserRole.ADMIN
        );

        mockMvc.perform(
                post("/api/eval/actors")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY)
        ).andExpect(status().isNotFound());
    }
}

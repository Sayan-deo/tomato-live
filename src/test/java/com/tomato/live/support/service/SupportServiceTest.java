package com.tomato.live.support.service;

import com.tomato.live.support.repository.OrderSupportRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SupportServiceTest {

    @Mock
    private OrderSupportRepository repository;

    @Mock
    private SupportAnswerGenerator answerGenerator;

    private SupportService supportService;

    private UUID customerId;
    private UUID orderId;

    @BeforeEach
    void setUp() {
        supportService = new SupportService(
                repository,
                answerGenerator,
                20.0,
                60
        );

        customerId = UUID.randomUUID();
        orderId = UUID.randomUUID();
    }

    @Test
    void shouldReturnAiGeneratedAnswer() {
        OrderSupportContext context = context("ACCEPTED", null);

        when(repository.findCustomerOrder(orderId, customerId))
                .thenReturn(Optional.of(context));

        when(answerGenerator.generate(
                "Where is my order?", context
        )).thenReturn("Your restaurant has accepted the order.");

        var response = supportService.ask(
                customerId,
                orderId,
                "Where is my order?"
        );

        assertThat(response.answer())
                .isEqualTo("Your restaurant has accepted the order.");
        assertThat(response.answerSource()).isEqualTo("AI");
        assertThat(response.orderStatus()).isEqualTo("ACCEPTED");
        assertThat(response.paymentStatus()).isEqualTo("SUCCEEDED");
        assertThat(response.etaMinutes()).isNull();
    }

    @Test
    void shouldFallbackWhenAiProviderFails() {
        OrderSupportContext context = context("ACCEPTED", null);

        when(repository.findCustomerOrder(orderId, customerId))
                .thenReturn(Optional.of(context));

        when(answerGenerator.generate(
                anyString(), any()
        )).thenThrow(new IllegalStateException("Provider unavailable"));

        var response = supportService.ask(
                customerId,
                orderId,
                "Where is my order?"
        );

        assertThat(response.answerSource()).isEqualTo("FALLBACK");
        assertThat(response.answer()).contains("ACCEPTED");
        assertThat(response.answer()).contains("SUCCEEDED");
    }

    @Test
    void shouldCalculateEtaOnlyForFreshPickedUpOrder() {
        Instant recentLocation = Instant.now().minusSeconds(5);

        OrderSupportContext context = new OrderSupportContext(
                orderId,
                "PICKED_UP",
                "SUCCEEDED",
                new BigDecimal("250.00"),
                Instant.now().minusSeconds(600),
                Instant.now(),
                "Test Restaurant",
                "PICKED_UP",
                "Test Rider",
                Instant.now(),
                "ORDER_PICKED_UP",
                0.0,
                0.0,
                recentLocation,
                0.0,
                0.01
        );

        when(repository.findCustomerOrder(orderId, customerId))
                .thenReturn(Optional.of(context));

        when(answerGenerator.generate(anyString(), any()))
                .thenReturn("Your rider has picked up the order.");

        var response = supportService.ask(
                customerId,
                orderId,
                "Has the rider picked it up?"
        );

        assertThat(response.etaMinutes()).isNotNull();
        assertThat(response.etaMinutes()).isGreaterThan(0);
    }

    @Test
    void shouldNotCalculateEtaFromStaleRiderLocation() {
        OrderSupportContext context = context(
                "PICKED_UP",
                Instant.now().minusSeconds(120)
        );

        when(repository.findCustomerOrder(orderId, customerId))
                .thenReturn(Optional.of(context));

        when(answerGenerator.generate(anyString(), any()))
                .thenReturn("Your rider has picked up the order.");

        var response = supportService.ask(
                customerId,
                orderId,
                "Where is my rider?"
        );

        assertThat(response.etaMinutes()).isNull();
    }

    @Test
    void shouldReturnNotFoundForOrderNotOwnedByCustomer() {
        when(repository.findCustomerOrder(orderId, customerId))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> supportService.ask(
                customerId,
                orderId,
                "Where is my order?"
        )).isInstanceOf(ResponseStatusException.class);

        verifyNoInteractions(answerGenerator);
    }

    private OrderSupportContext context(
            String status,
            Instant locationAt
    ) {
        return new OrderSupportContext(
                orderId,
                status,
                "SUCCEEDED",
                new BigDecimal("250.00"),
                Instant.now().minusSeconds(600),
                Instant.now(),
                "Test Restaurant",
                null,
                null,
                Instant.now(),
                "ORDER_ACCEPTED",
                locationAt == null ? null : 26.9124,
                locationAt == null ? null : 75.7873,
                locationAt,
                locationAt == null ? null : 26.9200,
                locationAt == null ? null : 75.7900
        );
    }
}

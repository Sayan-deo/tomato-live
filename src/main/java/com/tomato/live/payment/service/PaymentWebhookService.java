package com.tomato.live.payment.service;

import com.tomato.live.order.entity.Order;
import com.tomato.live.order.entity.OrderStatus;
import com.tomato.live.order.entity.PaymentStatus;
import com.tomato.live.order.repository.OrderRepository;
import com.tomato.live.payment.entity.Payment;
import com.tomato.live.payment.entity.PaymentEvent;
import com.tomato.live.payment.repository.PaymentEventRepository;
import com.tomato.live.payment.repository.PaymentRepository;
import jakarta.transaction.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    private final ObjectMapper objectMapper;
    private final OrderRepository orderRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final WebhookSignatureVerifier signatureVerifier;

    public PaymentWebhookService(
            ObjectMapper objectMapper,
            OrderRepository orderRepository,
            PaymentRepository paymentRepository,
            PaymentEventRepository paymentEventRepository,
            WebhookSignatureVerifier signatureVerifier
    ) {
        this.objectMapper = objectMapper;
        this.orderRepository = orderRepository;
        this.paymentRepository = paymentRepository;
        this.paymentEventRepository = paymentEventRepository;
        this.signatureVerifier = signatureVerifier;
    }

    @Transactional
    public WebhookResult process(String rawBody, String signatureHeader) {

        if (!signatureVerifier.isValid(rawBody, signatureHeader)) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Invalid or expired payment signature"
            );
        }

        JsonNode root;

        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception exception) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid webhook JSON"
            );
        }

        String eventId = requiredText(root, "id");
        String eventType = requiredText(root, "type");

        if (!"payment.succeeded".equals(eventType)) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Unsupported payment event type"
            );
        }

        JsonNode data = root.path("data");

        if (data.isMissingNode() || !data.isObject()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Missing webhook data"
            );
        }

        UUID orderId;

        try {
            orderId = UUID.fromString(requiredText(data, "order_id"));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid order_id"
            );
        }

        JsonNode amountNode = data.get("amount");

        if (amountNode == null || !amountNode.isNumber()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid payment amount"
            );
        }

        BigDecimal amount = amountNode.decimalValue();

        if (amount.signum() < 0 || amount.scale() > 2) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Payment amount must be non-negative with at most two decimal places"
            );
        }

        String providerReference = data.hasNonNull("provider_reference")
                ? data.get("provider_reference").asString()
                : eventId;

        // Fast duplicate check. The second check after locking handles
        // simultaneous deliveries for the same order.
        if (paymentEventRepository.existsById(eventId)) {
            return new WebhookResult("duplicate", orderId);
        }

        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Order not found"
                ));

        if (paymentEventRepository.existsById(eventId)) {
            return new WebhookResult("duplicate", orderId);
        }

        if (order.getStatus() == OrderStatus.CANCELLED) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Cancelled order cannot be marked paid"
            );
        }

        if (amount.compareTo(order.getTotal()) != 0) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Payment amount does not match order total"
            );
        }

        if (order.getPaymentStatus() == PaymentStatus.FAILED
                || order.getPaymentStatus() == PaymentStatus.REFUNDED) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Order payment cannot be marked successful"
            );
        }

        Payment payment = paymentRepository.findByOrder_Id(orderId)
                .orElse(null);

        if (payment == null) {
            payment = new Payment(order, amount, providerReference);
            payment = paymentRepository.saveAndFlush(payment);
        } else {
            payment.markSucceeded(providerReference);
            payment = paymentRepository.saveAndFlush(payment);
        }

        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        orderRepository.save(order);

        PaymentEvent event = new PaymentEvent(
                eventId,
                orderId,
                eventType
        );
        event.setPaymentId(payment.getId());

        paymentEventRepository.save(event);

        return new WebhookResult("processed", orderId);
    }

    private String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);

        if (value == null || !value.isString()
                || value.asString().isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Missing or invalid field: " + field
            );
        }

        return value.asString();
    }

    public record WebhookResult(String status, UUID orderId) {
    }
}

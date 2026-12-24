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

        // 1. Verify webhook authenticity.
        if (!signatureVerifier.isValid(rawBody, signatureHeader)) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Invalid or expired payment signature"
            );
        }

        // 2. Parse JSON.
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

        // 3. Parse and validate order ID.
        UUID orderId;

        try {
            orderId = UUID.fromString(requiredText(data, "order_id"));
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid order_id"
            );
        }

        // 4. Validate payment amount.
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

        // 5. Lock the order BEFORE claiming the event.
        // This preserves 404 behaviour for unknown orders.
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Order not found"
                ));

        // 6. Atomically claim the event ID.
        // Exactly one transaction can successfully insert a given ID.
        int claimed = paymentEventRepository.claimEvent(
                eventId,
                orderId,
                eventType
        );

        if (claimed == 0) {

            // The event ID already exists. Check what it belongs to.
            PaymentEvent existingEvent = paymentEventRepository.findById(eventId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Payment event conflict occurred but existing event was not found"
                    ));

            // Never acknowledge an event ID reused for another order/type.
            if (!existingEvent.getOrderId().equals(orderId)
                    || !existingEvent.getEventType().equals(eventType)) {

                throw new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "Payment event ID has already been used for a different order or event type"
                );
            }

            return new WebhookResult("duplicate", orderId);
        }

        // 7. Validate the order before changing payment state.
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

        // 8. Create or update the payment.
        Payment payment = paymentRepository.findByOrder_Id(orderId)
                .orElse(null);

        if (payment == null) {
            payment = new Payment(order, amount, providerReference);
            payment = paymentRepository.saveAndFlush(payment);
        } else {
            payment.markSucceeded(providerReference);
            payment = paymentRepository.saveAndFlush(payment);
        }

        // 9. Update order payment status.
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        orderRepository.save(order);

        // 10. Associate the claimed event with the resulting payment.
        int attached = paymentEventRepository.attachPayment(
                eventId,
                payment.getId()
        );

        if (attached != 1) {
            throw new IllegalStateException(
                    "Failed to associate payment with claimed webhook event"
            );
        }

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

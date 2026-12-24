package com.tomato.live.support.service;

import com.tomato.live.support.dto.SupportAskResponse;
import com.tomato.live.support.repository.OrderSupportRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class SupportService {

    private static final Logger log =
            LoggerFactory.getLogger(SupportService.class);

    private final OrderSupportRepository repository;
    private final SupportAnswerGenerator answerGenerator;
    private final double averageSpeedKmh;
    private final long locationMaxAgeSeconds;

    public SupportService(
            OrderSupportRepository repository,
            SupportAnswerGenerator answerGenerator,
            @Value("${support.tracking.average-speed-kmh:20}")
            double averageSpeedKmh,
            @Value("${support.tracking.location-max-age-seconds:60}")
            long locationMaxAgeSeconds
    ) {
        if (averageSpeedKmh <= 0) {
            throw new IllegalArgumentException(
                    "Average speed must be positive"
            );
        }

        this.repository = repository;
        this.answerGenerator = answerGenerator;
        this.averageSpeedKmh = averageSpeedKmh;
        this.locationMaxAgeSeconds = locationMaxAgeSeconds;
    }

    public SupportAskResponse ask(
            UUID customerUserId,
            UUID orderId,
            String question
    ) {
        OrderSupportContext context = repository
                .findCustomerOrder(orderId, customerUserId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Order not found"
                ));

        Integer etaMinutes = calculateEta(context);

        String answer;
        String source;

        try {
            answer = answerGenerator.generate(question, context);
            source = "AI";
        } catch (Exception ex) {
            // Do not log customer questions, API keys, or provider bodies.
            log.warn(
                    "AI support unavailable for order {}: {}",
                    orderId,
                    ex.getMessage()
            );

            answer = buildFallbackAnswer(context, etaMinutes);
            source = "FALLBACK";
        }

        return new SupportAskResponse(
                context.orderId(),
                answer,
                context.orderStatus(),
                context.paymentStatus(),
                context.deliveryStatus(),
                etaMinutes,
                context.updatedAt(),
                source
        );
    }

    private Integer calculateEta(OrderSupportContext context) {
        if (!"PICKED_UP".equals(context.orderStatus())
                || context.riderLatitude() == null
                || context.riderLongitude() == null
                || context.destinationLatitude() == null
                || context.destinationLongitude() == null
                || context.riderLocationAt() == null) {
            return null;
        }

        Instant now = Instant.now();

        if (context.riderLocationAt().isAfter(now)
                || Duration.between(
                        context.riderLocationAt(), now
                ).getSeconds() > locationMaxAgeSeconds) {
            return null;
        }

        double distanceKm = haversineKm(
                context.riderLatitude(),
                context.riderLongitude(),
                context.destinationLatitude(),
                context.destinationLongitude()
        );

        return (int) Math.ceil(
                distanceKm / averageSpeedKmh * 60.0
        );
    }

    private double haversineKm(
            double lat1,
            double lon1,
            double lat2,
            double lon2
    ) {
        double earthRadiusKm = 6371.0;

        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);

        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);

        return earthRadiusKm * 2 * Math.atan2(
                Math.sqrt(a),
                Math.sqrt(1 - a)
        );
    }

    private String buildFallbackAnswer(
            OrderSupportContext context,
            Integer etaMinutes
    ) {
        StringBuilder answer = new StringBuilder();

        answer.append("Here's the latest recorded information ")
                .append("for your order. ");

        answer.append("Its status is ")
                .append(context.orderStatus())
                .append(" and its payment status is ")
                .append(context.paymentStatus())
                .append(". ");

        if (context.deliveryStatus() != null) {
            answer.append("The delivery status is ")
                    .append(context.deliveryStatus())
                    .append(". ");
        }

        if (etaMinutes != null) {
            answer.append("Based on the latest available rider location, ")
                    .append("the estimated travel time is around ")
                    .append(etaMinutes)
                    .append(" minutes. This is an estimate, not a guarantee.");
        } else if ("PICKED_UP".equals(context.orderStatus())) {
            answer.append(
                    "A reliable live ETA is currently unavailable."
            );
        } else if ("DELIVERED".equals(context.orderStatus())) {
            answer.append("The order is marked as delivered.");
        } else {
            answer.append(
                    "An arrival estimate is not available yet."
            );
        }

        return answer.toString();
    }
}

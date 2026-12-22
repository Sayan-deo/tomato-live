package com.tomato.live.payment.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

@Component
public class WebhookSignatureVerifier {

    private final String secret;
    private final long toleranceSeconds;

    public WebhookSignatureVerifier(
            @Value("${payments.webhook.secret}") String secret,
            @Value("${payments.webhook.tolerance-seconds:300}")
            long toleranceSeconds
    ) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException(
                    "Payment webhook secret must be configured"
            );
        }
        if (toleranceSeconds <= 0) {
            throw new IllegalArgumentException(
                    "Webhook timestamp tolerance must be positive"
            );
        }

        this.secret = secret;
        this.toleranceSeconds = toleranceSeconds;
    }

    public boolean isValid(String rawBody, String signatureHeader) {
        if (rawBody == null || signatureHeader == null) {
            return false;
        }

        try {
            String timestamp = null;
            String suppliedSignature = null;

            for (String part : signatureHeader.split(",")) {
                String[] pair = part.trim().split("=", 2);

                if (pair.length != 2) {
                    return false;
                }

                if ("t".equals(pair[0])) {
                    timestamp = pair[1];
                } else if ("v1".equals(pair[0])) {
                    suppliedSignature = pair[1];
                }
            }

            if (timestamp == null || suppliedSignature == null) {
                return false;
            }

            long timestampSeconds = Long.parseLong(timestamp);
            long now = Instant.now().getEpochSecond();

            if (Math.abs(now - timestampSeconds) > toleranceSeconds) {
                return false;
            }

            byte[] suppliedBytes =
                    HexFormat.of().parseHex(suppliedSignature);

            String signedPayload = timestamp + "." + rawBody;

            Mac mac = Mac.getInstance("HmacSHA256");
            SecretKeySpec key = new SecretKeySpec(
                    secret.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"
            );

            mac.init(key);

            byte[] expectedBytes = mac.doFinal(
                    signedPayload.getBytes(StandardCharsets.UTF_8)
            );

            return MessageDigest.isEqual(expectedBytes, suppliedBytes);

        } catch (Exception exception) {
            return false;
        }
    }
}

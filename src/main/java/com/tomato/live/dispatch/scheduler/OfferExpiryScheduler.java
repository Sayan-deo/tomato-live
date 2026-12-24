package com.tomato.live.dispatch.scheduler;

import com.tomato.live.dispatch.service.RiderOfferService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "tomato.worker.enabled", havingValue = "true", matchIfMissing = true)
public class OfferExpiryScheduler {

    private static final Logger log =
            LoggerFactory.getLogger(OfferExpiryScheduler.class);

    private final JdbcTemplate jdbcTemplate;
    private final RiderOfferService riderOfferService;
    private final boolean enabled;

    public OfferExpiryScheduler(
            JdbcTemplate jdbcTemplate,
            RiderOfferService riderOfferService,
            @Value("${dispatch.expiry.enabled:true}")
            boolean enabled
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.riderOfferService = riderOfferService;
        this.enabled = enabled;
    }

    @Scheduled(
            fixedDelayString = "${dispatch.expiry.fixed-delay-ms:1000}"
    )
    public void scheduledExpirePendingOffers() {
        if (!enabled) {
            return;
        }
        expirePendingOffers();
    }

    public void expirePendingOffers() {

        List<UUID> expiredOfferIds = jdbcTemplate.query(
                """
                SELECT id
                FROM rider_offers
                WHERE status = 'PENDING'
                  AND expires_at <= CURRENT_TIMESTAMP
                ORDER BY expires_at ASC
                LIMIT 100
                """,
                (rs, rowNum) ->
                        rs.getObject("id", UUID.class)
        );

        for (UUID offerId : expiredOfferIds) {
            try {
                boolean expired =
                        riderOfferService.expire(offerId);

                if (expired) {
                    log.info(
                            "Expired offer {} and released reserved capacity",
                            offerId
                    );
                }

            } catch (RuntimeException exception) {
                log.error(
                        "Failed to expire offer {}",
                        offerId,
                        exception
                );
            }
        }
    }
}

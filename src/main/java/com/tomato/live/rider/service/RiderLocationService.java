package com.tomato.live.rider.service;

import com.tomato.live.rider.dto.RiderLocationRequest;
import com.tomato.live.rider.dto.RiderLocationResponse;
import com.tomato.live.tracking.service.TrackingEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class RiderLocationService {

    private static final Logger log =
            LoggerFactory.getLogger(RiderLocationService.class);

    private static final Duration MAX_FUTURE_SKEW =
            Duration.ofSeconds(30);

    private static final Duration MAX_AGE =
            Duration.ofSeconds(60);

    private final JdbcTemplate jdbcTemplate;
    private final RiderGeoService riderGeoService;
    private final TrackingEventPublisher trackingEventPublisher;

    public RiderLocationService(
            JdbcTemplate jdbcTemplate,
            RiderGeoService riderGeoService,
            TrackingEventPublisher trackingEventPublisher
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.riderGeoService = riderGeoService;
        this.trackingEventPublisher = trackingEventPublisher;
    }

    private record LockedRider(UUID id, boolean online) {
    }

    @Transactional
    public RiderLocationResponse updateLocation(
            UUID authenticatedUserId,
            UUID requestedRiderId,
            RiderLocationRequest request
    ) {

        Instant now = Instant.now();
        Instant recordedAt = request.recordedAt() != null ? request.recordedAt() : now;

        // Reject timestamps too far in the future.
        if (recordedAt.isAfter(now.plus(MAX_FUTURE_SKEW))) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Location timestamp is in the future"
            );
        }

        // Reject excessively old updates.
        if (recordedAt.isBefore(now.minus(MAX_AGE))) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Location update is too old"
            );
        }

        LockedRider lockedRider;

        // Lock the rider row to serialize concurrent updates
        // for this rider.
        try {
            lockedRider = jdbcTemplate.queryForObject(
                    """
                    SELECT id, online
                    FROM riders
                    WHERE id = ?
                      AND user_id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> new LockedRider(
                            rs.getObject("id", UUID.class),
                            rs.getBoolean("online")
                    ),
                    requestedRiderId,
                    authenticatedUserId
            );
        } catch (EmptyResultDataAccessException exception) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You are not authorized to update this rider location"
            );
        }

        UUID riderId = lockedRider.id();

        // Find the last accepted location timestamp.
        List<Instant> existingTimestamps = jdbcTemplate.query(
                """
                SELECT recorded_at
                FROM rider_locations
                WHERE rider_id = ?
                """,
                (rs, rowNum) ->
                        rs.getTimestamp("recorded_at").toInstant(),
                riderId
        );

        if (!existingTimestamps.isEmpty()) {
            Instant previousTimestamp = existingTimestamps.get(0);

            if (!recordedAt.isAfter(previousTimestamp)) {
                throw new ResponseStatusException(
                        HttpStatus.CONFLICT,
                        "A newer or equal location update already exists"
                );
            }
        }

        double latitude = request.latitude().doubleValue();
        double longitude = request.longitude().doubleValue();

        Timestamp timestamp = Timestamp.from(recordedAt);

        // Update existing location, otherwise insert a new row.
        int updated = jdbcTemplate.update(
                """
                UPDATE rider_locations
                SET latitude = ?,
                    longitude = ?,
                    recorded_at = ?
                WHERE rider_id = ?
                """,
                latitude,
                longitude,
                timestamp,
                riderId
        );

        if (updated == 0) {
            jdbcTemplate.update(
                    """
                    INSERT INTO rider_locations
                    (rider_id, latitude, longitude, recorded_at)
                    VALUES (?, ?, ?, ?)
                    """,
                    riderId,
                    latitude,
                    longitude,
                    timestamp
            );
        }

        // Update the rider heartbeat.
        jdbcTemplate.update(
                """
                UPDATE riders
                SET last_seen_at = ?
                WHERE id = ?
                """,
                Timestamp.from(now),
                riderId
        );

        // Synchronise spatial index only after PostgreSQL commits.
        boolean isOnline = lockedRider.online();
        runAfterCommit(() -> {
            if (isOnline) {
                riderGeoService.upsertLocation(riderId, latitude, longitude);
            } else {
                riderGeoService.removeRider(riderId);
            }
        });

        trackingEventPublisher.publishActiveOrdersForRiderAfterCommit(riderId);

        return new RiderLocationResponse(
                riderId,
                latitude,
                longitude,
                recordedAt
        );
    }

    private void runAfterCommit(Runnable action) {
        if (!riderGeoService.isEnabled()) {
            return;
        }
        Runnable safeAction = () -> {
            try {
                action.run();
            } catch (RuntimeException exception) {
                log.warn("Failed to synchronise rider location to Redis GEO", exception);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            safeAction.run();
                        }
                    }
            );
        } else {
            safeAction.run();
        }
    }
}

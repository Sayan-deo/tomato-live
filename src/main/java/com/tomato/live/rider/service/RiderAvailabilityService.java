package com.tomato.live.rider.service;

import com.tomato.live.rider.dto.NearbyRiderResponse;
import com.tomato.live.rider.dto.RiderAvailabilityResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class RiderAvailabilityService {

    private static final Logger log =
            LoggerFactory.getLogger(RiderAvailabilityService.class);

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final JdbcTemplate jdbcTemplate;
    private final NamedParameterJdbcTemplate namedParameterJdbcTemplate;
    private final RiderGeoService riderGeoService;
    private final double defaultRadiusKm;
    private final Duration staleAfter;

    public RiderAvailabilityService(
            JdbcTemplate jdbcTemplate,
            NamedParameterJdbcTemplate namedParameterJdbcTemplate,
            RiderGeoService riderGeoService,
            @Value("${riders.geo.default-radius-km:5.0}") double defaultRadiusKm,
            @Value("${riders.availability.stale-after-seconds:60}") long staleAfterSeconds
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.namedParameterJdbcTemplate = namedParameterJdbcTemplate;
        this.riderGeoService = riderGeoService;
        this.defaultRadiusKm = defaultRadiusKm;
        this.staleAfter = Duration.ofSeconds(staleAfterSeconds);
    }

    private record RiderState(
            UUID id,
            int capacity,
            int currentLoad,
            boolean online,
            Instant lastSeenAt
    ) {
    }

    private record StoredLocation(
            double latitude,
            double longitude,
            Instant recordedAt
    ) {
    }

    @Transactional
    public RiderAvailabilityResponse setAvailability(
            UUID authenticatedUserId,
            UUID requestedRiderId,
            boolean online
    ) {
        RiderState rider;

        try {
            rider = jdbcTemplate.queryForObject(
                    """
                    SELECT id, capacity, current_load, online, last_seen_at
                    FROM riders
                    WHERE id = ?
                      AND user_id = ?
                    FOR UPDATE
                    """,
                    (rs, rowNum) -> {
                        Timestamp ts = rs.getTimestamp("last_seen_at");
                        return new RiderState(
                                rs.getObject("id", UUID.class),
                                rs.getInt("capacity"),
                                rs.getInt("current_load"),
                                rs.getBoolean("online"),
                                ts != null ? ts.toInstant() : null
                        );
                    },
                    requestedRiderId,
                    authenticatedUserId
            );
        } catch (EmptyResultDataAccessException exception) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "You are not authorized to update this rider's availability"
            );
        }

        jdbcTemplate.update(
                """
                UPDATE riders
                SET online = ?
                WHERE id = ?
                """,
                online,
                rider.id()
        );

        Instant now = Instant.now();
        Instant cutoff = now.minus(staleAfter);

        if (online) {
            List<StoredLocation> locations = jdbcTemplate.query(
                    """
                    SELECT latitude, longitude, recorded_at
                    FROM rider_locations
                    WHERE rider_id = ?
                    """,
                    (rs, rowNum) -> new StoredLocation(
                            rs.getDouble("latitude"),
                            rs.getDouble("longitude"),
                            rs.getTimestamp("recorded_at").toInstant()
                    ),
                    rider.id()
            );

            boolean heartbeatFresh = rider.lastSeenAt() != null
                    && !rider.lastSeenAt().isBefore(cutoff);

            if (!locations.isEmpty() && heartbeatFresh) {
                StoredLocation loc = locations.get(0);
                runAfterCommit(() -> riderGeoService.upsertLocation(
                        rider.id(), loc.latitude(), loc.longitude()));
            }
        } else {
            runAfterCommit(() -> riderGeoService.removeRider(rider.id()));
        }

        return new RiderAvailabilityResponse(
                rider.id(),
                online,
                rider.capacity(),
                rider.currentLoad(),
                rider.lastSeenAt()
        );
    }

    @Transactional(readOnly = true)
    public List<NearbyRiderResponse> findAvailableNearbyRiders(
            double latitude,
            double longitude,
            Double radiusKm,
            Integer limit
    ) {
        if (latitude < -90.0 || latitude > 90.0
                || longitude < -180.0 || longitude > 180.0) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid search coordinates"
            );
        }

        double effectiveRadius = radiusKm != null ? radiusKm : defaultRadiusKm;
        if (effectiveRadius <= 0.0) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Search radius must be positive"
            );
        }

        int effectiveLimit = limit != null ? limit : DEFAULT_LIMIT;
        if (effectiveLimit <= 0 || effectiveLimit > MAX_LIMIT) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Limit must be between 1 and " + MAX_LIMIT
            );
        }

        List<RiderGeoService.GeoCandidate> candidates =
                riderGeoService.findNearbyRiders(
                        latitude, longitude, effectiveRadius, effectiveLimit
                );

        if (candidates.isEmpty()) {
            return List.of();
        }

        List<UUID> candidateIds = candidates.stream()
                .map(RiderGeoService.GeoCandidate::riderId)
                .toList();

        Map<UUID, RiderState> ridersById = new HashMap<>();

        namedParameterJdbcTemplate.query(
                """
                SELECT id, capacity, current_load, online, last_seen_at
                FROM riders
                WHERE id IN (:ids)
                """,
                new MapSqlParameterSource("ids", candidateIds),
                rs -> {
                    UUID id = rs.getObject("id", UUID.class);
                    Timestamp ts = rs.getTimestamp("last_seen_at");
                    ridersById.put(id, new RiderState(
                            id,
                            rs.getInt("capacity"),
                            rs.getInt("current_load"),
                            rs.getBoolean("online"),
                            ts != null ? ts.toInstant() : null
                    ));
                }
        );

        Instant cutoff = Instant.now().minus(staleAfter);
        List<NearbyRiderResponse> eligible = new ArrayList<>();
        List<UUID> staleOrOfflineIds = new ArrayList<>();

        for (RiderGeoService.GeoCandidate candidate : candidates) {
            RiderState state = ridersById.get(candidate.riderId());

            if (state == null
                    || !state.online()
                    || state.lastSeenAt() == null
                    || state.lastSeenAt().isBefore(cutoff)) {
                staleOrOfflineIds.add(candidate.riderId());
                continue;
            }

            if (state.currentLoad() >= state.capacity()) {
                continue;
            }

            eligible.add(new NearbyRiderResponse(
                    state.id(),
                    candidate.distanceKm(),
                    state.capacity(),
                    state.currentLoad(),
                    state.lastSeenAt()
            ));
        }

        if (!staleOrOfflineIds.isEmpty()) {
            try {
                riderGeoService.removeRiders(staleOrOfflineIds);
            } catch (RuntimeException exception) {
                log.warn("Failed to prune stale riders from Redis GEO", exception);
            }
        }

        return eligible;
    }

    @Transactional(readOnly = true)
    public int removeStaleRidersFromGeo() {
        if (!riderGeoService.isEnabled()) {
            return 0;
        }

        Instant cutoff = Instant.now().minus(staleAfter);

        List<UUID> staleIds = jdbcTemplate.query(
                """
                SELECT id
                FROM riders
                WHERE online = FALSE
                   OR last_seen_at IS NULL
                   OR last_seen_at < ?
                """,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                Timestamp.from(cutoff)
        );

        if (staleIds.isEmpty()) {
            return 0;
        }

        riderGeoService.removeRiders(staleIds);
        return staleIds.size();
    }

    private void runAfterCommit(Runnable action) {
        if (!riderGeoService.isEnabled()) {
            return;
        }
        Runnable safeAction = () -> {
            try {
                action.run();
            } catch (RuntimeException exception) {
                log.warn("Failed to synchronise rider availability to Redis GEO", exception);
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

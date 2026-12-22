package com.tomato.live.tracking.service;

import com.tomato.live.tracking.dto.TrackingUpdate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Service
public class TrackingService {

    private final JdbcTemplate jdbcTemplate;
    private final DistanceCalculator distanceCalculator;
    private final double averageSpeedKmh;

    public TrackingService(
            JdbcTemplate jdbcTemplate,
            DistanceCalculator distanceCalculator,
            @Value("${tracking.eta.average-speed-kmh:20}") double averageSpeedKmh) {

        this.jdbcTemplate = jdbcTemplate;
        this.distanceCalculator = distanceCalculator;
        this.averageSpeedKmh = averageSpeedKmh;
    }

    public void assertCustomerOwnsOrder(UUID customerUserId, UUID orderId) {
        Boolean ownsOrder = jdbcTemplate.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                      FROM orders o
                      JOIN customers c ON c.id = o.customer_id
                     WHERE o.id = ?
                       AND c.user_id = ?
                )
                """, Boolean.class, orderId, customerUserId);

        if (!Boolean.TRUE.equals(ownsOrder)) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "Order not found");
        }
    }

    public TrackingUpdate getSnapshot(UUID orderId) {
        return jdbcTemplate.query("""
                SELECT
                    o.id,
                    o.status,
                    o.assigned_rider_id,
                    o.delivery_latitude,
                    o.delivery_longitude,
                    rl.latitude AS rider_latitude,
                    rl.longitude AS rider_longitude,
                    rl.recorded_at
                FROM orders o
                LEFT JOIN rider_locations rl
                    ON rl.rider_id = o.assigned_rider_id
                WHERE o.id = ?
                """,
                rs -> {
                    if (!rs.next()) {
                        throw new ResponseStatusException(
                                HttpStatus.NOT_FOUND, "Order not found");
                    }

                    UUID riderId = rs.getObject(
                            "assigned_rider_id", UUID.class);

                    Double destinationLat = nullableDouble(
                            rs, "delivery_latitude");
                    Double destinationLng = nullableDouble(
                            rs, "delivery_longitude");

                    Double riderLat = nullableDouble(
                            rs, "rider_latitude");
                    Double riderLng = nullableDouble(
                            rs, "rider_longitude");

                    Timestamp recordedAt = rs.getTimestamp("recorded_at");
                    Instant locationTime = recordedAt == null
                            ? null : recordedAt.toInstant();

                    Double distance = null;
                    Integer eta = null;

                    boolean hasCoordinates =
                            riderLat != null && riderLng != null
                            && destinationLat != null
                            && destinationLng != null;

                    String status = rs.getString("status");

                    if (hasCoordinates
                            && !"DELIVERED".equals(status)
                            && !"CANCELLED".equals(status)) {

                        distance = distanceCalculator.haversineKm(
                                riderLat, riderLng,
                                destinationLat, destinationLng);

                        eta = distanceCalculator.estimateMinutes(
                                distance, averageSpeedKmh);
                    }

                    return new TrackingUpdate(
                            rs.getObject("id", UUID.class),
                            status,
                            riderId,
                            riderLat,
                            riderLng,
                            destinationLat,
                            destinationLng,
                            distance,
                            eta,
                            locationTime,
                            Instant.now()
                    );
                }, orderId);
    }

    private Double nullableDouble(ResultSet rs, String column)
            throws SQLException {

        Object value = rs.getObject(column);
        return value == null ? null : ((Number) value).doubleValue();
    }
}

package com.tomato.live.support.repository;

import com.tomato.live.support.service.OrderSupportContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public class OrderSupportRepository {

    private final JdbcTemplate jdbcTemplate;

    public OrderSupportRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<OrderSupportContext> findCustomerOrder(
            UUID orderId,
            UUID customerUserId
    ) {
        String sql = """
            SELECT
                o.id AS order_id,
                o.status AS order_status,
                o.payment_status,
                o.total,
                o.created_at,
                o.updated_at,
                o.delivery_latitude,
                o.delivery_longitude,
                rest.name AS restaurant_name,
                d.status AS delivery_status,
                r.full_name AS rider_name,
                rl.latitude AS rider_latitude,
                rl.longitude AS rider_longitude,
                rl.recorded_at AS rider_location_at,
                (
                    SELECT oe.event_type
                    FROM order_events oe
                    WHERE oe.order_id = o.id
                    ORDER BY oe.created_at DESC
                    LIMIT 1
                ) AS last_event_type,
                (
                    SELECT oe.created_at
                    FROM order_events oe
                    WHERE oe.order_id = o.id
                    ORDER BY oe.created_at DESC
                    LIMIT 1
                ) AS last_event_at
            FROM orders o
            JOIN customers c ON c.id = o.customer_id
            JOIN restaurants rest ON rest.id = o.restaurant_id
            LEFT JOIN riders r ON r.id = o.assigned_rider_id
            LEFT JOIN deliveries d ON d.order_id = o.id
            LEFT JOIN rider_locations rl ON rl.rider_id = r.id
            WHERE o.id = ?
              AND c.user_id = ?
            """;

        return jdbcTemplate.query(
                sql,
                (rs, rowNum) -> new OrderSupportContext(
                        rs.getObject("order_id", UUID.class),
                        rs.getString("order_status"),
                        rs.getString("payment_status"),
                        rs.getBigDecimal("total"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("updated_at")),
                        rs.getString("restaurant_name"),
                        rs.getString("delivery_status"),
                        rs.getString("rider_name"),
                        toInstant(rs.getTimestamp("last_event_at")),
                        rs.getString("last_event_type"),
                        getNullableDouble(rs, "rider_latitude"),
                        getNullableDouble(rs, "rider_longitude"),
                        toInstant(rs.getTimestamp("rider_location_at")),
                        getNullableDouble(rs, "delivery_latitude"),
                        getNullableDouble(rs, "delivery_longitude")
                ),
                orderId,
                customerUserId
        ).stream().findFirst();
    }

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static Double getNullableDouble(
            ResultSet rs,
            String column
    ) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : value;
    }
}

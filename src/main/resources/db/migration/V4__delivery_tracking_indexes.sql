CREATE INDEX IF NOT EXISTS idx_deliveries_rider_status
    ON deliveries (rider_id, status);

CREATE INDEX IF NOT EXISTS idx_order_events_order_created
    ON order_events (order_id, created_at);

CREATE INDEX IF NOT EXISTS idx_orders_assigned_rider
    ON orders (assigned_rider_id);

CREATE INDEX IF NOT EXISTS idx_rider_locations_recorded_at
    ON rider_locations (recorded_at);

CREATE TABLE menu_items (
    id UUID PRIMARY KEY,
    restaurant_id UUID NOT NULL REFERENCES restaurants(id),
    name VARCHAR(200) NOT NULL,
    price NUMERIC(12,2) NOT NULL,
    available BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT chk_menu_item_price CHECK (price >= 0)
);

CREATE INDEX idx_menu_items_restaurant
    ON menu_items(restaurant_id, available);

ALTER TABLE orders
    ADD COLUMN request_hash VARCHAR(64);

CREATE INDEX idx_orders_idempotency
    ON orders(customer_id, idempotency_key);

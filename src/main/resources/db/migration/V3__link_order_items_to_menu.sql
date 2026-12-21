-- Preserve the historical item name and price snapshots.
-- The FK is nullable so historical orders remain valid.
-- If a menu item is deleted, its historical order reference becomes NULL.

ALTER TABLE order_items
ADD COLUMN menu_item_id UUID;

ALTER TABLE order_items
ADD CONSTRAINT fk_order_items_menu_item
FOREIGN KEY (menu_item_id)
REFERENCES menu_items(id)
ON DELETE SET NULL;

CREATE INDEX idx_order_items_menu_item
ON order_items(menu_item_id);

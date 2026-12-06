-- 刪除主檔時只解除關聯，訂單明細的名稱、代碼、單位和數量照原值留存。
ALTER TABLE order_items
    DROP FOREIGN KEY fk_order_items_product,
    ADD CONSTRAINT fk_order_items_catalog_product
        FOREIGN KEY (product_id) REFERENCES products (id) ON DELETE SET NULL;

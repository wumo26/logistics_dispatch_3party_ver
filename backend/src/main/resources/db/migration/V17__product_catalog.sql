CREATE TABLE products (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(50) NOT NULL,
    name VARCHAR(100) NOT NULL,
    unit VARCHAR(20) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_products_code (code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- 同一代碼優先採用最常見的名稱和單位，頻次相同時採最近的明細。
INSERT INTO products (code, name, unit)
SELECT code, name, unit
FROM (
    SELECT code, name, unit,
           ROW_NUMBER() OVER (PARTITION BY code ORDER BY occurrences DESC, latest_id DESC) AS preference
    FROM (
        SELECT TRIM(product_code) AS code, TRIM(item_name) AS name, TRIM(unit) AS unit,
               COUNT(*) AS occurrences, MAX(id) AS latest_id
        FROM order_items
        WHERE NULLIF(TRIM(product_code), '') IS NOT NULL
          AND NULLIF(TRIM(item_name), '') IS NOT NULL
          AND NULLIF(TRIM(unit), '') IS NOT NULL
        GROUP BY TRIM(product_code), TRIM(item_name), TRIM(unit)
    ) AS historical_products
) AS ranked_products
WHERE preference = 1;

ALTER TABLE order_items
    ADD COLUMN product_id BIGINT NULL,
    ADD CONSTRAINT fk_order_items_product FOREIGN KEY (product_id) REFERENCES products (id);

-- 只有歷史內容與主檔相符的明細才連結，保留原有快照資料。
UPDATE order_items AS item
JOIN products AS product
  ON product.code = TRIM(item.product_code)
 AND product.name = TRIM(item.item_name)
 AND product.unit = TRIM(item.unit)
SET item.product_id = product.id;

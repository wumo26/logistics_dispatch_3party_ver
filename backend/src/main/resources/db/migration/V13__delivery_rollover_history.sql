ALTER TABLE orders ADD COLUMN display_order_number VARCHAR(30) NULL;

ALTER TABLE exception_cases
    MODIFY COLUMN type ENUM ('DRIVER_REPORT', 'NO_SIGNATURE', 'PHONE_HANDLED', 'DAMAGE', 'SHORTAGE',
        'SHORTAGE_AND_DAMAGE', 'LOADING_MISMATCH', 'UNSETTLED_ORDER') NOT NULL,
    ADD COLUMN assigned_driver_id BIGINT NULL,
    ADD INDEX idx_exception_follow_up_status (follow_up_order_id, status);

-- 接手升級前尚待處理的無人簽收單。已結案的舊資料照當時的單號保留。
UPDATE exception_cases AS incident
JOIN orders AS source_order ON source_order.id = incident.order_id
LEFT JOIN routes AS original_route ON original_route.id = source_order.route_id
LEFT JOIN orders AS follow_up ON follow_up.id = incident.follow_up_order_id
SET incident.queued_at = COALESCE(incident.queued_at, incident.created_at),
    incident.review_available_at = COALESCE(incident.review_available_at,
        TIMESTAMP(DATE_ADD(source_order.delivery_date, INTERVAL 1 DAY), '06:00:00')),
    incident.assigned_driver_id = COALESCE(source_order.assigned_driver_id, original_route.driver_id),
    follow_up.display_order_number = COALESCE(source_order.display_order_number, source_order.order_number)
WHERE incident.type = 'NO_SIGNATURE' AND incident.status = 'OPEN';

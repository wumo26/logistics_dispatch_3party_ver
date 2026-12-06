-- 保存每趟出車與收車當下的 GPS 累計里程，既有儀表讀數可繼續查詢。
ALTER TABLE mileage_logs
    ADD COLUMN gps_start_odometer_km DOUBLE NULL,
    ADD COLUMN gps_end_odometer_km DOUBLE NULL;

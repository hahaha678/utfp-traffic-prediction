SET NAMES utf8mb4;

-- ============================================================
-- Flyway V2：幂等补齐 congestion_alert.version 乐观锁版本列
-- 已有列平滑跳过，缺失时安全 ALTER TABLE
-- ============================================================

SET @col_exists := (
    SELECT COUNT(*)
    FROM INFORMATION_SCHEMA.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'congestion_alert'
      AND COLUMN_NAME = 'version'
);

SET @ddl := IF(
    @col_exists = 0,
    'ALTER TABLE `congestion_alert` ADD COLUMN `version` INT NOT NULL DEFAULT 0 COMMENT ''乐观锁版本号''',
    'SELECT 1'
);

PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

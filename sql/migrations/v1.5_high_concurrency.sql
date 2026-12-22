-- ============================================================
-- UTFP v1.5 高并发核心优化数据库增量迁移脚本 (MySQL 8.0+ 幂等执行)
-- 说明：执行前请先 USE utfp_traffic; 或在命令行指定目标数据库
-- 变更内容：为 congestion_alert 表补充乐观锁版本号列 version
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
    'SELECT ''Column congestion_alert.version already exists, skipping.'' AS migration_info'
);

PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

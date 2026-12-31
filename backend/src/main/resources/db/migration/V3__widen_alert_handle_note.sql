SET NAMES utf8mb4;

-- ============================================================
-- Flyway V3：将 congestion_alert.handle_note 由 VARCHAR(500) 扩宽为 TEXT
-- 防止一键采纳完整 DeepSeek AI 疏导预案（常超过 500 字符）提交处置时触发 MySQL 截断异常
-- ============================================================

ALTER TABLE `congestion_alert`
    MODIFY COLUMN `handle_note` TEXT NULL COMMENT '人工审核与最终处置措施';

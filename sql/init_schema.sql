-- ============================================================
-- 基于 Web 的城市交通流量监测与短时预测系统 (UTFP)
-- 数据库初始化建表脚本 (MySQL 8.0+)
-- 严格对应《需求分析与系统设计说明书》第 2.3 节物理表设计
-- ============================================================

CREATE DATABASE IF NOT EXISTS `utfp_traffic`
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_unicode_ci;

USE `utfp_traffic`;

-- 1. 系统用户表
DROP TABLE IF EXISTS `sys_audit_log`;
DROP TABLE IF EXISTS `congestion_alert`;
DROP TABLE IF EXISTS `prediction_task`;
DROP TABLE IF EXISTS `traffic_record`;
DROP TABLE IF EXISTS `road_station`;
DROP TABLE IF EXISTS `sys_user`;

CREATE TABLE `sys_user` (
  `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键 ID',
  `username`      VARCHAR(50)  NOT NULL COMMENT '登录用户名',
  `password_hash` VARCHAR(100) NOT NULL COMMENT 'BCrypt 加盐哈希密文',
  `real_name`     VARCHAR(50)  NOT NULL COMMENT '用户真实姓名',
  `role`          VARCHAR(20)  NOT NULL DEFAULT 'DISPATCHER' COMMENT '角色编码: ADMIN / DISPATCHER',
  `status`        TINYINT      NOT NULL DEFAULT 1 COMMENT '账号状态: 1启用 0禁用',
  `created_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_username` (`username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='系统用户表';

-- 2. 路网监测卡口表
CREATE TABLE `road_station` (
  `id`              BIGINT        NOT NULL AUTO_INCREMENT COMMENT '卡口主键 ID',
  `station_code`    VARCHAR(32)   NOT NULL COMMENT '卡口业务编号 (如 JN-001)',
  `station_name`    VARCHAR(100)  NOT NULL COMMENT '卡口/路段名称',
  `district`        VARCHAR(50)   NOT NULL COMMENT '所属行政区',
  `longitude`       DECIMAL(10,6) NOT NULL COMMENT '经度',
  `latitude`        DECIMAL(10,6) NOT NULL COMMENT '纬度',
  `flow_threshold`  INT           NOT NULL DEFAULT 1200 COMMENT '拥堵流量阈值 (辆/h)',
  `speed_threshold` DECIMAL(5,2)  NOT NULL DEFAULT 25.00 COMMENT '拥堵车速阈值 (km/h)',
  `status`          TINYINT       NOT NULL DEFAULT 1 COMMENT '运行状态: 1在线 0停用',
  `created_at`      DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_station_code` (`station_code`),
  KEY `idx_district` (`district`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='路网监测卡口表';

-- 3. 交通流量监测记录表
CREATE TABLE `traffic_record` (
  `id`               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '记录主键 ID',
  `station_id`       BIGINT       NOT NULL COMMENT '关联卡口 ID',
  `record_time`      DATETIME     NOT NULL COMMENT '采集时间戳',
  `flow_count`       INT          NOT NULL DEFAULT 0 COMMENT '统计车流量 (辆/h)',
  `avg_speed`        DECIMAL(5,2) NOT NULL DEFAULT 0.00 COMMENT '平均车速 (km/h)',
  `occupancy`        DECIMAL(5,2) NULL DEFAULT 0.00 COMMENT '车道占有率 (%)',
  `congestion_level` TINYINT      NOT NULL DEFAULT 0 COMMENT '拥堵等级: 0畅通 1缓行 2拥堵',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_station_time` (`station_id`, `record_time`),
  KEY `idx_record_time` (`record_time`),
  CONSTRAINT `fk_record_station` FOREIGN KEY (`station_id`) REFERENCES `road_station` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='交通流量监测记录表';

-- 4. 短时预测任务表
CREATE TABLE `prediction_task` (
  `id`               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '预测任务主键 ID',
  `station_id`       BIGINT       NOT NULL COMMENT '目标卡口 ID',
  `user_id`          BIGINT       NOT NULL COMMENT '发起人用户 ID',
  `model_name`       VARCHAR(32)  NOT NULL DEFAULT 'MLP_NN' COMMENT '算法模型名称: MLP_NN / EWMA',
  `horizon_steps`    INT          NOT NULL DEFAULT 6 COMMENT '预测步长 (每步15min)',
  `predicted_series` JSON         NOT NULL COMMENT '预测时间与流量数组 JSON',
  `mae`              DECIMAL(8,2) NULL COMMENT '平均绝对误差 (辆/h)',
  `rmse`             DECIMAL(8,2) NULL COMMENT '均方根误差 (辆/h)',
  `mape`             DECIMAL(5,2) NULL COMMENT '平均绝对百分比误差 (%)',
  `created_at`       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '预测执行时间',
  PRIMARY KEY (`id`),
  KEY `idx_pred_station_time` (`station_id`, `created_at`),
  CONSTRAINT `fk_pred_station` FOREIGN KEY (`station_id`) REFERENCES `road_station` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_pred_user` FOREIGN KEY (`user_id`) REFERENCES `sys_user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='短时预测任务表';

-- 5. 拥堵预警与 AI 处置工单表
CREATE TABLE `congestion_alert` (
  `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '预警工单主键 ID',
  `station_id`    BIGINT       NOT NULL COMMENT '触发预警的卡口 ID',
  `prediction_id` BIGINT       NULL DEFAULT NULL COMMENT '关联预测任务 ID (前瞻预警非空)',
  `alert_type`    VARCHAR(20)  NOT NULL DEFAULT 'REALTIME' COMMENT '预警类型: REALTIME / PREDICTED',
  `severity`      TINYINT      NOT NULL DEFAULT 1 COMMENT '严重等级: 1一般 2严重',
  `message`       VARCHAR(255) NOT NULL COMMENT '预警描述摘要',
  `ai_advice`     TEXT         NULL COMMENT 'DeepSeek 或本地降级规则生成的疏导预案',
  `status`        TINYINT      NOT NULL DEFAULT 0 COMMENT '工单状态: 0待处理 1已处理',
  `handler_id`    BIGINT       NULL DEFAULT NULL COMMENT '处置人用户 ID',
  `handle_note`   VARCHAR(500) NULL DEFAULT NULL COMMENT '人工审核与最终处置措施',
  `created_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '预警生成时间',
  `handled_at`    DATETIME     NULL DEFAULT NULL COMMENT '处置完结时间',
  `version`       INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
  PRIMARY KEY (`id`),
  KEY `idx_alert_status_time` (`status`, `created_at`),
  CONSTRAINT `fk_alert_station` FOREIGN KEY (`station_id`) REFERENCES `road_station` (`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_alert_pred` FOREIGN KEY (`prediction_id`) REFERENCES `prediction_task` (`id`) ON DELETE SET NULL,
  CONSTRAINT `fk_alert_handler` FOREIGN KEY (`handler_id`) REFERENCES `sys_user` (`id`) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='拥堵预警与 AI 处置工单表';

-- 6. 系统安全审计日志表
CREATE TABLE `sys_audit_log` (
  `id`         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '日志主键 ID',
  `user_id`    BIGINT       NULL COMMENT '操作人 ID',
  `action`     VARCHAR(50)  NOT NULL COMMENT '操作动作',
  `target`     VARCHAR(100) NULL COMMENT '操作对象摘要',
  `client_ip`  VARCHAR(45)  NULL COMMENT '客户端 IP',
  `created_at` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '操作时间',
  PRIMARY KEY (`id`),
  KEY `idx_audit_time` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='系统安全审计日志表';

-- =====================================================================================
-- V27 项目复盘（r51 / DESIGN-RETROSPECTIVE §3）
--
-- 三张表：retrospective（复盘单）/ retro_requirement（关联需求）/ retro_action（改进措施）。
--
-- 设计取舍（与 V26 的自定义字段同风格：以注释记录「为什么」，而不是只记「是什么」）：
--
--   1. **没有外键**。本仓库从 V1 起就没有 FOREIGN KEY：演示重置按 DELETE_ORDER 逐表删行，
--      迁移回滚也靠「表在不在」而不是约束级联；加 FK 会让 demo-reset 的删除顺序从「约定」
--      变成「一旦写错就 500」。引用完整性因此由服务层与 DELETE_ORDER 共同保证。
--
--   2. **retro_requirement 带 tenant_id**。契约写的是复合主键 (retro_id, requirement_id)，
--      这里额外存 tenant_id，唯一目的是让演示重置能沿用 `DELETE ... WHERE tenant_id = ?`
--      这一条既有谓词（TableReset.purge 的契约）；否则只能新增 purgeByParent 特例。
--      主键仍是 (retro_id, requirement_id)，tenant_id 只做冗余与索引。
--
--   3. **retrospective 带 domain_id / vendor_id**。契约 §3 的列清单里没有这两列，但
--      DataScope 的域/厂商隔离必须落在行上：复盘单本身没有需求那样的「锚点行」，PHASE 单
--      挂版本（版本有 domain_id）、INCIDENT 单挂项目（项目有 domain_id），写入时把锚点的
--      domain/vendor 冗余下来，列表与详情才能与需求池同一套可见性口径。没有这两列，
--      DOMAIN/VENDOR 档用户只能靠 join 逐行推导，列表分页会变成 N+1 且无法下推到 SQL。
--
--   4. **状态是 VARCHAR 不是 ENUM**。既有表（pdr_review / release / deploy_order）一律用
--      VARCHAR(16) + 服务层状态机；ENUM 改一次要 ALTER TABLE，且 Flyway 回滚时更麻烦。
--
--   5. **code 唯一键按租户**。RTO-<n> 的 n 是租户内的展示序号，跨租户重复是正常的。
-- =====================================================================================

CREATE TABLE IF NOT EXISTS `retrospective` (
  `id`             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `tenant_id`      BIGINT          NOT NULL,
  `code`           VARCHAR(32)     NOT NULL,
  `type`           VARCHAR(16)     NOT NULL,
  `title`          VARCHAR(200)    NOT NULL,
  `project_id`     BIGINT UNSIGNED NULL,
  `release_id`     BIGINT UNSIGNED NULL,
  `trigger_reason` VARCHAR(16)     NOT NULL,
  `status`         VARCHAR(16)     NOT NULL DEFAULT 'DRAFT',
  `owner_user_id`  BIGINT UNSIGNED NOT NULL,
  `objective`      TEXT            NULL,
  `actual`         TEXT            NULL,
  `highlights`     TEXT            NULL,
  `problems`       TEXT            NULL,
  `risks`          TEXT            NULL,
  `incident_scope` VARCHAR(1000)   NULL,
  `domain_id`      BIGINT UNSIGNED NULL,
  `vendor_id`      BIGINT UNSIGNED NULL,
  `created_at`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `created_by`     BIGINT          NULL,
  `updated_by`     BIGINT          NULL,
  `version`        INT             NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_retro_code` (`tenant_id`, `code`),
  KEY `idx_retro_release` (`tenant_id`, `release_id`),
  KEY `idx_retro_project` (`tenant_id`, `project_id`),
  KEY `idx_retro_status` (`tenant_id`, `status`, `updated_at`),
  KEY `idx_retro_domain` (`tenant_id`, `domain_id`, `vendor_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `retro_requirement` (
  `tenant_id`      BIGINT          NOT NULL,
  `retro_id`       BIGINT UNSIGNED NOT NULL,
  `requirement_id` BIGINT UNSIGNED NOT NULL,
  `created_at`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`retro_id`, `requirement_id`),
  KEY `idx_retro_req_req` (`tenant_id`, `requirement_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `retro_action` (
  `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `tenant_id`       BIGINT          NOT NULL,
  `retro_id`        BIGINT UNSIGNED NOT NULL,
  `seq`             INT             NOT NULL,
  `content`         VARCHAR(500)    NOT NULL,
  `owner_user_id`   BIGINT UNSIGNED NOT NULL,
  `due_date`        DATE            NOT NULL,
  `verify_method`   VARCHAR(300)    NULL,
  `status`          VARCHAR(16)     NOT NULL DEFAULT 'OPEN',
  `reminder_sent_at` DATETIME(3)    NULL,
  `escalated_at`    DATETIME(3)     NULL,
  `completed_at`    DATETIME(3)     NULL,
  `verified_by`     BIGINT UNSIGNED NULL,
  `verified_at`     DATETIME(3)     NULL,
  `created_at`      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `created_by`      BIGINT          NULL,
  `updated_by`      BIGINT          NULL,
  `version`         INT             NOT NULL DEFAULT 0,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_retro_action_seq` (`retro_id`, `seq`),
  KEY `idx_retro_action_due` (`tenant_id`, `status`, `due_date`),
  KEY `idx_retro_action_owner` (`tenant_id`, `owner_user_id`, `status`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- ------------------------------------------------------------------------------------
-- 索引守卫：CREATE TABLE IF NOT EXISTS 对「表已存在但缺索引」是静默的（老环境从某个中间版本
-- 升级、或手工建过表时会发生），所以再补一遍 information_schema 守卫。写法与 V26 一致：
-- 先算出一条 DDL 或 DO 0，再 PREPARE/EXECUTE，避免 MySQL 不支持 ADD INDEX IF NOT EXISTS。
-- ------------------------------------------------------------------------------------

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `retrospective` ADD UNIQUE KEY `uk_retro_code` (`tenant_id`, `code`)',
    'DO 0')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'retrospective' AND INDEX_NAME = 'uk_retro_code');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `retrospective` ADD KEY `idx_retro_release` (`tenant_id`, `release_id`)',
    'DO 0')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'retrospective' AND INDEX_NAME = 'idx_retro_release');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `retro_action` ADD UNIQUE KEY `uk_retro_action_seq` (`retro_id`, `seq`)',
    'DO 0')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'retro_action' AND INDEX_NAME = 'uk_retro_action_seq');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `retro_action` ADD KEY `idx_retro_action_due` (`tenant_id`, `status`, `due_date`)',
    'DO 0')
  FROM information_schema.STATISTICS
 WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'retro_action' AND INDEX_NAME = 'idx_retro_action_due');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

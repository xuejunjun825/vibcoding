-- ---------------------------------------------------------------- r49：项目 × 产品 × 模块（四级项目模型）
--
-- 四张新表构成「项目组 → 项目 → 产品 → 模块」的前三级主数据，以及项目与产品的多对多：
--   project_group  项目组（可对应事业部/业务线），项目归组；可空——历史项目不强制归组。
--   product        产品，**跨项目共享**：同一个「交易中心」可以被订单中台和库存优化同时启用，
--                  所以产品不属于任何项目，关系落在 project_product 上（多对多）。
--   module         模块，必须挂产品（product_id NOT NULL）：模块脱离产品就没有归属，
--                  「需求挂模块」等价于「需求同时落在一个产品和该项目启用的产品集里」。
--   project_product 项目 × 产品，PK 两列 ⇒ 同一对关系只有一行；active=0 表示「曾启用、后停用」，
--                  不删行是为了让需求上的历史 product_id 仍能解释（停用产品不级联删需求）。
--
-- 为什么 requirement 也加 product_id/module_id 而不加 FK：本仓库全库无 FK（r1 起），且历史需求
-- 没有产品/模块，两列必须可空——历史行保持 NULL 是契约（设计 §3.2）。
--
-- 为什么 project.line 用 VARCHAR(8) 而不是 TINYINT：SELF/VENDOR 是业务词，读 SQL 时一眼可懂；
-- 且已有一条「项目是厂商项目」的语义（vendor_id 非空），line 是它的显式声明，不是推导。
--
-- 幂等：建表 CREATE TABLE IF NOT EXISTS；加列/加索引先查 information_schema 再 PREPARE/EXECUTE
-- （与 V17 同手法）。Flyway 只跑一次，但本地库反复 make platform-up/down 时表可能已存在。

CREATE TABLE IF NOT EXISTS `project_group` (
  `id`            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `tenant_id`     BIGINT          NOT NULL,
  `code`          VARCHAR(32)     NOT NULL,
  `name`          VARCHAR(120)    NOT NULL,
  `owner_user_id` BIGINT UNSIGNED NULL,
  `status`        VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE',
  `note`          VARCHAR(255)    NULL,
  `created_at`    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `created_by`    BIGINT          NULL,
  `updated_by`    BIGINT          NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_pg_code` (`tenant_id`, `code`),
  KEY `idx_pg_status` (`tenant_id`, `status`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `product` (
  `id`            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `tenant_id`     BIGINT          NOT NULL,
  `code`          VARCHAR(32)     NOT NULL,
  `name`          VARCHAR(120)    NOT NULL,
  `owner_user_id` BIGINT UNSIGNED NULL,
  `status`        VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE',
  `note`          VARCHAR(255)    NULL,
  `created_at`    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `created_by`    BIGINT          NULL,
  `updated_by`    BIGINT          NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_product_code` (`tenant_id`, `code`),
  KEY `idx_product_status` (`tenant_id`, `status`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `module` (
  `id`            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `tenant_id`     BIGINT          NOT NULL,
  `product_id`    BIGINT UNSIGNED NOT NULL,
  `code`          VARCHAR(32)     NOT NULL,
  `name`          VARCHAR(120)    NOT NULL,
  `sort_no`       INT             NOT NULL DEFAULT 0,
  `status`        VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE',
  `created_at`    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`    DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `created_by`    BIGINT          NULL,
  `updated_by`    BIGINT          NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_module_code` (`tenant_id`, `code`),
  -- 同一产品下模块名不重复；跨产品可以同名（「登录」在门户与后台各有一个），
  -- 所以唯一键的粒度是 (product_id, name) 而不是 (tenant_id, name)。
  UNIQUE KEY `uk_module_name` (`product_id`, `name`),
  KEY `idx_module_product` (`tenant_id`, `product_id`, `sort_no`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `project_product` (
  `tenant_id`   BIGINT          NOT NULL,
  `project_id`  BIGINT UNSIGNED NOT NULL,
  `product_id`  BIGINT UNSIGNED NOT NULL,
  `active`      INT             NOT NULL DEFAULT 1,
  `created_at`  DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `created_by`  BIGINT          NULL,
  PRIMARY KEY (`project_id`, `product_id`),
  KEY `idx_project_product` (`tenant_id`, `product_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- ---------------------------------------------------------------- project.*（分组 / 厂商 / 项目线）

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE project ADD COLUMN group_id BIGINT UNSIGNED NULL',
    'DO 0')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project' AND COLUMN_NAME = 'group_id');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE project ADD COLUMN vendor_id BIGINT UNSIGNED NULL',
    'DO 0')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project' AND COLUMN_NAME = 'vendor_id');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

-- 历史项目一律按 SELF 落库（NOT NULL DEFAULT）：一个「不知道是不是厂商项目」的行不能被
-- 当成 VENDOR 而进入厂商隔离分支，默认值必须是收紧的那一侧。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE project ADD COLUMN `line` VARCHAR(8) NOT NULL DEFAULT ''SELF''',
    'DO 0')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project' AND COLUMN_NAME = 'line');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE project ADD COLUMN start_date DATE NULL',
    'DO 0')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project' AND COLUMN_NAME = 'start_date');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE project ADD COLUMN end_date DATE NULL',
    'DO 0')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project' AND COLUMN_NAME = 'end_date');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

-- 按项目组列项目（项目切换器 / 管理页都是这个形状）：没有它只能全表扫。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE project ADD KEY idx_project_group (tenant_id, group_id)',
    'DO 0')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project' AND INDEX_NAME = 'idx_project_group');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE project ADD KEY idx_project_vendor (tenant_id, vendor_id)',
    'DO 0')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'project' AND INDEX_NAME = 'idx_project_vendor');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

-- ---------------------------------------------------------------- requirement.product_id / module_id

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE requirement ADD COLUMN product_id BIGINT UNSIGNED NULL',
    'DO 0')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'requirement' AND COLUMN_NAME = 'product_id');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE requirement ADD COLUMN module_id BIGINT UNSIGNED NULL',
    'DO 0')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'requirement' AND COLUMN_NAME = 'module_id');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

-- 列表按「项目/产品/模块」三选一过滤，索引按同一顺序排列；只按 module_id 反查（产品内模块需求数）
-- 走的是 (tenant_id, product_id, module_id) 的第二、三列，仍可用。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE requirement ADD KEY idx_req_product (tenant_id, product_id, module_id)',
    'DO 0')
    FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'requirement' AND INDEX_NAME = 'idx_req_product');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

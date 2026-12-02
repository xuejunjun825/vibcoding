-- ---------------------------------------------------------------- r50：自定义字段体系
--
-- 两张表：定义（口径）与值（实例）。
--   custom_field_def   一个字段的定义：挂在哪个业务对象（biz_type）、叫什么都（code/name）、
--                      什么类型（value_type）、是否必填、可选项、作用域（租户级/项目级）、排序。
--   custom_field_value 一条业务对象的一个字段值：value_text / value_number / value_date / value_json
--                      四列按 value_type 只填其中一列，而不是统一塞 JSON——列有类型才能让
--                      `cf_<code>__gte` 这类范围筛选走索引，也不用在 SQL 里解析 JSON。
--
-- 为什么 scope_project_id 可空：NULL = 租户级字段（全租户可见）；非空 = 只在该项目生效。
-- 契约 §5 R6 的「项目级覆盖租户级」是同一 code 在两级各有一行、读时项目级优先，
-- 所以两级各需要一条唯一键——但键里的 scope 必须「NULL 视为 0」，否则两条键会互相打架：
--   uk_cfd_code         (tenant_id, biz_type, scope_key, code)         —— 两级各一条，不互斥
--   uk_cfd_project_code (tenant_id, biz_type, scope_project_id, code)  —— 契约 §3.1 原样保留
--   scope_key = IFNULL(scope_project_id, 0) —— 生成列，STORED，见下。
--
-- 为什么不是契约 §3.1 的字面写法 (tenant_id, biz_type, code)：那条键会让「项目级覆盖租户级」
-- 根本写不进去（同一 code 的第二行直接撞唯一键，实测 500），与 §5 R6 自相矛盾。MySQL 没有
-- 部分索引，NULL 又不会互相冲突，所以把 scope 折成生成列 0 —— 租户级仍然「一个 code 一行」，
-- 项目级仍然「一个项目一个 code 一行」，两级可以共存。服务层另有 exists 预检查，
-- 它负责给出 409 DUPLICATE_FIELD_CODE 的业务错误码，索引负责兜住并发。
--
-- 为什么 value 的唯一键包含 biz_type：biz_id 是各业务表自己的主键，REQUIREMENT#7 与
-- DEFECT#7 是两条不同的值；只按 (tenant_id, biz_id, field_id) 做键会误撞。
--
-- 无 FK（r1 起全库无 FK）。删定义时由服务层在同一事务里删值（契约 §4 DELETE 返回
-- deletedValues），这比 FK 级联更可控：级联会静默改写业务对象的读结果，且本仓库的
-- 重置算法按 DELETE_ORDER 显式清表，不依赖数据库约束。
--
-- 幂等：建表 CREATE TABLE IF NOT EXISTS；索引单独补时先查 information_schema 再
-- PREPARE/EXECUTE（与 V25/V17 同手法，MySQL 9.6 没有 ADD INDEX IF NOT EXISTS）。
-- Flyway 只跑一次，但本地库反复 make platform-up/down 时表可能已存在。

CREATE TABLE IF NOT EXISTS `custom_field_def` (
  `id`               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `tenant_id`        BIGINT          NOT NULL,
  `biz_type`         VARCHAR(24)     NOT NULL,
  `code`             VARCHAR(48)     NOT NULL,
  `name`             VARCHAR(64)     NOT NULL,
  `value_type`       VARCHAR(16)     NOT NULL,
  `required`         TINYINT(1)      NOT NULL DEFAULT 0,
  `default_value`    VARCHAR(512)    NULL,
  `options_json`     JSON            NULL,
  `scope_project_id` BIGINT UNSIGNED NULL,
  -- 唯一键用的「作用域折叠值」：租户级(NULL) 折成 0，项目级就是项目 id。
  -- 生成列由数据库自己算，调用方永远不写它；STORED 才能建唯一索引。
  `scope_key`        BIGINT UNSIGNED GENERATED ALWAYS AS (IFNULL(`scope_project_id`, 0)) STORED,
  `enabled`          TINYINT(1)      NOT NULL DEFAULT 1,
  `sort_no`          INT             NOT NULL DEFAULT 0,
  `created_at`       DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at`       DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  `created_by`       BIGINT          NULL,
  `updated_by`       BIGINT          NULL,
  PRIMARY KEY (`id`),
  -- 同一作用域内 code 不重复：租户级(scope_key=0) 与 项目级(scope_key=项目 id) 各管各的。
  UNIQUE KEY `uk_cfd_code` (`tenant_id`, `biz_type`, `scope_key`, `code`),
  -- 项目级唯一：同一项目同一业务对象下 code 不重复（scope_project_id 为 NULL 的行不受约束）。
  UNIQUE KEY `uk_cfd_project_code` (`tenant_id`, `biz_type`, `scope_project_id`, `code`),
  -- 生效集查询（契约 §4 effective）: tenant_id + biz_type + 项目，按 sort_no 输出。
  KEY `idx_cfd_effective` (`tenant_id`, `biz_type`, `enabled`, `sort_no`),
  KEY `idx_cfd_project` (`tenant_id`, `scope_project_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `custom_field_value` (
  `id`           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `tenant_id`    BIGINT          NOT NULL,
  `field_id`     BIGINT UNSIGNED NOT NULL,
  `biz_type`     VARCHAR(24)     NOT NULL,
  `biz_id`       BIGINT UNSIGNED NOT NULL,
  `value_text`   VARCHAR(1024)   NULL,
  `value_number` DECIMAL(18,4)   NULL,
  `value_date`   DATE            NULL,
  `value_json`   JSON            NULL,
  `updated_at`   DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  -- 一个业务对象的同一个字段只有一行；写值走「全量替换」，所以在行上原地 UPSERT。
  UNIQUE KEY `uk_cfv` (`tenant_id`, `biz_type`, `biz_id`, `field_id`),
  -- 列表/详情批量取值：一条 IN 查询按 biz_type + biz_id 集合取，禁止 N+1。
  KEY `idx_cfv_biz` (`tenant_id`, `biz_type`, `biz_id`),
  -- 删定义时按 field_id 找值。
  KEY `idx_cfv_field` (`tenant_id`, `field_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- 索引守卫：表已存在（升级前手工建过表 / 老版本只建了表）时补齐缺失的索引。
-- 逐条写而不是循环：每条 DDL 的错误信息都能直接指向缺的那条索引。

-- 生成列先补：老库上先有表、后加键时，键依赖这一列。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `custom_field_def` ADD COLUMN `scope_key` BIGINT UNSIGNED GENERATED ALWAYS AS (IFNULL(`scope_project_id`, 0)) STORED',
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'custom_field_def' AND COLUMN_NAME = 'scope_key');
PREPARE ddl_stmt FROM @ddl;
EXECUTE ddl_stmt;
DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `custom_field_def` ADD UNIQUE KEY `uk_cfd_code` (`tenant_id`, `biz_type`, `scope_key`, `code`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'custom_field_def' AND INDEX_NAME = 'uk_cfd_code');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `custom_field_def` ADD UNIQUE KEY `uk_cfd_project_code` (`tenant_id`, `biz_type`, `scope_project_id`, `code`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'custom_field_def' AND INDEX_NAME = 'uk_cfd_project_code');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `custom_field_def` ADD KEY `idx_cfd_effective` (`tenant_id`, `biz_type`, `enabled`, `sort_no`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'custom_field_def' AND INDEX_NAME = 'idx_cfd_effective');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `custom_field_def` ADD KEY `idx_cfd_project` (`tenant_id`, `scope_project_id`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'custom_field_def' AND INDEX_NAME = 'idx_cfd_project');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `custom_field_value` ADD UNIQUE KEY `uk_cfv` (`tenant_id`, `biz_type`, `biz_id`, `field_id`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'custom_field_value' AND INDEX_NAME = 'uk_cfv');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `custom_field_value` ADD KEY `idx_cfv_biz` (`tenant_id`, `biz_type`, `biz_id`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'custom_field_value' AND INDEX_NAME = 'idx_cfv_biz');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `custom_field_value` ADD KEY `idx_cfv_field` (`tenant_id`, `field_id`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'custom_field_value' AND INDEX_NAME = 'idx_cfv_field');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

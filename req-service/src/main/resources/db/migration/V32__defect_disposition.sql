-- ---------------------------------------------------------------------------
-- V32 / r55：测试遗留缺陷处置登记（DESIGN-LEGACY-DEFECT §3）
--
-- 一条记录 = 「某条缺陷在某个已发布版本上的处置」：修（FIX_NOW）/ 顺延（DEFER_TO_RELEASE）/
-- 豁免（WAIVE），带责任人、截止日与关闭条件；截止日过了仍 ACTIVE 即「逾期」，每日扫描催办。
--
-- 三个刻意的取舍：
--   1. release_id 与 defect_id **同时**落库，而不是只存 defect_id 再 JOIN 回 defect.release_id。
--      处置登记在「哪个版本遗留的」这个维度上被查询（列表/汇总都按 releaseId 过滤），也正因为
--      它是登记那一刻的快照：缺陷后来被改挂到别的版本，历史处置不该跟着漂移（契约 §3 明确
--      「release 在登记时复制」）。
--   2. active_key 是生成列（IF(status='ACTIVE',1,NULL)）而不是服务层自检：MySQL 的唯一索引把
--      NULL 视为彼此不等，所以「同一缺陷至多一条 ACTIVE」可以交给数据库（uk_disp_active），
--      CLOSED / SUPERSEDED 的行数不受限制、历史得以完整保留。应用层仍先查一次给出带
--      dispositionId 的 409，索引是并发下的兜底而不是唯一防线。
--   3. status 用 VARCHAR 而不是 ENUM：与全仓其余状态列（defect.status / release.status）保持一致，
--      枚举白名单在服务层（DispositionRules），改状态集合不需要 DDL。
--
-- 无 FK（全仓一致）：演示重置按 DemoFixture.DELETE_ORDER 固定顺序删表，FK 只会让顺序错时从
-- 「静默留孤儿」变成「重置 500」；引用完整性由 seed 与请求上下文保证。
--
-- 幂等写法与 V30/V31 完全一致：MySQL 9.6 不支持 CREATE TABLE IF NOT EXISTS / ADD INDEX IF NOT
-- EXISTS（前者静默跳过、后者直接语法错），半升级的库重跑迁移必须能到终态，所以每条 DDL 都先用
-- information_schema 守卫，再 PREPARE/EXECUTE。表与索引分开守卫：表已存在但索引没建上的库
-- （上一轮迁移中断在两条语句之间）重跑后仍然是完整形态。
-- ---------------------------------------------------------------------------

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'CREATE TABLE `defect_disposition` (
        `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
        `tenant_id` BIGINT NOT NULL,
        `defect_id` BIGINT NOT NULL,
        `release_id` BIGINT NOT NULL,
        `measure` VARCHAR(16) NOT NULL,
        `target_release_id` BIGINT NULL,
        `reason` VARCHAR(500) NOT NULL,
        `closing_condition` VARCHAR(300) NOT NULL,
        `due_date` DATE NOT NULL,
        `status` VARCHAR(16) NOT NULL DEFAULT ''ACTIVE'',
        `active_key` TINYINT GENERATED ALWAYS AS (IF(`status` = ''ACTIVE'', 1, NULL)) STORED,
        `created_by` BIGINT NULL,
        `closed_by` BIGINT NULL,
        `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
        `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
            ON UPDATE CURRENT_TIMESTAMP(3),
        `closed_at` DATETIME(3) NULL,
        `version` INT NOT NULL DEFAULT 0,
        PRIMARY KEY (`id`)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci',
    'DO 0')
  FROM information_schema.TABLES
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'defect_disposition');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- 「同一缺陷只允许一条在案处置」（§5 R2）：NULL 彼此不相等，所以这条唯一键对历史行完全放开，
-- 只把 ACTIVE 压成一行。服务层的 409 DISPOSITION_EXISTS 给 dispositionId，这里是并发兜底。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'CREATE UNIQUE INDEX `uk_disp_active` ON `defect_disposition`'
        ' (`tenant_id`, `defect_id`, `active_key`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'defect_disposition'
    AND INDEX_NAME = 'uk_disp_active');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- 遗留列表/汇总的主查询：本租户 + 某已发布版本 + 在案状态。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'CREATE INDEX `idx_disp_release` ON `defect_disposition`'
        ' (`tenant_id`, `release_id`, `status`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'defect_disposition'
    AND INDEX_NAME = 'idx_disp_release');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- 每日逾期扫描（§5 R6）：status=ACTIVE 且 due_date < 今天，只走这一条索引。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'CREATE INDEX `idx_disp_due` ON `defect_disposition`'
        ' (`tenant_id`, `status`, `due_date`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'defect_disposition'
    AND INDEX_NAME = 'idx_disp_due');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

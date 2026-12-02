-- ---------------------------------------------------------------------------
-- V31 / r54：需求池保存视图（DESIGN-POOL-QUERY §3.1）
--
-- 一条记录 = 某个用户保存的一组「需求池筛选 + 排序 + 列」。范围只有两种：
--   PRIVATE  —— 只有属主可见/可改；他人读详情一律 404（与「不存在」同形，不泄漏存在性）
--   SHARED   —— 本租户可见；只有 PLATFORM_ADMIN / PMO 能建/改/删（服务层判定，见 PoolViewService）
--
-- 为什么要这张表：契约 §2 的证据是「16 个单值查询参数、只有自定义字段有 __in/__gte/__lte、
-- pool_view/saved_view 全仓零命中」——用户每次进池子都要重填同一组筛选，且无法把「我的待评审」
-- 这种固定口径分享给同事。视图把这些口径落成一行，列表与导出共用同一个 PoolFilter（§5 R1）。
--
-- 两个刻意的取舍：
--   1. definition 存**规范化后的 JSON 文本**，不拆成关系表。契约 §4.2 的规范形是唯一写入形态
--      （键顺序、列白名单裁剪在 PoolQueryParser 侧完成），拆表只会在「读回来再拼」时产生第二套
--      形态；TEXT 里也没有分页信息——分页永远是请求侧的事，存进定义会让视图不可复用。
--   2. is_default 用 BIT(1) 而不是 TINYINT：与仓库里其余布尔列（enabled/builtin…）保持同一物理
--      类型，JDBC 侧统一按 Boolean 读。唯一性由服务层在同一事务里清旧值保证（§3.2 R4）——
--      这里不加「(tenant_id, owner_id) WHERE is_default=1」的部分唯一索引：MySQL 的部分索引
--      只能靠生成列模拟，而重置（DemoResetService）是「先删后插」，多一列生成列就多一处要跟着改
--      的形态；契约把唯一性定义成事务不变量，服务层实现即可。
--
-- 无 FK（全仓一致）：演示重置按 DemoFixture.DELETE_ORDER 固定顺序删表，FK 只会让顺序错时从
-- 「静默留孤儿」变成「重置 500」；owner_id / tenant_id 的引用完整性由 seed 与请求上下文保证。
--
-- 幂等写法与 V30 完全一致：MySQL 9.6 不支持 CREATE TABLE IF NOT EXISTS / ADD INDEX IF NOT EXISTS
-- （前者会静默跳过、后者直接语法错），半升级的库重跑迁移必须能到终态，所以每条 DDL 都先用
-- information_schema 守卫，再 PREPARE/EXECUTE。表与索引分开守卫：表已存在但索引没建上的库
-- （上一轮迁移中断在两条语句之间）重跑后仍然是完整形态。
-- ---------------------------------------------------------------------------

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'CREATE TABLE `pool_view` (
        `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
        `tenant_id` BIGINT NOT NULL,
        `owner_id` BIGINT NOT NULL,
        `name` VARCHAR(64) NOT NULL,
        `scope` VARCHAR(16) NOT NULL DEFAULT ''PRIVATE'',
        `definition` TEXT NOT NULL,
        `is_default` BIT(1) NOT NULL DEFAULT b''0'',
        `created_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
        `updated_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
            ON UPDATE CURRENT_TIMESTAMP(3),
        `version` INT NOT NULL DEFAULT 0,
        PRIMARY KEY (`id`)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci',
    'DO 0')
  FROM information_schema.TABLES
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pool_view');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- 同一用户下视图名唯一（租户 + 属主 + 名称）：重名返回 409（§8 S3）。
-- 注意唯一键里没有 scope：「我的待评审」在 PRIVATE 与 SHARED 之间切换时不应该被迫改名。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'CREATE UNIQUE INDEX `uk_pool_view_name` ON `pool_view` (`tenant_id`, `owner_id`, `name`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pool_view'
    AND INDEX_NAME = 'uk_pool_view_name');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- 列表页的主查询：本租户 + 本属主（PRIVATE 可见性过滤走这条）。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'CREATE INDEX `idx_pool_view_owner` ON `pool_view` (`tenant_id`, `owner_id`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pool_view'
    AND INDEX_NAME = 'idx_pool_view_owner');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- 「共享视图」页签：本租户 + scope=SHARED，不按属主收窄。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'CREATE INDEX `idx_pool_view_scope` ON `pool_view` (`tenant_id`, `scope`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pool_view'
    AND INDEX_NAME = 'idx_pool_view_scope');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

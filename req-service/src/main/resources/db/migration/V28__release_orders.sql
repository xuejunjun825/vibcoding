-- =====================================================================================
-- V28 发布单据化（r52 / DESIGN-RELEASE-ORDERS §3）
--
-- 只加列，不改既有语义：
--   deploy_order.order_type                  单据类型：USER_TEST（用户测试申请，准生产）
--                                            / PROD_RELEASE（发版申请，生产）；老数据一律 PROD_RELEASE
--   deploy_order.user_test_order_id          生产发版单固化的前置用户测试单 id（提交时写入，之后不可改）
--   deploy_order.interop_report_attachment_id 涉互联互通时上传的联调报告附件 id
--   `release`.interconnect                   版本是否涉互联互通（决定生产发版是否强制联调报告）
--
-- 为什么全部走 information_schema 守卫 + PREPARE/EXECUTE：MySQL 9.6 没有
-- `ADD COLUMN IF NOT EXISTS` / `ADD INDEX IF NOT EXISTS`，而本地 `make platform-up/down`
-- 反复跑时列/索引可能已经手工补过。守卫让「已存在」变成 `DO 0` 而不是 1060/1061 错误。
-- Flyway 只跑一次，但迁移必须对「半升级过的库」也是幂等的——这是本仓库 V17/V25/V26 的同一手法。
--
-- 为什么没有外键（r1 起全库无 FK）：
--   1. user_test_order_id 引用 deploy_order 自身；FK 会让演示重置的 DELETE_ORDER 删除顺序
--      从「约定」变成「一旦写错就 500」，而本仓库靠服务层 + DELETE_ORDER 保证引用完整性。
--   2. interop_report_attachment_id 引用 attachment。附件与业务对象是多态关联
--      （biz_type + biz_id），本来就不是列级 FK 能表达的。
--   R2/R4 的引用有效性由 DeployOrderService 在提交时显式校验（不存在/不可见都按 409 处理）。
--
-- BIT(1) 而不是 TINYINT：契约 §3.1 写的就是 interconnect BIT(1)，与 deliver 侧既有
-- 布尔列（bit 语义）保持一致；DEFAULT b'0' 让存量版本「不涉互联互通」。
-- =====================================================================================

-- ---------------------------------------------------------------- deploy_order

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `deploy_order` ADD COLUMN `order_type` VARCHAR(20) NOT NULL DEFAULT ''PROD_RELEASE''',
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'deploy_order' AND COLUMN_NAME = 'order_type');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `deploy_order` ADD COLUMN `user_test_order_id` BIGINT NULL',
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'deploy_order' AND COLUMN_NAME = 'user_test_order_id');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `deploy_order` ADD COLUMN `interop_report_attachment_id` BIGINT NULL',
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'deploy_order'
    AND COLUMN_NAME = 'interop_report_attachment_id');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- 列表按「版本 + 类型」筛（GET /deploy-orders?releaseId=&orderType=）。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `deploy_order` ADD KEY `idx_do_type` (`tenant_id`, `release_id`, `order_type`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'deploy_order' AND INDEX_NAME = 'idx_do_type');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- 两段式反查：一张用户测试单被哪些生产单引用（R2 的重复使用判定）。
SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `deploy_order` ADD KEY `idx_do_user_test` (`tenant_id`, `user_test_order_id`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'deploy_order' AND INDEX_NAME = 'idx_do_user_test');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- ---------------------------------------------------------------- release

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `release` ADD COLUMN `interconnect` BIT(1) NOT NULL DEFAULT b''0''',
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'release' AND COLUMN_NAME = 'interconnect');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

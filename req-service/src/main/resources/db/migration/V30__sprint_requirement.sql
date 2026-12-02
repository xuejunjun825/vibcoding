-- =====================================================================================
-- V30 需求挂载迭代（r53 / DESIGN-SPRINT-ENHANCE §3）
--
-- 只加一列 + 一个索引，不改既有语义：
--   requirement.sprint_id  需求当前所属迭代（NULL = 未入迭代）。引用 sprint.id，
--                          跨表引用有效性由 RequirementSprintService 在写入时校验
--                          （不存在 / 不可见 / 非 PLANNING|ACTIVE 一律 409 SPRINT_NOT_ASSIGNABLE）。
--   idx_req_sprint         列表按「租户 + 迭代 + 状态」筛（GET /requirements?sprintId=），
--                          也让 deliver 侧 GET /sprints/{id}/requirements 走索引。
--
-- 为什么走 information_schema 守卫 + PREPARE/EXECUTE：MySQL 9.6 没有
-- `ADD COLUMN IF NOT EXISTS` / `ADD INDEX IF NOT EXISTS`，而本地 `make platform-up/down`
-- 反复跑时列/索引可能已经手工补过。守卫让「已存在」变成 `DO 0` 而不是 1060/1061。
-- 与 V17/V25/V26/V28/V29 同一手法：迁移必须对「半升级过的库」幂等。
--
-- 为什么没有外键（r1 起全库无 FK）：
--   1. sprint 属于 deliver 的领域表，requirement 属于 req 的领域表；本仓库跨服务引用
--      一律靠服务层校验 + 演示重置的删除顺序，不加 FK。
--   2. 演示重置会先删 task 再删 sprint、最后删 requirement（DemoResetService），
--      FK 会把这份「约定顺序」变成删除失败的 500。
-- =====================================================================================

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `requirement` ADD COLUMN `sprint_id` BIGINT NULL',
    'DO 0')
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'requirement' AND COLUMN_NAME = 'sprint_id');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

SET @ddl := (SELECT IF(COUNT(*) = 0,
    'ALTER TABLE `requirement` ADD KEY `idx_req_sprint` (`tenant_id`, `sprint_id`, `status`)',
    'DO 0')
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'requirement' AND INDEX_NAME = 'idx_req_sprint');
PREPARE ddl_stmt FROM @ddl; EXECUTE ddl_stmt; DEALLOCATE PREPARE ddl_stmt;

-- ---------------------------------------------------------------- r48：需求基线
--
-- 版本锁定那一刻冻结「成员 + 关键字段」，之后一切差异都以这份不可变快照为准。
--
-- 两张表：
--   * req_baseline       一次冻结的元数据（code / status / frozen_at / 汇总 / content_hash），
--                        同一版本 ACTIVE ≤ 1；重拍 = 新建一条 + 旧条 SUPERSEDED。
--   * req_baseline_item  快照行（主键 (baseline_id, requirement_id)），只存重建差异需要的字段：
--                        不存附件、不存意见、不存子需求树（parent_id 已足够）。
--
-- 为什么不用外键：本仓库全库无 FK（r1 起），隔离靠 tenant_id + ScopeSql，删除顺序靠
-- DemoFixture.DELETE_ORDER 与业务侧事务；基线项还要在需求被归档/演示数据重置后保留为证据。
--
-- 为什么 ACTIVE 唯一性不写进 DDL：MySQL 没有部分唯一索引（WHERE status = 'ACTIVE'），
-- 用一个生成列再建唯一键会把「重拍时先改旧条再插新条」变成两段式更新，反而更难读；
-- 唯一性由 ReqBaselineService 的同一事务（先 SUPERSEDED 再 INSERT）保证，门禁再查一次。
--
-- 为什么不存 release_code：版本 code 会变（改名），基线 code 一旦写入就不可改；
-- BASE-<releaseCode>-<n> 里的 releaseCode 是冻结时刻的值，只出现在 code 里。
--
-- 索引语义：
--   * uk_baseline_code    (tenant_id, code)          —— 基线 code 全局唯一（按租户）。
--   * idx_baseline_release(tenant_id, release_id, status) —— 列表与「取 ACTIVE」的唯一路径。
--   * idx_baseline_item_req (requirement_id)         —— 按需求反查历史基线（导出/门禁取证）。

CREATE TABLE IF NOT EXISTS `req_baseline` (
  `id`                   BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `tenant_id`            BIGINT          NOT NULL,
  `release_id`           BIGINT          NOT NULL,
  `code`                 VARCHAR(32)     NOT NULL,
  `status`               VARCHAR(16)     NOT NULL,
  `frozen_at`            DATETIME(3)     NOT NULL,
  `member_count`         INT             NOT NULL,
  `total_estimate_days`  DECIMAL(10, 2)  NOT NULL,
  `content_hash`         CHAR(64)        NOT NULL,
  `note`                 VARCHAR(500)    NULL,
  `created_by`           BIGINT          NULL,
  `created_at`           DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_baseline_code` (`tenant_id`, `code`),
  KEY `idx_baseline_release` (`tenant_id`, `release_id`, `status`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `req_baseline_item` (
  `baseline_id`        BIGINT       NOT NULL,
  `requirement_id`     BIGINT       NOT NULL,
  `code`               VARCHAR(24)  NOT NULL,
  `type`               VARCHAR(8)   NOT NULL,
  `status`             VARCHAR(24)  NOT NULL,
  `parent_id`          BIGINT       NULL,
  `priority`           VARCHAR(4)   NOT NULL,
  `domain_id`          BIGINT       NOT NULL,
  `owner_user_id`      BIGINT       NULL,
  `assignee_vendor_id` BIGINT       NULL,
  `estimate_days`      DECIMAL(6, 1) NULL,
  `actual_days`        DECIMAL(6, 1) NULL,
  `title`              VARCHAR(200) NOT NULL,
  PRIMARY KEY (`baseline_id`, `requirement_id`),
  KEY `idx_baseline_item_req` (`requirement_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

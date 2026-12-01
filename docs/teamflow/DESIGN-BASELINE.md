# 需求基线（Release Baseline）：契约与验收

> 本文是 r48 的实现契约（不是 PRD）。基线依赖：`main = 730dae5`（r47 合回后）、Flyway 最高 **23**、动作 **83**、授权 **2002**、每角色 **182**、需求 13 / 账号 15。
> 三个业务缺口里前两个（需求变更单 r40、需求池运营 r47）已闭环，本文解决最后一个。

## 1. 一句话目标

版本锁定那一刻把「成员 + 关键字段」冻结成不可变快照，之后任何人问「现在和基线差了什么」都能得到一份带来源（变更单号）的差异；基线可重拍（旧的一律留痕），可导出。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 版本状态机 | `release` 有 PLAN / LOCKED / PUBLISHED，`lock()` 后需求调整 409 `RELEASE_LOCKED` | `req-service/src/main/java/com/example/req/release/ReleaseService.java:330-345`、`:437` |
| 成员 | `release_requirement(release_id, requirement_id, added_by, added_at)`，无快照 | `req-service/src/main/resources/db/migration/V1__platform_schema.sql:244` |
| 变更单 | 锁后仍可 `apply`（r40），改动落在 `requirement` + `req_change_item` | `V16__requirement_change.sql:29/49` |
| 基线 | **全仓零命中**（`grep -rn "baseline" --include=*.java` 只命中 Flyway 的 `baselineOnMigrate` 与 `DemoApprovalFixture.notificationBaseline`） | 本轮新建 |

## 3. 数据模型（迁移 V24）

### 3.1 `req_baseline`

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT UNSIGNED PK | |
| tenant_id / release_id | BIGINT | 版本级；一个版本可有多条，但 ACTIVE ≤1 |
| code | VARCHAR(32) | `BASE-<releaseCode>-<n>`，n 从 1 递增 |
| status | VARCHAR(16) | `ACTIVE` / `SUPERSEDED` |
| frozen_at | DATETIME(3) | 冻结时刻（= 触发它的 lock/重拍时刻） |
| member_count / total_estimate_days | INT / DECIMAL(10,2) | 快照汇总，供列表与导出直接用（与 items 必须一致，门禁校验） |
| content_hash | CHAR(64) | 规范序列化 SHA-256（§5） |
| note / created_by / created_at | | 重拍原因写 note |

唯一键：`uk_baseline_code (tenant_id, code)`；索引 `idx_baseline_release (tenant_id, release_id, status)`。

### 3.2 `req_baseline_item`

`baseline_id, requirement_id, code, type, status, parent_id, priority, domain_id, owner_user_id, assignee_vendor_id, estimate_days, actual_days, title`，主键 `(baseline_id, requirement_id)`。

**只存快照需要的字段**：不存附件、不存意见、不存子需求树结构（`parent_id` 已足够重建）。

### 3.3 冻结不变量

- `ACTIVE` 基线的内容与 `content_hash` 一旦写入**不可改**（无 UPDATE 路径，重拍=新建一条 + 旧条 `SUPERSEDED`）。
- `member_count` / `total_estimate_days` 必须等于 items 的 COUNT 与 SUM（守护断言，写入时算一次，门禁再查一次）。
- 同一版本的 items 按 `requirement_id` 升序序列化。

## 4. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/releases/{id}/baselines` | 列表（含 ACTIVE 与历史 SUPERSEDED，按 frozen_at 倒序） |
| GET | `/releases/{id}/baselines/{baselineId}` | 详情 + items |
| POST | `/releases/{id}/baselines` | 手动重拍，body `{reason}` 必填；要求版本 LOCKED/PUBLISHED，否则 409 `RELEASE_NOT_LOCKED` |
| GET | `/releases/{id}/baselines/{baselineId}/diff` | 差异；可选 `against={otherBaselineId}`，缺省对比「当前状态」 |
| GET | `/releases/{id}/baselines/{baselineId}/export.xlsx` | 导出（带水印，列与页面一致） |

自动冻结：`ReleaseService.lock()` 成功后在**同一事务**写入基线；重复 lock 幂等（已有 ACTIVE 就不再写）。

### 4.1 差异结构

```
{
  "baseline": { "id", "code", "frozenAt", "contentHash" },
  "against":  { "kind": "CURRENT" | "BASELINE", "baselineId"? },
  "added":   [ { "requirementId", "code", "title", "status" } ],
  "removed": [ { "requirementId", "code", "title", "statusAtSnapshot" } ],
  "changed": [ { "requirementId", "code", "field", "before", "after", "changeCode"? } ],
  // field 用 camelCase（与 items/JSON 一致）：estimateDays / actualDays / status / priority / title …；before/after 一律是「基线 → 对照」方向。
  "summary": { "addedCount", "removedCount", "changedCount" }
}
```

- `added` = 当前成员里基线没有的；`removed` = 基线里有、当前不在成员里的。
- `changed` 逐字段比较（字段集见第 1 节 supplement），一个需求多字段变化就出多条。
- **来源**：`changeCode` 取「该需求在版本锁定后最近一条 `APPLIED` 的 `req_change_item`」所属变更单号；`req_change` 表（V16）没有 code 列，单号由主键派生为 `CHG-<id>`（`RequirementChangeFields.codeOf`），diff / 变更详情 / 对话统一用它；取不到就是 null（例如直接经内部修复脚本改动）。
- **方向**：`before` 恒为基线快照里的值、`after` 恒为对照（CURRENT 现状或另一基线）里的值，`against` 不会翻转方向。
- 无差异返回三个空数组 + summary 全 0，**不是 404**。

## 5. 规范序列化与 hash

> 2026-12-01 钉死到字节级：每行 12 个字段用 `|` 连接，行间用 `\n` 连接，**末尾不追加换行**；字段值里的 `|`、`\n`、`\\` 分别转义为 `\|`、`\n`、`\\`（标题是唯一可能含这些字符的字段）；null 一律写 `∅`；人天保留 2 位小数（`DECIMAL` 直出）。任何一处改动都必须同时改这条与 `ReqBaselineHasher`。

```
item → requirement_id | code | type | status | parent_id | priority | domain_id
       | owner_user_id | assignee_vendor_id | estimate_days(2位) | actual_days(2位) | title
行内字段固定顺序、UTF-8、`\n` 分隔；null 写 `∅`；所有行按 requirement_id 升序拼接 → SHA-256
```

同一份数据重复拍必须同 hash（门禁 S1-3 连拍两次比对）；任何字段变化必须换 hash（S3 隐含）。

## 6. 权限与隔离

> 实现时新增 1 个动作码：`release.action.baseline`（菜单 `req.release`，功能码 `release:plan`）。原因：DEV 对 `release:plan` 是 RESTRICTED，直接复用既有 4 个 version 动作做不出「研发重拍必须 403」；因此单列动作 + 对 DEV 显式 DENY（`RbacSeeder.ACTION_DENY_OVERRIDES`）。计数随之 83→**84** 动作、每角色 182→**183**、总授权 2002→**2013**（`sys_role_permission`）。

- 查看：页面码 `release.detail`（`/releases/{id}` 已有）；基线接口挂在 `/releases/**` 下，路由规则沿用。
- 拍/重拍：`release:plan`（PMO / 产品经理）；`dev` 不拍。
- 隔离：items 读取走 `ScopedJdbc`（域×厂商），厂商账号只看到自己承接的成员；跨租户 404（不泄露存在性）。
- 不新增功能码；若必须新增动作码，最多 1 个并同步 `s0`/`s2`/demo-reset 计数。

## 7. 演示数据

- `DEMO-REL-1` 锁定时自动生成 `BASE-DEMO-REL-1-1`（4 条成员，total 人天按成员汇总）。
- **不预置基线**：基线是「锁定」的产物，`make platform-demo-reset` 之后 `DEMO-REL-1` 必须仍是 `PLAN` 且演示租户 0 条基线（`DemoFixture.DELETE_ORDER` 必须含 `req_baseline` / `req_baseline_item`，否则出现 r15 报表残留同类问题）。
- 演示路径改为脚本/门禁现场生成：`POST /releases/{id}/lock` 自动冻结出基线，再由门禁自造变更单（leaf RD 的 `estimateDays` 4→6）→ `apply` → `diff` 出 1 条 `changed` 且带 `changeCode`（实测 `CHG-556`）。不预置，是为了不把演示版本永久锁死（锁了就无法再加成员，会打红 change-verify / release-flow 的加成员→锁定链路）。
- demo-reset 计数同步：基线 **1**、基线项 **4**、已 apply 变更单 **1**。

## 8. 验收（可执行）

| 编号 | 断言 |
|---|---|
| S1-1 | 版本 lock 后 `GET /releases/{id}/baselines` 恰好 1 条 ACTIVE，`member_count` == items 数 |
| S1-2 | 重复 lock（幂等调用）不新增第二条 ACTIVE |
| S1-3 | 同一数据连拍两次 `content_hash` 相同；把某条 estimate 改 0.5 后再拍 hash 不同 |
| S1-4 | `total_estimate_days` == items SUM（逐分比对） |
| S2-1 | 手动重拍 201，旧条变 SUPERSEDED，新条 ACTIVE |
| S2-2 | 重拍缺 `reason` → 400 `VALIDATION_FAILED`（detail.field=reason） |
| S2-3 | 未锁定版本重拍 → 409 `RELEASE_NOT_LOCKED` |
| S2-4 | 审计含 `RELEASE_BASELINE_FREEZE` 与 `RELEASE_BASELINE_REFREEZE` |
| S3-1 | 加一个成员后 diff `added` == 1，`removed` == 0 |
| S3-2 | 移除一个成员后 diff `removed` == 1 |
| S3-3 | 改 estimate_days 后 diff `changed` 命中 `field=estimate_days` 且 before/after 正确 |
| S3-4 | 无改动时 diff 三数组全空、summary 全 0 |
| S3-5 | `against=` 另一条 baseline 时按两条快照比较 |
| S4-1 | 锁后经变更单 apply 的改动出现在 diff，且 `changeCode` 等于该变更单号 |
| S4-2 | 未 apply 的变更单不出现在 diff（只有生效才算数） |
| S5-1 | 锁后直接 `PUT /requirements/{id}` 仍 409 `RELEASE_LOCKED`（基线不成为绕过口） |
| S6-1 | 厂商 A 与厂商 B 读同一版本基线，items 行数不同且互不含对方 |
| S6-2 | 跨租户读基线 → 404 |
| S6-3 | `dev` 调重拍 → 403（缺 `release:plan`） |
| S7-1 | 导出行数 == items 数，表头与页面列逐字符串相等 |
| S7-2 | XLSX 带水印（页脚含基线 code 与生成时间） |
| S7-3 | 导出与页面同一份快照（改一条成员后导出仍是旧快照，直到重拍） |
| S8-1 | `make baseline-verify` ≥24 条且 teardown 双口径残留 0 |
| S8-2 | 既有门禁全绿（platform / negative / access / rbac / release-flow / gate-order / change / collab / pdr / pool-ops / editability / automation / demo-reset / lint） |

## 9. 明确不做

- 不做「基线对比的多版本可视化时间轴」、不做「基线级审批」、不做「按人/域切片导出」。
- 不做 `release` 之外的基线（如按迭代/按域拍基线）。
- 不修改既有版本锁定语义（锁后 PUT 仍 409）。

## 10. 实施切分

| 阶段 | 内容 | 归属 |
|---|---|---|
| A | 迁移 V24 + `ReqBaseline*` 实体/查询/服务/控制器 + `ReleaseService.lock()` 挂钩 + 差异与 hash + 导出 | 后端子代理 |
| B | `scripts/baseline-verify.sh`（S1–S7，≥24 条）+ `scripts/tests/baseline/_lib.sh` + `Makefile baseline-verify` | 门禁子代理 |
| C | 计数同步（demo-reset / gate-fixture / rbac s0.s2 / platform-verify）、全量门禁复跑、截图、文档（DEMO-BY-ROLE §4.13、DELIVERED-MODULES §19、memory） | Lead |

# 测试遗留缺陷处置登记（r55）：契约与验收

> 基线：`main = c277249`（r54 合回后）、Flyway 最高 31、页 41 / 功能码 64 / 动作 92 / 每角色 197 / 授权 2167。
> 业务来源：`GAP-ANALYSIS-zhongchuan.md` 测试 §4「遗留缺陷处置措施」— P1 最后一项。

## 1. 一句话目标

把「版本发出去时还没关的缺陷」变成**有归属、有期限、有结案条件**的登记项：每条遗留缺陷必须选一种处置措施（立刻修复 / 顺延到某版本 / 豁免放行），写清原因与关闭条件，到期未关自动进提醒并在列表标逾期。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 缺陷状态机 | `NEW → IN_PROGRESS → PENDING_VERIFY → CLOSED`，可 `reopen` | `platform-contract/.../StateTables.java:91-98` |
| 缺陷与版本 | 有 `defect.release_id`（生产缺陷强制要求版本） | `deliver-service/.../defect/DefectService.java:101-120` |
| 版本状态 | `PLAN / LOCKED / PUBLISHED`（发布后不可改成员） | `req-service/.../release/ReleaseService.java:59-64` |
| 遗留处置 | **零实现**（全仓 `grep -rniE "legacyDefect\|遗留缺陷\|处置措施"` 无命中） | 本轮新建 |
| 通知 | `NotificationWriter.send(userId,type,title,content,bizType,bizId)` 可复用 | `RequirementFollowService.java:114-126` |
| 动作码 | `defect.action.{create,assign,handle,resolve,verify,reopen,close}` | `ActionRegistry.java:167-173` |

## 3. 数据模型（迁移 V32）

### 3.1 `defect_disposition`

| 列 | 类型 | 说明 |
|---|---|---|
| `id` | BIGINT UNSIGNED PK | |
| `tenant_id` / `defect_id` / `release_id` | BIGINT | 缺陷所在版本（登记时从 defect 复制，之后不随缺陷改） |
| `measure` | VARCHAR(16) | `FIX_NOW` / `DEFER_TO_RELEASE` / `WAIVE` |
| `target_release_id` | BIGINT NULL | 仅 `DEFER_TO_RELEASE` 必填 |
| `reason` | VARCHAR(500) | 必填；`WAIVE` ≥10 字 |
| `closing_condition` | VARCHAR(300) | 必填：什么条件满足就能关 |
| `due_date` | DATE | 必填：期望关闭日期 |
| `status` | VARCHAR(16) | `ACTIVE` / `CLOSED` / `SUPERSEDED` |
| `active_key` | TINYINT NULL 生成列 | `IF(status='ACTIVE', 1, NULL)`，配 `uk_disp_active (tenant_id, defect_id, active_key)` 保证「一缺陷一在案处置」 |
| `created_by` / `closed_by` | BIGINT | |
| `created_at` / `updated_at` / `closed_at` | DATETIME(3) | |
| `version` | INT | 乐观锁 |

索引：`uk_disp_active`、`idx_disp_release (tenant_id, release_id, status)`、`idx_disp_due (tenant_id, status, due_date)`。无 FK。

## 4. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/defects/legacy?releaseId=&measure=&status=&overdue=true` | 遗留缺陷列表（缺陷 + 当前处置；未登记的 `disposition: null`） |
| GET | `/defects/legacy/summary?releaseId=` | 汇总：`total/pending/fixNow/defer/waive/overdue` |
| POST | `/defects/{id}/disposition` | 登记处置（body：`measure, reason, closingCondition, dueDate, targetReleaseId?`）201 |
| PUT | `/defects/dispositions/{id}` | 修改（仅 `ACTIVE`；`measure` 变更按新规则重校）200 |
| POST | `/defects/dispositions/{id}/close` | 人工结案（body `note` 可选）200 |
| GET | `/defects/{id}/dispositions` | 该缺陷的处置历史（含已 `SUPERSEDED`/`CLOSED`） |

列表与汇总字段：`defect{id,code,title,severity,priority,status,handlerId,foundAt,releaseId}` + `disposition{id,measure,reason,closingCondition,dueDate,targetReleaseId,targetReleaseCode,status,overdue,createdAt}`。

## 5. 规则（服务端强制）

- **R1 版本门**：只能对**已发布版本**（`release.status = PUBLISHED`）里的**未关闭**缺陷登记；否则 409 `RELEASE_NOT_PUBLISHED`（`detail.releaseStatus`）/ 409 `DEFECT_ALREADY_CLOSED`。
- **R2 唯一在案**：同一缺陷同时只能有一条 `ACTIVE`；重复登记 409 `DISPOSITION_EXISTS`（`detail.dispositionId`），需先结案或改处置。
- **R3 措施枚举与目标版本**：`measure` 非法 400 `VALIDATION_FAILED`（`detail.allowed`）；`DEFER_TO_RELEASE` 必须给 `targetReleaseId` 且该版本未发布且 ≠ 当前版本（400 `TARGET_RELEASE_INVALID`）。
- **R4 豁免门槛**：`WAIVE` 的 `reason` ≥10 字、`closingCondition` 必填；**P0/P1 不允许豁免**（409 `WAIVE_FORBIDDEN_SEVERITY`，`detail.severity`）。
- **R5 缺陷关闭联动**：缺陷被 `close`/`verify_pass` 关闭时，其 `ACTIVE` 处置自动 `CLOSED`，审计 `DEFECT_DISPOSITION_AUTO_CLOSED`。
- **R6 逾期与提醒**：`dueDate < 今天` 且 `status=ACTIVE` → `overdue=true`；每日 09:30（与既有定时任务同批）扫一次，给 `handler_id`（空则 `reporter_id`）发 `DEFECT_DISPOSITION_OVERDUE` 通知，同一天同处置只发一次。
- **R7 审计**：`DEFECT_DISPOSITION_CREATE/UPDATE/CLOSE/AUTO_CLOSED` 四类，均落 `audit_log`（bizType `DEFECT_DISPOSITION`）。
- **R8 隔离与权限**：写用 `defect.action.disposition`（=新动作）；读用 `defect:report`；厂商账号只见本厂商缺陷；域/项目隔离沿用 `ScopedJdbc`/`ScopeSql` 既有单点（`/*scope:d*/`）。

## 6. 权限与计数

- 新增动作 **`defect.action.disposition`**（menu `defect.list`，功能码 `defect:handle`），PLATFORM_ADMIN/PMO/QA ALLOW，DEV RESTRICTED，其余 DENY。
- 计数（预期）：页 41（不变）/ 功能码 64（不变）/ 动作 **93** / 每角色 **198** / 授权 **2178** / ACTION 格 **1023** / Flyway **32**。以实测为准，若不同须同步全部脚本常量。

## 7. 演示数据（`make platform-demo-reset` 后）

- 新增已发布版本 `DEMO-REL-2`「演示版本 2026-11（已发布）」（`status=PUBLISHED`、`released_at` = 昨天、域 ORD、`gate_mode=NORMAL`）。
- 三个遗留缺陷（均挂 `DEMO-REL-2`、`status=IN_PROGRESS`）：
  - `DEMO-D-1`（P2）→ 处置 `WAIVE`，`due_date` 昨天 → **逾期**样本；
  - `DEMO-D-2`（P2）→ 处置 `DEFER_TO_RELEASE`，目标 `DEMO-REL-1`；
  - `DEMO-D-3`（P3）→ **未登记**，用来演示「待登记」。
- 汇总应得：`total=3 / pending=1 / defer=1 / waive=1 / overdue=1`。
- **注意**：这会把演示的「版本 1」变成「版本 2」、「缺陷 3」变成「缺陷 6」，`DemoResetService` 的不变量与 `platform-demo-reset.sh` 的计数断言必须同步（这是本轮已知的连锁改动）。

## 8. 验收（可执行，`make legacy-defect-verify`）

- S1 登记正向：已发布版本 + OPEN 缺陷 → 201；再登记同缺陷 → 409 `DISPOSITION_EXISTS`。
- S2 版本门/关闭门：PLAN 版本缺陷 → 409 `RELEASE_NOT_PUBLISHED`；已 CLOSED 缺陷 → 409 `DEFECT_ALREADY_CLOSED`。
- S3 措施校验：非法 measure → 400 + `detail.allowed`；`DEFER` 缺目标版本 → 400 `TARGET_RELEASE_INVALID`；目标版本已发布 → 400。
- S4 豁免门槛：`WAIVE` 原因 5 字 → 400；P0/P1 `WAIVE` → 409 `WAIVE_FORBIDDEN_SEVERITY`。
- S5 关闭联动：`close` 缺陷 → 处置 `CLOSED` + 审计 `DEFECT_DISPOSITION_AUTO_CLOSED`；再登记 → 409。
- S6 逾期与提醒：`due_date` 昨天 → 列表 `overdue=true`、summary `overdue=1`；`reminder-scan` 后通知数 +1，重复扫不重复发。
- S7 隔离与权限：vendor1 只见本厂商遗留缺陷；dev1 登记 → 403；qa1 登记 → 201。
- S8 自检与清理：断言数 ≥30、teardown 双口径残留 0、`--static-only` 静态清单通过。
- 既有 21 套门禁不回归（platform 208 / negative 132 / access 219 / rbac 113 / collab 257 / pdr 66 / pool 33 / pool-query 43 / baseline 34 / project 36 / retro 48 / custom-field 46 / release-flow 44 / release-order 32 / change 46 / gate-order 21 / editability 30 / automation 40 / sprint 38 / lint 25 / demo-reset 80+）。

## 9. 明确不做

- 不做「自动延期」或「按缺陷严重度自动定 due」；不把豁免做成审批单（一期用动作码 + 审计；需要审批时另立需求）。
- 不改缺陷状态机（`DEFECT` 五态不变）；遗留处置是缺陷的**附属记录**，不是新单据。
- 不做批量导入/导出遗留台账（列表导出可复用缺陷导出）。

## 10. 实施切分

- **A 后端**（`be-legacy`）：V32、`deliver-service/.../defect/disposition/*`、接口、R1–R8、提醒任务、单测。
- **B 门禁**（`qa-legacy`）：`scripts/legacy-defect-verify.sh` + `_lib.sh` + `Makefile` 目标。
- **C 前端**（`fe-legacy`）：缺陷列表「遗留处置」页签、缺陷详情处置卡片（登记/改/结案）、汇总 KPI。
- **D Lead 集成**：计数同步、既有门禁复跑、截图、文档、提交与合回。

## 11. 契约裁决与落地偏差（Lead，2026-12-02）

| # | 缺口 | 裁决 | 理由 |
|---|---|---|---|
| G1 | 提醒扫描入口未定 | **`POST /defects/legacy/reminder-scan`**（PLATFORM_ADMIN/PMO，返回 `{scanned,reminded}`），与每日 09:30 定时任务共用同一 Service 方法 | 与 r51 复盘的 `reminder-scan` 风格一致；不用 `/internal/`，因为门禁与演示都要能直接调 |
| G2 | 列表是否含已关闭 | 默认**只返回未关闭**，`includeClosed=true` 才含已关闭；`disposition:null` = 未登记 | 遗留列表的用途是催结案，关闭项默认是噪音 |
| G3 | 演示缺陷码撞码 | 改用 **`DEMO-D-04/05/06`**（现有 Fixture 已占 `DEMO-D-01..03`） | `uk_defect_code` 会直接插入失败 |
| G4 | WAIVE 两个 400 无码 | `WAIVE_REASON_TOO_SHORT` / `WAIVE_CLOSING_REQUIRED` | 前端要按码给提示 |
| G5 | PUT 非 ACTIVE | 409 `DISPOSITION_NOT_ACTIVE` | 与「在案才能改」一致 |
| G6 | 已关闭缺陷再登记 | 优先 `DEFECT_ALREADY_CLOSED` | 比 `DISPOSITION_EXISTS` 更具体，便于用户理解 |
| G7 | 只有一个人 PUBLISHED 版本 | 门禁**自建**第二个 PUBLISHED 版本夹具（SQL 建 + 带 tag 清理）；R3 必须真判 `release.status='PUBLISHED'` 而非只看 id | 否则「目标等于当前版本」和「目标已发布」两条验不出区别 |
| G8 | summary 语义 | `{total,pending,fixNow,defer,waive,overdue}`；`total` 含未登记，`pending` = 未登记数 | §7 的 3/1/1/1/1 需要这个口径 |
| G9 | 计数断言归口 | `legacy-defect-verify` 不做源码/DB 计数断言，计数由 `platform-verify` + `rbac-verify` 统一核 | 后端未就绪时 `--static-only` 仍应可用 |
| G10 | 厂商隔离口径 | 遗留列表按 `defect.vendor_id` 判（不叠 release 的派生厂商），否则 vendor1 会因版本不可见而得 0 行 | 缺陷本身就是厂商维度的行 |

集成时同步的常量（Lead 负责）：`scripts/platform-demo-reset.sh` 的 缺陷 3→6、版本 1→2、`vendorAVisible`/`vendor1` 可见 3、以及 `DemoFixture`/`DemoResetService` 的不变量；`scripts/tests/legacy/_lib.sh` 的演示常量与扫描候选收敛为上面那一条。

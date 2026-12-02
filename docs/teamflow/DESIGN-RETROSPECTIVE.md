# 复盘模块（Project Retrospective）：契约与验收

> 本轮：R51（GAP 缺口 C / P0-3）。基线 `main = 39e3c04`（R50 合回后），Flyway 最高 **26**，本轮用 **V27**。
> 依据：业务需求文档 §3「项目复盘」5 条 + GAP-ANALYSIS-zhongchuan §2.9。交付方式：TeamFlow 宿主 `subagents` 注册表为空 → 离线 Agent Teams（`be-retro` 后端 / `qa-retro` 门禁 / `fe-retro` 前端）+ Lead 集成，门禁不降级。

## 1. 一句话目标

让「一个版本上线完 / 出了一次线上故障」之后能立刻开一张复盘单：关联项目·需求·版本·故障，写清目标与实际、亮点、问题根因、风险与改进措施；每条改进措施有责任人/截止/验证方式，到期提醒、逾期升级，并且能从需求与版本反查到它。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 复盘本体 | 全仓零实现 | `grep -rn "retrospective\|Retrospective\|复盘"` 在 java/sql/ts/vue 全 0 命中 |
| 自定义字段 | 已有 R50 的 6 个 bizType | `req-service/src/main/java/com/example/req/customfield/CustomFieldRules.java:33` |
| 附件 | 已有 `/attachments` + 5 个 bizType | `req-service/src/main/java/com/example/req/attachment/AttachmentService.java:53-55` |
| 通知 | `NotificationWriter.send(userId, type, title, content, bizType, bizId)`（best-effort REQUIRES_NEW） | `req-service/src/main/java/com/example/req/requirement/RequirementFollowService.java:114-126` |
| 定时任务 | 已有 `@Scheduled` 基础设施 | `req-service/src/main/java/com/example/req/integration/{jenkins,gitlab,sonar}/*PollingJob.java` |
| 需求/版本/缺陷 | 齐备 | `requirement` / `release` / `defect` 表 |

## 3. 数据模型（迁移 V27）

### 3.1 `retrospective`

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT UNSIGNED PK | |
| tenant_id | BIGINT NOT NULL | |
| code | VARCHAR(32) NOT NULL | `RTO-<n>`，租户内唯一 `uk_retro_code` |
| type | VARCHAR(16) NOT NULL | `PHASE`（阶段性/大版本）/ `INCIDENT`（故障事件） |
| title | VARCHAR(200) NOT NULL | |
| project_id | BIGINT NULL | 关联项目（R49），可为空 |
| release_id | BIGINT NULL | 关联版本，`PHASE` 必填 |
| trigger_reason | VARCHAR(32) NOT NULL | `BIG_RELEASE` / `ROLLBACK` / `P0_DEFECT` / `P1_DEFECT` / `MANUAL` |
| status | VARCHAR(16) NOT NULL | `DRAFT` → `IN_PROGRESS` → `REVIEWING` → `CLOSED`（`CANCELLED` 旁路） |
| owner_user_id | BIGINT NOT NULL | 复盘负责人 |
| objective | TEXT NULL | 目标（计划） |
| actual | TEXT NULL | 实际（结果） |
| highlights | TEXT NULL | 亮点 |
| problems | TEXT NULL | 问题与根因 |
| risks | TEXT NULL | 风险登记 |
| incident_scope | TEXT NULL | 故障影响范围（`INCIDENT` 必填） |
| created_by / created_at / updated_at / version | 标准 | |

### 3.2 `retro_requirement`（复盘 × 需求，多对多，双向反查用）

`(retro_id, requirement_id)` 复合 PK；`release` 侧反查走 `retrospective.release_id`。

### 3.3 `retro_action`（改进措施闭环）

| 列 | 说明 |
|---|---|
| id / tenant_id / retro_id | |
| seq | 单内序号，`(retro_id, seq)` 唯一 |
| content | 措施内容（必填） |
| owner_user_id | 责任人（必填） |
| due_date | 截止（必填，不得早于今天） |
| verify_method | 验证方式（必填） |
| status | `OPEN` / `DOING` / `DONE` / `VERIFIED` / `CANCELLED` |
| reminder_sent_at / escalated_at | 提醒与升级留痕（幂等用） |
| completed_at / verified_by / verified_at | |

### 3.4 自定义字段与附件复用（不新建表）

- 自定义字段：`CustomFieldRules` 白名单加 **`RETROSPECTIVE`**，`bizId = retrospective.id`；复盘表单里渲染 `GET /custom-fields/effective?bizType=RETROSPECTIVE`。
- 附件：`AttachmentService` 白名单加 **`RETROSPECTIVE`**（故障报告/影响范围截图），`INCIDENT` 类型提交到 `REVIEWING` 前必须至少 1 个附件。

## 4. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/retrospectives` | 列表：`type` / `status` / `projectId` / `releaseId` / `ownerUserId` / `overdue` 筛选，分页 |
| POST | `/retrospectives` | 建单：`type/title/projectId/releaseId/triggerReason/ownerUserId/requirementIds[]`；返回 `code` |
| GET | `/retrospectives/{id}` | 详情：主表 + `requirements[]` + `actions[]` + `actionStats{total,open,done,verified,overdue}` + `customFields` + `attachments` |
| PUT | `/retrospectives/{id}` | 改正文五段（`objective/actual/highlights/problems/risks/incidentScope`）+ 标题/负责人；`CLOSED` 后 409 `RETRO_CLOSED` |
| POST | `/retrospectives/{id}/actions` | 加改进措施；`CLOSED` 后 409 |
| PUT | `/retrospectives/{id}/actions/{actionId}` | 改内容/责任人/截止/验证方式/状态；`VERIFIED` 需 `retro.action.verify` |
| DELETE | `/retrospectives/{id}/actions/{actionId}` | 仅 `OPEN` 且未提醒过可删 |
| POST | `/retrospectives/{id}/transitions` | `{action: "start"\|"submit_review"\|"close"\|"cancel"}`；`close` 要求全部措施 `DONE/VERIFIED/CANCELLED`，否则 409 `RETRO_ACTIONS_OPEN`（detail 带未完成 seq 列表） |
| GET | `/release/{releaseId}/retrospectives` | 版本反查 |
| GET | `/requirements/{id}/retrospectives` | 需求反查（详情页「复盘」tab 用） |

## 5. 服务端规则（可抄成 PRD 验收）

- **R1 触发条件**：`PHASE` 必须带 `releaseId` 且 `triggerReason ∈ {BIG_RELEASE, MANUAL}`；`INCIDENT` 必须 `triggerReason ∈ {ROLLBACK, P0_DEFECT, P1_DEFECT, MANUAL}`，且若填了 `requirementIds`，至少一条关联 P0/P1 缺陷或该需求近期被回滚；不满足 → 400 `RETRO_TRIGGER_NOT_MET`（detail 说明缺什么）。
- **R2 关联完整性**：`projectId/releaseId/requirementIds[]` 必须同租户可见（越权 404，与既有口径一致）；`requirementIds` 去重、上限 50。
- **R3 状态机**：`DRAFT →start→ IN_PROGRESS →submit_review→ REVIEWING →close→ CLOSED`；`CANCELLED` 只能从 `DRAFT/IN_PROGRESS` 进；`CLOSED` 后正文与措施只读（改 → 409 `RETRO_CLOSED`）。
- **R4 措施闭环**：`close` 前所有措施必须 `DONE|VERIFIED|CANCELLED`；`VERIFIED` 需 `retro.action.verify` 权限；`due_date` 不得早于创建日。
- **R5 到期提醒与升级**（定时任务 `RetroActionReminderJob`，每日 08:40 Asia/Shanghai）：
  - 提前 **3 天**提醒责任人（`type=RETRO_ACTION_DUE_SOON`，`reminder_sent_at` 幂等，同一条只发一次）；
  - **逾期**当天再提醒责任人 + 通知 PMO 角色（`type=RETRO_ACTION_OVERDUE`，`escalated_at` 幂等）；
  - 提醒失败不影响主流程（复用 `NotificationWriter` best-effort）。
- **R6 故障附件**：`type=INCIDENT` 且 `triggerReason ∈ {ROLLBACK, P0_DEFECT, P1_DEFECT}` 时，`submit_review` 前必须 ≥1 个 `RETROSPECTIVE` 附件，否则 409 `RETRO_INCIDENT_REPORT_REQUIRED`。
- **R7 自定义字段必填**：`POST /retrospectives` 时按 `GET /custom-fields/effective?bizType=RETROSPECTIVE` 校验必填（缺 → 400 `FIELD_REQUIRED`，与 R50 同码）。
- **R8 审计**：建单/状态流转/措施增删改/关闭各写 `audit_log`（`RETRO_CREATE` / `RETRO_STATUS` / `RETRO_ACTION_*`）。

## 6. 权限与计数（目标值，以实测为准）

- 新页：`retrospectives`（菜单「协作 → 项目复盘」，`route_name=retrospective-list`，功能码 `retro:view`），页数 **40 → 41**。
- 新功能码：`retro:view`、`retro:manage`（功能码 62 → **64**）。
- 新动作：`retro.action.create` / `retro.action.manage` / `retro.action.verify`（动作 86 → **89**）。
- 每角色 = 功能码 + 页 + 动作 = 64 + 41 + 89 = **194**；授权行 194 × 11 = **2134**。
- 角色：PLATFORM_ADMIN / PMO 全权；PRODUCT、SUB_BUSINESS_LEADER 可建与改；DEV/QA 可看可提交自己的措施进度；VENDOR_PM 只读本人相关复盘。

## 7. 演示数据（`make platform-demo-reset` 之后）

- `RTO-DEMO-1`：`PHASE`，关联 `DEMO-REL-1` 与 3 条需求，状态 `IN_PROGRESS`，负责人 pm，4 条改进措施（2 OPEN / 1 DONE / 1 逾期 OPEN，用于演示提醒与升级）。
- `RTO-DEMO-2`：`INCIDENT`（`P0_DEFECT`），关联 `DEFECT-*` 与 2 条需求，状态 `REVIEWING`，1 个故障报告附件、3 条措施。
- 5. 一个自定义字段（`retro_impact_level`，SELECT 3 选项）挂在 `RETROSPECTIVE` 上，证明字段可扩展。

## 8. 验收（`scripts/retro-verify.sh` ≥ 30 条）

- S1 建单与触发条件（PHASE 缺 release 400 / INCIDENT 缺 reason 400 / 正常 201 + code 格式 / 关联越权 404 / requirementIds 去重）
- S2 正文五段与自定义字段（PUT 五段往返一致 / 自定义字段必填 400 / effective 生效）
- S3 状态机（start / submit_review / close 前置未满足 409 `RETRO_ACTIONS_OPEN` / CLOSED 后 409 / cancel 只允许 DRAFT·IN_PROGRESS）
- S4 措施闭环（增删改 / VERIFIED 需权限 / 逾期与 D-3 提醒只发一次 / `reminder_sent_at`·`escalated_at` 留痕）
- S5 附件（INCIDENT 无附件 submit_review 409 `RETRO_INCIDENT_REPORT_REQUIRED` / 上传后通过 / 越权 404）
- S6 双向反查（`/release/{id}/retrospectives` 与 `/requirements/{id}/retrospectives` 与详情一致）
- S7 隔离与权限（跨租户 404 / vendor 越权 404 / 无 `retro.action.verify` 403）
- S8 负向自检 3 条 + teardown 双口径残留 0

## 9. 明确不做

- 不做复盘模板市场、不做甘特/纪要 AI 生成、不做多轮复盘嵌套、不做跨租户复盘、不做附件在线预览。
- 不改既有需求/版本/缺陷状态机；复盘只是旁挂与反查。

## 10. 实施切分

- **A 后端（`be-retro`）**：V27 迁移、`req/retrospective/` 包（Entity/Repository/Service/Controller/Views/Errors/Rules/ReminderJob）、自定义字段与附件白名单扩展、`MenuRegistry`/`ActionRegistry`/`PermissionRouteTable`/`RbacSeeder` 注册、`DemoFixture`/`DemoResetService` 演示数据、单测 ≥20。
- **B 门禁（`qa-retro`）**：`scripts/retro-verify.sh` + `scripts/tests/retro/_lib.sh` + `Makefile retro-verify` 目标，≥30 条。
- **C 前端（`fe-retro`）**：`web/src/api/retrospectives.ts`、`web/src/views/retro/{RetroListView,RetroDetailView}.vue`、需求详情与版本详情「复盘」tab、路由与导航注册。
- **D Lead 集成**：计数同步（脚本常量）、全量门禁复跑、截图、文档、提交与合回。

## 11. 实现落地与集成裁决（2026-12-02）

> 本节记录「契约 → 实现」的实际差异与集成期裁决；**以本节为准**覆盖上文冲突处。实现方：`be-retro`（后端）/ `qa-retro`（门禁）/ `fe-retro`（前端），Lead 集成。

### 11.1 表结构实际落地（V27）

- `retrospective` 额外两列 **`domain_id` / `vendor_id`**：`DataScope` 行级隔离需要冗余列，否则每次查询都要 join 版本/需求才能判可见域。
- `retro_requirement` 额外一列 **`tenant_id`**：`TableReset.purge()` 要求表带 `tenant_id`，否则 `platform-demo-reset` 清不干净。
- 额外索引：`idx_retro_project` / `idx_retro_status` / `idx_retro_domain` / `idx_retro_req_req` / `idx_retro_action_owner`。
- Flyway 实测最高 **27**。

### 11.2 接口增补

- `POST /retrospectives` **直接接收 `incidentScope`**（INCIDENT 原子建单，不要求「建完再 PUT」）。
- 列表行（`GET /retrospectives`）每行嵌套 **`actionStats{total,open,done,verified,cancelled,overdue}`**，逾期 KPI 一次拿准。
- 详情返回 **`allowedTransitions`**（展示用；权威判定仍是 `POST …/transitions` 内的状态机校验，门禁交叉验两者一致）。
- **`POST /retrospectives/reminder-scan`**（PLATFORM_ADMIN + PMO）→ `{scanned, reminded, escalated}`，与定时任务共用同一 Service 方法。
- 反查路径 canonical 用**复数**：`GET /releases/{releaseId}/retrospectives`、`GET /requirements/{requirementId}/retrospectives`；单数 `/release/{id}/retrospectives` 保留为兼容别名（同一 handler，均 200）。
- 自定义字段值**不在建单请求里**：建单后 `PUT /custom-fields/values?bizType=RETROSPECTIVE&bizId={id}`；R7 必填校验仍在建单时执行。

### 11.3 错误码定稿

`INVALID_RETRO_TYPE`(400) / `INVALID_TRIGGER_REASON`(400) / `RETRO_TRIGGER_NOT_MET`(400, `detail.reason`) / `RETRO_RELEASE_REQUIRED`(400) / `RETRO_INCIDENT_SCOPE_REQUIRED`(400) / `RETRO_ACTIONS_OPEN`(409, `detail.openSeqs[]`) / `RETRO_CLOSED`(409) / `RETRO_INCIDENT_REPORT_REQUIRED`(409) / `RETRO_ACTION_REMINDED`(409, `detail.reminderSentAt`) / `RETRO_ACTION_NOT_DELETABLE`(409) / `RETRO_NOT_ALLOWED`(403) / 状态流转非法复用 `ILLEGAL_TRANSITION`(409, `detail.from`/`detail.action`)。

### 11.4 语义定稿

- **逾期口径（单一函数）**：`dueDate < 今天` 且 `status NOT IN (DONE, VERIFIED, CANCELLED)`；列表 `overdue=true`、`actionStats.overdue`、提醒与升级三处共用。
- **D-3 提醒**：`due_date = today + 3` 且 `reminder_sent_at IS NULL`（精确右边界，不是「≤3 天」）；逾期当天提醒责任人 + 通知 PMO，`escalated_at` 幂等。
- **R6** 只对 `triggerReason ∈ {ROLLBACK, P0_DEFECT, P1_DEFECT}` 生效；`MANUAL` 的事故复盘不要求附件。
- **措施验证**：`DONE → VERIFIED` 需要 `retro.action.verify`，且当前状态必须已是 `DONE`（禁止跳级）。
- **日期约束**：措施 `dueDate` 新增时不早于今天、更新时不早于该措施 `created_at`。
- **删除措施**：仅 `OPEN` 且未发过提醒；否则 `RETRO_ACTION_NOT_DELETABLE` / `RETRO_ACTION_REMINDED`。
- **CLOSED 后**：正文、措施增删改、流转一律 409 `RETRO_CLOSED`；附件仍可下载。

### 11.5 权限与计数定稿（实测 tenant 1）

| 指标 | 值 |
|---|---|
| 页面 | **41**（新增 `retrospectives`，功能码 `retro:view`） |
| 功能码 | **64**（新增 `retro:view` / `retro:manage`） |
| 动作 | **90**（新增 `retro.action.create` / `manage` / `verify` / `submit`） |
| 每角色授权行 | **195**（64 + 41 + 90） |
| `sys_role_permission`（t1） | **2145**（11 × 195） |
| 分布（t1） | FUNCTION **704** / MENU **451** / ACTION **990** |
| Flyway | **27** |

- `retro.action.submit` 绑 `retro:view`，因此 **11 个角色 submit 全 ALLOW**（含 BUSINESS/MGMT/OPS/SUB_BUSINESS），不局限于 DEV/QA/厂商：VENDOR_PM 对 `retro:manage` 是 DENY，必须挂一个它 ALLOW 的功能码；「只能改本人措施」由服务层按 `ownerUserId` 再判。
- `PUT /retrospectives/{id}/actions/{actionId}` 的路由是**页级**（`page("retrospectives")`），授权在服务层：`manage` 或（`submit` 且 `ownerUserId == 当前用户`）；正文 `PUT` 与 `transitions` 仍需 `manage`。

### 11.6 演示数据定稿

- `RTO-DEMO-1`：PHASE / `BIG_RELEASE` / `IN_PROGRESS` / 负责 pm / 4 条措施（含 1 条**已逾期**，用于演示提醒与升级）。
- `RTO-DEMO-2`：INCIDENT / **`P1_DEFECT`**（演示缺陷 `DEMO-D-01` 本身是 P1，改 P0 会与演示缺陷数据矛盾）/ `REVIEWING` / 1 个故障报告附件 / 3 条措施。
- 自定义字段 `retro_impact_level`（SELECT 3 选项，bizType `RETROSPECTIVE`）。
- 关联需求 5 条；`RTO-DEMO-*` 是固定 code，生产 code 自增 `RTO-<n>`，格式断言 `^RTO-(DEMO-[0-9]+|[0-9]+)$`。

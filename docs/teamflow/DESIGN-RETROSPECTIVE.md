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

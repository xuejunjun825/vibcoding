# 迭代增强（r53）：契约与验收

> 本轮是什么：给流水线 PRD 阶段的输入材料（不是最终 PRD）。基线 `main = 700b12c`（r52 合回后）、Flyway 最高 **V29**、页 **41** / 功能码 **64** / 动作 **90** / 每角色 **195** / 授权 **2145**。
> 业务来源：`GAP-ANALYSIS-zhongchuan.md` 剩余中等缺口 —— 「迭代：需求↔迭代直接关联、燃尽图、资源日历与冲突」。

## 1. 一句话目标

需求能直接挂进迭代（不再只能靠任务间接关联），迭代有完整生命周期与燃尽图，资源日历按人按日暴露超容量冲突。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 迭代表 | 已有 `sprint(id, tenant_id, release_id, name, goal, start_date, end_date, capacity_days, status)` | `V1__platform_schema.sql:469-486` |
| 迭代接口 | 仅有 `GET /sprints`、`POST /sprints`、`GET /sprints/{id}`、`GET /sprints/{id}/board`、`POST /sprints/{id}/close`；**没有** `PUT`、**没有** start、**没有**需求列表 | `deliver-service/src/main/java/com/example/deliver/sprint/SprintController.java:26-56` |
| 需求↔迭代 | `requirement` 无 `sprint_id`；只有 `task.sprint_id` 间接关联 | `V1__platform_schema.sql:488-509`、`RequirementEntity` 无该列 |
| 燃尽图 | 全仓 `grep -rn "burndown"` 零命中 | — |
| 资源日历 | 全仓 `grep -rn "resource.*calendar\|capacityHours"` 零命中 | — |
| 前端 | `web/src/views/deliver/IterationsView.vue`(417) + `IterationBoardView.vue`(312)，菜单 `协作/交付 → 迭代`（`pageCode: req.iteration`、`functionCode: task:manage`） | `web/src/layouts/nav.ts:125-133` |

## 3. 数据模型（迁移 V30）

只加一列，不建新表：

| 表 | 新增列 | 说明 |
|---|---|---|
| `requirement` | `sprint_id BIGINT NULL` | 需求当前所在迭代；NULL = 未排入迭代。加索引 `idx_req_sprint (tenant_id, sprint_id, status)`。information_schema 守卫 + PREPARE/EXECUTE，无 FK |

`sprint` 表不动（`release_id`/`goal`/`capacity_days`/`status` 已够用）。

## 4. 接口

### 4.1 deliver-service（迭代主体）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/sprints?releaseId=&status=` | 列表加 `status` 过滤（原 `releaseId` 保留） |
| PUT | `/sprints/{id}` | 改 `name/goal/startDate/endDate/capacityDays`；仅 `PLANNING` 可改，否则 409 `SPRINT_NOT_PLANNING` |
| POST | `/sprints/{id}/actions` | `{action:"start"}` → `ACTIVE`（同版本已有 ACTIVE 则 409 `SPRINT_ALREADY_ACTIVE`；无 release 的迭代不加此限制）；`{action:"close"}` → 复用既有 close 语义（未完成任务 409 `SPRINT_HAS_OPEN_TASKS`） |
| GET | `/sprints/{id}/requirements` | 该迭代需求列表（`code/title/type/status/priority/estimateDays/sprintId`），按 `priority,code` 排序 |
| GET | `/sprints/{id}/burndown?from=&to=` | 见 §5.1 |
| GET | `/resources/calendar?from=&to=&userId=` | 见 §5.2 |

### 4.2 req-service（需求侧归属）

| 方法 | 路径 | 说明 |
|---|---|---|
| PUT | `/requirements/{id}/sprint` | body `{sprintId: number \| null}`；`null` = 移出迭代。目标迭代必须存在且状态 ∈ {PLANNING, ACTIVE}，否则 409 `SPRINT_NOT_ASSIGNABLE`；需求终态（CLOSED/ACCEPTED_CLOSED/DONE）409 `REQUIREMENT_TERMINAL`；跨租户 404 `NOT_FOUND` |
| GET | `/requirements?sprintId=` | 列表新增该过滤条件（与既有 `phase/status/type/domainId/vendorId/projectId` 正交） |

需求视图（列表/详情/导出）新增 `sprintId`、`sprintName`（`LEFT JOIN sprint`，列表批量一条 JOIN，不做 N+1）。

## 5. 口径

### 5.1 燃尽图

- 窗口：`from`/`to` 缺省 = sprint `start_date`/`end_date`；**裁剪到 sprint 窗口**，超出部分忽略。
- 每天一行：`{date, idealRemainingHours, remainingHours, doneHours}`。
- `remainingHours` = 迭代内任务 `estimate_hours` 之和 − 当日 23:59 前已完成（`status='DONE'` 且 `updated_at <= date 23:59:59`）任务的 `estimate_hours` 之和；无任务归 0。
- `doneHours` = 当日累计已完成工时。
- `idealRemainingHours` = 首日总量 × (剩余天数 / 总天数)，保留 1 位小数，**线性递减到末日 0**。
- 空迭代：返回 `[]` + `reason: "SPRINT_HAS_NO_TASKS"`（不是 404）。

### 5.2 资源日历

- 行 = `(userId, date)`，列 = 日期；`userId` 缺省 = 当前租户全部有任务的人。
- `assignedHours` = 该人当天所有**未完成任务**（`status <> 'DONE'`）按 `start_date ~ due_date` 均摊到天（`estimate_hours / 天数`，保留 1 位）；缺 `start_date`/`due_date` 的任务按 `due_date` 当天全额计入（两者都缺则跳过并在 `skippedTaskIds` 里列出）。
- `capacityHours` 默认 **8**，可用配置项 `resource.daily.capacity`（`project`/租户级，缺省 8）覆盖。
- `conflicts[]` = `{userId, userName, date, assignedHours, capacityHours, taskIds[]}`，按 `date,userId` 升序；无冲突返回空数组。
- 无任务的日期不返回行（不铺满日历）。

## 6. 权限与计数

- 页面沿用 `req.iteration`（不新增页），功能码沿用 `task:manage`（不新增功能码）。
- 新增动作 **`req.action.sprint_assign`**（需求入/出迭代）：PMO/PLATFORM_ADMIN/PM ALLOW，DEV `RESTRICTED`（仅自己负责的需求），QA/VENDOR_PM DENY；挂 `req:deliver` 功能码。
- 计数将变为：页 **41**（不变）、功能码 **64**（不变）、动作 **91**（+1）、每角色 **196**、授权 **2156**（= 41×11 + 64×11 + 91×11，分布 451/704/1001）、Flyway **30**。
- 隔离：迭代列表/详情/需求列表/燃尽图/资源日历全部叠加既有 `ScopeSql`（域×厂商×项目），厂商账号只看得到自己承接需求所在的迭代；`/resources/calendar` 的 `userId` 不在可见范围时按空集返回（不 403）。

## 7. 演示数据（`make platform-demo-reset` 之后）

- `DEMO-SPRINT-1`（ACTIVE，挂 `DEMO-REL-1`，日期 2026-11-20 ~ 2026-12-10，容量 20 天）含 6 条需求 + 8 个任务（3 个 DONE）；
- `DEMO-SPRINT-2`（PLANNING，挂 `DEMO-REL-1`，日期 2026-12-11 ~ 2026-12-31，容量 15 天）空迭代（燃尽图 `[]` + reason）；
- 资源日历开箱 2 条冲突：`dev1` 在 2026-12-03 当天 9.5h（>8）、`dev2` 在 2026-12-04 当天 10h。

## 8. 验收（可执行，≥28 条）

**S1 迭代生命周期（6）**：create 201；PUT 改日期/容量 200；`start` 后 status=ACTIVE；同版本第二个 `start` 409 `SPRINT_ALREADY_ACTIVE`；`close` 有未完成任务 409 `SPRINT_HAS_OPEN_TASKS`、全 DONE 后 200 + status=CLOSED；`CLOSED` 后 PUT 409 `SPRINT_NOT_PLANNING`。

**S2 需求↔迭代（6）**：PUT 挂需求 200 + 详情 `sprintId/sprintName` 正确；列表 `?sprintId=` 只返回该迭代需求且条数与 `GET /sprints/{id}/requirements` 相等；移出（`null`）200 且列表回到 0；挂到 `CLOSED` 迭代 409 `SPRINT_NOT_ASSIGNABLE`；终态需求挂迭代 409 `REQUIREMENT_TERMINAL`；跨租户需求 404。

**S3 燃尽图（6）**：默认窗口 = sprint 窗口且逐日连续（末日 = end_date）；`idealRemainingHours` 首日 = 总工时、末日 = 0（误差 ≤0.1）；某日把任务置 DONE 后该日 `remainingHours` 下降且 `doneHours` 上升（前后对比断言）；`from/to` 裁剪生效（超出窗口不出现）；空迭代 `[]` + `SPRINT_HAS_NO_TASKS`；非本租户迭代 404。

**S4 资源日历与冲突（5）**：窗口内行数 = 有任务的人×天；`assignedHours` 与「任务工时均摊」手算一致（挑 1 人 1 天逐值比对）；超 8h 的那天出现在 `conflicts[]` 且 `taskIds` 与明细一致；`capacityHours` 可被配置项覆盖（改成 10 后同一数据不再冲突）；与明细同源（页面/接口两次调用逐值相等）。

**S5 权限与隔离（4）**：`dev1` 调 `PUT /requirements/{id}/sprint` 对非本人需求 403；`vpm1` 403；`qa1` 403；厂商账号的 `/sprints` 只返回含本厂商需求的迭代（条数 < admin）。

**S6 回归与清理（3）**：既有 18 套门禁全绿（逐个真跑，数字见下）；单测 `mvn -pl req-service -am test` 与 `mvn -pl deliver-service -am test` 全绿；teardown 双口径（id/tag）残留 0。

**S7 静态约定（2）**：所有新 SQL 只在 `V30__sprint_requirement.sql`；页面/功能码无新增（`MenuRegistry`/`PermissionMatrix` 的 41/64 不变），动作 +1 已同步脚本计数。

## 9. 明确不做

拖动甘特改期、跨迭代依赖、工时审批流、资源日历导出、迭代目标达成率报表、燃尽图历史快照（只按实时数据计算）。

## 10. 实施切分

- A 后端（deliver-service `sprint` 包 + req-service 需求归属）、B 门禁 `scripts/sprint-verify.sh`、C 前端（迭代详情需求列表/燃尽图/资源日历/需求详情迭代字段）+ Lead 集成与验收。

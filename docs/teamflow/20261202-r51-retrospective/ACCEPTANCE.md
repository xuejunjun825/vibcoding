# r51 项目复盘 · 验收记录

- 交付分支：`feat/retrospective`（从 `39e3c04`）
- 执行方式：**离线 Agent Teams**（TeamFlow `teamflow_start` 恒报「没有可用的子代理提供者（subagents 注册表为空）」，沿用用户既有授权，保留全部门禁与验收）
- 角色分工：`be-retro`（后端）、`qa-retro`（门禁）、`fe-retro`（前端）、Lead 集成与复验

## 1. 门禁（Lead 逐个真跑，2026-12-02）

| 门禁 | 结果 |
|---|---|
| `make retro-verify`（新增，48 条） | **48/48 exit 0**，teardown 双口径残留 0；`--static-only` 17/17 |
| `platform-verify` | 208/208 |
| `platform-test-negative` | 132/132 |
| `gate-order-verify` | 21/21 |
| `release-flow-verify` | 44/44 |
| `change-verify` | 46/46 |
| `access-verify` | 219/219 |
| `rbac-verify` | 113/113（含 s0 计数 41/64/90/195/2145/27、s2 逐格 451+990） |
| `collab-verify` | 257/257 |
| `pdr-flow-verify` | 66/66 |
| `pool-ops-verify` | 33/33 |
| `baseline-verify` | 34/34 |
| `project-model-verify` | 36/36 |
| `editability-verify` | 36/36（36 条、30 条可比） |
| `automation-verify` | 40/40 |
| `custom-field-verify` | 46/46 |
| `platform-demo-reset` | **80/80** |
| `lint` | 25/25 |
| 单测 `mvn -pl req-service -am test` | **639**（新增 RetroRulesTest 13 / RetroErrorsTest 7 / RetrospectiveServiceTest 18 / RetroScopeSqlTest 3） |

## 2. 契约裁决（已回写 `docs/teamflow/DESIGN-RETROSPECTIVE.md` §11）

1. **CLOSED 判定优先于「可删性」判定**：CLOSED 后对措施的任何写操作只返回 `409 RETRO_CLOSED`。
2. **措施四字段必填**：`content`/`ownerUserId`/`dueDate`/`verifyMethod`，缺任一 → `400 VALIDATION_FAILED` + `detail.field`。
3. **厂商可见性**：`owner_user_id = 本人` ∨ `EXISTS(retro_requirement ⋈ requirement WHERE assignee_vendor_id = 本人 vendor)`；列表/详情/附件上传全部叠加，越权 404，不放大范围。
4. **建单字段**：INCIDENT 必须具备 `incidentScope`；建单不收自定义字段值（值走 `PUT /custom-fields/values`），R7 必填在建单时校验。
5. **措施状态链式**：`OPEN→DOING→DONE→VERIFIED`，不许跳级（`DOING→VERIFIED` 400 `RETRO_ACTION_STATUS_INVALID`）。
6. **反查 canonical 用复数**（`/releases/{id}/retrospectives`、`/requirements/{id}/retrospectives`），单数为兼容别名。
7. **`retro.action.submit` 绑 `retro:view`**（11 角色全 ALLOW），「只能改本人措施」由服务层 `ownerUserId` 再判；`PUT …/actions/{id}` 路由是页级、授权在服务层。
8. **逾期口径单一函数**：`dueDate < 今天 且 status NOT IN (DONE, VERIFIED, CANCELLED)`。
9. **提醒语义**：D-3 天精确左界（`due_date = today + 3` 且未提醒过）；逾期当天提醒 + 升级 PMO，`reminder_sent_at`/`escalated_at` 幂等；手动入口 `POST /retrospectives/reminder-scan` 与定时任务共用 Service 方法。

## 3. 集成期修掉的真缺陷（非门禁问题）

| # | 缺陷 | 修法 |
|---|---|---|
| 1 | CLOSED 后删措施返回 `RETRO_ACTION_NOT_DELETABLE` 而非 `RETRO_CLOSED` | `deleteAction` 在 `requireWritable` 之后先判 `isClosed`（`RetrospectiveService.java:529-545`） |
| 2 | `POST …/actions` 缺 `verifyMethod` 仍 201 | 四字段必填 + `RetroErrors.validation(field)`（`:410-431`） |
| 3 | `VENDOR_PM` 能读全租户复盘 | `VENDOR_VISIBILITY` 谓词 + `ScopeSql` 的 `retrospective` 改 `DERIVED_VENDOR`，同一口径 |
| 4 | 建单省略 `ownerUserId` 时 NPE 500 | 省略时落到建单人（`:253`） |
| 5 | 厂商上传附件时 `No value supplied for __scopeUser` 500 | `ScopeSql.forTable` 对派生谓词补绑 `__scopeUser` |
| 6 | 复盘详情/措施只回 id，页面显示「#5」「#8785」「未关联」 | `SELECT_COLUMNS`/`ACTION_COLUMNS` 补 `LEFT JOIN` 取 `projectName`/`releaseCode`/`ownerName`/`verifiedByName`，前端优先显示名字 |

## 4. 演示验证（`platform-demo-reset` 之后）

- `/retrospectives`：2 张演示复盘（`RTO-DEMO-1` 阶段复盘/进行中/1 条逾期；`RTO-DEMO-2` 故障复盘/待评审），KPI 区 2 / 1 / 1。
- 详情：项目「订单中台」、版本「DEMO-REL-1」、负责人「产品经理-张」；五段正文、4 条措施（责任人姓名、1 条红色逾期）、关联需求 3 条。
- 需求详情 / 版本详情各有「复盘」tab，反查命中同一张单。
- 厂商 `vendor1` 列表 0 条（演示复盘未挂厂商承接需求，符合规则）、详情 404；跨租户 404。

## 5. 残留与已知边界

1. 厂商可见性谓词有**两处定义**（`RetrospectiveService.VENDOR_VISIBILITY` 位置参数 / `ScopeSql.DERIVED_VENDOR` 命名参数），改一处必须同步另一处（`RetroScopeSqlTest` 锁 `ScopeSql` 侧）。
2. 建单 `ownerUserId` 可省略（默认建单人）；若业务要求显式必填需再裁决。
3. 复盘对 `sprint/task/defect/release` 的项目隔离仍只做成员校验（这些表暂无 `project_id` 列，与 r49 遗留一致）。
4. 前端未做「提醒记录」可视化（只能从措施行的 `reminderSentAt` 看），契约 §9 列为不做项。

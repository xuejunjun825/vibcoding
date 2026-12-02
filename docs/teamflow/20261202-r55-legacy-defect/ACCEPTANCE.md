# r55 验收记录 · 测试遗留缺陷处置登记

- 分支：`feat/legacy-defect`（从 `c277249`）
- 交付：V32 `defect_disposition`、处置登记/修改/关闭/列表/汇总/扫描、前端「遗留处置」页与缺陷详情卡片
- 执行方式：TeamFlow 宿主 `teamflow_start` 仍报「没有可用的子代理提供者（subagents 注册表为空）」→ 按用户既有授权走离线 Agent Teams（be-legacy / qa-legacy / fe-legacy 并行，Lead 集成与验收）

## 1. 计数（tenant 1 实测）

| 项 | 值 |
|---|---|
| `sys_menu` | 41 |
| 功能码（FUNCTION） | 64 |
| `sys_action` | **93** |
| 每角色授权格 | **198**（64 FUNCTION + 41 MENU + 93 ACTION） |
| `sys_role_permission` | **2178**（11 × 198） |
| Flyway | **32** |

新增动作 `defect.action.disposition`：ADMIN/PMO/QA = ALLOW，DEV = RESTRICTED，VENDOR_PM = DENY（其余 DENY）。

## 2. 门禁（全部真跑）

| 门禁 | 结果 |
|---|---|
| `legacy-defect-verify`（新增，41 条 S1–S8） | **41/41** |
| platform-verify | 208/208 |
| platform-test-negative | 132/132 |
| access-verify | 219/219 |
| rbac-verify | 113/113 |
| collab-verify | 257/257 |
| pdr-flow-verify | 66/66 |
| pool-ops-verify | 33/33 |
| pool-query-verify | 43/43 |
| baseline-verify | 34/34 |
| project-model-verify | 36/36 |
| retro-verify | 48/48 |
| custom-field-verify | 46/46 |
| release-flow-verify | 44/44 |
| release-order-verify | 32/32 |
| change-verify | 46/46 |
| gate-order-verify | 21/21 |
| editability-verify | 30/30 |
| automation-verify | 40/40 |
| sprint-verify | 38/38 |
| lint | 25/25 |
| platform-demo-reset | 80/80 |

单测：`mvn -pl deliver-service -am test` **131**、`-pl req-service -am test` **736**。

## 3. 契约裁决（10 条，详见 DESIGN §11）

1. 扫描入口 `POST /defects/legacy/reminder-scan`（网关鉴权，ADMIN/PMO）；
2. 列表默认只返回未关闭，`includeClosed=true` 才含已关闭；列表是裸数组，`total` 走 `/summary`；
3. 演示缺陷改 `DEMO-D-04/05/06`（避开 `um_defect_code`）；
4. WAIVE 两个专用 400：`WAIVE_REASON_TOO_SHORT`、`WAIVE_CLOSING_REQUIRED`；
5. `PUT` 非 ACTIVE → 409 `DISPOSITION_NOT_ACTIVE`；
6. 已关闭缺陷再登记优先 `DEFECT_ALREADY_CLOSED`（早于版本门）；
7. `summary` = `{total,pending,fixNow,defer,waive,overdue}`；
8. 门禁可自建第二个 PUBLISHED 版本夹具，但 R3 必须真判 `release.status='PUBLISHED'`；
9. 计数归口 `platform-verify` + `rbac-verify`；
10. 厂商隔离按 `defect.vendor_id` 判。

## 4. 集成期发现的 6 个真问题（都已修）

1. 登记响应缺 `defectId` → `DispositionView` 补字段（后端），`LegacyDefectReadModel` 两处构造同步；
2. 列表是裸数组、没有 `total` → 门禁 S2-4 改判 `/summary` 的 `total ≥ 行数 > 0`；
3. jq 的 `false // empty` 把「当日到期、overdue=false」读成空 → 改 `if has("overdue") then (.overdue|tostring) else empty end`；同类坑还有 `.status // (.defect // {})｜.status` 的优先级，改为 `.status // (.defect // {}).status`；
4. 扫描不是 internal 端点（直连 8083 得 401 `UNAUTHENTICATED`）→ 门禁改用网关 + Bearer；
5. WAIVE「原因太短」用例自带 tag 导致长度 22 → 改成真正 2 字；
6. qa1 的 201 用例复用了已登记缺陷（409 `DISPOSITION_EXISTS`）→ 改用未登记的 `DEMO-D-06`。

## 5. 残留（已知边界）

1. 逾期通知按「当天是否已发」去重（`notification.created_at >= 今日 00:00`），**演示重置后当天会再发一次**——重置即回到演示态，属预期；
2. 列表默认不含已关闭缺陷，需显式 `includeClosed=true`；
3. `startDate/endDate` 的 PUT 仍是「null=不改」，不支持清空；
4. 读权限沿用 `defect.list`/`defect.board` 页码，未为读新增 ACTION（否则 ACTION 计数与 93 不符）。

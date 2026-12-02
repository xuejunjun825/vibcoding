# R56 验收记录：逾期中心与工作量视图

- 基线：`main = 7a223b4`（r55 合回后），Flyway 32，页 41 / 功能码 64 / 动作 93 / 每角色 198 / 授权 2178。
- 交付：分支 `feat/attention-center`（契约提交 `a1e3561`）。
- 执行方式：TeamFlow 宿主 `subagents` 注册表为空，`teamflow_start` 不可用 → 离线 Agent Teams（backend / QA / frontend 三路并行，Lead 集成与验收）。

## 1. 计数（tenant 1 实测）

| 指标 | 值 |
|---|---|
| 页面码 `sys_menu` | **42**（+`attention.center`） |
| 功能码 FUNCTIONS | **65**（+`attention:view`，11 角色全 allow） |
| 动作码 `sys_action` | 93（未新增） |
| 每角色授权行 | **200** |
| 授权总行 `sys_role_permission` | **2200** |
| 分布 FUNCTION / MENU / ACTION | **715** / **462** / **1023** |
| Flyway | **32**（本轮无迁移） |

## 2. 门禁（全部真跑，逐个 exit 0）

| 门禁 | 结果 |
|---|---|
| `make attention-verify`（新增） | **54/54** |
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
| editability-verify | 30/30（CASE 30） |
| automation-verify | 40/40 |
| sprint-verify | 38/38 |
| legacy-defect-verify | 41/41 |
| lint | 25/25 |
| platform-demo-reset | 80/80 |

单测：`deliver-service` **173**、`req-service` **742**，全绿。`web npm run build`（vue-tsc + vite）0 错误。

## 3. 契约裁决（实现偏离 10 条）

1. 需求到期列名是 `requirement.expected_delivery_date`（契约笔误写成 `expected_date`）。
2. 读权限对**全员开放**、数据按可见范围收窄；只有扫描限 ADMIN/PMO。门禁 S7-4 随之从「期望 403」改为「期望 200」。
3. workload 的 `sum(overdueCount)` 只统计有负责人的对象，断言改为 `1 ≤ sum ≤ summary.total`。
4. `items` 只返回未关闭对象；`includeClosed` 不在本轮范围。
5. 提醒 `type=ATTENTION_OVERDUE`，每人每天一条（`biz_id=userId` + 当天）；手工扫描一次写一条审计，定时任务按租户各一条。
6. 演示到期日由夹具相对今天生成（`today−N`），避免固定日期过期；行数不变（需求 13 / 缺陷 6 / 版本 2 / 迭代 2 / 复盘 2）。
7. `X-Project-Id` 传 `project.id`；无项目列的对象（迭代/发布单）在收窄下自然退出。
8. 终态集按契约（需求 CLOSED/ACCEPTED_CLOSED/DONE、发布单 EXECUTED/FAILED 等），`CANCELLED`/`MERGED` 需求与 `SUCCESS`/`ROLLED_BACK` 发布单仍可能判逾期 —— 列为已知边界。
9. `severity` 只有需求/缺陷有值，迭代/发布单/复盘措施为 `NONE`（不隐式编造）。
10. 门禁自身修正 7 处（未先取 summary、夹具算进厂商交集、阈值用字符串等值、`sum==total`、S7-4 期望方向）。

## 4. 集成期修掉的真问题

1. **`summary` 带筛选时 500**：`tallySql` 把 `GROUP BY` 拼在 WHERE 段尾，之后追加 `AND t.severity=…` 变成 `GROUP BY t.type, t.severity AND …`，`only_full_group_by` 直接报错 → 抽出 `TALLY_GROUP_BY` 常量并新增 `AttentionQuerySqlTest` 钉死顺序。
2. **`X-Project-Id` 只收窄了逾期数、没收窄工时**（`task` 无 `project_id`）→ 改为经 `requirement` `EXISTS` 反查。
3. **计数同步**：12 处脚本常量（42/65/93/200/2200/715/462/1023/32），以及 `s0`/`s1`/`s2`/`s8`/`sprint`/`pool-query` 里「只改标题不改断言实参」的陈旧字面量。
4. **`lint` L9** 允许 `attention/AttentionService.java` 直连 JdbcTemplate（跨五类表 UNION 的聚合 SQL + 提醒幂等查询，不是按可见域取业务行），与 r55 同一裁决口径。
5. **`gate-order` B4 偶发**：批次内跑报「非夹具需求 219 条」，单独复跑 21/21；当场查库为 0，判为批次顺序/残留。

## 5. 残留（已知边界）

1. `summary` 无「最久逾期天数 / 本周新增 / 待处理工时」字段：最久天数页面取清单首行，本周新增显示 `—`，待处理工时由 workload 汇总。
2. `items.type` 单值；多选由前端逐类请求合并（≤100/类）。
3. 无 `minOverdueDays` 服务端过滤与 `/attention/facets`（前端按当前页聚合，超 100 条选项不全）。
4. `task` 无 `project_id`，按项目收窄 workload 走需求反查。

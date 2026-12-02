# 逾期中心与工作量视图（r56）：契约与验收

本文是 r56 的实现契约（不是 PRD）。基线：`main = 7a223b4`（r55 合回后）、Flyway **32**、页 41 / 功能码 64 / 动作 93 / 每角色 198 / 授权 2178。业务来源：`GAP-ANALYSIS-zhongchuan.md` **P2-1 看板与告警**（逾期中心 + 资源占用与工作量视图）。

## 1. 一句话目标

把散落在需求、迭代、缺陷、发布单、复盘措施里的「已经该结束但没结束」的对象收进一个**逾期中心**：一张清单能按类型筛、能红标、能一键跳详情，并能按人/域看本周本月工作量，且每天给责任人发一次提醒。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 逾期判定 | 各页各算：甘特红标、缺陷 `expected_fix_date`、复盘措施 `due_date`、版本 `planned_release_date` | `web/src/views/collab/GanttView.vue`、`retro/RetroDetailView.vue`、`DeployOrderService` |
| 统一清单 | **无**（`grep -rn "attention\|overdueCenter" --include=*.java` 零命中） | 本契约 |
| 提醒 | 自动化规则引擎（r39）有定时触发与 `NOTIFY` 动作；遗留缺陷处置（r55）有每日 09:30 扫描范式 | `automation/`、`defect/disposition/DefectDispositionReminderJob.java` |
| 工作量 | 资源日历（r53）按人×天给未完成任务工时；无「本周/本月合计 + 延期列表」视图 | `ResourceCalendarService`、`ResourceCalendarController` |
| 隔离 | 需求/缺陷/迭代都已有 `/*scope:*` 与项目过滤 | `ScopeSql`、`ProjectScope` |

## 3. 数据模型

**不新增表**（本轮是只读聚合 + 提醒）：无迁移、Flyway 保持 32。

提醒的去重沿用 r55 的口径：`notification(type='ATTENTION_OVERDUE', biz_type='ATTENTION', biz_id=<稳定键>)`，按「当天已发过」判重。

## 4. 接口（deliver-service，网关 `/api/deliver/**`）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/attention/summary` | `{total, byType:{REQUIREMENT,SPRINT,DEFECT,DEPLOY_ORDER,RETRO_ACTION}, bySeverity:{P0,P1,P2,P3,NONE}, generatedAt}` |
| GET | `/attention/items?type=&ownerId=&domainId=&severity=&page=&size=` | 分页列表：`{items:[{id,type,code,title,status,severity,ownerId,ownerName,domainId,domainName,dueDate,overdueDays,link}], total}` |
| GET | `/attention/workload?from=&to=&groupBy=USER|DOMAIN` | `{from,to,groupBy,rows:[{key,name,totalHours,doneHours,overdueCount,itemCount}]}` |
| POST | `/attention/reminder-scan` | ADMIN/PMO；`{scanned,reminded}`；与每日 09:30 任务共用 |

**逾期判定（统一口径，全部按服务器本地日）**

| 类型 | 条件 | dueDate 取值 | link |
|---|---|---|---|
| `REQUIREMENT` | `expected_date < 今天` 且状态不在 `CLOSED/ACCEPTED_CLOSED/DONE` | `expected_date` | `/requirements/{id}` |
| `SPRINT` | `end_date < 今天` 且 `status <> 'CLOSED'` | `end_date` | `/iterations/{id}` |
| `DEFECT` | `expected_fix_date < 今天` 且 `status <> 'CLOSED'` | `expected_fix_date` | `/defects/{id}` |
| `DEPLOY_ORDER` | 关联版本 `planned_release_date < 今天` 且发布单未 `EXECUTED/FAILED` | `release.planned_release_date` | `/deploy-orders/{id}` |
| `RETRO_ACTION` | `due_date < 今天` 且 `status NOT IN (DONE,VERIFIED,CANCELLED)` | `due_date` | `/retrospectives/{reviewId}` |

- `overdueDays = 今天 - dueDate`（正整数）。
- `severity` 从对象自身取：需求 `priority`、缺陷 `severity`、其他 `NONE`（排序时 `P0<P1<P2<P3<NONE`，同 severity 按 overdueDays 降序）。
- 排序默认 `overdueDays DESC, severity ASC, id ASC`（分页稳定）。
- `type` 非法 → 400 `VALIDATION_FAILED`（detail.allowed）。

## 5. 规则

- **R1 同源**：summary 的 `total` 必须等于「不带分页的 items 总数」，`byType` 各项之和 = `total`。
- **R2 隔离**：所有类型都叠在既有 `ScopeSql` + 项目过滤之上；厂商账号只见本厂商对象；`X-Project-Id` 生效时再收窄。
- **R3 工作量口径**：`totalHours` = 区间内相关任务的 `estimate_hours` 之和；`doneHours` = 其中 `status='DONE'` 之和；`overdueCount` = 该人/域在清单里的逾期对象数。`from/to` 缺省 = 本周一~周日；`from > to` → 400。
- **R4 提醒**：每天每人最多一条汇总通知（不逐条轰炸），内容含总数与前三项；`reminder-scan` 同日重复调用 `reminded:0`。
- **R5 权限**：读走页面码 `attention.center`（新页）+ 既有 `defect.list`/`req.pool` 的可见性；`reminder-scan` 服务层校验 ADMIN/PMO，其他 403 `SCAN_FORBIDDEN`。
- **R6 审计**：只记 `ATTENTION_REMINDER_SCAN`（一次一条，detail `{scanned,reminded}`）。
- **R7 性能**：单次清单查询 ≤ 3 条 SQL（按类型批量），`size` 上限 100。

## 6. 权限与计数

- 新页 `attention.center`（名称「逾期中心」，侧栏 `协作` 组，排在「项目复盘」之后），功能码 **`attention:view`**（新增，`FUNCTION` 层）。
- **不新增动作**（`reminder-scan` 复用服务层角色判断）。
- 计数：页 41→**42**、功能码 64→**65**、动作 **93**（不变）、每角色 198→**200**（42+65+93）、授权 2178→**2200**（11×200）、FUNCTION 格 704→**715**、MENU 462、ACTION 1023、Flyway **32**（不变）。

## 7. 演示数据（`make platform-demo-reset` 之后）

| 类型 | 演示对象 | 期望 |
|---|---|---|
| REQUIREMENT | `DEMO-R-06`（把 `expected_date` 调到昨天） | 1 条，overdueDays=1 |
| SPRINT | `DEMO-SPRINT-1` 到期日已过（演示区间 11-20~12-10 现在未过 → **不造**；用 `DEMO-SPRINT-2` 区间 12-11~12-31 也不逾期） | 0 条（明确不造） |
| DEFECT | `DEMO-D-04`（`expected_fix_date` 已逾期）+ `DEMO-D-06` | 2 条 |
| DEPLOY_ORDER | `DEP-*` 挂在 `DEMO-REL-2`（已发布）→ 不逾期；不造 | 0 条 |
| RETRO_ACTION | `RTO-DEMO-1` 的第 2 条措施（due 11-30） | 1 条 |
| summary | `total = 4`，`byType{REQUIREMENT:1,DEFECT:2,RETRO_ACTION:1}` | 同左 |
| workload | 本周 `groupBy=USER` 至少 3 行（研发-赵/研发-钱/产品经理-张），含 `overdueCount` | 同上 |

## 8. 验收（`make attention-verify`，≥28 条 S1–S8）

- S1 summary 与 items 同源（byType 之和 = total = items 总数，分页前后一致）。
- S2 五种类型的判定与边界（昨天算逾期、今天不算；终态不算；已关迭代不算；已执行发布单不算）。
- S3 排序与分页稳定（同 overdueDays 按 severity）。
- S4 隔离（vendor1/vendor2 各只见自家；po1 只见本企业；`X-Project-Id` 收窄）。
- S5 workload（区间边界、`from>to` 400、groupBy 非法 400、合计与明细自洽）。
- S6 提醒（`reminder-scan` 200、同日幂等 `reminded:0`、`notification` 每人一条、dev1 403）。
- S7 权限（无 `attention:view` 的角色拿页面码 403；`admin/pm/tl1` 可读）。
- S8 自检（门禁自身负向自检、teardown 双口径残留 0、计数断言 42/65/93/200/2200/32）。

## 9. 明确不做

1. 不做投屏大屏（P2-2，另轮）；
2. 不做告警规则自定义（用现有 automation 规则扩展）；
3. 不做历史趋势（只给当前逾期快照）；
4. 不新增表与迁移。

## 10. 实施切分

- A 后端（`be-attn`）：`attention` 包 + 聚合查询 + workload + reminder-scan + 每日任务 + 页/功能码注册 + 演示数据调整 + 单测 ≥15。
- B 门禁（`qa-attn`）：`scripts/attention-verify.sh` + `scripts/tests/attention/_lib.sh` + `Makefile` 目标。
- C 前端（`fe-attn`）：`web/src/views/collab/AttentionCenterView.vue`（KPI + 类型/负责人/域筛选 + 清单 + 工作量表）+ nav/route + api。
- D Lead：计数同步、全量门禁、截图、文档、提交与合回。

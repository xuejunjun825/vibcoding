# R53 迭代增强 · 验收记录

- 分支 `feat/sprint-enhance`（从 `700b12c` 拉出），契约 `DESIGN-SPRINT-ENHANCE.md`（提交 `32ddd0d`）。
- 交付范围：需求↔迭代直连（`requirement.sprint_id`，V30）、迭代详情（需求清单/燃尽图/生命周期启停）、资源日历与超容量冲突、权限动作 `req.action.sprint_assign`。

## 1. 门禁实测（Lead 逐个真跑）

| 门禁 | 结果 |
|---|---|
| `scripts/sprint-verify.sh`（新增 S1–S7） | **38/38** |
| `scripts/platform-verify.sh` | 208/208 |
| `scripts/platform-test-negative.sh` | 132/132 |
| `scripts/access-verify.sh` | 219/219 |
| `scripts/rbac-verify.sh` | 113/113 |
| `scripts/collab-verify.sh` | 257/257 |
| `scripts/pdr-flow-verify.sh` | 66/66 |
| `scripts/pool-ops-verify.sh` | 33/33 |
| `scripts/baseline-verify.sh` | 34/34 |
| `scripts/project-model-verify.sh` | 36/36 |
| `scripts/retro-verify.sh` | 48/48 |
| `scripts/custom-field-verify.sh` | 46/46 |
| `scripts/release-flow-verify.sh` | 44/44 |
| `scripts/release-order-verify.sh` | 32/32 |
| `scripts/change-verify.sh` | 46/46 |
| `scripts/gate-order-verify.sh` | 21/21 |
| `scripts/editability-verify.sh` | 30/30 |
| `scripts/automation-verify.sh` | 40/40 |
| `scripts/tests/lint.sh` | 25/25 |
| `scripts/platform-demo-reset.sh` | 80/80 |

单测：`mvn -pl req-service -am test` **678**、`-pl deliver-service -am test` **91**（新增 39，含 `RequirementSprintServiceTest`/`SprintMetricsTest`/`SprintServiceTest`）。

## 2. 计数与迁移

- `sys_menu=41`、FUNCTION **64**、`sys_action=**91**`、`sys_role_permission=**2156**`（11×196）、分布 704 / 451 / 1001、Flyway **30**。
- 新动作 `req.action.sprint_assign`（menu `req.pool`，PLATFORM_ADMIN/PMO/PRODUCT ALLOW、DEV **RESTRICTED**、其余 DENY）；`RbacSeeder` 新增 `ACTION_RESTRICT_OVERRIDES`，`s2` 门禁补 RESTRICTED 覆盖比对。

## 3. 集成期发现与处置（Lead）

1. **容量无写入入口（qa-sprint G3）**：全库无配置表，`resource.daily.capacity` 只能启动参数。处置：`GET /deliver/resources/calendar` 新增只读参数 `capacityHours`（`ResourceCalendarService.calendar(..., capacityOverride)`），门禁 S4-4 改为验证不变式「容量抬到 10 ⇒ 冲突消失」，不落库、不影响其它请求。
2. **门禁残留污染（真问题）**：后端自测留下的 `Sprint-1`（id 5201）与 `task 38063` 使 dev1 在 12-03 显示 12.2h（应为 9.5h）。已删除残留，`platform-demo-reset` 80/80 后恢复 9.5h/10h 两条开箱冲突。
3. **S6-2 沙箱不可写 `~/.m2`**：`sprint-verify.sh` 的 maven 调用改用 `-o -Dmaven.repo.local=$ROOT/.m2/repository`。
4. **前端生命周期判据**：`PUT /sprints/{id}` 与 `POST /sprints/{id}/actions` 按页级收口（不加动作码），前端 `SPRINT_LIFECYCLE_ACTION` 由 `sprint.action.close` 改为 `sprint.action.create`（有创建权即有维护权）。
5. **导航 pageCode 共享**：资源日历与迭代详情共用 `req.iteration`，`a3-nav-audit` 允许**恰两处**共用同一 pageCode；`SIDEBAR_BASELINE` 42→43；`a6` 的 `SEARCH_CALLERS` 登记 `IterationDetailView.vue`（第六处）。

## 4. 演示数据（`make platform-demo-reset` 后）

- `DEMO-SPRINT-1` ACTIVE 2026-11-20..12-10，6 需求 / 8 任务 / 3 DONE，容量 20 人天。
- `DEMO-SPRINT-2` PLANNING 2026-12-11..12-31，空迭代（燃尽返回 `reason=SPRINT_HAS_NO_TASKS`）。
- 开箱冲突两条：研发-赵 12-03 **9.5h**、研发-钱 12-04 **10h**（容量 8h）。

## 5. 已知边界（不阻塞本轮）

- 容量是进程级参数（`resource.daily.capacity`），不支持按项目/租户落库；请求级 `capacityHours` 只作只读仿真。
- `sprint` 表无 `code` 列，演示迭代只能用名称识别（门禁兼容别名「演示迭代-1」）。
- `sprint/task` 之外的 `defect/release` 仍无 `project_id` 列（R49 遗留），项目隔离只覆盖需求与迭代。
- `platform-demo-reset` 的「甘特逾期 0」断言在 2026-12-10 之后会因 sprint 1 未完成任务变逾期而红，需要改成相对日期（留给下一轮）。

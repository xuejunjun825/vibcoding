# R54 验收记录：需求池多字段组合查询 + 可保存视图

- 分支：`feat/pool-query`（基线 `1743f3a`）
- 迁移：V31（`pool_view`）
- 计数：页 41 / 功能码 64 / 动作 **92** / 每角色 **197** / 授权 **2167** / ACTION 格 **1012** / Flyway **31**

## 1. 门禁（本机逐个真跑，全部 exit 0）

| 门禁 | 结果 | 门禁 | 结果 |
|---|---|---|---|
| `pool-query-verify`（本轮新增） | **43/43** | `platform-verify` | 208/208 |
| `platform-test-negative` | 132/132 | `access-verify` | 219/219 |
| `rbac-verify` | 113/113 | `collab-verify` | 257/257 |
| `pdr-flow-verify` | 66/66 | `pool-ops-verify` | 33/33 |
| `baseline-verify` | 34/34 | `project-model-verify` | 36/36 |
| `retro-verify` | 48/48 | `custom-field-verify` | 46/46 |
| `release-flow-verify` | 44/44 | `release-order-verify` | 32/32 |
| `change-verify` | 46/46 | `gate-order-verify` | 21/21 |
| `editability-verify` | 30/30 | `automation-verify` | 40/40 |
| `sprint-verify` | 38/38 | `lint` | 25/25 |
| `platform-demo-reset` | 80/80 | 单测 `req-service` | **736** |

## 2. 集成期修掉的真实问题（门禁抓到，不是"觉得"）

1. **`status=ALL` 被枚举校验拦死** → `platform-verify` AC-12 的「中英混排 keyword」用例 400；加 `ALL/ANY/*` 哨兵语义后恢复。
2. **`CLOSED/ACCEPTED_CLOSED/DONE` 不可筛** → `StateTables.statuses(type)` 只给非终态迁移键，终态在 `TERMINAL` 表；白名单补三个终态。
3. **演示 PRIVATE 视图属主是 po1 而非 pm** → 门禁 S8-3 抓到，改 `DemoFixture` owner ref。
4. **门禁自身两处错**：S3-7/S3-8 拿他人 PRIVATE 当非属主靶子（应 404，不是 403）；S6-2 断言方向反了（包含才通过）——都已修正并在契约 §11 记录。
5. **`rbac` 三处陈旧常量**：`s0` 的 `sys_action` 实参仍 91、Flyway 实参 30；`s8` 正则仍 `41/91`；`s2` 缺 PRODUCT × 新动作的 ALLOW 覆盖（ACTION 逐格差 1）。
6. **lint L9 误报**：`RequirementPoolQuery` 注释里写了 `NamedParameterJdbcTemplate` 字样被 L9 当代码命中 → 改注释措辞（不扩白名单）。

## 3. 残留（已知边界）

- 不做 OR 组合（跨维度一律 AND）、不做任意 SQL/表达式。
- 视图只有 `PRIVATE`/`SHARED` 两档，不能分享给指定个人。
- 导出仍按 id keyset 排序：只承诺「行数 == totalElements」，不承诺与屏幕同序（既有行为，未变）。
- 视图 `sort` 只作用于列表；导出不跟排序（同上，需要时另立需求）。

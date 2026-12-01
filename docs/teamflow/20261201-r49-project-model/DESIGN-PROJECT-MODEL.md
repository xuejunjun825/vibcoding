# R49 · 项目组 / 项目 / 产品 / 模块 四级主数据与项目级隔离（契约）

> 本文是 R49 的实现契约（不是 PRD）。基线：`main = 74b0eb6`（r48 需求基线之后）、Flyway 最高 24、动作 84、授权 2013、每角色 183、页 38、功能码 61、需求 13 条、账号 15 个。
> 业务依据：`docs/teamflow/GAP-ANALYSIS-zhongchuan.md` §0.5 的五条澄清 —— ①要有项目组/项目/产品/模块且数据按项目隔离 ②两段式发布是两张独立审批单（本轮不做）③缺陷状态固定、只加自定义标签（本轮不做）④一个用户可参与多个项目、通过选项目看数据 ⑤BI 大屏延后。

## 1. 一句话目标

把「项目组 → 项目 → 产品 → 模块」立成主数据，需求同时挂到「项目（隔离与汇总口径）」和「产品 + 模块（归属口径）」，并让用户通过**选项目**看数据 —— 非成员在**列表级就看不见**，而不是点进去才 403。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 项目 | 只有平铺 `project`（code/name/domain_id/owner/status）+ `project_member` | `req-service/src/main/resources/db/migration/V17__project.sql:22-58` |
| 需求挂项目 | `requirement.project_id` 已存在（可空，历史数据为空） | 同上 `:59-78` |
| 产品 / 模块 | **零实现**（全仓 `grep -rn "product_id\|module_id" --include=*.sql` 只命中 `sys_*` 无关列） | 本轮新建 |
| 项目维度隔离 | 无；可见性只走 `DataScope(domainIds/vendorId/orgSubtreeIds)` | `platform-contract/src/main/java/com/example/platform/contract/DataScope.java:20-26` |
| 评审人来源 | 项目成员已用于 PDR 评审（空项目组回退产品经理+域负责人） | `req-service/src/main/java/com/example/req/pdr/PdrReviewService.java`（`reviewer_source`） |
| 项目 API | `GET/POST /projects`、`GET/PUT /projects/{id}`、成员增删 | `req-service/src/main/java/com/example/req/project/ProjectController.java:32-70` |

## 3. 数据模型（迁移 V25）

### 3.1 新表

| 表 | 关键列 | 说明 |
|---|---|---|
| `project_group` | id, tenant_id, code `PG-xxx`, name, owner_user_id, status ACTIVE|ARCHIVED, note | 项目组（可对应事业部/业务线） |
| `product` | id, tenant_id, code `PRD-xxx`, name, owner_user_id, status, note | **跨项目共享** |
| `module` | id, tenant_id, product_id, code `MOD-xxx`, name, sort_no, status | 模块挂在产品下 |
| `project_product` | project_id, product_id, active, created_at | 项目 × 产品多对多（PK 两列） |

唯一键：`uk_pg_code(tenant_id, code)`、`uk_product_code(tenant_id, code)`、`uk_module_code(tenant_id, code)`、`uk_module_name(product_id, name)`。

### 3.2 加列

- `project`：`group_id BIGINT UNSIGNED NULL`（项目组）、`vendor_id BIGINT UNSIGNED NULL`（厂商项目）、`line VARCHAR(8) NOT NULL DEFAULT 'SELF'`（`SELF|VENDOR`）、`start_date DATE NULL`、`end_date DATE NULL`；索引 `idx_project_group(tenant_id, group_id)`、`idx_project_vendor(tenant_id, vendor_id)`。
- `requirement`：`product_id BIGINT UNSIGNED NULL`、`module_id BIGINT UNSIGNED NULL`；索引 `idx_req_product(tenant_id, product_id, module_id)`。
- 迁移用 information_schema 守卫 + PREPARE/EXECUTE（与 V17 同手法），历史行保持 NULL。

## 4. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/req/project-groups` | `project:manage` 或成员 | 列表（分页 + 状态过滤） |
| POST/PUT | `/api/req/project-groups[/{id}]` | `project.action.manage` | 建/改（code 重复 409 `DUPLICATE_CODE`） |
| GET | `/api/req/products` | 登录可见 | 列表；`?projectId=` 只返回该项目已启用的产品 |
| POST/PUT | `/api/req/products[/{id}]` | `project.action.manage` | 建/改 |
| GET | `/api/req/products/{id}/modules` | 登录可见 | 模块树（按 sort_no） |
| POST/PUT | `/api/req/modules[/{id}]` | `project.action.manage` | 建/改 |
| PUT | `/api/req/projects/{id}/products` | `project.action.manage` | 设置项目启用的产品集合（幂等，全量替换） |
| GET | `/api/req/projects/mine` | 登录 | 当前用户可见项目（`id/code/name/groupName/line/vendorName/memberRole`） |
| GET | `/api/req/projects/{id}` | 成员或管理者 | 详情含 `groupName/line/vendorName/productIds/memberCount` |

**需求接口扩展**：`GET /requirements` 增加可选筛选 `projectId`、`productId`、`moduleId`；列表与详情行增加 `projectId/projectCode/projectName/productId/productName/moduleId/moduleName`（四处同源：列表、详情、导出、版本详情）。

**当前项目语义**：请求头 `X-Project-Id: <id>`（可选）。带上时：
1. 校验调用者是该项目成员（或 `TENANT` 档 / 拥有 `project:manage`），否则 **403 `PROJECT_FORBIDDEN`**；
2. 需求/迭代/任务/缺陷/版本列表自动追加 `project_id = :current`；
3. 不带时，非管理员按「我参与的活跃项目集合」过滤（空集合 ⇒ 返回空列表，不是全量）。

## 5. 隔离规则（可直接抄成验收）

- **R1 列表级不可见**：非成员 `GET /requirements`（无 `X-Project-Id` 且只属于别人的项目）看不到该项目任何需求（total 不含）。
- **R2 详情 404**：非成员按 id 读需求 → 404 `NOT_FOUND`（不泄露存在性，沿用既有跨租户口径）。
- **R3 管理者全见**：`PLATFORM_ADMIN` 与拥有 `project:manage` 的租户管理角色（PMO）不受项目限制。
- **R4 产品须在项目内启用**：给需求设置 `product_id` 时，若该产品未在本项目 `project_product` 启用 → 400 `PRODUCT_NOT_IN_PROJECT`（detail 带 projectId/productId）。
- **R5 模块属于产品**：`module_id` 的父产品必须等于需求的 `product_id` → 400 `MODULE_MISMATCH`。
- **R6 越权切换**：`X-Project-Id` 指向非成员项目 → 403 `PROJECT_FORBIDDEN`。
- **R7 与既有隔离叠加**：项目过滤在 `ScopeSql` 的 domain/vendor/org 条件**之外再叠加**（AND），不是替换。

## 6. 权限与动作码

- 新功能码 `project:manage`（页 `admin.projects`「项目与产品」），挂到 `PLATFORM_ADMIN` + `PMO`。
- 新动作：`project.action.manage`（建改项目/项目组/产品/模块、设置项目产品集合）。
- 不新增单据类型、不新增审批流。

## 7. 演示数据（`platform-demo-reset` 之后）

- 项目组 2 个：`PG-SUPPLY` 供应链平台组、`PG-DIGITAL` 数字化组。
- 项目 3 个：`PRJ-ORD` 订单中台（SELF，组 SUPPLY）、`PRJ-INV` 库存优化（SELF，组 SUPPLY）、`PRJ-VEN-A` 供应商门户（VENDOR，vendor=VEN-A，组 DIGITAL）。
- 产品 3 个：`PRD-TRADE` 交易中心、`PRD-STOCK` 库存中心、`PRD-PORTAL` 供应商门户；模块 8 个（交易：下单/结算/对账；库存：入库/出库/盘点；门户：登录/订单查询）。
- `project_product`：ORD→TRADE+STOCK、INV→STOCK、VEN-A→PORTAL。
- 需求 13 条落到项目/产品/模块（原 `DEMO-R-*` 全归 `PRJ-ORD`；新增 2 条归 `PRJ-VEN-A`，厂商可见）。
- 成员：`dev1` 参与 2 个项目（ORD + VEN-A）；`vpm1` 只参与 `PRJ-VEN-A`；`biz1` 参与 ORD。

## 8. 验收（S1–S8）

| 编号 | 断言 |
|---|---|
| S1-1 | 四级主数据 CRUD：项目组/产品/模块各建 1 条，列表可见，code 重复 409 |
| S1-2 | 模块必须挂产品；`GET /products/{id}/modules` 返回 2 条且按 sort_no |
| S2-1 | 多对多：把 TRADE 同时启用给 ORD 与 INV，两项目 `GET /products?projectId=` 都含它 |
| S2-2 | 未启用的产品不能挂需求（400 `PRODUCT_NOT_IN_PROJECT`） |
| S3-1 | 需求设置 product/module：详情与列表四处返回同名（列表、详情、导出、版本详情） |
| S3-2 | `module_id` 不属于 `product_id` → 400 `MODULE_MISMATCH` |
| S4-1 | 需求列表筛选 `projectId/productId/moduleId` 结果与 SQL 真值一致 |
| S5-1 | 非成员（`biz1` 对 `PRJ-VEN-A`）不带 `X-Project-Id` 时列表不含该项目需求 |
| S5-2 | 非成员按 id 读该项目需求 → 404 |
| S5-3 | 非成员带 `X-Project-Id=PRJ-VEN-A` → 403 `PROJECT_FORBIDDEN` |
| S5-4 | 成员（`vpm1`）带该头 → 列表只剩该项目需求，且不含 ORD 的 |
| S5-5 | admin / PMO 不受限制（能看到两个项目的需求） |
| S6-1 | `/projects/mine`：`dev1` 返回 2 个项目、`vpm1` 1 个、`biz1` 1 个 |
| S6-2 | 移除成员后 `/projects/mine` 立即少 1 个，且该项目列表对 TA 变空 |
| S7-1 | 厂商隔离叠加：`vendor1` 看 `PRJ-VEN-A` 只有本厂商行；`vendor2` 0 行 |
| S7-2 | 跨租户（t2）读项目 → 404 |
| S8-1 | `platform-demo-reset` 后演示口径：3 项目 / 3 产品 / 8 模块 / 13 需求（11 ORD + 2 VEN-A）；`vendor1` 因同时是 PRJ-ORD 成员可见 **3** 条，`vpm1` 只见 VEN-A 的 **2** 条 |
| S8-2 | 负向自检：把某项目 members 里删掉最后一个成员后，该用户列表必须变空（防止「过滤没生效但恰好为空」） |

## 9. 计数与门禁同步（务必一起改，否则 rbac/gate 全红）

| 项 | 旧 | 新 |
|---|---|---|
| 页（`sys_menu`） | 38 | **39**（`admin.projects`） |
| 功能码 | 61 | **62**（`project:manage`） |
| 动作（`sys_action`） | 84 | **85**（`project.action.manage`） |
| 每角色授权 | 183 | **186**（62 FUNCTION + 39 MENU + 85 ACTION） |
| 授权总行 | 2013 | **2046**（11×186） |
| ACTION 格 | 924 | 935（85×11） |
| Flyway | 24 | **25** |

需同步：`scripts/platform-demo-reset.sh`、`scripts/platform-verify.sh`、`scripts/rbac-verify.sh`、`scripts/tests/rbac/{s0-schema-migration.sh,s1-registry-three-way.mjs,s2-seed-equivalence.sh,s5-role-lockout.sh,s8-audit-reset.sh}`、`scripts/tests/collab/s0-schema.sh`、`scripts/lib/gate-fixture.sh`、`web/src/layouts/nav.ts`。

## 10. 本轮不做

- 前端顶部「项目切换器」与主数据管理页（下一子轮，R49-B；本轮只到 API + 门禁 + 数据，前端仅改 `nav.ts` 加菜单项）。
- 两段式发布两张独立审批单（R51）、缺陷自定义标签（R51）、复盘（R52）、BI 大屏（延后）。
- 项目集预算/成本核算、跨项目共享同一条需求（需求永属单一项目）。

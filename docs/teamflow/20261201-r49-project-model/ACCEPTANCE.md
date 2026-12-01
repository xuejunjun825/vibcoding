# R49 验收记录：项目组 / 项目 / 产品 / 模块 + 项目级隔离

> 分支 `feat/project-product-module` · 基线 `main = 74b0eb6` · 执行方式：TeamFlow 宿主 `subagents` 注册表为空 → **离线 Agent Teams**（`be-proj` 后端 + `qa-proj` 门禁 + Lead 集成），全部门禁与验收保留。
> 契约：[`../DESIGN-PROJECT-MODEL.md`](../DESIGN-PROJECT-MODEL.md)（含 §9 计数同步、§10 本轮不做）

## 1. 交付清单

| 层 | 内容 |
|---|---|
| 迁移 | `V25__project_product_module.sql`：新表 `project_group` / `product` / `module` / `project_product`；`project` 加 `group_id/vendor_id/line/start_date/end_date`；`requirement` 加 `product_id/module_id`；info_schema 守卫 + 无 FK + 历史行 NULL |
| 后端 | `req/project/{ProjectCatalogService,ProjectCatalogController,ProjectScope,ProjectHeaderInterceptor,RequirementProjectRefQuery}`；`RequirementService` 加 R4/R5 校验；`RequirementPoolQuery` 叠加项目谓词；`ReleaseService`/导出/详情同源 7 字段 |
| 前端 | `web/src/api/projects.ts`、`web/src/views/admin/AdminProjectsView.vue`（项目/项目组/产品三 Tab + 新建项目弹层）、`nav.ts` 与 `deliver.routes.ts` 注册 `admin-projects`（页面码 `admin.projects`） |
| 注册表 | 页 39（`admin.projects`）、功能码 62（`project:manage`）、动作 85（`project.action.manage`）；每角色 186、授权 2046、ACTION 935、FUNCTION 682、Flyway 25 |
| 门禁 | `Makefile` 新增 `project-model-verify` → `scripts/project-model-verify.sh`（36 条 + 16 条静态自检）与 `scripts/tests/project/_lib.sh` |

## 2. 门禁实测（本轮全部真跑，非引用）

| 门禁 | 结果 |
|---|---|
| `project-model-verify` | **36/36**（S1 CRUD / S2 多对多 / S3 四处同源 / S4 筛选真值 / S5 项目隔离 / S6 mine 成员 / S7 厂商叠加+跨租户 / S8 演示口径+3 条负向自检+teardown 双口径 0） |
| `platform-verify` | 208/208 |
| `platform-test-negative` | 132/132 |
| `gate-order-verify` | 21/21 |
| `release-flow-verify` | 44/44 |
| `change-verify` | 46/46 |
| `access-verify` | 219/219 |
| `rbac-verify` | 113/113 |
| `collab-verify` | 257/257 |
| `pdr-flow-verify` | 66/66 |
| `pool-ops-verify` | 33/33 |
| `baseline-verify` | 34/34 |
| `editability-verify` | 36/36 |
| `automation-verify` | 40/40 |
| `lint` | 25/25 |
| `platform-demo-reset` | 80/80 |
| 单测 | `mvn -pl req-service -am test` **521/521** |
| 前端 | `npm run build`（vue-tsc + vite）0 错误 |

## 3. 集成期发现并修掉的问题（都是真缺陷，不是断言错）

1. **`/similar` 漏项目隔离**：`RequirementSimilarQuery` 只有 `/*scope:r*/`，没接 `ProjectScope` → `vpm1` 在相似检索里能看到不在其项目内的需求（`pool-ops P1-6` 抓到：items=3、越出可见集 1）。修法：加 `setProjectScope` + `where` 叠加 `projectScope.predicate("r")` + `bind(filter, params)`，与 `RequirementPoolQuery` 同源。修后 `pool-ops` 33/33。
2. **`POST/PUT /projects` 不认 `groupId/line/vendorId/startDate/endDate`**（Jackson 静默忽略仍 201）→ be-proj 补 DTO 与 5 个错误码（`GROUP_NOT_FOUND`/`INVALID_LINE`/`VENDOR_REQUIRED`/`VENDOR_NOT_FOUND`/`INVALID_DATE_RANGE`），列表/详情回 8 个新字段，update 按「改完之后」校验。
3. **同厂商两角色不再等价**：`vendor1` 兼 `PRJ-ORD` 成员 → 可见 3 条，`vpm1` 只见 VEN-A 2 条；`negative` 的「VENDOR_PM 与同厂商 PMO 同范围」改为「`VENDOR_PM ⊆ 同厂商 PMO` 且 > 0」，`demo-reset` 期待值同步 3/2。
4. **pdr 门禁夹具缺厂商成员**：需求挂项目后厂商账号必须先是项目成员（R1/R2）→ 门禁在 S3 之后补 `vpm1`/`vendor2` 为 `SME`（`vendor2` 补成员不影响 B2-3 的 403，因为厂商不匹配先拒）。
5. 计数同步：`platform-verify`（62 函数码）、`access` a3/a4（页 39、侧栏 40）、`rbac` s0/s1/s2/s5/s8（85/2046/186/682/429/935、Flyway 25、MENU 比对 374）、`collab` s0（功能码 62）。

## 4. 演示验证

`make platform-demo-reset`（80/80）后：
- `/admin/projects`：3 项目（PRJ-ORD / PRJ-INV / PRJ-VEN-A）、项目组/条线/承接厂商列齐全（截图 `docs/teamflow/demo-shots/r49-projects-list.png`），新建项目弹层含项目组/条线/厂商/起止日期（`r49-project-create.png`）。
- `GET /projects/mine`（vendor1）= 3 个项目并带 `memberRole`；带 `X-Project-Id: PRJ-ORD` 后需求列表只剩 ORD 行；`vpm1` 不带可见 2 条、`vendor2` 0 条；非成员带头 403 `PROJECT_FORBIDDEN`、按 id 读 404。
- 需求 13 条（ORD 11 + VEN-A 2）在列表/详情/导出/版本详情四处同源返回 7 个项目字段。

## 5. 残留与下一轮

- `sprint/task/defect/release` 尚无 `project_id` 列 → `X-Project-Id` 对它们只做成员校验、不加 SQL 过滤（R50 补列）。
- `/products` 返回数组、`/project-groups` 返回 `Page`（分页语义不一致，前端已兼容）。
- 项目成员端点缺 `@PreAuthorize`，被 RBAC 拦下时 detail 报的是别的页面码，排查会误导。
- 演示项目 id 每次 reset 漂移（code 稳定），脚本一律按 code 现查。
- `startDate/endDate` 的 PUT 语义是「null = 不改」，暂不支持清空日期。

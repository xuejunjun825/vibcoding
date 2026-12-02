# R52 验收记录 · 发布单据化（用户测试申请 / 发版申请）

- 分支：`feat/release-orders`（从 `a2419c3` 拉出）；契约：`docs/teamflow/DESIGN-RELEASE-ORDERS.md`（`docs/teamflow/20261202-r52-release-orders/DESIGN-RELEASE-ORDERS.md` 同副本）
- 执行方式：**离线 Agent Teams**（TeamFlow `teamflow_start` 仍报「没有可用的子代理提供者（subagents 注册表为空）」）；子代理 `be-rel`（后端）/`qa-rel`（门禁）/`fe-rel`（前端），集成与验收由 Lead 完成
- 环境：`make platform-up` → `flyway=29`，`make platform-seed` 11/11，`make platform-demo-reset` 80/80

## 1. 门禁结果（全部真跑）

| 门禁 | 结果 |
|---|---|
| `make release-order-verify`（r52 新增） | **32/32**，`--static-only` 29/29，teardown 双口径残留 0，连跑两次一致 |
| `make platform-verify` | **208/208** |
| `make platform-test-negative` | **132/132** |
| `make access-verify` | **219/219** |
| `make rbac-verify` | **113/113** |
| `make collab-verify` | **257/257** |
| `make pdr-flow-verify` | **66/66** |
| `make pool-ops-verify` | **33/33** |
| `make baseline-verify` | **34/34** |
| `make project-model-verify` | **36/36** |
| `make retro-verify` | **48/48** |
| `make custom-field-verify` | **46/46** |
| `make release-flow-verify` | **44/44**（S1-1 改为 12 槽） |
| `make change-verify` | **46/46** |
| `make gate-order-verify` | **21/21** |
| `make editability-verify` | **30/30**（CASE=30） |
| `make automation-verify` | **40/40** |
| `make lint` | **25/25** |
| `mvn -pl req-service -am test` | **exit 0**（含 `ReleaseOrderRulesTest` 34 条） |

## 2. 关键裁决（写进契约 §3/§4/§8）

1. **legacy 载荷语义**：`orderType` 与 `targetEnv` 都不传 → `order_type` 落 NULL（V29 放宽列），R1–R4 全部跳过、审批走 `REQ_DEPLOY`。理由：新单默认 `PROD_RELEASE` 会让 r52 之前的所有脚本/夹具被 R1/R2 拦死（实测 `platform-verify` 4 红、`negative` 2 红）；只在 API 层区分「显式类型」与「旧载荷」，比改几十处老夹具更小且更诚实。前端一律显式传类型。
2. **时间窗锚点**：`release.planned_release_date`（列 NOT NULL）。缺该字段创建版本改为 400（原为 DB 约束触发 500）；「回退 `end_date`」仅在规则层/单测可达，契约 §8 S3-5 已按此口径改写。
3. **会签人数**：`MODE_ALL` 表示该角色**所有启用用户**都要签（QA qa1+qa2、PMO tl1+vendor1），只签一个会停在 `PENDING_APPROVAL`；门禁审批循环已覆盖 8 个账号。
4. **审批查询**：真实路由是 `GET /approvals/todo`（没有 `/approvals/instances`），门禁据此断言实例与首节点。
5. **附件**：`AttachmentService` 新增 `DEPLOY_ORDER` bizType，锚 `deploy_order JOIN release` 取域并走 `/*scope:rel*/`；未知后缀 415。
6. **计数不变**：页 41 / 功能码 64 / 动作 90 / 每角色 195 / 授权 2145；只 Flyway 27→29。

## 3. 演示验证（现场）

- 列表：`DEP-2445`（用户测试申请 / 准生产 / 测试）与 `DEP-2446`（发版申请 / 生产 / 草稿，两段式列显示「前置用户测试：无」）
- 详情：发版申请顶部黄条「需要先完成用户测试申请并登记 PASS…未完成时提交会被 409 USER_TEST_REQUIRED 拒绝」，右侧发布基本信息带「提交时间窗 计划日 2026-12-16 · 须在 2026-12-15 前」
- 新建弹层：两张类型卡片（准生产/生产、审批链说明）、计划发布日、T-1/T-3 提示
- 截图：`docs/teamflow/demo-shots/r52-{1-list,2-detail-prod,3-create-dialog}.png`

## 4. 残留与后续

1. `qa-rel` 的 S3-5「planned_release_date 为空 → 回退 end_date」在数据面不可达（列 NOT NULL），仅单测覆盖；若产品要求，需放开列为 NULL 并让 API 对缺失返回 400（本轮已把 API 500 改 400）。
2. `PUT /deploy-orders/{id}/user-test-result` 只在 `APPROVED/EXECUTING` 可调（DRAFT 409）—— 与契约一致，但前端提示可更明确。
3. 列表行 `userTestStatus`、`ReleaseView.interconnect`、附件白名单三处集成缺口已由 Lead 补齐；`steps` 仍要求 `List<Map>` 非空（前端已适配）。
4. R53 候选：GAP 剩余中等项（迭代燃尽/资源日历、需求池多字段组合查询、测试遗留缺陷处置登记）。

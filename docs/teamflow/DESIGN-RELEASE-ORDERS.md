# 发布单据化（r52）：契约与验收

> 本文是 r52 的实现契约（不是 PRD）。基线：`main = a2419c3`（r51 合回后）、Flyway 最高 **27**、页 41 / 功能码 64 / 动作 90 / 每角色 195 / 授权 2145。业务来源：`GAP-ANALYSIS-zhongchuan.md` 缺口 **D**（发布 §1–§9）。

## 1. 一句话目标

把「发布单」从单一形态拆成**两张独立单据**——「用户测试申请」（准生产）与「发版申请」（生产）——各自独立审批链、独立准入与快照；生产发版必须有两段式前置（用户测试已验证通过）；并对**涉互联互通**的版本强制上传联调报告、对**提交时间**做前移校验。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 发布单形态 | 只有一张 `deploy_order`，`env` 可填 `TEST/UAT/PROD`，没有「单据类型」概念 | `req-service/src/main/java/com/example/req/deploy/DeployOrderEntity.java`；`V1__platform_schema.sql:375-408` |
| 审批链 | 所有发布单共用 `REQ_DEPLOY` 一条两级链（PMO → 平台管理员） | `req-service/src/main/java/com/example/req/seed/FlowChainSeedService.java:51-86` |
| 准入 | 9 项（质量门/测试通过/无 P0P1/MR/人天/制品/构建/Sonar/版本锁定），单套规则 | `req-service/src/main/java/com/example/req/deploy/AdmissionEvaluator.java` |
| 时间校验 | 无（`window_start/window_end` 只是填写项，不校验提交时机） | `V1__platform_schema.sql:381-382` |
| 联调报告 | 无「涉互联互通」标记与条件必填 | `grep -rn "interconnect\|联调" --include=*.java --include=*.sql` 零命中 |
| 自定义字段 | 只挂了版本级 `RELEASE`（r50） | `DeployOrderService.BIZ_TYPE_RELEASE`（`DeployOrderService.java:73`） |
| 两段式 | 无（准生产与生产互不关联） | 同上表结构 |

## 3. 数据模型（迁移 V28）

### 3.1 表变更（只加列，不改既有语义）

| 表 | 新增列 | 说明 |
|---|---|---|
| `deploy_order` | `order_type VARCHAR(20) NULL` | `USER_TEST`（用户测试申请，目标准生产）/ `PROD_RELEASE`（发版申请，目标生产）；**V28 先给库存行落默认 `PROD_RELEASE`，V29 把列放宽为 NULL**——新单不传类型即 legacy（跳过 R1–R4），避免老脚本/老夹具被新规则拦死 |
| `deploy_order` | `user_test_order_id BIGINT NULL` | 生产发版单固化的「前置用户测试单」id（提交时写入，之后不可改） |
| `deploy_order` | `interop_report_attachment_id BIGINT NULL` | 涉互联互通时上传的联调报告附件 id |
| `release` | `interconnect BIT(1) NOT NULL DEFAULT b'0'` | 版本是否涉互联互通（决定生产发版是否强制联调报告） |

索引：`idx_do_type (tenant_id, release_id, order_type)`、`idx_do_user_test (tenant_id, user_test_order_id)`。

## 4. 接口

| 方法 | 路径 | 变更 |
|---|---|---|
| POST | `/deploy-orders` | 新增 `orderType`、`targetEnv`（替代直接写 `env`，保留兼容）、可选 `userTestOrderId`、可选 `interopReportAttachmentId`。**两者都不传 = legacy 载荷**（orderType 落 NULL，跳过 R1–R4，审批走 `REQ_DEPLOY`，见 V29） |
| GET | `/deploy-orders` | 新增过滤 `orderType`、`releaseId`；列表行返回 `orderType` / `userTestOrderId` / `interopRequired` |
| GET | `/deploy-orders/{id}` | 返回 `orderType`、`targetEnv`、`userTestOrderId`、`userTestStatus`、`interopReportAttachmentId`、`interopRequired`、`submitWindow`（见 §6 R3，含 `plannedDate`/`mustSubmitBefore`/`late`） |
| PUT | `/releases/{id}` | 接受 `interconnect`（布尔） |
| POST | `/deploy-orders/{id}/submit` | 提交前依次执行：类型/环境 → 自定义字段 → 两段式 → 时间窗 → 联调报告 → 既有 9 项准入与审批 |
| PUT | `/deploy-orders/{id}/user-test-result` | **新增**：用户测试单登记执行结果 `{result: PASS|FAIL, note}`；`PASS` 才能作为生产发版前置 |

## 5. 规则

- **R1 类型与目标环境**：`USER_TEST` → `env ∈ {TEST, UAT}`；`PROD_RELEASE` → `env = PROD`。违规 400 `INVALID_TARGET_ENV`（detail: `{orderType, env, allowed[]}`）。创建后 `orderType` 不可改 → 409 `IMMUTABLE_ORDER_TYPE`。
- **R2 两段式前置**：`PROD_RELEASE` 提交时，同版本必须存在 `order_type='USER_TEST'` 且 `status='EXECUTED'` 且 `execution_result='PASS'` 的单据；否则 409 `USER_TEST_REQUIRED`（detail: `{userTestOrderId?, status?, executionResult?}`，无单时 `status=null`）。命中后把 `user_test_order_id` 固化到本单；一张用户测试单只能支撑同版本的一张生产发版单（重复使用 409 `USER_TEST_ALREADY_USED`）。
- **R3 提交时间窗**：计划日期取 `release.planned_release_date`（列为 `NOT NULL`，创建缺失时 API 返回 400 `VALIDATION_FAILED`；回退 `release.end_date` 的分支只在规则层/单测可达，数据面走不到）；`USER_TEST` 必须在计划日前 **≥3 天**提交，`PROD_RELEASE` 必须在计划日前 **≥1 天**。违规 409 `SUBMIT_WINDOW_EXCEEDED`（detail: `{orderType, plannedDate, mustSubmitBefore, now}`）。
- **R4 联调报告条件必填**：`release.interconnect=1` 且 `order_type='PROD_RELEASE'` 时，`interop_report_attachment_id` 必须非空且附件存在（`biz_type='DEPLOY_ORDER'`、`biz_id=order.id`），否则 409 `INTEROP_REPORT_REQUIRED`。
- **R5 自定义字段**：新增两个 bizType `DEPLOY_USER_TEST` / `DEPLOY_PROD_RELEASE`（`CustomFieldRules` 白名单、`CustomFieldBizGuardImpl` 挂 `deploy_order`），提交前 `requireRequiredFields(bizType, order.id)`；命中顺序在准入评估之前（与 r50 同：资料不全不写准入快照）。
- **R6 独立审批链**：新增流程 bizType `REQ_USER_TEST`（**单级：测试负责人 `QA` 会签**）与 `REQ_PROD_RELEASE`（**两级：`PMO` 会签 → `PLATFORM_ADMIN` 会签**）；`FlowChainSeedService.DEFAULTS` 追加两条定义（version 5/6，避免撞既有 v1–v4）与两个绑定槽；`DeployOrderService.APPROVAL_BIZ_TYPE` 按 `order_type` 选择。审批通过后提交才生效（沿用既有 `submit` 内的审批发起顺序）。
  - **会签语义**：`mode=ALL` 指**该角色下所有启用用户**都要签（QA 有 qa1+qa2；PMO 有 tl1+vendor1；PLATFORM_ADMIN 为 admin）。只签一个人会停在 `PENDING_APPROVAL`，此时 `PUT …/user-test-result` 返回 409 `ILLEGAL_TRANSITION`——这是预期行为，门禁的审批循环必须覆盖全角色。
- **R7 执行与收口**：`USER_TEST` 通过 `PUT …/user-test-result` 登记 `PASS` 后状态 `EXECUTED`；`PROD_RELEASE` 执行成功仍走既有 `releaseService.publish`（版本 → PUBLISHED）。
- **R8 审计与幂等**：创建/提交/登记结果/附录审计 `DEPLOY_ORDER_CREATE`、`DEPLOY_ORDER_SUBMIT`、`DEPLOY_ORDER_USER_TEST_RESULT`；重复提交同状态 409 `ILLEGAL_TRANSITION`（沿用）；`user_test_order_id` 一经固化不可改（PUT 忽略或 409 `IMMUTABLE_USER_TEST_LINK`）。

## 6. 权限与计数

- **不新增页面、不新增功能码、不新增动作**：复用 `deploy.order`（`deploy:plan`）与既有 `submit`/`execute` 授权；`PUT …/user-test-result` 走 `deploy.action.execute`（测试负责人/PMO 已 ALLOW）。
- Flyway **27 → 28**；页/功能码/动作/每角色/授权**全部不变**（41 / 64 / 90 / 195 / 2145），门禁里若出现计数漂移即为缺陷。

## 7. 演示数据

- `DEMO-REL-1` 保持 `interconnect=0`（否则所有既有发布单夹具在提交时会被联调报告拦死——与 r50「演示字段非必填」同一教训）；**不新增版本、不新增发布单**。
- 若要在演示里看两段式：`make platform-demo-reset` 后手工「新建用户测试申请 → 登记 PASS → 新建发版申请」，`release-order-verify` 的门禁夹具演示同一路径。
- 自定义字段演示：新增 `DEPLOY_USER_TEST` 的 `test_scope`（TEXT，非必填）与 `DEPLOY_PROD_RELEASE` 的 `rollback_contact`（TEXT，非必填）。

## 8. 验收（可执行）

`make release-order-verify`（`scripts/release-order-verify.sh`，**≥28 条**）：

- **S1 类型与环境（5）**：USER_TEST + PROD → 400；PROD_RELEASE + UAT → 400；USER_TEST + UAT → 201；PROD_RELEASE + PROD → 201；改类型 → 409 `IMMUTABLE_ORDER_TYPE`。
- **S2 两段式（6）**：无用户测试单时生产发版提交 → 409 `USER_TEST_REQUIRED`（detail.status=null）；用户测试单 UNTESTED 提交 → 409（detail.status=…）；登记 PASS → EXECUTED；再次提交生产发版 → 200 且 `userTestOrderId` 固化；第二张生产发版单复用同一用户测试单 → 409 `USER_TEST_ALREADY_USED`；用户测试单 FAIL → 生产发版 409。
- **S3 时间窗（5）**：USER_TEST 在计划日前 2 天提交 → 409 `SUBMIT_WINDOW_EXCEEDED`（detail.mustSubmitBefore 精确到日）；前 3 天 → 时间窗层放行（可能被后续准入拦，判据是「不是 409 且 code≠SUBMIT_WINDOW_EXCEEDED」）；PROD_RELEASE 前 1 天 → 时间窗层放行；前 0 天（当天）→ 409；计划日回退口径以**三证**形式断言（运行时 `plannedDate` 锚定 + 规则层回退分支源码 + `ReleaseOrderRulesTest` 单测），因为列为 `NOT NULL` 数据面不可达。
- **S4 联调报告（4）**：`interconnect=1` 且未传附件 → 409 `INTEROP_REPORT_REQUIRED`；传了不存在的附件 id → 409；传真实附件 → 通过；`interconnect=0` 时不要求附件（不改既有通）。
- **S5 自定义字段（4）**：两 bizType 生效集正确；PROD 缺必填 → 400 `FIELD_REQUIRED`（detail.fieldCode）；补齐后通过；USER_TEST 字段不污染 PROD 的单（各查各的）。
- **S6 独立审批链（4）**：USER_TEST 提交生成 `REQ_USER_TEST` 实例且首节点为 QA 会签；PROD_RELEASE 生成 `REQ_PROD_RELEASE` 且首节点为 PMO；两条链实例互不复用；绑定槽 `GET /admin/flow-bindings` 能看到两条新默认。
  - 实例查询用既有 `GET /approvals/todo?page=1&size=200`（按 `.items[].bizType/bizId/nodeName` 匹配）；仓库**没有** `GET /approvals/instances`。
- **S7 回归与负向自检（2）**：老形态载荷（`orderType` 与 `targetEnv` 都不传）→ `order_type` 落 NULL 即 legacy，R1–R4 全部跳过、审批走 `REQ_DEPLOY`，提交仍 200；负向自检用「变异必红」：把已 PASS 的用户测试单改回 FAIL 后同一判定翻红（不是跳过）。
- **S8 清理（2）**：teardown 后按 id/标题 tag 双口径残留 0；演示数据未被改动（`DEMO-REL-1` interconnect=0、发布单数不变）。

## 9. 明确不做

- 不做「准生产 → 生产」的自动推进（仍由人点第二张单）。
- 不做发布日历/可提交时间段的复杂排班（只做「距计划日 N 天」的硬校验）。
- 不引入新的工作流引擎/状态机配置页（复用既有 `FlowChainSeedService` 默认链 + 绑定页）。
- 不改既有 9 项准入规则（两段式是**额外**前置门，不是替代）。

## 10. 实施切分

| 角色 | 范围 | 禁止 |
|---|---|---|
| `be-rel` | V28 迁移、`DeployOrderService`/`DeployViews`/`DeployOrderEntity`/`DeployErrors`、`FlowChainSeedService` 两条链、`CustomFieldRules`/`BizGuard` 两 bizType、`DemoFixture`/`DemoResetService` 计数不变、≥18 条单测 | 改 `web/`、`scripts/`、`Makefile`、`docs/`；commit |
| `qa-rel` | `scripts/release-order-verify.sh`（≥28 条 S1–S8）+ `scripts/tests/releaseorder/_lib.sh` + `Makefile` 目标 | 改其它脚本/业务代码 |
| `fe-rel` | `web/src/views/deploy/*`（类型选择、两段式提示、时间窗倒计时、联调报告上传位、结果登记）、`api/deploy.ts`、`release` 详情互联互通开关 | 改后端/脚本/docs |

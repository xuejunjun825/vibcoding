# 已交付功能模块清单

> 生成时间：2026-11-09，**最后更新 2026-11-24**（r45 台账补行）· 口径：**已验收并合入 `main`** 的能力（r39 起含已在分支内交付、尚未合 `main` 的轮次）；任务夹路径见各轮目录 `docs/teamflow/20261*-r*`。
> 分支 `main` 当前 = `d99530d`；每轮证据见对应任务夹的 `ACCEPTANCE.md`，门禁基线以 [memory.md](memory.md) 的「门禁基线以实测为准」条为唯一口径（行号会随轮次漂移，只按条目标题引用）。

## 0. 版本台账

| 轮次 | 里程碑 | 范围要点 | 验收 | 合入 |
|---|---|---|---|---|
| r1 | M0 环境骨架 | 网关/示例服务/一键启停/体检 | 8/8 AC · `verify` 14/14 | `0741e6a` |
| r2 | M1–M5 需求平台 | 组织权限·需求池·审批·版本发布·缺陷任务·用例执行·指标报表·开放 API | 20/20 AC · `platform-verify` 167/167 | `5f1bb66` |
| r3+r4 | M6 质量闭环 | 计划生命周期·轮次·报告三签·质量门与豁免·生产回流·Go/No-Go | 10/10 AC · `quality-verify` 347/347 | `5640227` |
| r5 | M7 集成对接 | Jenkins/GitLab/Sonar/Nexus 适配层 + 准入扩到 9 项 | 22/22 AC · 9 项准入落地 | `9072719` |
| r6 | M8-A CCode/CTeam/CTest P0 | 甘特三视图·Wiki·价值流·分支策略登记·CR 行级评论·用例评审·测试数据 | 20/20 AC · `collab-verify` 263/263 | `ea877fa` |
| r7+r8 | 角色×页面准入修复 | 字典只读端点·403 语义收敛·导航按权限隐藏·业务方账号·演示数据重置 | 17 AC · `access` 117→152 | `2c9df53` |
| r9→r13 | 分析域（工作台/看板/报表） | 后端 analytics/portal/reports API + 四页前端 + FilterBar/交叉表/图表 | `platform-verify` 174/174 · 四页可渲染 | `f815830` → `234f9f9` |
| r14 | 表头中文化 | 维度/度量枚举统一中文、导出与页面同源、`analytics-i18n-verify` 33/33 | `analytics-i18n-verify` 33/33 | `92e071b` |
| r15+r16 | 演示数据治理 | 重置覆盖 `report_definition`/`portal_card_config`、预置 2 张演示报表 | `demo-reset` 49→52 | `75e8864` / `d806027` |
| r17 | 业务方提交权限 | 动作级判定 `RequirementActionMatrix`、403 带 `action`/`allowedActions` | `access` 148/148 · neg 30/30 | `a02332d` |
| r18→r20 | 三层 RBAC | 角色可配（功能码/页面/动作 × 168 格）、授权页三级树、`rbac-verify` s0–s9 | 14/14 AC · `rbac` 111/111 | `6f93922` |
| r21+r22 | 判定入口收口 | 删除 `TenantContext.can/access`、动作判定改走 `PermissionService`/契约层解析器 | 15 判定点 · `rbac` 111 · `access` 152 | `211db80` / `535939a` |
| r23 | 流程前置门 | 拆解父状态门（`PARENT_NOT_POOLED`/`PARENT_NOT_SCHEDULED`）、必填域 400 | neg 49/49 · verify 168/168 | `3faf190` |
| r24+r25 | 厂商项目经理 | `VENDOR_PM` 第 11 角色 + `vpm1` 账号 + 厂商演示数据 + 写按钮禁用收敛 | `access` 190/190 · `rbac` 113/113 | `20120f1` / `d5cd301` |
| r26 | 工时评估门 | 第五类单据 `WBS_ESTIMATE`、`schedule`/`start_dev` 前置门、±20% 派生 `STALE` | `verify` 192 · neg 111 · `access` 206 | `7144d30` |
| r27 | 列表/详情同源 | 池查询不再直出状态机、`allowedActions` 单一条判定链、4d 段 19 条一致性断言 | `verify` 193 · neg 130 | `7144d30` |
| r28 | 门禁自带夹具 | 负向 7/8 段自造待审批任务，恒定 130；夹具失败 `fail` 不 `warn` | 干净重置 130/130 | `0127ca4` |
| r29 | 存量工时回填 | `backfill-wbs-estimate.sh`（dry-run/`--apply`、走真实引擎、幂等）+ `wbs-backfill-verify` 18 条 | 回填 2 条 · 二次 0 变更 | `79e1f1c` |
| r30 | 发版分级审批 | RELEASE 三级 / REQ_DEPLOY 两级 / 紧急两级 / 回滚两级、`flowChain` 四段同源、提交快照不可变、`release-flow-verify` | 13 阶段 · `rfv` 32 条 | `177389a` |
| r31 | 门禁区间判据 | `release-flow-verify` 提交卫生改用 `merge-base..HEAD` 区间 + 变异自检 4/4（不再依赖脏树） | 32/32 · 自检 4/4 | `177389a` |
| r32 | 演示链到 PUBLISHED | `DemoApprovalFixture`（真实动作链补审批/MR/实际人天）、`reset` 70→74、`rfv` 32→40 | 四段全绿 + 已发布 `REL-1444` | `b48d179` |
| r33 | 质量门跳过口径 | `GateRuleBuckets` 四态分桶单一实现（通过/跳过/未通过/关闭），三消费点同源 | 卡片「跳过 1 · 未通过 0」 | `4d9f5b6` |
| r34 | 门禁顺序与残留 | `scripts/lib/gate-fixture.sh`（GATE_TAG + teardown 断言）、`gate-order-verify` 15 条、`reset` 75 | A/B 双序列全绿 | `d715944` |
| r35 | S7 自造夹具 | 演示链不再依赖演示种子（自造 BUS→PDR→RD），`rfv` 44 条、静态 `[12]` 禁种子引用 | 44/44 · `S7-` 痕迹 0 | `fdaeac8` |
| r36 | 临时主体幂等 | `tests/rbac/_lib.sh` 造名/清理原语 + trap，s3/s5/s6/s7/s8 接入，`gate-order` 18 条 | `rbac` 113×2 | `81967c4` |
| r37 | 遗留探针清理 | `lib/temp-accounts.sh`（4 前缀白名单 + 14 名保护 + 只删 DISABLED）、`legacy-probe-purge.sh`、`gate-order` 19、`reset` 76 | purge 首跑 4 · 二跑 0 | `8c39a3a` |
| r38 | 孤儿 join 行判定 | 谓词单点 `temp_orphan_join_where()`、`orphan-join-purge.sh`、`gate-order` 20（含负向自检）、清 413 条历史域孤儿 | 20/20 · 孤儿 role/domain 0 | `d99530d` |
| r39 | 自动化规则引擎 | `automation_rule`/`automation_event`/`automation_run`/`requirement_tag` 四表（V15）、outbox 事件、幂等抢占、`automation-verify` 6 段 40 条 | 6/6 AC · `automation` 40/40 | 分支内（未合 main） |
| r40 | 需求变更单 | `req_change`/`req_change_item`（V16）、第 6 类 `REQ_CHANGE` 两级审批、显式 apply、`CHANGE_REQUIRED` 收口、第 10 个 Tab + 720 四步抽屉 + 深链、`change-verify` 6 段 42 条 | 20/21 AC（另 1 条文档 P1）· `change-verify` 42/42 | 分支内（未合 main） |
| r45 | 详情页审批探测静默 | 审批实例 / 我的待办 / 工时评估审批降为**页内可选探测**：`getApprovalInstance(id, extra?)` / `listApprovalMine(params, extra?)` 透传 `silentForbidden`（默认 undefined，审批中心/变更详情不变）、详情页 403 收敛为 `approvalForbidden`/`estimateForbidden` 布尔、`FORBIDDEN_HINT` 单点文案（`ApprovalTab.vue`），**服务端零 diff**；新增 `lint` L23（24→25）与 `access` a8 段 13 条（206→219，九段） | 15 AC · `access` 219/219 · `lint` 25/25 | 分支内（`feat/detail-approval-silent`，未合 main） |

> r6 任务夹：[docs/teamflow/20261109-r6-ccode-cteam-ctest-p0/](20261109-r6-ccode-cteam-ctest-p0/)（PRD 20 条 AC · DESIGN · TECHNICAL · QA-REPORT · ACCEPTANCE）。

**规模（2026-11-23 实测，排除 `src/test`）**：Java **495** 个类（另测试 69）、Vue **140** 个页面/组件、TS **51** 个、REST 映射 **371** 处、Flyway 迁移 **16** 个（V1–V16）、顶层运维/自测脚本 **31** 个（`scripts/tests/` 下另有 45 个）。门禁（r40 实测快照；r45 起 `access-verify` **219**（九段，a8 13 条）、`lint` **25**（含 L23），`change-verify` **46**（r44 起）；条数口径以 [memory.md](memory.md)「门禁基线以实测为准」条为准，本行只做同源引用、不另立数字）：`platform-verify` **194**、`platform-test-negative` **130**、`access-verify` **219**、`rbac-verify` **113**、`platform-demo-reset` **80**、`release-flow-verify` **44**、`gate-order-verify` **21**（r41 起：20 条 + 第 21 条判据不许退回硬编码的静态自证）、`wbs-backfill-verify` **18**、`change-verify` **46**、`automation-verify` **40**、`unit` **475**、`lint` **25**、`verify` 14。

## 1. 平台基座（r1）

- **注册与配置**：Nacos 3.3 standalone；`demo-service` 通过 `spring.config.import=nacos:` 拉配置，`@RefreshScope` 热更新。
- **统一入口**：`api-gateway` 8080，Java `RouteLocator` 声明路由，`/api/**` StripPrefix + `lb://`，JWT 网关校验。
- **运维脚本**：`scripts/{nacos,dev-up,dev-down,verify,build,env-precheck}.sh` + `make dev-up / verify / test-negative / dev-down`。
- **体检**：`make verify` 14 项逐条打表、`make test-negative` 真负向（4 类故障逐一指名）。
- 页面/端口：网关 8080 · req 8082 · deliver 8083 · 前端 5173 · Nacos 8848/8849/9848/9849。

## 2. 组织、租户与权限（r2）

- **多租户**：`tenant` 三形态（ROW 同库行级默认 / SCHEMA / DATABASE）+ 开通即预设 10 角色、7 域；缺/错租户头 403 不落库。
- **组织树**：集团 → 二级管理企业 → 部门 → 人员；用户属厂商 + 被授权若干域。
- **权限（r18→r20 改为三层可配）**：功能码 / 页面 / 动作三层授权，落 `sys_role_permission`（11 角色 × 168 格 = **1848 行**，`PermissionMatrix` 退为种子），管理员可在 `/admin/roles` 与 `/admin/roles/:id/permissions` 逐格改（含「未绑定页面的功能码」分组）；判定三序「页面码非 DENY → 动作码 ALLOW/RESTRICTED → 既有 DataScope」，**唯一入口 `PermissionService`**（r21 删除了 `TenantContext.can/access`，r22 把动作判定收进契约层 `ActionPermissionResolver`），后端拒绝而非隐藏按钮；多角色并集；写端点 `@RequiresAction` 漏声明启动即失败。
- **隔离**：域 × 厂商双维度，`ScopeSql`/`ScopedJdbc` 单点生成谓词，覆盖列表/搜索/导出/附件/看板 8 个入口；导出带水印、行数与页面同源。
- **审计**：`audit_log` 全量记录状态流转、权限拒绝、加签/减签、门禁放行、集成调用。
- 接口：`/sys/admin/*`（用户/组织/域/厂商/权限/租户/审计，7 个控制器）；页面：`admin/*` 10 页。

## 3. 需求全流程（r2）

- **三类需求**：业务 BUS / 产品 PDR / 研发 RD，编号全局自增 + 类型前缀；三层父子拆解（一父多子可跨 Release，父需求只读汇总）。
- **状态机**：按类型差异化（`StateTables` 单点定义，非法流转 409 + `allowedTargets`，直写 status 400）；每次流转写审计。
- **需求池**：类型 Tab + 域/厂商/状态/版本/负责人/优先级筛选，聚合/平铺双视图，keyset 分页（10 万行同源验证）。
- **提报与评审入池**：二级企业业务人员可提报并跟踪自己提报、只读浏览全集团已入池业务需求。
- **版本计划**：`release` + 里程碑，可挂三类需求并按父需求聚合；延期标红。
- **人天口径与评估门（r26）**：0.5 天精度，子需求汇总，父需求只读；实际人天可由工时（÷8）回写。工时评估是**第五类审批单据** `WBS_ESTIMATE`（PDR/RD 各绑一张，或签 = 域负责人 / 产品经理）：未通过时 `schedule`（PDR）与 `start_dev`（RD）一律 **409 `ESTIMATE_NOT_APPROVED`**（detail `{requirementId,status,required}`）；评估通过后人天被改动 **> ±20%**（严格大于）自动派生 `STALE`、门重新生效；六态 `NONE/PENDING/APPROVED/REJECTED/SUPERSEDED/STALE` 中 `STALE` 是**读时派生**，两条写路径（`PUT` / `deliver`）都不必各自加判。前端「渲染看权限、禁用看门」：按钮在、置灰、文案由 `web/src/views/req/estimate.ts` 的 `estimateGateTip` 三处共用。
- 接口：`/requirements`、`/releases`；页面：需求池/创建/详情 + 8 个 Tab。

## 4. 自定义审批引擎（r2，自研轻量）

- **流程定义**：五类单据（提报 / 评审入池 / 需求版本 / 发布 / **工时评估**，r26 新增）+ 需求类型 × 域绑定、默认回退；发布后固化版本，在途实例按启动版本走；`wbs_estimate` 零 schema 变更（复用 `wf_instance/wf_task/wf_history`，单据人天与说明存 SUBMIT 快照）。
- **节点**：审批（会签全员 / 或签一人）、条件分支（类型/域/优先级/人天）、抄送（不阻塞）。
- **审批人来源**：指定人 / 角色 / 发起人直属主管 / 域负责人 / 厂商负责人；无审批人不允许发布（400 带 `nodeKey`）。
- **运行期操作**：前加签 / 后加签（可多人）、减签（必填原因 + 通知）、转办、撤回、催办；已办任务加签 409。
- **审批中心**：我的待办 / 已办 / 我发起 + 超时提醒；单据状态联动（提交→PENDING_REVIEW、评审通过→POOLED、发布级联）。
- 接口：`/approvals`、`/admin/workflows`；页面：审批中心、流程管理。

## 5. 版本发布与准入（r2 + M6 加强）

- **发布单**：挂 Release、需求关联、准入 **9 项**（M7 落地中；当前交付为 M6 的 6 项：需求全测过、无未关闭 P0/P1、MR 已填、人天已填、审批已过、**质量门通过**）。
- **准入服务端计算**：FAIL 返回 409 `ADMISSION_FAILED` 不可绕过；逐项快照固化 `admission_result_json`，可回放/diff，不写库伪造 PASS。
- **强制放行退役**：改为规则级豁免 + PMO 审批，保留原因/期限/审计/通知。
- **发布执行登记**：审核后登记执行、发布结果与上线记录。
- 接口：`/deploy-orders`；页面：发布单列表/详情。

## 6. 研发交付（r2）

- **缺陷**：BUG 编号、P0–P3、状态机 + 重开计数、来源（执行失败/手工/生产回流）、看板 4 指标（缺陷密度/重开率/MTTR 等）同源。
- **任务与迭代**：任务挂需求、完成率回写父需求；迭代挂 Release，看板拖动持久化，未迁移任务禁止关迭代（409）。
- **追溯矩阵**：需求 → 任务 → MR → 测试执行 → 缺陷 → 发布单 六环互跳，缺口实时计算（不假绿）、可筛选。
- **工时**：0.5h 粒度填报、周填报、月度锁定；实际人天 = 工时 ÷ 8，与手填二选一。
- 接口：`/defects`、`/tasks`、`/sprints`、`/trace`；页面：缺陷列表/详情/看板、迭代、迭代看板、追溯矩阵。

## 7. 测试管理（r2 用例库与执行 + M6 补全）

- **用例库**：模块树 ≤ 3 层、TC 编号、**用例版本化**（执行记录钉 `case_version`），四种执行结果，失败一键转缺陷（带用例/版本/需求/执行记录）。
- **测试策略**：版本级策略文档、版本化（M6）。
- **测试计划**：草稿→待评审→已批准→执行中→已完成→关闭/归档七态；评审接审批流（第五类单据）、变更留痕 `plan_change_log`；结构化准出条件（未满足 409 带 `unmet[{key,actual,expected,fixHint}]`）。
- **测试轮次**：R1 新功能 / R2 回归 / R3 缺陷验证，历史不可覆盖，关轮未执行 409。
- **执行分配与环境台账**：执行人 × 模块 × 用例数（差额 400）、环境字典（DEV/TEST/STAGING/PROD）。
- **自动化上报**：开放 API `POST /v1/test-executions`（AppKey + HMAC + 时间戳 + IP + scope），run_id+case_id 幂等，未知用例/版本 422 不落库；不自建执行器。
- 接口：`/test-cases`、`/test-modules`、`/test-plans`、`/v1/test-executions`；页面：用例库、计划列表/详情/执行。

## 8. 质量保证闭环（M6，`deliver-service/.../quality/*`）

- **测试报告**：8 段结构自动生成、版本化不可变、XLSX(8 sheet)/PDF 带水印导出、三级会签（测试负责人→产品→PMO），驳回整份作废出 v(N+1)。
- **版本质量门**：规则集（报告 PASS 且 7 天内、CONDITIONAL 需豁免、通过率 ≥95%/严格 100%、未关闭 P0/P1=0），提交前实时计算并固化 `quality_gate_snapshot`，409 列失败项 + 修复指引，直连旁路同拒（fail-closed）。
- **豁免**：规则级豁免（原因/影响/有效期 1–30 天），QG-04（P0/P1）硬红线不可豁免，到期自动失效。
- **生产回流**：`defect.source=PROD`、72h 观察窗逃逸判定（INSERT 一次判定，窗口变更不改史），回写版本质量统计。
- **指标**：FPY（R1 通过数/已执行数）、回归通过率、缺陷逃逸率、发布后 72h 缺陷数、回滚率，统一走 `MetricFormulas`。
- **Go/No-Go 评审**：评审记录 + NO-GO 需 PMO 二次确认（409 `NO_GO_CONFIRM_REQUIRED`）。
- 页面：质量门列表/详情、测试报告列表/详情、测试策略、环境台账、质量指标、Go/No-Go（8 页）。

## 9. 度量、看板与报表（r2 + M6）

- **指标字典**：定义/公式/负责人/版本/生效日；公式单点 `MetricFormulas`（查询层只取计数）。
- **多视角看板**：需求（类型/状态/域/厂商/企业）、周期（提报→入池→交付，含 P90）、人天三列（预估/实际/偏差）、厂商排名（准时交付率 + 承接量）。
- **岗位工作台**：待办中心 + 快捷动作 + 数据卡片 + 我的列表 + 消息，按角色预置模板。
- **自助报表**：4 数据集（需求/交付/审批效率/质量）+ 维度度量白名单，拖拽行/列/值/筛选出交叉表→图表，保存/共享/设为工作台卡片，导出 CSV/XLSX（默认私有，共享需手动）。
- 页面：报表、价值流、工作台、指标管理。

## 10. 通知与平台化（r2）

- **通知**：站内 + SMTP 邮件（审批待办/超时、发布结果、缺陷指派/重开、周报）+ 出站 Webhook（订阅/投递日志/签名）。
- **开放 API**：`api_client`（AppKey/HMAC/重试 5 次/调用日志/限流）；**字段级脱敏** `field_visibility` 四出口统一。
- **系统管理**：用户/组织/域/厂商/租户/权限/指标字典/集成配置（M7）/审计。
- 页面：管理后台 10 页 + 通知中心。

## 11. 数据模型与工程质量

- **迁移**：`V1__platform_schema.sql`（39 表）→ `V2` 列类型/`V3` 角色目录/`V4` 追溯索引/`V5__quality_management.sql`（14 表 + 5 表增列 + 5 指标）/`V6` 状态宽度/`V7` 环境字典/`V8`–`V12` 集成·协同·分析域/`V13__vendor_pm_role.sql`/`V14__release_flow_chain.sql`/`V15__automation_rule.sql`（自动化四表）/`V16__requirement_change.sql`（需求变更单两表）；共 **16** 个，历史迁移校验和不许变。
- **架构单点**（每条只有一份实现，验收时逐项核对）：`StateTables`、`ScopeSql`、`PermissionMatrix/RouteTable`、`MetricFormulas`、`GateEvaluator`、`QualityAggregator`、`AuditService`、`JwtCodec`、`HmacSigner`。
- **测试套件**：`make verify` 14 · `platform-verify` 167 · `platform-test-negative` 25 · `platform-unit` 140 · `quality-verify` 347 · `lint` 16 · `web typecheck/build` 0 error；`platform-perf` 6 项（列表 P95 0.216s、准入 0.019s、上报 20 并发 p95 0.020s）。

## 12. 进行中 / 明确不做

- **进行中（M7，r5）**：Jenkins 构建、GitLab MR 与 webhook、Sonar 质量门禁、Nexus 制品检索与晋级；带来准入 9 项、`integration_config`/`integration_sync_log`/`build_record`/`mr_sync`/`artifact_record` 等表与 3 个管理页；本地桩验收（`make integration-verify`）。
- **本轮（M8，r6，分支未合入）**：任务夹 [20261109-r6-ccode-cteam-ctest-p0/](20261109-r6-ccode-cteam-ctest-p0/)，20 条 AC，新增 11 张表（`wiki_space`/`wiki_page`/`wiki_page_version`/`wiki_comment`/`wiki_page_link`/`stage_definition`/`branch_policy`/`branch_policy_check`/`mr_comment`/`test_case_review`/`test_executor`）与 `mr_sync` 4 列、四主体 `actual_*`、`test_plan.data_note`；权限矩阵 42→56 格（14 个新码）；五个单点 `WikiVisibility`/`GanttWarnings`/`GanttConfirmTokens`/`FlowMetricFormulas`/`ExecutorHealth`。证据：`make collab-verify`（s0–s8，本地 GitLab 桩 127.0.0.1:19091）与 `make collab-perf`（AC-20 五项 P95）。
- **明确不做（本期非目标）**：CPack/CAgent/CWiki/CMeas/CCI/CFlow 其余六平台、CPack 制品平台本体、自建 CI 执行器、移动端、AI 辅助、表单自定义引擎、金额折算、多级会签、SSO、多语言、ES、甘特 FS/SS 依赖与关键路径、仓库托管。
- **遗留 P3（不阻塞）**：`PlanLifecycleService.java:165` 状态字面量收敛、`QualityGateService` 规则证据 upsert 需补文档、q4 脚本过时注释、横幅样式与键盘可达性人工补测。

## 13. 权限体系与判定同源（r18–r22、r27）

- **三层授权**：FUNCTION（功能码）/ MENU（页面）/ ACTION（动作码）三层写在同一张 `sys_role_permission`，按角色 × 租户；动作码 **72 个**、页面 **36 个**，种子 11 角色 × 168 格。
- **唯一判定**：`PermissionService`（45s 快照 + epoch 失效）三序判定；`RequirementService.allowedActions/ gateFiltered` 是动作集合的唯一来源，池/搜索/导出/详情**共用**（r27：`RequirementPoolQuery` 只许外调 `allowedActionsByRow`，静态检查 + 4d 段 `jq -c` 逐字符断言守护）。
- **防锁死**：`PLATFORM_ADMIN` 的 `org:manage`/`tenant:manage` 不可冻结，且必须保留 ≥1 名管理员；高危动作仅 3 个（强发、授权授予、停用用户），二次确认 + `highRiskGranted` 审计。
- **客户端**：`web/src/stores/auth.ts` 维护三层集合 + `canMenu`/`canAction`；写按钮统一「禁用 + 悬停原因」，探测调用走 `silentForbidden` 不跳全局 403（r25：`a6-write-button-gate` 24 条）。

## 14. 流程管控强化（r23、r26、r27）

| 管控点 | 机制 | 负向证据 |
|---|---|---|
| 拆解前置 | 拆 PDR 要求父 BUS `POOLED`；拆 RD / 直建 RD / PUT 改父 要求父 PDR `SCHEDULED/IN_DEV` | 409 `PARENT_NOT_POOLED` / `PARENT_NOT_SCHEDULED`，detail 带 `allowed[]`；被拒不落库 |
| 提报必填 | 缺 `domainIds` → 400 `VALIDATION_FAILED` | detail.field=domainIds（原为 500） |
| 工时评估 | 第五类单据 + `schedule`/`start_dev` 门 + ±20% `STALE` | 六态拦截、驳回原因留痕、改人天失效 |
| 动作集合同源 | 列表/搜索/详情 `allowedActions` 同一条判定链 | 4d 段 19 条 `jq -c` 原始数组逐字符相等 + 变异必红 |

## 15. 门禁与基线纪律

- 门禁脚本：`platform-verify` / `platform-test-negative` / `access-verify` / `rbac-verify` / `collab-verify` / `quality-verify` / `platform-demo-reset` / `analytics-i18n-verify`，全部 `make` 目标化。
- **下限只增不减**，实测值写入 `docs/teamflow/memory.md:36`；基线漂移时在任务夹顶部加「基线订正」行，**不改 AC 文本**。
- 负向脚本禁止条件跳过：r28 起需要前置数据的段必须自带夹具，夹具造不出来 **fail 不 warn**（避免门禁静默缩水）。

## 16. 门禁自身的可信度（r28、r31、r33–r38）

这一节记的不是产品功能，是「门禁说绿算不算绿」的几条硬约定——每一次都是被假绿咬出来的。

- **不许依赖脏工作树**（r31）：`release-flow-verify` 的提交卫生判据从 `git status --porcelain` 改成 `merge-base(main,HEAD)..HEAD` 区间，并内置变异自检（改旧迁移必红、新增未登记迁移必红）。门禁必须对「已提交」与「未提交」两种状态给同一个结论。
- **不许条件跳过**（r28、r36）：需要前置数据的负向段必须段内自造夹具，造不出来就 `fail`，禁止 `warn` 放过，也禁止 `>/dev/null` 吞掉建号 409 再靠登录 403 兜底。
- **不许顺序敏感**（r34）：写演示租户的门禁统一 `source scripts/lib/gate-fixture.sh`，用 `GATE_TAG` 打标、`trap` 自愈、teardown 断言残留 0；`gate-order-verify` 用 A/B 两种顺序各跑一遍证明互不污染。
- **不许依赖演示种子**（r35）：门禁自己造 BUS→PDR→RD 全链，静态检查 `[12]` 禁 `DEMO-R-|DEMO-C-|DEMO-REL-` 出现在 S7 区段。
- **不许有隐形残留**（r37、r38）：临时账号清理收敛到 `lib/temp-accounts.sh` 单一真源（4 前缀白名单 + 14 名保护 + 只删 DISABLED）；孤儿 join 行判定用 `temp_orphan_join_where()` 单一谓词覆盖 `sys_user_role` 与 `sys_user_domain`，「同租户无主」即红。
- **每条零断言都要有负向自检**：插入一条应当被数到的脏数据，证明计数 0→1→0，避免「断言退化成永不命中」的空跑（`gate-order` 第 19、20 条即此形态）。
- **口径只有一个数**：`Makefile` 帮助行、`memory.md`、任务夹文档里的门禁条数必须同批更新；已发生过三次漂移（`negative` 128/130、权限码 56、`gate-order` 15/19），现在由 PRD 的 AC-9/AC-10 强制核对。

## 17. 需求变更单（r40，2026-11-23）

**定位**：变更单是**留痕单据**，不是编辑表单——冻结 `before/after` 与影响快照、同事务起第 6 类审批、显式 `apply` 才写字段、应用后逐字段留证据。任务夹 [20261123-r40-req-change-order/](20261123-r40-req-change-order/)，流程见 [CHANGE-REQUEST-FLOW.md](CHANGE-REQUEST-FLOW.md)。

| 面 | 交付物 |
|---|---|
| 表 | `req_change`（状态/原因/两份 JSON 快照/impact/审批实例/apply 元数据，**无 FK**）、`req_change_item`（复合主键 `(change_id, field)`，主键即幂等约束）；`V16__requirement_change.sql`，V1–V15 不动、**items 只在 apply 落库** |
| 端点 | `POST /requirements/{id}/changes`（201）、`POST .../changes/preview`（200，不落库）、`GET .../changes?status=&page=&size=`、`GET /changes/{id}`、`POST /changes/{id}/apply`（200，`APPLIED`） |
| 领域单点 | `RequirementChangeFields`（白名单/7 键快照/归一/差异/早期态表 `editableFields`）、`RequirementChangeImpactAssessor`（8 键 impact）、`RequirementChangeValidator`（创建即拦 + apply 复验）、`RequirementChangeGuard`（PUT 收口） |
| 事务 | `RequirementChangeService`（创建：校验+快照+impact+同事务起审批+审计）、`RequirementChangeApplyService`（12 步单事务：状态闸→需求行锁→before 比对→复验→条件更新→RELEASE 双写→写字段→items→1 条审计→锁审计） |
| 审批 | `WorkflowVersion.BIZ_REQ_CHANGE` 第 6 类，默认 `PRODUCT → DOMAIN_OWNER` 两级；`RequirementChangeCallback` 只做 `PENDING→APPROVED/REJECTED/WITHDRAWN`，**绝不写需求字段**；`RequirementChangeSummaryProvider` 供审批中心「需求变更」摘要与深链 |
| 权限 | 动作码 `req.action.change_request` / `req.action.change_apply`（73→**75**）、`PermissionRouteTable` 5 条路由规则、`VENDOR_PM` 显式 DENY 两条；**不进** 16 条状态迁移矩阵，零新菜单码 |
| 前端 | 第 10 个 Tab「变更」+ 720 四步抽屉（第 ④ 步必须真 preview）+ 560 编辑抽屉（按 `editableFields` 锁定）+ 深链 `/requirements/:id/changes/:changeId` + `409 CHANGE_REQUIRED` banner；`APPROVED` 文案「已通过 · 待应用」与 `APPLIED` 彻底分开 |
| 事件 | apply 只写 1 条 `REQUIREMENT_CHANGE_APPLIED` 审计，`AutomationEventMapper` 派生每字段 1 条 `FIELD_CHANGE`；规则字段词表扩到 8 个（7 可变更 + `owner_user_id`），title-only 规则可保存 |
| 门禁 | `make change-verify` = `scripts/change-verify.sh`（S1 迁移与结构 5 / S2 申请与影响 8 / S3 审批映射 6 / S4 应用正负 8 / S5 人天与锁 7 / S6 收口与审计查询 6 = **40 条**；`--static-only` 12 条免栈、`--twice` 连跑两次比对）；`make test` 在 `platform-verify` 之后接一步 |
| 计数迁移 | 动作 73→**75**、每角色 171→**173**、`sys_role_permission` 1881→**1903**、ACTION 格 803→**825**（FUNCTION 671 / MENU 407 不变）；`s0/s1/s2/s5/s7/s8/_lib/rbac-verify/platform-verify/platform-demo-reset` 同批更新，Flyway 断言 15→**16** |
| 本轮不做 | 变更回滚（再开一张单，`before` 冻结成当前值形成审计链）、跨类型合并单、批量应用、变更单评论/附件 |

## 17. 产品需求评审 + 厂商工时评估（r46，第 38 页 `pdr.review`）

| 维度 | 事实 |
|---|---|
| 数据 | `V17__project.sql`（`project` / `project_member`）、`V18__pdr_review.sql`、`V19__pdr_review_opinion.sql`、`V20__pdr_review_opinion_version.sql`、`V21__report_definition_dataset_width.sql`；Flyway 最高成功版本 **21** |
| 顺序门 | PDR 必须**先评审 → 再指派厂商 → 再厂商评估 → 才能排期/拆 RD**：`409 PDR_REVIEW_REQUIRED` / `VENDOR_NOT_ASSIGNED` / `ESTIMATE_NOT_APPROVED`；换厂商作废原评估（`STALE`），子 RD 进 `IN_DEV` 后换厂商 `409 VENDOR_LOCKED` |
| 评审单 | 项目组成员多选（项目组为空回退 产品经理 + 域负责人，`fallback:true`）、`MODE_ALL` 全员通过、可驳回/催办/撤销；**同一人可提多条意见**，每条独立分类（9 类字典）、结论、附件、状态（OPEN/TASKED/RESOLVED） |
| 意见转任务 | `POST /pdr-reviews/{id}/opinions/{opinionId}/to-task` 复用交付域任务表，回写 `task_id` + `status=TASKED` + 审计 `PDR_OPINION_TO_TASK`；重复转 409、非评审人 403、跨服务失败 503 回滚 |
| 附件 | 复用 `/attachments`，新增 `bizType=PDR_REVIEW`；仅本次评审的评审人/发起人可上传、评审中可上传、结束后只读；跨厂商/非成员下载 **404** |
| 统计 | `GET /pdr-reviews/stats?groupBy=CATEGORY|REVIEWER|DECISION`；分析域注册 `pdr_review`、`pdr_review_opinion` 两个数据集，报表/看板/导出同源（`PdrReviewDatasetParityTest` 钉住交叉表 == stats） |
| 权限 | 功能码 60→**61**（新增 `req:review`）、页 37→**38**（`pdr.review`）、动作 75→**81**（`pdr_review_start`/`opinion_submit`/`conclude`/`close`/`opinion_to_task`/`vendor_change`）、`sys_role_permission` 1903→**1980**、每角色 **180** 格 |
| 门禁 | `make pdr-verify` = `scripts/pdr-flow-verify.sh` **66 条**（S1 前置 / S2 评审 / S3 顺序门 / S4 换厂商 / S5 附件 / S6 统计与多条意见转任务），`scripts/tests/pdr/_lib.sh` 共享原语，teardown 残留 0 |
| 执行方式 | **离线 Agent Teams 执行**（TeamFlow 宿主的 `subagents` 注册表为空，`teamflow_start` 恒报 noProvider）：后端/QA 门禁/前端/门禁修复分别由子代理完成，Lead 复验并提交 |

## 19. 需求基线：锁定冻结 / 差异 / 重拍（r48）

| 维度 | 事实 |
|---|---|
| 数据表 | `req_baseline`（`code BASE-<releaseCode>-<n>`、`status ACTIVE\|SUPERSEDED`、`member_count`、`total_estimate_days`、`content_hash CHAR(64)`、`frozen_at`）+ `req_baseline_item`（12 字段快照，PK `(baseline_id, requirement_id)`），迁移 **V24** |
| 冻结 | `ReleaseService.lock()` 同事务 `freezeOnLock`；已 LOCKED 早返回也调用（幂等 + 自愈历史锁定版本）；同版本 ACTIVE ≤1 |
| 接口 | `GET /releases/{id}/baselines`、`GET …/baselines/{bid}`、`POST …/baselines {reason}`、`GET …/baselines/{bid}/diff?against=CURRENT|<bid>`、`GET …/baselines/{bid}/export.xlsx` |
| 差异 | `added[] / removed[] / changed[{requirementId,code,field,before,after,changeCode?}]` + `summary`；`field` 用 camelCase（`estimateDays`…），方向恒「基线→对照」；无差异返回三空数组非 404 |
| hash | 规范序列化（12 字段 `|` 连、行间 `\n`、末尾不加换行、`|`/换行/反斜杠转义、null=`∅`、人天 2 位）→ SHA-256；写入算一次、门禁再查一次 |
| 变更单号 | `req_change` 无 code 列 → 派生 `CHG-<id>`（`RequirementChangeFields.codeOf`），diff/详情/对话统一 |
| 权限 | 查看 `release.detail`；拍/重拍新动作 **`release.action.baseline`**（功能码 `release:plan`），DEV 显式 DENY；计数 83→**84** 动作 / 182→**183** 每角色 / 2002→**2013** 授权（Grid 913→**924**） |
| 隔离 | items 走 `ScopedJdbc`（厂商只见本厂商成员）；跨租户 404；`memberCount` 保留快照真值 |
| 锁后语义 | `PUT /requirements/{id}` → 409 `RELEASE_LOCKED`（前置判断前移到 `RequirementService`，空 patch 仍 200） |
| 预期演示 | reset 后 `DEMO-REL-1`=PLAN、0 基线（`DemoFixture.DELETE_ORDER` 已含两张基线表）；锁定即得 12 项基线 |
| 门禁 | `make baseline-verify` → `scripts/baseline-verify.sh` **34** 条（S1 冻结/hash、S2 重拍、S3 差异、S4 变更单来源、S5 锁后 PUT、S6 隔离权限、S7 导出、S8 自检），含 3 条负向自检 + teardown 双口径残留 0 |
| 单测 | `mvn -pl req-service -am test` → **486**（新增 `ReqBaselineHasherTest` 9 / `ReqBaselineServiceTest` 7 / `ReqBaselineExportTest` 2）|
| 不做 | 前端基线卡与差异 UI（契约 §10 下一轮）、多版本时间轴、基线级审批、按人/域切片 |
| 执行方式 | TeamFlow 宿主 `subagents` 注册表仍为空 → 离线 Agent Teams（`be-baseline` + `qa-baseline` + Lead 集成），全部门禁与验收保留 |

## 18. 需求池运营：相似 / 我也需要 / 合并重复（r47）

| 维度 | 事实 |
|---|---|
| 数据 | `V22__requirement_follow.sql`（`requirement_follow` 唯一键 `(tenant_id, requirement_id, user_id)`）、`V23__requirement_merge.sql`（`requirement.merged_into_id` / `close_reason` + 索引）；Flyway 最高成功版本 **23** |
| 相似检索 | 2-gram 打分：同标题 3.0 + 同类型 0.5 + 同域 1.0（参照域=`domainId` 参数）+ 细粒度重合 +0.5；`GET /requirements/similar?title&domainId&limit` 与 `GET /requirements/{id}/similar`；只回 ACTIVE 且未合并 |
| 我也需要 | `POST /requirements/{id}/follow {note?}`（201 幂等）、`DELETE .../follow`（204）、`GET .../followers?page&size`（含 orgs 聚合）；热度 `followCount/followedByMe` 由 `RequirementFollowQuery` 单点批量查，列表与详情同源 |
| 合并重复 | `POST /requirements/{id}/merge {targetId, reason}`：6 条前置 + 单事务（源 CLOSED+`close_reason=MERGED`+`merged_into_id`、跟单迁移去重、子需求 reparent、审计 `REQUIREMENT_MERGED`）；重复合并 409 `ALREADY_MERGED`、目标已合并 `TARGET_MERGED`、成环 `MERGE_CYCLE`、终态 `REQUIREMENT_CLOSED` |
| 权限 | 动作 81→**83**（`req.action.follow` 挂 `notification:read`、`req.action.merge_duplicate` 挂 `req:review`，未复用被状态机占用的 `req.action.merge`）、`sys_role_permission` 1980→**2002**、每角色 **182**；`s2` 覆盖例外 11→**12**（域负责人对 `merge_duplicate` DENY） |
| 前端 | 提报相似提示（400ms 防抖）、详情「需求热度」卡 + 跟单人抽屉、合并弹层（搜索/相似选目标/原因/错误码）、列表「已并入 #N」与「N 人需要」徽标 |
| 门禁 | `make pool-ops-verify` = `scripts/pool-ops-verify.sh` **33 条**（P1 相似 7 / P2 跟单 9 / P3 合并 9 / P4 回归 8），`scripts/tests/pool/_lib.sh` 共享原语，teardown 双口径残留 0 |
| 演示数据 | 需求 12→**13**（新增 `DEMO-R-13`）、账号 14→**15**（新增 `biz2`）、`DEMO-R-02` 预置 6 条跟单 |

## 20. 项目组 / 项目 / 产品 / 模块 四级主数据与项目级隔离（r49）

| 维度 | 事实 |
|---|---|
| 数据 | `V25__project_product_module.sql`：新表 `project_group` / `product` / `module` / `project_product`（PK `(project_id, product_id)`）；`project` +`group_id`/`vendor_id`/`line(SELF|VENDOR)`/`start_date`/`end_date`；`requirement` +`product_id`/`module_id`；information_schema 守卫 + PREPARE/EXECUTE、无 FK、历史行 NULL；Flyway 最高 **25** |
| 结构 | 项目组 → 项目 → （项目 × 产品 多对多）→ 模块；**产品跨项目共享**（业务方拍板），模块挂在产品下；`module` 唯一键 `uk_module_name(product_id, name)` |
| 隔离 | `ProjectHeaderInterceptor`（`config/WebConfig.java:47-49`）读 `X-Project-Id`；`ProjectScope` 三档：带头→只该项目、管理者不受限、否则「我参与的活跃项目」；SQL 叠加 `project_id IS NULL OR project_id IN (:__projIds)`（空集合写 `0L` 防 `IN ()`）；R1 列表不可见 / R2 详情 404 / R3 管理者全见 / R4 产品须在项目启用 / R5 模块属产品 / R6 越权头 403 / R7 与既有 domain·vendor·org 过滤 AND 叠加 |
| 接口 | `GET/POST /project-groups`、`GET/POST /products`、`GET/POST /modules`、`GET /projects/mine`、`GET/POST/PUT /projects`、`PUT /projects/{id}/products`、`GET/POST/DELETE /projects/{id}/members`；`CreateProject`/`UpdateProject` 支持 `groupId/line/vendorId/startDate/endDate` |
| 权限 | 新功能码 `project:manage`（页 `admin.projects` "项目与产品"，PLATFORM_ADMIN+PMO）；新动作 `project.action.manage`（其余角色 DENY，DEV/QA/VENDOR_PM 显式 DENY）；计数：页 **39**、功能码 **62**、动作 **85**、每角色 **186**、授权 **2046**（62+39+85）、ACTION 格 **935**、FUNCTION 格 **682** |
| 需求字段 | 列表/详情/`export.csv`/版本详情 `requirements[]` 四处同源返回 7 个字段（projectId/Code/Name、productId/Name、moduleId/Name） |
| 门禁 | `make project-model-verify` → `scripts/project-model-verify.sh` **36 条**（S1 主数据 CRUD / S2 多对多 / S3 四处同源 / S4 筛选真值 / S5 项目隔离 / S6 mine 与成员 / S7 厂商叠加 + 跨租户 / S8 演示口径 + 负向自检 + teardown），3 条负向自检 + 3 个端到端变异（成员集合 +1、不存在 id、去掉隔离头）均可变红 |
| 单测 | `mvn -pl req-service -am test` → **521**（新增 `ProjectCatalogServiceTest` 14 / `ProjectScopeTest` 9 / `ProjectServiceTest` 17） |
| 遗留 | `sprint/task/defect/release` 尚无 `project_id` 列（对它们只做成员校验、不追加 SQL 过滤，下一轮补列）；`/products` 返回数组而 `/project-groups` 返回 Page（分页语义不一致）；成员端点缺 `@PreAuthorize` 致 403 detail 误导；演示项目 id 每次 reset 漂移（按 code 现查）；`startDate/endDate` 的 PUT 语义 null=不改，暂不支持清空 |
| 执行方式 | TeamFlow 宿主 `subagents` 注册表仍为空 → 离线 Agent Teams（`be-proj` + `qa-proj` + Lead 集成），全部门禁与验收保留 |

## 21. 自定义字段体系（r50）

| 维度 | 事实 |
|---|---|
| 数据 | `V26__custom_field.sql`：`custom_field_def`（`uk_cfd_code (tenant_id,biz_type,scope_key,code)`，`scope_key` 为生成列 `IFNULL(scope_project_id,0)`；另有 `uk_cfd_project_code`、`idx_cfd_effective`、`idx_cfd_project`）+ `custom_field_value`（TEXT/TEXTAREA/USER→`value_text`、NUMBER→`value_number`、DATE→`value_date`、SELECT→`value_text`、MULTI_SELECT→`value_json`）；Flyway 最高 **26** |
| 能力 | 6 种 bizType（REQUIREMENT/DEFECT/TASK/TEST_CASE/RELEASE/DEPLOY_ORDER）× 7 种 valueType（TEXT/TEXTAREA/NUMBER/DATE/SELECT/MULTI_SELECT/USER）；项目级定义覆盖租户级；`required` 在对象进入审批/提交时校验 |
| 接口 | `GET/POST /api/req/admin/custom-fields`、`PUT/DELETE /api/req/admin/custom-fields/{id}`、`GET /custom-fields/effective?bizType&projectId`、`GET/PUT /custom-fields/values?bizType&bizId` |
| 校验 | R1 定义合法性（`INVALID_BIZ_TYPE`/`INVALID_FIELD_TYPE`/`INVALID_OPTIONS`/`INVALID_FIELD_CODE`/`DUPLICATE_FIELD_CODE`/`IMMUTABLE_FIELD_PROPERTY`）、R3 必填（`FIELD_REQUIRED`）、R4 类型（`FIELD_TYPE_MISMATCH`/`FIELD_OPTION_INVALID`/`FIELD_USER_NOT_FOUND`）、R6 项目覆盖、R7 隔离（404 不泄露存在性） |
| 同源 | 列表 `customFields` 批量一次查（无 N+1）、详情、`export.csv` 末尾列、版本详情；筛选 `cf_<code>` / `__in` / `__gte` / `__lte` 走 SQL 真值而非内存过滤 |
| 权限与计数 | 复用功能码 `org:manage`；新页 `admin.custom-fields`（"自定义字段"）；新动作 `customfield.action.manage`（PLATFORM_ADMIN+PMO ALLOW，DEV/QA/VENDOR_PM 显式 DENY）。计数：页 **40**、功能码 **62**、动作 **86**、每角色 **188**、授权 **2068**（62+40+86）、ACTION 格 **946**、MENU 格 **440**、FUNCTION 682 |
| 门禁 | `make custom-field-verify` → `scripts/custom-field-verify.sh` **46 条**（S1 定义 / S2 生效集 / S3 写读与全量替换 / S4 详情·列表·导出同源 + 批量查询 / S5 筛选真值 / S6 必填拦截 / S7 隔离与权限 / S8 自检与回退），`--static-only` 17 条自检，teardown 双口径残留 0（含一次性 t2 租户） |
| 单测 | `mvn -pl req-service -am test` → **598**（新增 `CustomFieldRulesTest` 313 行 / `CustomFieldFiltersTest` 231 / `CustomFieldServiceTest` 484） |
| 演示数据 | REQUIREMENT 3 字段（cost_center / impact_systems / go_live_window）+ DEFECT `root_cause_type` + RELEASE `release_train`，共 4–5 条定义、15+ 条值；**演示字段一律非必填**（必填会拦所有脚本创建的演示/夹具需求，必填语义由门禁自建定义证明） |
| 执行方式 | TeamFlow 宿主 `subagents` 注册表仍为空 → 离线 Agent Teams（`be-cf` + `qa-cf` + `fe-cf` + Lead 集成），全部门禁与验收保留 |

## 22. 项目复盘（r51）

| 维度 | 事实 |
|---|---|
| 数据 | `V27__retrospective.sql`：`retrospective`（`code` `RTO-<n>`/`RTO-DEMO-*`、`type` `PHASE|INCIDENT`、`trigger_reason`、`status` `DRAFT|IN_PROGRESS|REVIEWING|CLOSED|CANCELLED`、五段正文 `objective/actual/highlights/problems/risks`、`incident_scope`，另加 `domain_id`/`vendor_id` 供行级隔离）、`retro_requirement`（多对多，含 `tenant_id` 供 reset 幂等）、`retro_action`（内容/责任人/截止/验证方式/状态 `OPEN|DOING|DONE|VERIFIED|CANCELLED`、`reminder_sent_at`/`escalated_at` 幂等留痕）；Flyway 最高 **27** |
| 规则 | R1 触发条件（PHASE 必带版本；INCIDENT 必带回滚/P0/P1 原因且关联缺陷须 P0/P1）→ 400 `RETRO_TRIGGER_NOT_MET`；R2 关联同租户可见、需求去重上限 50；R3 状态机 `DRAFT→start→IN_PROGRESS→submit_review→REVIEWING→close→CLOSED`（`CANCELLED` 仅前两态）；R4 关闭前措施必须收口（409 `RETRO_ACTIONS_OPEN`，detail.openSeqs）、`DONE→VERIFIED` 需 `retro.action.verify` 且不许跳级；R5 到期 D-3 提醒 + 逾期升级 PMO（`reminder_sent_at`/`escalated_at` 幂等，另有手动入口 `POST /retrospectives/reminder-scan`）；R6 故障类（回滚/P0/P1）提交评审前须 ≥1 附件（409 `RETRO_INCIDENT_REPORT_REQUIRED`）；R7 建单按 `RETROSPECTIVE` 生效集校验自定义字段必填；R8 建单/流转/措施增删改全审计 |
| 接口 | `GET/POST /retrospectives`、`GET/PUT /retrospectives/{id}`、`POST/PUT/DELETE …/actions`、`POST …/transitions`、`POST /retrospectives/reminder-scan`、`GET /releases/{id}/retrospectives`（+单数别名）、`GET /requirements/{id}/retrospectives`；列表行内嵌 `actionStats{total,open,done,verified,cancelled,overdue}`，详情带 `allowedTransitions` |
| 复用 | 自定义字段（`RETROSPECTIVE` bizType，白名单扩展）与附件（`BIZ_RETROSPECTIVE`，含越权 404）；通知走既有 `NotificationWriter`（best-effort） |
| 前端 | `web/src/views/retro/{RetroListView,RetroDetailView,retroFlow.ts}`、`web/src/views/req/tabs/RetrospectivesTab.vue`（需求/版本反查 tab）、`web/src/components/retro/RetroPill.vue`、`web/src/api/retrospectives.ts`；导航「协作 → 项目复盘」 |
| 权限 | 页 **41**（`retrospectives` + `retro:view`）、功能码 **64**、动作 **90**（`retro.action.create/manage/verify/submit`）、每角色 **195**、授权 **2145**（t1；分布 FUNCTION 704 / MENU 451 / ACTION 990）；`retro.action.submit` 绑 `retro:view` 故 11 角色全 ALLOW，「只能改本人措施」由服务层按 `ownerUserId` 再判；`PUT …/actions/{id}` 的路由是页级，授权在服务层 |
| 门禁 | `make retro-verify` → `scripts/retro-verify.sh` **48 条**（S1 建单触发 9 / S2 五段与字段 6 / S3 状态机 7 / S4 措施与提醒 10 / S5 附件 4 / S6 双反查 3 / S7 隔离权限 4 / S8 负向自检 + teardown 5）；3 条负向自检（tenantId 不放大范围、缺陷 P1→P2 后建单变红、required 开关翻转）、`--dry-run`/`--static-only` 17 条、teardown 双口径残留 0 |
| 单测 | `mvn -pl req-service -am test` → **632**（新增 `RetroRulesTest` 13 / `RetroErrorsTest` 7 / `RetrospectiveServiceTest` 14） |
| 执行方式 | TeamFlow 宿主 `subagents` 注册表仍为空 → 离线 Agent Teams（`be-retro` + `qa-retro` + `fe-retro` + Lead 集成） |

## 23. 发布单据化：用户测试申请 / 发版申请（r52）

- **迁移**：`V28__release_orders.sql` — `deploy_order` 加 `order_type`（`USER_TEST`|`PROD_RELEASE`，老数据默认后者）、`user_test_order_id`、`interop_report_attachment_id`，索引 `idx_do_type(tenant_id,release_id,order_type)`、`idx_do_user_test(tenant_id,user_test_order_id)`；`release` 加 `interconnect BIT(1)`。
- **规则**：R1 类型↔目标环境（`USER_TEST`→`TEST|UAT`、`PROD_RELEASE`→`PROD`，改类型 409 `IMMUTABLE_ORDER_TYPE`）；R2 两段式前置（生产单需同版本 `USER_TEST` 单 `status=EXECUTED` 且 `execution_result=PASS`，否则 409 `USER_TEST_REQUIRED`；一单只能撑一张生产单，重复 409 `USER_TEST_ALREADY_USED`）；R3 提交时间窗（`planned_release_date` 为锚：`USER_TEST` ≥3 天、`PROD_RELEASE` ≥1 天，409 `SUBMIT_WINDOW_EXCEEDED`）；R4 涉互联互通（`release.interconnect=1` 的生产单必须挂 `DEPLOY_ORDER` 附件，409 `INTEROP_REPORT_REQUIRED`）；R5 自定义字段两个新 bizType（`DEPLOY_USER_TEST`/`DEPLOY_PROD_RELEASE`）；R6 独立审批链（`REQ_USER_TEST` v5 单级 QA 会签、`REQ_PROD_RELEASE` v6 两级 PMO→PLATFORM_ADMIN，`wf_flow_binding` 6→12 槽）；R7 `PUT /deploy-orders/{id}/user-test-result` 登记 `PASS|FAIL`；R8 审计 `DEPLOY_ORDER_USER_TEST_RESULT` 等。
- **接口**：`POST /deploy-orders`（收 `orderType/targetEnv`）、`PUT /deploy-orders/{id}`（改类型/换前置单均 409 不可变）、`GET /deploy-orders?orderType=`、`PUT /deploy-orders/{id}/user-test-result`、`PUT /releases/{id}`（`interconnect`）。
- **计数**：**不变** 页 41 / 功能码 64 / 动作 90 / 每角色 195 / 授权 2145；Flyway **27→28**。附件白名单新增 `DEPLOY_ORDER`（pdf/docx/xlsx/png/jpg/zip/csv/md 与 PDR 同一份）。
- **门禁**：`make release-order-verify` **32 条**（S1 类型环境 5 / S2 两段式 6 / S3 时间窗 5 / S4 联调 4 / S5 自定义字段 4 / S6 审批链 4 / S7 回归与变异自检 2 / S8 清理 2），连跑两次 32/32；单测 **673**。
- **演示数据**：`DEMO-REL-1` 保持 `interconnect=0`、不新增版本与发布单；两条 `DEPLOY_*` 演示字段均为非必填。
- **执行方式**：离线 Agent Teams（TeamFlow 宿主 `subagents` 注册表为空）。

## 24. 迭代增强（r53）

- **需求 ↔ 迭代直连**：`V30__sprint_requirement.sql` 给 `requirement` 加 `sprint_id` + `idx_req_sprint`；`PUT /requirements/{id}/sprint`（挂/移出，null 表示移出并回 `previousSprintId`）、`GET /sprints/{id}/requirements`、列表/详情/导出都带 `sprintId/sprintName`。
- **迭代生命周期**：`PUT /sprints/{id}`（仅 PLANNING）、`POST /sprints/{id}/actions {start|close}`；`SPRINT_NOT_PLANNING` / `SPRINT_ALREADY_ACTIVE` / `SPRINT_HAS_OPEN_TASKS`。
- **燃尽图**：`GET /sprints/{id}/burndown?from=&to=` 返回逐日点（`date/idealHours/remainingHours/doneHours`），首日 ideal = 剩余工时之和、末日 0，窗口越界自动裁剪，空迭代回 `points:[]` + `reason=SPRINT_HAS_NO_TASKS`。
- **资源日历**：`GET /resources/calendar?from=&to=&userId=&capacityHours=`，按人×天展开未完成任务工时，`assignedHours > capacityHours` 进 `conflicts`；容量默认 `resource.daily.capacity=8`，`capacityHours` 为只读覆盖（无配置表的替代方案）。
- **权限**：新动作 `req.action.sprint_assign`（menu `req.pool`）；`RbacSeeder` 新增 `ACTION_RESTRICT_OVERRIDES`（DEV → RESTRICTED：可挂自己负责的需求）。
- **计数**：页 41 / 功能码 64 / 动作 **91** / 每角色 **196** / 授权 **2156** / 分布 704·451·1001 / Flyway **30**。
- **门禁**：`make sprint-verify`（38 条 S1–S7），单测 req 678 + deliver 91；既有 18 套门禁全部保持绿。

## 25. 需求池多字段组合查询 + 可保存视图（r54）

- 迁移 V31 建 `pool_view`（`uk_pool_view_name (tenant_id, owner_id, name)`、`idx_pool_view_owner`、`idx_pool_view_scope`；无 FK）。
- 多值/运算符：`status=POOLED,SCHEDULED`、`__in`、`__ne`、`__isnull`（`PoolQueryParser`，解析器同时服务列表、导出与视图应用）；`ALL/ANY/*` 视为不过滤；`status/priority/type` 白名单校验（400 + `detail.field` + `allowed[]`），状态白名单含终态 `CLOSED/ACCEPTED_CLOSED/DONE`。
- 视图：`GET/POST /requirements/views`、`GET/PUT/DELETE /requirements/views/{id}`、`PUT /requirements/views/{id}/default`；`?viewId=` 应用（显式参数覆盖）；`definition` 规范形（filters/sort/columns，列白名单 28 列，未知列裁剪、未知键 400 `INVALID_VIEW_DEFINITION`）；审计 `POOL_VIEW_CREATE/UPDATE/DELETE/DEFAULT`。
- 权限：新动作 `req.action.pool_view_manage`（menu `req.pool`、功能码 `notification:read`，11 角色 ALLOW，PRODUCT 需显式覆盖）；视图私有/共享隔离在服务层。
- 计数：页 41 / 功能码 64 / 动作 92 / 每角色 197 / 授权 2167 / ACTION 格 1012 / Flyway 31。
- 门禁：`make pool-query-verify` 43 条（S1 多值、S2 运算符、S3 视图 CRUD、S4 应用视图、S5 同源、S6 隔离、S7 审计与默认、S8 自检）；既有 19 套保持全绿；单测 736。
- 执行方式：离线 Agent Teams（TeamFlow 宿主 `subagents` 注册表为空）。

## 26. 测试遗留缺陷处置（r55）

- **迁移**：`V32__defect_disposition.sql`（`defect_disposition` 表 + 3 索引 + 生成列 `active_key` 保「一缺陷一在案」；无 FK，两段 information_schema 守卫）。
- **接口**：`GET /defects/legacy?releaseId=&includeClosed=&status=&measure=&overdue=`（裸数组）、`GET /defects/legacy/summary`、`POST /defects/{id}/disposition`、`PUT /defects/dispositions/{id}`、`POST /defects/dispositions/{id}/close`、`GET /defects/{id}/dispositions`、`POST /defects/legacy/reminder-scan`。
- **规则**：R1 只允许 PUBLISHED 版本的未关闭缺陷；R2 一缺陷一 ACTIVE 处置；R3 三种措施与目标版本校验；R4 豁免原因 ≥10 字、P0/P1 禁豁免；R5 缺陷落 CLOSED 时自动结案处置；R6 逾期判定（`due_date < 今天`）与每日 09:30 提醒（同日同处置只发一条）；R7 四类审计；R8 隔离与权限（厂商只见本厂商缺陷）。
- **计数**：页 41 / 功能码 64 / 动作 **93** / 每角色 **198** / 授权 **2178** / ACTION 格 **1023** / Flyway **32**。
- **门禁**：新增 `make legacy-defect-verify` **41 条**（S1–S8），既有 20 套保持全绿；单测 deliver **131**（+40）、req **736**。
- **执行方式**：TeamFlow 宿主仍不可用（子代理注册表为空），本轮由 Agent Teams 离线执行，Lead 复验与提交。

## 27. 逾期中心与工作量视图（r56）

- **范围**：五类对象（需求/迭代/缺陷/发布单/复盘措施）的逾期统一聚合 + 工作量视图 + 每日提醒。
- **接口**（deliver-service，网关 `/api/deliver`）：`GET /attention/summary`、`GET /attention/items`（`type`/`ownerId`/`domainId`/`severity`/分页）、`GET /attention/workload`（`from`/`to`/`groupBy=USER|DOMAIN`）、`POST /attention/reminder-scan`（ADMIN/PMO）。
- **判定单点**：`deliver-service/src/main/java/com/example/deliver/attention/AttentionOverdueCatalog.java`（五类条件、终态集、排序、severity 来源都在一处）。
- **不新增表、无迁移**：Flyway 保持 **32**；提醒去重靠 `notification`（`type=ATTENTION_OVERDUE`，`biz_id=userId`，当天）与审计 `ATTENTION_REMINDER_SCAN`。
- **计数**：页 **42**（+`attention.center`）/ 功能码 **65**（+`attention:view`）/ 动作 **93**（不变）/ 每角色 **200** / 授权 **2200** / FUNCTION **715** / MENU **462** / ACTION **1023**。
- **门禁**：`make attention-verify` **54** 条（S1 同源、S2 五类边界、S3 排序分页、S4 隔离、S5 workload、S6 提醒幂等、S7 权限与登记、S8 计数与自检）。
- **执行方式**：TeamFlow 宿主 `subagents` 注册表仍为空，本轮继续离线 Agent Teams（backend/QA/frontend 三路并行，Lead 集成与验收）。

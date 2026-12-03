# 整体验收与演示包（2026-12-03）

> 本文是**对外演示/交付前的总验收单**，不是新需求的 PRD。它把 r1–r56 的已交付能力、验收证据（门禁 + 单测 + 构建）、演示资产（视频/截图/账号）和已知边界汇总到一页，便于照着走一遍。
> 基线：`main`（r56 合并后）、数据库 `devops_platform`、Flyway 32、演示数据 `make platform-demo-reset` 复位后。

## 1. 一句话结论

系统已覆盖「需求 → 评审 → 排期 → 拆解 → 工时评估 → 研发交付 → 测试 → 发布（两段式）→ 质量门/基线 → 验收关闭」主干，外加**四级主数据与项目级隔离、三层 RBAC、自定义审批与自动化规则、自定义字段、复盘、逾期中心、自助报表**；本机 23 套门禁 + 两个服务单测 + 前端构建全绿，可直接演示。

## 2. 规模与版本

| 维度 | 数字 | 说明 |
|---|---|---|
| 后端 Java | **633** 文件 / **107,164** 行（`src/main`） | `platform-*` 契约与公共层 + `req-service` + `deliver-service` + `api-gateway` |
| 测试 | **114** 个 `*Test.java` | JUnit + JSON 断言 |
| 前端 | **180** `.vue` + **70** `.ts` | Vue3 + Element Plus + ECharts |
| 数据库 | **101** 张表 / **32** 个 Flyway 迁移 | MySQL 9.6，单库多租户（ROW 级隔离） |
| 页面 / 功能码 / 动作 | **42 / 65 / 93** | `sys_menu` / `sys_role_permission.FUNCTION` / `sys_action` |
| 授权矩阵 | **11 角色 × 200 = 2200** 行 | 每角色固定 240 槽内 200 条显式档位 |
| 脚本 | **45** 个 `scripts/*.sh`（其中 **24** 个门禁） | 含 1 个一键 `make test` 聚合 |
| 截图 / 视频 | **82** 张 / **5 组**（18 个文件） | `docs/teamflow/demo-shots/`、`docs/teamflow/demo-video/` |

版本台账（r1–r56）见 [`DELIVERED-MODULES.md`](DELIVERED-MODULES.md) §0；能力清单见同文 §1–§27。

## 3. 验收证据

| 门禁 | 覆盖 | 结果 |
|---|---|---|
| `demo-reset` | 复位演示数据 | **80/80** |
| `platform-verify` | 主干 AC-1..AC-21 | **208/208** |
| `platform-test-negative` | 负向用例（应拒且不落库） | **132/132** |
| `access-verify` | 角色×页面准入 / 隔离 / 导航 / 写按钮 | **219/219** |
| `rbac-verify` | 三层 RBAC 与注册表等价 | **113/113** |
| `collab-verify` | 协作域（甘特/Wiki/价值流/规则等） | **257/257** |
| `pdr-flow-verify` | PDR 评审 + 厂商工时评估顺序门 | **66/66** |
| `pool-ops-verify` | 需求池运营（相似/跟单/合并） | **33/33** |
| `pool-query-verify` | 多字段组合查询 + 保存视图 | **43/43** |
| `baseline-verify` | 需求基线冻结/差异/重拍 | **34/34** |
| `project-model-verify` | 项目组/项目/产品/模块 + 项目级隔离 | **36/36** |
| `retro-verify` | 项目复盘（措施闭环/提醒） | **48/48** |
| `custom-field-verify` | 自定义字段（6 biz × 7 类型） | **46/46** |
| `release-flow-verify` | 发布分级审批链 + 四段链路 | **44/44** |
| `release-order-verify` | 发布单据化（两段式/时间窗/联调报告） | **32/32** |
| `change-verify` | 需求变更单闭环 | **46/46** |
| `gate-order-verify` | 门禁自身可信度（顺序/残留/基线） | **21/21** |
| `editability-verify` | 字段可编辑性与变更受控 | **30/30** |
| `automation-verify` | 自动化规则（防循环/限流/幂等） | **40/40** |
| `sprint-verify` | 迭代增强（挂载/燃尽/资源日历） | **38/38** |
| `legacy-defect-verify` | 测试遗留缺陷处置 | **41/41** |
| `attention-verify` | 逾期中心与工作量 | **54/54** |
| `lint` | 静态纪律（L1–L25） | **25/25** |

> 以上 23 套于 2026-12-03 在本机逐个真跑（先 `platform-demo-reset` 再串联），全部 exit 0；其中 `platform-verify` / `release-flow-verify` / `gate-order-verify` 自带「退出复位 + 基线干净」收尾断言。

单测与构建：

| 项 | 结果 |
|---|---|
| `mvn -pl req-service -am test` | **742** 测试，0 失败 0 错误 |
| `mvn -pl deliver-service -am test` | **173** 测试，0 失败 0 错误 |
| `web npm run build`（vue-tsc + vite） | **0 错误**，`built in 9.09s` |

## 4. 演示资产

### 4.1 视频（`docs/teamflow/demo-video/`）

| 组 | 文件 | 时长 | 用途 |
|---|---|---|---|
| 全景配音版 | `全景配音版/需求全流程-全景演示-配音版.mp4` | 6:02 | **首选**：开场流程图 → 三阶段高亮 → 30 节点逐点演示，含中文旁白 |
| 分角色串联 | `roles/0-全流程-分角色串联.mp4` | 2:42 | 6 个角色连续看完 |
| 分角色（6 支） | `roles/1-业务方`…`roles/6-管理员` | 22–48s | 单个岗位培训 |
| 8 段主链 | `main-chain/1-需求受理`…`8-交付验收关闭` | 26–31s | 按章节讲 |
| 多角色长视频 | `long/需求全流程-多角色-长视频.mp4` | 1:45 | 无旁白，快速过一遍 |

### 4.2 截图

`docs/teamflow/demo-shots/`（82 张，索引见 [`demo-shots/INDEX.md`](demo-shots/INDEX.md)）。关键几张：
r56 逾期中心、r55 遗留缺陷处置、r54 需求池多视图、r53 迭代燃尽/资源日历、r52 发布两段式、r51 复盘、r50 自定义字段、r49 项目与产品、pdr 评审中心。

### 4.3 账号（密码：`admin` 为 `Admin@12345`，其余 `Passw0rd!`）

| 账号 | 角色 | 演示看点 |
|---|---|---|
| `admin` | PLATFORM_ADMIN | 管理台、权限矩阵、自动化规则、自定义字段 |
| `pm` | PRODUCT | 审批、评审、拆解、排期、验收关闭 |
| `tl1` | PMO | 工时评估初审、指派厂商、版本发布 |
| `po1` | SUB_BUSINESS_LEADER | 二级企业隔离（只看本企业） |
| `biz1` / `biz2` | BUSINESS | 提报、提交审批、跟单 |
| `dev1` / `dev2` | DEV | 开始开发、任务、提测、合并完成 |
| `qa1` / `qa2` | QA | 用例、测试计划、执行、测试结论 |
| `vendor1` | PMO + VEN-A | 厂商视角隔离 |
| `vpm1` | VENDOR_PM | 厂商项目经理只读驾驶舱 + 排期 |
| `mgr1` | MGMT | 管理层只读视图 |
| `suite1` | SUB_BUSINESS | 二级企业业务 |

## 5. 演示前 5 条命令

```bash
cd /Users/xuejunjun/Documents/deepseek-harness/project-1
make platform-up            # 起 nacos + 网关 + req + deliver + web（末行打印 READY）
make platform-seed          # 幂等种子（账号/域/厂商/角色/动作）
make platform-demo-reset    # 演示数据复位（12/13 需求、6 缺陷、2 版本、2 迭代、2 复盘…）
bash scripts/platform-verify.sh   # 自检 208 条
open http://127.0.0.1:5173        # 登录页（租户 t1）
```

演示结束想复位：再跑一次 `make platform-demo-reset`。
**注意**：任何门禁脚本都会造/删数据，演示前务必 `platform-demo-reset`。

## 6. 已知边界与残留（照实说，不藏）

1. **BI 投屏大屏**（GAP P2-2）未做——用户口径是「等业务流程做完再设计」，现主干已闭环，可作为下一轮。
2. **逾期通知按天去重**（r56）：同一天重复扫描不会重复通知，跨天会再发一次。
3. **遗留缺陷列表默认不含已关闭**（r55）：需显式 `includeClosed=true`。
4. **日期字段不可清空**（r49）：`startDate/endDate` 的 PUT 语义是 null=不改。
5. **迭代/任务/缺陷/发布单尚无 `project_id` 列**（r49 遗留）：`X-Project-Id` 对它们只做成员校验，不追加 SQL 过滤（需求池已完整隔离）。
6. **`/similar` 的同域加分看请求参数 `domainId`**（r54 注释）：不是看结果行自身域，勿误读。
7. **文档编号有历史错位**：`DELIVERED-MODULES.md` 存在两个 `## 17`（需求变更单 / PDR 评审），`DEMO-BY-ROLE.md` 的 §4.12–§4.13 顺序为 r48→r47。不影响内容，属于整理项。
8. **演示数据依赖相对日期**：`expected_delivery_date` 等按 `today−N` 生成，跨天后逾期清单条数会变（r56 已知）。

## 7. 风险与运维

- **TeamFlow**：dsh 0.2.2 与插件 0.3.3 不兼容导致流水线起不来，已升级 **0.3.5** 并验证（详见 [`TEAMFLOW-HOST-COMPAT.md`](TEAMFLOW-HOST-COMPAT.md)）。
- **push 抖动**：本仓库到 GitHub 的 443 偶发 `Empty reply from server`，统一用 `git -c http.version=HTTP/1.1 push` 并重试。
- **门禁顺序敏感**：部分门禁（`gate-order-verify`、`platform-verify`）依赖干净基线，串联跑之前先 `platform-demo-reset`。
- **`/tmp` 会被清理**：pandoc 模板 `/tmp/doc-tpl-wide.html` 与截图脚本如丢失需重建（模板内容见各 doc 生成命令记录）。

## 8. 复现本验收

```bash
make platform-up && make platform-seed && make platform-demo-reset
for s in platform-verify platform-test-negative access-verify rbac-verify collab-verify \
         pdr-flow-verify pool-ops-verify pool-query-verify baseline-verify project-model-verify \
         retro-verify custom-field-verify release-flow-verify release-order-verify change-verify \
         gate-order-verify editability-verify automation-verify sprint-verify legacy-defect-verify \
         attention-verify lint; do echo "== $s"; bash scripts/$s.sh >/tmp/$s.log 2>&1 && echo OK || echo FAIL; done
mvn -o -Dmaven.repo.local=$PWD/.m2/repository -pl req-service -am test
mvn -o -Dmaven.repo.local=$PWD/.m2/repository -pl deliver-service -am test
(cd web && npm run build)
```

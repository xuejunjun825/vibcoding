# 验收报告 · 20261203-r47-demo-tenant-hygiene（演示租户卫生）

| 项 | 值 |
|---|---|
| 需求 | req-47：登录页默认租户可用且可配置；门禁遗留临时租户（t2-*）收敛为单一清理谓词 |
| 性质 | tech-driven，无独立 PRD；契约 = `TECH-CHANGE.md` §5 的 T-AC-1..6（技术变更单声明的验收口径） |
| 分支 / 基线 | `feat/demo-hygiene` / `967e207` |
| 交付面 | 9 改 + 2 新增（`scripts/lib/temp-tenants.sh`、`web/.env.example`）+ 本任务夹 |
| 验收人 | 产品经理（acceptance lead），2026-12-03 |

## 1. 结论

**通过。** 两条目标都在真实栈上成立：默认租户 `t1` 由代码单常量提供、`VITE_TENANT_CODES` 只作覆盖；临时租户清理收敛为 `temp-tenants.sh` 单点真源，`t2-%` 残留从实测 145 条回到 0 且 `t1`/`t1-*` 未被误删，两条常驻断言（demo-reset 第 81 条、platform-verify 第 209 条）实测可红、可幂等。架构蓝图 6 个点逐项符合，无重复实现。唯一落在蓝图白名单外的改动是 `release-flow-verify.sh:1625` 的 1 行提示语（80/80→81/81），已按「知情白名单增补」接受（见 §4-1）；另有 5 条存量/未来风险 P3，均不阻塞。

## 2. 逐条验收（T-AC）

| # | 判据 | 证据 | 结果 |
|---|---|---|---|
| T-AC-1 | 无 env 时登录页 options=`['t1']` 且默认选中；手输其它编码仍可提交 | QA `qa-r47-login-default.mjs` **15/15**（本次复跑 exit 0）：无 env → `options=['t1']`、`tenantCode='t1'`；手输 `t9-manual` 以原文提交 `auth.login`；静态 S1–S3 单常量/两处回退同源/无 `'DEMO'` 字面量 | **通过** |
| T-AC-2 | `VITE_TENANT_CODES=a,b` → `['a','b']` | 同上 15/15：`a,b` → `['a','b']` 默认 `a`；`' DEMO , x ,'` → `['DEMO','x']` | **通过** |
| T-AC-3 | demo-reset 81/81 ×2、第二次 `purged=0`、`t2-*` 残留 0、`t1` 保留 | QA 实跑 **81/81 ×2**：`[81] purged=0，sys_tenant 1→1，t1 保留`；植入 `t2-qa-r47` → `purged=1，2→1`，跑后库 `total=1/t2=0/t1=1`。本次复跑 `qa-r47-tenant-hygiene.sh` **27/27**：真实造 `t2-smoke` 父+95 张子表行 → purge 归零、`t1`/`t1-*` 保留、二次 purge=0；DB 不可连三函数 rc=1；安全闸缺表零删除 | **通过** |
| T-AC-4 | platform-verify 209/209，结束后 `t2-*` 残留 0，EXIT trap 的 reset 同绿 | QA 实跑 **209/209 ×2**，末条 `purge=1 行，残留 0（code LIKE 't2-%'），sys_tenant→1`；t2 残留复核 0 | **通过** |
| T-AC-5 | 不缩水：negative ≥132、access ≥219、rbac 113、gate-order 21、lint 25、release-flow 44、change 46 | QA 实测 **132 / 219 / 113 / 21 / 25 / 44 / 46** 全绿；本次复跑 pool-ops static **6/6**、automation static **13/13**（含 `[11] demo-reset 自声明 81`） | **通过** |
| T-AC-6 | 改动面只含白名单；pom/package/lock/migration/req-service 为空；web build 0 error | `git status` 9 M + 2 ??；`git diff` 无 pom/package/lock/迁移/req-service；本次 `pnpm -C web build` exit 0（7.67s，0 error）。1 行越界已知情接受（§4-1） | **通过（含 1 行知情增补）** |

## 3. 架构一致性（M3）

| 蓝图要求 | 实测 | 结论 |
|---|---|---|
| 临时租户清理单点真源 `scripts/lib/temp-tenants.sh`（谓词/表清单/删除只一处） | 5 个导出函数（`temp_tenants_db_ready`/`temp_tenant_tables`/`temp_tenant_total`/`temp_tenant_left`/`temp_tenant_purge`）与 `TEMP_TENANT_CODE_LIKE='t2-%'`、`TEMP_TENANT_REQUIRED_TABLES` 全部在位；demo-reset/verify 只组合函数、零 SQL 副本 | **符合** |
| 断言与删除共用同一谓词，不重演 r36/r37 分叉 | 全仓 `t2-%` 可执行谓词仅 lib 一处；`t2-${RUN_TAG}` 生成点仅 `platform-verify.sh:141`；其余命中均为注释 | **符合** |
| LoginView 单常量、两处回退同源 | `DEFAULT_TENANT_CODE='t1'`（`:13`），`:32` 用 `||`、`:52` 用 `??` 引用同一常量；无 `'DEMO'` 字面量；`.env.example` 只作覆盖口 | **符合** |
| 装配顺序：清理在最后一次 reset 之后；verify 汇总前 | demo-reset `:803-811` 位于最后一次 `reset_once` 之后；verify `:1402-1422` 位于 PASS/TOTAL 汇总前；EXIT trap 仅兜底 | **符合** |
| 分母消费方同步 81 | demo-reset `TOTAL_CHECKS=81`、gate-order `:127`、automation `:166`、pool-ops `:1016`/`P4-5`、Makefile 帮助，5 处一致 | **符合** |
| 失败不假绿（DB 不可连≠0） | 计数守卫要求 `^[0-9]+$`，库挂时三函数 rc=1；安全闸缺 `sys_role_permission` 零删除并 rc≠0（本次 27/27 复现） | **符合** |

未发现重复实现、适配器漂移或既有结构破坏。

## 4. 意见与遗留（均 P3，不阻塞）

1. **D4（知情接受）**：`scripts/release-flow-verify.sh:1625` 的失败提示语 `80/80`→`81/81` 属蓝图「其余不动」之外，但只改文案、不改任何断言/判据，且方向正确（否则失败时会指向错误分母）。验收接受为**白名单知情增补**；下一轮文档清理时与其余 80/80 残留一并收口。
2. **D1（存量）**：`web/src/env.d.ts:6` 注释仍写「缺省 DEMO」，与 `LoginView.vue` 的 t1 矛盾；该文件不在本轮白名单，技术设计已列为下一轮清理项。
3. **D2（存量）**：`make help` 中 platform-verify 写「AC-1..AC-20」（脚本已 AC-21）、automation 写「39 条」（实 40）、change 写「40 条」（实 46）；非本轮引入，不影响判定。
4. **D3（存量）**：`change-verify.sh --static-only` 10/12（r41 的 81/1980/891 与 Flyway 21 已过期，实际 93/2200/32 与 32）；全量 46 条通过，非本轮改动面。
5. **D5（未来风险）**：`temp_tenant_tables` 取 `information_schema.columns` 会包含 view；若未来出现含 `tenant_id` 的视图，purge 会因 `DELETE FROM <view>` 报错转红（不是静默错删）。当前库 view=0；建议下轮过滤 `TABLE_TYPE='BASE TABLE'`。
6. **文档残留（按蓝图保留）**：`docs/teamflow/ACCEPTANCE-PACKAGE.md:29`、`docs/teamflow/demo-video/long/README.md:44` 仍写 80/80，蓝图明令本轮不动。
7. **人工补测**：沙箱无浏览器，登录页视觉/交互（下拉高亮、手输聚焦）由 QA 以「SFC 编译 + 原语桩执行 + 真实构建」替代；建议演示前人工看一眼（约 1 分钟）。
8. **文档完整性**：本任务夹无独立 PRD.md（tech-driven，TECH-CHANGE 即契约），属流程约定而非缺交付。

## 5. 验收复跑证据（本次独立执行）

```bash
node logs/teamflow/tf-mx6v7n96-vpqudi/scripts/qa-r47-login-default.mjs          # 15/15, exit 0
bash logs/teamflow/tf-mx6v7n96-vpqudi/scripts/qa-r47-tenant-hygiene.sh          # 27/27, exit 0
bash scripts/pool-ops-verify.sh --static-only                                   # 6/6, exit 0
bash scripts/automation-verify.sh --static-only                                 # 13/13, exit 0
pnpm -C web build                                                               # exit 0, 0 error
bash -n <7 个改动脚本>                                                          # 全部通过
db_q "SELECT COUNT(*), SUM(code LIKE 't2-%'), SUM(code='t1') FROM sys_tenant"    # 1  0  1
```

## 6. 判定

r47 的验收口径（T-AC-1..6）全部满足；架构蓝图逐项落地，单点真源与两条常驻断言经真实栈与负向注入验证，门禁未缩水。遗留事项均为 P3（4 条存量漂移、1 条未来风险），不改变本轮交付有效性。同意进入交付。

验收结论：✅ 通过

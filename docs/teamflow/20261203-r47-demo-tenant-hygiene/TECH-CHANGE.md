# 技术变更单 · 演示租户卫生（默认租户 t1 + 门禁临时租户清理）

| 项 | 值 |
|---|---|
| 任务夹 | `docs/teamflow/20261203-r47-demo-tenant-hygiene/`（本单是 dev/QA/验收的唯一契约） |
| 分支 / 基线 | `feat/demo-hygiene` / `967e207` |
| 性质 | 技术债 + 演示环境卫生；无新功能 AC、无服务端接口、无迁移、无新依赖 |
| 交接 | 验收按 §5 的 T-AC；PRD 不适用（tech-driven） |

## 1. 背景与目标
一句话：把登录页默认租户从不可用的 `DEMO` 改成种子租户 `t1`（且可用 env 覆盖），并把 `platform-verify` 每轮遗留的 `t2-<RUN_TAG>` 收敛成「单一清理谓词 + 两条常驻断言」，让 `sys_tenant` 从实测 146 行回到 1 行且不再堆积。

取证（2026-12-03 当前栈）：`SELECT COUNT(*), SUM(code LIKE 't2%'), SUM(code='t1') FROM sys_tenant` → `146 / 145 / 1`；145 行 code 形如 `t2-135114`，全库无其它前缀。`LoginView.vue:25` 回退 `'DEMO'`、`:45` 回退 `'DEMO'`；`.gitignore:21-24` 忽略 `.env*`，本机修复无法入库。

## 2. 影响范围
| 文件/模块 | 改动 |
|---|---|
| `web/src/views/base/LoginView.vue` | 新增 `DEFAULT_TENANT_CODE='t1'`；`:25`/`:45` 两处回退同源 |
| `web/.env.example`（新增，入库） | 注释 + `VITE_TENANT_CODES=t1`；根 `.gitignore:24` 的 `!.env.example` 已放行，不改 ignore |
| `scripts/lib/temp-tenants.sh`（新增） | 谓词 `t2-%`、子表清单、`temp_tenant_purge`/`temp_tenant_left` 单点真源 |
| `scripts/platform-demo-reset.sh` | r37 清理后接 purge；`TOTAL_CHECKS` 80→81；头注释补 r47 |
| `scripts/platform-verify.sh` | 汇总前接 purge + 1 条断言（208→209）；source 新 lib |
| `scripts/gate-order-verify.sh:127-132` | 静态契约 80→81（仍 21 条） |
| `Makefile:96` | 帮助文案 80→81 |
| `docs/teamflow/memory.md` | 追加 r47 约定 |
| 零改动 | `req-service/**`、`*/pom.xml`、`web/package.json`/`pnpm-lock.yaml`、`db/migration/**`、`AdminTenantController` |

## 3. 技术方案
### 3.1 登录页默认租户
1. `LoginView.vue` 顶部 `const DEFAULT_TENANT_CODE = 't1'`；`tenantOptions` 的 `||` 与 `onMounted` 的 `??` 都引用它，消除两处字面量。
2. 优先级不变：`VITE_TENANT_CODES`（逗号分隔）> 默认 `t1`；`el-select` 仍 `filterable allow-create`，手输其它编码可登录；不新增租户清单端点（设计如此）。
3. 新增 `web/.env.example` 说明覆盖方式；**不提交** `web/.env`/`.env.development`（理由见 §7-1）。本机已有 `web/.env` 继续忽略，仅作个人覆盖。

### 3.2 临时租户清理（无新端点）
1. 单一真源 `scripts/lib/temp-tenants.sh`（仿 `temp-accounts.sh`，不 source `lib.sh`，调用方先 source）：
   - 常量 `TEMP_TENANT_CODE_LIKE='t2-%'`；不提供外部传入谓词的入口。
   - `temp_tenant_purge`：先从 `information_schema.columns` 取含 `tenant_id` 的表（当前 95 张），逐表 `DELETE FROM \`t\` WHERE tenant_id IN (SELECT id FROM sys_tenant WHERE code LIKE 't2-%')`，再 `DELETE FROM sys_tenant WHERE code LIKE 't2-%'`；stdout 只回删除前数量。
   - `temp_tenant_left`：`SELECT COUNT(*) ... LIKE 't2-%'`。
   - 安全闸：表清单须同时含 `sys_role`/`sys_user`/`sys_role_permission`，否则拒跑（防连错库只删父行）。
2. `platform-demo-reset.sh`：最后一次 `reset_once` 之后、结果段之前调用；新增第 81 条断言 `left==0 && t1 存在`，消息打印 `sys_tenant <before>→<after>`（本轮即 146→1）。
3. `platform-verify.sh`：末尾（PASS/TOTAL 汇总前）调用同一 purge，新增断言「本轮跨租户用例结束后临时租户残留 0」（`t2-${RUN_TAG}` 已删）；失败仍由 EXIT trap 的 demo-reset 兜底。
4. `gate-order-verify.sh:127` 的 `^TOTAL_CHECKS=80` 改 81（提示语同步）；`Makefile:96` 同步。
5. 幂等：第二次 purge 返回 0；demo-reset 连跑两次断言数/计数一致（gate-order 的 A/B 序列会实际多次调用）。

### 3.3 明确不做
- 不加 `DELETE /admin/tenants`，不改 `AdminTenantController`。
- 不删 `t1` 任何演示数据；不碰其余门禁的前缀（`cf*`/`pj*`/`bg*`/`retroqag*`，各自 teardown 已删自己的租户行）。
- 不做「所有非 t1 租户清零」的通用运维脚本（会扩大误删面）。

## 4. 行为兼容性影响
- **唯一用户可见变化**：未设 `VITE_TENANT_CODES` 时，登录页租户下拉默认值/首选项由 `DEMO` 变 `t1`；显式设 env 的部署行为不变；手输编码、登录、鉴权、数据隔离零变化。
- 服务端/接口/权限矩阵/演示数据口径零变化；`t1` 的 80 条既有 reset 断言全部保留。
- 习惯 `DEMO` 的环境需显式设 `VITE_TENANT_CODES=DEMO`（迁移说明写进 `.env.example` 注释）。

## 5. 验收要点（T-AC）与回归
- **T-AC-1** 干净构建（无 env）：登录页 options == `['t1']` 且默认选中；手输其它编码仍可提交。
- **T-AC-2** 可配置：`VITE_TENANT_CODES=a,b` 构建后 options == `['a','b']`。
- **T-AC-3** 清理：demo-reset 断言 `t2-*` 残留 0、`t1` 保留；连跑两次 81/81，第二次 purged=0，146→1。
- **T-AC-4** 防堆积：platform-verify 209/209，结束后 `t2-*` 残留 0；其 EXIT trap 的 reset 同样绿。
- **T-AC-5** 不缩水：negative ≥132、access ≥219、rbac 113、gate-order 21/21、lint 25、release-flow 44、change 46。
- **T-AC-6** 改动面：`git diff` 只含 §2 白名单；pom/package/lock/migration/req-service 为空；web build 0 error。

| 命令 | 期望 |
|---|---|
| `bash scripts/platform-demo-reset.sh` ×2 | 81/81；第二次 `purged=0` |
| `bash scripts/platform-verify.sh` | 209/209，末尾「临时租户残留 0」 |
| `bash scripts/platform-test-negative.sh` | ≥132 |
| `bash scripts/access-verify.sh` | ≥219 |
| `bash scripts/rbac-verify.sh` | 113 |
| `bash scripts/gate-order-verify.sh` | 21/21（静态契约已认 81） |
| `bash scripts/tests/lint.sh` | 25 |
| `pnpm -C web build` | 0 error（含 `vue-tsc --noEmit`） |
| `git diff --name-only $(git merge-base main HEAD)..HEAD` | 仅 §2 白名单 |

## 6. 风险与回滚
- **不可逆点**：`t2-*` 租户及其 95 张子表行被物理删除，无备份。执行前先 `SELECT id, code FROM sys_tenant WHERE code LIKE 't2-%'` 复核；当前 145 行全部是 `t2-<6位时间>` 临时租户，无业务租户。误删只需重建该临时租户（无业务价值）。
- 并发：两个门禁同栈并行会互删对方的 `t2-*`；门禁本就要求独占演示栈（memory 已有约定），CI 串行无影响。
- 孤儿行：只清含 `tenant_id` 的表；未来新表若漏该列会留孤儿且外层断言看不见。约定：租户级新表必须带 `tenant_id`（写回 memory）。
- 回滚：`git revert` 本提交恢复代码/断言；已删租户不可恢复。无 DB 结构变更，无需迁移回滚。
- 失败处置：purge 任一 SQL 失败 → 断言红并打印表名；先 `make platform-up` 查 MySQL，不要手工删 `sys_tenant` 父行绕过（会留孤儿）。

## 7. 假设与待澄清
1. **默认值落地方式（用户三选一，按 c 的意图）**：回退值改 `t1` + 提交 `web/.env.example`，**不提交** `.env.development`。原因：Vite 的 `pnpm build`（production mode）不加载 `.env.development`，只提交它会让 `dev` 有 t1、`build` 回退 DEMO；默认值放代码里两种 mode 才一致、可测。若团队坚持「不改代码、只换配置文件」，改为提交 `.env.production` 并保留 DEMO 回退——代价是默认值随构建配置漂移。
2. **只清 `t2-%`**：实测 145/145 命中；若要求「清掉所有非 t1 租户」，需另列前缀（cf/pj/bg/retroqag…）并由人确认，本轮不做。
3. **不硬断言 `sys_tenant` 总数 == 1**：只断言 `t2-*` 为 0 且 `t1` 存在，消息记录 146→1；未来新增合法租户不会假红。
4. 无其它待澄清；无新增依赖、端点、迁移。

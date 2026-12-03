# QA-REPORT · 20261203-r47-demo-tenant-hygiene（演示租户卫生）

- **结论：可验收。** 未发现阻断性缺陷（P0/P1/P2 = 0）；5 条 P3 观察（3 条存量文档/文案漂移、2 条知情项）。
- 交付：9 改 + 3 新增（`scripts/lib/temp-tenants.sh`、`web/.env.example`、任务夹），核心风险「清理谓词多处复制」已被单点真源消除；两条常驻断言（demo-reset 第 81 条、platform-verify 第 209 条）在真实栈上实测有效、可红、可幂等。
- 门禁全量：demo-reset 81×2（+ 植入残留 purged=1）、platform-verify 209×2、gate-order 21/21、negative 132、access 219、rbac 113、automation 40、pool-ops 33、change 46、rfv 44（gate-order A/B 内）、lint 25、`pnpm -C web build` 0 error。
- 环境：macOS 工作区 `project-1`；JDK/Maven 栈已起（req-service 健康 `status=UP db=up flyway`），租户 `t1`（id=1）。浏览器在 agent 沙箱不可用（Chromium crashpad 需 PROCESS_SET_INFORMATION，宿主沙箱拒绝），属环境限制、非交付缺陷，已用「SFC 编译 + 原语桩执行」与「真实栈门禁」替代。

## 1. 验证策略

| 层 | 手段 | 说明 |
|---|---|---|
| 默认租户 | 用 `vue/compiler-sfc` 编译真实 `LoginView.vue`、esbuild 去 TS、`new Function` 注入 Vue 原语桩执行 `setup()` | 拿到真实的 `tenantOptions`/`tenantCode`/`submit`，不靠读源码猜行为 |
| 清理库 | 真实 DB 造 `t2-%` 父+子行 → purge → 断言父/子归零、`t1`/`t1-*` 保留、二次幂等 | 同时做 DB 不可连与安全闸缺表的负向 |
| 分母消费方 | 真实栈跑 demo-reset/verify/pool-ops；静态契约 grep gate-order/automation | 分母「改一处、四消费方同步」逐个核对 |
| 回归 | negative/access/lint/build 全量 | 确认没把门禁改红 |

## 2. 用例与结果

| # | 验证点 | 命令（工作区根） | 结果 |
|---|---|---|---|
| 1 | 登录页默认租户 = t1，且手输/覆盖口不被破坏 | `node logs/teamflow/tf-mx6v7n96-vpqudi/scripts/qa-r47-login-default.mjs` | **15/15** exit 0：无 env 时 `options=['t1']` 且 `tenantCode='t1'`；手输 `t9-manual` 以原文提交 `auth.login({tenantCode,username,password})`；`VITE_TENANT_CODES=a,b` → `['a','b']` 默认 `a`；`' DEMO , x ,'` → `['DEMO','x']`；静态 S1–S5（单常量、两处回退同源、无 `'DEMO'` 字面量、`.env.example` 内容、gitignore 放行） |
| 2 | 构建产物默认值来自代码常量、不依赖 env | `pnpm -C web build` + 产物 grep | exit 0（8.2s，vue-tsc + build 0 error）；`dist/assets/LoginView-*.js` 含模块级 `Y="t1"`，`'DEMO'` 计数 0 |
| 3 | 清理单点：谓词/表清单/函数语义/负向 | `bash logs/teamflow/tf-mx6v7n96-vpqudi/scripts/qa-r47-tenant-hygiene.sh` | **27/27** exit 0（S1–S7 静态 + R1–R10 运行时）：造 `t2-smoke` 父+95 张子表行 → `purge` 返回删除前数 → 父/子归零 → `t1` 与 `t1-*` 反例未被误删 → 残留 0 → 二次 `purge=0`；`PLATFORM_DB_URL=127.0.0.1:1` 时 `left/purge/total` 均 rc=1 且不吐数字；安全闸缺 `sys_role_permission` 时 rc≠0 且零删除 |
| 4 | demo-reset 第 81 条：自清 + 幂等 + t1 保留 | `bash scripts/platform-demo-reset.sh`（连跑两次） | **81/81 ×2** exit 0：`[81] purged=0，sys_tenant 1→1，t1 保留`；植入 `t2-qa-r47` 后 `[81] purged=1，sys_tenant 2→1，t1 保留`，跑后库 `total=1/t2=0/t1=1` |
| 5 | platform-verify 收尾清理 | `bash scripts/platform-verify.sh`（×2） | **209/209 ×2** exit 0：末条 `purge=1 行，残留 0（code LIKE 't2-%'），sys_tenant 总行数→1`；EXIT trap 的 demo-reset 同绿 |
| 6 | 分母消费方同步 81 | 见 §3 | 4 处一致；pool-ops `[30] P4-5 platform-demo-reset 仍 81/81` 实测通过 |
| 7 | 门禁不缩水（回归） | `bash scripts/platform-test-negative.sh` / `bash scripts/access-verify.sh` / `bash scripts/pool-ops-verify.sh` / `bash scripts/tests/lint.sh` | **132/132** / **219/219** / **33/33** / **25/25**，均 exit 0；negative 的 EXIT trap 明确打印「platform-demo-reset 通过」——证明每个写门禁 teardown 都吃到了新的 81 条 |
| 8 | 静态门禁 | `bash scripts/automation-verify.sh --static-only` / `bash scripts/pool-ops-verify.sh --static-only` / `bash scripts/release-flow-verify.sh --static-only` | **13/13** / **6/6** / **12/12** exit 0（automation `[11] demo-reset 自声明 81`） |
| 8b | 全量门禁 | `bash scripts/gate-order-verify.sh` / `bash scripts/automation-verify.sh` / `bash scripts/change-verify.sh` | **21/21** / **40/40** / **46/46**，均 exit 0；gate-order 的 A/B 两序共跑 reset 81×2、rfv 44×2、access 219×4、rbac 113，收尾基线干净（非夹具需求 0、本轮 tag 残留 0） |
| 9 | rbac 决策/种子/审计/负向 | `bash scripts/rbac-verify.sh` | **113/113** exit 0（s0 14、s1 17、s2 11、s3 8、s4 7、s5 12、s6 9、s7 9、s8 7、s9 8、s2r 11，各段下限均已核对） |
| 10 | 提交面卫生 | `git status --porcelain`、`git add -n web/.env.example`、`git check-ignore -v` | 9 M + 3 ??；`add 'web/.env.example'`（未被忽略）；`dist/`、`node_modules/`、`.env`、`.env.*` 均命中 ignore；无依赖/构建产物/密钥/缓存入库 |
| 11 | 工作区最终态 | `git status --porcelain` + 库查询 `COUNT(*), SUM(code LIKE 't2-%'), SUM(code='t1') FROM sys_tenant` | 9 M + 3 ??（与基线一致，无新增污染）；库 `1 0 1`（仅 t1，t2 残留 0），门禁全部跑完后演示基线仍干净 |

## 3. 分母一致性与架构/接口检查

| 检查 | 位置 | 实测 |
|---|---|---|
| reset 自声明 | `scripts/platform-demo-reset.sh` | `TOTAL_CHECKS=81`，实跑 81/81 |
| gate-order 静态契约 | `scripts/gate-order-verify.sh:127` | `grep -q '^TOTAL_CHECKS=81'` 命中，文案 81（总数仍 21） |
| automation | `scripts/automation-verify.sh:166` | `^TOTAL_CHECKS=81$` 命中，实跑 `[11]` 通过 |
| pool-ops | `scripts/pool-ops-verify.sh`（头注释/标签/:1016/失败文案 5 处） | 全量 `[30]` 认到 81/81 |
| Makefile help | `Makefile:96` | `make help` 输出含「81 条断言 … 临时租户残留 0」 |
| 架构蓝图符合性 | 模块蓝图 6 文件 + 2 新增 | **符合**：`temp-tenants.sh` 抽成单点真源且未被复制；demo-reset/verify 只组合该库函数、无 SQL 副本；`DEFAULT_TENANT_CODE` 模块级唯一、两处回退同源；`.env.example` 只作覆盖口 |
| 重复实现扫描 | `grep -rn "t2-%"` / `DELETE FROM sys_tenant` | 全仓仅 `platform-verify.sh:141` 一个 `t2-*` 生成点；`temp-tenants.sh` 外无 `t2-%` 可执行谓词（其余 `DELETE FROM sys_tenant` 均按各自 id 精确删除，非谓词副本） |
| 接口一致性 | 调用方 → lib | `temp_tenants_db_ready/temp_tenant_tables/temp_tenant_total/temp_tenant_left/temp_tenant_purge` 五函数均存在、参数为空、返回值/退出码语义与调用点一致（demo-reset 用 stdout 数字、verify 只取删除前行数并降级 total） |
| 失败不假绿 | DB 不可连 | 计数守卫要求 `^[0-9]+$`，库挂时 `left` rc=1 → 两条断言按 FAIL 而非 0 处理 |

## 4. 人工补测清单（环境限制，非交付缺陷）

| 项 | 判定标准 | 方法/工具 |
|---|---|---|
| 真实浏览器登录页视觉与交互（下拉无 t1 高亮错位、手输框聚焦态） | 打开即选中 t1、无 console 报错、切换租户可提交 | Chrome/Edge 手工打开 `http://localhost:<web-port>`，DevTools Console 观察 |
| demo-reset 第 81 条在演示机上的真实耗时 | 不拖慢 `make platform-demo-reset` 到不可接受 | 演示机执行 `time make platform-demo-reset`，预期新增 <1s |

## 5. 缺陷表

| 编号 | 严重级 | 功能模块 | 复现步骤 | 期望行为 | 实际行为 | 关联验收项 | 检测命令 | 通过判据 |
|---|---|---|---|---|---|---|---|---|
| D1 | P3 | 前端注释 | 打开 `web/src/env.d.ts` 读第 6 行 | 注释与代码一致（缺省 `t1`） | 仍写「缺省 DEMO」，与 `LoginView.vue:13` 的 `DEFAULT_TENANT_CODE='t1'` 矛盾 | T-AC-1 | `grep -n "DEMO" web/src/env.d.ts` | 命令无输出 / 已改为 t1（知情：该文件不在本轮白名单，技术设计列为下一轮文档清理） |
| D2 | P3 | 团队入口文案 | `make help` | 帮助文案与实测一致 | platform-verify 写「AC-1..AC-20」（脚本已 AC-21）、automation 写「39 条」（实 40）、change 写「40 条」（实 46） | T-AC-5 | `make help \| grep -E "platform-verify\|automation-verify\|change-verify"` | 三行分别含 AC-1..AC-21 / 40 条 / 46 条（存量漂移，非本轮引入） |
| D3 | P3 | 静态自检 | `bash scripts/change-verify.sh --static-only` | 12/12 | 10/12（FAIL[10] 期望 r41 的 81/1980/891，实际 93/2200/32；FAIL[11] 期望 Flyway 21 实际 32） | T-AC-5 | 同左 | exit 0、12/12。**存量**：`scripts/tests/rbac/s0-schema-migration.sh:109,136` 与 `s2` 断言为 93/2200/32，本轮未改这些文件；全量 `change-verify.sh`（46 条）不跑 static_checks，不受影响 |
| D4 | P3 | 脚本文案（知情） | `diff <(git show HEAD:scripts/release-flow-verify.sh) scripts/release-flow-verify.sh` | 不改该文件（TECH-CHANGE §2 白名单外，技术设计与 T5 均声明留待下轮） | 失败提示 `80/80`→`81/81` 1 行被改（正确方向，但与「留待下轮」的声明不一致） | T-AC-6 | 同左 | 无 diff，或白名单补充知情后接受（1 行文案，不改变判据） |
| D5 | P3 | 清理库（未来风险） | 在库中创建 `CREATE VIEW v_x AS SELECT ... tenant_id ...` 后跑 demo-reset | purge 跳过 view 或报错可读 | `temp_tenant_tables` 会取到含 `tenant_id` 的 view，`DELETE FROM <view>` 在 MySQL 上报错 → purge rc=1，第 81 条转 FAIL | T-AC-3 | `mysql -e "CREATE VIEW v_probe AS SELECT id,tenant_id FROM sys_user"` 后跑 demo-reset，再 `DROP VIEW` | view 不进入删除清单 / 有明确跳过逻辑。当前库 view=0，未触发 |

未发现 P0/P1/P2 缺陷。

## 6. 结论

- **验收判定：可验收。** r47 的两个目标（默认租户收敛为 `t1` 单常量 + 临时租户清理收敛为单一谓词）在真实栈上被证明有效：`t2-%` 残留从 145 条降到 0，`t1` 与 `t1-*` 不被误删，DB 不可连/缺表时门禁转红而非假绿，两条常驻断言在两个门禁里各生效一次，且四个分母消费方与 Makefile 帮助同步到 81。
- 无回归：negative 132、access 219、pool-ops 33、rbac 113、lint 25、release-flow static 12、automation static 13 全绿；`pnpm -C web build` 0 error。
- 遗留（均 P3，不阻塞）：`env.d.ts` 注释、`make help` 三处存量文案、`change-verify --static-only` 存量假红、`release-flow-verify.sh:1625` 的 1 行知情改动，以及 view 未过滤的未来风险。

## 7. 复跑指引

```bash
cd project-1
bash logs/teamflow/tf-mx6v7n96-vpqudi/scripts/qa-r47-tenant-hygiene.sh   # 27/27
node logs/teamflow/tf-mx6v7n96-vpqudi/scripts/qa-r47-login-default.mjs  # 15/15
bash scripts/platform-demo-reset.sh                                      # 81/81，连跑两次第二次 purged=0
bash scripts/platform-verify.sh                                          # 209/209，收尾残留 0
bash scripts/pool-ops-verify.sh                                          # 33/33，[30] 81/81
```

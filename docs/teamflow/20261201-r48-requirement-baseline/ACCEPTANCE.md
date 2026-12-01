# r48 需求基线 · 验收记录（Lead 独立复跑）

- 分支：`feat/requirement-baseline`（从 main `730dae5`）
- 执行方式：TeamFlow `teamflow_start` 仍报「没有可用的子代理提供者（subagents 注册表为空）」→ 离线 Agent Teams（`be-baseline` 后端 + `qa-baseline` 门禁 + Lead 集成/复验），门禁与验收保留。
- 依据：`DESIGN.md`（§4 接口、§4.1 差异、§5 hash、§6 权限、§7 演示数据、§8 验收 S1–S8）

## 1. 门禁（Lead 逐个真跑，均 exit 0）

| 门禁 | 结果 |
|---|---|
| `make baseline-verify`（新增） | **34/34**（S1 冻结/hash 6、S2 重拍 5、S3 差异 7、S4 变更单 2、S5 锁后 2、S6 隔离权限 5、S7 导出 3、S8 自检 4；含 3 条负向自检） |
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
| `editability-verify` | 36/36 |
| `automation-verify` | 40/40 |
| `platform-demo-reset` | 80/80 |
| `lint` | 25/25 |
| `mvn -pl req-service -am test` | 481 tests, 0 failures |

## 2. 契约裁决（本轮拍板，已回写 DESIGN.md）

1. **hash 字节级**：12 字段 `|` 连、行间 `\n`、**末尾不加换行**、`|`/换行/反斜杠转义、null=`∅`、人天 2 位。
2. **`field` 命名与方向**：camelCase（`estimateDays`…），`before` 恒为基线值、`after` 恒为对照值。
3. **变更单号**：`req_change` 无 `code` 列 → 派生 `CHG-<id>`（`RequirementChangeFields.codeOf`）。
4. **新增 1 个动作码** `release.action.baseline`（DEV 显式 DENY），计数 83→84 / 182→183 / 2002→2013 / Grid 913→924，全部门禁已同步。
5. **演示数据不预置基线**（基线是锁定的产物；锁死演示版本会打红「加成员→锁定」链路），S8-3 改为「reset 后 `DEMO-REL-1`=PLAN 且 0 基线（reset 清得掉）」。

## 3. 残留

- 前端「版本详情 · 基线卡 + 差异对比」未做（契约 §10 明确下一轮）。
- `lib.sh` 中 `PLATFORM_DB_*` 走 TCP，本地无密码时 CLI 直查需 `.env`；门禁内已带环境，不影响。

# R50 验收记录 · 自定义字段体系

> 收口日期：2026-12-01　分支：`fe/custom-fields`　基线：`fe8457e`（r49 合回后）
> 交付方式：TeamFlow 宿主 `subagents` 注册表为空（`teamflow_start` 恒失败）→ 离线 Agent Teams（`be-cf` 后端 / `qa-cf` 门禁 / `fe-cf` 前端）+ Lead 集成，门禁与验收标准不降级。

## 1. 交付内容

| 层 | 事实 |
|---|---|
| 迁移 | `V26__custom_field.sql`（`custom_field_def` / `custom_field_value`）；Flyway 最高 **26** |
| 后端 | `req-service/src/main/java/com/example/req/customfield/` 13 个类（Rules / Filters / Query / Service / Controller / Errors / Views / BizGuard(+Impl) / 2 实体 / 2 仓库）+ 3 个单测 |
| 支持的业务对象 | 6 种 `bizType`：`REQUIREMENT` / `DEFECT` / `TASK` / `TEST_CASE` / `RELEASE` / `DEPLOY_ORDER` |
| 字段类型 | 7 种 `valueType`：`TEXT` / `TEXTAREA` / `NUMBER` / `DATE` / `SELECT` / `MULTI_SELECT` / `USER` |
| 接口 | `GET/POST /admin/custom-fields`、`PUT/DELETE /admin/custom-fields/{id}`、`GET /custom-fields/effective`、`GET/PUT /custom-fields/values` |
| 同源四处 | 列表 `customFields`（批量一次查）、详情、`export.csv` 末尾追加列、审批单据只读展示 |
| 前端 | `web/src/views/admin/AdminCustomFieldsView.vue`（三 Tab：定义 / 预览 / 生效范围）、`web/src/components/req/CustomFieldValuesPanel.vue`（详情「扩展信息」）、需求池「显示字段 + 自定义字段筛选 + 导出提示」 |
| 权限 | 新页 `admin.custom-fields`（功能码 `org:manage`）、新动作 `customfield.action.manage`（PLATFORM_ADMIN+PMO ALLOW，其余 DENY，DEV/QA/VENDOR_PM 显式 DENY） |
| 计数 | 页 **40**、功能码 **62**、动作 **86**、每角色 **188**、授权行 **2068**（62+40+86=188 × 11）、FUNCTION 682 / MENU 440 / ACTION 946 |
| 演示数据 | 4 条定义（需求 `cost_center` / `impact_systems` / `go_live_window`，缺陷 `root_cause_type`，外加发布 `release_train`）、15 条值；**全部非必填**（见 §3 裁决 1） |

## 2. 门禁结果（逐个真跑，非汇报值）

| 门禁 | 结果 |
|---|---|
| `make custom-field-verify`（新增） | **46/46** — S1 定义 10 / S2 生效集 5 / S3 写读 9 / S4 同源 4 / S5 筛选 5 / S6 必填拦截 3 / S7 隔离与权限 4 / S8 自检 6；`--static-only` 17/17；teardown 双口径残留 0 |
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
| `project-model-verify` | 36/36 |
| `editability-verify` | 36/36 |
| `automation-verify` | 40/40 |
| `platform-demo-reset` | 80/80 |
| `lint` | 25/25 |
| 单测 | `mvn -pl req-service -am test` **598**（基线 521） |

## 3. 集成期裁决（5 条，均已回写契约）

1. **演示字段一律非必填**：`cost_center` / `release_train` 的 `required` 由 1 改为 0。原因：必填语义一旦落到演示数据上，所有脚本/夹具创建的演示需求与发布单提交都会被 400 拦死（`platform-verify` / `negative` / `gate-order` 三套同时红）。必填能力改由 `custom-field-verify` 的 S3-3（缺必填 400 `FIELD_REQUIRED`）与 S6（发布单 submit 前拦，`detail.fieldCode` 命中）自建定义证明——证明强度不降，只是不再污染演示数据。
2. **动作码命名**：`custom_field.action.manage` → **`customfield.action.manage`**（`ActionRegistry` 要求 `<module>.action.<verb>` 且模块段不含下划线；rbac 的 s1 命名断言会抓）。
3. **不可变属性**返回 **400** `IMMUTABLE_FIELD_PROPERTY`（任务卡原写 409）；**删定义**返回 **200** `{deletedValues:n}`（原写 204）。
4. **必填拦截位置**在审批期（`DeployOrderService.submit` 前），不在 `PUT /custom-fields/values`——写入期允许暂缺，提交前统一拦（UI 提前提示）。
5. **注册表自愈**：`RbacSeeder.seedRegistries()` 新增 `pruneMissing()`，把库里已不在 `MenuRegistry`/`ActionRegistry` 的码与其授权行删除。原因：动作码改名后旧行残留导致 `sys_action=87`、s1「库 = 注册表」与 s2 逐格断言红；prune 后 86。

## 4. 残留与下一轮

- `__ne` / `contains` 操作符后端未实现（前端已禁用对应 UI）；`MULTI_SELECT` 默认值以逗号串存。
- 自定义字段的**值**目前只覆盖 `requirement` 的筛选与导出同源；`defect/task/test_case/deploy_order` 的列表展示仍走详情面板（下一轮补列表同源）。
- `sprint/task/defect/release` 仍无 `project_id` 列（r49 遗留），`X-Project-Id` 对它们只做成员校验。
- 自定义字段不支持跨记录唯一性校验、不支持计算字段与联动（明确不做）。

## 5. 复现命令

```bash
make platform-up && make platform-demo-reset   # 期望 80/80，flyway=26
make custom-field-verify                       # 期望 46/46
make platform-verify && make platform-test-negative && make rbac-check   # 回归
```

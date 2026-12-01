# R50 · 自定义字段体系（契约）

> 本文是 R50 的实现契约（不是 PRD）。基线：`main = fe8457e`（R49 合回后）、Flyway 最高 **26**、页 **40**、功能码 **62**、动作 **86**、每角色 **188**、授权 **2068**、需求 13 条、账号 15 个。
> **实现偏离登记（2026-12-01，实现后回写，代码为准）**：①动作码实际为 `customfield.action.manage`（`ActionRegistry` 不变式要求 `<module>.action.<verb>`，与 r49 `project.action.manage` 一致）；②`uk_cfd_code` 实际为 `(tenant_id, biz_type, scope_key, code)`，其中 `scope_key` 是生成列 `IFNULL(scope_project_id,0)`——否则 R6 的「项目级覆盖租户级」无法成立（无条件 code 会让第二行撞键）；③`SELECT` 值落 `value_text`；④PMO 的 ALLOW 通过 `RbacSeeder` 的 `MENU/ACTION_ALLOW_OVERRIDES` 补，`PermissionMatrix` 未动（避免连带点亮 4 个管理页）；⑤定义与值两张表无域/厂商/组织列，仓库层用 JPA（方法名带 TenantId）+ `SysDb`，不用 `ScopedJdbc`（SELF 档会 `1 = 0` 使表单整片消失）。
> 依据：`docs/teamflow/GAP-ANALYSIS-zhongchuan.md` §2/§7（P0-1）——任务文档在 5 处引用自定义字段：需求 §8「表单自定义必填项/增加字段」、软件其他要求 §2「各表单字段可自定义」、§3「表单字段均可作为查询条件」、发布 §4「审批表单字段自定义」、需求 §9「用自定义字段区分两个团队同模块」。

## 1. 一句话目标

管理员可以为业务对象**定义额外字段**（文本/数字/日期/单选/多选/人员），字段带必填与默认值、可按项目启用；业务方在详情里填、在列表里筛、在导出里看到，提交审批时必填项由服务端拦截。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 业务对象字段 | 全部是**固定列**，`requirement`/`defect`/`task`/`test_case`/`release` 无扩展表 | `V1__platform_schema.sql`、`V9__ccode_cteam_ctest_p0.sql` 等 |
| 元数据驱动 | 只有字典 `sys_dict`（固定枚举，不能加字段） | `req-service/.../sys/DictionaryController.java` |
| 列表筛选 | `PoolFilter` 只有固定维度（type/status/priority/domain/vendor/project/product/module） | `req-service/.../requirement/PoolFilter.java` |
| 导出 | `RequirementExport.writeHeader/writeRows` 固定 22 列 | `req-service/.../requirement/RequirementExport.java:35-57` |
| 审批必填 | 发布单准入 9 项固定规则，无「业务自定义必填」 | `req-service/.../deploy/DeployOrderService.java` |
| 全仓 | `grep -rn "custom_field" --include=*.java --include=*.sql` 零命中 | 本轮新建 |

## 3. 数据模型（迁移 V26）

### 3.1 `custom_field_def`

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT UNSIGNED PK | |
| tenant_id | BIGINT | |
| biz_type | VARCHAR(24) | 白名单：`REQUIREMENT/DEFECT/TASK/TEST_CASE/RELEASE/DEPLOY_ORDER` |
| code | VARCHAR(48) | 租户内同一 biz_type 唯一；形如 `cost_center`（小写+下划线），列表筛选用它 |
| name | VARCHAR(64) | 显示名 |
| value_type | VARCHAR(16) | `TEXT/TEXTAREA/NUMBER/DATE/SELECT/MULTI_SELECT/USER` |
| required | TINYINT(1) | 提交审批时拦截 |
| default_value | VARCHAR(512) NULL | 新建对象时预填 |
| options_json | JSON NULL | SELECT/MULTI_SELECT 的选项数组（`[{value,label}]`） |
| scope_project_id | BIGINT NULL | NULL=租户级（全部项目）；非空=只有该项目生效 |
| enabled | TINYINT(1) | 停用后不可写、历史值仍可读 |
| sort_no | INT | 列表/表单顺序 |
| created_at / updated_at | DATETIME(3) | |

唯一键：`uk_cfd_code (tenant_id, biz_type, scope_key, code)`（`scope_key` 为生成列 `IFNULL(scope_project_id,0)`）、`uk_cfd_project_code (tenant_id, biz_type, scope_project_id, code)`。

### 3.2 `custom_field_value`

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT UNSIGNED PK | |
| tenant_id / field_id / biz_type / biz_id | BIGINT / BIGINT / VARCHAR(24) / BIGINT | |
| value_text | VARCHAR(1024) NULL | TEXT/TEXTAREA/USER（存 user id 字符串） |
| value_number | DECIMAL(18,4) NULL | NUMBER |
| value_date | DATE NULL | DATE |
| value_json | JSON NULL | MULTI_SELECT（字符串数组）；`SELECT` 落 `value_text`（实现口径） |
| updated_at | DATETIME(3) | |

唯一键 `uk_cfv (tenant_id, biz_type, biz_id, field_id)`；索引 `idx_cfv_biz (tenant_id, biz_type, biz_id)`、`idx_cfv_field (tenant_id, field_id)`。
无 FK（全库无 FK 约定），删除字段定义时**级联删值**由服务层在同一事务完成。

## 4. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/req/admin/custom-fields?bizType=&projectId=&enabled=` | 定义列表（管理员） |
| POST | `/api/req/admin/custom-fields` | 新建（body：bizType/code/name/valueType/required/defaultValue/options/scopeProjectId/sortNo） |
| PUT | `/api/req/admin/custom-fields/{id}` | 改（name/required/default/options/enabled/sortNo；`code`/`valueType`/`bizType` 不可改） |
| DELETE | `/api/req/admin/custom-fields/{id}` | 删除定义并级联删值；有值时返回 200 `{deletedValues:n}` |
| GET | `/api/req/custom-fields/effective?bizType=&projectId=` | 该对象「当前生效」的字段（租户级 + 项目级合并，项目级同 code 覆盖租户级） |
| GET | `/api/req/custom-fields/values?bizType=&bizId=` | 读某对象的值（`{fieldCode: value}`，按 sortNo 排序） |
| PUT | `/api/req/custom-fields/values?bizType=&bizId=` | 全量替换该对象的自定义值（body `{values:{code:value}}`，未出现的键=清空） |

列表筛选（`GET /api/req/requirements`，其它 biz 后续同法）：`cf_<code>=v`（EQ）、`cf_<code>__in=a,b`、`cf_<code>__gte`/`__lte`（NUMBER/DATE），与既有筛选条件 AND 叠加，未知 code → 400 `FIELD_NOT_FOUND`。

## 5. 校验规则（可直接抄成验收）

- **R1 定义合法性**：`bizType` 不在白名单 → 400 `INVALID_BIZ_TYPE`；`valueType` 非法 → 400 `INVALID_FIELD_TYPE`；SELECT/MULTI_SELECT 缺 `options` 或选项重复 → 400 `INVALID_OPTIONS`；`code` 不匹配 `^[a-z][a-z0-9_]{1,47}$` → 400 `INVALID_FIELD_CODE`；同 bizType+scope 下 code 重复 → 409 `DUPLICATE_FIELD_CODE`。
- **R2 不可变**：`code`/`valueType`/`bizType`/`scopeProjectId` 改 → 400 `IMMUTABLE_FIELD_PROPERTY`。
- **R3 必填**：对象进入审批（发布单 `submit`、需求 `submit`）时按「生效字段 required=true 且值为空」→ 400 `FIELD_REQUIRED`，detail 带 `fieldCode`。
- **R4 类型**：`NUMBER` 收到非数字 → 400 `FIELD_TYPE_MISMATCH`；`DATE` 非 `YYYY-MM-DD` → 同码；`SELECT` 值不在选项 → 400 `FIELD_OPTION_INVALID`；`MULTI_SELECT` 同理且去重；`USER` 必须是同租户存在用户 → 400 `FIELD_USER_NOT_FOUND`。
- **R5 停用**：`enabled=0` 的字段写值 → 400 `FIELD_DISABLED`；读历史值仍返回（带 `enabled:false`）。
- **R6 项目级覆盖**：`GET /custom-fields/effective?projectId=X` 返回「租户级 + X 项目级」，同 code 时项目级优先；不带 projectId 只返回租户级。
- **R7 隔离**：值读写走既有数据范围（需求走 `ScopeSql` + 项目过滤）；跨租户 404；非管理员改定义 → 403（动作码 `customfield.action.manage`）。注意两套语义并存：**需求详情**对范围外返回 403 `OUT_OF_SCOPE`（历史行为），而**自定义字段值**接口对同一对象返回 404 `NOT_FOUND`（不泄露存在性）。
- **R8 同源**：列表 `customFields`、详情、`/custom-fields/values`、导出四处的值逐字段相等；导出列顺序 = 定义 sortNo。

## 6. 权限与计数

- 复用功能码 `org:manage`（不再新增功能码）；**新增页面** `admin.custom-fields`（"自定义字段"）+ **新增动作** `customfield.action.manage`（PLATFORM_ADMIN + PMO ALLOW，其余 DENY，DEV/QA/VENDOR_PM 显式 DENY；注意 `vendor1` 的角色码是 `PMO`，因此它也能看管理页——这一面按角色而非账号类型判权）。
- 计数（**必须同步**）：页 39→**40**、功能码 62（不变）、动作 85→**86**、每角色 186→**188**（62+40+86）、授权 2046→**2068**、ACTION 格 935→**946**、MENU 格 429→**440**、FUNCTION 682（不变）、Flyway 25→**26**。

## 7. 演示数据（`platform-demo-reset` 之后）

- `REQUIREMENT`：`cost_center`（成本中心，TEXT，required，默认 `CC-DEFAULT`）、`impact_systems`（影响系统，MULTI_SELECT，选项 `ERP/WMS/CRM`）、`go_live_window`（上线窗口，DATE）。3 个都租户级。
- `DEFECT`：`root_cause_type`（根因类型，SELECT，选项 `CODE/CONFIG/DATA/ENV`）。
- `RELEASE`：`release_train`（发布列车，TEXT，**required**，默认 `TRAIN-DEMO`）——用于验证「发布单提交时按 biz_type=RELEASE 的必填字段拦截」。演示数据实为 4 条定义 / 15 条值。
- 需求 13 条：每条至少落 `cost_center`，`DEMO-R-02` 额外落 `impact_systems`+`go_live_window`（用于筛选与导出断言）。
- 不预置项目级字段（演示时现场建一条 `scopeProjectId=PRJ-VEN-A` 的字段验证覆盖）。

## 8. 验收（S1–S8，门禁 `scripts/custom-field-verify.sh` ≥30 条）

| 编号 | 断言 |
|---|---|
| S1 | 定义 CRUD：建/改/停用/删；非法 bizType/type/options/code、重复 code、改不可变属性各自错误码 |
| S2 | 生效集：租户级 3 个；建项目级同 code 后带 projectId 取到项目级覆盖、不带取租户级 |
| S3 | 写值：合法写入 200 且库内 1 行；全量替换删掉未出现的键；必填空值走 R3 在审批提交时 400 |
| S4 | 类型校验：NUMBER/DATE/SELECT/MULTI_SELECT/USER 各一条非法值 400，合法值 200 |
| S5 | 同源：列表 `customFields` == 详情 == `/custom-fields/values` == 导出列值（逐字段） |
| S6 | 列表筛选：`cf_cost_center=CC-DEFAULT`、`cf_go_live_window__gte=`、`in=` 结果与 SQL 真值相等；未知 code 400 |
| S7 | 审批拦截：发布单缺必填自定义字段 → 400 `FIELD_REQUIRED` detail.fieldCode；补齐后 409 或 200（按其它准入） |
| S8 | 自检：≥30 条、3 条负向自检（不存在 fieldId 404 / 同集合判同多 1 判异 / 去掉必填后拦截消失）、teardown 双口径残留 0 |

## 9. 计数与门禁同步清单

`scripts/platform-demo-reset.sh`、`scripts/platform-verify.sh`、`scripts/rbac-verify.sh`、`scripts/tests/rbac/{s0-schema-migration.sh,s1-registry-three-way.mjs,s2-seed-equivalence.sh,s5-role-lockout.sh,s8-audit-reset.sh,_lib.sh}`、`scripts/tests/access/{a3-nav-audit.mjs,a4-nav-visibility.mjs,a6-write-button-gate.mjs}`、`scripts/tests/collab/s0-schema.sh`、`scripts/lib/gate-fixture.sh`、`web/src/layouts/nav.ts`。

## 10. 本轮不做

跨对象级联字段、字段级读写权限、值历史版本、计算/公式字段、旧数据回填、按角色显示不同字段、字段级审计（值变更只进 `audit_log` 一条摘要）。

# 需求池多字段组合查询 + 可保存视图（r54）：契约与验收

> 本文是 r54 的实现契约（不是 PRD）。基线：`main = 1743f3a`（r53 合回后）、Flyway 最高 30、页 41 / 功能码 64 / 动作 91 / 每角色 196 / 授权 2156。来源：`GAP-ANALYSIS-zhongchuan.md` P1（业务文档「需求 §6 组合筛选」「其他 §2 保存常用查询」）。

## 1. 一句话目标

让需求池的筛选从「每个维度只能给一个值」升级为「可组合、可比较、可保存」：多值 IN、字段运算符、日期区间，配一套「我的视图 / 共享视图」，且列表、导出、计数三处同源。

## 2. 现状取证

| 能力 | 现状 | 证据 |
|---|---|---|
| 筛选维度 | 16 个单值参数（type/keyword/parentId/releaseId/ownerId/priority/status/domainId/vendorId/orgId/dateFrom/dateTo/overdue/projectId/productId/moduleId/sprintId） | `req-service/src/main/java/com/example/req/requirement/PoolFilter.java:19-22`、`RequirementController.java:79-103` |
| 多值 | 仅自定义字段支持 `cf_<code>__in/__gte/__lte` | `customfield/CustomFieldFilters.java` |
| 保存视图 | 全仓零命中（`grep -rn "pool_view\|saved_view"` 无结果） | — |
| 导出 | `GET /requirements/export.csv` 与列表共用 `PoolFilter`（已同源） | `RequirementController.java:225-267` |

## 3. 数据模型（迁移 V31）

### 3.1 `pool_view`

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT UNSIGNED PK | |
| tenant_id | BIGINT | 租户 |
| owner_id | BIGINT | 创建人；SHARED 视图仍记录创建人 |
| name | VARCHAR(64) | 视图名 |
| scope | VARCHAR(16) | `PRIVATE` / `SHARED` |
| definition | TEXT | 规范化 JSON（见 §4.2），只存筛选与排序/列显示，不存分页 |
| is_default | BIT(1) | 仅 PRIVATE 视图可设默认 |
| created_at / updated_at | DATETIME(3) | |
| version | INT | 乐观锁 |

唯一键：`uk_pool_view_name (tenant_id, owner_id, name)`（同一人重名拒绝）；`idx_pool_view_owner (tenant_id, owner_id)`、`idx_pool_view_scope (tenant_id, scope)`。

### 3.2 不变式

- 一个用户最多一条 `is_default=1`（服务端在同一事务里把其它置 0）。
- `scope=SHARED` 的视图只能由 PLATFORM_ADMIN/PMO 建改删（普通角色只能建 PRIVATE）。
- 删除视图不影响任何需求数据；`GET /requirements?viewId=` 只读取定义，不写库。

## 4. 接口

| # | 方法 | 路径 | 说明 |
|---|---|---|---|
| 1 | GET | `/api/req/requirements/views` | 我的视图 + 共享视图（`?scope=PRIVATE\|SHARED\|ALL`，默认 ALL） |
| 2 | POST | `/api/req/requirements/views` | `{name, scope, definition}` → 201 |
| 3 | PUT | `/api/req/requirements/views/{id}` | 改名/改定义/改 scope/设默认（`{..., isDefault:true}`） |
| 4 | DELETE | `/api/req/requirements/views/{id}` | 204；非属主且非管理员 → 403 |
| 5 | GET | `/api/req/requirements/views/{id}` | 详情（他人 PRIVATE → 404） |
| 6 | GET | `/api/req/requirements?viewId={id}` | 用视图定义筛选；显式查询参数覆盖同名键 |

### 4.1 多值与运算符（列表/导出同一个解析器）

- 多值：`status=POOLED,SCHEDULED`、`priority=P0,P1`、`type=BUS,PDR`、`ownerId=5,6`、`domainId=1,2`、`vendorId=1` → `IN (...)`。
- 运算符后缀：`__in`（等价多值）、`__ne`（不等于，单值或逗号列表 → `NOT IN`）、`__isnull`（`true/false`）。
- 校验：非法值 → 400 `VALIDATION_FAILED`，`detail.field` 指向参数名；`size` 上限仍 200。
- 空值语义：参数缺省=不过滤；`status=`（空串）视为不过滤而不是「等于空」。

### 4.2 `definition` JSON（规范形）

```json
{"version":1,"filters":{"status":["POOLED","SCHEDULED"],"priority":["P0"],"domainId":[1,2]},
 "sort":{"by":"updatedAt","desc":true},"columns":["code","title","status","ownerName","estimateDays"]}
```
只允许 §4.1 白名单键；未知键 → 400 `INVALID_VIEW_DEFINITION`；`columns` 白名单=需求池可显示列枚举。

## 5. 规则

- **R1 同源**：列表、`export.csv`、视图应用共用同一 `PoolFilter` 解析与同一 WHERE；导出总行数与 `GET /requirements?...&size=1` 的 `totalElements` 必须相等。
- **R2 视图隔离**：PRIVATE 他人不可见（详情 404、列表不含）；SHARED 同租户可见；跨租户 404。
- **R3 越权收口**：非属主改/删 → 403 `NOT_VIEW_OWNER`；普通角色建 SHARED → 403 `SHARED_VIEW_REQUIRES_ADMIN`。
- **R4 默认视图**：设默认后在 `is_default` 唯一；清空默认不报错。
- **R5 冗余防御**：`definition` 里同时出现 `status` 与 `status__ne` 时按 AND 处理（都能收窄，不互相覆盖）。
- **R6 审计**：`POOL_VIEW_CREATE/UPDATE/DELETE/DEFAULT` 四条审计记录，含 `viewId/name/scope`。
- **R7 性能**：`size=200` + 三组多值 + 一个自定义字段筛选，p95 ≤ 修复前 ×1.2 且 ≤800ms；`DISTINCT`/子查询不得引入 N+1（单测断言 SQL 次数）。

## 6. 权限与计数

- 新动作 `req.action.pool_view_manage`（menu_code `req.pool`，功能码 `req.pool`，high_risk 0）：全部 11 个角色 ALLOW（人人可管自己的视图）；SHARED 的额外约束在服务层（R3）。
- 计数：页 41 不变、功能码 64 不变、动作 **91→92**、每角色 **196→197**、授权 **2156→2167**、ACTION 格 **1001→1012**、Flyway **30→31**。

## 7. 演示数据（`make platform-demo-reset` 后）

- 两张视图：`PRIVATE`「我的待评审」= `status=PENDING_REVIEW`，属主 `产品经理-张`；`SHARED`「Q4 高风险需求」= `priority=P0,P1` + `status=POOLED,SCHEDULED,IN_DEV`，属主 `平台管理员`。
- 不新增需求/版本/账号；`pool_view` 计数 2。

## 8. 验收（可执行，`make pool-query-verify`）

- **S1 多值**：`status=POOLED,SCHEDULED` 的 total ≥ 单值之和的较小者；与 SQL 手工 COUNT 一致；非法值 400 `field=status`。
- **S2 运算符**：`priority__ne=P0` 与 `priority=P1,P2,P3` 互补（total 相加 = 全量）；`__isnull=false` 与不带参数的关系符合断言。
- **S3 视图 CRUD**：建/改/删/设默认；重名 409；未知键 400 `INVALID_VIEW_DEFINITION`；非属主改 403；SHARED 由普通角色建 403。
- **S4 应用视图**：`?viewId=` 与把定义摊平成参数的结果**逐 id 相同**（顺序也相同）；显式参数覆盖 viewId。
- **S5 同源**：`export.csv` 行数 == `totalElements`；表头与页面列一致（复用 r50 断言方式）。
- **S6 隔离**：他人 PRIVATE 详情 404、列表不含；SHARED 可见；跨租户 404。
- **S7 审计与默认**：四条审计各 1 条；两用户各设默认后各自 `is_default` 恰 1。
- **S8 自检**：teardown 双口径残留 0；`--static-only` 校验路由/动作/计数三处口径。

## 9. 明确不做

- 不做 OR 组合（跨维度一律 AND）；不做任意 SQL/表达式；不做视图分享给个人（只 PRIVATE/SHARED 两档）；不改导出格式与水印。

## 10. 实施切分

- **A 后端（be-query）**：V31、`req-service/src/main/java/com/example/req/requirement/PoolQueryParser.java`（多值/运算符统一解析）、`PoolView{Entity,Repository,Service,Controller,Views}.java`、`RequirementPoolQuery` 接多值、`RequirementController` 增视图端点与 `viewId`、`RequirementExport` 复用、`DemoFixture` 两张视图、`ActionRegistry` 增动作、单测 ≥18。
- **B 门禁（qa-query）**：`scripts/pool-query-verify.sh`（≥30 条 S1–S8）+ `scripts/tests/poolquery/_lib.sh` + `Makefile` 目标。
- **C 前端（fe-query）**：`web/src/api/poolViews.ts`、需求池筛选条改多选 chip、`SaveViewDialog.vue`、视图下拉（我的/共享）+「视图不存在」降级；只改 `web/`。

## 11. 实现落地与集成裁决（Lead，2026-12-02）

| # | 契约原写 | 实际实现 | 裁决理由 |
|---|---|---|---|
| 1 | 动作的功能码 `req.pool` | **`notification:read`**（页面码仍是 `req.pool`） | `req.pool` 是页面码；功能码表必须保持 64，`PermissionMatrix` 对未注册功能码直接抛异常。沿用 r47 `req.action.follow` 先例 |
| 2 | 「11 角色 ALLOW 自推」 | `RbacSeeder` 给 **PRODUCT** 补显式 ALLOW 覆盖 | PRODUCT 在 `notification:read` 上是 RESTRICTED，按 max 推导会误判；`s2` 同步加第 17/18 条覆盖 |
| 3 | 重名 409 错误码未定名 | **`POOL_VIEW_NAME_TAKEN`**（`detail.field=name`） | 与既有命名风格一致；前端两码都映射 |
| 4 | 设默认只走 `PUT /views/{id}` | 另增 `PUT /views/{id}/default` | 前端仍按契约用 `PUT {isDefault:true}`，新端点给脚本/第三方更明确入口 |
| 5 | 列表返回 `totalElements` | 实际 `total`（门禁与前端都兼容两者） | 平台既有分页字段是 `total`，不为一个视图功能改全局契约 |
| 6 | 列白名单未列全 | 后端 `PoolViewViews.COLUMNS` **28 列**，未知列静默裁剪 | 前端 `POOL_VIEW_COLUMNS` 与后端逐项对齐；导出表头 25 固定列 + 自定义列 |
| 7 | 空值=不过滤 | 另接受 **`ALL`/`ANY`/`*` 哨兵**（含 `status=ALL,POOLED` → 只剩 POOLED） | 前端「全部」档会带 `status=ALL`；同时保留「列表里空元素判 400」，不静默丢 |
| 8 | 非法枚举未规定 | `type/priority/status` 白名单校验，400 `VALIDATION_FAILED` + `detail.field` + `allowed[]`；`status` 白名单含终态 `CLOSED/ACCEPTED_CLOSED/DONE` | 写错取值静默回空集是最难查的一类问题；终态必须可筛 |
| 9 | §7 PRIVATE 属主「产品经理-张」 | `DemoFixture.POOL_VIEWS` 的 owner ref 由 `user:po1` 改 `user:pm` | 让演示视图与文档口径一致（门禁 S8-3 抓到的真实偏差） |
| 10 | 非属主改共享视图 403 | 后端行为正确（403 `NOT_VIEW_OWNER`），是**门禁脚本**最初拿他人 PRIVATE 当靶子（返回 404 才对） | 修正门禁：S3-7/S3-8 改用「管理员建的共享视图 + 普通角色改」，PRIVATE 场景归 S6-1 的 404 |

另：`pool-query-verify` 的 S6-2 断言方向被修正（原写成「列表包含他人 PRIVATE 才算通过」），现为「不含才通过」。

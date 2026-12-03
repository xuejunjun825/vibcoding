SHELL := /bin/bash
.DEFAULT_GOAL := help

.PHONY: help dev-up dev-down verify build lint test test-negative nacos-status clean distclean \
        platform-up platform-down platform-web platform-verify platform-test-negative \
        platform-seed platform-unit platform-perf quality-verify quality-e2e integration-verify \
        collab-verify collab-perf access-verify rbac-verify analytics-i18n-verify platform-demo-reset \
        wbs-backfill-verify release-flow-verify release-flow-upgrade gate-order-verify automation-verify \
        change-verify editability-verify

help: ## 列出所有命令
	@grep -E '^[a-zA-Z0-9_-]+:.*?## .*$$' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-26s\033[0m %s\n", $$1, $$2}'

# ---- r1 baseline (unchanged contract) ----
dev-up: ## 一条命令拉起 Nacos + demo-service + api-gateway，并打印 READY
	@./scripts/dev-up.sh

dev-down: ## 逆序停止全部进程，并校验六个端口已释放
	@./scripts/dev-down.sh

verify: ## 体检全链路，逐项 PASS/FAIL，红灯给出修复提示
	@./scripts/verify.sh

build: ## 构建全部模块（跳过测试）
	@./scripts/build.sh

lint: ## 静态门禁：脚本语法/插值/单点实现/错误提示/文档一致性（不启动服务）
	@./scripts/tests/lint.sh

test: ## 全量门禁：lint + 单测 + r1 四步 + 平台栈 AC-1..AC-20 + 种子 + 负向 + 协作域 s0..s8
	@./scripts/test-all.sh
	@echo ""
	@echo "== 协作域验收（M8）：test-all 结束时已 platform-down，这里重新拉起平台栈 =="
	@./scripts/platform-up.sh
	@./scripts/collab-verify.sh
	@./scripts/platform-down.sh

test-negative: ## 仅运行 r1 负向用例：停服务 -> verify 必红 -> 恢复 -> 全绿
	@./scripts/tests/verify-negative.sh

nacos-status: ## 查看 Nacos 进程/端口/健康状态
	@./scripts/nacos.sh status

# ---- platform layer (20261108-r2) ----
platform-up: ## 幂等拉起 MySQL 库 + req(8082) + deliver(8083) + web(5173)，语义就绪后打印 READY
	@./scripts/platform-up.sh

platform-down: ## 停止平台层进程（req/deliver/web），不动 r1 的 Nacos/网关/demo
	@./scripts/platform-down.sh

platform-web: ## 只构建并启动 web 预览（5173），就绪判据为 HTML 探针
	@./scripts/platform-web.sh

platform-verify: ## 按 AC-1..AC-20 分组逐项断言（HTTP + DB 计数），末尾 PASS==TOTAL 守卫
	@./scripts/platform-verify.sh

platform-test-negative: ## ≥130 条负向用例：越权/非法状态/层级/幂等被拒且不落库（先 make platform-up && platform-seed）
	@./scripts/platform-test-negative.sh

platform-seed: ## 幂等种子：连跑两遍断言计数不变（AC-19）
	@./scripts/platform-seed.sh

platform-unit: ## 契约/状态机/权限矩阵/公式/ScopeSql 单元测试
	@./scripts/platform-unit.sh

platform-perf: ## AC-20 性能基线（r2 六项 + M6 质量四项，p50/p95 + EXPLAIN）
	@./scripts/platform-perf.sh

quality-verify: ## M6 质量域验收 q0..q7（PASS==TOTAL 守卫；先 make platform-up）
	@./scripts/quality-verify.sh

quality-e2e: ## M6 质量域浏览器 E2E（Playwright/Node；服务未起则 SKIP）
	@bash -c 'if ! curl -fsS -o /dev/null --max-time 3 "$${WEB_URL:-http://127.0.0.1:5173}/"; then \
	    echo "[SKIP] web 未启动（$${WEB_URL:-http://127.0.0.1:5173}/），跳过 quality-e2e：make platform-up 后再跑"; \
	    exit 0; fi; \
	  node web/e2e/quality.spec.mjs'

integration-verify: ## M7 集成对接验收 s0..s7（本地四合一桩 127.0.0.1:19090；PASS==TOTAL 守卫；先 make platform-up）
	@./scripts/integration-verify.sh

collab-verify: ## M8 协作域验收 s0..s8（本地 GitLab 桩 127.0.0.1:19091；九组各 ≥6、总计 ≥60 断言）
	@./scripts/collab-verify.sh

collab-perf: ## AC-20 五项 P95 性能基线（甘特 300 条 / Wiki 检索 / 页面树 / 价值流 / 列表首屏）
	@./scripts/collab-perf.sh

access-verify: ## 角色×页面准入：字典契约/隔离/5页×7角色矩阵/导航声明/菜单可见集（先 make platform-up）
	@./scripts/access-verify.sh

rbac-verify: ## r18 三层授权：迁移/注册表三向/种子等价/三序判定/缓存/角色/人员组织/负向/审计/声明覆盖（先 make platform-up）
	@./scripts/rbac-verify.sh

analytics-i18n-verify: ## 分析域中文化：三方一致 + 四页/导出 0 英文枚举码（先 make platform-up；--static-only 免栈）
	@./scripts/analytics-i18n-verify.sh

platform-demo-reset: ## 四段事务重建演示数据（81 条断言：26 计数键 + 评估 11/0/11 + 非夹具需求 0 + 两条自动化规则 + 演示不变量 + 临时租户残留 0；先 make platform-up && platform-seed）
	@./scripts/platform-demo-reset.sh

# ---- r29 存量回填 (20261118-r29) ----
wbs-backfill-verify: ## 存量工时回填门禁 S1..S6 共 18 条（契约/生效/幂等/BUS/人天缺失/失败语义；先 make platform-up && platform-seed && platform-demo-reset）
	@./scripts/wbs-backfill-verify.sh

# ---- r30 发版分级审批链 (20261118-r30) ----
release-flow-verify: ## 分级审批/四段链路/不可变快照门禁 S1–S8 共 44 条（先 make platform-up && platform-seed && platform-demo-reset）
	@./scripts/release-flow-verify.sh

gate-order-verify: ## A/B 双序列证明门禁顺序无关（20 条，独占演示栈）
	@./scripts/gate-order-verify.sh

# ---- r39 自动化规则引擎 (20261123-r39) ----
automation-verify: ## 自动化规则引擎门禁 S1–S6 共 39 条（正例/负例/幂等/防循环/越权/停用与动作边界；先 make platform-up && platform-seed && platform-demo-reset；--static-only 免栈）
	@./scripts/automation-verify.sh

# ---- r40 需求变更单 (20261123-r40) ----
change-verify: ## 需求变更单闭环门禁 S1–S6 共 40 条（迁移/申请/影响/审批/应用/人天/锁/PUT 收口/审计；先 make platform-up && platform-seed && platform-demo-reset；--static-only 免栈，--twice 连跑两次）
	@./scripts/change-verify.sh

# ---- r46 PDR 评审 + 厂商工时评估 (20261125-r46) ----
pdr-verify: ## PDR 评审/厂商评估/附件/分类统计/多条意见转任务门禁 共 66 条（先 make platform-up && platform-seed && platform-demo-reset；--dry-run 免栈只打印断言清单）
	@./scripts/pdr-flow-verify.sh

# ---- r47 需求池运营（相似/跟单/合并）(20261125-r47) ----
pool-ops-verify: ## 需求池运营门禁 P1–P4 共 33 条（相似检索/我也需要/合并重复/回归；先 make platform-up && platform-seed && platform-demo-reset；--dry-run 免栈只打印清单）
	@./scripts/pool-ops-verify.sh

# ---- r54 需求池组合查询 + 可保存视图 (20261202-r54) ----
.PHONY: pool-query-verify
pool-query-verify: ## 需求池组合查询门禁 S1–S8 共 43 条（多值/__in·__ne·__isnull 运算符/视图 CRUD 与权限/应用视图同源/导出同源/隔离/审计与默认/teardown 自检；先 make platform-up && platform-seed && platform-demo-reset；--dry-run 免栈只打印清单，--static-only 校验路由·动作·计数口径）
	@./scripts/pool-query-verify.sh

# ---- r48 需求基线（冻结/重拍/差异/导出）(20261201-r48) ----
baseline-verify: ## 需求基线门禁 S1–S8 共 34 条（冻结与 hash/重拍留痕/差异四类/变更单来源/锁后 409/隔离权限/导出；先 make platform-up && platform-seed && platform-demo-reset；--dry-run 免栈只打印清单，--static-only 校验脚本自身）
	@./scripts/baseline-verify.sh

# ---- r43 需求字段可编辑性 (20261124-r43) ----
editability-verify: ## 需求字段可编辑性门禁 S1–S6 共 36 条（矩阵/三数组/PUT 两类 409/字段级变更记录/负向自检；先 make platform-up && platform-seed && platform-demo-reset；--static-only 免栈，--twice 连跑两次）
	@./scripts/editability-verify.sh

release-flow-upgrade: ## 存量库幂等升级：连跑两次 /internal/seed，定义/绑定/version 不增（先 make platform-up）
	@./scripts/release-flow-upgrade.sh

clean: ## 清理 Maven 产物与运行态 pid（请先 make dev-down；保留 .nacos 缓存）
	@bash -c 'source ./scripts/lib.sh; \
	  for app in api-gateway demo-service nacos req-service deliver-service; do \
	    if app_alive "$$app"; then die "$$app 仍在运行：请先 make dev-down / make platform-down，再 make clean"; fi; \
	  done; \
	  detect_maven_repo; \
	  ( cd "$$ROOT" && mvn -q $${MAVEN_REPO_ARG:-} clean ); \
	  rm -rf "$$RUN_DIR"; \
	  echo "clean 完成（.nacos 发行包保留，make distclean 可删除）"'

distclean: clean ## 额外删除 .nacos 发行包与运行数据
	@rm -rf .nacos
	@echo "distclean 完成：下次 make dev-up 会重新下载 Nacos"

# ---- r49 项目组/项目/产品/模块 + 项目级隔离 (20261201-r49) ----
.PHONY: project-model-verify
project-model-verify: ## 项目模型门禁 S1–S8 共 36 条（四级主数据/项目级隔离 R1–R7/演示口径；先 make platform-up && platform-seed && platform-demo-reset；--dry-run 免栈只打印清单，--static-only 校验脚本自身）
	@./scripts/project-model-verify.sh

# ---- r50 自定义字段体系 (20261201-r50) ----
.PHONY: custom-field-verify
custom-field-verify: ## 自定义字段门禁 S1–S8 共 46 条（6 bizType × 7 valueType/生效集/值写入/四处同源/筛选/审批必填/隔离与权限；先 make platform-up && platform-seed && platform-demo-reset；--dry-run 免栈只打印清单，--static-only 校验脚本自身）
	@./scripts/custom-field-verify.sh

# ---- r51 项目复盘 (20261202-r51) ----
.PHONY: retro-verify
retro-verify: ## 复盘门禁 S1–S8 共 48 条（建单触发/五段与自定义字段/状态机/措施闭环/故障附件/双向反查/隔离权限/负向自检；先 make platform-up && platform-seed && platform-demo-reset；--dry-run 免栈只打印清单，--static-only 校验脚本自身）
	@./scripts/retro-verify.sh

# ---- r52 发布单据化 (20261202-r52) ----
.PHONY: release-order-verify
release-order-verify: ## 发布单据化门禁 S1–S8 共 32 条（类型/环境 R1、两段式 R2、时间窗 R3、联调报告 R4、自定义字段 R5、独立审批链 R6、回归与负向自检、清理；先 make platform-up && platform-seed 且 flyway=28；--dry-run 免栈只打印清单，--static-only 校验脚本自身）
	@./scripts/release-order-verify.sh

# ---- r53 迭代增强 (20261202-r53) ----
.PHONY: sprint-verify
sprint-verify: ## 迭代增强门禁 S1–S7 共 38 条（迭代生命周期/需求挂载/燃尽图/资源日历/权限隔离/回归/迁移与计数；先 make platform-up && platform-seed && platform-demo-reset 且 flyway=30；--dry-run 免栈只打印清单，--static-only 校验脚本自身，--self-test 只跑变异自检）
	@./scripts/sprint-verify.sh

# ---- r55 测试遗留缺陷处置登记 (20261202-r55) ----
.PHONY: legacy-defect-verify
legacy-defect-verify: ## 测试遗留缺陷处置门禁 S1–S8 共 41 条（版本门/唯一在案/措施枚举/DEFER 目标/WAIVE 门槛/关闭联动/逾期与提醒幂等/隔离权限/负向自检与双口径清理；先 make platform-up && platform-seed && platform-demo-reset 且 flyway=32；--dry-run 免栈只打印清单，--static-only 校验脚本自身）
	@./scripts/legacy-defect-verify.sh

# ---- r56 逾期中心与工作量视图 (20261202-r56) ----
.PHONY: attention-verify
attention-verify: ## 逾期中心与工作量视图门禁 S1–S8 共 54 条（五类判定与边界/排序分页/隔离/workload/提醒幂等/权限与计数/双口径清理与负向自检；先 make platform-up && platform-seed && platform-demo-reset；--dry-run 免栈只打印清单，--static-only 校验脚本自身）
	@./scripts/attention-verify.sh

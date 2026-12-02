#!/usr/bin/env bash
# 静态门禁（回归防线）：把修复轮确认过的缺陷「类」变成可执行断言，`make lint` 调用。
# 每条断言都对应一个真实发生过的缺陷，修复前必红、修复后必绿；不启动任何服务。
#   L1 所有脚本 `bash -n` 语法通过，且 `source` 的目标真实存在（r34 D-1：子目录模块把
#      相对路径写成 `pwd)/lib.sh`，实际指向不存在的 scripts/lib/lib.sh，失败只报一行错并继续）
#   L2 脚本内禁止 `$VAR` 紧跟非 ASCII 字节：中文全角标点会被 set -u 并入变量名，
#      使错误路径提示变成 "unbound variable"（D1 的类，修复前 5 处）
#   L3 公共逻辑单点：own_jvm_pids / kill_own_jvms / chain_ok 只允许在 lib.sh 定义一次（D5）
#   L4 Nacos v3 配置 URL 只允许由 lib.sh:nacos_config_url 生成，禁止各脚本手拼（D5）
#   L5 Nacos token secret 必须可用 NACOS_TOKEN_SECRET 覆盖（D6）
#   L6 错误路径提示实测可用：下载失败必须输出「下载失败: <url>」且退出码为 1（D1）
#   L7 文档与实测基线一致：README / ARCHITECTURE 不得残留过期描述（D2/D3）
#   L8–L20 见下方各函数的头部注释（平台路由 / ScopedJdbc 单点 / 迁移只增 / 前端文案 / 文档 /
#      聚合单点 / 分析取数单点 / 403 处理 / 动作码来源 / 授权判定单点 / 权限总览只读）
#   L21 automation 包边界（r39）：不改状态/审批/发布单、不拼隔离列、禁动作码只在拒绝名单、
#      assignOwner 只允许 AutomationOwnerAssigner 一处调用、限流键只能是 tenantId（TECHNICAL §5.4）
#   L22 需求视图必带标签（r39 Q-1）：View 构造器无默认空标签、无把 tags 写死的构造点，
#      详情与版本详情都经 RequirementTagQuery 显式查标签（列表与详情同源，AC-14 §9.2）
#   L23 详情页辅助探测必须 silentForbidden（r45）：审批实例 / 评估审批 / 审批待办探测的
#      调用点数必须等于带 `{ silentForbidden: true }` 的数量，且页面不得裸调 http；配套负向
#      自检（含裸调用的夹具必须判红），否则「审批 403」会把整页替换成 403 页（AC-9）
source "$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/scripts/lib.sh"

TOTAL=0
FAILED=0

run_check() {
    local desc="$1" out
    shift
    TOTAL=$((TOTAL + 1))
    if out="$("$@" 2>&1)"; then
        ok "[$TOTAL] $desc"
    else
        err "[$TOTAL] $desc"
        printf '%s\n' "$out" | sed 's/^/    /'
        FAILED=$((FAILED + 1))
    fi
}

# ---- L1 语法 + source 目标存在 ----
syntax_ok() {
    local f
    for f in "$ROOT"/scripts/*.sh "$ROOT"/scripts/lib/*.sh "$ROOT"/scripts/tests/*.sh \
             "$ROOT"/scripts/tests/platform/*.sh "$ROOT"/scripts/tests/rbac/*.sh; do
        [[ -e "$f" ]] || continue
        bash -n "$f" || { echo "语法错误: $f"; return 1; }
    done
}

# r34 D-1 的类：脚本写在子目录里（scripts/lib/*.sh）仍按「同级」拼 source 路径，写成
# `pwd)/lib.sh` → 实际指向 scripts/lib/lib.sh（不存在）。bash 对 source 失败只在退化路径上
# 报一行错并继续执行，于是 lib.sh 的 db_q/db_count/platform_login 全缺失，直到某个函数调用
# 才炸——修一次错路径不够，要把「source 目标必须存在」变成静态断言。
source_targets_ok() {
    local f d line base mid rel midrel target bad=0
    # `source "$(cd "$(dirname "${BASH_SOURCE[0]}")<mid>" && pwd)/<rel>"`
    local re='\)([^"]*)"[[:space:]]*&&[[:space:]]*pwd\)/([^"]+)"'
    for f in "$ROOT"/scripts/*.sh "$ROOT"/scripts/lib/*.sh "$ROOT"/scripts/tests/*.sh \
             "$ROOT"/scripts/tests/platform/*.sh "$ROOT"/scripts/tests/rbac/*.sh; do
        [[ -e "$f" ]] || continue
        d="$(cd "$(dirname "$f")" && pwd)"
        while IFS= read -r line; do
            [[ "$line" =~ ^[[:space:]]*# ]] && continue  # 头部/示例注释里的 source 不算调用
            [[ "$line" == *BASH_SOURCE* && "$line" == *'pwd)/'* ]] || continue
            [[ "$line" =~ $re ]] || continue
            mid="${BASH_REMATCH[1]}"
            rel="${BASH_REMATCH[2]}"
            # 变量拼接、或正则/占位符形态（如本文件的断言模板）不静态判定
            midrel="$mid$rel"
            [[ "$midrel" == *'$'* || "$midrel" == *'['* || "$midrel" == *'('* ]] && continue
            base="$(cd "${d}${mid}" 2>/dev/null && pwd || true)"
            [[ -n "$base" ]] || { echo "source 相对路径不可解析: ${f#"$ROOT"/} (${mid})"; bad=1; continue; }
            target="${base}/${rel}"
            if [[ ! -e "$target" ]]; then
                echo "source 目标不存在: ${f#"$ROOT"/} -> ${target#"$ROOT"/}"
                bad=1
            fi
        done < <(grep -E '(^|[^A-Za-z_])source[[:space:]]|BASH_SOURCE' "$f" 2>/dev/null || true)
    done
    return "$bad"
}

syntax_and_sources_ok() { syntax_ok && source_targets_ok; }

# ---- L2 裸变量名 + 全角标点（set -u 把全角字节并入变量名） ----
no_bare_var_before_wide_char() {
    local hits
    hits="$(LC_ALL=C grep -nE '\$[A-Za-z_][A-Za-z0-9_]*[^ -~]' \
        "$ROOT"/scripts/*.sh "$ROOT"/scripts/lib/*.sh "$ROOT"/scripts/tests/*.sh "$ROOT"/scripts/tests/platform/*.sh 2>/dev/null || true)"
    if [[ -n "$hits" ]]; then
        echo "以下行在 \${VAR} 后紧跟非 ASCII 字节，请改为 \$ 花括号形式:"
        echo "$hits"
        return 1
    fi
}

# ---- L3 公共函数单点定义 ----
defined_once_in_lib() {
    local name="$1" hits n
    hits="$(grep -lE "^${name}\(\)" "$ROOT"/scripts/*.sh "$ROOT"/scripts/tests/*.sh 2>/dev/null || true)"
    n="$(printf '%s\n' "$hits" | grep -c . || true)"
    if [[ "$n" -ne 1 || "$hits" != "$ROOT/scripts/lib.sh" ]]; then
        echo "${name}() 应仅在 scripts/lib.sh 定义一次，实际 ${n} 处:"
        printf '%s\n' "$hits"
        return 1
    fi
}

# ---- L4 Nacos v3 配置 URL 单点生成 ----
config_url_single_source() {
    local hits
    # lint.sh 自身持有该字符串作为断言字面量，不算手拼 URL 的调用方。
    hits="$(grep -l '/nacos/v3/admin/cs/config' "$ROOT"/scripts/*.sh "$ROOT"/scripts/tests/*.sh 2>/dev/null \
        | grep -v "$ROOT/scripts/tests/lint.sh" || true)"
    if [[ "$hits" != "$ROOT/scripts/lib.sh" ]]; then
        echo "配置 URL 只允许 lib.sh:nacos_config_url 生成，实际出现于:"
        printf '%s\n' "$hits"
        return 1
    fi
}

# ---- L5 token secret 可覆盖 ----
token_secret_overridable() {
    grep -q 'NACOS_TOKEN_SECRET' "$ROOT/scripts/nacos.sh" \
        || { echo "scripts/nacos.sh 未提供 NACOS_TOKEN_SECRET 覆盖"; return 1; }
}

# ---- L6 错误提示实测（真实失败路径，不再是 unbound variable） ----
error_hint_works() {
    local tmp out rc
    tmp="$(mktemp -d)"
    if out="$(NACOS_HOME="$tmp" NACOS_DOWNLOAD_URL="http://127.0.0.1:9/nacos.tar.gz" \
        bash "$ROOT/scripts/nacos.sh" ensure 2>&1)"; then
        rc=0
    else
        rc=$?
    fi
    rm -rf "$tmp"
    if grep -q 'unbound variable' <<<"$out"; then
        echo "错误路径仍报 unbound variable:"; echo "$out"; return 1
    fi
    if (( rc != 1 )); then
        echo "期望退出码 1，实际 ${rc}"; return 1
    fi
    grep -q '下载失败:' <<<"$out" || { echo "缺少「下载失败:」提示:"; echo "$out"; return 1; }
    grep -q 'http://127.0.0.1:9/nacos.tar.gz' <<<"$out" \
        || { echo "提示未包含失败的 URL:"; echo "$out"; return 1; }
}

# ---- L7 文档与实测基线一致 ----
docs_match_measured_baseline() {
    local hits
    hits="$(grep -nE '约 25 秒|约 25s|logs/start\.out|不是幂等|约 20s|约 50 秒|返回的是 500' \
        "$ROOT/README.md" || true)"
    if [[ -n "$hits" ]]; then
        echo "README.md 残留过期描述:"; echo "$hits"; return 1
    fi
    hits="$(grep -nE 'start\.out|不是幂等|25–26s|返回 500' \
        "$ROOT/docs/teamflow/architecture/ARCHITECTURE.md" || true)"
    if [[ -n "$hits" ]]; then
        echo "ARCHITECTURE.md 残留过期描述:"; echo "$hits"; return 1
    fi
}

# ---- L8 平台路由不得覆盖 r1 的 /api/demo（基线回归的结构保证） ----
platform_routes_preserve_demo() {
    local f="$ROOT/api-gateway/src/main/java/com/example/gateway/PlatformRoutes.java"
    local g="$ROOT/api-gateway/src/main/java/com/example/gateway/JwtGatewayFilter.java"
    [[ -f "$f" ]] || { echo "缺少 ${f}（T0 未交付）：平台路由没有落地"; return 1; }
    if grep -n '/api/demo' "$f" >/dev/null 2>&1; then
        echo "PlatformRoutes 不得声明 /api/demo 路由（r1 的 /api/** 路由必须继续命中 demo）:"
        grep -n '/api/demo' "$f"
        return 1
    fi
    grep -q 'stripPrefix(2)' "$f" || { echo "PlatformRoutes 的 /api/req/** 缺 stripPrefix(2)"; return 1; }
    [[ -f "$g" ]] || { echo "缺少 ${g}（T0 未交付）：网关 JWT 过滤器没有落地"; return 1; }
    grep -q '/api/demo' "$g" || { echo "JwtGatewayFilter 未放行 /api/demo/**，r1 四步会被 401 打红"; return 1; }
}

# ---- L9 读路径单点：ScopedJdbc / SeedService 之外禁止 JdbcTemplate ----
# 白名单（每条例外都必须写明为什么不能走 ScopedJdbc；新增条目要在这里解释，而不是放宽 grep）：
#   requirement/RequirementService.java      quickTest 用 GeneratedKeyHolder 写 test_execution(MANUAL)；
#                                            originOrgId 在建租户上下文后补查根组织（无子树时的回退）；
#                                            knownDomainIds 是 r23 提报域校验的「存在性」查询：必须按 tenant
#                                            全量读 biz_domain，不能按调用者的域裁剪——越权域被裁掉就从
#                                            403 退化成「不存在」400。ScopedJdbc 的每个入口都按 DataScope
#                                            过滤，没有「按 tenant 全量读」这一档，故 SQL 落在本类，校验器
#                                            （RequirementDomainValidator）自己不碰 JDBC
#   openapi/ApiClientStore.java              验签发生在租户上下文建立之前，只能按全局唯一 app_key 读
#   openapi/ApiClientAdminController.java    api_client 管理写（创建/轮换/停用），ScopedJdbc 只读
#   gate/GateController.java                 内部门禁端点只凭 X-Internal-Token 调用，请求里没有租户；
#                                            必须先按 requirement_id 反查 tenant_id 才能建 DataScope。
#                                            这正是 D-01 的根因（ScopedJdbc 的所有入口都要求 TenantContext）
#   quality/                                  M6 质量域：ScopedJdbc 只读，快速路径聚合（计划/轮次/报告版本/
#                                            门禁快照）需要在同一事务里读改写；与 deliver 既有的
#                                            NamedParameterJdbcTemplate 写路径约定一致，故整体放行
#   integration/                              M7 集成域：三类都必须绕过 ScopedJdbc，且都显式带 tenant_id 参数：
#                                            (1) 后台任务（BuildPollingJob/MrFallbackPollingJob/SonarRefreshJob）
#                                                按 tenant 遍历，请求里根本没有 TenantContext；
#                                            (2) 快照读改写（sonar 快照 upsert 用 GeneratedKeyHolder 拿自增 id）；
#                                            (3) 幂等 upsert / 单调写（mr_sync 的 last_event_at 比较、build_record
#                                                的唯一键冲突重试），ScopedJdbc 只有读入口。
#                                            所有语句一律 `AND tenant_id = ?` 绑定，不放宽为拼接。
#   collab/                                   M8 CTeam/CCode 协作域：ScopedJdbc 只有读入口，而下列写路径必须
#                                            在同一事务里「锁行 → 校验版本/父窗口/唯一性 → 写 → 产版/审计」：
#                                            甘特改期乐观锁与确认码消费（GanttRescheduleService）、Wiki 建改移删
#                                            与产版/回滚（WikiPageService/WikiVersionService）、空间 CRUD、
#                                            回收站 purge 后台任务（按 tenant 遍历，请求里没有 TenantContext）、
#                                            分支策略 upsert 与核验记录（BranchPolicyService）。
#                                            读路径（甘特三视图取数、Wiki 树/详情/检索/版本/回收站/关联）
#                                            一律走 ScopedJdbc + `/*scope:*/` + WikiVisibility；直连语句
#                                            显式 `tenant_id = :tenantId`，进入前先 assertVisible* 校验。
#   flow/ review/ executor/                   M8 交付域：阶段配置、用例评审裁决（失效与用例升版同事务）、
#                                            执行器台账（code 唯一冲突重试）都需要同事务读改写；
#                                            列表读走 ScopedJdbc，直连语句同样显式绑定 tenant_id。
#   testplan/TestPlanService.java            测试数据说明：COMPLETED 锁定与 revision 乐观锁必须在同一事务里
#                                            `SELECT ... FOR UPDATE` 后 UPDATE；读路径仍走 ScopedJdbc（jdbcRead）。
#   analytics/AnalyticsDirectory.java        只读「角色 code → sys_role.id」的授权目录（组装共享可见性
#                                            Viewer.roleIds）；不取业务数据、不参与行级过滤，故不走 ScopedJdbc。
#   automation/                              r39 自动化域：事件 outbox 落库、automation_run 幂等位抢占、
#                                            需求打标都需要在同一事务里「唯一键抢占 → 读 → 写」，而
#                                            ScopedJdbc 只有读入口；worker 与每日 08:30 定时扫描按 tenant
#                                            遍历，请求里没有 TenantContext。所有直连语句显式
#                                            `tenant_id = ?` 绑定；业务数据读取仍经 ScopedJdbc +
#                                            AutomationScopes.withScope（规则作用域线程绑定）。
#   customfield/CustomFieldDefRepository.java、customfield/CustomFieldBizGuardImpl.java
#       r50 自定义字段：定义表按 (tenant_id, biz_type, scope_key) 直查，业务守卫要读多张业务表
#       的 project_id 列做校验；两者都不是「按可见域取业务行」，用 ScopedJdbc 会套成 1=0（SELF 档）
#       → 显式带 tenant_id 直连，并由 custom-field-verify S7 的跨租户/越权用例守边界。
#   requirement/RequirementFollowQuery.java   r47「我也需要」：ScopedJdbc 只有读入口，而跟单必须
#                                            `INSERT ... ON DUPLICATE KEY` 幂等写 + `DELETE` 取消 + 合并时
#                                            「迁跟单」与需求关闭在同一事务；所有语句显式带 tenant_id。
#   defect/disposition/DefectDispositionService.java  r55 遗留缺陷处置：只有两处直连——(a) 定时任务
#       跨租户遍历 `SELECT DISTINCT tenant_id FROM defect_disposition`（按定义没有可见域，DataScope.system
#       逐租户切上下文）；(b) 逾期通知的「当日已发过」幂等查询（按 notification 的 type/biz_id/created_at
#       判重，isolation 由显式 tenant_id 绑定）。两者都不是「按可见域取业务行」，用 ScopedJdbc 会套成 1=0；
#       边界由 legacy-defect-verify S6-4/S6-5/S7 守。
#   requirement/RequirementMergeService.java  r47 合并重复需求：必须在同一事务里「锁源与目标行 →
#                                            校验六条前置（终态/已合并/环/父子）→ 关源 + 迁跟单 + reparent
#                                            子需求 + 写审计」，ScopedJdbc 无写入口；语句同样显式 tenant_id。
scoped_jdbc_single_source() {
    # r39：automation/ 整体登记。理由（TECHNICAL §12.4）：outbox/run/tag 需要在同一事务里读改写 +
    # 用唯一键抢占，而 ScopedJdbc 只有读入口；worker 与定时任务按 tenant 遍历，请求里没有
    # TenantContext，所以必须直连，且每条语句都显式绑定 tenant_id = ?。这批直连正是 L21 要盯的对象。
    local allow_re='requirement/RequirementService\.java|openapi/ApiClientStore\.java|openapi/ApiClientAdminController\.java|gate/GateController\.java|quality/|integration/|collab/|flow/|review/|executor/|testplan/TestPlanService\.java|analytics/AnalyticsDirectory\.java|automation/|requirement/RequirementFollowQuery\.java|requirement/RequirementMergeService\.java|customfield/CustomFieldDefRepository\.java|customfield/CustomFieldBizGuardImpl\.java|defect/disposition/DefectDispositionService\.java|attention/AttentionService\.java'
    local hits
    hits="$(grep -rl 'JdbcTemplate' "$ROOT/req-service/src/main/java" "$ROOT/deliver-service/src/main/java" 2>/dev/null \
        | grep -v '/seed/' | grep -Ev "$allow_re" || true)"
    if [[ -n "$hits" ]]; then
        echo "JdbcTemplate 只允许出现在 ScopedJdbc（platform-common）、SeedService 与上面注释里的白名单，实际:"
        printf '%s\n' "$hits"
        return 1
    fi
    # 自检：判据必须命中修复前的真实写法，否则白名单被放宽也无人发现。
    # 探针取自 r23 的真实越界点——提报域校验器曾直接注入 JdbcTemplate（lint 实红）。
    # 它现在不在白名单里，若哪天有人把 requirement/ 整包放进 allow_re，这里先红。
    local probe_bad="req-service/src/main/java/com/example/req/requirement/RequirementDomainValidator.java"
    local probe_ok="req-service/src/main/java/com/example/req/requirement/RequirementService.java"
    if ! printf '%s\n' "$probe_bad" | grep -v '/seed/' | grep -Ev "$allow_re" | grep -q .; then
        echo "L9 自检失效：白名单已放宽到 requirement/ 包（新增校验器里的 JdbcTemplate 会被静默放行）"
        return 1
    fi
    if printf '%s\n' "$probe_ok" | grep -v '/seed/' | grep -Ev "$allow_re" | grep -q .; then
        echo "L9 自检失效：已登记的白名单条目判不出来（过滤器坏了）"
        return 1
    fi
    local scope="$ROOT/platform-common/src/main/java/com/example/platform/common/scope/ScopedJdbc.java"
    [[ -f "$scope" ]] || { echo "缺少 ${scope}：强制 scope 标记的读入口没有落地"; return 1; }
    grep -q '/\*scope:' "$scope" || { echo "ScopedJdbc 缺少 /*scope:*/ 标记校验（fail-closed）"; return 1; }
}

# ---- L10 迁移只增不改：已跟踪的 db/migration 文件不得被修改 ----
migrations_append_only() {
    local dir="$ROOT/req-service/src/main/resources/db/migration" modified dup
    [[ -d "$dir" ]] || { echo "缺少迁移目录 ${dir}（T0 未交付）"; return 1; }
    modified="$(cd "$ROOT" && git diff --name-only -- req-service/src/main/resources/db/migration 2>/dev/null || true)"
    if [[ -n "$modified" ]]; then
        echo "已提交的迁移文件被修改（Flyway 校验会失败，历史库无法升级）:"
        echo "$modified"
        return 1
    fi
    dup="$(find "$dir" -maxdepth 1 -name 'V*__*.sql' -exec basename {} \; 2>/dev/null \
        | sed 's/__.*//' | sort | uniq -d || true)"
    if [[ -n "$dup" ]]; then
        echo "迁移版本号重复:"; echo "$dup"; return 1
    fi
    if ! find "$dir" -maxdepth 1 -name 'V*__*.sql' | grep -q .; then
        echo "没有 V*__*.sql 迁移文件"; return 1
    fi
}

# ---- L11 跨服务写表：deliver 不得写 req 侧的表 ----
deliver_does_not_write_req_tables() {
    local dir="$ROOT/deliver-service/src/main/java" hits
    [[ -d "$dir" ]] || { echo "缺少 ${dir}（T5/T6 未交付）"; return 1; }
    hits="$(grep -rniE '(insert[[:space:]]+into|update|delete[[:space:]]+from)[[:space:]]+(requirement|release|release_requirement|requirement_domain_rel|wf_instance|wf_task)\b' "$dir" 2>/dev/null || true)"
    if [[ -n "$hits" ]]; then
        echo "deliver 只允许读 req 侧表（ReqReadModel），发现写语句:"
        echo "$hits"
        return 1
    fi
}

# ---- L12 前端不复制状态表：views 里不得硬编码状态中文文案 ----
frontend_has_no_status_literals() {
    local dir="$ROOT/web/src/views" hits
    [[ -d "$dir" ]] || { echo "缺少 ${dir}（T8/T9 未交付）"; return 1; }
    hits="$(grep -rnE "'(待测试|测试中|待验收|已验收|开发中|需求池)'" "$dir" 2>/dev/null || true)"
    if [[ -n "$hits" ]]; then
        echo "状态文案只允许来自 dict/StatusPill，views 中发现字面量:"
        echo "$hits"
        return 1
    fi
}

# ---- L13 .gitignore 覆盖前端产物与运行态 ----
gitignore_covers_artifacts() {
    local f="$ROOT/.gitignore" miss=""
    [[ -f "$f" ]] || { echo "缺少 .gitignore"; return 1; }
    for pat in 'node_modules/' 'dist/' '.vite/' '.pnpm-store/' 'coverage/' '*.tsbuildinfo' '.env.*' 'var/' '*.hprof'; do
        grep -qxF "$pat" "$f" || miss="${miss} ${pat}"
    done
    if [[ -n "$miss" ]]; then
        echo "以下产物未被 .gitignore 覆盖:${miss}"
        return 1
    fi
}

# ---- L14 报告取数单点：报告总数/通过数只允许经 QualityAggregator（D-06 的类） ----
report_aggregation_single_source() {
    local f="$ROOT/deliver-service/src/main/java/com/example/deliver/quality/report/ReportService.java"
    local p="$ROOT/deliver-service/src/main/java/com/example/deliver/testplan/TestPlanQuery.java"
    [[ -f "$f" && -f "$p" ]] || { echo "缺少 ReportService/TestPlanQuery"; return 1; }
    grep -q 'QualityAggregator' "$f" \
        || { echo "ReportService 未引用 QualityAggregator：报告统计会与计划/门禁各算一套"; return 1; }
    grep -q 'QualityAggregator' "$p" \
        || { echo "TestPlanQuery 未引用 QualityAggregator：计划进度会与报告/门禁各算一套"; return 1; }
    local hits
    hits="$(grep -rn "SUM(pc.result" "$ROOT/deliver-service/src/main/java" 2>/dev/null || true)"
    if [[ -n "$hits" ]]; then
        echo "发现自算用例统计 SQL；总数/通过数必须经 QualityAggregator（唯一聚合实现）:"
        printf '%s\n' "$hits"
        return 1
    fi
}

# ---- L15 分析域取数原语单点：portal/dashboard/editor 三页共用 useAnalyticsFeed（D2 的类） ----
# 缺陷现场：编辑器自建 runTimer/runSeq/inflight 与手动防抖，与另两页各写一套；
# 这条断言把「三页共用一层」钉死：负向禁止自建原语，正向要求三页都 import 单点。
analytics_feed_single_source() {
    local root="$ROOT/web/src" composable="$ROOT/web/src/composables/useAnalyticsFeed.ts"
    local f missing="" hand=""
    [[ -f "$composable" ]] || { echo "缺少 web/src/composables/useAnalyticsFeed.ts"; return 1; }
    grep -q 'AbortController' "$composable" \
        || { echo "useAnalyticsFeed 未持 AbortController：abort 不再有单点"; return 1; }
    for f in "$root/views/portal/PortalView.vue" "$root/views/analytics/DashboardView.vue" \
             "$root/views/reports/ReportEditorView.vue"; do
        [[ -f "$f" ]] || { echo "取数页缺失: $f"; return 1; }
        grep -q "@/composables/useAnalyticsFeed" "$f" || missing="$missing $f"
    done
    if [[ -n "$missing" ]]; then
        echo "以下取数页未 import useAnalyticsFeed（会各写一套防抖+abort+竞态）:"
        printf '%s\n' "$missing"
        return 1
    fi
    # 自检：判据必须命中修复前的真实写法，否则这条门禁形同虚设
    if ! printf '%s\n' 'const controller = new AbortController()' 'const current = ++runSeq' \
        | grep -qE 'new[[:space:]]+AbortController[[:space:]]*\(|(runSeq|requestSeq|loadSeq)[[:space:]]*(\+\+|=)'; then
        echo "L15 自检失效：判据已不再命中修复前写法（提取器坏了）"
        return 1
    fi
    local hits
    hits="$(grep -rnE 'new[[:space:]]+AbortController[[:space:]]*\(|(runSeq|requestSeq|loadSeq)[[:space:]]*(\+\+|=)' \
        "$root/views/portal" "$root/views/analytics" "$root/views/reports" 2>/dev/null \
        | grep -vE ':[0-9]+:[[:space:]]*(\*|//)' || true)"
    if [[ -n "$hits" ]]; then
        echo "views 内自建取数原语（只允许存在于 useAnalyticsFeed）:"
        printf '%s\n' "$hits"
        return 1
    fi
    # 手写防抖：同一视图里既有 DEBOUNCE 常量又调用 setTimeout(
    for f in $(grep -rl 'DEBOUNCE' "$root/views/portal" "$root/views/analytics" "$root/views/reports" 2>/dev/null || true); do
        if grep -q 'setTimeout[[:space:]]*(' "$f"; then
            hand="$hand $f"
        fi
    done
    if [[ -n "$hand" ]]; then
        echo "视图内手写防抖定时器（应改用 useAnalyticsFeed 的 load/reload）:"
        printf '%s\n' "$hand"
        return 1
    fi
}

# ---- L16 体检可重复：密度按容差判等 + 门禁自建缺陷自清理（D6 的类） ----
# 缺陷现场：platform-verify.sh 用 awk printf "%.2f" 与服务端 BigDecimal HALF_UP 的两位小数做串相等，
# d/r 恰为 x.xx5 时 0.125 被判 0.12 vs 0.13 → 假红；AC-13 每次新建「验证缺陷-<HHMMSS>」且无人删除，
# 同一 DB 连跑会让 d/r 逐次漂移。两条一起才可重复，缺一不可。
verify_gate_repeatable() {
    local f="$ROOT/scripts/platform-verify.sh" n
    [[ -f "$f" ]] || { echo "缺少 scripts/platform-verify.sh"; return 1; }
    # 自检：负向判据必须命中修复前的真实写法，否则这条门禁形同虚设
    if ! printf '%s\n' '[[ "$CALC" == "$GOT" ]]' | grep -qF '[[ "$CALC" == "$GOT" ]]'; then
        echo "L16 自检失效：负向判据不再命中修复前写法（提取器坏了）"
        return 1
    fi
    if grep -qF '[[ "$CALC" == "$GOT" ]]' "$f"; then
        echo "platform-verify.sh 仍用两位小数串相等判密度：x.xx5 时两侧舍入不同会假红"
        return 1
    fi
    grep -qF 'diff <= 0.0055' "$f" \
        || { echo "platform-verify.sh 密度缺少 <=0.0055 容差比较（0.005 会被 double 误差击穿）"; return 1; }
    grep -q 'DELETE FROM defect' "$f" \
        || { echo "platform-verify.sh 未清理自建的「验证缺陷-*」（d/r 会逐次漂移）"; return 1; }
    n="$(grep -c '^cleanup_verify_defects$' "$f" || true)"
    [[ "$n" -ge 2 ]] \
        || { echo "cleanup_verify_defects 调用点 ${n} 处：创建前清历史 + 断言后清本轮，共需 2 处"; return 1; }
}

# ---- L17 需求流转动作的前端单点真相（r17） ----
# 缺陷现场：按钮可用性由前端 ACTION_META.permissions 二次过滤，服务端又用端点级 req:review
# 兜一次，两套判据必然漂移——业务角色看得到「提交审批」按钮，点下去 403 且整页跳 /403（r17）。
# 修复后按钮只认服务端 allowedActions，403 就地提示 + refreshAll() 同步。
requirement_action_frontend_single_source() {
    local api="$ROOT/web/src/api/req.ts"
    local view="$ROOT/web/src/views/req/RequirementDetailView.vue"
    [[ -f "$api" ]] || { echo "缺少 web/src/api/req.ts"; return 1; }
    [[ -f "$view" ]] || { echo "缺少 web/src/views/req/RequirementDetailView.vue"; return 1; }
    grep -q '^export function actOnRequirement' "$api" \
        || { echo "api/req.ts 找不到 actOnRequirement 导出（动作请求的降级标记必须落在这一处）"; return 1; }
    grep -qE '/actions.*silentForbidden' "$api" \
        || { echo "actOnRequirement 的 /actions 请求未声明 silentForbidden：403 会在 client.ts 里先 navigate('/403') 再抛错"; return 1; }
    grep -q 'status === 403' "$view" \
        || { echo "详情页没有 403 就地处理分支（按钮过期应 toast，不是整页跳 /403）"; return 1; }
    grep -q 'refreshAll()' "$view" \
        || { echo "详情页 403 分支未 refreshAll()：按钮不会按服务端 allowedActions 重新同步"; return 1; }
    if grep -qF "navigate('/403'" "$view"; then
        echo "详情页仍整页跳 /403：403 只是「按钮过期」，跳转会丢上下文"
        return 1
    fi
    if grep -q 'meta\.permissions\|disabledReason' "$view"; then
        echo "详情页仍有本地权限二次过滤（meta.permissions / disabledReason）：与服务端动作矩阵必然漂移"
        return 1
    fi
}

# ---- L18 路由表把动作端点让给动作矩阵（r17 的「减法」） ----
# 加回任何端点级码都会重现 r17：这个端点承载状态机的十余个动作，一个码挡不住也放不全。
route_table_defers_requirement_actions() {
    local f="$ROOT/platform-common/src/main/java/com/example/platform/common/security/PermissionRouteTable.java"
    local m="$ROOT/platform-contract/src/main/java/com/example/platform/contract/RequirementActionMatrix.java"
    [[ -f "$f" ]] || { echo "缺少 PermissionRouteTable.java"; return 1; }
    # 自检：判据必须命中删除前的真实写法，否则这条门禁形同虚设
    if ! printf '%s\n' 'rule("POST", "^/requirements/\\d+/actions$", false, "req:review"),' \
        | grep -qE '\^/requirements/[^"]*/actions'; then
        echo "L18 自检失效：判据不再命中删除前的规则写法（提取器坏了）"
        return 1
    fi
    if grep -qE '\^/requirements/[^"]*/actions' "$f"; then
        # r18 起该端点由「页面准入 + 请求体动作码」把守（bodyAction），不是端点级码：
        # 端点级码会让另一侧角色整体 403（r17 根因），bodyAction 才符合「动作各有其码」。
        local block
        block="$(grep -A 2 -E '\^/requirements/[^"]*/actions' "$f")"
        if ! printf '%s' "$block" | grep -q 'bodyAction('; then
            echo "需求动作端点又回到端点级码（非 bodyAction）：端点级码会让另一侧角色 403（r17 根因）"
            return 1
        fi
    fi
    # r18 的替代留痕：动作端点由 PermissionService 判（bodyAction 取请求体动作码），
    # 路由表只需声明「哪一页 + 动作前缀」，不再持有单个端点码。
    grep -q 'bodyAction(' "$f" \
        || { echo "路由表没有 bodyAction（动作端点应只声明页面 + 请求体动作前缀）"; return 1; }
    [[ -f "$m" ]] \
        || { echo "缺少 platform-contract/.../RequirementActionMatrix.java（授权的唯一真相）"; return 1; }
    grep -q 'req:review' "$m" \
        || { echo "RequirementActionMatrix 未登记 req:review（评审类动作的权限码）"; return 1; }
}

# ---- L19 授权判定只有 PermissionService 一个入口（r18） ----
# 缺陷现场（r18 之前）：判定散在三处——TenantContext.access() 调 PermissionMatrix.accessOf、
# 认证服务自己再算一遍三集合、拦截器又用 accessFor 反查角色。常量矩阵与 sys_role_permission
# 两份真相并存时，「管理员改了授权但运行时不生效」是最难查的一类缺陷：UI 上勾了、库里写了、
# 请求还是 403，而日志只会说「权限不足」。
# 判据：四个 main/java 根里除 PermissionMatrix 自身、rbac 种子（它是常量矩阵的唯一合法读者）
# 与注释之外，不得再出现 PermissionMatrix.accessOf / PermissionMatrix.accessFor。
# 去注释后统计 PermissionMatrix.accessOf/accessFor 的出现次数：用于「只许减不许增」比对。
matrix_call_count() {
    awk 'BEGIN { inc = 0 }
        { line = $0
          if (inc) {
              if (match(line, /\*\//)) { line = substr(line, RSTART + 2); inc = 0 } else next
          }
          while (match(line, /\/\*/)) {
              pre = substr(line, 1, RSTART - 1); rest = substr(line, RSTART + 2)
              if (match(rest, /\*\//)) { line = pre substr(rest, RSTART + 2) }
              else { line = pre; inc = 1; break }
          }
          sub(/\/\/.*/, "", line)
          print line }' | grep -cE 'PermissionMatrix\.(accessOf|accessFor)' || true
}

no_runtime_matrix_access() {
    local f rel cur base offenders="" residue=""
    for f in $(grep -rlE 'PermissionMatrix\.(accessOf|accessFor)' \
            "$ROOT/platform-common/src/main/java" "$ROOT/platform-contract/src/main/java" \
            "$ROOT/req-service/src/main/java" "$ROOT/deliver-service/src/main/java" 2>/dev/null); do
        rel="${f#"$ROOT"/}"
        case "$rel" in
            # RbacSeeder 是「把常量矩阵派生成库行」的那一端：它必须读矩阵，这是合法读者，
            # 与运行时判定无关（判定仍然只有 PermissionService 一个入口）。r18 的豁免只写了
            # rbac/* 包，实际播种类按 TECHNICAL 落在 seed/ 包，两者只能都认。
            */PermissionMatrix.java | */rbac/* | */seed/RbacSeeder.java) continue ;;
        esac
        cur="$(matrix_call_count <"$f")"
        base="$(git -C "$ROOT" show "HEAD:${rel}" 2>/dev/null | matrix_call_count)"
        [[ "$base" =~ ^[0-9]+$ ]] || base=0
        if (( cur > base )); then
            offenders="${offenders} ${rel}(+$((cur - base)))"
        else
            residue="${residue} ${rel}"
        fi
    done
    if [[ -n "$offenders" ]]; then
        echo "新增了直连常量矩阵的判定（改授权不生效，两份真相）:$offenders"
        return 1
    fi
    # 自检：判据必须命中 r18 之前的真实写法，否则这条门禁形同虚设
    printf '%s\n' 'PermissionMatrix.Access access = PermissionMatrix.accessOf(function, roles);' \
        | matrix_call_count | grep -qx '[1-9][0-9]*' \
        || { echo "L19 自检失效：判据不再命中 r18 之前的写法（提取器坏了）"; return 1; }
    grep -q 'PermissionService' \
        "$ROOT/platform-common/src/main/java/com/example/platform/common/security/PermissionInterceptor.java" \
        || { echo "PermissionInterceptor 未改用 PermissionService：判定入口不在单点上"; return 1; }
    if [[ -n "$residue" ]]; then
        echo "  （r18 收口待迁：常量矩阵仍是这些历史路径的判据，只许减不许增）:$residue"
    fi
}

# ---- L20 前端不复刻常量矩阵 + 权限总览只读（r18 / AC-17） ----
# 缺陷现场：总览页曾是「矩阵编辑器」——前端拿着 600 格常量矩阵直接渲染并提交，于是
# 页面上的档位与 sys_role_permission 里的授权各说各话，改完还得手工对齐。
# 现在：前端只认服务端三集合（store.can/canAction），总览只读且数据源必须是授权行。
readonly_permission_overview() {
    local hits view ctrl
    hits="$(grep -rlE 'PermissionMatrix\.(access|accessOf|accessFor|functions|roles)' \
            "$ROOT/web/src" 2>/dev/null || true)"
    if [[ -n "$hits" ]]; then
        echo "web/src 仍引用常量矩阵（前端应只读服务端三集合）:"
        printf '%s\n' "$hits"
        return 1
    fi
    ctrl="$ROOT/req-service/src/main/java/com/example/req/sys/AdminPermissionController.java"
    [[ -f "$ctrl" ]] || { echo "缺少 AdminPermissionController.java"; return 1; }
    if grep -qE '@(Post|Put|Patch|Delete)Mapping' "$ctrl"; then
        echo "/admin/permissions 出现写映射：总览必须只读（写只走 /admin/roles/{id}/permissions）"
        return 1
    fi
    grep -q 'sys_role_permission' "$ctrl" \
        || { echo "/admin/permissions 未读 sys_role_permission：看到的不是运行时生效的那份"; return 1; }
    view="$ROOT/web/src/views/admin/AdminPermissionsView.vue"
    [[ -f "$view" ]] || { echo "缺少 web/src/views/admin/AdminPermissionsView.vue"; return 1; }
    if grep -qE 'saveRoleGrants|saveRolePermissions|createRole|updateRole|setRoleStatus|deleteRole' "$view"; then
        echo "总览页仍调用写 API：授权编辑只能发生在角色授权页（否则事务与防锁死会绕过）"
        return 1
    fi
    grep -q 'listPermissions' "$view" \
        || { echo "总览页未走 api/admin 的只读 listPermissions：数据源不是授权行"; return 1; }
}

# ---- L21 automation 包边界（r39）：越权与作用域字面量变成红灯 ----
# 缺陷类：自动化规则最容易被「顺手」扩成万能执行器——加一个 SET_STATUS 分支就绕过状态机与审批，
# 自己拼 domain_id 就绕过 ScopeSql 的数据隔离。TECHNICAL §5.4 的四条在这里变成可执行断言，
# 与 automation-verify S5/S6 的行为断言互为兜底（行为断言只能覆盖今天写下的分支，静态断言覆盖明天新增的）。
# 注释行（* / // / /* 开头）不算违规：解释「为什么禁止」正是要保留的知识。
automation_boundary() {
    local dir="$ROOT/req-service/src/main/java/com/example/req/automation"
    local hits bad=0
    [[ -d "$dir" ]] || { echo "缺少 automation 包目录: ${dir}"; return 1; }
    local comment=':[0-9]+:[[:space:]]*(\*|//|/\*)'

    # 1) 禁止改状态 / 走审批 / 碰发布单：自动化只能做四类白名单动作。
    hits="$(grep -rnE 'ApprovalEngine|ApprovalStarter|ReleaseService|DeployOrderService|\.transition\(' \
            "$dir" 2>/dev/null | grep -vE "$comment" || true)"
    if [[ -n "$hits" ]]; then
        echo "automation 包出现改状态/审批/发布单入口（自动化只能 NOTIFY/ASSIGN_OWNER/ADD_TAG/WEBHOOK）："
        printf '%s\n' "$hits"
        bad=1
    fi

    # 2) 禁止把隔离列拼进谓词：作用域只能来自 ScopeSql/ScopedJdbc，自己拼 `domain_id = ?` 就是
    #    绕过数据隔离。判据只认「列名 + 比较/IN/LIKE」——审计 detail 里的同名键（AutomationEventMapper
    #    把 domain_id 从审计载荷搬进事件 payload）是输入数据，不是查询，不能被这条误伤。
    hits="$(grep -rnE '(domain_id|owner_vendor_id|assignee_vendor_id)[[:space:]]*(=|<|>|!=|IN\b|in\b|LIKE\b|like\b|IS\b|is\b)' \
            "$dir" 2>/dev/null | grep -vE "$comment" || true)"
    if [[ -n "$hits" ]]; then
        echo "automation 包出现隔离列字面量（作用域必须经 ScopeSql，见 TECHNICAL §4.3）："
        printf '%s\n' "$hits"
        bad=1
    fi

    # 3) 被禁动作码只许出现在拒绝名单常量里（AutomationActionType.forbiddenTable）。
    #    「禁动作」写成可执行分支 = 规则可以改状态/批审批，这是 PRD 明令禁止的越权。
    hits="$(grep -rlnE '\b(SET_STATUS|APPROVE|SKIP_APPROVAL|CREATE_RELEASE|EDIT_ROLLUP)\b' \
            "$dir" 2>/dev/null | grep -v '/AutomationActionType\.java$' || true)"
    if [[ -n "$hits" ]]; then
        echo "被禁动作码出现在拒绝名单之外（应只在 AutomationActionType.forbiddenTable 里）："
        printf '%s\n' "$hits"
        bad=1
    fi

    # 4) 指派动作只有一个调用点，且需求域不反向依赖 automation 包（依赖方向 req -> automation 单向）。
    hits="$(grep -rn '\.assignOwner(' "$dir" 2>/dev/null \
            | grep -v '/AutomationOwnerAssigner\.java:' || true)"
    if [[ -n "$hits" ]]; then
        echo "assignOwner 只允许 AutomationOwnerAssigner 一处调用："
        printf '%s\n' "$hits"
        bad=1
    fi
    hits="$(grep -rn 'com\.example\.req\.automation' \
            "$ROOT/req-service/src/main/java/com/example/req/requirement" 2>/dev/null || true)"
    if [[ -n "$hits" ]]; then
        echo "需求域反向依赖 automation 包（会让「谁调 assignOwner」无法静态收口）："
        printf '%s\n' "$hits"
        bad=1
    fi

    # 5) 限流键只能是租户：AC-11 的 120 是「租户/分钟」，带上 ruleId 就把上限乘成
    #    120 × 启用规则数，配置写的 120 与实际执行的 1200 不一致（r39 QA D-5）。
    local dispatcher="$ROOT/req-service/src/main/java/com/example/req/automation/engine/AutomationDispatcher.java"
    if ! grep -qE 'rateLimiter\.tryAcquire\(event\.tenantId\(\)\)' "$dispatcher"; then
        echo "AutomationDispatcher 未按租户调用限流（AC-11 键是 tenantId）："
        grep -n 'rateLimiter\.tryAcquire' "$dispatcher" || true
        bad=1
    fi
    hits="$(grep -rnE 'tryAcquire\([^)]*,' "$dir" 2>/dev/null | grep -vE "$comment" || true)"
    if [[ -n "$hits" ]]; then
        echo "限流出现多参数键（AC-11 只允许 tenantId）："
        printf '%s\n' "$hits"
        bad=1
    fi

    return "$bad"
}

# ---- L22 需求视图必带标签（r39 Q-1）：同一个需求不能在列表有 chip、在详情没有 ----
# 缺陷类（不是那一个点位）：单条需求视图用「少一个参数的构造器/重载」构造，tags 落到默认空表。
# 于是列表（RequirementPoolQuery 批量查标签）有「大需求」，详情（RequirementService.toView）
# 返回 []——用户看到两个不同的需求，AC-14 §9.2 的「列表与详情同源」被静默破坏。
# 修法：构造器只留带 tags 的唯一一个、所有构造点显式传标签；这条断言把三类回退变成红灯：
#   ① 重新引入默认空标签的兼容构造器/重载  ② 新增未传标签的构造点  ③ 详情侧丢掉 tagsOf(...)
# 行为侧的兜底是 automation-verify S3 的「详情 view.tags 与列表同源」真栈断言。
requirement_view_carries_tags() {
    local views="$ROOT/req-service/src/main/java/com/example/req/requirement/RequirementViews.java"
    local svc="$ROOT/req-service/src/main/java/com/example/req/requirement/RequirementService.java"
    local pool="$ROOT/req-service/src/main/java/com/example/req/requirement/RequirementPoolQuery.java"
    local rel="$ROOT/req-service/src/main/java/com/example/req/release/ReleaseService.java"
    local bad=0 hits n

    n="$(grep -cE '^\s*public View\(' "$views" 2>/dev/null || true)"
    if [[ "${n:-0}" != "0" ]]; then
        echo "RequirementViews 里又出现了额外的 View 构造器（${n} 个）：tags 一旦有默认值，详情就会静默丢标签"
        grep -nE '^\s*public View\(' "$views" || true
        bad=1
    fi
    # r47：View 追加了 followCount/closeReason/mergedIntoId 等字段，tags 移到参数表末尾（仍是必填、
    # 无默认值）。判据从「紧跟在 decomposeGate 后」放宽为「必须以必填的 List<TagView> tags 收尾」，
    # 语义不变：tags 一旦被默认成 List.of() 或改成可选，这里立刻红。
    if ! grep -qE 'List<TagView> tags\) \{' "$views"; then
        echo "View 的规范构造器不再以必填的 List<TagView> tags 收尾（标签必须是无默认值的必填参数）"
        bad=1
    fi

    hits="$(grep -nE 'return toView\([^;]*List\.of\(\)\);' "$pool" 2>/dev/null || true)"
    if [[ -n "$hits" ]]; then
        echo "RequirementPoolQuery 出现把 tags 默认成空表的 toView 重载："
        printf '%s\n' "$hits"
        bad=1
    fi
    hits="$(grep -rnE 'decomposeGate, List\.of\(\)\)' "$ROOT/req-service/src/main/java" 2>/dev/null || true)"
    if [[ -n "$hits" ]]; then
        echo "仍有构造点把 tags 写死成 List.of()（Q-1 的原始形态）："
        printf '%s\n' "$hits"
        bad=1
    fi

    while IFS= read -r hits; do
        [[ -z "$hits" ]] && continue
        case "$hits" in
            *"requirement/RequirementService.java"|*"requirement/RequirementPoolQuery.java"|*"release/ReleaseService.java") ;;
            *)  echo "未登记的 View 构造点（须显式传标签并登记到 L22）：$hits"
                bad=1 ;;
        esac
    done < <(grep -rlE 'new View\(|new RequirementViews\.View\(' "$ROOT/req-service/src/main/java" 2>/dev/null || true)

    if ! grep -q 'tagsOf(entity.getId())' "$svc"; then
        echo "RequirementService.toView 未传 tagsOf(...)：详情/写回响应会退回空标签"
        bad=1
    fi
    if ! grep -q 'requirementTagQuery\.byRequirementIds' "$rel"; then
        echo "ReleaseService 的需求行未查标签（版本详情与需求列表会两副面孔）"
        bad=1
    fi

    return "$bad"
}

# ---- L23 详情页辅助探测必须 silentForbidden（r45）----
# 缺陷类（不是那一个点位）：详情页把「审批实例 / 评估审批 / 审批待办探测」当辅助信息加载，
# 却没在同一次 http 调用上声明 silentForbidden；client.ts 对任何 403 先 navigate('/403')
# 再抛错，于是非审批参与人（dev1/qa1/vendor1）一打开详情就被整页替换。
# 三个判据：
#   (a) getApprovalInstance( / listApprovalMine( 的调用点数 == 带 { silentForbidden: true } 的数量；
#   (b) 页面不得绕过 api 层裸调 http.get/http.post（否则 api 层的声明点被旁路）；
#   (c) 负向自检：同一套计数逻辑喂「含裸调用」的夹具必须判红——否则这条断言只会 grep 字符串。
# 约束：调用点必须写在同一行；纯注释行（// * /*）在计数前被剔除，注释里提到函数名不算调用。
_page_optional_probe_scan() {
    local f="$1" code call silent bad=0
    [[ -f "$f" ]] || { echo "文件不存在: $f"; return 1; }
    code="$(grep -vE '^[[:space:]]*(//|\*|/\*)' "$f" 2>/dev/null || true)"
    call="$(printf '%s\n' "$code" | grep -oE 'getApprovalInstance\(' | wc -l | tr -d ' ' || true)"
    silent="$(printf '%s\n' "$code" | grep -oE 'getApprovalInstance\([^)]*\{[[:space:]]*silentForbidden:[[:space:]]*true' | wc -l | tr -d ' ' || true)"
    if [[ "$call" != "$silent" ]]; then
        echo "getApprovalInstance 裸调用：调用 ${call} 处，带 silentForbidden 仅 ${silent} 处"
        printf '%s\n' "$code" | grep -nE 'getApprovalInstance\(' | sed 's/^/    /'
        bad=1
    fi
    call="$(printf '%s\n' "$code" | grep -oE 'listApprovalMine\(' | wc -l | tr -d ' ' || true)"
    silent="$(printf '%s\n' "$code" | grep -oE 'listApprovalMine\([^)]*\{[[:space:]]*silentForbidden:[[:space:]]*true' | wc -l | tr -d ' ' || true)"
    if [[ "$call" != "$silent" ]]; then
        echo "listApprovalMine 裸调用：调用 ${call} 处，带 silentForbidden 仅 ${silent} 处"
        printf '%s\n' "$code" | grep -nE 'listApprovalMine\(' | sed 's/^/    /'
        bad=1
    fi
    if printf '%s\n' "$code" | grep -qE '(^|[^.[:alnum:]_])http\.(get|post|put|patch|del)(<|\()'; then
        echo "详情页出现裸 http 调用（必须走 api 层，否则 silentForbidden 无法统一声明）："
        printf '%s\n' "$code" | grep -nE '(^|[^.[:alnum:]_])http\.(get|post|put|patch|del)(<|\()' | sed 's/^/    /'
        bad=1
    fi
    return "$bad"
}

detail_optional_probes_are_silent() {
    local view="$ROOT/web/src/views/req/RequirementDetailView.vue"
    local bad=0 tmp
    _page_optional_probe_scan "$view" || bad=1
    tmp="$(mktemp "${TMPDIR:-/tmp}/l23-negative.XXXXXX")" || { echo "无法创建负向夹具"; return 1; }
    printf '%s\n' \
        'const a = await getApprovalInstance(1)' \
        'const b = await listApprovalMine({ page: 1 })' > "$tmp"
    if _page_optional_probe_scan "$tmp" >/dev/null 2>&1; then
        echo "负向自检失败：含裸调用的夹具未被判红（L23 退化成 grep 字符串）"
        bad=1
    fi
    rm -f "$tmp"
    return "$bad"
}

log "静态门禁：脚本语法 / 变量插值 / 单点实现 / 错误提示 / 文档一致性"
run_check "L1 所有脚本 bash -n 语法通过且 source 目标存在" syntax_and_sources_ok
run_check "L2 无 \$VAR 紧跟全角标点（防 set -u 吞变量名）" no_bare_var_before_wide_char
run_check "L3 own_jvm_pids 仅在 lib.sh 定义" defined_once_in_lib own_jvm_pids
run_check "L3 kill_own_jvms 仅在 lib.sh 定义" defined_once_in_lib kill_own_jvms
run_check "L3 chain_ok 仅在 lib.sh 定义" defined_once_in_lib chain_ok
run_check "L4 Nacos v3 配置 URL 仅由 lib.sh 生成" config_url_single_source
run_check "L5 Nacos token secret 可用 NACOS_TOKEN_SECRET 覆盖" token_secret_overridable
run_check "L6 下载失败提示可读（下载失败: + URL，退出码 1）" error_hint_works
run_check "L7 README/ARCHITECTURE 与实测基线一致" docs_match_measured_baseline
run_check "L8 平台路由不覆盖 r1 /api/demo 且网关放行 demo" platform_routes_preserve_demo
run_check "L9 JdbcTemplate 只在 ScopedJdbc（SeedService 白名单）" scoped_jdbc_single_source
run_check "L10 db/migration 只增不改、版本号唯一" migrations_append_only
run_check "L11 deliver 不写 req 侧表（只走 ReqReadModel）" deliver_does_not_write_req_tables
run_check "L12 前端 views 不复制状态中文文案" frontend_has_no_status_literals
run_check "L13 .gitignore 覆盖前端产物与运行态" gitignore_covers_artifacts
run_check "L14 报告取数只经 QualityAggregator（禁止 SUM(pc.result=...)）" report_aggregation_single_source
run_check "L15 分析域取数原语单点（三页共用 useAnalyticsFeed）" analytics_feed_single_source
run_check "L16 体检可重复：密度容差判等 + 自建缺陷自清理" verify_gate_repeatable
run_check "L17 需求动作前端单点真相：403 就地处理 + 无本地二次过滤" requirement_action_frontend_single_source
run_check "L18 路由表把需求/缺陷动作端点交给 bodyAction（动作码从请求体取）" route_table_defers_requirement_actions
run_check "L19 授权判定只有 PermissionService 一个入口（无直连常量矩阵）" no_runtime_matrix_access
run_check "L20 前端不复刻矩阵 + 权限总览只读" readonly_permission_overview
run_check "L21 automation 包边界：不改状态/审批/发布单、不拼隔离列、禁动作码只在拒绝名单、assignOwner 单点、限流只按租户" automation_boundary
run_check "L22 需求视图必带标签：无默认空标签构造器/重载，详情与版本详情都显式查标签" requirement_view_carries_tags
run_check "L23 详情页辅助探测一律 silentForbidden（裸调用计数==带 silent 计数 + 无裸 http + 负向自检必红）" detail_optional_probes_are_silent

if (( FAILED > 0 )); then
    err "lint 失败 ${FAILED}/${TOTAL} 项：按上面的行号修正后重跑 make lint"
    exit 1
fi
ok "lint 全部通过（${TOTAL} 项）"

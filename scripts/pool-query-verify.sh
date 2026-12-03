#!/usr/bin/env bash
# pool-query-verify.sh — r54「需求池组合查询 + 可保存视图」门禁。
#
# 契约：docs/teamflow/DESIGN-POOL-QUERY.md §3（pool_view）、§4（多值/运算符/definition）、
#       §5 R1–R7、§7（演示数据）、§8 S1–S8。
#
# 43 条断言，编号前缀 = 验收段（执行顺序 = 打印顺序）：
#   S1 多值（5）    total 区间、与 SQL COUNT 一致（status/priority）、非法值 400 detail.field、
#                   空串不过滤；
#   S2 运算符（5）  __in 与多值等价、__ne 与正向互补（单值/逗号列表）、__isnull 与 SQL 一致、
#                   status 与 status__ne 按 AND（R5）；
#   S3 视图 CRUD（10）201 回显、列表含新视图、详情回读、PUT 生效、重名 409、
#                   未知键 400 INVALID_VIEW_DEFINITION、非属主 PUT/DELETE 403 NOT_VIEW_OWNER、
#                   普通角色建 SHARED 403、属主 DELETE 204 + 库 0 行；
#   S4 应用视图（5） ?viewId= 与摊平参数 total 相等、逐 id 同序、显式参数覆盖、
#                   不存在 404、分页不改 total；
#   S5 同源（4）     export.csv 行数 == total、X-Export-Total == total、表头 24 列 == 页面列、
#                   ?viewId= 导出行数 == 应用视图 total；
#   S6 隔离（4）     他人 PRIVATE 详情 404、不进列表、同租户 SHARED 可见、跨租户 404；
#   S7 审计与默认（4）四条 POOL_VIEW_* 审计各 1 条、detail 含 viewId/name/scope、
#                   两用户 is_default 各 1、清空默认 200 且库 0；
#   S8 自检（6）     teardown 后按 id/tag 双口径残留 0、§7 演示视图 2 张、
#                   动作 req.action.pool_view_manage 11 角色 ALLOW、计数 93/198/2178/1023+Flyway 32、
#                   负向自检全部能红。
#
# 用法：
#   bash scripts/pool-query-verify.sh                 # 全量（需 make platform-up && make platform-seed && make platform-demo-reset）
#   bash scripts/pool-query-verify.sh --dry-run       # 不联网，只打印 43 条清单
#   bash scripts/pool-query-verify.sh --static-only   # 只跑不需要后端的静态自检（语法/清单/路由/动作/计数口径）
#   NO_NET=1 bash scripts/pool-query-verify.sh        # 同 --dry-run
#
# 约定（与 platform-verify / pool-ops-verify / baseline-verify 一致）：
#   - 脚本自声明清单 PQ_MANIFEST；每条断言必须登记且只执行一次，结尾打印
#     `POOL_QUERY_TOTAL=<清单条数> PASS=<n> FAIL=<n>`，FAIL>0 或清单有漏执行 → 退出码 1；
#   - **不调用 gate_fixture_begin**（它会整租户 demo-reset，与并行后端/并行门禁冲突）：
#     自建 PQ_TAG，夹具只有 pool_view 行 + 审计行，teardown 按登记 id 与 tag 双口径删，
#     并在 teardown 后断言残留 0（S8-1/S8-2）；
#   - 登录只用 gate_login_as（token/tenant 头由 scripts/lib.sh 维护）；
#   - 缺服务 fail-closed：DB 不可达或登录失败 → 所有断言按 FAIL 计入并 exit 2，
#     绝不静默跳过；接口 404/000 逐条 FAIL 并打印「接口未就绪」提示；
#   - 不用 sleep 掩盖未就绪（登录即探活）；不写业务代码、不改其它 scripts/。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=lib.sh
source "${ROOT}/scripts/lib.sh"
# shellcheck source=lib/gate-fixture.sh
source "${ROOT}/scripts/lib/gate-fixture.sh"
# shellcheck source=tests/poolquery/_lib.sh
source "${ROOT}/scripts/tests/poolquery/_lib.sh"
set +e

MODE="full"
case "${1:-}" in
    --dry-run | --offline) MODE="dry" ;;
    --static-only) MODE="static" ;;
    -h | --help)
        sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
        exit 0
        ;;
    "")
        ;;
    *)
        printf '未知参数: %s（可用：--dry-run / --static-only / --help）\n' "$1" >&2
        exit 64
        ;;
esac
if [[ "${NO_NET:-0}" == "1" ]]; then MODE="dry"; fi

PQ_PATH_VIEWS="/api/req/requirements/views"
PQ_DOC="${ROOT}/docs/teamflow/DESIGN-POOL-QUERY.md"

PQ_MANIFEST=(
    "S1-1|status 多值 total 落在 [单值最大, 单值和] 区间且 >0"
    "S1-2|status 多值 total 与 SQL COUNT(status IN ...) 一致"
    "S1-3|priority=P0,P1 多值 total 与 SQL COUNT(priority IN ...) 一致"
    "S1-4|非法枚举 status=BOGUS 返回 400 VALIDATION_FAILED 且 detail.field=status"
    "S1-5|空串 status= 视为不过滤（total == 全量）"
    "S2-1|status__in=POOLED,SCHEDULED 与多值写法逐 id 相同"
    "S2-2|priority__ne=P1 与 priority=P1 互补（和 == 全量且 ne 真排除）"
    "S2-3|priority__ne=P1,P2 与 priority=P1,P2 互补（和 == 全量且 ne 真排除）"
    "S2-4|vendorId__isnull=false/true 互补且 false 侧与 SQL IS NOT NULL 一致"
    "S2-5|status=POOLED,IN_DEV 叠加 status__ne=IN_DEV 按 AND 生效（剩 POOLED）"
    "S3-1|POST 建 PRIVATE 视图 201 且回显 name/scope/definition"
    "S3-2|GET /views 列表含新建视图"
    "S3-3|GET /views/{id} 详情 200 且 definition 回读一致"
    "S3-4|PUT 改名与改定义 200 且 GET 生效"
    "S3-5|同 owner 同名再建 409"
    "S3-6|definition 未知键 400 INVALID_VIEW_DEFINITION"
    "S3-7|非属主 PUT 403 NOT_VIEW_OWNER"
    "S3-8|非属主 DELETE 403 NOT_VIEW_OWNER"
    "S3-9|普通角色建 SHARED 403 SHARED_VIEW_REQUIRES_ADMIN"
    "S3-10|属主 DELETE 204 且库内该视图 0 行"
    "S4-1|?viewId= 与摊平参数 total 相等"
    "S4-2|?viewId= 与摊平参数逐 id 同序"
    "S4-3|显式 status 参数覆盖视图定义（结果 == 纯 status=IN_DEV）"
    "S4-4|不存在的 viewId 返回 404"
    "S4-5|应用视图不改分页口径：size=1 时 total 不变、items=1"
    "S5-1|export.csv 数据行数 == 列表 total（多值 status）"
    "S5-2|X-Export-Total == 列表 total（同源计数）"
    "S5-3|CSV 表头 24 列与页面列一致"
    "S5-4|?viewId= 导出行数 == 应用视图 total"
    "S6-1|他人 PRIVATE 详情 404（业务码）"
    "S6-2|他人 PRIVATE 不出现在列表"
    "S6-3|同租户 SHARED 他人可见"
    "S6-4|跨租户视图 404"
    "S7-1|四条审计 POOL_VIEW_CREATE/UPDATE/DEFAULT/DELETE 各 1 条"
    "S7-2|四条审计 detail 均含 viewId/name/scope（R6）"
    "S7-3|两用户各自 is_default=1 恰 1 条（R4）"
    "S7-4|清空默认 200 且库内 is_default=0"
    "S8-1|teardown 后按 id 残留 0"
    "S8-2|teardown 后按 tag 残留 0"
    "S8-3|§7 演示视图 2 张（我的待评审 / Q4 高风险需求）"
    "S8-4|动作 req.action.pool_view_manage 存在且 11 角色 ALLOW"
    "S8-5|计数口径 93/200/2200/1023/42 + Flyway 32"
    "S8-6|负向自检 ≥2 条且全部能被识别为失败"
)
pq_manifest_parse <<<"$(printf '%s\n' "${PQ_MANIFEST[@]}")"

# ===================== --static-only：不联网，校验脚本与源码口径 =====================
ST_TOTAL=0
ST_PASS=0
ST_FAIL=0
st_ck() {
    local id="$1" ok="$2" actual="$3" fix="$4"
    ST_TOTAL=$((ST_TOTAL + 1))
    if [[ "$ok" == "1" ]]; then
        ST_PASS=$((ST_PASS + 1))
        printf 'PASS  %-4s %s\n' "$id" "$5"
    else
        ST_FAIL=$((ST_FAIL + 1))
        printf 'FAIL  %-4s %s\n' "$id" "$5"
        printf '      期望: %s\n' "$fix"
        printf '      实际: %s\n' "$actual"
    fi
}

static_checks() {
    printf '== 静态自检（--static-only，不联网）==\n'
    local n=0

    if bash -n "${ROOT}/scripts/tests/poolquery/_lib.sh" 2>/dev/null; then n=1; else n=0; fi
    st_ck ST1 "$n" "bash -n 失败" "语法通过" "tests/poolquery/_lib.sh 语法"

    if bash -n "${ROOT}/scripts/pool-query-verify.sh" 2>/dev/null; then n=1; else n=0; fi
    st_ck ST2 "$n" "bash -n 失败" "语法通过" "pool-query-verify.sh 语法"

    local dup seg miss=""
    dup="$(printf '%s\n' "${PQ_MANIFEST[@]}" | cut -d'|' -f1 | sort | uniq -d | paste -sd, -)"
    for seg in S1 S2 S3 S4 S5 S6 S7 S8; do
        local c
        c="$(printf '%s\n' "${PQ_MANIFEST[@]}" | grep -c "^${seg}-" || true)"
        case "$seg" in
            S3) ((c >= 8)) || miss="${miss} ${seg}(${c}<8)" ;;
            *) ((c >= 4)) || miss="${miss} ${seg}(${c}<4)" ;;
        esac
    done
    if [[ "${PQ_TOTAL:-0}" -ge "$PQ_MIN_ASSERTIONS" && -z "$dup" && -z "$miss" ]]; then n=1; else n=0; fi
    st_ck ST3 "$n" "条数=${PQ_TOTAL} 重复=${dup:-无} 不足段=${miss:-无}" \
        "≥${PQ_MIN_ASSERTIONS} 条、编号唯一、S1–S8 每段 ≥4（S3 ≥8）" "清单条数与分段覆盖"

    # 路由口径：views 控制器（源码里出现 requirements/views 的文件）必须声明
    # GET/POST /views、PUT/DELETE /views/{id}，且列表控制器接受 viewId 参数。
    local route_files hits=0 r rc_file
    route_files="$(grep -rl 'requirements/views' "${ROOT}/req-service/src/main/java" 2>/dev/null | paste -sd' ' -)"
    if [[ -n "$route_files" ]]; then
        for r in 'GetMapping\(.*"/views"' 'PostMapping\(.*"/views"' \
            'PutMapping\(.*"/views/\{id\}"' 'DeleteMapping\(.*"/views/\{id\}"'; do
            grep -qE "$r" $route_files 2>/dev/null && hits=$((hits + 1))
        done
    fi
    rc_file="$(grep -rl 'class RequirementController' "${ROOT}/req-service/src/main/java" 2>/dev/null | head -n1)"
    [[ -n "$rc_file" ]] && grep -q 'viewId' "$rc_file" && hits=$((hits + 1))
    [[ "$hits" -ge 5 ]] && n=1 || n=0
    st_ck ST4 "$n" "命中 ${hits}/5（views 源码: ${route_files:-无 requirements/views 路由}）" \
        "views 控制器含 GET/POST /views、PUT/DELETE /views/{id}，RequirementController 含 viewId" "路由口径（§4）"

    # 迁移与动作口径：V31 建 pool_view；动作池里有 pool_view_manage。
    local mig act
    mig="$(ls "${ROOT}/req-service/src/main/resources/db/migration" 2>/dev/null | grep -c 'V31__' || true)"
    act="$(grep -rl 'pool_view_manage' "${ROOT}/req-service" "${ROOT}/platform"* 2>/dev/null | wc -l | tr -d ' ')"
    if [[ "$mig" == "1" && "$act" -ge 1 ]]; then n=1; else n=0; fi
    st_ck ST5 "$n" "V31 迁移=${mig} 动作引用=${act}" \
        "V31__*_pool_view.sql 存在且源码/种子含 pool_view_manage" "迁移与动作口径（§3/§6）"

    # 计数口径：脚本常量与契约文档同一组数（页42 功能码65 动作93 每角色200 授权2200 格1023 Flyway32）。
    local doc_ok=0
    if [[ -f "$PQ_DOC" ]] \
        && grep -q 'pool_view_manage' "$PQ_DOC" \
        && grep -q '1012' "$PQ_DOC" \
        && grep -q '2167' "$PQ_DOC" \
        && grep -q '197' "$PQ_DOC" \
        && grep -q '92' "$PQ_DOC"; then doc_ok=1; fi
    if [[ "$doc_ok" == "1" \
        && "$PQ_EXPECT_ACTIONS" == "92" && "$PQ_EXPECT_PER_ROLE" == "197" \
        && "$PQ_EXPECT_GRANTS" == "2167" && "$PQ_EXPECT_ACTION_CELLS" == "1012" \
        && "$PQ_EXPECT_FLYWAY" == "31" && "$PQ_EXPECT_PAGES" == "41" \
        && "$PQ_EXPECT_FUNCTIONS" == "64" ]]; then n=1; else n=0; fi
    st_ck ST6 "$n" "文档对齐=${doc_ok} 常量=${PQ_EXPECT_ACTIONS}/${PQ_EXPECT_PER_ROLE}/${PQ_EXPECT_GRANTS}/${PQ_EXPECT_ACTION_CELLS}/${PQ_EXPECT_FLYWAY}" \
        "常量与 DESIGN-POOL-QUERY.md §6 一致" "计数口径（§6）"

    # 导出表头口径：RequirementExport 的 24 列 == PQ_CSV_HEADER（S5-3 的静态版）。
    local src_hdr="" exp
    src_hdr="$(sed -n '/public void writeHeader(PrintWriter out, List<CustomFieldViews.DefView>/,/out.println/p' \
        "${ROOT}/req-service/src/main/java/com/example/req/requirement/RequirementExport.java" 2>/dev/null \
        | grep -o '"[^"]*"' | tr -d '"' | tr -d '\n')"
    exp="$PQ_CSV_HEADER"
    if [[ -n "$src_hdr" && "$src_hdr" == "$exp" ]]; then n=1; else n=0; fi
    st_ck ST7 "$n" "源码表头=${src_hdr:-<未找到>}" "24 列与 PQ_CSV_HEADER 完全一致" "导出表头口径（R1）"

    # 约束口径：不引入 py 交付物、不用提权命令、不 sleep 掩盖未就绪。
    local py_word='py'"thon" su_word='su'"do" bad=0
    grep -q "$py_word" "${ROOT}/scripts/pool-query-verify.sh" "${ROOT}/scripts/tests/poolquery/_lib.sh" 2>/dev/null && bad=$((bad + 1))
    grep -q "${su_word} " "${ROOT}/scripts/pool-query-verify.sh" "${ROOT}/scripts/tests/poolquery/_lib.sh" 2>/dev/null && bad=$((bad + 1))
    grep -qE '^[[:space:]]*sleep ' "${ROOT}/scripts/pool-query-verify.sh" 2>/dev/null && bad=$((bad + 1))
    [[ "$bad" == "0" ]] && n=1 || n=0
    st_ck ST8 "$n" "违规项=${bad}" "无 py 脚本、无提权命令、无裸 sleep" "约束口径"

    pq_self_test >/dev/null 2>&1 && n=1 || n=0
    st_ck ST9 "$n" "DETECTED=${PQ_SELFTEST_DETECTED:-?}/${PQ_SELFTEST_TOTAL:-?}" \
        "全部负向用例都能被原语识别为失败" "负向自检（S8-6 的静态版）"

    local trap_ok=0
    grep -q 'trap on_exit EXIT INT TERM' "${ROOT}/scripts/pool-query-verify.sh" \
        && grep -q 'pq_residual_by_id' "${ROOT}/scripts/pool-query-verify.sh" \
        && grep -q 'pq_residual_by_tag' "${ROOT}/scripts/pool-query-verify.sh" \
        && trap_ok=1
    [[ "$trap_ok" == "1" ]] && n=1 || n=0
    st_ck ST10 "$n" "trap/双口径=${trap_ok}" "EXIT trap + 双口径残留函数被调用" "teardown 口径（S8-1/S8-2 的静态版）"

    printf 'POOL_QUERY_STATIC_TOTAL=%d PASS=%d FAIL=%d\n' "$ST_TOTAL" "$ST_PASS" "$ST_FAIL"
    (( ST_FAIL == 0 )) && return 0
    return 1
}

if [[ "$MODE" == "dry" ]]; then
    pq_dry_run
    exit 0
fi
if [[ "$MODE" == "static" ]]; then
    if static_checks; then exit 0; else exit 1; fi
fi

# ===================== 全量：前置 / 夹具 / 断言 =====================
PQ_PASS=0
PQ_FAIL=0
PQ_SEEN=" "
PQ_TAG="PQGATE$(date +%m%d%H%M%S)$$"
PQ_REG_FILE="$(mktemp "${TMPDIR:-/tmp}/pq-reg.XXXXXX")"
: >"$PQ_REG_FILE"
PQ_TEARDOWN_DONE=0
TMP_CSV="$(mktemp "${TMPDIR:-/tmp}/pq-csv.XXXXXX")"
TMP_HDR="$(mktemp "${TMPDIR:-/tmp}/pq-hdr.XXXXXX")"

on_exit() {
    local rc=$?
    trap - EXIT INT TERM
    pq_teardown
    rm -f "$PQ_REG_FILE" "$TMP_CSV" "$TMP_HDR" 2>/dev/null
    exit "$rc"
}
trap on_exit EXIT INT TERM

printf '== r54 需求池组合查询 + 可保存视图门禁 ==\n'
printf '   网关 %s / 租户 %s / tag %s\n' "$GATEWAY_URL" "$PQ_TENANT_CODE" "$PQ_TAG"

db_up || pq_abort "MySQL 不可达（db_up 失败）"
pq_table_has sys_user || pq_abort "库表 sys_user 缺失（platform-seed 未执行？）"
printf '   DB ok；pool_view 表：%s\n' "$(pq_table_has "$PQ_VIEW_TABLE" && echo 存在 || echo 缺失-后端未落地)"

pq_login "$PQ_USER_ADMIN" || pq_abort "管理员登录失败（网关 ${GATEWAY_URL} 不可达或服务未起）"
TID="${API_TENANT:-1}"
PM_ID="$(pq_user_id "$PQ_USER_OWNER")"
ADMIN_ID="$(pq_user_id "$PQ_USER_ADMIN")"
[[ -n "$PM_ID" && -n "$ADMIN_ID" ]] || pq_abort "演示用户缺失（pm=${PM_ID:-?} admin=${ADMIN_ID:-?}）"

# ---------- S1 多值 ----------
printf '\n-- S1 多值（§4.1）--\n'
pq_get "/api/req/requirements?page=1&size=200"
B_ALL="$HTTP_BODY"
T_ALL="$(pq_total "$B_ALL")"

pq_get "/api/req/requirements?page=1&size=200&status=POOLED"
T_POOLED="$(pq_total "$HTTP_BODY")"
pq_get "/api/req/requirements?page=1&size=200&status=SCHEDULED"
T_SCHEDULED="$(pq_total "$HTTP_BODY")"
pq_get "/api/req/requirements?page=1&size=200&status=${PQ_MULTI_STATUS}"
B_MULTI="$HTTP_BODY"
T_MULTI="$(pq_total "$B_MULTI")"

lo=$(( T_POOLED > T_SCHEDULED ? T_POOLED : T_SCHEDULED ))
hi=$(( T_POOLED + T_SCHEDULED ))
if (( T_MULTI > 0 && T_MULTI >= lo && T_MULTI <= hi )); then n=1; else n=0; fi
pq_ck S1-1 "$n" "multi=${T_MULTI} POOLED=${T_POOLED} SCHEDULED=${T_SCHEDULED} 全量=${T_ALL}" \
    "multi ∈ [${lo}, ${hi}] 且 >0"

sql_multi="$(pq_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${TID} AND status IN (${PQ_MULTI_STATUS_SQL})")"
[[ "$sql_multi" == "$T_MULTI" ]] && n=1 || n=0
pq_ck S1-2 "$n" "API total=${T_MULTI} SQL=${sql_multi}" "两者相等"

pq_get "/api/req/requirements?page=1&size=200&priority=P0,P1"
T_P01="$(pq_total "$HTTP_BODY")"
sql_p01="$(pq_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${TID} AND priority IN ('P0','P1')")"
[[ "$sql_p01" == "$T_P01" ]] && n=1 || n=0
pq_ck S1-3 "$n" "API total=${T_P01} SQL=${sql_p01}" "两者相等"

pq_get "/api/req/requirements?page=1&size=20&status=BOGUS"
c_bad="$(pq_code "$HTTP_BODY")"
f_bad="$(pq_field "$HTTP_BODY")"
if [[ "$HTTP_CODE" == "400" && "$c_bad" == "VALIDATION_FAILED" && "$f_bad" == "status" ]]; then n=1; else n=0; fi
pq_ck S1-4 "$n" "HTTP ${HTTP_CODE} code=${c_bad:-<空>} detail.field=${f_bad:-<空>}" \
    "400 + code=VALIDATION_FAILED + detail.field=status"

pq_get "/api/req/requirements?page=1&size=200&status="
T_EMPTY="$(pq_total "$HTTP_BODY")"
[[ "$T_EMPTY" == "$T_ALL" ]] && n=1 || n=0
pq_ck S1-5 "$n" "total=${T_EMPTY} 全量=${T_ALL}" "两者相等（空串不过滤）"

# ---------- S2 运算符 ----------
printf '\n-- S2 运算符 __in / __ne / __isnull（§4.1）--\n'
pq_get "/api/req/requirements?page=1&size=200&status__in=${PQ_MULTI_STATUS}"
B_IN="$HTTP_BODY"
if [[ "$(pq_total "$B_IN")" == "$T_MULTI" && "$(pq_ids "$B_IN")" == "$(pq_ids "$B_MULTI")" ]]; then n=1; else n=0; fi
pq_ck S2-1 "$n" "in_total=$(pq_total "$B_IN") multi_total=${T_MULTI}" "total 与逐 id 均相同"

# 用「演示数据里真实存在」的 P1/P2 作 __ne 样本：若后端忽略 __ne，total 会等于全量，
# 互补式必然不成立（P0 在演示数据里 0 条，拿 P0 会把「忽略参数」误判成通过）。
pq_get "/api/req/requirements?page=1&size=200&priority__ne=P1"
T_NE1="$(pq_total "$HTTP_BODY")"
pq_get "/api/req/requirements?page=1&size=200&priority=P1"
T_P1="$(pq_total "$HTTP_BODY")"
if [[ $(( T_NE1 + T_P1 )) -eq "$T_ALL" && "$T_NE1" -lt "$T_ALL" ]]; then n=1; else n=0; fi
pq_ck S2-2 "$n" "ne(P1)=${T_NE1} P1=${T_P1} 和=$(( T_NE1 + T_P1 )) 全量=${T_ALL}" \
    "两者之和 == 全量，且 ne 真的排除了 P1（ne < 全量）"

pq_get "/api/req/requirements?page=1&size=200&priority__ne=P1,P2"
T_NE12="$(pq_total "$HTTP_BODY")"
pq_get "/api/req/requirements?page=1&size=200&priority=P1,P2"
T_P12="$(pq_total "$HTTP_BODY")"
if [[ $(( T_NE12 + T_P12 )) -eq "$T_ALL" && "$T_NE12" -lt "$T_ALL" ]]; then n=1; else n=0; fi
pq_ck S2-3 "$n" "ne(P1,P2)=${T_NE12} P1,P2=${T_P12} 和=$(( T_NE12 + T_P12 )) 全量=${T_ALL}" \
    "两者之和 == 全量，且 ne 真的排除了两项（ne < 全量）"

pq_get "/api/req/requirements?page=1&size=200&vendorId__isnull=false"
T_VN="$(pq_total "$HTTP_BODY")"
pq_get "/api/req/requirements?page=1&size=200&vendorId__isnull=true"
T_VY="$(pq_total "$HTTP_BODY")"
sql_vn="$(pq_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${TID} AND assignee_vendor_id IS NOT NULL")"
if [[ $(( T_VN + T_VY )) -eq "$T_ALL" && "$T_VN" == "$sql_vn" ]]; then n=1; else n=0; fi
pq_ck S2-4 "$n" "isnull=false=${T_VN} (SQL ${sql_vn}) isnull=true=${T_VY} 全量=${T_ALL}" \
    "false 与 SQL 一致且 true+false == 全量"

pq_get "/api/req/requirements?page=1&size=200&status=POOLED,IN_DEV&status__ne=IN_DEV"
T_AND="$(pq_total "$HTTP_BODY")"
pq_get "/api/req/requirements?page=1&size=200&status=POOLED"
T_P2="$(pq_total "$HTTP_BODY")"
[[ "$T_AND" == "$T_P2" ]] && n=1 || n=0
pq_ck S2-5 "$n" "AND 结果=${T_AND} 纯 POOLED=${T_P2}" "相等（__ne 不被正向参数吞掉）"

# ---------- S3 视图 CRUD ----------
printf '\n-- S3 视图 CRUD 与权限（§4 / R3）--\n'
DEF_MAIN='{"version":1,"filters":{"status":["POOLED","IN_DEV"],"priority":["P1","P2"]},"sort":{"by":"updatedAt","desc":true},"columns":["code","title","status"]}'
VIEW_NAME="私有-${PQ_TAG}"

pq_login "$PQ_USER_OWNER" || printf '  ↳ pm 登录失败，S3 后续将逐条 FAIL\n'
V_MAIN_ID=""
pq_post "$PQ_PATH_VIEWS" "{\"name\":\"${VIEW_NAME}\",\"scope\":\"PRIVATE\",\"definition\":${DEF_MAIN}}"
V_MAIN_ID="$(pq_view "$HTTP_BODY" '.id')"
[[ "$V_MAIN_ID" == "null" ]] && V_MAIN_ID=""
[[ -n "$V_MAIN_ID" ]] && pq_register "$PQ_VIEW_TABLE" "$V_MAIN_ID"
if [[ "$HTTP_CODE" == "201" && -n "$V_MAIN_ID" ]] \
    && [[ "$(pq_view "$HTTP_BODY" '.name')" == "$VIEW_NAME" ]] \
    && [[ "$(pq_view "$HTTP_BODY" '.scope')" == "PRIVATE" ]] \
    && [[ "$(pq_view "$HTTP_BODY" '.definition.version')" == "1" ]]; then n=1; else n=0; fi
pq_ck S3-1 "$n" "HTTP ${HTTP_CODE} id=${V_MAIN_ID:-<无>} name=$(pq_view "$HTTP_BODY" '.name')" \
    "201 + 回显 name/scope/definition"

if [[ -n "$V_MAIN_ID" ]]; then
    pq_get "$PQ_PATH_VIEWS"
    B_LIST="$HTTP_BODY"
    pq_contains ",$(pq_ids "$B_LIST")," ",${V_MAIN_ID}," && n=1 || n=0
    pq_ck S3-2 "$n" "列表 ids 长度=$(pq_len "$B_LIST")，找 ${V_MAIN_ID}" "列表含新建视图 id"
else
    pq_ck S3-2 0 "S3-1 未拿到 viewId（POST ${PQ_PATH_VIEWS} HTTP ${HTTP_CODE}）" "先能建视图"
fi

if [[ -n "$V_MAIN_ID" ]]; then
    pq_get "$PQ_PATH_VIEWS/${V_MAIN_ID}"
    B_DETAIL="$HTTP_BODY"
    def_status="$(pq_view "$B_DETAIL" '[.definition.filters.status[]] | join(",")')"
    if [[ "$HTTP_CODE" == "200" && "$(pq_view "$B_DETAIL" '.name')" == "$VIEW_NAME" && "$def_status" == "POOLED,IN_DEV" ]]; then n=1; else n=0; fi
    pq_ck S3-3 "$n" "HTTP ${HTTP_CODE} name=$(pq_view "$B_DETAIL" '.name') status=${def_status}" \
        "200 + name 一致 + definition.filters.status=[POOLED,IN_DEV]"
else
    pq_ck S3-3 0 "无 viewId" "先能建视图"
fi

VIEW_NAME2="私有改-${PQ_TAG}"
DEF_UPD='{"version":1,"filters":{"status":["POOLED","IN_DEV"],"priority":["P1","P2","P3"]},"sort":{"by":"updatedAt","desc":true},"columns":["code","title"]}'
if [[ -n "$V_MAIN_ID" ]]; then
    pq_put "$PQ_PATH_VIEWS/${V_MAIN_ID}" "{\"name\":\"${VIEW_NAME2}\",\"definition\":${DEF_UPD}}"
    c_put="$HTTP_CODE"
    pq_get "$PQ_PATH_VIEWS/${V_MAIN_ID}"
    got_name="$(pq_view "$HTTP_BODY" '.name')"
    got_pri="$(pq_view "$HTTP_BODY" '[.definition.filters.priority[]] | join(",")')"
    if [[ "$c_put" == "200" && "$got_name" == "$VIEW_NAME2" && "$got_pri" == "P1,P2,P3" ]]; then n=1; else n=0; fi
    pq_ck S3-4 "$n" "PUT HTTP ${c_put}；回读 name=${got_name} priority=${got_pri}" \
        "200 + 回读 name/definition 均已更新"
else
    pq_ck S3-4 0 "无 viewId" "先能建视图"
fi

pq_post "$PQ_PATH_VIEWS" "{\"name\":\"${VIEW_NAME2}\",\"scope\":\"PRIVATE\",\"definition\":${DEF_MAIN}}"
[[ "$HTTP_CODE" == "409" ]] && n=1 || n=0
pq_ck S3-5 "$n" "HTTP ${HTTP_CODE} code=$(pq_code "$HTTP_BODY")" "409（uk_pool_view_name 冲突）"

pq_post "$PQ_PATH_VIEWS" "{\"name\":\"非法-${PQ_TAG}\",\"scope\":\"PRIVATE\",\"definition\":{\"version\":1,\"filters\":{\"bogus\":[\"x\"]}}}"
[[ "$HTTP_CODE" == "400" && "$(pq_code "$HTTP_BODY")" == "INVALID_VIEW_DEFINITION" ]] && n=1 || n=0
pq_ck S3-6 "$n" "HTTP ${HTTP_CODE} code=$(pq_code "$HTTP_BODY")" "400 + INVALID_VIEW_DEFINITION（未知键拒绝）"

# R2/R3 分界：他人 PRIVATE 一律 404（隐藏存在性，见 S6-1）；共享视图非属主才是 403 NOT_VIEW_OWNER。
pq_login "$PQ_USER_ADMIN" || true
V_SHARED_TMP=""
pq_post "$PQ_PATH_VIEWS" "{\"name\":\"共享属主-${PQ_TAG}\",\"scope\":\"SHARED\",\"definition\":${DEF_MAIN}}"
V_SHARED_TMP="$(pq_view "$HTTP_BODY" '.id')"
[[ "$V_SHARED_TMP" == "null" ]] && V_SHARED_TMP=""
[[ -n "$V_SHARED_TMP" ]] && pq_register "$PQ_VIEW_TABLE" "$V_SHARED_TMP"
pq_login "$PQ_USER_OTHER" || true
if [[ -n "$V_SHARED_TMP" ]]; then
    pq_put "$PQ_PATH_VIEWS/${V_SHARED_TMP}" "{\"name\":\"劫持-${PQ_TAG}\"}"
    [[ "$HTTP_CODE" == "403" && "$(pq_code "$HTTP_BODY")" == "NOT_VIEW_OWNER" ]] && n=1 || n=0
    pq_ck S3-7 "$n" "HTTP ${HTTP_CODE} code=$(pq_code "$HTTP_BODY")" "403 + NOT_VIEW_OWNER（共享视图非属主）"
    pq_delete "$PQ_PATH_VIEWS/${V_SHARED_TMP}"
    [[ "$HTTP_CODE" == "403" && "$(pq_code "$HTTP_BODY")" == "NOT_VIEW_OWNER" ]] && n=1 || n=0
    pq_ck S3-8 "$n" "HTTP ${HTTP_CODE} code=$(pq_code "$HTTP_BODY")" "403 + NOT_VIEW_OWNER（共享视图非属主）"
    pq_login "$PQ_USER_ADMIN" || true
    pq_delete "$PQ_PATH_VIEWS/${V_SHARED_TMP}"
    pq_forget "$V_SHARED_TMP"
else
    pq_ck S3-7 0 "共享视图创建失败（HTTP ${HTTP_CODE}）" "先能建视图"
    pq_ck S3-8 0 "共享视图创建失败（HTTP ${HTTP_CODE}）" "先能建视图"
fi

pq_login "$PQ_USER_OWNER" || true
pq_post "$PQ_PATH_VIEWS" "{\"name\":\"共享越权-${PQ_TAG}\",\"scope\":\"SHARED\",\"definition\":${DEF_MAIN}}"
[[ "$HTTP_CODE" == "403" && "$(pq_code "$HTTP_BODY")" == "SHARED_VIEW_REQUIRES_ADMIN" ]] && n=1 || n=0
pq_ck S3-9 "$n" "HTTP ${HTTP_CODE} code=$(pq_code "$HTTP_BODY")" "403 + SHARED_VIEW_REQUIRES_ADMIN"

pq_post "$PQ_PATH_VIEWS" "{\"name\":\"删除-${PQ_TAG}\",\"scope\":\"PRIVATE\",\"definition\":${DEF_MAIN}}"
V_DEL_ID="$(pq_view "$HTTP_BODY" '.id')"
[[ "$V_DEL_ID" == "null" ]] && V_DEL_ID=""
[[ -n "$V_DEL_ID" ]] && pq_register "$PQ_VIEW_TABLE" "$V_DEL_ID"
del_c="$HTTP_CODE"
if [[ -n "$V_DEL_ID" ]]; then
    pq_delete "$PQ_PATH_VIEWS/${V_DEL_ID}"
    del_c="$HTTP_CODE"
    left="$(pq_sql_num "SELECT COUNT(*) FROM ${PQ_VIEW_TABLE} WHERE id=${V_DEL_ID}")"
    if [[ "$del_c" == "204" && "$left" == "0" ]]; then n=1; else n=0; fi
    pq_ck S3-10 "$n" "DELETE HTTP ${del_c} 库内剩余=${left}" "204 且库内 0 行"
else
    pq_ck S3-10 0 "创建待删视图失败（HTTP ${del_c}）" "204 且库内 0 行"
fi

# ---------- S4 应用视图 ----------
printf '\n-- S4 应用视图与摊平参数同源（§4 / R1）--\n'
pq_login "$PQ_USER_OWNER" || true
FLAT_Q="page=1&size=200&status=POOLED,IN_DEV&priority=P1,P2,P3"
pq_get "/api/req/requirements?${FLAT_Q}"
B_FLAT="$HTTP_BODY"
T_FLAT="$(pq_total "$B_FLAT")"
IDS_FLAT="$(pq_ids "$B_FLAT")"

if [[ -n "$V_MAIN_ID" ]]; then
    pq_get "/api/req/requirements?page=1&size=200&viewId=${V_MAIN_ID}"
    B_VQ="$HTTP_BODY"
    T_VQ="$(pq_total "$B_VQ")"
    IDS_VQ="$(pq_ids "$B_VQ")"
    [[ "$T_VQ" == "$T_FLAT" ]] && n=1 || n=0
    pq_ck S4-1 "$n" "viewId total=${T_VQ} 摊平 total=${T_FLAT}" "两者相等"
    [[ "$IDS_VQ" == "$IDS_FLAT" ]] && n=1 || n=0
    pq_ck S4-2 "$n" "viewId ids=[${IDS_VQ:0:80}] 摊平=[${IDS_FLAT:0:80}]" "逐 id 同序完全相同"
else
    pq_ck S4-1 0 "无 viewId（S3-1 失败）" "先能建视图"
    pq_ck S4-2 0 "无 viewId（S3-1 失败）" "先能建视图"
fi

pq_get "/api/req/requirements?page=1&size=200&status=IN_DEV"
B_INDEV="$HTTP_BODY"
T_INDEV="$(pq_total "$B_INDEV")"
if [[ -n "$V_MAIN_ID" ]]; then
    pq_get "/api/req/requirements?page=1&size=200&viewId=${V_MAIN_ID}&status=IN_DEV"
    T_OVR="$(pq_total "$HTTP_BODY")"
    [[ "$T_OVR" == "$T_INDEV" && "$(pq_ids "$HTTP_BODY")" == "$(pq_ids "$B_INDEV")" ]] && n=1 || n=0
    pq_ck S4-3 "$n" "覆盖后 total=${T_OVR} 纯 status=IN_DEV total=${T_INDEV}" "两者相同（显式参数覆盖定义）"
else
    pq_ck S4-3 0 "无 viewId" "先能建视图"
fi

pq_get "/api/req/requirements?page=1&size=20&viewId=999999999"
[[ "$HTTP_CODE" == "404" ]] && n=1 || n=0
pq_ck S4-4 "$n" "HTTP ${HTTP_CODE} code=$(pq_code "$HTTP_BODY")" "404"

if [[ -n "$V_MAIN_ID" ]]; then
    pq_get "/api/req/requirements?page=1&size=1&viewId=${V_MAIN_ID}"
    T_SZ="$(pq_total "$HTTP_BODY")"
    L_SZ="$(pq_len "$HTTP_BODY")"
    [[ "$T_SZ" == "$T_FLAT" && "$L_SZ" == "1" ]] && n=1 || n=0
    pq_ck S4-5 "$n" "size=1 total=${T_SZ} items=${L_SZ}（viewId total=${T_FLAT}）" "total 不变且 items=1"
else
    pq_ck S4-5 0 "无 viewId" "先能建视图"
fi

# ---------- S5 同源导出 ----------
printf '\n-- S5 导出同源（R1）--\n'
pq_login "$PQ_USER_ADMIN" || true
pq_export_csv "status=${PQ_MULTI_STATUS}" "$TMP_CSV" "$TMP_HDR"
rows="$(pq_csv_rows "$TMP_CSV")"
[[ "$PQ_CSV_CODE" == "200" && "$rows" == "$T_MULTI" ]] && n=1 || n=0
pq_ck S5-1 "$n" "HTTP ${PQ_CSV_CODE} 数据行=${rows} total=${T_MULTI}（CT=${PQ_CSV_CT}）" "行数 == total"

[[ "$PQ_CSV_TOTAL" == "$T_MULTI" ]] && n=1 || n=0
pq_ck S5-2 "$n" "X-Export-Total=${PQ_CSV_TOTAL} total=${T_MULTI}" "两者相等"

hdr_diff="$(pq_csv_header_diff "$TMP_CSV" "$PQ_CSV_HEADER")"
hdr_n="$(pq_csv_ncols "$(pq_csv_header_line "$TMP_CSV")")"
if [[ -z "$hdr_diff" && "$hdr_n" -ge 24 ]]; then n=1; else n=0; fi
pq_ck S5-3 "$n" "列数=${hdr_n} 差异=${hdr_diff:-无}" "24 列与 PQ_CSV_HEADER 完全一致"

if [[ -n "$V_MAIN_ID" ]]; then
    pq_login "$PQ_USER_OWNER" || true
    pq_export_csv "viewId=${V_MAIN_ID}" "$TMP_CSV" "$TMP_HDR"
    rows_v="$(pq_csv_rows "$TMP_CSV")"
    [[ "$PQ_CSV_CODE" == "200" && "$rows_v" == "$T_FLAT" ]] && n=1 || n=0
    pq_ck S5-4 "$n" "HTTP ${PQ_CSV_CODE} 导出行=${rows_v} 应用视图 total=${T_FLAT}" "行数 == 应用视图 total"
else
    pq_ck S5-4 0 "无 viewId" "先能建视图"
fi

# ---------- S6 隔离 ----------
printf '\n-- S6 隔离（R2）--\n'
pq_login "$PQ_USER_OTHER" || true
if [[ -n "$V_MAIN_ID" ]]; then
    pq_get "$PQ_PATH_VIEWS/${V_MAIN_ID}"
    ok404=0
    pq_biz_404 "$HTTP_CODE" "$HTTP_BODY" && ok404=1
    pq_ck S6-1 "$ok404" "HTTP ${HTTP_CODE} code=$(pq_code "$HTTP_BODY")（无 code 视为路由未落地）" \
        "404 + 业务错误码（他人 PRIVATE 不可见）"
    pq_get "$PQ_PATH_VIEWS"
    if pq_contains ",$(pq_ids "$HTTP_BODY")," ",${V_MAIN_ID},"; then n=0; else n=1; fi
    pq_ck S6-2 "$n" "他人列表 ids=$(pq_ids "$HTTP_BODY")" "不含 ${V_MAIN_ID}"
else
    pq_ck S6-1 0 "无 viewId" "404 + 业务码"
    pq_ck S6-2 0 "无 viewId" "列表不含他人 PRIVATE"
fi

pq_login "$PQ_USER_ADMIN" || true
V_SHARED_ID=""
pq_post "$PQ_PATH_VIEWS" "{\"name\":\"共享-${PQ_TAG}\",\"scope\":\"SHARED\",\"definition\":${DEF_MAIN}}"
V_SHARED_ID="$(pq_view "$HTTP_BODY" '.id')"
[[ "$V_SHARED_ID" == "null" ]] && V_SHARED_ID=""
[[ -n "$V_SHARED_ID" ]] && pq_register "$PQ_VIEW_TABLE" "$V_SHARED_ID"
pq_login "$PQ_USER_OWNER" || true
if [[ -n "$V_SHARED_ID" ]]; then
    pq_get "$PQ_PATH_VIEWS/${V_SHARED_ID}"
    if [[ "$HTTP_CODE" == "200" && "$(pq_view "$HTTP_BODY" '.scope')" == "SHARED" ]]; then n=1; else n=0; fi
    pq_ck S6-3 "$n" "HTTP ${HTTP_CODE} scope=$(pq_view "$HTTP_BODY" '.scope')" "200 + scope=SHARED"
else
    pq_ck S6-3 0 "SHARED 视图创建失败（HTTP ${HTTP_CODE}）" "200 + scope=SHARED"
fi

XT_TENANT="$(pq_sql_num "SELECT id FROM sys_tenant WHERE id <> ${TID} ORDER BY id LIMIT 1")"
V_XT_ID=""
if [[ "$XT_TENANT" != "-1" ]] && [[ "$XT_TENANT" != "$TID" ]] && pq_table_has "$PQ_VIEW_TABLE"; then
    V_XT_ID="$(pq_sql "INSERT INTO ${PQ_VIEW_TABLE} (tenant_id,owner_id,name,scope,definition,is_default,created_at,updated_at,version)
        VALUES (${XT_TENANT},1,'跨租户-${PQ_TAG}','PRIVATE','{\"version\":1,\"filters\":{\"status\":[\"POOLED\"]}}',0,NOW(3),NOW(3),0);
        SELECT LAST_INSERT_ID();" | tail -n1)"
    [[ "${V_XT_ID:-}" =~ ^[0-9]+$ ]] || V_XT_ID=""
    [[ -n "$V_XT_ID" ]] && pq_register "$PQ_VIEW_TABLE" "$V_XT_ID"
fi
if [[ -n "$V_XT_ID" ]]; then
    pq_login "$PQ_USER_ADMIN" || true
    pq_get "$PQ_PATH_VIEWS/${V_XT_ID}"
    ok404=0
    [[ "$HTTP_CODE" == "404" ]] && ok404=1
    pq_ck S6-4 "$ok404" "HTTP ${HTTP_CODE} 跨租户 tenant=${XT_TENANT} id=${V_XT_ID}" "404（跨租户不可见）"
else
    pq_ck S6-4 0 "跨租户夹具未插入（pool_view 表缺失或 sys_tenant 无第二租户）" "404"
fi

# ---------- S7 审计与默认 ----------
printf '\n-- S7 审计与默认（R4 / R6）--\n'
pq_login "$PQ_USER_OWNER" || true
V_AUDIT_ID=""
pq_post "$PQ_PATH_VIEWS" "{\"name\":\"审计-${PQ_TAG}\",\"scope\":\"PRIVATE\",\"definition\":${DEF_MAIN}}"
V_AUDIT_ID="$(pq_view "$HTTP_BODY" '.id')"
[[ "$V_AUDIT_ID" == "null" ]] && V_AUDIT_ID=""
[[ -n "$V_AUDIT_ID" ]] && pq_register "$PQ_VIEW_TABLE" "$V_AUDIT_ID"
if [[ -n "$V_AUDIT_ID" ]]; then
    pq_put "$PQ_PATH_VIEWS/${V_AUDIT_ID}" "{\"name\":\"审计改-${PQ_TAG}\"}"
    pq_put "$PQ_PATH_VIEWS/${V_AUDIT_ID}" '{"isDefault":true}'
    pq_delete "$PQ_PATH_VIEWS/${V_AUDIT_ID}"
fi

v_audit="${V_AUDIT_ID:-0}"
c_create="$(pq_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${TID} AND action='POOL_VIEW_CREATE' AND biz_id=${v_audit}")"
c_update="$(pq_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${TID} AND action='POOL_VIEW_UPDATE' AND biz_id=${v_audit}")"
c_default="$(pq_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${TID} AND action='POOL_VIEW_DEFAULT' AND biz_id=${v_audit}")"
c_delete="$(pq_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${TID} AND action='POOL_VIEW_DELETE' AND biz_id=${v_audit}")"
if [[ -n "${V_AUDIT_ID:-}" && "$c_create" == "1" && "$c_update" == "1" && "$c_default" == "1" && "$c_delete" == "1" ]]; then n=1; else n=0; fi
pq_ck S7-1 "$n" "CREATE=${c_create} UPDATE=${c_update} DEFAULT=${c_default} DELETE=${c_delete}（biz_id=${v_audit}）" \
    "四类各 1 条"

d_full="$(pq_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${TID} AND action LIKE 'POOL_VIEW_%' AND biz_id=${v_audit}
    AND JSON_EXTRACT(detail_json,'\$.viewId') IS NOT NULL
    AND JSON_EXTRACT(detail_json,'\$.name') IS NOT NULL
    AND JSON_EXTRACT(detail_json,'\$.scope') IS NOT NULL")"
[[ "$d_full" == "4" ]] && n=1 || n=0
pq_ck S7-2 "$n" "含三键的审计行=${d_full}/4" "四条 detail 都含 viewId/name/scope"

if [[ -n "$V_MAIN_ID" ]]; then
    pq_put "$PQ_PATH_VIEWS/${V_MAIN_ID}" '{"isDefault":true}'
    c_def_main="$HTTP_CODE"
else
    c_def_main="无 viewId"
fi
pq_login "$PQ_USER_ADMIN" || true
V_ADMIN_PRIV_ID=""
pq_post "$PQ_PATH_VIEWS" "{\"name\":\"管理员默认-${PQ_TAG}\",\"scope\":\"PRIVATE\",\"definition\":${DEF_MAIN}}"
V_ADMIN_PRIV_ID="$(pq_view "$HTTP_BODY" '.id')"
[[ "$V_ADMIN_PRIV_ID" == "null" ]] && V_ADMIN_PRIV_ID=""
[[ -n "$V_ADMIN_PRIV_ID" ]] && pq_register "$PQ_VIEW_TABLE" "$V_ADMIN_PRIV_ID"
if [[ -n "$V_ADMIN_PRIV_ID" ]]; then
    pq_put "$PQ_PATH_VIEWS/${V_ADMIN_PRIV_ID}" '{"isDefault":true}'
fi
def_pm="$(pq_sql_num "SELECT COUNT(*) FROM ${PQ_VIEW_TABLE} WHERE tenant_id=${TID} AND owner_id=${PM_ID} AND is_default=1")"
def_admin="$(pq_sql_num "SELECT COUNT(*) FROM ${PQ_VIEW_TABLE} WHERE tenant_id=${TID} AND owner_id=${ADMIN_ID} AND is_default=1")"
if [[ "$def_pm" == "1" && "$def_admin" == "1" ]]; then n=1; else n=0; fi
pq_ck S7-3 "$n" "pm 默认=${def_pm} admin 默认=${def_admin}（pm PUT HTTP ${c_def_main}，admin PUT 后）" \
    "两用户各自恰 1 条 is_default=1"

pq_login "$PQ_USER_OWNER" || true
if [[ -n "$V_MAIN_ID" ]]; then
    pq_put "$PQ_PATH_VIEWS/${V_MAIN_ID}" '{"isDefault":false}'
    c_clear="$HTTP_CODE"
    left_def="$(pq_sql_num "SELECT COUNT(*) FROM ${PQ_VIEW_TABLE} WHERE id=${V_MAIN_ID} AND is_default=1")"
    if [[ "$c_clear" == "200" && "$left_def" == "0" ]]; then n=1; else n=0; fi
    pq_ck S7-4 "$n" "PUT HTTP ${c_clear} 库内 is_default=1 行=${left_def}" "200 且库内 0"
else
    pq_ck S7-4 0 "无 viewId" "200 且库内 0"
fi

# ---------- S8 演示数据 / 动作 / 计数 / 负向自检 ----------
printf '\n-- S8 演示数据·动作·计数·自检（§6 / §7 / S8）--\n'
demo="$(pq_sql "SELECT CONCAT(name,'|',scope,'|',owner_id) FROM ${PQ_VIEW_TABLE}
    WHERE tenant_id=${TID} AND name IN ('${PQ_DEMO_PRIVATE_NAME}','${PQ_DEMO_SHARED_NAME}') ORDER BY name")"
demo_expect="$(printf '%s\n%s' "${PQ_DEMO_SHARED_NAME}|SHARED|${ADMIN_ID}" "${PQ_DEMO_PRIVATE_NAME}|PRIVATE|${PM_ID}" | sort)"
demo_got="$(printf '%s' "$demo" | sort)"
demo_n="$(printf '%s\n' "$demo" | grep -c '|' || true)"
if [[ "$demo_n" == "$PQ_DEMO_VIEW_COUNT" && "$demo_got" == "$demo_expect" ]]; then n=1; else n=0; fi
pq_ck S8-3 "$n" "命中 ${demo_n} 条：${demo_got:-<无>}" \
    "2 条且 owner/scope 与 §7 一致"

act_n="$(pq_sql_num "SELECT COUNT(*) FROM sys_action WHERE code='${PQ_EXPECT_ACTION_CODE}'")"
act_allow="$(pq_sql_num "SELECT COUNT(*) FROM sys_role_permission WHERE tenant_id=${TID} AND subject_type='ACTION' AND subject_code='${PQ_EXPECT_ACTION_CODE}' AND access='ALLOW'")"
role_n="$(pq_sql_num "SELECT COUNT(*) FROM sys_role WHERE tenant_id=${TID}")"
if [[ "$act_n" == "1" && "$act_allow" == "$role_n" && "$role_n" == "$PQ_EXPECT_ROLES" ]]; then n=1; else n=0; fi
pq_ck S8-4 "$n" "动作行=${act_n} ALLOW 角色=${act_allow}/${role_n}" \
    "动作存在且 ${PQ_EXPECT_ROLES} 个角色全 ALLOW"

c_actions="$(pq_sql_num "SELECT COUNT(*) FROM sys_action")"
c_pages="$(pq_sql_num "SELECT COUNT(*) FROM sys_menu")"
c_funcs="$(pq_sql_num "SELECT COUNT(*) FROM sys_role_permission WHERE tenant_id=${TID} AND subject_type='FUNCTION'")"
c_grants="$(pq_sql_num "SELECT COUNT(*) FROM sys_role_permission WHERE tenant_id=${TID}")"
c_cells="$(pq_sql_num "SELECT COUNT(*) FROM sys_role_permission WHERE tenant_id=${TID} AND subject_type='ACTION'")"
c_minrole="$(pq_sql_num "SELECT MIN(c) FROM (SELECT COUNT(*) c FROM sys_role_permission WHERE tenant_id=${TID} GROUP BY role_id) t")"
c_fly="$(pq_sql_num "SELECT COUNT(*) FROM flyway_schema_history WHERE success=1")"
if [[ "$c_actions" == "$PQ_EXPECT_ACTIONS" && "$c_minrole" == "$PQ_EXPECT_PER_ROLE" \
    && "$c_grants" == "$PQ_EXPECT_GRANTS" && "$c_cells" == "$PQ_EXPECT_ACTION_CELLS" \
    && "$c_fly" == "$PQ_EXPECT_FLYWAY" && "$c_pages" == "$PQ_EXPECT_PAGES" ]]; then n=1; else n=0; fi
pq_ck S8-5 "$n" "动作=${c_actions} 每角色=${c_minrole} 授权=${c_grants} ACTION格=${c_cells} 页=${c_pages} 功能码行=${c_funcs} Flyway=${c_fly}" \
    "93/200/2200/1023/42/32"

pq_self_test
[[ "${PQ_SELFTEST_DETECTED:-0}" -ge 2 && "${PQ_SELFTEST_DETECTED:-0}" == "${PQ_SELFTEST_TOTAL:-0}" ]] && n=1 || n=0
pq_ck S8-6 "$n" "DETECTED=${PQ_SELFTEST_DETECTED:-0}/${PQ_SELFTEST_TOTAL:-0}" \
    "≥2 条负向用例且全部被识别为失败"

# ---------- teardown 与双口径残留 ----------
printf '\n-- teardown 与残留（S8-1 / S8-2）--\n'
pq_teardown
R_ID="$(pq_residual_by_id)"
R_TAG="$(pq_residual_by_tag)"
[[ "$R_ID" == "0" ]] && n=1 || n=0
pq_ck S8-1 "$n" "按 id 残留=${R_ID}（-1=DB 不可达）" "0"
[[ "$R_TAG" == "0" ]] && n=1 || n=0
pq_ck S8-2 "$n" "按 tag 残留=${R_TAG}（-1=DB 不可达）" "0"

printf '\n'
if pq_summary; then
    printf '结果：通过（pool_view 夹具已清理，审计已回收）\n'
    exit 0
fi
printf '结果：失败 —— 逐条看上面的期望/实际；接口未就绪的条目属 be-query 契约缺口。\n'
exit 1

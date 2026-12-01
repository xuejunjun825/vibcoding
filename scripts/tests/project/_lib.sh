#!/usr/bin/env bash
# _lib.sh — R49「项目组 / 项目 / 产品 / 模块 + 项目级隔离」门禁的共享基座。Source it，不要执行。
#
# 契约：docs/teamflow/DESIGN-PROJECT-MODEL.md §4（接口）、§5（R1–R7）、§7（演示数据）、§8（S1–S8）。
#
# 只做四件事，复用既有 lib.sh / gate-fixture.sh，不重复造轮子：
#   1. 带租户头 + 可选 X-Project-Id 的请求，以及把 Page/数组两种列表形状归一化；
#   2. 断言登记与计数（编号来自门禁脚本的 PROJECT_MANIFEST，结尾打印 TOTAL/PASS/FAIL）；
#   3. 条件轮询（禁止 sleep 掩盖未就绪：超时打印哪一步没就绪）；
#   4. 门禁常量集中在这里（§7 演示口径 + 本轮夹具数量）：门禁依赖的数量只改这一处。
#
# 仓库既有约束（我按它写，不绕过）：
#   * scripts/tests/platform/scripts-contract.sh §5 禁止 scripts/ 下调起 Python；JSON 一律 jq；
#   * 宿主 bash 是 3.2：不使用关联数组与小写展开语法；
#   * 失败必须给「实际」+「修复」；接口未实现时记 FAIL 而不是崩掉，也不降级成 WARN。
#
# 为什么不用 gate_fixture_begin/end：它会整租户 reset（删掉别人/演示数据）。
# 本门禁只造自己带 GATE_TAG 的那几行，teardown 按 id 与按 tag 双口径精确删。

if [[ -n "${PROJECT_LIB_LOADED:-}" ]]; then
    return 0
fi
PROJECT_LIB_LOADED=1

# --------------------------------------------------------------------------- 常量（只改这一处）
#
# §7 演示口径（platform-demo-reset 之后；S8-1/S8-2 只读校验，不增删）：
readonly PJ_DEMO_GROUPS="${PJ_DEMO_GROUPS:-2}"
readonly PJ_DEMO_PROJECTS="${PJ_DEMO_PROJECTS:-3}"
readonly PJ_DEMO_PRODUCTS="${PJ_DEMO_PRODUCTS:-3}"
readonly PJ_DEMO_MODULES="${PJ_DEMO_MODULES:-8}"
readonly PJ_DEMO_REQS="${PJ_DEMO_REQS:-13}"
readonly PJ_DEMO_ORD_REQS="${PJ_DEMO_ORD_REQS:-11}"
readonly PJ_DEMO_VEN_REQS="${PJ_DEMO_VEN_REQS:-2}"
# /projects/mine 的成员口径（§7 成员行 + §8 S6-1）：
readonly PJ_MINE_DEV1="${PJ_MINE_DEV1:-2}"
readonly PJ_MINE_VPM1="${PJ_MINE_VPM1:-1}"
readonly PJ_MINE_BIZ1="${PJ_MINE_BIZ1:-1}"
# 演示主数据 code（§7）：
readonly PJ_GROUP_SUPPLY="PG-SUPPLY"
readonly PJ_GROUP_DIGITAL="PG-DIGITAL"
readonly PJ_PROJ_ORD="PRJ-ORD"
readonly PJ_PROJ_INV="PRJ-INV"
readonly PJ_PROJ_VEN="PRJ-VEN-A"
readonly PJ_PRODUCT_TRADE="PRD-TRADE"
readonly PJ_PRODUCT_STOCK="PRD-STOCK"
readonly PJ_PRODUCT_PORTAL="PRD-PORTAL"
# 模块名（§7：交易 3 / 库存 3 / 门户 2 = 8）：
readonly PJ_MODULES_TRADE="下单 结算 对账"
readonly PJ_MODULES_STOCK="入库 出库 盘点"
readonly PJ_MODULES_PORTAL="登录 订单查询"
# 本轮自造夹具（全部带 GATE_TAG；teardown 只删这些）：
readonly PJ_FX_GROUPS="${PJ_FX_GROUPS:-1}"
readonly PJ_FX_PROJECTS="${PJ_FX_PROJECTS:-2}"
readonly PJ_FX_PRODUCTS="${PJ_FX_PRODUCTS:-2}"
readonly PJ_FX_MODULES="${PJ_FX_MODULES:-3}"
readonly PJ_FX_REQS="${PJ_FX_REQS:-5}"
readonly PJ_FX_MEMBERS="${PJ_FX_MEMBERS:-2}"
readonly PJ_NEG_ID="${PJ_NEG_ID:-999999999}"
readonly PJ_PAGE_SIZE="${PJ_PAGE_SIZE:-200}"

PJ_TENANT_CODE="${PJ_TENANT_CODE:-${PLATFORM_TENANT:-t1}}"
PJ_USER_PASS="${PJ_USER_PASS:-Passw0rd!}"
PJ_ADMIN_USER="${PJ_ADMIN_USER:-admin}"
PJ_ADMIN_PASS="${PJ_ADMIN_PASS:-Admin@12345}"
PJ_SNIPPET_LEN="${PJ_SNIPPET_LEN:-320}"
PJ_MIN_ASSERTIONS="${PJ_MIN_ASSERTIONS:-30}"

PJ_TOTAL=0
PJ_PASS=0
PJ_FAIL=0
# 已执行编号用空格分隔的字符串记录（bash 3.2 没有关联数组）。
PJ_SEEN=" "
PJ_ABORT_REASON=""

PJ_RED=$'\033[1;31m'
PJ_GREEN=$'\033[1;32m'
PJ_CYAN=$'\033[1;36m'
PJ_YELLOW=$'\033[1;33m'
PJ_RESET=$'\033[0m'

# --------------------------------------------------------------------------- 输出

pj_section() { printf '\n%s== %s ==%s\n' "${PJ_CYAN}" "$*" "${PJ_RESET}"; }
pj_info() { printf '  %s\n' "$*"; }
pj_fatal() { printf '%s[fatal]%s %s\n' "${PJ_RED}" "${PJ_RESET}" "$*" >&2; }

pj_snippet() {
    local body="${1:-${HTTP_BODY:-}}"
    printf '%s' "${body}" | tr '\n\r\t' '   ' | cut -c "1-${PJ_SNIPPET_LEN}"
}

# --------------------------------------------------------------------------- JSON

# pj_json <body> <jq-expr>：取标量；取不到输出空串。
pj_json() {
    local body="${1:-}" expr="${2:-.}"
    printf '%s' "${body}" | jq -r "(${expr}) // empty" 2>/dev/null
}

# pj_pick <body> [expr...]：按顺序取第一个非空值（响应形状未写死时的双口径，不是降级）。
pj_pick() {
    local body="${1:-}" expr val
    shift
    for expr in "$@"; do
        val="$(printf '%s' "${body}" | jq -r "(${expr}) // empty" 2>/dev/null)"
        if [[ -n "${val}" && "${val}" != "null" ]]; then
            printf '%s' "${val}"
            return 0
        fi
    done
    return 0
}

# 列表归一化：数组或 {items|list|rows|records|data:[...]} 都接受（Page 包装未写死）。
pj_list() {
    printf '%s' "${1:-}" | jq -c '
        if type == "array" then .
        elif type == "object" then
            (.items // .list // .rows // .records // .data // .projects // .products // .modules // [])
        else [] end' 2>/dev/null
}

pj_len() {
    printf '%s' "${1:-}" | jq -r '
        if type == "array" then length
        elif type == "object" then
            ((.total // (.items // .list // .rows // .records // .data // []) | length) // 0)
        else 0 end' 2>/dev/null
}

# pj_ids <body>：列表里每个元素的 id（项目/产品/模块/需求通用），空格分隔、去重排序。
pj_ids() {
    printf '%s' "${1:-}" | jq -r '
        (if type == "array" then .
         else (.items // .list // .rows // .records // .data
               // .projects // .products // .modules // .groups // .projectGroups // []) end) as $l
        | ($l | if type == "array" then .[] else empty end)
        | (.id // .projectId // .requirementId // empty)
        | tostring' 2>/dev/null | sort -n | uniq | tr '\n' ' '
}

pj_codes() {
    printf '%s' "${1:-}" | jq -r '
        (if type == "array" then .
         else (.items // .list // .rows // .records // .data
               // .projects // .products // .modules // .groups // .projectGroups // []) end) as $l
        | ($l | if type == "array" then .[] else empty end)
        | (.code // empty) | tostring' 2>/dev/null | sort | uniq | tr '\n' ' '
}

pj_names() {
    printf '%s' "${1:-}" | jq -r '
        (if type == "array" then .
         else (.items // .list // .rows // .records // .data
               // .projects // .products // .modules // .groups // .projectGroups // []) end) as $l
        | ($l | if type == "array" then .[] else empty end)
        | (.name // empty) | tostring' 2>/dev/null | tr '\n' ' '
}

# pj_same_set <空格分隔 a> <空格分隔 b>：集合相等（去重排序后逐项比较）。
# 负向自检直接复用同一判据：集合多 1 个必须返回 1（非 0），否则判据永真。
pj_same_set() {
    local a b
    a="$(printf '%s' "${1:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq | tr '\n' ' ')"
    b="$(printf '%s' "${2:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq | tr '\n' ' ')"
    [[ "${a}" == "${b}" ]]
}

# pj_set_in <子集> <超集>：子集是否被包含。
pj_set_in() {
    local a b x
    a="$(printf '%s' "${1:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq)"
    b=" $(printf '%s' "${2:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq | tr '\n' ' ')"
    for x in ${a}; do
        case "${b}" in *" ${x} "*) ;; *) return 1 ;; esac
    done
    return 0
}

# pj_intersect <a> <b>：交集（空格分隔）。
pj_intersect() {
    local a b x out=""
    a="$(printf '%s' "${1:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq)"
    b=" $(printf '%s' "${2:-}" | tr ' ' '\n' | grep -v '^$' | tr '\n' ' ') "
    for x in ${a}; do
        case "${b}" in *" ${x} "*) out="${out} ${x}" ;; esac
    done
    printf '%s' "${out}"
}

# 需求行字段：详情是 {view:{...}}、列表是平铺，两处都必须有（这是契约的「四处同源」）。
pj_req_field() {
    local row="${1:-}" f="$2"
    case "${f}" in
        projectCode) pj_pick "${row}" ".view.projectCode" ".projectCode" ".project.code" ".view.project.code" ;;
        projectName) pj_pick "${row}" ".view.projectName" ".projectName" ".project.name" ".view.project.name" ;;
        productName) pj_pick "${row}" ".view.productName" ".productName" ".product.name" ".view.product.name" ;;
        moduleName) pj_pick "${row}" ".view.moduleName" ".moduleName" ".module.name" ".view.module.name" ;;
        *) pj_pick "${row}" ".view.${f}" ".${f}" ;;
    esac
}

# 项目详情里的启用产品 id 集合（契约：productIds；也接受 products:[{id}] 内联）。
pj_product_ids() {
    printf '%s' "${1:-}" | jq -r '
        (.productIds // ((.products // []) | map(if type == "object" then .id else . end))) as $p
        | ($p // []) | if type == "array" then (.[] | tostring) else tostring end' 2>/dev/null \
        | sort -n | uniq | tr '\n' ' '
}

pj_project_id() { pj_pick "${1:-}" ".project.id" ".id"; }

# --------------------------------------------------------------------------- HTTP

# pj_api <method> <path> [body] [projectId]：带 Bearer + X-Tenant-Id（+ 可选 X-Project-Id）。
pj_api() {
    local method="$1" path="$2" body="${3:-}" pid="${4:-}"
    local args=(-H 'Accept: application/json')
    [[ -n "${API_TOKEN:-}" ]] && args+=(-H "Authorization: Bearer ${API_TOKEN}")
    [[ -n "${API_TENANT:-}" ]] && args+=(-H "X-Tenant-Id: ${API_TENANT}")
    [[ -n "${pid}" ]] && args+=(-H "X-Project-Id: ${pid}")
    http_call "${method}" "${GATEWAY_URL}${path}" "${body}" "${args[@]}"
}

pj_get() { pj_api GET "$1"; }
pj_post() { pj_api POST "$1" "${2:-}"; }
pj_put() { pj_api PUT "$1" "${2:-}"; }
pj_delete() { pj_api DELETE "$1"; }
# 带当前项目头（X-Project-Id <id>）的版本：
pj_get_p() { pj_api GET "$2" "" "$1"; }
pj_post_p() { pj_api POST "$2" "${3:-}" "$1"; }

pj_is2xx() { case "${1:-}" in 2??) return 0 ;; *) return 1 ;; esac; }
pj_is4xx() { case "${1:-}" in 4??) return 0 ;; *) return 1 ;; esac; }

# 业务错误码：兼容 {code}、{error:{code}}、{detail:{code}}。
pj_err_code() { pj_pick "${1:-${HTTP_BODY}}" '.code' '.error.code' '.detail.code'; }
# 错误 detail（契约 R4 要求带 projectId/productId）。
pj_err_detail() { pj_pick "${1:-${HTTP_BODY}}" '.detail' '.error.detail'; }

# 业务 404 vs 路由未落地：Spring 路由缺失的 404 没有 code，业务 404 一定带 code。
pj_biz_404() { [[ -n "$(pj_err_code "${1:-${HTTP_BODY}}")" ]]; }

pj_detail() {
    printf 'HTTP=%s code=%s body=%s' "${HTTP_CODE:-000}" "$(pj_err_code)" "$(pj_snippet)"
}

pj_hint() {
    case "${HTTP_CODE:-000}" in
        404) printf '接口未就绪（404，无业务 code）：该路由尚未落地' ;;
        000) printf '网关/服务不可达（000）' ;;
        401) printf '鉴权失败（401），先确认登录与租户头' ;;
        403) printf '鉴权/权限不足（403）：检查角色、project:manage 与 X-Project-Id 成员关系' ;;
        5??) printf '服务端错误（%s），先看 req-service 日志' "${HTTP_CODE}" ;;
        *) printf '非 2xx（%s）' "${HTTP_CODE}" ;;
    esac
}

# pj_login <user>：t1 种子账号（gate_login_as）+ 校验 token/租户头。
pj_login() {
    local user="${1:-}"
    if [[ -z "${user}" ]]; then pj_fatal "pj_login 缺少用户名"; return 1; fi
    if ! gate_login_as "${user}" >/dev/null 2>&1; then
        pj_fatal "登录失败：${PJ_TENANT_CODE}/${user}"
        return 1
    fi
    [[ -n "${API_TOKEN:-}" && -n "${API_TENANT:-}" ]]
}

# pj_login_as <tenantCode> <user> <pass>：跨租户探针（t2 不在 t1 种子里）。
pj_login_as() {
    local tenant="$1" user="$2" pass="$3"
    platform_login "${tenant}" "${user}" "${pass}" >/dev/null 2>&1 || return 1
    [[ -n "${API_TOKEN:-}" && -n "${API_TENANT:-}" ]]
}

# --------------------------------------------------------------------------- DB

pj_sql() { db_q "$1"; }
pj_sql_num() {
    local n
    n="$(pj_sql "$1" | head -n1)"
    case "${n:-}" in
        '' | *[!0-9-]*) printf '0' ;;
        *) printf '%s' "${n}" ;;
    esac
}
pj_table_has() {
    [[ "$(pj_sql_num "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='$1'")" != "0" ]]
}
pj_column_has() {
    [[ "$(pj_sql_num "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='$1' AND column_name='$2'")" != "0" ]]
}
pj_user_id() { pj_sql "SELECT id FROM sys_user WHERE tenant_id=${1:-0} AND username='$2'" | head -n1; }
# 一组 id 用逗号拼（供 WHERE id IN (...)）；空集给 0 以免 SQL 语法错。
pj_csv() { printf '%s' "${1:-}" | tr -s ' ' ',' | sed 's/^,//; s/,$//'; }
pj_csv_or0() { local c; c="$(pj_csv "${1:-}")"; printf '%s' "${c:-0}"; }

# --------------------------------------------------------------------------- 断言

pj_manifest_parse() {
    local row
    PJ_M_IDS=()
    PJ_M_TITLES=()
    for row in "${PROJECT_MANIFEST[@]}"; do
        PJ_M_IDS+=("${row%%|*}")
        PJ_M_TITLES+=("${row#*|}")
    done
}

pj_title() {
    local id="$1" i
    for ((i = 0; i < ${#PJ_M_IDS[@]}; i++)); do
        if [[ "${PJ_M_IDS[$i]}" == "${id}" ]]; then
            printf '%s' "${PJ_M_TITLES[$i]}"
            return 0
        fi
    done
    printf ''
}

pj_id_known() {
    local id="$1" i
    for ((i = 0; i < ${#PJ_M_IDS[@]}; i++)); do
        [[ "${PJ_M_IDS[$i]}" == "${id}" ]] && return 0
    done
    return 1
}

# pj_ck <编号> <1|0> <实际> [修复]：编号必须在清单里且只执行一次；每条 FAIL 打印编号/描述/期望 vs 实际/修复。
pj_ck() {
    local id="$1" ok="$2" detail="${3:-}" fix="${4:-}" title
    if ! pj_id_known "${id}"; then
        PJ_TOTAL=$((PJ_TOTAL + 1))
        PJ_FAIL=$((PJ_FAIL + 1))
        printf '%sFAIL%s [%02d] %s 不在 PROJECT_MANIFEST 里（清单/实现漂移）\n' \
            "${PJ_RED}" "${PJ_RESET}" "${PJ_TOTAL}" "${id}"
        return 0
    fi
    case "${PJ_SEEN}" in
        *" ${id} "*)
            PJ_TOTAL=$((PJ_TOTAL + 1))
            PJ_FAIL=$((PJ_FAIL + 1))
            printf '%sFAIL%s [%02d] %s 重复执行（编号必须唯一）\n' \
                "${PJ_RED}" "${PJ_RESET}" "${PJ_TOTAL}" "${id}"
            return 0
            ;;
    esac
    PJ_SEEN="${PJ_SEEN}${id} "
    title="$(pj_title "${id}")"
    PJ_TOTAL=$((PJ_TOTAL + 1))
    if [[ "${ok}" == "1" ]]; then
        PJ_PASS=$((PJ_PASS + 1))
        printf '%sPASS%s [%02d] %-5s %s\n' "${PJ_GREEN}" "${PJ_RESET}" "${PJ_TOTAL}" "${id}" "${title}"
        [[ -n "${detail}" ]] && printf '     证据: %s\n' "${detail}"
    else
        PJ_FAIL=$((PJ_FAIL + 1))
        printf '%sFAIL%s [%02d] %-5s %s\n' "${PJ_RED}" "${PJ_RESET}" "${PJ_TOTAL}" "${id}" "${title}"
        printf '     实际: %s\n' "${detail:-<空>}"
        printf '     修复: %s\n' "${fix:-见 docs/teamflow/DESIGN-PROJECT-MODEL.md §8 对应行}"
    fi
    return 0
}

# --------------------------------------------------------------------------- 就绪与轮询

# pj_wait_ready <步骤名> <最大秒> <探测函数> [提示]：每秒探测一次，禁止盲 sleep。
pj_wait_ready() {
    local step="$1" max="${2:-30}" probe="$3" hint="${4:-}" i=0
    while ((i < max)); do
        if "${probe}"; then
            printf '  [ready] %s（%ss）\n' "${step}" "${i}"
            return 0
        fi
        sleep 1
        i=$((i + 1))
    done
    pj_fatal "未就绪：${step} 在 ${max}s 内未通过探测（最后一次 HTTP ${HTTP_CODE:-000}）${hint:+；${hint}}"
    return 1
}

# 后端就绪判据：健康检查 UP + /products 路由已落地（不是 404）。
# 无 token 时 401 说明鉴权先于路由，不能当判据——所以先登录 admin 再探测。
pj_backend_ready() {
    req_ready || return 1
    pj_login admin >/dev/null 2>&1 || return 1
    pj_get "/api/req/products"
    [[ "${HTTP_CODE}" == "200" ]] || return 1
    return 0
}

# --------------------------------------------------------------------------- 数值/格式判据

pj_eq_int() { [[ "${1:-}" == "${2:-}" ]]; }

pj_eq_num() {
    awk -v a="${1:-x}" -v b="${2:-y}" 'BEGIN {
        if (a !~ /^-?[0-9]+([.][0-9]+)?$/ || b !~ /^-?[0-9]+([.][0-9]+)?$/) exit 2
        exit !((a + 0) == (b + 0))
    }'
}

pj_num() {
    local body="${1:-}" path="${2:-.}" n
    n="$(printf '%s' "${body}" | jq -r "${path} | if type==\"number\" then tostring elif type==\"string\" then . else empty end" 2>/dev/null)"
    case "${n:-}" in
        '' | *[!0-9.-]*) printf '' ;;
        *) printf '%s' "${n}" ;;
    esac
}

# --------------------------------------------------------------------------- 导出（CSV）

# pj_export_csv <path> <outfile>：走网关带 token/租户头下载 CSV（不要用 api_call，它按 JSON 解析）。
pj_export_csv() {
    local path="$1" out="$2" meta
    meta="$(curl -sS --max-time 40 -o "${out}" -w '%{http_code}|%{content_type}' \
        -H "Authorization: Bearer ${API_TOKEN}" -H "X-Tenant-Id: ${API_TENANT}" \
        "${GATEWAY_URL}${path}" 2>/dev/null)"
    EXPORT_HTTP="${meta%%|*}"
    EXPORT_CTYPE="${meta#*|}"
}

# 第 n 行（1 起）；第 1 行是水位线，第 2 行是表头。
pj_csv_line() { sed -n "$2p" "$1" 2>/dev/null | tr -d '\r'; }

# 需求 code 所在的数据行（导出行首列是 code）。
pj_csv_row_of() {
    local file="$1" code="$2"
    # 不依赖列序：任意列等于该 code 即命中（R49 会在 code 前后加 project/product/module 列）。
    awk -F',' -v c="${code}" 'NR > 2 { for (i = 1; i <= NF; i++) if ($i == c) { print; exit } }' "${file}" 2>/dev/null
}

# --------------------------------------------------------------------------- 收口

pj_summary() {
    local expected="${#PJ_M_IDS[@]}" missing="" unseen=0 i failn
    for ((i = 0; i < expected; i++)); do
        case "${PJ_SEEN}" in
            *" ${PJ_M_IDS[$i]} "*) ;;
            *)
                missing="${missing} ${PJ_M_IDS[$i]}"
                unseen=$((unseen + 1))
                ;;
        esac
    done
    failn=$((PJ_FAIL + unseen))
    printf '\n'
    if [[ -n "${missing}" ]]; then
        printf '%s未执行断言:%s%s\n' "${PJ_YELLOW}" "${PJ_RESET}" "${missing}"
    fi
    if [[ -n "${PJ_ABORT_REASON}" ]]; then
        printf 'PROJECT_VERIFY_ABORTED=%s\n' "${PJ_ABORT_REASON}"
    fi
    printf 'PROJECT_TOTAL=%d PASS=%d FAIL=%d\n' "${expected}" "${PJ_PASS}" "${failn}"
    if ((failn == 0)) && ((PJ_PASS == expected)); then
        return 0
    fi
    return 1
}

pj_abort() {
    PJ_ABORT_REASON="${1:-unknown}"
    pj_fatal "门禁中止：${PJ_ABORT_REASON}"
    pj_summary
    exit 2
}

# --------------------------------------------------------------------------- 离线模式

pj_dry_run() {
    local i
    printf 'PROJECT_VERIFY_DRY_RUN=1 TOTAL=%d\n' "${#PJ_M_IDS[@]}"
    for ((i = 0; i < ${#PJ_M_IDS[@]}; i++)); do
        printf '%02d  %-5s %s\n' "$((i + 1))" "${PJ_M_IDS[$i]}" "${PJ_M_TITLES[$i]}"
    done
}

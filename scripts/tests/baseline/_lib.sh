#!/usr/bin/env bash
# _lib.sh — 需求基线门禁（scripts/baseline-verify.sh）的共享基座。Source it，不要执行。
#
# 只做五件事，复用既有 lib.sh / gate-fixture.sh，不重复造轮子：
#   1. 带租户头的请求与 JSON 取值（api_call / jget 之上补错误体诊断）；
#   2. 断言登记与计数（编号来自门禁脚本的 BASELINE_MANIFEST，结尾打印 TOTAL/PASS/FAIL）；
#   3. 就绪轮询（禁止 sleep 掩盖未就绪：30s 上限，超时打印哪一步没就绪）；
#   4. DB 小工具（jq 解析 API、db_q 复核落库，仓库禁止 scripts/ 调 python）；
#   5. 演示数据常量集中在这里（§7），门禁依赖的数量只改这一处。
#
# 仓库既有约束（我按它写，不绕过）：
#   * scripts/tests/platform/scripts-contract.sh §5 禁止 scripts/ 下调起 Python；JSON 一律 jq；
#   * 宿主 bash 是 3.2：不使用关联数组与小写展开语法；
#   * 失败必须给「实际」+「修复」；接口未实现时记 FAIL 而不是崩掉。
#
# 演示数据依赖（契约 DESIGN-BASELINE.md §7；本脚本只读，不改计数）：
#   * demo-reset 之后 DEMO-REL-1 必须处于 PLAN，且演示租户不带任何基线
#     （§7：基线是「锁定」的产物，不由种子预置；残留会让 S1-1 的「恰 1 条 ACTIVE」失真）；
#   * 该不变量由 DemoFixture.DELETE_ORDER 保证（r15 报表残留同类的坑）。
# 常量用于 S8-3；后端/夹具没跟上时门禁红，不降级成 WARN。
BASELINE_DEMO_RELEASE_CODE="${BASELINE_DEMO_RELEASE_CODE:-DEMO-REL-1}"
BASELINE_DEMO_CODE="${BASELINE_DEMO_CODE:-BASE-DEMO-REL-1-1}"
BASELINE_DEMO_RELEASE_STATUS="${BASELINE_DEMO_RELEASE_STATUS:-PLAN}"
BASELINE_DEMO_BASELINE_ROWS="${BASELINE_DEMO_BASELINE_ROWS:-0}"

# 导出表头（契约 §8 S7-1「表头与页面列逐字符串相等」）。
# 页面列在 web/ 里尚未落地，这里取 items 的 8 个可展示字段作为契约期望值；
# 若 Lead 拍板的列名不同，只改这一行（见 QA 报告 D-2）。
BASELINE_EXPORT_HEADERS="${BASELINE_EXPORT_HEADERS:-需求编号|标题|类型|状态|优先级|负责人|承接厂商|预估人天|实际人天}"

if [[ -n "${BASELINE_LIB_LOADED:-}" ]]; then
    return 0
fi
BASELINE_LIB_LOADED=1

# --------------------------------------------------------------------------- 常量与状态

BASELINE_TENANT_CODE="${BASELINE_TENANT_CODE:-${PLATFORM_TENANT:-t1}}"
BASELINE_USER_PASS="${BASELINE_USER_PASS:-Passw0rd!}"
BASELINE_ADMIN_USER="${BASELINE_ADMIN_USER:-admin}"
BASELINE_ADMIN_PASS="${BASELINE_ADMIN_PASS:-Admin@12345}"
BASELINE_SNIPPET_LEN="${BASELINE_SNIPPET_LEN:-300}"
BASELINE_MIN_ASSERTIONS="${BASELINE_MIN_ASSERTIONS:-24}"

BASELINE_TOTAL=0
BASELINE_PASS=0
BASELINE_FAIL=0
# 已执行编号用空格分隔的字符串记录（bash 3.2 没有关联数组）。
BASELINE_SEEN=" "
BASELINE_ABORT_REASON=""

BASELINE_RED=$'\033[1;31m'
BASELINE_GREEN=$'\033[1;32m'
BASELINE_CYAN=$'\033[1;36m'
BASELINE_YELLOW=$'\033[1;33m'
BASELINE_RESET=$'\033[0m'

# --------------------------------------------------------------------------- 输出

baseline_section() { printf '\n%s== %s ==%s\n' "${BASELINE_CYAN}" "$*" "${BASELINE_RESET}"; }
baseline_info() { printf '  %s\n' "$*"; }
baseline_fatal() { printf '%s[fatal]%s %s\n' "${BASELINE_RED}" "${BASELINE_RESET}" "$*" >&2; }

# 响应片段：单行 + 截断到 BASELINE_SNIPPET_LEN（默认 300 字），失败时贴进「实际」。
baseline_snippet() {
    local body="${1:-${HTTP_BODY:-}}"
    printf '%s' "${body}" | tr '\n\r\t' '   ' | cut -c "1-${BASELINE_SNIPPET_LEN}"
}

# --------------------------------------------------------------------------- JSON

# baseline_json <body> <jq-expr>：取标量；取不到输出空串。
baseline_json() {
    local body="${1:-}" expr="${2:-.}"
    printf '%s' "${body}" | jq -r "(${expr}) // empty" 2>/dev/null
}

# baseline_pick <body> <expr> [expr...]：按顺序取第一个非空值（字段命名未写死时的兜底）。
baseline_pick() {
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

baseline_len() {
    local body="${1:-}" path="${2:-.}" n
    n="$(printf '%s' "${body}" | jq -r "(${path}) | if type==\"array\" or type==\"object\" then length else 0 end" 2>/dev/null)"
    printf '%s' "${n:-0}"
}

# 列表响应归一化：数组或 {items|list|rows|baselines:[...]} 都接受（后端 Page 包装未写死）。
baseline_list() {
    printf '%s' "${1:-}" | jq -c '
        if type == "array" then .
        elif type == "object" then (.items // .list // .rows // .baselines // .records // [])
        else [] end' 2>/dev/null
}

# 详情/导出前取 items：兼容 items / baselineItems / members / baseline.items。
baseline_items() {
    printf '%s' "${1:-}" | jq -c '
        if type == "array" then .
        elif type == "object" then
            (.items // .baselineItems // .members // (.baseline.items? // []) // [])
        else [] end' 2>/dev/null
}

# 基线标量字段：顶层或 baseline 包装下都取（GET 详情尚未定形状时的双口径，不是降级：
# 两处都必须存在，取值任一处；S1 的 hash/code 断言仍然要求非空且格式正确）。
baseline_field() {
    local body="${1:-}" field="$2"
    baseline_pick "${body}" ".${field}" ".baseline.${field}"
}

baseline_status() { baseline_field "${1:-}" "status"; }
# 契约 §4.1 用 contentHash；DB 列是 content_hash——两种都接受，但必须非空且 64 位十六进制。
baseline_hash() {
    baseline_pick "${1:-}" '.contentHash' '.content_hash' \
        '.baseline.contentHash' '.baseline.content_hash'
}
baseline_code_of() { baseline_field "${1:-}" "code"; }

# --------------------------------------------------------------------------- HTTP

baseline_get() { api_call GET "$1"; }
baseline_post() { api_call POST "$1" "${2:-}"; }
baseline_put() { api_call PUT "$1" "${2:-}"; }
baseline_delete() { api_call DELETE "$1"; }

baseline_is2xx() { case "${1:-}" in 2??) return 0 ;; *) return 1 ;; esac; }
baseline_is4xx() { case "${1:-}" in 4??) return 0 ;; *) return 1 ;; esac; }

# 业务错误码：兼容 {code}、{error:{code}}、{detail:{code}}。
baseline_err_code() { baseline_pick "${1:-${HTTP_BODY}}" '.code' '.error.code' '.detail.code'; }

# 业务 404 vs 路由未落地：Spring 路由缺失的 404 没有 code；业务 404 走全局异常处理一定带 code。
# 负向断言（跨租户/不存在 id 必须 404）只接受业务 404，否则路由没落地也会被误判成 PASS。
baseline_biz_404() {
    local body="${1:-${HTTP_BODY}}"
    [[ -n "$(baseline_err_code "${body}")" ]]
}

baseline_detail() {
    printf 'HTTP=%s code=%s body=%s' "${HTTP_CODE:-000}" "$(baseline_err_code)" "$(baseline_snippet)"
}

baseline_transport_hint() {
    case "${HTTP_CODE:-000}" in
        404) printf '接口未就绪（404）：该路由尚未落地' ;;
        000) printf '网关/服务不可达（000）' ;;
        401 | 403) printf '鉴权失败（%s），先确认登录、租户头与 release:plan 权限' "${HTTP_CODE}" ;;
        5??) printf '服务端错误（%s），先看 req-service 日志' "${HTTP_CODE}" ;;
        *) printf '非 2xx（%s）' "${HTTP_CODE}" ;;
    esac
}

# baseline_login <user>：t1 种子账号（gate_login_as）+ 校验 token/租户头。
baseline_login() {
    local user="${1:-}"
    if [[ -z "${user}" ]]; then baseline_fatal "baseline_login 缺少用户名"; return 1; fi
    if ! gate_login_as "${user}" >/dev/null 2>&1; then
        baseline_fatal "登录失败：${BASELINE_TENANT_CODE}/${user}"
        return 1
    fi
    if [[ -z "${API_TOKEN:-}" || -z "${API_TENANT:-}" ]]; then
        baseline_fatal "登录后 token/tenant 为空：${BASELINE_TENANT_CODE}/${user}"
        return 1
    fi
    return 0
}

# baseline_login_as <tenantCode> <user> <pass>：跨租户探针用（t2 不在 t1 种子里）。
baseline_login_as() {
    local tenant="$1" user="$2" pass="$3"
    if ! platform_login "${tenant}" "${user}" "${pass}" >/dev/null 2>&1; then
        return 1
    fi
    [[ -n "${API_TOKEN:-}" && -n "${API_TENANT:-}" ]]
}

# --------------------------------------------------------------------------- DB

baseline_sql() { db_q "$1"; }
baseline_sql_num() {
    local n
    n="$(baseline_sql "$1" | head -n1)"
    case "${n:-}" in
        '' | *[!0-9-]*) printf '0' ;;
        *) printf '%s' "${n}" ;;
    esac
}
baseline_table_has() {
    [[ "$(baseline_sql_num "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='$1'")" != "0" ]]
}
baseline_user_id() {
    baseline_sql "SELECT id FROM sys_user WHERE tenant_id=${1:-0} AND username='$2'" | head -n1
}

# --------------------------------------------------------------------------- 断言

# baseline_manifest_parse：把 BASELINE_MANIFEST 的 "编号|标题" 拆成两个平行数组。
baseline_manifest_parse() {
    local row
    BASELINE_M_IDS=()
    BASELINE_M_TITLES=()
    for row in "${BASELINE_MANIFEST[@]}"; do
        BASELINE_M_IDS+=("${row%%|*}")
        BASELINE_M_TITLES+=("${row#*|}")
    done
}

baseline_title() {
    local id="$1" i
    for ((i = 0; i < ${#BASELINE_M_IDS[@]}; i++)); do
        if [[ "${BASELINE_M_IDS[$i]}" == "${id}" ]]; then
            printf '%s' "${BASELINE_M_TITLES[$i]}"
            return 0
        fi
    done
    printf ''
}

baseline_id_known() {
    local id="$1" i
    for ((i = 0; i < ${#BASELINE_M_IDS[@]}; i++)); do
        [[ "${BASELINE_M_IDS[$i]}" == "${id}" ]] && return 0
    done
    return 1
}

# baseline_ck <编号> <1|0> <实际值> [修复建议]
# 编号必须出现在 BASELINE_MANIFEST 且只执行一次——清单与实现漂移会当场变红，不会悄悄少跑。
baseline_ck() {
    local id="$1" ok="$2" detail="${3:-}" fix="${4:-}" title
    if ! baseline_id_known "${id}"; then
        BASELINE_TOTAL=$((BASELINE_TOTAL + 1))
        BASELINE_FAIL=$((BASELINE_FAIL + 1))
        printf '%sFAIL%s [%02d] %s 不在 BASELINE_MANIFEST 里（清单/实现漂移）\n' \
            "${BASELINE_RED}" "${BASELINE_RESET}" "${BASELINE_TOTAL}" "${id}"
        return 0
    fi
    case "${BASELINE_SEEN}" in
        *" ${id} "*)
            BASELINE_TOTAL=$((BASELINE_TOTAL + 1))
            BASELINE_FAIL=$((BASELINE_FAIL + 1))
            printf '%sFAIL%s [%02d] %s 重复执行（编号必须唯一）\n' \
                "${BASELINE_RED}" "${BASELINE_RESET}" "${BASELINE_TOTAL}" "${id}"
            return 0
            ;;
    esac
    BASELINE_SEEN="${BASELINE_SEEN}${id} "
    title="$(baseline_title "${id}")"
    BASELINE_TOTAL=$((BASELINE_TOTAL + 1))
    if [[ "${ok}" == "1" ]]; then
        BASELINE_PASS=$((BASELINE_PASS + 1))
        printf '%sPASS%s [%02d] %-5s %s\n' "${BASELINE_GREEN}" "${BASELINE_RESET}" "${BASELINE_TOTAL}" "${id}" "${title}"
    else
        BASELINE_FAIL=$((BASELINE_FAIL + 1))
        printf '%sFAIL%s [%02d] %-5s %s\n' "${BASELINE_RED}" "${BASELINE_RESET}" "${BASELINE_TOTAL}" "${id}" "${title}"
        printf '     实际: %s\n' "${detail:-<空>}"
        printf '     修复: %s\n' "${fix:-见 docs/teamflow/DESIGN-BASELINE.md §8 对应行}"
    fi
    return 0
}

# --------------------------------------------------------------------------- 就绪与轮询

# baseline_wait_ready <步骤名> <最大秒> <探测函数> [提示]
# 每秒探测一次；超时打印「哪一步没就绪」并返回 1。禁止盲 sleep。
baseline_wait_ready() {
    local step="$1" max="${2:-30}" probe="$3" hint="${4:-}" i=0
    while ((i < max)); do
        if "${probe}"; then
            printf '  [ready] %s（%ss）\n' "${step}" "${i}"
            return 0
        fi
        sleep 1
        i=$((i + 1))
    done
    baseline_fatal "未就绪：${step} 在 ${max}s 内未通过探测（最后一次 HTTP ${HTTP_CODE:-000}）${hint:+；${hint}}"
    return 1
}

# --------------------------------------------------------------------------- 数值/格式判据

# baseline_eq_int <a> <b>：相等 0，不等 1。负向自检直接复用同一个判据。
baseline_eq_int() {
    [[ "${1:-}" == "${2:-}" ]]
}

# baseline_eq_num <a> <b>：按数值比较（2 / 2.0 / 2.00 视为相等），相等 0，不等 1。
baseline_eq_num() {
    awk -v a="${1:-x}" -v b="${2:-y}" 'BEGIN {
        if (a !~ /^-?[0-9]+([.][0-9]+)?$/ || b !~ /^-?[0-9]+([.][0-9]+)?$/) exit 2
        exit !((a + 0) == (b + 0))
    }'
}

# baseline_num <body> <jq-path>：把数字或数字字符串归一成无引号文本；空/非数字输出空串。
baseline_num() {
    local body="${1:-}" path="${2:-.}" n
    n="$(printf '%s' "${body}" | jq -r "${path} | if type==\"number\" then tostring elif type==\"string\" then . else empty end" 2>/dev/null)"
    case "${n:-}" in
        '' | *[!0-9.-]*) printf '' ;;
        *) printf '%s' "${n}" ;;
    esac
}

baseline_hex64() {
    printf '%s' "${1:-}" | grep -Eq '^[0-9a-f]{64}$'
}

# --------------------------------------------------------------------------- 收口

# baseline_summary：未执行的清单编号按失败计（PASS+FAIL 恒等于清单条数）。
baseline_summary() {
    local expected="${#BASELINE_M_IDS[@]}" missing="" unseen=0 i failn
    for ((i = 0; i < expected; i++)); do
        case "${BASELINE_SEEN}" in
            *" ${BASELINE_M_IDS[$i]} "*) ;;
            *)
                missing="${missing} ${BASELINE_M_IDS[$i]}"
                unseen=$((unseen + 1))
                ;;
        esac
    done
    failn=$((BASELINE_FAIL + unseen))
    printf '\n'
    if [[ -n "${missing}" ]]; then
        printf '%s未执行断言:%s%s\n' "${BASELINE_YELLOW}" "${BASELINE_RESET}" "${missing}"
    fi
    if [[ -n "${BASELINE_ABORT_REASON}" ]]; then
        printf 'BASELINE_VERIFY_ABORTED=%s\n' "${BASELINE_ABORT_REASON}"
    fi
    printf 'BASELINE_TOTAL=%d PASS=%d FAIL=%d\n' "${expected}" "${BASELINE_PASS}" "${failn}"
    if ((failn == 0)) && ((BASELINE_PASS == expected)); then
        return 0
    fi
    return 1
}

# baseline_abort <一句话>：前置缺失（栈没起/DB 不可达）时收口，仍然打印 TOTAL/PASS/FAIL。
baseline_abort() {
    BASELINE_ABORT_REASON="${1:-unknown}"
    baseline_fatal "门禁中止：${BASELINE_ABORT_REASON}"
    baseline_summary
    exit 2
}

# --------------------------------------------------------------------------- 离线模式

# baseline_dry_run：不联网，按执行顺序打印全部断言（编号 + 标题），用于清单自检。
baseline_dry_run() {
    local i
    printf 'BASELINE_VERIFY_DRY_RUN=1 TOTAL=%d\n' "${#BASELINE_M_IDS[@]}"
    for ((i = 0; i < ${#BASELINE_M_IDS[@]}; i++)); do
        printf '%02d  %-5s %s\n' "$((i + 1))" "${BASELINE_M_IDS[$i]}" "${BASELINE_M_TITLES[$i]}"
    done
}

#!/usr/bin/env bash
# scripts/tests/retro/_lib.sh — 复盘（Retrospective, V27/RTO）门禁共享原语。
#
# 只放「原语 + 常量」，不放断言：断言与分组在 scripts/retro-verify.sh，编号与清单也在那里。
# 依赖 scripts/lib.sh（http_call/api_call/req_ready/db_q/GATEWAY_URL/REQ_URL）与
# scripts/lib/gate-fixture.sh（gate_login_as 的种子用户与口令），由门禁脚本先 source。
#
# 设计约束（契约 §8 S1–S8）：
#   * fail-closed：栈/登录/DB 任何一环不可用，调用方必须 rt_abort（exit 2），绝不把「没跑」记成通过。
#   * 不做 sleep 掩盖未就绪：唯一允许的 sleep 在 rt_wait_ready（每秒轮询，超时 fatal）。
#   * 不依赖 python3：JSON 一律 jq，DB 一律 mysql（经 db_q）。
#   * 所有自造数据的 tag 集中在 RT_TAG / RT_TAG_NUM，teardown 按「id + tag」双口径清并断言 0 残留。

[[ -n "${RETRO_LIB_LOADED:-}" ]] && return 0
RETRO_LIB_LOADED=1

# shellcheck disable=SC2034
RETRO_USER_PASS="${RETRO_USER_PASS:-Passw0rd!}"
RETRO_ADMIN_USER="${RETRO_ADMIN_USER:-admin}"
RETRO_ADMIN_PASS="${RETRO_ADMIN_PASS:-Admin@12345}"
RETRO_SNIPPET_LEN="${RETRO_SNIPPET_LEN:-320}"
# 契约 §8 要求 ≥30 条；门禁按 49 条落地，静态自检按 40 条守底（低于 40 说明清单被误删）。
RETRO_MIN_ASSERTIONS="${RETRO_MIN_ASSERTIONS:-40}"

# 断言计数与已执行编号（SEEN 用前后空格包裹，便于精确匹配）
RETRO_TOTAL=0
RETRO_PASS=0
RETRO_FAIL=0
RETRO_SEEN=" "
RETRO_ABORT_REASON=""

# 自造数据登记（teardown 与残留断言共用；值为空格分隔的 id 列表）
RT_RETRO_IDS=""
RT_ACTION_IDS=""
RT_REQ_IDS=""
RT_REL_IDS=""
RT_ATTACH_IDS=""
RT_FIELD_IDS=""
RT_DEFECT_IDS=""

if [[ -t 1 ]]; then
    RT_C_RED=$'\033[31m'; RT_C_GREEN=$'\033[32m'; RT_C_YELLOW=$'\033[33m'
    RT_C_BLUE=$'\033[34m'; RT_C_DIM=$'\033[2m'; RT_C_OFF=$'\033[0m'
else
    RT_C_RED=""; RT_C_GREEN=""; RT_C_YELLOW=""; RT_C_BLUE=""; RT_C_DIM=""; RT_C_OFF=""
fi

rt_section() { printf '\n%s=== %s ===%s\n' "$RT_C_BLUE" "$*" "$RT_C_OFF"; }
rt_info()    { printf '%s[retro]%s %s\n' "$RT_C_DIM" "$RT_C_OFF" "$*"; }
rt_note()    { printf '%s[retro]%s %s\n' "$RT_C_YELLOW" "$RT_C_OFF" "$*"; }
rt_fatal()   { printf '%s[retro][FATAL]%s %s\n' "$RT_C_RED" "$RT_C_OFF" "$*" >&2; }

rt_snippet() {
    local s="$1" n="${2:-$RETRO_SNIPPET_LEN}"
    printf '%s' "$s" | tr '\n' ' ' | cut -c "1-${n}"
}

# ---------------------------------------------------------------------------
# JSON 原语：取值、取列表、比对 id/码集合
# ---------------------------------------------------------------------------

# rt_json <body> <jq 表达式>：表达式出错时输出空（不中断，fail-closed 由断言判定）。
rt_json() { printf '%s' "${1:-}" | jq -r "${2}" 2>/dev/null; }

# rt_pick <body> <表达式>...：按顺序取第一个非空值。
rt_pick() {
    local body="$1"; shift
    local expr v
    for expr in "$@"; do
        v="$(printf '%s' "$body" | jq -r "(${expr}) // empty" 2>/dev/null)"
        if [[ -n "$v" && "$v" != "null" ]]; then
            printf '%s' "$v"
            return 0
        fi
    done
    return 0
}

# rt_list <body>：把各种列表包装归一成数组 JSON（对象形式的 data 取 .data.items）。
rt_list() {
    printf '%s' "${1:-}" | jq -c '
        if type == "array" then .
        else
            (.items // .list // .rows // .records // .retrospectives
             // (if (.data | type) == "array" then .data else (.data.items // []) end)
             // [])
        end' 2>/dev/null || printf '[]'
}

# rt_list_ids <body>：归一化列表的 id（兼容 id / retrospectiveId）。
rt_list_ids() {
    rt_list "$1" | jq -r '.[] | objects | (.id // .retrospectiveId) // empty | tostring' 2>/dev/null
}

# rt_list_codes <body>
rt_list_codes() {
    rt_list "$1" | jq -r '.[] | objects | .code // empty | tostring' 2>/dev/null
}

# rt_len <json> <表达式>
rt_len() { printf '%s' "${1:-}" | jq -r "(${2}) | if type == \"array\" or type == \"object\" then length else 0 end" 2>/dev/null || printf '0'; }

# rt_same_set <多行文本> <多行文本>：元素集合（去重排序）相同。
rt_same_set() {
    local a b
    a="$(printf '%s\n' "${1:-}" | grep -v '^[[:space:]]*$' | sort -u)"
    b="$(printf '%s\n' "${2:-}" | grep -v '^[[:space:]]*$' | sort -u)"
    [[ "$a" == "$b" ]]
}

# rt_set_in <子集文本> <超集文本>：子集每个元素都在超集里。
rt_set_in() {
    local x
    while IFS= read -r x; do
        [[ -z "$x" ]] && continue
        printf '%s\n' "${2:-}" | grep -qxF -- "$x" || return 1
    done < <(printf '%s\n' "${1:-}" | grep -v '^[[:space:]]*$' | sort -u)
    return 0
}

rt_has() { printf '%s\n' "${2:-}" | grep -qxF -- "$1"; }

# ---------------------------------------------------------------------------
# 复盘对象字段读取：详情既可能是顶层字段，也可能包在 .view / .retrospective 里。
# ---------------------------------------------------------------------------

rt_field() {
    local body="$1" f="$2"
    rt_pick "$body" ".${f}" ".view.${f}" ".retrospective.${f}"
}

rt_status_of() { rt_field "$1" status; }
rt_code_of()   { rt_field "$1" code; }
rt_type_of()   { rt_field "$1" type; }
rt_id_of()     { rt_pick "$1" ".id" ".view.id" ".retrospective.id" ".retrospectiveId"; }

rt_requirements_raw() { rt_json "$1" '(.requirements // .view.requirements // [])'; }
rt_requirement_ids() {
    printf '%s' "${1:-}" | jq -r '(.requirements // .view.requirements // [])[]
        | (.requirementId // .requirement.id // .id) // empty | tostring' 2>/dev/null
}
rt_actions_raw() { rt_json "$1" '(.actions // .view.actions // [])'; }
rt_action_ids() {
    printf '%s' "${1:-}" | jq -r '(.actions // .view.actions // [])[]
        | (.actionId // .id) // empty | tostring' 2>/dev/null
}
rt_attachments_raw() { rt_json "$1" '(.attachments // .view.attachments // [])'; }
rt_attachment_ids() {
    printf '%s' "${1:-}" | jq -r '(.attachments // .view.attachments // [])[]
        | .id // empty | tostring' 2>/dev/null
}
rt_stats_raw() { rt_json "$1" '(.actionStats // .action_stats // .view.actionStats // .view.action_stats // {})'; }

# rt_stat <body> <total|open|done|verified|overdue>
rt_stat() {
    local body="$1" k="$2"
    printf '%s' "$body" | jq -r --arg k "$k" '
        ((.actionStats // .action_stats // .view.actionStats // .view.action_stats // {})[$k]) // empty
        | tostring' 2>/dev/null
}

# rt_cf_values <body>：详情里的自定义字段归一成 {code: value}。
rt_cf_values() {
    printf '%s' "${1:-}" | jq -c '
        ((.customFields // .custom_fields // .view.customFields // .view.custom_fields // {})
         | if type == "array" then
               (map({key: (.code // .fieldCode), value: (.value // .values)}) | from_entries)
           elif type == "object" then .
           else {} end)' 2>/dev/null || printf '{}'
}

# rt_action_field <action body> <field>
rt_action_field() {
    rt_pick "$1" ".$2" ".action.$2" ".view.$2"
}

# rt_five_sig <body>：正文五段 + incidentScope 的签名（用于 PUT 往返一致性）。
rt_five_sig() {
    printf '%s' "${1:-}" | jq -c '
        {objective, actual, highlights, problems, risks, incidentScope}
        | with_entries(.value = (.value // "" | tostring))' 2>/dev/null
}

# rt_code_ok <code>：契约 §3 RTO-<n>；演示数据用固定 RTO-DEMO-<n>（lead 裁决 6）。
rt_code_ok() { [[ "${1:-}" =~ ^RTO-(DEMO-[0-9]+|[0-9]+)$ ]]; }

# ---------------------------------------------------------------------------
# HTTP 原语（一律走网关，带 Bearer + X-Tenant-Id；原始 curl 仅用于 multipart）
# ---------------------------------------------------------------------------

rt_gateway() { printf '%s' "${GATEWAY_URL:-http://127.0.0.1:8080}"; }

rt_get()    { api_call GET "$1"; }
rt_post()   { api_call POST "$1" "${2:-}"; }
rt_put()    { api_call PUT "$1" "${2:-}"; }
rt_delete() { api_call DELETE "$1"; }

# rt_upload <bizId> <file> [bizType]：multipart 表单，part 名固定 file（AttachmentController）。
rt_upload() {
    local biz_id="$1" file="$2" biz_type="${3:-RETROSPECTIVE}"
    local out
    out="$(curl -sS --max-time 30 -X POST \
        "$(rt_gateway)/api/req/attachments?bizType=${biz_type}&bizId=${biz_id}" \
        -H "Accept: application/json" \
        -H "Authorization: Bearer ${API_TOKEN:-}" \
        -H "X-Tenant-Id: ${API_TENANT:-}" \
        -F "file=@${file};type=text/plain" \
        -w '\n%{http_code}' 2>&1)" || true
    HTTP_BODY="$(printf '%s' "$out" | sed '$d')"
    HTTP_CODE="$(printf '%s' "$out" | tail -n1)"
}

# rt_attachment_list <bizId> [bizType]
rt_attachment_list() {
    api_call GET "/api/req/attachments?bizType=${2:-RETROSPECTIVE}&bizId=$1"
}

rt_is2xx() { [[ "${1:-}" =~ ^2[0-9][0-9]$ ]]; }
rt_is4xx() { [[ "${1:-}" =~ ^4[0-9][0-9]$ ]]; }

# 错误码既可能顶层，也可能在 error/detail 里。
rt_err_code() { rt_pick "${1:-}" '.code' '.error.code' '.detail.code' '.errorCode'; }

# 业务 404：有错误码的 404（不是网关/路由的裸 404 页面）。
rt_biz_404() { [[ "${1:-}" == "404" ]] && [[ -n "$(rt_err_code "${2:-}")" ]]; }

# rt_err_detail <body>：detail 压缩成一行（含 list 型 detail，用于 RETRO_ACTIONS_OPEN 的 seq）。
rt_err_detail() {
    rt_json "${1:-}" '(.detail // .error.detail // .detail.detail // {})'
}

rt_detail() {
    local code; code="$(rt_err_code "${HTTP_BODY:-}")"
    printf 'HTTP=%s code=%s body=%s' "${HTTP_CODE:-}" "${code:-<none>}" "$(rt_snippet "${HTTP_BODY:-}")"
}

# 传输层提示：断言失败时告诉人「先修什么」。
rt_hint() {
    case "${HTTP_CODE:-000}" in
        000) printf '网关/服务不可达：make platform-up，并确认 %s 可访问' "$(rt_gateway)" ;;
        401) printf '鉴权失败：确认登录用户与 X-Tenant-Id 正确（make platform-seed）' ;;
        403) printf '权限被拒：检查 sys_action/sys_role_permission 是否已含 retro 权限（V27/RBAC 种子）' ;;
        404) printf '接口或对象不存在：确认 V27 已应用、/api/req/retrospectives 路由已注册' ;;
        5*)  printf '服务端 5xx：看 req-service 日志；这属实现缺陷，门禁不放宽' ;;
        *)   printf '对照契约 §4/§5 修正实现' ;;
    esac
}

# ---------------------------------------------------------------------------
# 登录
# ---------------------------------------------------------------------------

# rt_login <user>：租户 1 的种子用户（gate-fixture 口径）。
rt_login() {
    gate_login_as "$1" || return 1
    [[ -n "${API_TOKEN:-}" && -n "${API_TENANT:-}" ]] || return 1
    return 0
}

# rt_login_tenant <tenantCode> <user> <pass>
rt_login_tenant() { platform_login "$1" "$2" "$3" >/dev/null 2>&1; }

# ---------------------------------------------------------------------------
# MySQL 原语（db_q 已在 lib.sh 里按 PLATFORM_DB_* 建好连接参数）
# ---------------------------------------------------------------------------

rt_sql() { db_q "$1" 2>/dev/null; }

# rt_sql_num <sql>：取第一行第一列；非数字按 0（表不存在时 mysql 报错→空→0）。
rt_sql_num() {
    local v; v="$(rt_sql "$1" | head -n1 | tr -d '[:space:]')"
    [[ "$v" =~ ^-?[0-9]+$ ]] && printf '%s' "$v" || printf '0'
}

rt_table_has() {
    [[ "$(rt_sql_num "SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name = '${1}'")" -gt 0 ]]
}

rt_column_has() {
    [[ "$(rt_sql_num "SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema = DATABASE() AND table_name = '${1}' AND column_name = '${2}'")" -gt 0 ]]
}

rt_user_id() {
    rt_sql "SELECT id FROM sys_user WHERE tenant_id = ${1:-${API_TENANT:-0}} AND username = '${2}' LIMIT 1" | head -n1
}

# rt_rows <sql>：多行单列，拼成空格分隔（用于残留断言前的诊断）。
rt_rows() { rt_sql "$1" | tr '\n' ' ' | sed 's/[[:space:]]*$//'; }

# rt_date_offset +3 / -1（macOS 与 GNU date 都试，失败返回空，调用方断言会红）。
rt_today() { date +%F; }
rt_date_offset() {
    local n="$1" v
    # macOS date 的 -v 语法：正数必须写 +Nd（-v3d 是「把日设为 3 号」而不是 +3 天，曾因此把 D-3 测成 D-1）。
    if [[ "$n" =~ ^- ]]; then v="${n}d"; else v="+${n}d"; fi
    if date -v+1d +%F >/dev/null 2>&1; then
        date -v"${v}" +%F
    elif date -d "+1 day" +%F >/dev/null 2>&1; then
        date -d "${n} days" +%F
    fi
}

# ---------------------------------------------------------------------------
# 编号清单 / 断言 / 汇总（范式同 custom-field-verify.sh，便于跨门禁阅读）
# ---------------------------------------------------------------------------

# rt_manifest_parse <清单数组名>：拆出断言编号与标题。
rt_manifest_parse() {
    local -a src=("$@")
    RETRO_IDS=()
    RETRO_TITLES=()
    local row id title
    for row in "${src[@]}"; do
        id="${row%%|*}"
        title="${row#*|}"
        RETRO_IDS+=("$id")
        RETRO_TITLES+=("$title")
    done
}

rt_title() {
    local i id="$1"
    for ((i = 0; i < ${#RETRO_IDS[@]}; i++)); do
        [[ "${RETRO_IDS[$i]}" == "$id" ]] && { printf '%s' "${RETRO_TITLES[$i]}"; return 0; }
    done
    return 0
}

rt_id_known() {
    local id
    for id in "${RETRO_IDS[@]}"; do [[ "$id" == "$1" ]] && return 0; done
    return 1
}

# rt_ck <编号> <1|0> <标题> [实际] [修复]
# 编号必须出现在清单里，且每条只执行一次；重复/未知都记 FAIL（防止「删断言凑绿」）。
rt_ck() {
    local id="$1" ok="$2" title="$3" actual="${4:-}" fix="${5:-}"
    local n
    RETRO_TOTAL=$((RETRO_TOTAL + 1))
    n=$RETRO_TOTAL
    if ! rt_id_known "$id"; then
        RETRO_FAIL=$((RETRO_FAIL + 1))
        printf '%sFAIL%s [%02d] %-6s %s（未登记的编号，清单里没有）\n' "$RT_C_RED" "$RT_C_OFF" "$n" "$id" "$title"
        return 1
    fi
    case "$RETRO_SEEN" in
        *" ${id} "*)
            RETRO_FAIL=$((RETRO_FAIL + 1))
            printf '%sFAIL%s [%02d] %-6s %s（编号重复执行）\n' "$RT_C_RED" "$RT_C_OFF" "$n" "$id" "$title"
            return 1 ;;
    esac
    RETRO_SEEN="${RETRO_SEEN}${id} "
    if [[ "$ok" == "1" ]]; then
        RETRO_PASS=$((RETRO_PASS + 1))
        printf '%sPASS%s [%02d] %-6s %s\n' "$RT_C_GREEN" "$RT_C_OFF" "$n" "$id" "$title"
        return 0
    fi
    RETRO_FAIL=$((RETRO_FAIL + 1))
    printf '%sFAIL%s [%02d] %-6s %s\n' "$RT_C_RED" "$RT_C_OFF" "$n" "$id" "$title"
    [[ -n "$actual" ]] && printf '     实际: %s\n' "$actual"
    [[ -n "$fix" ]] && printf '     修复: %s\n' "$fix"
    return 1
}

# rt_missing <编号> <实际> <修复>：前置夹具缺失时用，仍记 FAIL（不静默跳过）。
rt_missing() { rt_ck "$1" 0 "$(rt_title "$1")" "$2" "$3"; }

# rt_summary：未执行的编号按 FAIL 计（清单里的断言一条都不许少），打印 RETRO_TOTAL/PASS/FAIL。
rt_summary() {
    local id
    for id in "${RETRO_IDS[@]}"; do
        case "$RETRO_SEEN" in
            *" ${id} "*) ;;
            *)
                RETRO_TOTAL=$((RETRO_TOTAL + 1))
                RETRO_FAIL=$((RETRO_FAIL + 1))
                printf '%sFAIL%s [%02d] %-6s %s（清单要求但未执行）\n' \
                    "$RT_C_RED" "$RT_C_OFF" "$RETRO_TOTAL" "$id" "$(rt_title "$id")"
                ;;
        esac
    done
    printf '\nRETRO_TOTAL=%d PASS=%d FAIL=%d\n' "$RETRO_TOTAL" "$RETRO_PASS" "$RETRO_FAIL"
    [[ "$RETRO_FAIL" -eq 0 ]]
}

# rt_abort <原因>：fail-closed 的出口；先给汇总（便于 CI 直接读数字），再 exit 2。
rt_abort() {
    RETRO_ABORT_REASON="$1"
    printf '\n%s[retro][ABORT]%s %s\n' "$RT_C_RED" "$RT_C_OFF" "$1" >&2
    rt_summary >&2 || true
    printf 'RETRO_ABORT=1\n' >&2
    exit 2
}

# rt_dry_run：只打印清单，不碰网络/DB。
rt_dry_run() {
    local i
    printf 'RETRO_VERIFY_DRY_RUN=1 TOTAL=%d\n' "${#RETRO_IDS[@]}"
    for ((i = 0; i < ${#RETRO_IDS[@]}; i++)); do
        printf '%02d  %-6s %s\n' "$((i + 1))" "${RETRO_IDS[$i]}" "${RETRO_TITLES[$i]}"
    done
}

# ---------------------------------------------------------------------------
# 就绪轮询（唯一允许 sleep 的地方）
# ---------------------------------------------------------------------------

# rt_wait_ready <步骤名> <超时秒> <探测函数...>
rt_wait_ready() {
    local step="$1" max="$2"; shift 2
    local i=0
    while (( i < max )); do
        if "$@"; then
            return 0
        fi
        if (( i == 0 )); then
            rt_info "等待 ${step} …（最多 ${max}s，超时即 abort，不把未跑算通过）"
        fi
        sleep 1
        i=$((i + 1))
    done
    rt_fatal "等待 ${step} 超时（${max}s）"
    rt_fatal "最后一次：HTTP=${HTTP_CODE:-<none>} body=$(rt_snippet "${HTTP_BODY:-}")"
    return 1
}

# rt_backend_ready：req-service 内部健康（status=UP、db=up、flyway 非空）+ 网关可达。
rt_backend_ready() {
    req_ready || return 1
    api_call GET '/api/req/retrospectives?page=1&size=1'
    case "${HTTP_CODE:-000}" in
        000) return 1 ;;
    esac
    return 0
}

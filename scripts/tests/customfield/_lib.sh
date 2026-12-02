#!/usr/bin/env bash
# _lib.sh — R50「自定义字段体系」门禁的共享基座。Source it，不要执行。
#
# 契约：docs/teamflow/DESIGN-CUSTOM-FIELDS.md §3（V26 两表）、§4（7 个接口）、§5（R1–R8 错误码）、
#       §7（演示数据）、§8（验收 S1–S8）、§9（计数同步）。
#
# 只做四件事，复用既有 lib.sh / gate-fixture.sh，不重复造轮子：
#   1. 带租户头 + 可选 X-Project-Id 的请求，以及「定义/生效集/值」三种响应形状的归一化；
#   2. 断言登记与计数（编号来自门禁脚本的 CUSTOM_FIELD_MANIFEST，结尾打印 TOTAL/PASS/FAIL）；
#   3. 条件轮询（禁止 sleep 掩盖未就绪：超时打印哪一步没就绪）；
#   4. 门禁常量集中在这里（§7 演示口径 + 本轮夹具数量 + 6 bizType/7 valueType 白名单）。
#
# 仓库既有约束（我按它写，不绕过）：
#   * scripts/tests/platform/scripts-contract.sh §5 禁止 scripts/ 下调起 Python；JSON 一律 jq；
#   * 宿主 bash 是 3.2：不使用关联数组与小写展开语法；
#   * 失败必须给「实际」+「修复」；接口未实现时记 FAIL 而不是崩掉，也不降级成 WARN。
#
# 为什么不用 gate_fixture_begin/end：它会整租户 reset（删掉演示/别人数据）。
# 本门禁只造自己带 GATE_TAG 的定义与需求，teardown 按 id 与按 tag 双口径精确删。

if [[ -n "${CUSTOMFIELD_LIB_LOADED:-}" ]]; then
    return 0
fi
CUSTOMFIELD_LIB_LOADED=1

# --------------------------------------------------------------------------- 常量（只改这一处）
#
# §7 演示口径（platform-demo-reset 之后；S2-1/S2-5 只读校验，不增删）：
readonly CF_DEMO_FIELDS_REQ="${CF_DEMO_FIELDS_REQ:-3}"
readonly CF_DEMO_REQS="${CF_DEMO_REQS:-13}"
readonly CF_DEMO_COST_CENTER="cost_center"
readonly CF_DEMO_IMPACT="impact_systems"
readonly CF_DEMO_WINDOW="go_live_window"
readonly CF_DEMO_DEFECT="root_cause_type"
readonly CF_PROJ_ORD="PRJ-ORD"
readonly CF_PROJ_VEN="PRJ-VEN-A"
# §3.1 白名单（6 bizType × 7 valueType）；静态自检按表逐个核对。
readonly CF_BIZ_TYPES="REQUIREMENT DEFECT TASK TEST_CASE RELEASE DEPLOY_ORDER"
readonly CF_VALUE_TYPES="TEXT TEXTAREA NUMBER DATE SELECT MULTI_SELECT USER"
readonly CF_SELECT_OPTS="A B C"
readonly CF_MULTI_OPTS="ERP WMS CRM"
readonly CF_SELECT_OPTS_JSON='[{"value":"A","label":"甲"},{"value":"B","label":"乙"},{"value":"C","label":"丙"}]'
readonly CF_MULTI_OPTS_JSON='[{"value":"ERP","label":"ERP"},{"value":"WMS","label":"WMS"},{"value":"CRM","label":"CRM"}]'
# 本轮自造夹具（全部带 GATE_TAG；teardown 只删这些）：
readonly CF_FX_REQS="${CF_FX_REQS:-8}"
readonly CF_FX_TEXT_VALUES="alpha beta"
readonly CF_FX_NUM_VALUES="3 7 11"
readonly CF_NEG_ID="${CF_NEG_ID:-999999999}"
readonly CF_PAGE_SIZE="${CF_PAGE_SIZE:-200}"
readonly CF_LIST_BATCH="${CF_LIST_BATCH:-20}"

CF_TENANT_CODE="${CF_TENANT_CODE:-${PLATFORM_TENANT:-t1}}"
CF_USER_PASS="${CF_USER_PASS:-Passw0rd!}"
CF_ADMIN_USER="${CF_ADMIN_USER:-admin}"
CF_ADMIN_PASS="${CF_ADMIN_PASS:-Admin@12345}"
CF_SNIPPET_LEN="${CF_SNIPPET_LEN:-320}"
readonly CF_MIN_ASSERTIONS="${CF_MIN_ASSERTIONS:-30}"

CF_TOTAL=0
CF_PASS=0
CF_FAIL=0
# 已执行编号用空格分隔的字符串记录（bash 3.2 没有关联数组）。
CF_SEEN=" "
CF_ABORT_REASON=""

CF_RED=$'\033[1;31m'
CF_GREEN=$'\033[1;32m'
CF_CYAN=$'\033[1;36m'
CF_YELLOW=$'\033[1;33m'
CF_RESET=$'\033[0m'

# --------------------------------------------------------------------------- 输出

cf_section() { printf '\n%s== %s ==%s\n' "${CF_CYAN}" "$*" "${CF_RESET}"; }
cf_info() { printf '  %s\n' "$*"; }
cf_fatal() { printf '%s[fatal]%s %s\n' "${CF_RED}" "${CF_RESET}" "$*" >&2; }

cf_snippet() {
    local body="${1:-${HTTP_BODY:-}}"
    printf '%s' "${body}" | tr '\n\r\t' '   ' | cut -c "1-${CF_SNIPPET_LEN}"
}

# --------------------------------------------------------------------------- JSON

# cf_json <body> <jq-expr>：取标量；取不到输出空串。
cf_json() {
    local body="${1:-}" expr="${2:-.}"
    printf '%s' "${body}" | jq -r "(${expr}) // empty" 2>/dev/null
}

# cf_pick <body> [expr...]：按顺序取第一个非空值（响应形状未写死时的双口径，不是降级）。
cf_pick() {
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
cf_list() {
    printf '%s' "${1:-}" | jq -c '
        if type == "array" then .
        elif type == "object" then
            (.items // .list // .rows // .records // .data // .fields // .definitions // [])
        else [] end' 2>/dev/null
}

cf_len() {
    printf '%s' "${1:-}" | jq -r '
        if type == "array" then length
        elif type == "object" then
            ((.total // (.items // .list // .rows // .records // .data // .fields // .definitions // []) | length) // 0)
        else 0 end' 2>/dev/null
}

# cf_codes：列表里每个元素的 code（定义列表/生效集通用），保持返回顺序（不排序：顺序本身是断言）。
cf_codes_ordered() {
    printf '%s' "${1:-}" | jq -r '
        (if type == "array" then .
         else (.items // .list // .rows // .records // .data
               // .fields // .definitions // .effective // []) end) as $l
        | ($l | if type == "array" then .[] else empty end)
        | (.code // .fieldCode // empty) | tostring' 2>/dev/null | tr '\n' ' '
}

# cf_codes：集口径（排序去重），用于集合相等。
cf_codes() {
    cf_codes_ordered "${1:-}" | tr ' ' '\n' | grep -v '^$' | sort | uniq | tr '\n' ' '
}

cf_ids() {
    printf '%s' "${1:-}" | jq -r '
        (if type == "array" then .
         else (.items // .list // .rows // .records // .data // .fields // .definitions // []) end) as $l
        | ($l | if type == "array" then .[] else empty end)
        | (.id // .fieldId // empty) | tostring' 2>/dev/null | sort -n | uniq | tr '\n' ' '
}

# cf_same_set <空格分隔 a> <空格分隔 b>：集合相等（去重排序后逐项比较）。
# 负向自检直接复用同一判据：集合多 1 个必须返回 1（非 0），否则判据永真。
cf_same_set() {
    local a b
    a="$(printf '%s' "${1:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq | tr '\n' ' ')"
    b="$(printf '%s' "${2:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq | tr '\n' ' ')"
    [[ "${a}" == "${b}" ]]
}

# cf_set_in <子集> <超集>：子集是否被包含。
cf_set_in() {
    local a b x
    a="$(printf '%s' "${1:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq)"
    b=" $(printf '%s' "${2:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq | tr '\n' ' ')"
    for x in ${a}; do
        case "${b}" in *" ${x} "*) ;; *) return 1 ;; esac
    done
    return 0
}

cf_intersect() {
    local a b x out=""
    a="$(printf '%s' "${1:-}" | tr ' ' '\n' | grep -v '^$' | sort -n | uniq)"
    b=" $(printf '%s' "${2:-}" | tr ' ' '\n' | grep -v '^$' | tr '\n' ' ') "
    for x in ${a}; do
        case "${b}" in *" ${x} "*) out="${out} ${x}" ;; esac
    done
    printf '%s' "${out}"
}

# cf_seq_eq <空格分隔 a> <空格分隔 b>：顺序敏感比较（生效集的 sortNo 升序靠它，不能用集合判据）。
cf_seq_eq() {
    local a b
    a="$(printf '%s' "${1:-}" | tr -s ' ' ' ' | sed 's/^ //; s/ $//')"
    b="$(printf '%s' "${2:-}" | tr -s ' ' ' ' | sed 's/^ //; s/ $//')"
    [[ "${a}" == "${b}" ]]
}

# cf_sig <values-json> [日期字段空格表]：把「字段 → 值」归一成可比对的一行签名。
# 四处同源（列表/详情/values/导出）逐字段比对都走它，避免日期 "2026-12-01" vs "2026-12-01T00:00:00"
# 这种表示差异被当成不同源（也不反过来把真实差异吞掉）。
cf_sig() {
    local body="${1:-}" dates="${2:-}" keys="" v sig="" k
    if [[ -z "${body}" ]]; then printf ''; return 0; fi
    keys="$(printf '%s' "${body}" | jq -r 'if type=="object" then (keys[] ) else empty end' 2>/dev/null | sort)"
    for k in ${keys}; do
        v="$(printf '%s' "${body}" | jq -r --arg k "${k}" '
            .[$k]
            | if . == null then ""
              elif type == "array" then (map(tostring) | join("|"))
              elif type == "boolean" then (if . then "true" else "false" end)
              elif type == "number" then tostring
              else tostring end' 2>/dev/null)"
        case " ${dates} " in
            *" ${k} "*) v="$(printf '%s' "${v}" | cut -c1-10)" ;;
        esac
        sig="${sig}${k}=${v};"
    done
    printf '%s' "${sig}"
}

# --------------------------------------------------------------------------- HTTP

# 预集成直连模式（默认关闭）：CF_DIRECT=http://127.0.0.1:8099 时绕过网关，
# 把 /api/req 前缀剥掉直接打 req-service，用于「jar 还没重建、门禁还得先自证」的场合。
# 默认空 = 走网关（正常口径），断言一条不变。
CF_DIRECT="${CF_DIRECT:-}"

# cf_url <带 /api/req 前缀的路径> → 完整 URL
cf_url() {
    if [[ -n "${CF_DIRECT}" ]]; then
        printf '%s%s' "${CF_DIRECT%/}" "${1#/api/req}"
    else
        printf '%s%s' "${GATEWAY_URL}" "$1"
    fi
}

# cf_api <method> <path> [body] [projectId]：带 Bearer + X-Tenant-Id（+ 可选 X-Project-Id）。
cf_api() {
    local method="$1" path="$2" body="${3:-}" pid="${4:-}"
    local args=(-H 'Accept: application/json')
    [[ -n "${API_TOKEN:-}" ]] && args+=(-H "Authorization: Bearer ${API_TOKEN}")
    [[ -n "${API_TENANT:-}" ]] && args+=(-H "X-Tenant-Id: ${API_TENANT}")
    [[ -n "${pid}" ]] && args+=(-H "X-Project-Id: ${pid}")
    http_call "${method}" "$(cf_url "${path}")" "${body}" "${args[@]}"
}

cf_get() { cf_api GET "$1"; }
cf_post() { cf_api POST "$1" "${2:-}"; }
cf_put() { cf_api PUT "$1" "${2:-}"; }
cf_delete() { cf_api DELETE "$1"; }
cf_get_p() { cf_api GET "$2" "" "$1"; }
cf_put_p() { cf_api PUT "$2" "${3:-}" "$1"; }

cf_is2xx() { case "${1:-}" in 2??) return 0 ;; *) return 1 ;; esac; }
cf_is4xx() { case "${1:-}" in 4??) return 0 ;; *) return 1 ;; esac; }

# 业务错误码：兼容 {code}、{error:{code}}、{detail:{code}}（platform-common 的 ApiError 是 {code}）。
cf_err_code() { cf_pick "${1:-${HTTP_BODY}}" '.code' '.error.code' '.detail.code'; }
cf_err_detail() { cf_pick "${1:-${HTTP_BODY}}" '.detail' '.error.detail'; }

# 业务 404 vs 路由未落地：Spring 路由缺失的 404 没有 code，业务 404 一定带 code。
cf_biz_404() { [[ -n "$(cf_err_code "${1:-${HTTP_BODY}}")" ]]; }

cf_detail() {
    printf 'HTTP=%s code=%s body=%s' "${HTTP_CODE:-000}" "$(cf_err_code)" "$(cf_snippet)"
}

cf_hint() {
    case "${HTTP_CODE:-000}" in
        404) printf '接口未就绪（404，无业务 code）：该路由尚未落地' ;;
        000) printf '网关/服务不可达（000）' ;;
        401) printf '鉴权失败（401），先确认登录与租户头' ;;
        403) printf '鉴权/权限不足（403）：检查角色与 custom_field.manage' ;;
        5??) printf '服务端错误（%s），先看 req-service 日志' "${HTTP_CODE}" ;;
        *) printf '非 2xx（%s）' "${HTTP_CODE}" ;;
    esac
}

# cf_direct_login <tenantCode> <user> <pass>：只给直连模式用（网关未就绪时自证门禁）。
cf_direct_login() {
    local tenant="$1" user="$2" pass="$3" body
    body="$(jq -n --arg t "${tenant}" --arg u "${user}" --arg p "${pass}" \
        '{tenantCode:$t,username:$u,password:$p}' 2>/dev/null)"
    http_call POST "${CF_DIRECT%/}/auth/login" "${body}"
    if [[ "${HTTP_CODE}" != "200" ]]; then
        cf_info "直连登录失败：HTTP=${HTTP_CODE} ${CF_DIRECT}/auth/login"
        return 1
    fi
    API_TOKEN="$(printf '%s' "${HTTP_BODY}" | jq -r '.token // empty' 2>/dev/null)"
    API_TENANT="$(printf '%s' "${HTTP_BODY}" | jq -r '.tenantId // .user.tenantId // empty' 2>/dev/null)"
    [[ -n "${API_TOKEN}" && -n "${API_TENANT}" ]]
}

# cf_login <user>：t1 种子账号（gate_login_as）+ 校验 token/租户头。
cf_login() {
    local user="${1:-}"
    if [[ -z "${user}" ]]; then cf_fatal "cf_login 缺少用户名"; return 1; fi
    if [[ -n "${CF_DIRECT}" ]]; then
        local pass="${CF_USER_PASS}"
        [[ "${user}" == "${CF_ADMIN_USER}" ]] && pass="${CF_ADMIN_PASS}"
        if ! cf_direct_login "${CF_TENANT_CODE}" "${user}" "${pass}" >/dev/null 2>&1; then
            cf_fatal "登录失败：${CF_TENANT_CODE}/${user}（直连 ${CF_DIRECT}）"
            return 1
        fi
        return 0
    fi
    if ! gate_login_as "${user}" >/dev/null 2>&1; then
        cf_fatal "登录失败：${CF_TENANT_CODE}/${user}"
        return 1
    fi
    [[ -n "${API_TOKEN:-}" && -n "${API_TENANT:-}" ]]
}

# cf_login_tenant <tenantCode> <user> <pass>：跨租户探针（t2 不在 t1 种子里）。
cf_login_tenant() {
    local tenant="$1" user="$2" pass="$3"
    if [[ -n "${CF_DIRECT}" ]]; then
        cf_direct_login "${tenant}" "${user}" "${pass}" >/dev/null 2>&1 || return 1
        return 0
    fi
    platform_login "${tenant}" "${user}" "${pass}" >/dev/null 2>&1 || return 1
    [[ -n "${API_TOKEN:-}" && -n "${API_TENANT:-}" ]]
}

# --------------------------------------------------------------------------- DB

cf_sql() { db_q "$1"; }
cf_sql_num() {
    local n
    n="$(cf_sql "$1" | head -n1)"
    case "${n:-}" in
        '' | *[!0-9-]*) printf '0' ;;
        *) printf '%s' "${n}" ;;
    esac
}
cf_table_has() {
    [[ "$(cf_sql_num "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='$1'")" != "0" ]]
}
cf_column_has() {
    [[ "$(cf_sql_num "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='$1' AND column_name='$2'")" != "0" ]]
}
cf_user_id() { cf_sql "SELECT id FROM sys_user WHERE tenant_id=${1:-0} AND username='$2'" | head -n1; }
cf_csv() { printf '%s' "${1:-}" | tr -s ' ' ',' | sed 's/^,//; s/,$//'; }
cf_csv_or0() { local c; c="$(cf_csv "${1:-}")"; printf '%s' "${c:-0}"; }

# --------------------------------------------------------------------------- 自定义字段原语（§4）

# cf_admin_list [bizType] [projectId] [enabled]：GET /admin/custom-fields
cf_admin_list() {
    local biz="${1:-}" pid="${2:-}" en="${3:-}" q=""
    [[ -n "${biz}" ]] && q="${q}&bizType=${biz}"
    [[ -n "${pid}" ]] && q="${q}&projectId=${pid}"
    [[ -n "${en}" ]] && q="${q}&enabled=${en}"
    cf_get "/api/req/admin/custom-fields?page=1&size=${CF_PAGE_SIZE}${q}"
    AFL_HTTP="${HTTP_CODE}"
    AFL_BODY="${HTTP_BODY}"
}

# cf_admin_create <json-body>：POST /admin/custom-fields（201 期望）
cf_admin_create() {
    cf_post /api/req/admin/custom-fields "$1"
    ADC_HTTP="${HTTP_CODE}"
    ADC_BODY="${HTTP_BODY}"
    ADC_ID="$(cf_pick "${ADC_BODY}" '.id' '.field.id' '.view.id')"
    case "${ADC_ID}" in '' | *[!0-9]*) ADC_ID="" ;; esac
}

# cf_admin_update <id> <json-body>：PUT（部分字段；code/valueType/bizType 不可改）
cf_admin_update() {
    cf_put "/api/req/admin/custom-fields/$1" "$2"
    ADU_HTTP="${HTTP_CODE}"
    ADU_BODY="${HTTP_BODY}"
}

# cf_admin_delete <id>：DELETE（有值时 200 + {deletedValues:n}，§4；任务卡写 204，见门禁报告 G2）
cf_admin_delete() {
    cf_delete "/api/req/admin/custom-fields/$1"
    ADD_HTTP="${HTTP_CODE}"
    ADD_BODY="${HTTP_BODY}"
}

# cf_effective [bizType] [projectId]：GET /custom-fields/effective
cf_effective() {
    # 必须分两句：`local a=1 b="?${a}"` 里所有词先展开再赋值，set -u 下 ${a} 还没值就会 unbound。
    local biz="${1:-REQUIREMENT}" pid="${2:-}"
    local q="?bizType=${biz}"
    [[ -n "${pid}" ]] && q="${q}&projectId=${pid}"
    cf_get "/api/req/custom-fields/effective${q}"
    EFF_HTTP="${HTTP_CODE}"
    EFF_BODY="${HTTP_BODY}"
}

# cf_values_get <bizType> <bizId>：GET /custom-fields/values（{code:value}）
cf_values_get() {
    local biz="$1" biz_id="$2"
    cf_get "/api/req/custom-fields/values?bizType=${biz}&bizId=${biz_id}"
    VG_HTTP="${HTTP_CODE}"
    VG_BODY="${HTTP_BODY}"
    # 兼容 {values:{...}} 与裸 {code:value} 两种包装（§4 写的是 {fieldCode: value}）。
    VG_VALUES="$(printf '%s' "${VG_BODY}" | jq -c '
        if type=="object" and (.values|type)=="object" then .values
        elif type=="object" then (del(.bizType,.bizId,.entityType,.entityId,.fields) | with_entries(select(.key|test("^[a-z][a-z0-9_]*$"))))
        else {} end' 2>/dev/null)"
    [[ -n "${VG_VALUES}" ]] || VG_VALUES='{}'
}

# cf_values_put <bizType> <bizId> <values-json-object>：PUT /custom-fields/values
cf_values_put() {
    local biz="$1" biz_id="$2" vals="$3" body
    body="$(jq -cn --argjson v "${vals:-{\}}" '{values:$v}')"
    cf_put "/api/req/custom-fields/values?bizType=${biz}&bizId=${biz_id}" "${body}"
    VP_HTTP="${HTTP_CODE}"
    VP_BODY="${HTTP_BODY}"
}

# 定义 id（DB 真值，按 code 定位；不存在输出空）。
cf_def_id() { # <code> [bizType]
    local biz="${2:-REQUIREMENT}"
    cf_sql "SELECT id FROM custom_field_def WHERE tenant_id=${TENANT_ID:-0} AND biz_type='${biz}' AND code='$1' ORDER BY scope_project_id IS NULL DESC, id LIMIT 1" | head -n1
}

# 定义行数（DB 真值）：cf_def_count <code> [bizType]
cf_def_count() {
    local biz="${2:-REQUIREMENT}"
    cf_sql_num "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id=${TENANT_ID:-0} AND biz_type='${biz}' AND code='$1'"
}

# 值行数（DB 真值）：cf_val_count <bizType> <bizId> [code]
cf_val_count() {
    local biz="$1" biz_id="$2" code="${3:-}" extra=""
    if [[ -n "${code}" ]]; then
        extra=" AND field_id IN (SELECT id FROM custom_field_def WHERE tenant_id=${TENANT_ID:-0} AND biz_type='${biz}' AND code='${code}')"
    fi
    cf_sql_num "SELECT COUNT(*) FROM custom_field_value WHERE tenant_id=${TENANT_ID:-0} AND biz_type='${biz}' AND biz_id=${biz_id:-0}${extra}"
}

# 值「真值集合」：从库里按 §3.2 的列口径拼出 code → 值（null = 该行存在但列为空）。
# TEXT/TEXTAREA/USER 走 value_text；NUMBER 走 value_number；DATE 走 value_date；
# SELECT/MULTI_SELECT 的落库列 §3.2 没写死（见门禁报告 G7），这里取「三列里非空的那个」，
# 只用于「库里到底有没有这个值」的真值核对，不用于断言列名。
cf_db_value_rows() { # <bizType> <bizId>
    cf_sql "SELECT d.code,
                   CASE d.value_type
                     WHEN 'NUMBER' THEN COALESCE(CAST(v.value_number AS CHAR),'')
                     WHEN 'DATE' THEN COALESCE(DATE_FORMAT(v.value_date,'%Y-%m-%d'),'')
                     ELSE COALESCE(v.value_text, JSON_UNQUOTE(JSON_EXTRACT(v.value_json,'\$')),
                                   CAST(v.value_number AS CHAR), DATE_FORMAT(v.value_date,'%Y-%m-%d'), '')
                   END
            FROM custom_field_value v JOIN custom_field_def d
              ON d.id=v.field_id AND d.tenant_id=v.tenant_id
            WHERE v.tenant_id=${TENANT_ID:-0} AND v.biz_type='$1' AND v.biz_id=${2:-0}
            ORDER BY d.sort_no, d.id" 2>/dev/null
}

# performance_schema：统计「读 custom_field_value 的 SELECT」累计执行次数（S4 批量口径）。
# 只匹配这张表，避免把页面轮询算进来；不可观测时返回空串（调用方走结构口径，见任务卡允许的退路）。
cf_ps_value_selects() {
    cf_sql "SELECT COALESCE(SUM(COUNT_STAR),0) FROM performance_schema.events_statements_summary_by_digest
            WHERE DIGEST_TEXT LIKE '%custom_field_value%' AND DIGEST_TEXT LIKE 'SELECT%'" 2>/dev/null | head -n1
}

# --------------------------------------------------------------------------- 断言

cf_manifest_parse() {
    local row
    CF_M_IDS=()
    CF_M_TITLES=()
    for row in "${CUSTOM_FIELD_MANIFEST[@]}"; do
        CF_M_IDS+=("${row%%|*}")
        CF_M_TITLES+=("${row#*|}")
    done
}

cf_title() {
    local id="$1" i
    for ((i = 0; i < ${#CF_M_IDS[@]}; i++)); do
        if [[ "${CF_M_IDS[$i]}" == "${id}" ]]; then
            printf '%s' "${CF_M_TITLES[$i]}"
            return 0
        fi
    done
    printf ''
}

cf_id_known() {
    local id="$1" i
    for ((i = 0; i < ${#CF_M_IDS[@]}; i++)); do
        [[ "${CF_M_IDS[$i]}" == "${id}" ]] && return 0
    done
    return 1
}

# cf_ck <编号> <1|0> <实际> [修复]：编号必须在清单里且只执行一次；每条 FAIL 打印编号/描述/期望 vs 实际/修复。
cf_ck() {
    local id="$1" ok="$2" detail="${3:-}" fix="${4:-}" title
    if ! cf_id_known "${id}"; then
        CF_TOTAL=$((CF_TOTAL + 1))
        CF_FAIL=$((CF_FAIL + 1))
        printf '%sFAIL%s [%02d] %s 不在 CUSTOM_FIELD_MANIFEST 里（清单/实现漂移）\n' \
            "${CF_RED}" "${CF_RESET}" "${CF_TOTAL}" "${id}"
        return 0
    fi
    case "${CF_SEEN}" in
        *" ${id} "*)
            CF_TOTAL=$((CF_TOTAL + 1))
            CF_FAIL=$((CF_FAIL + 1))
            printf '%sFAIL%s [%02d] %s 重复执行（编号必须唯一）\n' \
                "${CF_RED}" "${CF_RESET}" "${CF_TOTAL}" "${id}"
            return 0
            ;;
    esac
    CF_SEEN="${CF_SEEN}${id} "
    title="$(cf_title "${id}")"
    CF_TOTAL=$((CF_TOTAL + 1))
    if [[ "${ok}" == "1" ]]; then
        CF_PASS=$((CF_PASS + 1))
        printf '%sPASS%s [%02d] %-5s %s\n' "${CF_GREEN}" "${CF_RESET}" "${CF_TOTAL}" "${id}" "${title}"
        [[ -n "${detail}" ]] && printf '     证据: %s\n' "${detail}"
    else
        CF_FAIL=$((CF_FAIL + 1))
        printf '%sFAIL%s [%02d] %-5s %s\n' "${CF_RED}" "${CF_RESET}" "${CF_TOTAL}" "${id}" "${title}"
        printf '     实际: %s\n' "${detail:-<空>}"
        printf '     修复: %s\n' "${fix:-见 docs/teamflow/DESIGN-CUSTOM-FIELDS.md §8 对应行}"
    fi
    return 0
}

# --------------------------------------------------------------------------- 就绪与轮询

# cf_wait_ready <步骤名> <最大秒> <探测函数> [提示]：每秒探测一次，禁止盲 sleep。
cf_wait_ready() {
    local step="$1" max="${2:-30}" probe="$3" hint="${4:-}" i=0
    while ((i < max)); do
        if "${probe}"; then
            printf '  [ready] %s（%ss）\n' "${step}" "${i}"
            return 0
        fi
        sleep 1
        i=$((i + 1))
    done
    cf_fatal "未就绪：${step} 在 ${max}s 内未通过探测（最后一次 HTTP ${HTTP_CODE:-000}）${hint:+；${hint}}"
    return 1
}

# 后端就绪判据：健康检查 UP + /products 路由已落地（不是 404）。
# 无 token 时 401 说明鉴权先于路由，不能当判据——所以先登录 admin 再探测。
cf_backend_ready() {
    req_ready || return 1
    cf_login admin >/dev/null 2>&1 || return 1
    cf_get "/api/req/products"
    [[ "${HTTP_CODE}" == "200" ]] || return 1
    return 0
}

# --------------------------------------------------------------------------- 数值/格式判据

cf_eq_int() { [[ "${1:-}" == "${2:-}" ]]; }

cf_eq_num() {
    awk -v a="${1:-x}" -v b="${2:-y}" 'BEGIN {
        if (a !~ /^-?[0-9]+([.][0-9]+)?$/ || b !~ /^-?[0-9]+([.][0-9]+)?$/) exit 2
        exit !((a + 0) == (b + 0))
    }'
}

cf_num() {
    local body="${1:-}" path="${2:-.}" n
    n="$(printf '%s' "${body}" | jq -r "${path} | if type==\"number\" then tostring elif type==\"string\" then . else empty end" 2>/dev/null)"
    case "${n:-}" in
        '' | *[!0-9.-]*) printf '' ;;
        *) printf '%s' "${n}" ;;
    esac
}

# --------------------------------------------------------------------------- 导出（CSV）

# cf_export_csv <path> <outfile>：走网关带 token/租户头下载 CSV（不要用 cf_get，它按 JSON 解析）。
cf_export_csv() {
    local path="$1" out="$2" meta
    meta="$(curl -sS --max-time 40 -o "${out}" -w '%{http_code}|%{content_type}' \
        -H "Authorization: Bearer ${API_TOKEN}" -H "X-Tenant-Id: ${API_TENANT}" \
        "$(cf_url "${path}")" 2>/dev/null)"
    EXPORT_HTTP="${meta%%|*}"
    EXPORT_CTYPE="${meta#*|}"
}

# 第 n 行（1 起）；第 1 行是水位线，第 2 行是表头。
cf_csv_line() { sed -n "$2p" "$1" 2>/dev/null | tr -d '\r'; }

# 需求 code 所在的数据行（导出行首列是 code）。
cf_csv_row_of() {
    local file="$1" code="$2"
    awk -F',' -v c="${code}" 'NR > 2 { for (i = 1; i <= NF; i++) if ($i == c) { print; exit } }' "${file}" 2>/dev/null
}

# cf_csv_cells <line>：按「引号外逗号」切分成一行一列（MULTI_SELECT 的值会带逗号并被引号包住，
# 用 -F, 硬切会把后面的列整体错位，导出的列序断言就假红/假绿）。
cf_csv_cells() {
    printf '%s' "$1" | awk '{
        n = length($0); cur = ""; inq = 0
        for (i = 1; i <= n; i++) {
            c = substr($0, i, 1)
            if (c == "\"") {
                if (inq && substr($0, i + 1, 1) == "\"") { cur = cur "\""; i++ }
                else { inq = 1 - inq }
            } else if (c == "," && !inq) {
                print cur; cur = ""
            } else {
                cur = cur c
            }
        }
        print cur
    }'
}

# 表头列数（引号外逗号计数）。
cf_csv_ncols() {
    cf_csv_cells "$1" | wc -l | tr -d ' '
}

# cf_csv_cell <line> <n>：取第 n 列（1 起）。
cf_csv_cell() {
    cf_csv_cells "$1" | sed -n "$2p"
}

# cf_csv_col_index <header-line> <col-name>：列名在表头里的位置（1 起）；找不到输出空。
cf_csv_col_index() {
    cf_csv_cells "$1" | awk -v want="$2" '{ i++; if ($0 == want) { print i; exit } }'
}

# --------------------------------------------------------------------------- 收口

cf_summary() {
    local expected="${#CF_M_IDS[@]}" missing="" unseen=0 i failn
    for ((i = 0; i < expected; i++)); do
        case "${CF_SEEN}" in
            *" ${CF_M_IDS[$i]} "*) ;;
            *)
                missing="${missing} ${CF_M_IDS[$i]}"
                unseen=$((unseen + 1))
                ;;
        esac
    done
    failn=$((CF_FAIL + unseen))
    printf '\n'
    if [[ -n "${missing}" ]]; then
        printf '%s未执行断言:%s%s\n' "${CF_YELLOW}" "${CF_RESET}" "${missing}"
    fi
    if [[ -n "${CF_ABORT_REASON}" ]]; then
        printf 'CUSTOM_FIELD_VERIFY_ABORTED=%s\n' "${CF_ABORT_REASON}"
    fi
    printf 'CUSTOM_FIELD_TOTAL=%d PASS=%d FAIL=%d\n' "${expected}" "${CF_PASS}" "${failn}"
    if ((failn == 0)) && ((CF_PASS == expected)); then
        return 0
    fi
    return 1
}

cf_abort() {
    CF_ABORT_REASON="${1:-unknown}"
    cf_fatal "门禁中止：${CF_ABORT_REASON}"
    cf_summary
    exit 2
}

# --------------------------------------------------------------------------- 离线模式

cf_dry_run() {
    local i
    printf 'CUSTOM_FIELD_VERIFY_DRY_RUN=1 TOTAL=%d\n' "${#CF_M_IDS[@]}"
    for ((i = 0; i < ${#CF_M_IDS[@]}; i++)); do
        printf '%02d  %-5s %s\n' "$((i + 1))" "${CF_M_IDS[$i]}" "${CF_M_TITLES[$i]}"
    done
}

#!/usr/bin/env bash
# =============================================================================
# R52 发布单据化门禁 —— 原语库（scripts/tests/releaseorder/_lib.sh）
#
# 只提供「怎么说」的原语（计数、HTTP、JSON、DB、断言编号），不放业务断言。
# 业务断言全部在 scripts/release-order-verify.sh 里，按契约 §8 的 S1–S8 分组。
#
# 设计口径（与 tests/retro/_lib.sh 一致）：
#   * 断言编号必须先登记在 MANIFEST 里；未登记或重复执行一律 FAIL——
#     这样"漏跑一条"不会被当成"通过"。
#   * 健康检查/前置夹具失败走 rl_abort：打印汇总（未执行条目记 FAIL）并 exit 2。
#   * 唯一的 sleep 在 rl_wait_ready：允许轮询等待就绪，不允许用 sleep 掩盖未就绪。
#
# 依赖（由调用方先 source）：scripts/lib.sh（api_call/db_q/platform_login/GATEWAY_URL）、
# scripts/lib/gate-fixture.sh（gate_login_as）。
# =============================================================================

[[ -n "${RELEASEORDER_LIB_LOADED:-}" ]] && return 0
RELEASEORDER_LIB_LOADED=1

# 契约 §8 要求 ≥28 条；脚本自身按 32 条实现，这里只做下限守卫。
RELEASEORDER_MIN_ASSERTIONS="${RELEASEORDER_MIN_ASSERTIONS:-28}"

RL_USER_PASS='Passw0rd!'
RL_ADMIN_USER='admin'
RL_ADMIN_PASS='Admin@12345'

RL_TOTAL=0
RL_PASS=0
RL_FAIL=0
RL_SEEN=" "
RL_MANIFEST_IDS=()
RL_MANIFEST_TITLES=()

# teardown 之后由 check_s8 读取的双口径残留计数（-1 = 未能统计）
RL_RESIDUAL_BY_ID=-1
RL_RESIDUAL_BY_TAG=-1

if [[ -t 1 ]]; then
    RL_C_GREEN=$'\033[32m'
    RL_C_RED=$'\033[31m'
    RL_C_YELLOW=$'\033[33m'
    RL_C_DIM=$'\033[2m'
    RL_C_OFF=$'\033[0m'
else
    RL_C_GREEN=''; RL_C_RED=''; RL_C_YELLOW=''; RL_C_DIM=''; RL_C_OFF=''
fi

# ------------------------------------------------------------------ 输出
rl_section() { printf '\n%s=== %s ===%s\n' "$RL_C_DIM" "$1" "$RL_C_OFF"; }
rl_info()    { printf '%s\n' "$1"; }
rl_note()    { printf '%s- %s%s\n' "$RL_C_DIM" "$1" "$RL_C_OFF"; }
rl_warn()    { printf '%s! %s%s\n' "$RL_C_YELLOW" "$1" "$RL_C_OFF"; }
rl_fatal()   { printf '%sFATAL: %s%s\n' "$RL_C_RED" "$1" "$RL_C_OFF" >&2; }
rl_snippet() { printf '%s%s%s\n' "$RL_C_DIM" "$1" "$RL_C_OFF"; }

# ------------------------------------------------------------------ JSON
# rl_json <body> <jq 表达式>：取单值（-r，失败返回空）
rl_json() { printf '%s' "$1" | jq -r "$2" 2>/dev/null; }

# rl_pick <body> <expr>...：返回第一个非空取值（兼容不同包装层）
rl_pick() {
    local body="$1"; shift
    local e v
    for e in "$@"; do
        v="$(printf '%s' "$body" | jq -r "$e // empty" 2>/dev/null)"
        if [[ -n "$v" && "$v" != "null" ]]; then
            printf '%s' "$v"
            return 0
        fi
    done
    return 1
}

# rl_list <body> <expr>：归一成一行一个（数组或单值）
rl_list() { printf '%s' "$1" | jq -r "($2) | if type == \"array\" then .[] else tostring end" 2>/dev/null; }
rl_len()  { printf '%s' "$1" | jq -r "($2) | if type == \"array\" then length else 0 end" 2>/dev/null; }
rl_has()  { rl_pick "$1" "$2" >/dev/null 2>&1; }

# rl_set_has <body> <expr 指向数组> <期望成员>：数组里是否有该成员（字符串比较）
rl_set_has() {
    local body="$1" expr="$2" want="$3" v
    while IFS= read -r v; do
        [[ "$v" == "$want" ]] && return 0
    done <<<"$(rl_list "$body" "$expr")"
    return 1
}

rl_id_of()   { rl_pick "$1" '.id' '.view.id'; }
rl_code_of() { rl_pick "$1" '.code' '.error.code' '.detail.code' '.errorCode'; }
rl_status_of() { printf '%s' "${HTTP_CODE:-}"; }

# 机器码：平台把业务码放在 .code，异常包装时可能在 .error.code / .detail.code
rl_err_code() { rl_pick "$1" '.code' '.error.code' '.detail.code' '.errorCode'; }
rl_err_detail() { printf '%s' "$1" | jq -c '.detail // .error.detail // empty' 2>/dev/null; }

# rl_detail <label>：失败时的证据行（HTTP + 机器码 + 正文片段），保持单行可 grep
rl_detail() {
    local label="${1:-响应}" code body
    code="$(rl_err_code "$HTTP_BODY")"
    body="$(printf '%s' "${HTTP_BODY:-}" | tr '\n' ' ' | cut -c1-260)"
    printf '%s HTTP=%s code=%s body=%s' "$label" "${HTTP_CODE:-?}" "${code:--}" "$body"
}

# rl_hint <http> <code>：按状态码给"怎么修"
rl_hint() {
    local http="${1:-}" code="${2:-}"
    if [[ -z "$http" ]]; then
        printf '服务不可达：先 make platform-up 并确认 req-service 健康（%s/internal/health）' "${REQ_URL:-?}"
        return 0
    fi
    case "$http" in
        401|403) printf '鉴权/权限问题：确认已用 t1 租户对应角色登录（403 多为角色缺 deploy:plan 或 deploy.action.execute）' ;;
        404)     printf '路由或资源不存在：确认 req-service 已部署该接口（r52 需要 V28 迁移已应用）' ;;
        409)     printf '业务前置不满足（code=%s）：按 detail 修正夹具或调用顺序后再试' "$code" ;;
        400)     printf '入参被拒（code=%s）：对照契约 §4 的字段名字与枚举值' "$code" ;;
        2*)      printf '预期失败却成功：确认断言口径与该接口的契约一致' ;;
        *)       printf '非预期响应（code=%s）：先看 body 片段定位' "$code" ;;
    esac
}

# ------------------------------------------------------------------ HTTP
rl_is2xx() { [[ "${HTTP_CODE:-}" =~ ^2[0-9][0-9]$ ]]; }
rl_is()    { [[ "${HTTP_CODE:-}" == "$1" ]]; }

rl_get()    { api_call GET "$1"; }
rl_post()   { api_call POST "$1" "${2-{\}}"; }
rl_put()    { api_call PUT "$1" "${2-{\}}"; }
rl_delete() { api_call DELETE "$1"; }

# rl_upload <path> <file> [curl -F 额外项...]
# 附件上传是 multipart，走不了 api_call 的 JSON 通道；part 名必须是 file。
rl_upload() {
    local path="$1" file="$2"; shift 2
    local out
    out="$(curl -sS --max-time 25 -X POST \
        -H 'Accept: application/json' \
        ${API_TOKEN:+-H "Authorization: Bearer ${API_TOKEN}"} \
        ${API_TENANT:+-H "X-Tenant-Id: ${API_TENANT}"} \
        -F "file=@${file}" "$@" \
        -w '\n%{http_code}' \
        "${GATEWAY_URL}${path}")"
    HTTP_CODE="${out##*$'\n'}"
    HTTP_BODY="${out%$'\n'*}"
    return 0
}

# ------------------------------------------------------------------ 登录
rl_login() { gate_login_as "$1" >/dev/null 2>&1 && [[ -n "${API_TOKEN:-}" && -n "${API_TENANT:-}" ]]; }
rl_login_tenant() { platform_login "${2:-t1}" "$1" "$3" >/dev/null 2>&1 && [[ -n "${API_TOKEN:-}" && -n "${API_TENANT:-}" ]]; }
rl_as_admin() { rl_login "$RL_ADMIN_USER" || return 1; }

# ------------------------------------------------------------------ DB
rl_sql()     { db_q "$1"; }
rl_sql_num() { local v; v="$(db_q "$1" 2>/dev/null | head -1)"; printf '%s' "${v:-0}"; }
rl_table_has()  { [[ -n "$(db_q "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='$1' LIMIT 1")" ]]; }
rl_column_has() { [[ -n "$(db_q "SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='$1' AND column_name='$2' LIMIT 1")" ]]; }

# 把整数列表拼成 SQL 的 IN 列表；空列表给 0（不匹配任何行）
rl_in_list() {
    local out="" v
    for v in "$@"; do [[ -n "$v" ]] && out="${out:+$out,}$v"; done
    printf '%s' "${out:-0}"
}

# ------------------------------------------------------------------ 日期
rl_today() { date +%F; }

# rl_date_offset <±N>：相对今天偏移 N 天（macOS date -v / GNU date -d 双兜底）
rl_date_offset() {
    local n="$1" out=""
    if [[ "$n" == -* ]]; then
        out="$(date -v"${n}"d +%F 2>/dev/null)" || out=""
        [[ -z "$out" ]] && out="$(date -d "${n#-} days ago" +%F 2>/dev/null)"
    else
        out="$(date -v+"${n}"d +%F 2>/dev/null)" || out=""
        [[ -z "$out" ]] && out="$(date -d "+${n} days" +%F 2>/dev/null)"
    fi
    printf '%s' "$out"
    [[ -n "$out" ]]
}

# ------------------------------------------------------------------ 清单与断言
# rl_manifest_parse "S1-1|标题" ...
rl_manifest_parse() {
    local item id title
    for item in "$@"; do
        id="${item%%|*}"
        title="${item#*|}"
        RL_MANIFEST_IDS+=("$id")
        RL_MANIFEST_TITLES+=("$title")
    done
}

rl_manifest_size() { printf '%s' "${#RL_MANIFEST_IDS[@]}"; }

rl_manifest_has() {
    local want="$1" id
    for id in "${RL_MANIFEST_IDS[@]}"; do
        [[ "$id" == "$want" ]] && return 0
    done
    return 1
}

rl_title() {
    local want="$1" i
    for i in "${!RL_MANIFEST_IDS[@]}"; do
        if [[ "${RL_MANIFEST_IDS[$i]}" == "$want" ]]; then
            printf '%s' "${RL_MANIFEST_TITLES[$i]}"
            return 0
        fi
    done
    return 1
}

rl_seen() { case "$RL_SEEN" in *" $1 "*) return 0 ;; *) return 1 ;; esac; }

# rl_ck <编号> <描述> <判定结果(0=过)> [实际] [修复]
# 编号必须预先登记且只能执行一次——漏登记/重复执行都算 FAIL。
rl_ck() {
    local id="$1" desc="$2" ok="$3" actual="${4:-}" fix="${5:-}"
    RL_TOTAL=$((RL_TOTAL + 1))
    local label
    label="$(printf '[%02d]' "$RL_TOTAL")"

    if ! rl_manifest_has "$id"; then
        RL_FAIL=$((RL_FAIL + 1))
        printf '%sFAIL%s %s %-6s %s\n' "$RL_C_RED" "$RL_C_OFF" "$label" "$id" "$desc"
        printf '       实际: 断言编号 %s 未登记在本脚本 MANIFEST 里\n' "$id"
        printf '       修复: 先把 %s 加进 RELEASE_ORDER_MANIFEST（编号+标题）\n' "$id"
        return 1
    fi
    if rl_seen "$id"; then
        RL_FAIL=$((RL_FAIL + 1))
        printf '%sFAIL%s %s %-6s %s\n' "$RL_C_RED" "$RL_C_OFF" "$label" "$id" "$desc"
        printf '       实际: 断言 %s 被重复执行（编号唯一性是门禁的一部分）\n' "$id"
        printf '       修复: 检查 check_s* 里是否有多处 rl_ck %s\n' "$id"
        return 1
    fi
    RL_SEEN="$RL_SEEN$id "

    if [[ "$ok" -eq 0 ]]; then
        RL_PASS=$((RL_PASS + 1))
        printf '%sOK%s   %s %-6s %s\n' "$RL_C_GREEN" "$RL_C_OFF" "$label" "$id" "$desc"
        return 0
    fi
    RL_FAIL=$((RL_FAIL + 1))
    printf '%sFAIL%s %s %-6s %s\n' "$RL_C_RED" "$RL_C_OFF" "$label" "$id" "$desc"
    [[ -n "$actual" ]] && printf '       实际: %s\n' "$actual"
    if [[ -n "$fix" ]]; then
        printf '       修复: %s\n' "$fix"
    elif [[ -n "${HTTP_CODE:-}" ]]; then
        printf '       修复: %s\n' "$(rl_hint "$HTTP_CODE" "$(rl_err_code "$HTTP_BODY")")"
    fi
    return 1
}

# rl_missing <编号> <描述> <原因>：前置条件没搭起来时记 FAIL（不静默跳过）
rl_missing() {
    rl_ck "$1" "$2" 1 "前置夹具缺失：$3" "修 build_fixtures 里对应的建单/建版本调用；不要用跳过冒充通过"
}

rl_summary() {
    local id i
    for i in "${!RL_MANIFEST_IDS[@]}"; do
        id="${RL_MANIFEST_IDS[$i]}"
        if ! rl_seen "$id"; then
            RL_TOTAL=$((RL_TOTAL + 1))
            RL_FAIL=$((RL_FAIL + 1))
            printf '%sFAIL%s [%02d] %-6s %s\n' "$RL_C_RED" "$RL_C_OFF" "$RL_TOTAL" "$id" "${RL_MANIFEST_TITLES[$i]}"
            printf '       实际: 该断言未被执行（前序步骤失败或漏调用）\n'
            printf '       修复: 修掉前序失败；未执行条目一律记 FAIL，保证 total 恒定\n'
        fi
    done
    printf '\nRELEASE_ORDER_TOTAL=%d PASS=%d FAIL=%d\n' "$RL_TOTAL" "$RL_PASS" "$RL_FAIL"
    [[ "$RL_FAIL" -eq 0 ]]
}

# rl_abort <原因>：前置条件不满足时 fail-closed（未执行条目记 FAIL，exit 2）
rl_abort() {
    local why="$1"
    printf '\n%sRELEASE_ORDER_ABORT: %s%s\n' "$RL_C_RED" "$why" "$RL_C_OFF" >&2
    rl_summary >/dev/null 2>&1
    printf 'RELEASE_ORDER_ABORT=1 REASON=%s\n' "$why"
    printf 'RELEASE_ORDER_TOTAL=%d PASS=%d FAIL=%d\n' "$RL_TOTAL" "$RL_PASS" "$RL_FAIL"
    exit 2
}

rl_dry_run() {
    local i id
    printf 'RELEASE_ORDER_VERIFY_DRY_RUN=1 TOTAL=%s\n' "$(rl_manifest_size)"
    for i in "${!RL_MANIFEST_IDS[@]}"; do
        printf '  %-6s %s\n' "${RL_MANIFEST_IDS[$i]}" "${RL_MANIFEST_TITLES[$i]}"
    done
}

# ------------------------------------------------------------------ 就绪
# rl_wait_ready <步骤名> <最多秒数> <探针命令...>：每秒轮询，超时 fail-closed
rl_wait_ready() {
    local step="$1" max="$2"; shift 2
    local waited=0
    while (( waited < max )); do
        if "$@" >/dev/null 2>&1; then
            return 0
        fi
        sleep 1
        waited=$((waited + 1))
    done
    rl_fatal "${step} 在 ${max}s 内未就绪"
    return 1
}

rl_backend_ready() { req_ready; }

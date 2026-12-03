#!/usr/bin/env bash
# tests/poolquery/_lib.sh — r54「需求池组合查询 + 可保存视图」门禁公共库。
#
# 契约：docs/teamflow/DESIGN-POOL-QUERY.md §3（pool_view 表）、§4（接口/多值/运算符/
# definition 规范形）、§5 R1–R7、§7（演示数据）、§8 S1–S8。
#
# 与 scripts/tests/pool/_lib.sh 的关系：本文件复用它的分层思路（HTTP 双记 code+body、
# 业务 404 与「路由未落地 404」区分、清单编号先登记后执行），但独立实现，避免两套门禁
# 互相牵动。与 sprint 门禁一致：**不调用 gate_fixture_begin**（它会整租户 demo-reset，
# 与并行后端/并行门禁冲突），改用本轮 tag + 登记表自清理，并做双口径残留断言。
#
# 由 scripts/pool-query-verify.sh source；不单独执行。

# ===================== 常量（集中，改口径只改这里） =====================
PQ_TENANT_CODE="t1"
PQ_USER_PASS="Passw0rd!"
PQ_USER_ADMIN="admin"     # 平台管理员（可建 SHARED）
PQ_USER_OWNER="pm"        # 产品经理-张：PRIVATE 属主、普通角色
PQ_USER_OTHER="po1"       # 二级企业负责人-王：同租户「他人」
PQ_USER_PLAIN="dev1"      # 纯普通角色（无 SHARED 权限）

# §7 演示视图：demo-reset 后固定 2 张。
PQ_DEMO_VIEW_COUNT=2
PQ_DEMO_PRIVATE_NAME="我的待评审"
PQ_DEMO_PRIVATE_OWNER="pm"
PQ_DEMO_PRIVATE_STATUS="PENDING_REVIEW"
PQ_DEMO_SHARED_NAME="Q4 高风险需求"
PQ_DEMO_SHARED_OWNER="admin"
PQ_DEMO_SHARED_STATUS="POOLED,SCHEDULED,IN_DEV"
PQ_DEMO_SHARED_PRIORITY="P0,P1"

# §4.1 状态集合与多值样本（演示数据里 POOLED / SCHEDULED 各 1 条，优先互补）。
PQ_STATUS_ALL="TODO PENDING_ANALYSIS POOLED SCHEDULED IN_DEV PENDING_TEST DELIVERED DONE"
PQ_MULTI_STATUS="POOLED,SCHEDULED"
PQ_MULTI_STATUS_SQL="'POOLED','SCHEDULED'"

# §5 R1 导出列 = 页面列（RequirementExport.writeHeader，r53 追加 sprintId/sprintName）。
# 后端/前端列名若调整，只改这一行（baseline 门禁的同一做法）。
PQ_CSV_HEADER="code,type,status,priority,title,parentCode,domainId,assigneeVendorId,ownerUserId,estimateDays,actualDays,mrUrl,expectedDeliveryDate,planEndDate,updatedAt,projectId,projectCode,projectName,productId,productName,moduleId,moduleName,sprintId,sprintName"
# 注：上面的 productName/productId 顺序与后端实际略有出入时，S5-3 会逐列报出差异，
# 以 Contract 期望为准；此处保持「与页面列一致」的契约口径。

# §6 计数口径（R54 目标值；--static-only 会与源码/契约交叉核对）。
PQ_EXPECT_ACTION_CODE="req.action.pool_view_manage"
PQ_EXPECT_ACTIONS=93
PQ_EXPECT_PER_ROLE=200
PQ_EXPECT_GRANTS=2200
PQ_EXPECT_ACTION_CELLS=1023
PQ_EXPECT_FLYWAY=32
PQ_EXPECT_PAGES=42
PQ_EXPECT_FUNCTIONS=65
PQ_EXPECT_ROLES=11

PQ_VIEW_TABLE="pool_view"
PQ_AUDIT_ACTIONS="POOL_VIEW_CREATE POOL_VIEW_UPDATE POOL_VIEW_DEFAULT POOL_VIEW_DELETE"
PQ_MIN_ASSERTIONS=30

# ===================== JSON / HTTP 原语 =====================
pq_json() { printf '%s' "${1:-}" | jq -r "${2:-.}" 2>/dev/null || true; }

# pq_total：契约字段是 totalElements，当前实现返回 total，二者都接受；非法 body 回 -1。
pq_total() {
    local n
    n="$(printf '%s' "${1:-}" | jq -r 'if type == "object" then (.totalElements // .total // -1) else -1 end' 2>/dev/null)"
    [[ "${n:-}" =~ ^-?[0-9]+$ ]] || n=-1
    printf '%s' "$n"
}

# 列表包装未在契约里钉死（可能是裸数组 / {items} / {views}），三种都认。
pq_list() { printf '%s' "${1:-}" | jq -c 'if type == "array" then . elif (.items? != null) then .items elif (.views? != null) then .views else [] end' 2>/dev/null || true; }
pq_len() { local l; l="$(pq_list "${1:-}")"; printf '%s' "${l:-[]}" | jq -r 'length' 2>/dev/null || echo -1; }

# pq_ids：按返回顺序拼 id 列表 —— S4-2 要的是「逐 id 同序」，不能只比集合。
pq_ids() { printf '%s' "${1:-}" | jq -r '(if type == "array" then . elif (.items? != null) then .items elif (.views? != null) then .views else [] end) | [.[]? | .id] | map(tostring) | join(",")' 2>/dev/null || true; }

pq_codes() { printf '%s' "${1:-}" | jq -r '[.items[]? | .code] | join(",")' 2>/dev/null || true; }

# 视图对象可能是 {view:{...}} 或摊平在根（契约未钉死包装），统一取 .view // .
pq_view() { printf '%s' "${1:-}" | jq -r "(.view // .) | ${2:-.}" 2>/dev/null || true; }

pq_code() { printf '%s' "${1:-}" | jq -r '.code // .error.code // .detail.code // empty' 2>/dev/null || true; }
pq_msg() { printf '%s' "${1:-}" | jq -r '.detail.reason // .message // .error.message // empty' 2>/dev/null || true; }
pq_field() { printf '%s' "${1:-}" | jq -r '.detail.field // empty' 2>/dev/null || true; }

pq_is2xx() { [[ "${1:-}" == 2?? ]]; }
pq_is4xx() { [[ "${1:-}" == 4?? ]]; }

# 业务 404（带 code）与「路由没落地」的 404（Spring 默认体，无 code）区分开：
# 前者是 S6 期望的隔离行为，后者是 be-query 未就绪，提示文案不同。
pq_biz_404() {
    [[ "${1:-}" == "404" ]] || return 1
    [[ -n "$(pq_code "${2:-}")" ]]
}
pq_biz_code() { pq_code "${1:-}"; }

pq_get() { api_call GET "$1"; }
pq_post() { api_call POST "$1" "${2:-}"; }
pq_put() { api_call PUT "$1" "${2:-}"; }
pq_delete() { api_call DELETE "$1"; }

# ===================== 断言原语（纯函数：0=通过 1=不通过） =====================
# pq_ok <实际HTTP码> <期望码...>：任一命中即通过。
pq_ok() {
    local got="$1"; shift
    [[ " $* " == *" ${got} "* ]]
}

# pq_eq <实际> <期望>：字符串严格相等（空 vs 空也算相等）。
pq_eq() { [[ "${1:-}" == "${2:-}" ]]; }

# pq_jq <body> <jq表达式> <期望值>：表达式结果转字符串比较。
pq_jq() {
    local got
    got="$(printf '%s' "${1:-}" | jq -r "${2:-.}" 2>/dev/null)"
    [[ "$got" == "${3:-}" ]]
}

# pq_contains <haystack> <needle>
pq_contains() { [[ "${1:-}" == *"${2:-}"* ]]; }

# pq_hint：把「实际」里出现的传输层症状翻成可执行提示（不改变判定）。
pq_hint() {
    local actual="${1:-}"
    case "$actual" in
        *"HTTP 000"*) echo "  ↳ 网关不可达：先 make platform-up && make platform-seed" ;;
        *"HTTP 404"*) echo "  ↳ 接口未就绪（be-query 的 /views 尚未落地）或路由未注册" ;;
        *"HTTP 401"* | *"HTTP 403"*) echo "  ↳ 鉴权/租户头问题：确认 gate_login_as 已登录且 X-Tenant-Id 为数字 tenantId" ;;
        *"HTTP 5"*) echo "  ↳ 服务端错误：看 req-service 日志（logs/）" ;;
    esac
}

# ===================== 清单 / 计数 / 汇总 =====================
pq_manifest_parse() {
    PQ_M_IDS=()
    PQ_M_TITLES=()
    local line id t
    while IFS= read -r line; do
        [[ -z "$line" ]] && continue
        id="${line%%|*}"
        t="${line#*|}"
        PQ_M_IDS+=("$id")
        PQ_M_TITLES+=("$t")
    done
    PQ_TOTAL="${#PQ_M_IDS[@]}"
}

pq_id_known() {
    local want="$1" id
    for id in "${PQ_M_IDS[@]:-}"; do
        [[ "$id" == "$want" ]] && return 0
    done
    return 1
}

pq_title() {
    local want="$1" i=0
    while (( i < ${#PQ_M_IDS[@]} )); do
        if [[ "${PQ_M_IDS[$i]}" == "$want" ]]; then
            printf '%s' "${PQ_M_TITLES[$i]}"
            return 0
        fi
        i=$((i + 1))
    done
    printf '%s' "-"
}

pq_ck() {
    local id="$1" ok="$2" actual="${3:-}" fix="${4:-}"
    local title; title="$(pq_title "$id")"
    if ! pq_id_known "$id"; then
        PQ_FAIL=$((PQ_FAIL + 1))
        printf 'FAIL  %-6s 未登记断言编号（清单里没有）\n' "$id"
        return 1
    fi
    if [[ " ${PQ_SEEN:-} " == *" ${id} "* ]]; then
        PQ_FAIL=$((PQ_FAIL + 1))
        printf 'FAIL  %-6s 重复执行（同一编号只允许一次）\n' "$id"
        return 1
    fi
    PQ_SEEN="${PQ_SEEN:-} ${id}"
    if [[ "$ok" == "1" ]]; then
        PQ_PASS=$((PQ_PASS + 1))
        printf 'PASS  %-6s %s\n' "$id" "$title"
        return 0
    fi
    PQ_FAIL=$((PQ_FAIL + 1))
    printf 'FAIL  %-6s %s\n' "$id" "$title"
    printf '      期望: %s\n' "$fix"
    printf '      实际: %s\n' "$actual"
    pq_hint "$actual"
    return 1
}

pq_summary() {
    local i=0 id
    while (( i < ${#PQ_M_IDS[@]} )); do
        id="${PQ_M_IDS[$i]}"
        if [[ " ${PQ_SEEN:-} " != *" ${id} "* ]]; then
            PQ_FAIL=$((PQ_FAIL + 1))
            printf 'FAIL  %-6s 未执行（脚本提前结束或分段缺失）\n' "$id"
        fi
        i=$((i + 1))
    done
    printf 'POOL_QUERY_TOTAL=%d PASS=%d FAIL=%d\n' "${PQ_TOTAL:-0}" "${PQ_PASS:-0}" "${PQ_FAIL:-0}"
    (( ${PQ_FAIL:-0} == 0 )) && return 0
    return 1
}

pq_abort() {
    local why="${1:-前置条件不满足}"
    printf 'ABORT %s\n' "$why"
    printf '提示：make platform-up && make platform-seed && make platform-demo-reset，再重跑本门禁。\n'
    pq_summary || true
    exit 2
}

pq_dry_run() {
    local i=0
    printf 'POOL_QUERY_DRY_RUN=1 TOTAL=%d\n' "${PQ_TOTAL:-0}"
    while (( i < ${#PQ_M_IDS[@]} )); do
        printf '%02d  %-6s %s\n' $((i + 1)) "${PQ_M_IDS[$i]}" "${PQ_M_TITLES[$i]}"
        i=$((i + 1))
    done
    printf '提示：--dry-run 不联网；全量需 make platform-up && make platform-seed && make platform-demo-reset。\n'
}

# ===================== 登录 =====================
# 复用 gate-fixture 的 gate_login_as（token/tenant 头由 lib.sh 的 API_TOKEN/API_TENANT 维护）。
pq_login() {
    local user="$1"
    if gate_login_as "$user" >/dev/null 2>&1; then
        return 0
    fi
    printf '  ↳ 登录失败：%s/%s（网关 %s）\n' "$PQ_TENANT_CODE" "$user" "${GATEWAY_URL:-?}"
    return 1
}

# ===================== DB 原语 =====================
pq_sql() { db_q "${1:-}" 2>/dev/null || true; }
pq_sql_num() {
    local n; n="$(pq_sql "${1:-}")"
    n="$(printf '%s' "$n" | tr -d '[:space:]')"
    [[ "$n" =~ ^-?[0-9]+$ ]] || n=-1
    printf '%s' "$n"
}
pq_table_has() {
    local t="${1:-}"
    [[ -n "$t" ]] || return 1
    [[ "$(pq_sql "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${PLATFORM_DB_NAME:-devops_platform}' AND table_name='${t}'")" == "1" ]]
}
pq_user_id() {
    local u="${1:-}"
    pq_sql "SELECT id FROM sys_user WHERE tenant_id=${API_TENANT:-1} AND username='${u}' LIMIT 1"
}
pq_col_exists() {
    local t="$1" c="$2"
    [[ "$(pq_sql "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema='${PLATFORM_DB_NAME:-devops_platform}' AND table_name='${t}' AND column_name='${c}'")" == "1" ]]
}

# ===================== 夹具登记 / teardown / 残留（双口径） =====================
pq_register() {
    local table="$1" id="$2"
    [[ -n "${PQ_REG_FILE:-}" && -n "$id" ]] || return 0
    printf '%s\t%s\n' "$table" "$id" >>"$PQ_REG_FILE"
}

# 从登记表里摘掉一行（例如「建完又正常删掉」的视图，避免 teardown 把它算成残留）。
pq_forget() {
    local id="$1"
    [[ -n "${PQ_REG_FILE:-}" && -f "${PQ_REG_FILE:-}" && -n "$id" ]] || return 0
    awk -F'\t' -v id="$id" '!($1=="pool_view" && $2==id)' "$PQ_REG_FILE" >"${PQ_REG_FILE}.tmp" \
        && mv "${PQ_REG_FILE}.tmp" "$PQ_REG_FILE"
}

pq_reg_ids() {
    [[ -n "${PQ_REG_FILE:-}" && -f "${PQ_REG_FILE:-}" ]] || { printf '0'; return 0; }
    local ids
    ids="$(awk -F'\t' '$1=="pool_view" && $2!="" {print $2}' "$PQ_REG_FILE" | paste -sd, - 2>/dev/null)"
    printf '%s' "${ids:-0}"
}

# teardown 幂等：先按登记的 id 精确删，再按本轮 tag 兜底（跨租户直插行也覆盖），
# 最后按「biz_id 在登记表内 / detail_json 含 tag」清掉本轮审计，避免污染 S7 计数。
pq_teardown() {
    [[ "${PQ_TEARDOWN_DONE:-0}" == "1" ]] && return 0
    PQ_TEARDOWN_DONE=1
    db_up || return 0
    local ids; ids="$(pq_reg_ids)"
    if pq_table_has "$PQ_VIEW_TABLE"; then
        db_q "DELETE FROM ${PQ_VIEW_TABLE} WHERE id IN (${ids})" >/dev/null 2>&1
        [[ -n "${PQ_TAG:-}" ]] && db_q "DELETE FROM ${PQ_VIEW_TABLE} WHERE name LIKE '%${PQ_TAG}%'" >/dev/null 2>&1
    fi
    local audit_where="action LIKE 'POOL_VIEW_%' AND (biz_id IN (${ids})"
    [[ -n "${PQ_TAG:-}" ]] && audit_where="${audit_where} OR detail_json LIKE '%${PQ_TAG}%'"
    db_q "DELETE FROM audit_log WHERE ${audit_where})" >/dev/null 2>&1
}

# 口径一：按夹具 id（登记表里的 pool_view 行 + 其审计）。-1 = DB 不可达。
pq_residual_by_id() {
    db_up || { printf -- '-1'; return 0; }
    local ids n=0 a=0
    ids="$(pq_reg_ids)"
    pq_table_has "$PQ_VIEW_TABLE" && n="$(pq_sql_num "SELECT COUNT(*) FROM ${PQ_VIEW_TABLE} WHERE id IN (${ids})")"
    a="$(pq_sql_num "SELECT COUNT(*) FROM audit_log WHERE action LIKE 'POOL_VIEW_%' AND biz_id IN (${ids})")"
    printf '%s' $((n + a))
}

# 口径二：按本轮 tag（名称/审计 detail 里的 tag），兜住「没登记就落库」的行。
pq_residual_by_tag() {
    db_up || { printf -- '-1'; return 0; }
    local n=0 a=0
    pq_table_has "$PQ_VIEW_TABLE" && n="$(pq_sql_num "SELECT COUNT(*) FROM ${PQ_VIEW_TABLE} WHERE name LIKE '%${PQ_TAG:-__none__}%'")"
    a="$(pq_sql_num "SELECT COUNT(*) FROM audit_log WHERE action LIKE 'POOL_VIEW_%' AND detail_json LIKE '%${PQ_TAG:-__none__}%'")"
    printf '%s' $((n + a))
}

# ===================== CSV 导出（R1 同源） =====================
# pq_export_csv <query-string> <csv-out> <hdr-out>
# 设置 PQ_CSV_CODE / PQ_CSV_CT / PQ_CSV_TOTAL（X-Export-Total，缺失为 -1）。
pq_export_csv() {
    local qs="${1:-}" out="$2" hdr="$3" meta
    : >"$hdr"
    meta="$(curl -sS --max-time 40 -o "$out" -D "$hdr" -w '%{http_code}|%{content_type}' \
        -H "Authorization: Bearer ${API_TOKEN:-}" -H "X-Tenant-Id: ${API_TENANT:-}" \
        "${GATEWAY_URL}/api/req/requirements/export.csv?${qs}" 2>/dev/null)"
    PQ_CSV_CODE="${meta%%|*}"
    PQ_CSV_CT="${meta#*|}"
    local t
    t="$(grep -i '^x-export-total:' "$hdr" 2>/dev/null | tail -n1 | tr -d '\r' | awk '{print $2}')"
    [[ "${t:-}" =~ ^[0-9]+$ ]] || t=-1
    PQ_CSV_TOTAL="$t"
}

pq_csv_cells() {
    printf '%s' "${1:-}" | awk '{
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

pq_csv_ncols() { pq_csv_cells "${1:-}" | wc -l | tr -d ' '; }
pq_csv_cell() { pq_csv_cells "${1:-}" | sed -n "${2:-1}p"; }
pq_csv_header_line() { sed -n '2p' "${1:-/dev/null}" 2>/dev/null; }
pq_csv_rows() { awk 'END { print NR - 2 }' "${1:-/dev/null}" 2>/dev/null || echo -1; }
pq_csv_data_line() { sed -n "$(( ${2:-1} + 2 ))p" "${1:-/dev/null}" 2>/dev/null; }

# 逐列比较表头前 24 列（页面列）；末尾自定义字段列允许存在（R1：同一写出口，
# 自定义字段按 sortNo 追加），但契约 24 列必须逐列同名同序。
pq_csv_header_diff() {
    local file="$1" want_csv="$2" line i got w
    line="$(pq_csv_header_line "$file")"
    [[ -n "$line" ]] || { printf 'CSV 无表头行'; return 0; }
    i=1
    while (( i <= 24 )); do
        got="$(pq_csv_cell "$line" "$i")"
        w="$(printf '%s' "$want_csv" | cut -d, -f"$i")"
        if [[ "$got" != "$w" ]]; then
            printf '第%d列 期望=%s 实际=%s' "$i" "${w:-<空>}" "${got:-<空>}"
            return 0
        fi
        i=$((i + 1))
    done
    printf ''
}

# ===================== 负向自检（S8-6：原语必须会红） =====================
# 返回 0 = 全部负向用例都被识别为「不通过」；同时打印 PQ_SELFTEST_* 供断言引用。
pq_self_test() {
    local total=0 det=0 drift dup
    total=$((total + 1)); pq_eq "PASS" "FAIL" || det=$((det + 1))
    total=$((total + 1)); pq_jq '{"total":3}' '.total' '4' || det=$((det + 1))
    total=$((total + 1)); pq_ok "200" 201 204 || det=$((det + 1))
    total=$((total + 1))
    drift="$( (
        PQ_M_IDS=("S1-1"); PQ_M_TITLES=("x"); PQ_TOTAL=1; PQ_PASS=0; PQ_FAIL=0; PQ_SEEN=" "
        pq_ck "S9-9" 0 "x" "" >/dev/null
        printf '%s' "$PQ_FAIL"
    ) )"
    [[ "$drift" == "1" ]] && det=$((det + 1))
    total=$((total + 1))
    dup="$( (
        PQ_M_IDS=("S1-1"); PQ_M_TITLES=("x"); PQ_TOTAL=1; PQ_PASS=0; PQ_FAIL=0; PQ_SEEN=" "
        pq_ck "S1-1" 1 "a" "" >/dev/null
        pq_ck "S1-1" 1 "b" "" >/dev/null
        printf '%s' "$PQ_FAIL"
    ) )"
    [[ "$dup" == "1" ]] && det=$((det + 1))
    total=$((total + 1))
    # 清单漏执行必须计入 FAIL：空 seen + 2 条清单 → summary 返回非 0。
    if ! ( PQ_M_IDS=("A-1" "A-2"); PQ_TOTAL=2; PQ_PASS=0; PQ_FAIL=0; PQ_SEEN=" "; pq_summary >/dev/null ); then
        det=$((det + 1))
    fi
    PQ_SELFTEST_TOTAL="$total"
    PQ_SELFTEST_DETECTED="$det"
    printf 'PQ_SELFTEST=%s TOTAL=%d DETECTED=%d\n' \
        "$([[ "$det" == "$total" ]] && echo ok || echo fail)" "$total" "$det"
    [[ "$det" == "$total" ]]
}

#!/usr/bin/env bash
# tests/legacy/_lib.sh — r55「测试遗留缺陷处置登记」门禁公共库。
#
# 契约：docs/teamflow/DESIGN-LEGACY-DEFECT.md §4（接口与字段）、§5（规则 R1–R8）、
#       §7（演示数据：DEMO-REL-2 + 三个遗留缺陷）、§8（验收 S1–S8）。
#
# 与 scripts/tests/poolquery/_lib.sh（r54）的关系：同一分层（HTTP 双记 code+body、
# 业务 404 与「路由未落地 404」区分、清单编号先登记后执行、双口径残留断言），
# 独立实现，避免两套门禁互相牵动。
#
# 与既有门禁一致：**不调用 gate_fixture_begin/end**（它们整租户 demo-reset，会和并行
# 后端 / 并行门禁互撞）。本套件自建 LD_TAG + 自己的登记表 + EXIT trap teardown，
# 夹具只碰 defect / defect_disposition / release 三类行，外加上面派生出来的审计、
# 历史与通知行，并按「id 口径 + code/title 口径」双口径断言残留 0（S8-1 / S8-2）。
#
# 由 scripts/legacy-defect-verify.sh source；不单独执行。

# ===================== 常量（口径集中，改契约只改这里） =====================
LD_TENANT_CODE="t1"
LD_USER_PASS="Passw0rd!"          # gate_login_as 内部已按用户给口令，这里只做说明
LD_USER_ADMIN="admin"             # PLATFORM_ADMIN：处置 ALLOW、缺陷动作 ALLOW
LD_USER_QA="qa1"                  # QA：处置 ALLOW（S1 正向与 S7-3）
LD_USER_DEV="dev1"                # DEV：处置 RESTRICTED（S7-2 必须 403）
LD_USER_VENDOR="vendor1"          # VENDOR：只见本厂商（S7-1）

# 网关前缀：deliver 侧接口对外一律 /api/deliver/**（§4）。
LD_BASE="/api/deliver"
LD_PATH_LEGACY="${LD_BASE}/defects/legacy"
LD_PATH_SUMMARY="${LD_BASE}/defects/legacy/summary"
LD_PATH_DISPOSITIONS="${LD_BASE}/defects/dispositions"   # + /{dispositionId}[/close]
LD_PATH_DEFECTS="${LD_BASE}/defects"                     # + /{defectId}/disposition(s) /actions

# §7 演示数据：只有 DEMO-REL-2 是 PUBLISHED，DEMO-REL-1 仍是 PLAN（R1 的反例版本）。
# 代码若被后端改名，只改这两行 + 契约文档（--static-only 不做源码断言，见回报里的缺口）。
LD_DEMO_RELEASE_PUBLISHED="DEMO-REL-2"
LD_DEMO_RELEASE_PLAN="DEMO-REL-1"
LD_DEMO_DOMAIN_CODE="ORD"
# §7 期望：total=3 / pending=1 / defer=1 / waive=1 / overdue=1（DEMO-REL-2 三个遗留缺陷）。
LD_DEMO_TOTAL=3
LD_DEMO_PENDING=1
LD_DEMO_DEFER=1
LD_DEMO_WAIVE=1
LD_DEMO_OVERDUE=1

LD_TABLE_DISP="defect_disposition"
LD_MEASURES="FIX_NOW DEFER_TO_RELEASE WAIVE"
LD_AUDIT_ACTIONS="DEFECT_DISPOSITION_CREATE DEFECT_DISPOSITION_UPDATE DEFECT_DISPOSITION_CLOSE DEFECT_DISPOSITION_AUTO_CLOSED"
LD_EXPECT_ACTION_CODE="defect.action.disposition"
LD_MIN_ASSERTIONS=30

# R6 的扫描是「每日 09:30 定时 + 同日同处置只发一次」，契约 §4 没有钉死触发入口，
# 所以这里按候选路径逐个探（见回报「契约缺口」G6）。探不到 → S6-4/S6-5 记 FAIL。
LD_SCAN_CANDIDATES=(
    "/defects/legacy/reminder-scan"
    "/internal/defect-dispositions/reminder-scan"
    "/internal/defects/dispositions/reminder-scan"
    "/internal/defect-disposition/reminder-scan"
    "/internal/dispositions/reminder-scan"
    "/internal/reminder-scan"
)

# ===================== JSON / HTTP 原语 =====================
ld_json() { printf '%s' "${1:-}" | jq -r "${2:-.}" 2>/dev/null || true; }

# 列表包装未在契约里钉死（裸数组 / {items} / {content} / {rows} 都认）。
ld_rows() {
    printf '%s' "${1:-}" | jq -c 'if type == "array" then .
        elif (.items? != null) then .items
        elif (.content? != null) then .content
        elif (.rows? != null) then .rows
        else [] end' 2>/dev/null || true
}
ld_len() { ld_rows "${1:-}" | jq -r 'length' 2>/dev/null || echo -1; }

# total 口径：契约字段两种拼法都接受；都缺就退回 rows 长度（不把「没 total」当成 0）。
ld_total() {
    local n
    n="$(printf '%s' "${1:-}" | jq -r 'if type == "object"
        then (.total // .totalElements // (.items? // [] | length) // -1)
        else -1 end' 2>/dev/null)"
    [[ "${n:-}" =~ ^-?[0-9]+$ ]] || n=-1
    printf '%s' "$n"
}

# 遗留缺陷行的形状是 {defect:{...}, disposition:null|{...}}（§4）；也容忍摊平写法。
ld_row_defect() { printf '%s' "${1:-}" | jq -r "(.defect // .) | ${2:-.}" 2>/dev/null || true; }
ld_row_disp() {
    printf '%s' "${1:-}" | jq -r "(.disposition // empty) | ${2:-.}" 2>/dev/null || true
}
ld_has_disp() { printf '%s' "${1:-}" | jq -e '.disposition != null' >/dev/null 2>&1; }

# 逐 id 保序（S8-4 / S6-3 要比「同一份数据两次请求」，不能只比集合大小）。
ld_ids() {
    ld_rows "${1:-}" | jq -r '[.[]? | ((.defect // .) | .id)] | map(tostring) | join(",")' 2>/dev/null || true
}
# 行里 disposition 的 id（未登记的行不参与）。
ld_disp_ids() {
    ld_rows "${1:-}" | jq -r '[.[]? | (.disposition // empty) | .id] | map(tostring) | join(",")' 2>/dev/null || true
}

ld_code() { printf '%s' "${1:-}" | jq -r '.code // .error.code // .detail.code // empty' 2>/dev/null || true; }
ld_msg() { printf '%s' "${1:-}" | jq -r '.message // .error.message // empty' 2>/dev/null || true; }
# detail 是扁平字段袋（ApiError.detail），取一个字段。
ld_detail() { printf '%s' "${1:-}" | jq -r "(.detail // {}) | .${2:-} // empty" 2>/dev/null || true; }
# detail.allowed 可能是数组也可能是逗号串，统一摊成「空格分隔」再比。
ld_detail_list() {
    printf '%s' "${1:-}" | jq -r '(.detail // {}) | (.allowed // empty)
        | if type == "array" then join(" ") else tostring end' 2>/dev/null || true
}
ld_field() { ld_detail "${1:-}" "field"; }

ld_is2xx() { [[ "${1:-}" == 2?? ]]; }
ld_is4xx() { [[ "${1:-}" == 4?? ]]; }
# 业务 404（带 code）与「路由没落地」的 404（Spring 默认体，无 code）区分开：
# 前者是 S8-3 期望的行为，后者是 be-legacy 未就绪，提示文案不同。
ld_biz_404() { [[ "${1:-}" == "404" ]] && [[ -n "$(ld_code "${2:-}")" ]]; }

ld_get() { api_call GET "$1"; }
ld_post() { api_call POST "$1" "${2:-}"; }
ld_put() { api_call PUT "$1" "${2:-}"; }
ld_delete() { api_call DELETE "$1"; }

# 无 token 直连（S7-4）：绕开 api_call 的鉴权头。
ld_get_anon() { http_call GET "${GATEWAY_URL}$1"; }
ld_post_anon() { http_call POST "${GATEWAY_URL}$1" "${2:-}"; }

# ===================== 断言原语（纯函数：0=通过 1=不通过） =====================
ld_ok() {
    local got="$1"; shift
    [[ " $* " == *" ${got} "* ]]
}
ld_eq() { [[ "${1:-}" == "${2:-}" ]]; }
ld_ne() { [[ "${1:-}" != "${2:-}" ]]; }
ld_jq() {
    local got
    got="$(printf '%s' "${1:-}" | jq -r "${2:-.}" 2>/dev/null)"
    [[ "$got" == "${3:-}" ]]
}
ld_contains() { [[ "${1:-}" == *"${2:-}"* ]]; }

# 把传输层症状翻成可执行提示（不改变判定）。
ld_hint() {
    local actual="${1:-}"
    case "$actual" in
        *"HTTP 000"*) echo "  ↳ 网关不可达：先 make platform-up && make platform-seed" ;;
        *"HTTP 404"*) echo "  ↳ 接口未就绪（be-legacy 的 /defects/legacy 未落地）或路由未注册" ;;
        *"HTTP 401"*) echo "  ↳ 未登录/token 失效：确认已 gate_login_as，且带了 X-Tenant-Id" ;;
        *"HTTP 403"*) echo "  ↳ 权限收口：dev1 对处置应为 RESTRICTED（403）；vendor1 只读本厂商" ;;
        *"HTTP 409"*) echo "  ↳ 门禁规则命中（版本门/唯一在案/豁免门槛）；看 code 与 detail" ;;
        *"HTTP 5"*) echo "  ↳ 服务端错误：看 deliver-service 日志（logs/）" ;;
    esac
}

# ===================== 清单 / 计数 / 汇总 =====================
ld_manifest_parse() {
    LD_M_IDS=()
    LD_M_TITLES=()
    local line id t
    while IFS= read -r line; do
        [[ -z "$line" ]] && continue
        id="${line%%|*}"
        t="${line#*|}"
        LD_M_IDS+=("$id")
        LD_M_TITLES+=("$t")
    done
    LD_TOTAL="${#LD_M_IDS[@]}"
}

ld_id_known() {
    local want="$1" id
    for id in ${LD_M_IDS[@]+"${LD_M_IDS[@]}"}; do
        [[ "$id" == "$want" ]] && return 0
    done
    return 1
}

ld_title() {
    local want="$1" i=0
    while (( i < ${#LD_M_IDS[@]} )); do
        if [[ "${LD_M_IDS[$i]}" == "$want" ]]; then
            printf '%s' "${LD_M_TITLES[$i]}"
            return 0
        fi
        i=$((i + 1))
    done
    printf '%s' "-"
}

ld_ck() {
    local id="$1" ok="$2" actual="${3:-}" fix="${4:-}"
    local title; title="$(ld_title "$id")"
    if ! ld_id_known "$id"; then
        LD_FAIL=$((LD_FAIL + 1))
        printf 'FAIL  %-6s 未登记断言编号（清单里没有）\n' "$id"
        return 1
    fi
    if [[ " ${LD_SEEN:-} " == *" ${id} "* ]]; then
        LD_FAIL=$((LD_FAIL + 1))
        printf 'FAIL  %-6s 重复执行（同一编号只允许一次）\n' "$id"
        return 1
    fi
    LD_SEEN="${LD_SEEN:-} ${id}"
    if [[ "$ok" == "1" ]]; then
        LD_PASS=$((LD_PASS + 1))
        printf 'PASS  %-6s %s\n' "$id" "$title"
        return 0
    fi
    LD_FAIL=$((LD_FAIL + 1))
    printf 'FAIL  %-6s %s\n' "$id" "$title"
    printf '      期望: %s\n' "$fix"
    printf '      实际: %s\n' "$actual"
    ld_hint "$actual"
    return 1
}

ld_summary() {
    local i=0 id
    while (( i < ${#LD_M_IDS[@]} )); do
        id="${LD_M_IDS[$i]}"
        if [[ " ${LD_SEEN:-} " != *" ${id} "* ]]; then
            LD_FAIL=$((LD_FAIL + 1))
            printf 'FAIL  %-6s 未执行（脚本提前结束或分段缺失）\n' "$id"
        fi
        i=$((i + 1))
    done
    printf 'LEGACY_DEFECT_TOTAL=%d PASS=%d FAIL=%d\n' "${LD_TOTAL:-0}" "${LD_PASS:-0}" "${LD_FAIL:-0}"
    (( ${LD_FAIL:-0} == 0 )) && return 0
    return 1
}

ld_abort() {
    local why="${1:-前置条件不满足}"
    printf 'ABORT %s\n' "$why"
    printf '提示：make platform-up && make platform-seed && make platform-demo-reset（Flyway 到 32 即含 V32 defect_disposition），再重跑本门禁。\n'
    ld_summary || true
    exit 2
}

ld_dry_run() {
    local i=0
    printf 'LEGACY_DEFECT_DRY_RUN=1 TOTAL=%d\n' "${LD_TOTAL:-0}"
    while (( i < ${#LD_M_IDS[@]} )); do
        printf '%02d  %-6s %s\n' $((i + 1)) "${LD_M_IDS[$i]}" "${LD_M_TITLES[$i]}"
        i=$((i + 1))
    done
    printf '提示：--dry-run 不联网；全量需 make platform-up && make platform-seed && make platform-demo-reset。\n'
}

# ===================== 登录 =====================
# 复用 gate-fixture 的 gate_login_as（token / X-Tenant-Id 由 scripts/lib.sh 维护）。
ld_login() {
    local user="$1"
    if gate_login_as "$user" >/dev/null 2>&1; then
        return 0
    fi
    printf '  ↳ 登录失败：%s/%s（网关 %s）\n' "$LD_TENANT_CODE" "$user" "${GATEWAY_URL:-?}"
    return 1
}

# ===================== DB 原语 =====================
ld_sql() { db_q "${1:-}" 2>/dev/null || true; }
ld_sql_num() {
    local n; n="$(ld_sql "${1:-}")"
    n="$(printf '%s' "$n" | tr -d '[:space:]')"
    [[ "$n" =~ ^-?[0-9]+$ ]] || n=-1
    printf '%s' "$n"
}
ld_table_has() {
    local t="${1:-}"
    [[ -n "$t" ]] || return 1
    [[ "$(ld_sql "SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema='${PLATFORM_DB_NAME:-devops_platform}' AND table_name='${t}'")" == "1" ]]
}
ld_user_id() {
    ld_sql "SELECT id FROM sys_user WHERE tenant_id=${LD_TID:-1} AND username='${1:-}' LIMIT 1"
}
ld_domain_id() {
    ld_sql "SELECT id FROM biz_domain WHERE tenant_id=${LD_TID:-1} AND code='${1:-}' LIMIT 1"
}
ld_release_id() {
    ld_sql "SELECT id FROM \`release\` WHERE tenant_id=${LD_TID:-1} AND code='${1:-}' LIMIT 1"
}
ld_release_status() {
    ld_sql "SELECT status FROM \`release\` WHERE tenant_id=${LD_TID:-1} AND code='${1:-}' LIMIT 1"
}
ld_vendor_id() {
    ld_sql "SELECT id FROM sys_vendor WHERE tenant_id=${LD_TID:-1} AND code='${1:-}' LIMIT 1"
}
ld_user_vendor_id() {
    ld_sql "SELECT COALESCE(vendor_id,0) FROM sys_user WHERE tenant_id=${LD_TID:-1} AND username='${1:-}' LIMIT 1"
}
ld_defect_id() {
    ld_sql "SELECT id FROM defect WHERE tenant_id=${LD_TID:-1} AND code='${1:-}' LIMIT 1"
}
ld_disp_count() {
    ld_sql_num "SELECT COUNT(*) FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID:-1} AND defect_id=${1:-0}"
}
ld_disp_status() {
    ld_sql "SELECT status FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID:-1} AND id=${1:-0} LIMIT 1"
}

# ===================== 夹具：建行 / 登记 / teardown / 残留（双口径） =====================
# 本套件不建 UI 夹具，只直插 defect / release 行（与 r52 releaseorder 同做法：夹具可控，
# 也不动演示数据的既有行）。缺陷码与标题都含 LD_TAG，供「code/title 口径」兜底清理。
ld_defect_insert() {
    local code="$1" title="$2" sev="$3" status="$4" rel="$5" vendor="${6:-0}" handler="${7:-0}" reporter="${8:-0}"
    local v="NULL" h="NULL"
    [[ "${vendor:-0}" != "0" && -n "${vendor:-}" ]] && v="$vendor"
    [[ "${handler:-0}" != "0" && -n "${handler:-}" ]] && h="$handler"
    ld_sql "INSERT INTO defect (tenant_id, code, title, severity, priority, status,
            reporter_id, handler_id, domain_id, vendor_id, release_id, found_at,
            created_by, updated_by, version)
        VALUES (${LD_TID}, '${code}', '${title}', '${sev}', '${sev}', '${status}',
            ${reporter}, ${h}, ${LD_DOMAIN_ID}, ${v}, ${rel}, NOW(3),
            ${reporter}, ${reporter}, 0)" >/dev/null
    ld_defect_id "$code"
}

# 夹具版本：R3 要区分「已发布」与「等于当前版本」两条规则，演示数据只有一个 PUBLISHED 版本，
# 所以另建一个 PUBLISHED 版本作为「别的已发布版本」样本（无缺陷挂载，不影响 §7 计数）。
ld_release_insert() {
    local code="$1" name="$2" status="$3"
    ld_sql "INSERT INTO \`release\` (tenant_id, code, name, domain_id, status,
            start_date, end_date, planned_release_date, gate_mode, released_at)
        VALUES (${LD_TID}, '${code}', '${name}', ${LD_DOMAIN_ID}, '${status}',
            DATE_SUB(CURDATE(), INTERVAL 30 DAY), DATE_SUB(CURDATE(), INTERVAL 1 DAY),
            DATE_SUB(CURDATE(), INTERVAL 1 DAY), 'NORMAL',
            $([[ "$status" == "PUBLISHED" ]] && printf 'DATE_SUB(NOW(3), INTERVAL 1 DAY)' || printf 'NULL'))" >/dev/null
    ld_release_id "$code"
}

ld_register() {
    local kind="$1" id="$2"
    [[ -n "${LD_REG_FILE:-}" && -n "$id" ]] || return 0
    printf '%s\t%s\n' "$kind" "$id" >>"$LD_REG_FILE"
}

ld_forget() {
    local kind="$1" id="$2"
    [[ -n "${LD_REG_FILE:-}" && -f "${LD_REG_FILE:-}" && -n "$id" ]] || return 0
    awk -F'\t' -v k="$kind" -v id="$id" '!($1==k && $2==id)' "$LD_REG_FILE" >"${LD_REG_FILE}.tmp" \
        && mv "${LD_REG_FILE}.tmp" "$LD_REG_FILE"
}

ld_reg_ids() {
    local kind="$1" ids
    [[ -n "${LD_REG_FILE:-}" && -f "${LD_REG_FILE:-}" ]] || { printf '0'; return 0; }
    ids="$(awk -F'\t' -v k="$kind" '$1==k && $2!="" {print $2}' "$LD_REG_FILE" | paste -sd, - 2>/dev/null)"
    printf '%s' "${ids:-0}"
}

# teardown 幂等：先按登记 id 精确删，再按本轮 tag 兜底；审计/历史/通知这些派生物
# 用「biz_id 在登记表内」或「detail/title/正文含 tag」两条路一起清，避免污染 S8 计数。
ld_teardown() {
    [[ "${LD_TEARDOWN_DONE:-0}" == "1" ]] && return 0
    LD_TEARDOWN_DONE=1
    db_up || return 0
    local dids fids rids
    dids="$(ld_reg_ids disposition)"; fids="$(ld_reg_ids defect)"; rids="$(ld_reg_ids release)"
    if ld_table_has "$LD_TABLE_DISP"; then
        db_q "DELETE FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID}
            AND (id IN (${dids}) OR defect_id IN (${fids}))" >/dev/null 2>&1
        [[ -n "${LD_TAG:-}" ]] && db_q "DELETE FROM ${LD_TABLE_DISP}
            WHERE tenant_id=${LD_TID} AND reason LIKE '%${LD_TAG}%'" >/dev/null 2>&1
    fi
    db_q "DELETE FROM defect_history WHERE defect_id IN (${fids})" >/dev/null 2>&1
    db_q "DELETE FROM notification WHERE (biz_id IN (${dids})
        OR title LIKE '%${LD_TAG:-__none__}%' OR content LIKE '%${LD_TAG:-__none__}%')" >/dev/null 2>&1
    db_q "DELETE FROM audit_log WHERE (biz_type='DEFECT_DISPOSITION'
            AND (biz_id IN (${dids}) OR detail_json LIKE '%${LD_TAG:-__none__}%'))
        OR (biz_type='DEFECT' AND biz_id IN (${fids}))
        OR (biz_type IN ('DISPOSITION','DEFECT_DISPOSITION')
            AND detail_json LIKE '%${LD_TAG:-__none__}%')" >/dev/null 2>&1
    db_q "DELETE FROM defect WHERE tenant_id=${LD_TID}
        AND (id IN (${fids})
             OR code LIKE '%${LD_TAG:-__none__}%' OR title LIKE '%${LD_TAG:-__none__}%')" >/dev/null 2>&1
    db_q "DELETE FROM \`release\` WHERE tenant_id=${LD_TID}
        AND (id IN (${rids}) OR code LIKE '%${LD_TAG:-__none__}%')" >/dev/null 2>&1
    # 上面按 defect 行删了历史，但 history 的 defect_id 可能指向已删行，再按 tag 兜一次。
    db_q "DELETE FROM defect_history WHERE defect_id NOT IN (SELECT id FROM defect)" >/dev/null 2>&1
}

# 口径一：按夹具 id（登记表里的 defect / defect_disposition / release + 派生审计、历史、通知）。
ld_residual_by_id() {
    db_up || { printf -- '-1'; return 0; }
    local dids fids rids n=0 a=0 h=0 nt=0 r=0
    dids="$(ld_reg_ids disposition)"; fids="$(ld_reg_ids defect)"; rids="$(ld_reg_ids release)"
    ld_table_has "$LD_TABLE_DISP" && n="$(ld_sql_num "SELECT COUNT(*) FROM ${LD_TABLE_DISP}
        WHERE id IN (${dids}) OR defect_id IN (${fids})")"
    [[ "$n" == "-1" ]] && n=0
    a="$(ld_sql_num "SELECT COUNT(*) FROM audit_log WHERE biz_id IN (${dids},${fids})
        AND biz_type IN ('DEFECT_DISPOSITION','DEFECT','DISPOSITION')")"
    [[ "$a" == "-1" ]] && a=0
    h="$(ld_sql_num "SELECT COUNT(*) FROM defect_history WHERE defect_id IN (${fids})")"
    [[ "$h" == "-1" ]] && h=0
    nt="$(ld_sql_num "SELECT COUNT(*) FROM notification WHERE biz_id IN (${dids})")"
    [[ "$nt" == "-1" ]] && nt=0
    r="$(ld_sql_num "SELECT COUNT(*) FROM defect WHERE id IN (${fids})")"
    [[ "$r" == "-1" ]] && r=0
    printf '%s' $((n + a + h + nt + r))
}

# 口径二：按本轮 tag（code/title/reason/detail/通知正文），兜住「没登记就落库」的行。
ld_residual_by_tag() {
    db_up || { printf -- '-1'; return 0; }
    local tag="${LD_TAG:-__none__}" n=0 d=0 a=0 nt=0 r=0
    ld_table_has "$LD_TABLE_DISP" && n="$(ld_sql_num "SELECT COUNT(*) FROM ${LD_TABLE_DISP}
        WHERE reason LIKE '%${tag}%' OR closing_condition LIKE '%${tag}%'")"
    [[ "$n" == "-1" ]] && n=0
    d="$(ld_sql_num "SELECT COUNT(*) FROM defect WHERE code LIKE '%${tag}%' OR title LIKE '%${tag}%'")"
    [[ "$d" == "-1" ]] && d=0
    a="$(ld_sql_num "SELECT COUNT(*) FROM audit_log WHERE detail_json LIKE '%${tag}%'")"
    [[ "$a" == "-1" ]] && a=0
    nt="$(ld_sql_num "SELECT COUNT(*) FROM notification
        WHERE title LIKE '%${tag}%' OR content LIKE '%${tag}%'")"
    [[ "$nt" == "-1" ]] && nt=0
    r="$(ld_sql_num "SELECT COUNT(*) FROM \`release\` WHERE code LIKE '%${tag}%'")"
    [[ "$r" == "-1" ]] && r=0
    printf '%s' $((n + d + a + nt + r))
}

# ===================== R6 逾期扫描触发（契约未钉死入口，按候选探） =====================
# 成功时设置 LD_SCAN_PATH；扫描是幂等要求（同日同处置只发一条），调用方负责比通知数。
ld_scan_once() {
    # 契约 §4：POST /defects/legacy/reminder-scan（网关鉴权，不是 internal 端点）。
    # 学习点：用 internal_call 直连会被 401 UNAUTHENTICATED 打回，必须带 Bearer。
    ld_post "${LD_PATH_LEGACY}/reminder-scan" '{}'
    if [[ "$HTTP_CODE" == 2?? ]]; then LD_SCAN_PATH="POST ${LD_PATH_LEGACY}/reminder-scan"; return 0; fi
    LD_SCAN_PATH="未找到（POST ${LD_PATH_LEGACY}/reminder-scan → HTTP ${HTTP_CODE}）"
    return 1
}

ld_notify_count() {
    local did="$1" uid="$2"
    ld_sql_num "SELECT COUNT(*) FROM notification WHERE tenant_id=${LD_TID}
        AND type='DEFECT_DISPOSITION_OVERDUE' AND biz_id=${did} AND user_id=${uid}"
}

# ===================== 日期（macOS date -v / GNU date -d 双兜底） =====================
ld_today() { date +%F; }
ld_date_offset() {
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

# ===================== 负向自检（S8-5：原语与清单必须会红） =====================
ld_self_test() {
    local total=0 det=0 drift dup
    total=$((total + 1)); ld_eq "PASS" "FAIL" || det=$((det + 1))
    total=$((total + 1)); ld_jq '{"total":3}' '.total' '4' || det=$((det + 1))
    total=$((total + 1)); ld_ok "200" 201 204 || det=$((det + 1))
    total=$((total + 1)); ld_ne "ACTIVE" "ACTIVE" || det=$((det + 1))
    total=$((total + 1))
    drift="$( (
        LD_M_IDS=("S1-1"); LD_M_TITLES=("x"); LD_TOTAL=1; LD_PASS=0; LD_FAIL=0; LD_SEEN=" "
        ld_ck "S9-9" 0 "x" "" >/dev/null
        printf '%s' "$LD_FAIL"
    ) )"
    [[ "$drift" == "1" ]] && det=$((det + 1))
    total=$((total + 1))
    dup="$( (
        LD_M_IDS=("S1-1"); LD_M_TITLES=("x"); LD_TOTAL=1; LD_PASS=0; LD_FAIL=0; LD_SEEN=" "
        ld_ck "S1-1" 1 "a" "" >/dev/null
        ld_ck "S1-1" 1 "b" "" >/dev/null
        printf '%s' "$LD_FAIL"
    ) )"
    [[ "$dup" == "1" ]] && det=$((det + 1))
    total=$((total + 1))
    # 清单漏执行必须计入 FAIL：空 seen + 2 条清单 → summary 返回非 0。
    if ! ( LD_M_IDS=("A-1" "A-2"); LD_TOTAL=2; LD_PASS=0; LD_FAIL=0; LD_SEEN=" "; ld_summary >/dev/null ); then
        det=$((det + 1))
    fi
    LD_SELFTEST_TOTAL="$total"
    LD_SELFTEST_DETECTED="$det"
    printf 'LD_SELFTEST=%s TOTAL=%d DETECTED=%d\n' \
        "$([[ "$det" == "$total" ]] && echo ok || echo fail)" "$total" "$det"
    [[ "$det" == "$total" ]]
}

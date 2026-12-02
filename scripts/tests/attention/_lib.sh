#!/usr/bin/env bash
# scripts/tests/attention/_lib.sh — r56「逾期中心与工作量视图」门禁原语。
#
# 只被 scripts/attention-verify.sh source，不单独执行。分层照 r53/r55：
#   1) 断言清单先登记后执行（attn_manifest_parse / attn_ck 拒绝未登记与重复编号）
#   2) HTTP 双记 code + body（attn_get/attn_post 写 ATTN_CODE/ATTN_BODY）
#   3) 失败打印「期望/实际」两行 + 按 HTTP 码给修复提示
#   4) 夹具自造：ATTN_TAG + 登记表 + trap 还原；不碰 gate_fixture_begin/end（整租户 reset）
#   5) teardown 双口径：按登记 id 删 + 按 ATTN_TAG 扫残留，二者都必须为 0
#   6) 判定谓词 attn_rule_hit 可被 ATTN_MUTATE_NEVER 变异，供负向自检证明「判定真的会红」
#
# bash 3.2（macOS 自带）兼容：不使用关联数组与 ${var,,}。

ATTN_GATE="attention-verify"
ATTN_PASS=0
ATTN_FAIL=0
ATTN_SEEN=" "
ATTN_IDS=()
ATTN_TITLES=""
ATTN_CODE=""
ATTN_BODY=""
ATTN_TORN_DOWN=0
ATTN_REG_FILE="${ATTN_REG_FILE:-$(mktemp "${TMPDIR:-/tmp}/attn-reg.XXXXXX")}"
ATTN_TAG="${ATTN_TAG:-AT$(date +%m%d%H%M)$$}"
ATTN_DB="${PLATFORM_DB_NAME:-devops_platform}"

# ---------------------------------------------------------------- 断言清单 ----
attn_manifest_parse() {
    local line id title
    ATTN_IDS=(); ATTN_TITLES=""
    for line in "$@"; do
        id="${line%%|*}"
        title="${line#*|}"
        if [[ -z "$id" || "$title" == "$line" || "$title" == "" ]]; then
            err "断言清单行格式错误（应为 编号|标题）: ${line}"
            return 1
        fi
        ATTN_IDS+=("$id")
        ATTN_TITLES+="${id}"$'\t'"${title}"$'\n'
    done
    return 0
}

attn_total() { printf '%s' "${#ATTN_IDS[@]}"; }

attn_title() {
    printf '%s' "$ATTN_TITLES" | awk -F'\t' -v id="$1" '$1 == id { print $2; exit }'
}

attn_id_known() {
    printf '%s' "$ATTN_TITLES" | awk -F'\t' -v id="$1" '$1 == id { found = 1 } END { exit found ? 0 : 1 }'
}

attn_seen_has() {
    case "$ATTN_SEEN" in *" $1 "*) return 0 ;; esac
    return 1
}

# attn_ck <编号> <期望> <实际> <标题>
# 期望与实际都应是可打印的短字符串；复杂断言先在自己的变量里拼好再传进来，
# 这样失败时两行就是可读的「期望 X / 实际 Y」。
attn_ck() {
    local id="$1" expected="$2" actual="$3" title="$4"
    if ! attn_id_known "$id"; then
        err "断言编号未登记: ${id}（先加进 ATTN_MANIFEST）"
        ATTN_FAIL=$((ATTN_FAIL + 1))
        return 1
    fi
    if attn_seen_has "$id"; then
        err "断言编号重复执行: ${id}（同一编号只允许断言一次）"
        ATTN_FAIL=$((ATTN_FAIL + 1))
        return 1
    fi
    ATTN_SEEN+="${id} "
    if [[ "$expected" == "$actual" ]]; then
        ATTN_PASS=$((ATTN_PASS + 1))
        printf '  PASS %-6s %s\n' "$id" "$title"
        return 0
    fi
    ATTN_FAIL=$((ATTN_FAIL + 1))
    printf '  FAIL %-6s %s\n' "$id" "$title"
    printf '       期望: %s\n' "$expected"
    printf '       实际: %s\n' "$actual"
    attn_hint
    return 1
}

# 按 HTTP 状态给一句「怎么修」，避免只看到 FAIL 不知道下一步。
attn_hint() {
    case "${ATTN_CODE:-}" in
        000|"") err "提示：网关不可达（${GATEWAY_URL:-?}）——先 make platform-up && make platform-seed && make platform-demo-reset" ;;
        401)     err "提示：HTTP 401 —— 登录态失效，检查 gate_login_as 的账号/口令与租户 code" ;;
        403)     err "提示：HTTP 403 —— 权限/可见性不满足；确认目标账号确实持有 attention:view 与 attention.center 页面码" ;;
        404)     err "提示：HTTP 404 —— be-attn 端点未落地（/api/deliver/attention/** 尚未注册）" ;;
        400)     err "提示：HTTP 400 —— 参数校验未按契约返回；检查 type/groupBy/from-to 分支" ;;
        409)     err "提示：HTTP 409 —— 并发或幂等冲突；本门禁只读流程不应出现" ;;
        5??)     err "提示：HTTP ${ATTN_CODE} —— 服务端异常，先看 deliver-service 日志" ;;
    esac
}

attn_summary() {
    local total="${#ATTN_IDS[@]}"
    local ran=$((ATTN_PASS + ATTN_FAIL))
    local skip=$((total - ran))
    printf '\n%s_SUMMARY: TOTAL=%d PASS=%d FAIL=%d SKIP=%d\n' \
        "$(printf '%s' "$ATTN_GATE" | tr 'a-z-' 'A-Z_')" "$total" "$ATTN_PASS" "$ATTN_FAIL" "$skip"
    if (( ATTN_FAIL > 0 )); then
        printf '%s_RESULT=1 RESULT=FAIL\n' "$(printf '%s' "$ATTN_GATE" | tr 'a-z-' 'A-Z_')"
        return 1
    fi
    if (( skip > 0 )); then
        printf '%s_RESULT=1 RESULT=INCOMPLETE（有断言未执行）\n' "$(printf '%s' "$ATTN_GATE" | tr 'a-z-' 'A-Z_')"
        return 1
    fi
    printf '%s_RESULT=0 RESULT=PASS\n' "$(printf '%s' "$ATTN_GATE" | tr 'a-z-' 'A-Z_')"
    return 0
}

# 起栈不可用时的 fail-closed：把未执行的编号逐条记 FAIL，再 exit 2。
attn_failclosed() {
    local reason="$1" id
    printf '\n[FAIL-CLOSED] %s\n' "$reason"
    for id in "${ATTN_IDS[@]}"; do
        if ! attn_seen_has "$id"; then
            ATTN_FAIL=$((ATTN_FAIL + 1))
            printf '  FAIL %-6s %s\n' "$id" "$(attn_title "$id")"
            printf '       期望: 可执行（服务与数据就绪）\n'
            printf '       实际: %s\n' "$reason"
        fi
    done
    attn_summary
    exit 2
}

attn_dry_run() {
    local id
    printf '%s_DRY_RUN=1 TOTAL=%d\n' "$(printf '%s' "$ATTN_GATE" | tr 'a-z-' 'A-Z_')" "${#ATTN_IDS[@]}"
    for id in "${ATTN_IDS[@]}"; do
        printf '  %-6s %s\n' "$id" "$(attn_title "$id")"
    done
    printf '\n夹具计划：\n'
    printf '  - 复用演示数据：DEMO-R-06 / DEMO-D-04 / RTO-DEMO-1 第 2 条措施（§7）\n'
    printf '  - 自插边界行：defect（今天到期 / CLOSED）、sprint（逾期 ACTIVE / CLOSED）、\n'
    printf '    release+deploy_order（逾期版本 + PENDING / EXECUTED / FAILED），编码前缀 %s\n' "$ATTN_TAG"
    printf '  - 临时改写演示行（expected_delivery_date / status）并在 teardown 还原\n'
    printf '  - 不调用 gate_fixture_begin/end（避免整租户 reset 与并行开发互撞）\n'
}

# ------------------------------------------------------------------ 日期 ----
attn_today() { date +%F; }

# attn_date_offset <n>：今天 +n 天（n 可为负）。macOS date -v 与 GNU date -d 双兜底。
attn_date_offset() {
    local n="$1"
    if date -v-1d +%F >/dev/null 2>&1; then
        if (( n >= 0 )); then date -v+"${n}"d +%F; else date -v"${n}"d +%F; fi
    else
        date -d "${n} days" +%F
    fi
}

attn_week_start() {
    local dow
    dow="$(date +%u)"
    attn_date_offset $(( -(dow - 1) ))
}

attn_week_end() {
    local dow
    dow="$(date +%u)"
    attn_date_offset $(( 7 - dow ))
}

attn_month_start() { date +%Y-%m-01; }

attn_month_end() {
    if date -v1d +%F >/dev/null 2>&1; then
        date -v1d -v+1m -v-1d +%F
    else
        date -d "$(date +%Y-%m-01) +1 month -1 day" +%F
    fi
}

# ------------------------------------------------------------------- HTTP ----
# 所有 /attention/** 都走网关（/api/deliver 前缀），带当下登录态的 Bearer + X-Tenant-Id。
# 额外 header（例如 X-Project-Id）从第 2/3 个参数往后透传给 curl。
attn_http() {
    local method="$1" path="$2" body="${3:-}"
    shift 3 || true
    local args=(-H 'Accept: application/json')
    [[ -n "${API_TOKEN:-}" ]] && args+=(-H "Authorization: Bearer ${API_TOKEN}")
    [[ -n "${API_TENANT:-}" ]] && args+=(-H "X-Tenant-Id: ${API_TENANT}")
    http_call "$method" "${GATEWAY_URL}/api/deliver${path}" "$body" "${args[@]}" "$@"
    ATTN_CODE="$HTTP_CODE"
    ATTN_BODY="$HTTP_BODY"
}

attn_get()  { attn_http GET "$1" "" "${@:2}"; }
attn_post() { attn_http POST "$1" "${2:-}" "${@:3}"; }

# 常用入口，少写路径拼错的机会。
attn_summary_get()      { attn_get "/attention/summary"; }
attn_items_get()        { attn_get "/attention/items?page=1&size=100${1:-}" "${@:2}"; }
attn_workload_get()     { attn_get "/attention/workload?${1}"; }
attn_scan_post()        { attn_post "/attention/reminder-scan" '{}'; }

# ------------------------------------------------------------------- JSON ----
attn_jq()  { printf '%s' "$ATTN_BODY" | jq -r "$1" 2>/dev/null || true; }
attn_json_ok() { printf '%s' "$ATTN_BODY" | jq -e . >/dev/null 2>&1; }
attn_items_len()   { printf '%s' "$ATTN_BODY" | jq -r '.items | length' 2>/dev/null || true; }
attn_items_total() { attn_jq '.total'; }
attn_code_of()     { attn_jq '.code'; }

# 当前 ATTN_BODY 的 items 里，code 命中的条数。
attn_has_code() {
    printf '%s' "$ATTN_BODY" | jq -r --arg c "$1" '[.items[]? | select(.code == $c)] | length' 2>/dev/null || printf '0'
}

# 命中行的某个字段（没有命中则空串）。
attn_field_of() {
    printf '%s' "$ATTN_BODY" | jq -r --arg c "$1" --arg f "$2" \
        '[.items[]? | select(.code == $c)][0] | if . == null then "" else (.[$f] // "") end' 2>/dev/null || true
}

# 按 (type, id) 命中：迭代/发布单/复盘措施没有稳定的业务 code 列，
# 契约 §4 的 code 字段是展示值，不能拿来当断言键；id 是库里的主键，稳定。
attn_has_id() {
    printf '%s' "$ATTN_BODY" | jq -r --arg t "$1" --argjson i "$2" \
        '[.items[]? | select(.type == $t and .id == $i)] | length' 2>/dev/null || printf '0'
}

attn_field_of_id() {
    printf '%s' "$ATTN_BODY" | jq -r --arg t "$1" --argjson i "$2" --arg f "$3" \
        '[.items[]? | select(.type == $t and .id == $i)][0] | if . == null then "" else (.[$f] // "") end' \
        2>/dev/null || true
}

# 登录（切当前 token）：失败时不静默——后续断言会以 000/401 红，但这里先记一句。
attn_login() {
    if ! gate_login_as "$1" >/dev/null 2>&1; then
        err "登录失败: ${GATE_FIXTURE_TENANT_CODE:-t1}/$1（口令与账号见 scripts/lib/gate-fixture.sh）"
        ATTN_CODE="000"
        return 1
    fi
    ATTN_TID="${API_TENANT}"
    return 0
}

# severity 排序名次：P0 < P1 < P2 < P3 < NONE。
attn_sev_rank() {
    case "$1" in
        P0) printf '0' ;; P1) printf '1' ;; P2) printf '2' ;; P3) printf '3' ;;
        NONE) printf '4' ;; *) printf '9' ;;
    esac
}

# --------------------------------------------------------------------- DB ----
attn_sql()     { db_q "$1"; }
attn_sql_num() { db_q "$1" | head -n1; }

attn_table_has() {
    [[ "$(attn_sql_num "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${ATTN_DB}' AND table_name='$1'")" == "1" ]]
}

attn_user_id() {
    attn_sql_num "SELECT id FROM sys_user WHERE tenant_id=${ATTN_TID} AND username='$1'"
}

attn_vendor_id() {
    attn_sql_num "SELECT id FROM sys_vendor WHERE tenant_id=${ATTN_TID} AND code='$1'"
}

attn_domain_id() {
    attn_sql_num "SELECT id FROM biz_domain WHERE tenant_id=${ATTN_TID} AND code='$1'"
}

attn_project_id() {
    attn_sql_num "SELECT id FROM project WHERE tenant_id=${ATTN_TID} AND code='$1'"
}

attn_role_has_function() { # role_code function_code
    attn_sql_num "SELECT COUNT(*) FROM sys_role_permission rp JOIN sys_role r ON r.id = rp.role_id
                  WHERE rp.tenant_id=${ATTN_TID} AND r.code='$1' AND rp.subject_type='FUNCTION'
                    AND rp.subject_code='$2' AND rp.access='ALLOW'"
}

# ---------------------------------------------------------------- 判定谓词 ----
# 与契约 §5 同构的本地判定：给定 (类型, 状态, 到期日)，今天是否算逾期。
# 只用于 --static-only 的负向自检与语义校对，不替代后端。
attn_rule_hit() {
    local type="$1" status="$2" due="${3:-}"
    [[ -n "${ATTN_MUTATE_NEVER:-}" ]] && return 1        # 变异：永不命中
    [[ -z "$due" || "$due" == "NULL" ]] && return 1
    [[ "$due" > "$(attn_today)" ]] && return 1
    [[ "$due" == "$(attn_today)" ]] && return 1
    case "$type" in
        REQUIREMENT)  case "$status" in CLOSED|ACCEPTED_CLOSED|DONE) return 1 ;; esac ;;
        SPRINT)       [[ "$status" == "CLOSED" ]] && return 1 ;;
        DEFECT)       [[ "$status" == "CLOSED" ]] && return 1 ;;
        RETRO_ACTION) case "$status" in DONE|VERIFIED|CANCELLED) return 1 ;; esac ;;
        DEPLOY_ORDER) return 1 ;;   # 需要关联版本日期，单独由接口验证
        *)            return 1 ;;
    esac
    return 0
}

# ------------------------------------------------------------------ 夹具 ----
attn_register() { # table id label
    printf '%s\t%s\t%s\n' "$1" "$2" "$3" >> "$ATTN_REG_FILE"
}

attn_reg_ids() { # 供断言打印用
    awk -F'\t' '{ printf "%s#%s ", $1, $2 }' "$ATTN_REG_FILE" 2>/dev/null || true
}

# 缺陷夹具：severity=priority；handler/reporter 用演示账号。
attn_defect_insert() { # code title severity status expectedFixDate [user]
    local code="$1" title="$2" sev="$3" status="$4" fix="$5" user="${6:-po1}"
    local uid did id
    uid="$(attn_user_id "$user")"
    did="$(attn_domain_id ORD)"
    id="$(attn_sql "INSERT INTO defect (tenant_id, code, title, severity, priority, status,
                     reporter_id, handler_id, domain_id, expected_fix_date, created_by, updated_by)
                     VALUES (${ATTN_TID}, '${code}', '${title}', '${sev}', '${sev}', '${status}',
                             ${uid}, ${uid}, ${did}, '${fix}', ${uid}, ${uid});
                     SELECT LAST_INSERT_ID();" | tail -n1)"
    [[ -n "$id" ]] || { err "缺陷夹具插入失败: $code"; return 1; }
    attn_register defect "$id" "$code"
    printf '%s' "$id"
}

attn_sprint_insert() { # name startDate endDate status
    local name="$1" start="$2" end="$3" status="$4" uid id
    uid="$(attn_user_id pm)"
    id="$(attn_sql "INSERT INTO sprint (tenant_id, name, goal, start_date, end_date, capacity_days,
                     status, created_by, updated_by)
                     VALUES (${ATTN_TID}, '${name}', 'r56 门禁夹具', '${start}', '${end}', 10.0,
                             '${status}', ${uid}, ${uid});
                     SELECT LAST_INSERT_ID();" | tail -n1)"
    [[ -n "$id" ]] || { err "迭代夹具插入失败: $name"; return 1; }
    attn_register sprint "$id" "$name"
    printf '%s' "$id"
}

attn_release_insert() { # code name status plannedReleaseDate
    local code="$1" name="$2" status="$3" planned="$4" did uid id
    did="$(attn_domain_id ORD)"
    uid="$(attn_user_id pm)"
    id="$(attn_sql "INSERT INTO \`release\` (tenant_id, code, name, domain_id, status,
                     start_date, end_date, planned_release_date, gate_mode, created_by, updated_by)
                     VALUES (${ATTN_TID}, '${code}', '${name}', ${did}, '${status}',
                             '$(attn_date_offset -10)', '$(attn_date_offset -5)', '${planned}',
                             'STRICT', ${uid}, ${uid});
                     SELECT LAST_INSERT_ID();" | tail -n1)"
    [[ -n "$id" ]] || { err "版本夹具插入失败: $code"; return 1; }
    attn_register release "$id" "$code"
    printf '%s' "$id"
}

attn_deploy_order_insert() { # code releaseId status
    local code="$1" rel="$2" status="$3" uid id
    uid="$(attn_user_id pm)"
    id="$(attn_sql "INSERT INTO deploy_order (tenant_id, code, release_id, env, owner_id, status,
                     created_by, updated_by)
                     VALUES (${ATTN_TID}, '${code}', ${rel}, 'DEV', ${uid}, '${status}', ${uid}, ${uid});
                     SELECT LAST_INSERT_ID();" | tail -n1)"
    [[ -n "$id" ]] || { err "发布单夹具插入失败: $code"; return 1; }
    attn_register deploy_order "$id" "$code"
    printf '%s' "$id"
}

# 演示行的「改—测—还原」：只动本门禁需要的两处（需求到期日/状态、复盘措施状态），
# 原始值在第一次改动前抓到变量里，teardown 统一还原；不改任何业务代码与租户数据。
attn_req_snapshot() { # code
    local code="$1" row
    row="$(attn_sql "SELECT IFNULL(DATE_FORMAT(expected_delivery_date,'%Y-%m-%d'),'NULL'), status
                     FROM requirement WHERE tenant_id=${ATTN_TID} AND code='${code}'")"
    ATTN_REQ_CODE="$code"
    ATTN_REQ_ORIG_DATE="$(printf '%s' "$row" | awk -F'\t' 'NR==1{print $1}')"
    ATTN_REQ_ORIG_STATUS="$(printf '%s' "$row" | awk -F'\t' 'NR==1{print $2}')"
}

attn_req_set() { # date status
    local date="$1" status="$2" date_sql
    if [[ "$date" == "NULL" ]]; then date_sql="NULL"; else date_sql="'${date}'"; fi
    attn_sql "UPDATE requirement SET expected_delivery_date=${date_sql}, status='${status}'
              WHERE tenant_id=${ATTN_TID} AND code='${ATTN_REQ_CODE}'" >/dev/null
}

attn_req_restore() {
    [[ -z "${ATTN_REQ_CODE:-}" ]] && return 0
    local date_sql
    if [[ "${ATTN_REQ_ORIG_DATE:-NULL}" == "NULL" ]]; then date_sql="NULL"; else date_sql="'${ATTN_REQ_ORIG_DATE}'"; fi
    attn_sql "UPDATE requirement SET expected_delivery_date=${date_sql},
                     status='${ATTN_REQ_ORIG_STATUS}'
              WHERE tenant_id=${ATTN_TID} AND code='${ATTN_REQ_CODE}'" >/dev/null
}

attn_retro_action_id() { # retro code, seq
    attn_sql_num "SELECT ra.id FROM retro_action ra JOIN retrospective r ON r.id = ra.retro_id
                  WHERE ra.tenant_id=${ATTN_TID} AND r.code='$1' AND ra.seq=$2"
}

attn_retro_snapshot() { # actionId
    ATTN_RETRO_ID="$1"
    ATTN_RETRO_ORIG_STATUS="$(attn_sql_num "SELECT status FROM retro_action WHERE id=${ATTN_RETRO_ID} AND tenant_id=${ATTN_TID}")"
}

attn_retro_set_status() { # status
    attn_sql "UPDATE retro_action SET status='$1' WHERE id=${ATTN_RETRO_ID} AND tenant_id=${ATTN_TID}" >/dev/null
}

attn_retro_restore() {
    [[ -z "${ATTN_RETRO_ID:-}" ]] && return 0
    attn_sql "UPDATE retro_action SET status='${ATTN_RETRO_ORIG_STATUS}'
              WHERE id=${ATTN_RETRO_ID} AND tenant_id=${ATTN_TID}" >/dev/null
}

# ---------------------------------------------------------------- teardown ----
attn_teardown() {
    (( ATTN_TORN_DOWN )) && return 0
    ATTN_TORN_DOWN=1
    attn_req_restore
    attn_retro_restore
    local table id label
    # 逆序删（子表先于父表）：sed 反转行序，等价 tac。
    while IFS=$'\t' read -r table id label; do
        [[ -z "$table" ]] && continue
        attn_sql "DELETE FROM \`${table}\` WHERE id=${id} AND tenant_id=${ATTN_TID}" >/dev/null
    done <<< "$(sed '1!G;h;$!d' "$ATTN_REG_FILE" 2>/dev/null || true)"
}

# 双口径残留：按登记 id 逐条数 + 按 ATTN_TAG 扫各表业务编码列。
attn_residual_by_id() {
    local table id label n=0 c
    while IFS=$'\t' read -r table id label; do
        [[ -z "$table" ]] && continue
        c="$(attn_sql_num "SELECT COUNT(*) FROM \`${table}\` WHERE id=${id} AND tenant_id=${ATTN_TID}")"
        n=$(( n + ${c:-0} ))
    done < "$ATTN_REG_FILE"
    printf '%s' "$n"
}

attn_residual_by_tag() {
    local tag="$1" n=0 c spec table col
    for spec in defect:code sprint:name release:code deploy_order:code; do
        table="${spec%%:*}"
        col="${spec##*:}"
        c="$(attn_sql_num "SELECT COUNT(*) FROM \`${table}\` WHERE tenant_id=${ATTN_TID} AND ${col} LIKE '%${tag}%'")"
        n=$(( n + ${c:-0} ))
    done
    printf '%s' "$n"
}

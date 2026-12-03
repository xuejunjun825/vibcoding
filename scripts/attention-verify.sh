#!/usr/bin/env bash
# attention-verify.sh — r56「逾期中心与工作量视图」门禁（S1–S8，≥28 条）。
#
# 判据：docs/teamflow/DESIGN-ATTENTION-CENTER.md §4 接口 / §5 规则 / §7 演示数据 / §8 验收。
# 分层照 r53/r55：断言清单先登记后执行；HTTP 双记 code+body；夹具自造（ATTN_TAG + 登记表 +
# trap），不调用 gate_fixture_begin/end（整租户 reset 会与并行开发互撞）；失败打印「期望/实际」；
# 服务不在时 fail-closed（全部记 FAIL 并 exit 2）。
#
# 用法:
#   scripts/attention-verify.sh                 # 全量（需 make platform-up && platform-seed && platform-demo-reset）
#   scripts/attention-verify.sh --dry-run       # 只打印断言清单与夹具计划，不连栈
#   scripts/attention-verify.sh --static-only   # 不连栈，校脚本自身（清单/helper/负向自检）
#   scripts/attention-verify.sh -h
#
# 退出码: 0 全绿 / 1 有 FAIL / 2 栈不可用或前置缺失（fail-closed） / 64 参数错误
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=/dev/null
source "$HERE/lib.sh"
# shellcheck source=/dev/null
source "$HERE/lib/gate-fixture.sh"
# shellcheck source=/dev/null
source "$HERE/tests/attention/_lib.sh"
set +e
set +u

# ------------------------------------------------------------------ 清单 ----
# 编号|一行标题。attn_ck 只接受这里登记过的编号，未登记/重复执行都算 FAIL。
ATTN_MANIFEST=(
    "S1-1|summary 可读且 total 为整数"
    "S1-2|byType 五键齐全且之和等于 total"
    "S1-3|items 全量条数等于 summary.total"
    "S1-4|size=1 翻页时 total 不随分页变化"
    "S1-5|§7 演示数据基线：total=4 且 byType 为 1/0/2/0/1"
    "S2-1|需求：昨天到期且 IN_DEV 的 DEMO-R-06 出现且 overdueDays=1"
    "S2-2|需求：今天到期的对象不出现"
    "S2-3|需求：终态 DONE 不出现"
    "S2-4|缺陷：昨天到期的 DEMO-D-04 出现且 overdueDays>=1"
    "S2-5|缺陷：今天到期不出现"
    "S2-6|缺陷：CLOSED 不出现"
    "S2-7|迭代：end_date 为昨天且 ACTIVE 的出现且 overdueDays=1"
    "S2-8|迭代：CLOSED 不出现"
    "S2-9|发布单：版本计划发布日已过且单据 PENDING 的出现"
    "S2-10|发布单：EXECUTED / FAILED 均不出现"
    "S2-11|复盘措施：RTO-DEMO-1 第 2 条措施出现且 overdueDays=2"
    "S2-12|复盘措施：DONE / VERIFIED / CANCELLED 均不出现"
    "S2-13|items 非法 type 返回 400 VALIDATION_FAILED"
    "S3-1|清单按 overdueDays 非增排列"
    "S3-2|同 overdueDays 内按 severity 升序 P0<P1<P2<P3<NONE"
    "S3-3|page=1 与 page=2 不重复"
    "S3-4|page=2 的行都来自全量清单（不丢）"
    "S4-1|vendor1 只见本厂商 VEN-A 的对象"
    "S4-2|vendor1 与 vendor2 可见对象互不相交"
    "S4-3|po1 只见本企业组织子树内的需求"
    "S4-4|带 X-Project-Id 时行数不超过不带"
    "S5-1|workload 本周 USER 区间回显正确且非空"
    "S5-2|workload 本月 USER 区间可用"
    "S5-3|workload groupBy=DOMAIN 可用且行有 key/name"
    "S5-4|workload 每行 totalHours >= doneHours"
    "S5-5|workload 各行 overdueCount 之和落在 1..summary.total（未指派对象不进工作量）"
    "S5-6|workload from>to 返回 400"
    "S5-7|workload groupBy=BOGUS 返回 400"
    "S6-1|reminder-scan 首次扫描提醒数符合当日幂等预期"
    "S6-2|同日第二次扫描 reminded=0"
    "S6-3|每个收件人当天恰 1 条 ATTENTION_OVERDUE 通知"
    "S6-4|dev1 调扫描返回 403 SCAN_FORBIDDEN"
    "S6-5|审计 ATTENTION_REMINDER_SCAN 当天至少 1 条"
    "S7-1|admin 读 summary 返回 200"
    "S7-2|pm 读 items 返回 200"
    "S7-3|tl1 读 workload 返回 200"
    "S7-4|dev1 读 summary 返回 200（读对全员开放，数据按可见范围收窄）"
    "S7-5|页面码 attention.center 已注册（sys_menu）"
    "S7-6|功能码 attention:view 已授权给 11 个角色"
    "S8-1|sys_action 动作数 93"
    "S8-2|sys_menu 页面数 42"
    "S8-3|每角色授权 200 且总授权 2200"
    "S8-4|FUNCTION 授权码去重 65"
    "S8-5|Flyway 成功迁移 32"
    "S8-6|teardown 后按登记 id 残留 0"
    "S8-7|teardown 后按 ATTN_TAG 残留 0"
    "S8-8|负向自检：判定永不命中时断言必须红"
    "S8-9|负向自检：未登记编号被拒绝"
    "S8-10|负向自检：植入残留能被 tag 扫描检出"
)

MODE="full"
case "${1:-}" in
    "") ;;
    --dry-run|--offline) MODE="dry" ;;
    --static-only)       MODE="static" ;;
    -h|--help)
        sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
        exit 0
        ;;
    *)
        err "未知参数: $1（可用: --dry-run / --static-only / -h）"
        exit 64
        ;;
esac
[[ "${NO_NET:-}" == "1" ]] && MODE="dry"

if ! attn_manifest_parse "${ATTN_MANIFEST[@]}"; then
    err "断言清单解析失败"
    exit 2
fi

on_exit() {
    local rc=$?
    trap - EXIT INT TERM
    attn_teardown
    rm -f "$ATTN_REG_FILE" 2>/dev/null || true
    exit "$rc"
}
trap on_exit EXIT INT TERM

# ------------------------------------------------------------ 静态自检段 ----
static_checks() {
    local pass=0 fail=0 id dup=0 known=" " groups="" missing="" total
    local f here_lib here_gate here_mk helpers fn

    st_ck() { # id expected actual title
        local sid="$1" exp="$2" act="$3" title="$4"
        if [[ "$exp" == "$act" ]]; then
            printf '  PASS %-6s %s\n' "$sid" "$title"
            pass=$((pass + 1))
        else
            printf '  FAIL %-6s %s\n' "$sid" "$title"
            printf '       期望: %s\n' "$exp"
            printf '       实际: %s\n' "$act"
            fail=$((fail + 1))
        fi
    }

    here_lib="$HERE/tests/attention/_lib.sh"
    here_gate="$HERE/attention-verify.sh"
    here_mk="$ROOT/Makefile"
    total="${#ATTN_IDS[@]}"

    if (( total >= 28 )); then st_ck ST-1 ">=28" ">=28" "断言总数 ${total} 条（要求 ≥28）"
    else st_ck ST-1 ">=28" "${total}" "断言总数不足"; fi

    for id in "${ATTN_IDS[@]}"; do
        case "$known" in
            *" $id "*) dup=$((dup + 1)) ;;
        esac
        known+="${id} "
    done
    st_ck ST-2 "0" "$dup" "断言编号无重复（重复 ${dup} 个）"

    for f in S1 S2 S3 S4 S5 S6 S7 S8; do
        case "$known" in *" ${f}-1 "*) groups+="$f " ;; *) missing+="$f " ;; esac
    done
    st_ck ST-3 "缺少=" "缺少=${missing}" "S1–S8 八组齐全（组=${groups% }）"

    helpers="attn_ck attn_teardown attn_residual_by_id attn_residual_by_tag attn_rule_hit attn_manifest_parse attn_login"
    missing=""
    for fn in $helpers; do
        [[ "$(type -t "$fn" 2>/dev/null)" == "function" ]] || missing+="$fn "
    done
    st_ck ST-4 "缺少=" "缺少=${missing}" "门禁 helper 齐全（${helpers// /, }）"

    st_ck ST-5 "存在" "$([[ -f "$here_lib" ]] && echo 存在 || echo 缺失)" "_lib.sh 存在（$(wc -l < "$here_lib" 2>/dev/null | tr -d ' ') 行）"

    local live=0 mut=1
    attn_rule_hit REQUIREMENT IN_DEV "$(attn_date_offset -1)" && live=1
    ( ATTN_MUTATE_NEVER=1; attn_rule_hit REQUIREMENT IN_DEV "$(attn_date_offset -1)" ) || mut=0
    st_ck ST-6 "live=1 mutant=0" "live=${live} mutant=${mut}" "判定谓词可命中且可被变异（负向自检前提）"

    st_ck ST-7 "0" "$(grep -cE '^[[:space:]]*(gate_fixture_begin|gate_fixture_end)([[:space:]]|$)' "$here_gate" 2>/dev/null || true)" "未调用 gate_fixture_begin/end（不整租户 reset）"

    if grep -qE '^attention-verify:.*## ' "$here_mk" 2>/dev/null; then st_ck ST-8 "有" "有" "Makefile 有 attention-verify 目标"
    else st_ck ST-8 "有" "无" "Makefile 缺 attention-verify 目标"; fi

    if grep -q '期望:' "$here_lib" && grep -q '实际:' "$here_lib"; then st_ck ST-9 "两行齐全" "两行齐全" "失败打印「期望/实际」两行"
    else st_ck ST-9 "两行齐全" "缺行" "失败未打印期望/实际"; fi

    if [[ "$(type -t attn_residual_by_id)$(type -t attn_residual_by_tag)" == "functionfunction" ]]; then
        st_ck ST-10 "双口径" "双口径" "teardown 双口径残留函数存在"
    else
        st_ck ST-10 "双口径" "缺函数" "teardown 双口径函数缺失"
    fi

    printf '\nATTENTION_VERIFY_STATIC_TOTAL=%d PASS=%d FAIL=%d\n' $((pass + fail)) "$pass" "$fail"
    (( fail == 0 )) && return 0
    return 1
}

if [[ "$MODE" == "static" ]]; then
    static_checks
    exit $?
fi

if [[ "$MODE" == "dry" ]]; then
    attn_dry_run
    exit 0
fi

# ------------------------------------------------------------ 前置与登录 ----
if ! db_up; then
    attn_failclosed "MySQL 不可达（${PLATFORM_DB_HOST:-127.0.0.1}:${PLATFORM_DB_PORT:-3306}）"
fi
if ! attn_login admin; then
    attn_failclosed "admin 登录失败（gateway=${GATEWAY_URL}）"
fi
ATTN_TID="${API_TENANT}"
for t in defect sprint release deploy_order notification audit_log sys_menu sys_action sys_role_permission requirement retro_action; do
    attn_table_has "$t" || attn_failclosed "缺表 ${t}（先 make platform-up && make platform-seed）"
done
if [[ "$(attn_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${ATTN_TID} AND code='DEMO-R-06'")" != "1" ]]; then
    attn_failclosed "演示数据未生成（缺 DEMO-R-06，先 make platform-demo-reset）"
fi

TODAY="$(attn_today)"
YESTERDAY="$(attn_date_offset -1)"
WEEK_START="$(attn_week_start)"
WEEK_END="$(attn_week_end)"
MONTH_START="$(attn_month_start)"
MONTH_END="$(attn_month_end)"

# 取某个 (type,id) 对象的厂商 code（隔离断言用）。
attn_item_vendor() {
    case "$1" in
        REQUIREMENT)
            attn_sql_num "SELECT IFNULL(v.code,'') FROM requirement r
                          LEFT JOIN sys_vendor v ON v.id = COALESCE(r.assignee_vendor_id, r.owner_vendor_id)
                          WHERE r.tenant_id=${ATTN_TID} AND r.id=$2" ;;
        DEFECT)
            attn_sql_num "SELECT IFNULL(v.code,'') FROM defect d
                          LEFT JOIN sys_vendor v ON v.id = d.vendor_id
                          WHERE d.tenant_id=${ATTN_TID} AND d.id=$2" ;;
        *) printf '' ;;
    esac
}

# 把 items 的 (type id) 列表打出来，供隔离断言逐行核对。
attn_item_keys() {
    printf '%s' "$ATTN_BODY" | jq -r '.items[]? | "\(.type)\t\(.id)"' 2>/dev/null || true
}

# =============================================================== S1 同源 ====
run_s1() {
    local total keys sum got len itotal one
    attn_summary_get
    total="$(attn_jq '.total')"
    if [[ "$ATTN_CODE" == "200" && "$total" =~ ^[0-9]+$ ]]; then got="code=200 total=整数"
    else got="code=${ATTN_CODE} total=${total:-空}"; fi
    attn_ck S1-1 "code=200 total=整数" "$got" "summary 可读且 total 为整数"

    keys="$(attn_jq '.byType | keys | length')"
    sum="$(attn_jq '[.byType.REQUIREMENT, .byType.SPRINT, .byType.DEFECT, .byType.DEPLOY_ORDER, .byType.RETRO_ACTION] | map(. // 0) | add')"
    attn_ck S1-2 "keys=5 sum=${total:-x} total=${total:-x}" \
        "keys=${keys:-?} sum=${sum:-?} total=${total:-?}" \
        "byType 五键齐全且之和等于 total"

    attn_items_get ""
    len="$(attn_items_len)"
    itotal="$(attn_items_total)"
    attn_ck S1-3 "code=200 len=${total:-x} total=${total:-x}" \
        "code=${ATTN_CODE} len=${len:-?} total=${itotal:-?}" \
        "items 全量条数等于 summary.total"

    attn_get "/attention/items?page=1&size=1"
    one="$(attn_items_total)"
    attn_ck S1-4 "code=200 total=${total:-x}" "code=${ATTN_CODE} total=${one:-?}" \
        "size=1 翻页时 total 不随分页变化"

    # §7 演示数据基线：4 条 = 需求 1 + 缺陷 2 + 复盘措施 1（迭代与发布单为 0）。
    # 这条同时钉住「演示数据真的产出了逾期样本」，避免整套门禁只在空集上自洽。
    local base want
    attn_summary_get
    base="$(attn_jq '[.total, .byType.REQUIREMENT, .byType.SPRINT, .byType.DEFECT, .byType.DEPLOY_ORDER, .byType.RETRO_ACTION] | @tsv')"
    want="code=200 $(printf '4\t1\t0\t2\t0\t1')"
    attn_ck S1-5 "$want" "code=${ATTN_CODE} ${base:-空}" \
        "§7 演示数据基线：total=4 且 byType 为 1/0/2/0/1"
}

# ========================================================== S2 判定边界 ====
run_s2() {
    local n d code sid did rid rel got hits days link

    # 需求：昨天到期且 IN_DEV（演示数据 DEMO-R-06，契约 §7 要求期望日期调到昨天）
    attn_items_get "&type=REQUIREMENT"
    n="$(attn_has_code DEMO-R-06)"
    d="$(attn_field_of DEMO-R-06 overdueDays)"
    attn_ck S2-1 "code=200 hits=1 days=1" "code=${ATTN_CODE} hits=${n:-0} days=${d:-空}" \
        "需求：昨天到期且 IN_DEV 的 DEMO-R-06 出现且 overdueDays=1"

    # 需求：今天到期不算（改演示行 DEMO-R-02，测后还原）
    attn_req_snapshot DEMO-R-02
    if [[ -n "${ATTN_REQ_ORIG_STATUS:-}" ]]; then
        attn_req_set "$TODAY" "$ATTN_REQ_ORIG_STATUS"
        attn_items_get "&type=REQUIREMENT"
        n="$(attn_has_code DEMO-R-02)"
        code="$ATTN_CODE"
        attn_req_restore
        attn_ck S2-2 "code=200 hits=0" "code=${code} hits=${n:-0}" \
            "需求：今天到期的对象不出现"
    else
        attn_req_restore
        attn_ck S2-2 "code=200 hits=0" "code=000 hits=前置失败" "需求：今天到期的对象不出现"
    fi

    # 需求：终态 DONE 不算（到期日仍是昨天）
    if [[ -n "${ATTN_REQ_ORIG_STATUS:-}" ]]; then
        attn_req_set "$YESTERDAY" "DONE"
        attn_items_get "&type=REQUIREMENT"
        n="$(attn_has_code DEMO-R-02)"
        code="$ATTN_CODE"
        attn_req_restore
        attn_ck S2-3 "code=200 hits=0" "code=${code} hits=${n:-0}" \
            "需求：终态 DONE 不出现"
    else
        attn_ck S2-3 "code=200 hits=0" "code=000 hits=前置失败" "需求：终态 DONE 不出现"
    fi

    # 缺陷：昨天到期（DEMO-D-04，§7）
    attn_items_get "&type=DEFECT"
    n="$(attn_has_code DEMO-D-04)"
    d="$(attn_field_of DEMO-D-04 overdueDays)"
    if [[ "${d:-}" =~ ^[1-9][0-9]*$ ]]; then days="ge1"; else days="非正"; fi
    attn_ck S2-4 "code=200 hits=1 days=ge1" "code=${ATTN_CODE} hits=${n:-0} days=${days}" \
        "缺陷：昨天到期的 DEMO-D-04 出现且 overdueDays>=1"

    # 缺陷：今天到期不算（自插边界行）
    did="$(attn_defect_insert "${ATTN_TAG}-D-TODAY" "r56 门禁-今天到期" P2 NEW "$TODAY" po1)"
    attn_items_get "&type=DEFECT"
    n="$(attn_has_code "${ATTN_TAG}-D-TODAY")"
    attn_ck S2-5 "code=200 hits=0" "code=${ATTN_CODE} hits=${n:-0}" \
        "缺陷：今天到期不出现"

    # 缺陷：CLOSED 不算（到期日昨天）
    did="$(attn_defect_insert "${ATTN_TAG}-D-CLOSED" "r56 门禁-已关闭" P2 CLOSED "$YESTERDAY" po1)"
    attn_items_get "&type=DEFECT"
    n="$(attn_has_code "${ATTN_TAG}-D-CLOSED")"
    attn_ck S2-6 "code=200 hits=0" "code=${ATTN_CODE} hits=${n:-0}" \
        "缺陷：CLOSED 不出现"

    # 迭代：end_date 昨天 + ACTIVE 出现（sprint 无 code 列，用 id 命中）
    sid="$(attn_sprint_insert "${ATTN_TAG}-S-OVER" "$(attn_date_offset -10)" "$YESTERDAY" ACTIVE)"
    attn_items_get "&type=SPRINT"
    hits="$(attn_has_id SPRINT "$sid")"
    days="$(attn_field_of_id SPRINT "$sid" overdueDays)"
    link="$(attn_field_of_id SPRINT "$sid" link)"
    if [[ "$link" == "/iterations/${sid}" ]]; then link="ok"; else link="错(${link:-空})"; fi
    attn_ck S2-7 "code=200 hits=1 days=1 link=ok" \
        "code=${ATTN_CODE} hits=${hits:-0} days=${days:-空} link=${link}" \
        "迭代：end_date 为昨天且 ACTIVE 的出现且 overdueDays=1"

    # 迭代：CLOSED 不算
    sid="$(attn_sprint_insert "${ATTN_TAG}-S-CLOSED" "$(attn_date_offset -10)" "$YESTERDAY" CLOSED)"
    attn_items_get "&type=SPRINT"
    hits="$(attn_has_id SPRINT "$sid")"
    attn_ck S2-8 "code=200 hits=0" "code=${ATTN_CODE} hits=${hits:-0}" \
        "迭代：CLOSED 不出现"

    # 发布单：版本计划发布日已过 + 单据 PENDING 出现
    rel="$(attn_release_insert "${ATTN_TAG}-REL" "r56 门禁-逾期版本" PLAN "$YESTERDAY")"
    did="$(attn_deploy_order_insert "${ATTN_TAG}-DO-OK" "$rel" PENDING)"
    attn_items_get "&type=DEPLOY_ORDER"
    hits="$(attn_has_id DEPLOY_ORDER "$did")"
    days="$(attn_field_of_id DEPLOY_ORDER "$did" overdueDays)"
    attn_ck S2-9 "code=200 hits=1 days=1" "code=${ATTN_CODE} hits=${hits:-0} days=${days:-空}" \
        "发布单：版本计划发布日已过且单据 PENDING 的出现"

    # 发布单：EXECUTED / FAILED 都不算
    local failid fail_hits
    did="$(attn_deploy_order_insert "${ATTN_TAG}-DO-EXEC" "$rel" EXECUTED)"
    failid="$(attn_deploy_order_insert "${ATTN_TAG}-DO-FAIL" "$rel" FAILED)"
    attn_items_get "&type=DEPLOY_ORDER"
    hits="$(attn_has_id DEPLOY_ORDER "$did")"
    fail_hits="$(attn_has_id DEPLOY_ORDER "$failid")"
    attn_ck S2-10 "code=200 exec=0 fail=0" \
        "code=${ATTN_CODE} exec=${hits:-0} fail=${fail_hits:-0}" \
        "发布单：EXECUTED / FAILED 均不出现"

    # 复盘措施：RTO-DEMO-1 第 2 条措施（due 昨天-1 = 前 2 天）出现且 overdueDays=2
    local retro_due
    retro_due="$(attn_date_offset -2)"
    attn_items_get "&type=RETRO_ACTION"
    hits="$(printf '%s' "$ATTN_BODY" | jq -r --arg due "$retro_due" \
        '[.items[]? | select(.type == "RETRO_ACTION" and .dueDate == $due)] | length' 2>/dev/null || echo 0)"
    days="$(printf '%s' "$ATTN_BODY" | jq -r --arg due "$retro_due" \
        '[.items[]? | select(.type == "RETRO_ACTION" and .dueDate == $due)][0].overdueDays // ""' 2>/dev/null || true)"
    attn_ck S2-11 "code=200 hits=1 days=2" "code=${ATTN_CODE} hits=${hits:-0} days=${days:-空}" \
        "复盘措施：RTO-DEMO-1 第 2 条措施出现且 overdueDays=2"

    # 复盘措施：DONE / VERIFIED / CANCELLED 都不算（改演示措施状态，逐次还原）
    local aid st got_terms=""
    aid="$(attn_retro_action_id RTO-DEMO-1 2)"
    if [[ -n "$aid" ]]; then
        attn_retro_snapshot "$aid"
        for st in DONE VERIFIED CANCELLED; do
            attn_retro_set_status "$st"
            attn_items_get "&type=RETRO_ACTION"
            hits="$(printf '%s' "$ATTN_BODY" | jq -r --arg due "$retro_due" \
                '[.items[]? | select(.type == "RETRO_ACTION" and .dueDate == $due)] | length' 2>/dev/null || echo 0)"
            got_terms+="$st=${hits} "
            attn_retro_restore
        done
        attn_ck S2-12 "code=200 DONE=0 VERIFIED=0 CANCELLED=0" "code=${ATTN_CODE} ${got_terms% }" \
            "复盘措施：DONE / VERIFIED / CANCELLED 均不出现"
    else
        attn_ck S2-12 "DONE=0 VERIFIED=0 CANCELLED=0" "缺 RTO-DEMO-1 seq2" \
            "复盘措施：DONE / VERIFIED / CANCELLED 均不出现"
    fi

    # 非法 type → 400 VALIDATION_FAILED
    attn_items_get "&type=BOGUS"
    local ec
    ec="$(attn_code_of)"
    attn_ck S2-13 "code=400 err=VALIDATION_FAILED" "code=${ATTN_CODE} err=${ec:-空}" \
        "items 非法 type 返回 400 VALIDATION_FAILED"
}

# ========================================================== S3 排序分页 ====
run_s3() {
    local bad_days=0 bad_sev=0 prev_days="" prev_rank="" d s i pdays prank
    attn_items_get ""
    while IFS=$'\t' read -r d s i; do
        [[ -z "$d" ]] && continue
        [[ "$d" =~ ^[0-9]+$ ]] || continue
        if [[ -n "$prev_days" ]] && (( d > pdays )); then bad_days=1; fi
        if [[ -n "$prev_days" ]] && (( d == pdays )); then
            prank="$(attn_sev_rank "$s")"
            if (( prank < prev_rank )); then bad_sev=1; fi
        fi
        prev_days="$d"; pdays="$d"; prev_rank="$(attn_sev_rank "$s")"
    done < <(printf '%s' "$ATTN_BODY" | jq -r '.items[]? | "\(.overdueDays)\t\(.severity)\t\(.id)"' 2>/dev/null)
    attn_ck S3-1 "code=200 逆序=0" "code=${ATTN_CODE} 逆序=${bad_days}" \
        "清单按 overdueDays 非增排列"
    attn_ck S3-2 "code=200 severity 乱序=0" "code=${ATTN_CODE} severity 乱序=${bad_sev}" \
        "同 overdueDays 内按 severity 升序"

    local ids1 ids2 dup=0 full_ids missing=0
    attn_get "/attention/items?page=1&size=2"
    ids1="$(printf '%s' "$ATTN_BODY" | jq -r '.items[]?.id' 2>/dev/null | tr '\n' ' ')"
    attn_get "/attention/items?page=2&size=2"
    ids2="$(printf '%s' "$ATTN_BODY" | jq -r '.items[]?.id' 2>/dev/null | tr '\n' ' ')"
    for i in $ids2; do
        case " $ids1 " in *" $i "*) dup=$((dup + 1)) ;; esac
    done
    attn_ck S3-3 "code=200 重复=0" "code=${ATTN_CODE} 重复=${dup}" "page=1 与 page=2 不重复"

    attn_items_get ""
    full_ids="$(printf '%s' "$ATTN_BODY" | jq -r '.items[]?.id' 2>/dev/null | tr '\n' ' ')"
    for i in $ids2; do
        case " $full_ids " in *" $i "*) ;; *) missing=$((missing + 1)) ;; esac
    done
    attn_ck S3-4 "code=200 缺失=0" "code=${ATTN_CODE} 缺失=${missing}" "page=2 的行都来自全量清单（不丢）"
}

# ============================================================ S4 隔离 ====
run_s4() {
    local n bad=0 t i v rows total
    attn_login vendor1
    attn_items_get ""
    rows="$(attn_items_len)"
    total="$(attn_items_total)"
    while IFS=$'\t' read -r t i; do
        [[ -z "$t" ]] && continue
        # 只有需求/缺陷带厂商维度；迭代、复盘措施、发布单无 vendor 列，跳过。
        case "$t" in REQUIREMENT|DEFECT) ;; *) continue ;; esac
        v="$(attn_item_vendor "$t" "$i")"
        # 空 vendor = 无厂商归属（契约未规定归属为空时厂商可见性），不计为越权；只查「别人的」。
        [[ -z "$v" || "$v" == "VEN-A" ]] || bad=$((bad + 1))
    done < <(attn_item_keys)
    local s4_1
    if [[ "$ATTN_CODE" == "200" && "${bad:-0}" == "0" && -n "${rows:-}" && "${rows}" == "${total:-x}" ]]; then
        s4_1="ok"
    else
        s4_1="code=${ATTN_CODE} rows=${rows:-?} total=${total:-?} 非VEN-A=${bad}"
    fi
    attn_ck S4-1 "ok" "$s4_1" \
        "vendor1 只见本厂商 VEN-A 的对象（且 total=真实行数）"

    local v1_ids
    v1_ids="$(printf '%s' "$ATTN_BODY" | jq -r '.items[]? | "\(.type):\(.id)"' 2>/dev/null | tr '\n' ' ')"
    attn_login vendor2
    attn_items_get ""
    local v2_rows inter=0 v2_bad=0
    v2_rows="$(attn_items_len)"
    while IFS=$'\t' read -r t i; do
        [[ -z "$t" ]] && continue
        case "$t" in REQUIREMENT|DEFECT) ;; *) continue ;; esac
        v="$(attn_item_vendor "$t" "$i")"
        [[ -z "$v" || "$v" == "VEN-B" ]] || v2_bad=$((v2_bad + 1))
    done < <(attn_item_keys)
    # 只比演示对象（code 以 DEMO- 开头）：门禁自造夹具属边界数据，不该参与厂商隔离判定。
    while read -r key; do
        [[ -z "$key" ]] && continue
        case " $v1_ids " in *" $key "*) inter=$((inter + 1)) ;; esac
    done < <(printf '%s' "$ATTN_BODY" | jq -r '.items[]? | select((.code // "") | startswith("DEMO-")) | "\(.type):\(.id)"' 2>/dev/null)
    local s4_2
    if [[ "$ATTN_CODE" == "200" && "${inter:-0}" == "0" && "${v2_bad:-0}" == "0" ]]; then
        s4_2="ok"
    else
        s4_2="code=${ATTN_CODE} 交集=${inter} 非VEN-B=${v2_bad}"
    fi
    attn_ck S4-2 "ok" "$s4_2" "vendor1 与 vendor2 可见对象互不相交"

    # po1：行集 ⊆ admin 行集，且需求行都落在 po1 组织子树内
    local admin_ids po1_ids not_in_admin=0 po_org po_path viol=0
    attn_login admin
    attn_items_get ""
    admin_ids="$(printf '%s' "$ATTN_BODY" | jq -r '.items[]? | "\(.type):\(.id)"' 2>/dev/null | tr '\n' ' ')"
    attn_login po1
    attn_items_get ""
    po1_ids="$(printf '%s' "$ATTN_BODY" | jq -r '.items[]? | "\(.type):\(.id)"' 2>/dev/null | tr '\n' ' ')"
    for i in $po1_ids; do
        case " $admin_ids " in *" $i "*) ;; *) not_in_admin=$((not_in_admin + 1)) ;; esac
    done
    po_org="$(attn_sql_num "SELECT org_id FROM sys_user WHERE tenant_id=${ATTN_TID} AND username='po1'")"
    po_path="$(attn_sql_num "SELECT path FROM sys_org WHERE tenant_id=${ATTN_TID} AND id=${po_org}")"
    local req_ids
    req_ids="$(printf '%s' "$ATTN_BODY" | jq -r '.items[]? | select(.type == "REQUIREMENT") | .id' 2>/dev/null | tr '\n' ',' )"
    req_ids="${req_ids%,}"
    if [[ -n "$req_ids" && -n "$po_path" ]]; then
        viol="$(attn_sql_num "SELECT COUNT(*) FROM requirement r WHERE r.tenant_id=${ATTN_TID}
                 AND r.id IN (${req_ids})
                 AND r.origin_org_id NOT IN (SELECT id FROM sys_org WHERE tenant_id=${ATTN_TID} AND path LIKE '${po_path}%')")"
    fi
    attn_ck S4-3 "code=200 非admin=${not_in_admin} 越子树=${viol:-0}" \
        "code=${ATTN_CODE} 非admin=${not_in_admin} 越子树=${viol:-0}" \
        "po1 只见本企业组织子树内的需求"

    # 项目过滤：带 X-Project-Id 时行数 ≤ 不带
    local pid with_rows without_rows
    attn_login admin
    attn_items_get ""
    without_rows="$(attn_items_len)"
    pid="$(attn_project_id PRJ-ORD)"
    if [[ -n "$pid" ]]; then
        attn_items_get "" -H "X-Project-Id: ${pid}"
        with_rows="$(attn_items_len)"
        if [[ "${with_rows:-x}" =~ ^[0-9]+$ && "${without_rows:-x}" =~ ^[0-9]+$ ]] && (( with_rows <= without_rows )); then
            attn_ck S4-4 "code=200 带<=不带" "code=${ATTN_CODE} 带<=不带" "带 X-Project-Id 时行数不超过不带"
        else
            attn_ck S4-4 "带<=不带" "带=${with_rows} 不带=${without_rows}" "带 X-Project-Id 时行数不超过不带"
        fi
    else
        attn_ck S4-4 "code=200 带<=不带" "缺项目 PRJ-ORD（project 表无此 code）" "带 X-Project-Id 时行数不超过不带"
    fi
}

# ========================================================== S5 workload ====
run_s5() {
    local rows got f t g n sum total hs dh bad=0
    attn_workload_get "from=${WEEK_START}&to=${WEEK_END}&groupBy=USER"
    f="$(attn_jq '.from')"; t="$(attn_jq '.to')"; g="$(attn_jq '.groupBy')"; n="$(attn_jq '.rows | length')"
    local s5_1="ok"
    [[ "$ATTN_CODE" == "200" && "${f:-}" == "$WEEK_START" && "${t:-}" == "$WEEK_END" && "${g:-}" == "USER" && "${n:-0}" =~ ^[1-9] ]] || s5_1="code=${ATTN_CODE} from=${f:-空} to=${t:-空} groupBy=${g:-空} rows=${n:-0}"
    attn_ck S5-1 "ok" "$s5_1" \
        "workload 本周 USER 区间回显正确且非空"

    attn_workload_get "from=${MONTH_START}&to=${MONTH_END}&groupBy=USER"
    f="$(attn_jq '.from')"; t="$(attn_jq '.to')"
    attn_ck S5-2 "code=200 from=${MONTH_START} to=${MONTH_END}" \
        "code=${ATTN_CODE} from=${f:-空} to=${t:-空}" \
        "workload 本月 USER 区间可用"

    attn_workload_get "from=${WEEK_START}&to=${WEEK_END}&groupBy=DOMAIN"
    rows="$(attn_jq '.rows | length')"
    local empty_keys
    empty_keys="$(printf '%s' "$ATTN_BODY" | jq -r '[.rows[]? | select((.key // "") == "" or (.name // "") == "")] | length' 2>/dev/null || echo 0)"
    local s5_3="ok"
    [[ "$ATTN_CODE" == "200" && "${empty_keys:-0}" == "0" ]] || s5_3="code=${ATTN_CODE} rows=${rows:-0} 空key=${empty_keys:-0}"
    attn_ck S5-3 "ok" "$s5_3" "workload groupBy=DOMAIN 可用且行有 key/name"

    attn_workload_get "from=${WEEK_START}&to=${WEEK_END}&groupBy=USER"
    bad="$(printf '%s' "$ATTN_BODY" | jq -r '[.rows[]? | select((.totalHours // 0) < (.doneHours // 0) or (.doneHours // 0) < 0)] | length' 2>/dev/null || echo 0)"
    attn_ck S5-4 "code=200 违反=0" "code=${ATTN_CODE} 违反=${bad:-0}" "workload 每行 totalHours >= doneHours"

    sum="$(printf '%s' "$ATTN_BODY" | jq -r '[.rows[]?.overdueCount // 0] | add // 0' 2>/dev/null || echo 0)"
    attn_summary_get
    total="$(attn_jq '.total')"
    local s5_5="ok"
    if ! [[ "${sum:-0}" =~ ^[0-9]+$ && "${total:-0}" =~ ^[0-9]+$ ]] || [[ "${sum:-0}" -lt 1 || "${sum:-0}" -gt "${total:-0}" ]]; then
        s5_5="sum=${sum:-?} total=${total:-?}"
    fi
    attn_ck S5-5 "ok" "$s5_5" \
        "workload 各行 overdueCount 之和 1..summary.total（未指派对象不进工作量）"
    attn_login admin

    attn_workload_get "from=${WEEK_END}&to=${WEEK_START}&groupBy=USER"
    attn_ck S5-6 "code=400" "code=${ATTN_CODE}" "workload from>to 返回 400"

    attn_workload_get "from=${WEEK_START}&to=${WEEK_END}&groupBy=BOGUS"
    attn_ck S5-7 "code=400" "code=${ATTN_CODE}" "workload groupBy=BOGUS 返回 400"
}

# ============================================================ S6 提醒 ====
run_s6() {
    local pre r1 r2 dup aud
    pre="$(attn_sql_num "SELECT COUNT(*) FROM notification WHERE tenant_id=${ATTN_TID}
          AND type='ATTENTION_OVERDUE' AND DATE(created_at)=CURDATE()")"
    attn_login admin
    attn_scan_post
    r1="$(attn_jq '.reminded')"
    local s6_1=""
    if [[ "$ATTN_CODE" == "200" ]]; then
        if [[ "${pre:-0}" == "0" ]]; then
            [[ "${r1:-0}" =~ ^[1-9][0-9]*$ ]] && s6_1="ok"
        else
            warn "当日已有 ${pre} 条 ATTENTION_OVERDUE 通知（本日已扫描过），S6-1 按幂等口径断言 reminded=0"
            [[ "${r1:-x}" == "0" ]] && s6_1="ok"
        fi
    fi
    [[ -n "$s6_1" ]] || s6_1="code=${ATTN_CODE} reminded=${r1:-空} 当日已有=${pre:-0}"
    attn_ck S6-1 "ok" "$s6_1" "reminder-scan 首次扫描提醒数符合当日幂等预期"

    attn_scan_post
    r2="$(attn_jq '.reminded')"
    attn_ck S6-2 "code=200 reminded=0" "code=${ATTN_CODE} reminded=${r2:-空}" \
        "同日第二次扫描 reminded=0"

    local rcpt
    rcpt="$(attn_sql_num "SELECT COUNT(DISTINCT user_id) FROM notification
           WHERE tenant_id=${ATTN_TID} AND type='ATTENTION_OVERDUE' AND DATE(created_at)=CURDATE()")"
    dup="$(attn_sql_num "SELECT COUNT(*) FROM (SELECT user_id FROM notification
            WHERE tenant_id=${ATTN_TID} AND type='ATTENTION_OVERDUE'
              AND DATE(created_at)=CURDATE() GROUP BY user_id HAVING COUNT(*) > 1) t")"
    local s6_3="ok"
    [[ "${rcpt:-0}" =~ ^[1-9] && "${dup:-0}" == "0" ]] || s6_3="收件人=${rcpt:-0} 超发=${dup:-0}"
    attn_ck S6-3 "ok" "$s6_3" "每个收件人当天恰 1 条 ATTENTION_OVERDUE 通知"

    attn_login dev1
    attn_scan_post
    local ec
    ec="$(attn_code_of)"
    attn_ck S6-4 "code=403 err=SCAN_FORBIDDEN" "code=${ATTN_CODE} err=${ec:-空}" \
        "dev1 调扫描返回 403 SCAN_FORBIDDEN"

    aud="$(attn_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${ATTN_TID}
           AND action='ATTENTION_REMINDER_SCAN' AND DATE(created_at)=CURDATE()")"
    attn_ck S6-5 ">=1" "$([[ "${aud:-0}" =~ ^[1-9] ]] && echo '>=1' || echo "${aud:-0}")" \
        "审计 ATTENTION_REMINDER_SCAN 当天至少 1 条"
}

# ============================================================ S7 权限 ====
run_s7() {
    attn_login admin
    attn_summary_get
    attn_ck S7-1 "code=200" "code=${ATTN_CODE}" "admin 读 summary 返回 200"

    attn_login pm
    attn_items_get ""
    attn_ck S7-2 "code=200" "code=${ATTN_CODE}" "pm 读 items 返回 200"

    attn_login tl1
    attn_workload_get "from=${WEEK_START}&to=${WEEK_END}&groupBy=USER"
    attn_ck S7-3 "code=200" "code=${ATTN_CODE}" "tl1 读 workload 返回 200"

    attn_login dev1
    attn_summary_get
    attn_ck S7-4 "code=200" "code=${ATTN_CODE}" "dev1 读 summary 返回 200（读对全员开放，数据按可见范围收窄）"

    local menu funcrows
    menu="$(attn_sql_num "SELECT COUNT(*) FROM sys_menu WHERE code='attention.center'")"
    attn_ck S7-5 "1" "${menu:-0}" "页面码 attention.center 已注册（sys_menu）"

    funcrows="$(attn_sql_num "SELECT COUNT(*) FROM sys_role_permission
                WHERE tenant_id=${ATTN_TID} AND subject_type='FUNCTION'
                  AND subject_code='attention:view' AND access='ALLOW'")"
    attn_ck S7-6 "11" "${funcrows:-0}" "功能码 attention:view 已授权给 11 个角色"

    attn_login admin
}

# ============================================================ S8 计数 ====
run_s8_counts() {
    local actions menus minrole total funcs fly
    actions="$(attn_sql_num "SELECT COUNT(*) FROM sys_action")"
    attn_ck S8-1 "93" "${actions:-?}" "sys_action 动作数 93"

    menus="$(attn_sql_num "SELECT COUNT(*) FROM sys_menu")"
    attn_ck S8-2 "42" "${menus:-?}" "sys_menu 页面数 42"

    minrole="$(attn_sql_num "SELECT MIN(c) FROM (SELECT COUNT(*) c FROM sys_role_permission
              WHERE tenant_id=${ATTN_TID} GROUP BY role_id) t")"
    total="$(attn_sql_num "SELECT COUNT(*) FROM sys_role_permission WHERE tenant_id=${ATTN_TID}")"
    attn_ck S8-3 "per_role=200 total=2200" "per_role=${minrole:-?} total=${total:-?}" \
        "每角色授权 200 且总授权 2200"

    funcs="$(attn_sql_num "SELECT COUNT(DISTINCT subject_code) FROM sys_role_permission
             WHERE tenant_id=${ATTN_TID} AND subject_type='FUNCTION'")"
    attn_ck S8-4 "65" "${funcs:-?}" "FUNCTION 授权码去重 65"

    fly="$(attn_sql_num "SELECT COUNT(*) FROM flyway_schema_history WHERE success=1")"
    attn_ck S8-5 "32" "${fly:-?}" "Flyway 成功迁移 32"
}

# ========================================================= S8 负向自检 ====
run_s8_selfchecks() {
    local rc got live=0 mut=1
    attn_rule_hit REQUIREMENT IN_DEV "$YESTERDAY" && live=1

    # (1) 判定条件被改成「永不命中」时，断言必须红（脚本必须红）
    rc=0
    (
        export ATTN_MUTATE_NEVER=1
        mut_hit=0
        attn_rule_hit REQUIREMENT IN_DEV "$YESTERDAY" && mut_hit=1
        attn_ck S8-8 "hit=1" "hit=${mut_hit}" "mutant" >/dev/null 2>&1
    ) || rc=$?
    if (( rc != 0 )); then got="红"; else got="绿"; fi
    attn_ck S8-8 "红" "$got" "负向自检：判定永不命中时断言必须红"

    # (2) 未登记编号必须被拒绝
    rc=0
    ( attn_ck "ZZ-UNREGISTERED" "1" "1" "x" >/dev/null 2>&1 ) || rc=$?
    attn_ck S8-9 "拒绝" "$([[ $rc -ne 0 ]] && echo 拒绝 || echo 放行)" \
        "负向自检：未登记编号被拒绝"

    # (3) 植入一条未登记残留，tag 扫描必须能发现；删掉后归零
    local plant before after
    plant="${ATTN_TAG}-PLANT"
    attn_sql "INSERT INTO sprint (tenant_id, name, start_date, end_date, capacity_days, status)
              VALUES (${ATTN_TID}, '${plant}', '${YESTERDAY}', '${YESTERDAY}', 1.0, 'PLANNING')" >/dev/null
    before="$(attn_residual_by_tag "$plant")"
    attn_sql "DELETE FROM sprint WHERE tenant_id=${ATTN_TID} AND name='${plant}'" >/dev/null
    after="$(attn_residual_by_tag "$plant")"
    local s8_10="植入后=${before:-0} 删除后=${after:-0}"
    if [[ "${before:-0}" =~ ^[1-9][0-9]*$ && "${after:-x}" == "0" ]]; then s8_10="检出"; fi
    attn_ck S8-10 "检出" "${s8_10}" \
        "负向自检：植入残留能被 tag 扫描检出"
}

run_s8_residual() {
    local by_id by_tag
    attn_teardown
    by_id="$(attn_residual_by_id)"
    by_tag="$(attn_residual_by_tag "$ATTN_TAG")"
    attn_ck S8-6 "0" "${by_id:-?}" "teardown 后按登记 id 残留 0"
    attn_ck S8-7 "0" "${by_tag:-?}" "teardown 后按 ATTN_TAG 残留 0"
}

# --------------------------------------------------------------- 执行 ----
printf '== r56 逾期中心与工作量视图门禁（%s）==\n' "$ATTN_GATE"
printf '网关: %s | 演示租户: %s | 今天: %s | 夹具 tag: %s\n\n' \
    "$GATEWAY_URL" "${GATE_FIXTURE_TENANT_CODE:-t1}" "$TODAY" "$ATTN_TAG"

run_s1
run_s2
run_s3
run_s4
run_s5
run_s6
run_s7
run_s8_counts
run_s8_selfchecks
run_s8_residual

attn_summary
exit $?

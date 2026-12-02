#!/usr/bin/env bash
# =============================================================================
# R52 发布单据化门禁 —— 契约 §8（S1–S8，≥28 条）
#
# 用法：
#   ./scripts/release-order-verify.sh                # 真跑（需要完整栈 + V28 + 演示数据）
#   ./scripts/release-order-verify.sh --static-only  # 只校验脚本自身（不需要栈）
#   ./scripts/release-order-verify.sh --dry-run      # 只打印断言清单（不连服务、不建夹具）
#   ./scripts/release-order-verify.sh --help         # 本说明
#
# 前置：
#   make platform-up && make platform-seed
#   req-service 需已应用 V28（flyway=28）：deploy_order.order_type / user_test_order_id /
#   interop_report_attachment_id、release.interconnect、wf_definition 1344/1345 两条独立链。
#
# 断言分组（契约 docs/teamflow/DESIGN-RELEASE-ORDERS.md §8）：
#   S1 类型与环境 R1（5）   S2 两段式 R2（6）      S3 时间窗 R3（5）   S4 联调报告 R4（4）
#   S5 自定义字段 R5（4）    S6 独立审批链 R6（4）  S7 回归与负向自检（2） S8 清理（2）
#
# 夹具纪律：
#   * 全部自建（版本名/单据 artifactVersion/字段 code 都带 GATE_RL_<tag>_ 前缀），
#     不依赖 DEMO-REL-1 或任何演示单据，也不 reset 整个租户。
#   * 退出（EXIT/INT/TERM）一律走 teardown：按 id 逐个删 + 按 tag 兜底扫，
#     双口径残留必须为 0，否则 S8 红。
#   * 健康检查/夹具失败 fail-closed：未执行的断言在汇总里补 FAIL，exit 2（不是跳过）。
#
# 结果口径：
#   每条一行 `OK [n] Sx-y 描述` / `FAIL [n] Sx-y 描述`（失败附 实际/修复），
#   末尾 `RELEASE_ORDER_TOTAL=… PASS=… FAIL=…`，全绿才 exit 0。
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SELF="$ROOT/scripts/release-order-verify.sh"
LIB="$ROOT/scripts/tests/releaseorder/_lib.sh"
RFILE="$ROOT/req-service/src/main/java/com/example/req/deploy/ReleaseOrderRules.java"
RTEST="$ROOT/req-service/src/test/java/com/example/req/deploy/ReleaseOrderRulesTest.java"
MAKEFILE="$ROOT/Makefile"

# shellcheck source=scripts/lib.sh
source "$ROOT/scripts/lib.sh"
# shellcheck source=scripts/lib/gate-fixture.sh
source "$ROOT/scripts/lib/gate-fixture.sh"
# shellcheck source=scripts/tests/releaseorder/_lib.sh
source "$LIB"

set +e

MODE=gate
for arg in "$@"; do
    case "$arg" in
        --dry-run|--offline) MODE=dry ;;
        --static-only)       MODE=static ;;
        --gate)              MODE=gate ;;
        -h|--help)           sed -n '2,44p' "$SELF"; exit 0 ;;
        *) printf '未知参数：%s（用 --help 看用法）\n' "$arg" >&2; exit 64 ;;
    esac
done
[[ "${NO_NET:-0}" == "1" ]] && MODE=dry

# ------------------------------------------------------------------ 断言清单
# 编号与契约 §8 一一对应；顺序即执行顺序，编号必须唯一且段内连续。
RELEASE_ORDER_MANIFEST=(
    "S1-1|USER_TEST 单指定 targetEnv=PROD 被拒（400 INVALID_TARGET_ENV）"
    "S1-2|PROD_RELEASE 单指定 targetEnv=UAT 被拒（400 INVALID_TARGET_ENV）"
    "S1-3|USER_TEST 单指定 targetEnv=UAT 建单成功（201，类型/环境回读一致）"
    "S1-4|PROD_RELEASE 单指定 targetEnv=PROD 建单成功（201）"
    "S1-5|已建单试图改 orderType → 409 IMMUTABLE_ORDER_TYPE"
    "S2-1|同版本无用户测试单时提交生产发版单 → 409 USER_TEST_REQUIRED（detail 不带已有单状态）"
    "S2-2|用户测试单仍为 DRAFT 时提交生产发版单 → 409 且 detail.status=DRAFT"
    "S2-3|用户测试单审批通过后登记 PASS → status=EXECUTED、executionResult=PASS"
    "S2-4|再次提交生产发版单 → 200 且 userTestOrderId 固化为该用户测试单"
    "S2-5|第二张生产发版单复用同一用户测试单 → 409 USER_TEST_ALREADY_USED"
    "S2-6|用户测试单登记 FAIL 后提交生产发版单 → 409（detail.executionResult=FAIL）"
    "S3-1|USER_TEST 计划日前 2 天提交 → 409 SUBMIT_WINDOW_EXCEEDED 且 mustSubmitBefore=计划日−3"
    "S3-2|USER_TEST 计划日前 3 天提交（边界）→ 时间窗放行"
    "S3-3|PROD_RELEASE 计划日前 1 天提交（边界）→ 时间窗放行"
    "S3-4|PROD_RELEASE 计划日当天提交 → 409 SUBMIT_WINDOW_EXCEEDED 且 mustSubmitBefore=计划日−1"
    "S3-5|计划日回退口径：planned_release_date 缺失按 end_date（数据面 NOT NULL 不可达 ⇒ 源码回退+单测+计划日锚定三证）"
    "S4-1|interconnect=1 的生产发版单未带联调报告附件 → 409 INTEROP_REPORT_REQUIRED"
    "S4-2|interconnect=1 且带的附件 id 不存在 → 409 INTEROP_REPORT_REQUIRED（detail 指回该 id）"
    "S4-3|interconnect=1 且上传并固化真实附件 → 联调报告层放行"
    "S4-4|interconnect=0 时不要求联调报告（联调层不拦）"
    "S5-1|两个 bizType 的生效字段集各自正确（DEPLOY_USER_TEST / DEPLOY_PROD_RELEASE）"
    "S5-2|DEPLOY_PROD_RELEASE 新增必填字段后提交 → 400 FIELD_REQUIRED（detail.fieldCode 指回该字段）"
    "S5-3|补齐该必填字段值后 → 不再 FIELD_REQUIRED"
    "S5-4|DEPLOY_USER_TEST 的必填字段不污染生产发版单（各查各的）"
    "S6-1|用户测试单提交后生成 REQ_USER_TEST 实例，首节点为 QA 会签"
    "S6-2|生产发版单提交后生成 REQ_PROD_RELEASE 实例，首节点为 PMO 会签"
    "S6-3|两条审批链各自独立（定义不同、实例不复用）"
    "S6-4|绑定槽可见两条新默认（REQ_USER_TEST 首节点 QA 会签、REQ_PROD_RELEASE 首节点 PMO 会签）"
    "S7-1|老形态载荷（不传 orderType/targetEnv）建单 → 落 legacy（orderType 空）且提交仍 200"
    "S7-2|负向自检：把已通过的用户测试单改回 FAIL 后同一判定翻红（变异必红）"
    "S8-1|teardown 后按 id 口径残留 0"
    "S8-2|teardown 后按 tag 口径残留 0，且演示数据未变（DEMO-REL-1 interconnect=0、发布单数不变）"
)
rl_manifest_parse "${RELEASE_ORDER_MANIFEST[@]}"

# ------------------------------------------------------------------ 运行期标签
RL_TAG="GATE_RL_$(date +%Y%m%d%H%M%S)$$"
# 自定义字段 code 有 ^[a-z][a-z0-9_]{1,47}$ 约束（大写会被 400 INVALID_FIELD_CODE）
RL_TAG_LC="$(printf '%s' "$RL_TAG" | tr 'A-Z' 'a-z')"
TODAY="$(rl_today)"
TEARDOWN_DONE=0

RL_RELEASES=(); RL_ORDERS=(); RL_REQS=(); RL_WAIVERS=(); RL_CFS=(); RL_ATTS=()
# 夹具登记表：mk_release/mk_order 常在 `id="$(mk_order ...)"` 里执行（子 shell），
# 数组追加会丢，所以真实登记落在文件里，数组只用于打印计数。
RL_REG_FILE=""
# mk_order 在 `id="$(mk_order ...)"` 里跑（子 shell），HTTP_CODE 不会回到父 shell；
# 最近一次建单的 HTTP/code 落这个文件，S1-3/S1-4 用它断 201。
RL_LAST_FILE=""
RL_DOMAIN_ID=1
RL_RD_ID=""
DEMO_ORDER_BASELINE=""
DEMO_REL_ORDER_BASELINE=""
DEMO_INTERCONNECT_BASELINE=""

# 运行期跨组共享的单据 id / 观测
S2_P0=""; S2_P1=""; S2_UT=""; S2_P2=""
S6_UT_TODO=""; S6_PROD_TODO=""

# 登记 + 写文件（子 shell 里数组会丢，文件不会）
reg_one() { [[ -n "${2:-}" ]] || return 0; [[ -n "$RL_REG_FILE" ]] && printf '%s %s\n' "$1" "$2" >>"$RL_REG_FILE"; return 0; }
reg_release() { reg_one release "${1:-}"; }
reg_order()   { reg_one order "${1:-}"; }
reg_req()     { reg_one requirement "${1:-}"; }
reg_att()     { reg_one attachment "${1:-}"; }
reg_cf()      { reg_one custom_field "${1:-}"; }
reg_waiver()  { reg_one waiver "${1:-}"; }

# reg_ids <kind>：登记表里某一类的 id，逗号分隔；空则 0（不匹配任何行）
reg_ids() {
    [[ -n "$RL_REG_FILE" && -f "$RL_REG_FILE" ]] || { printf '0'; return 0; }
    awk -v k="$1" '$1==k {printf "%s%s", (n++ ? "," : ""), $2}' "$RL_REG_FILE"
    return 0
}
reg_count() {
    [[ -n "$RL_REG_FILE" && -f "$RL_REG_FILE" ]] || { printf '0'; return 0; }
    awk -v k="$1" '$1==k {n++} END {printf "%d", n+0}' "$RL_REG_FILE"
}

# 最近一次 mk_order 的 HTTP 状态与机器码（子 shell 逃逸用）
last_http() { [[ -n "$RL_LAST_FILE" && -f "$RL_LAST_FILE" ]] && sed -n 1p "$RL_LAST_FILE"; return 0; }
last_code() { [[ -n "$RL_LAST_FILE" && -f "$RL_LAST_FILE" ]] && sed -n 2p "$RL_LAST_FILE"; return 0; }

release_tbl() { printf '`release`'; }

# =============================================================================
# 静态自检（--static-only）：只读文件，不连服务
# =============================================================================
run_static() {
    local st_total=0 st_pass=0 st_fail=0
    st_ck() {
        st_total=$((st_total + 1))
        if [[ "$2" -eq 0 ]]; then
            st_pass=$((st_pass + 1))
            printf 'OK   [%02d] %s\n' "$st_total" "$1"
        else
            st_fail=$((st_fail + 1))
            printf 'FAIL [%02d] %s\n' "$st_total" "$1"
            [[ -n "${3:-}" ]] && printf '       实际: %s\n' "$3"
        fi
    }

    rl_section "静态自检：语法"
    bash -n "$SELF" 2>/dev/null; st_ck "bash -n scripts/release-order-verify.sh" $?
    bash -n "$LIB" 2>/dev/null;  st_ck "bash -n scripts/tests/releaseorder/_lib.sh" $?
    [[ -x "$SELF" ]]; st_ck "脚本可执行位（chmod +x）" $?

    rl_section "静态自检：清单与编号"
    local n="${#RL_MANIFEST_IDS[@]}"
    (( n >= RELEASEORDER_MIN_ASSERTIONS )); st_ck "断言数 ${n} ≥ ${RELEASEORDER_MIN_ASSERTIONS}（契约 §8 下限）" $?

    local g ok gcount
    for g in S1 S2 S3 S4 S5 S6 S7 S8; do
        gcount="$(printf '%s\n' "${RL_MANIFEST_IDS[@]}" | grep -c "^${g}-")"
        ok=1; (( gcount >= 2 )) && ok=0
        st_ck "分组 ${g} 至少 2 条（实际 ${gcount}）" "$ok"
    done

    local dup
    dup="$(printf '%s\n' "${RL_MANIFEST_IDS[@]}" | sort | uniq -d | tr '\n' ' ')"
    ok=1; [[ -z "$dup" ]] && ok=0
    st_ck "断言编号唯一" "$ok" "重复编号：${dup}"

    local bad=""
    for g in S1 S2 S3 S4 S5 S6 S7 S8; do
        local ids expect=1 one
        while IFS= read -r one; do
            [[ -z "$one" ]] && continue
            if [[ "$one" != "${g}-${expect}" ]]; then bad="${bad}${one}(期望 ${g}-${expect}) "; fi
            expect=$((expect + 1))
        done <<<"$(printf '%s\n' "${RL_MANIFEST_IDS[@]}" | grep "^${g}-")"
    done
    ok=1; [[ -z "$bad" ]] && ok=0
    st_ck "每组编号从 1 连续递增" "$ok" "${bad}"

    rl_section "静态自检：依赖与契约关键字"
    ok=1
    grep -qE '(^|[^a-zA-Z])python[0-9]*[[:space:]]+-[a-zA-Z]' "$SELF" || ok=0
    st_ck "不依赖 python 解释器（bash + curl + jq + mysql 足够）" "$ok"

    local prim missing=""
    for prim in rl_ck rl_summary rl_abort rl_dry_run rl_manifest_parse rl_login rl_upload rl_sql rl_in_list rl_wait_ready; do
        grep -qE "^${prim}\(\)" "$LIB" || missing="${missing}${prim} "
    done
    ok=1; [[ -z "$missing" ]] && ok=0
    st_ck "_lib 原语齐备" "$ok" "缺失：${missing}"

    local kw missing_kw=""
    for kw in INVALID_TARGET_ENV INVALID_ORDER_TYPE IMMUTABLE_ORDER_TYPE USER_TEST_REQUIRED \
              USER_TEST_ALREADY_USED SUBMIT_WINDOW_EXCEEDED INTEROP_REPORT_REQUIRED FIELD_REQUIRED \
              REQ_USER_TEST REQ_PROD_RELEASE DEPLOY_USER_TEST DEPLOY_PROD_RELEASE; do
        grep -q "$kw" "$SELF" || missing_kw="${missing_kw}${kw} "
    done
    ok=1; [[ -z "$missing_kw" ]] && ok=0
    st_ck "契约 §5 机器码与 bizType 关键字全部覆盖" "$ok" "缺失：${missing_kw}"

    rl_section "静态自检：门禁自身纪律"
    grep -q 'rl_abort' "$SELF"; st_ck "健康检查失败 fail-closed（走 rl_abort → exit 2）" $?
    grep -q 'RL_RESIDUAL_BY_ID' "$SELF" && grep -q 'RL_RESIDUAL_BY_TAG' "$SELF"
    st_ck "teardown 双口径残留（by id / by tag）" $?
    grep -qE 'trap on_exit EXIT INT TERM' "$SELF"
    st_ck "teardown trap 挂在 EXIT/INT/TERM" $?
    local sleeps
    sleeps="$(grep -cE '(^|[^a-z_])sleep[[:space:]]+[0-9]' "$SELF")"
    ok=1; [[ "$sleeps" -eq 0 ]] && ok=0
    st_ck "主脚本无裸 sleep（只允许 _lib 的 rl_wait_ready 轮询）" "$ok" "sleep 调用 ${sleeps} 处"
    sleeps="$(grep -cE 'sleep +1' "$LIB")"
    ok=1; [[ "$sleeps" -eq 1 ]] && ok=0
    st_ck "_lib 的轮询 sleep 只有一处" "$ok" "轮询 sleep 出现 ${sleeps} 次"
    local shorts
    shorts="$(grep -cE '(\|{2})[[:space:]]*tr' "$SELF")"
    ok=1; [[ "$shorts" -eq 0 ]] && ok=0
    st_ck "不靠 OR-true 短路吞掉失败（一律 rl_abort/exit 显式退出）" "$ok" "短路吞错出现 ${shorts} 次"
    grep -q 'exit 64' "$SELF"; st_ck "参数非法 → exit 64（与既有门禁一致）" $?
    grep -q 'S7-2' "$SELF" && grep -q 'mutation\|变异' "$SELF"
    st_ck "S7 负向自检以变异必红实现（不是 skip）" $?

    local funcs dupf
    funcs="$(grep -oE '^[a-z_]+\(\)' "$SELF" | sort)"
    dupf="$(printf '%s\n' "$funcs" | uniq -d | tr '\n' ' ')"
    ok=1; [[ -z "$dupf" ]] && ok=0
    st_ck "无重复函数定义" "$ok" "重复：${dupf}"

    rl_section "静态自检：Makefile 封装"
    grep -qE '^release-order-verify:' "$MAKEFILE"
    st_ck "Makefile 有 release-order-verify 目标（薄封装，不内联逻辑）" $?
    grep -qE '^\.PHONY:.*release-order-verify|^\.PHONY: release-order-verify' "$MAKEFILE"
    st_ck "Makefile .PHONY 声明 release-order-verify" $?
    grep -q 'scripts/release-order-verify.sh' "$MAKEFILE"
    st_ck "Makefile 目标调用 scripts/release-order-verify.sh" $?

    printf '\nRELEASE_ORDER_VERIFY_STATIC=%d PASS=%d FAIL=%d\n' "$st_total" "$st_pass" "$st_fail"
    [[ "$st_fail" -eq 0 ]]
}

# =============================================================================
# 夹具构造
# =============================================================================
mk_release() { # mk_release <case> <plannedOffsetDays> [endOffsetDays]
    local case_name="$1" planned_off="$2" end_off="${3:-12}"
    local planned end start body id
    planned="$(rl_date_offset "$planned_off")"
    end="$(rl_date_offset "$end_off")"
    start="$(rl_date_offset -7)"
    [[ -n "$planned" && -n "$end" && -n "$start" ]] || return 1
    body="$(jq -cn --arg name "${RL_TAG}_${case_name}" --argjson dom "$RL_DOMAIN_ID" \
        --arg s "$start" --arg e "$end" --arg p "$planned" \
        '{name:$name,domainId:$dom,startDate:$s,endDate:$e,plannedReleaseDate:$p,
          gateMode:"STRICT",releaseLevel:"NORMAL"}')"
    api_call POST /api/req/releases "$body"
    id="$(rl_id_of "$HTTP_BODY")"
    [[ -n "$id" ]] || return 1
    reg_release "$id"
    printf '%s' "$id"
}

lock_release() {
    rl_sql "UPDATE \`release\` SET status='LOCKED', locked_at=NOW(3) WHERE id=$1" >/dev/null
}

waive_gate() { # waive_gate <releaseId> <ruleCode>
    local rel="$1" rule="$2" body id
    body="$(jq -cn --argjson r "$rel" --arg rule "$rule" --arg why "${RL_TAG} 门禁夹具：仅本夹具版本" \
        '{releaseId:$r,ruleCode:$rule,reason:$why,impactScope:"仅门禁夹具版本，不涉及生产数据",expiryDays:1}')"
    api_call POST /api/deliver/quality-gates/waivers "$body"
    id="$(rl_id_of "$HTTP_BODY")"
    [[ -n "$id" ]] || return 1
    api_call POST "/api/deliver/quality-gates/waivers/$id/approve" \
        "$(jq -cn --arg c "${RL_TAG} 门禁夹具自审" '{comment:$c,confirmSelfApproval:true}')"
    [[ "${HTTP_CODE:-}" == 200 ]] || return 1
    reg_waiver "$id"
    return 0
}

# green_release：把自建版本变成"可提交"的版本（LOCKED + 质量门豁免）。
# 只是夹具手段：r52 的九项准入与质量门是 r46 既有能力，本门禁不重复验证它，
# 但 S2/S6/S7 需要一次真提交（200），所以必须让既有闸门放行。
green_release() { # green_release <releaseId> <case>
    local rel="$1" case_name="$2" fails rule res
    lock_release "$rel"
    api_call POST "/api/deliver/quality-gates/$rel/evaluate"
    [[ "${HTTP_CODE:-}" =~ ^2 ]] || { rl_warn "${case_name}: 质量门评估失败（HTTP ${HTTP_CODE}）"; return 1; }
    fails="$(rl_list "$HTTP_BODY" '[.rules[]? | select(.status == "FAIL" and .required == true) | .code]')"
    if [[ -n "$fails" ]]; then
        while IFS= read -r rule; do
            [[ -z "$rule" ]] && continue
            waive_gate "$rel" "$rule" || { rl_warn "${case_name}: 豁免 ${rule} 失败（HTTP ${HTTP_CODE}）"; return 1; }
        done <<<"$fails"
    fi
    api_call POST "/api/deliver/quality-gates/$rel/evaluate"
    res="$(rl_pick "$HTTP_BODY" '.result')"
    case "$res" in
        PASS|PASS_WITH_WAIVER) return 0 ;;
        *) rl_warn "${case_name}: 质量门未通过（result=${res}）"; return 1 ;;
    esac
}

mk_requirement() { # mk_requirement <type> <parentId|-> <label>
    local type="$1" parent="$2" label="$3" body id due
    due="$(rl_date_offset 30)"
    body="$(jq -cn --arg t "$type" --arg ti "${RL_TAG}_${label}" --argjson dom "$RL_DOMAIN_ID" \
        --arg p "$parent" --arg due "$due" \
        '{type:$t,title:$ti,priority:"P1",domainIds:[$dom],expectedDeliveryDate:$due}
         + (if $p != "-" then {parentId:($p | tonumber)} else {} end)')"
    api_call POST /api/req/requirements "$body"
    id="$(rl_id_of "$HTTP_BODY")"
    if [[ -n "$id" ]]; then
        reg_req "$id"
        printf '%s' "$id"
        return 0
    fi
    return 1
}

# 绿需求链：BUS(POOLED) → PDR(SCHEDULED) → RD(DONE + MR + 人天)，
# 并给 RD 落两笔 APPROVED 的 REQ_SUBMIT / REQ_REVIEW 审批实例（准入第 ③ 项）。
# 没有这条链，九项准入的第 ①②③④⑤ 项都会 FAIL（"未关联任何研发需求"），
# 而 r52 的两段式与审批链断言必须走到 submit 200，所以它是必要夹具。
build_green_requirement() {
    local bus pdr rd
    bus="$(mk_requirement BUS - BUS)" || return 1
    rl_sql "UPDATE requirement SET status='POOLED' WHERE id=$bus" >/dev/null
    pdr="$(mk_requirement PDR "$bus" PDR)" || return 1
    rl_sql "UPDATE requirement SET status='SCHEDULED' WHERE id=$pdr" >/dev/null
    rd="$(mk_requirement RD "$pdr" RD)" || return 1
    rl_sql "UPDATE requirement SET status='DONE', mr_url='https://git.example.com/gate/${RL_TAG}/mr/1',
            estimate_days=3, actual_days=2 WHERE id=$rd" >/dev/null
    rl_sql "INSERT INTO wf_instance (tenant_id, definition_id, definition_version, biz_type, biz_id,
                initiator_id, status, current_node, active_flag, started_at, ended_at, created_by, updated_by)
            VALUES (1, 1, 1, 'REQ_SUBMIT', $rd, 1, 'APPROVED', NULL, 0, NOW(3), NOW(3), 1, 1),
                   (1, 2, 1, 'REQ_REVIEW', $rd, 1, 'APPROVED', NULL, 0, NOW(3), NOW(3), 1, 1)" >/dev/null
    RL_RD_ID="$rd"
    printf '%s' "$rd"
}

mk_order() { # mk_order <case> <releaseId> <orderType|-> <env> [extraJson]
    local case_name="$1" rel="$2" type="$3" env="$4" extra="${5:-}"
    local ws we body id
    [[ -n "$extra" ]] || extra="{}"
    ws="${TODAY}T09:00:00+08:00"
    we="${TODAY}T18:00:00+08:00"
    body="$(jq -cn --argjson rel "$rel" --arg env "$env" --arg ws "$ws" --arg we "$we" \
        --arg art "${RL_TAG}_${case_name}" --arg type "$type" \
        --argjson req "${RL_RD_ID:-0}" --argjson extra "$extra" \
        '{releaseId:$rel, env:$env, windowStart:$ws, windowEnd:$we,
          artifactVersion:$art,
          steps:[{name:"部署", order:1}],
          rollbackPlan:"回滚到上一版镜像", impact:"仅门禁夹具环境"}
         + (if $req > 0 then {requirementIds:[$req]} else {} end)
         + (if $type != "-" then {orderType:$type, targetEnv:$env} else {} end)
         + $extra')"
    api_call POST /api/req/deploy-orders "$body"
    [[ -n "$RL_LAST_FILE" ]] && printf '%s\n%s\n' "${HTTP_CODE:-}" "$(rl_err_code "$HTTP_BODY")" >"$RL_LAST_FILE"
    id="$(rl_id_of "$HTTP_BODY")"
    [[ -n "$id" ]] || return 1
    reg_order "$id"
    printf '%s' "$id"
}

# 夹具直改：把用户测试单置成「已登记结果」的状态。
# 用途仅限"前提夹具"（S3 的 PROD 时间窗边界、S4 的联调报告、S5 的自定义字段），
# 这些用例验证的是 R3/R4/R5 这一层，走完整 submit+审批会把 3~5 分钟的夹具成本
# 摊到每条断言上；真走 API 的那一次留在 S2-3/S2-4（登记 PASS 必须过真接口）。
set_user_test_state() { # set_user_test_state <orderId> <status> <result>
    rl_sql "UPDATE deploy_order SET status='$2', execution_result='$3', ended_at=NOW(3) WHERE id=$1" >/dev/null
    local got
    got="$(rl_sql "SELECT CONCAT(status,'/',COALESCE(execution_result,'-')) FROM deploy_order WHERE id=$1")"
    [[ "$got" == "$2/$3" ]]
}

approve_chain() { # approve_chain <bizId> <bizType> [maxRounds]
    local biz="$1" type="$2" max="${3:-5}" round user list tid n
    for (( round = 1; round <= max; round++ )); do
        n=0
        # 会签节点是 mode=ALL：同一角色的每个用户都要签（QA=qa1/qa2、PMO=tl1/vendor1），
        # 少一个用户就会停在 PENDING_APPROVAL。
        for user in qa1 qa2 tl1 vendor1 pm mgr1 po1 admin; do
            if ! rl_login "$user"; then
                rl_warn "approve_chain：$user 登录失败，跳过该用户本轮"
                continue
            fi
            api_call GET '/api/req/approvals/todo?page=1&size=200'
            [[ "${HTTP_CODE:-}" == 200 ]] || rl_warn "approve_chain：$user 的待办查询 HTTP=${HTTP_CODE:-?}"
            list="$(rl_list "$HTTP_BODY" "[.items[]? | select(.bizId == $biz and .bizType == \"$type\") | .taskId]")"
            if [[ -z "$list" ]]; then
                rl_note "approve_chain r${round} ${user}：无 $type/$biz 待办（待办总数=$(rl_len "$HTTP_BODY" '.items'))"
                continue
            fi
            while IFS= read -r tid; do
                [[ -z "$tid" ]] && continue
                api_call POST "/api/req/approvals/tasks/$tid/actions" \
                    "$(jq -cn --arg c "${RL_TAG} 门禁夹具：同意" '{action:"APPROVE",comment:$c}')"
                if [[ "${HTTP_CODE:-}" == 200 ]]; then
                    n=$((n + 1))
                else
                    rl_warn "approve_chain r${round} ${user}：task $tid 审批失败 HTTP=${HTTP_CODE:-?} code=$(rl_err_code "$HTTP_BODY")"
                fi
            done <<<"$list"
        done
        rl_note "approve_chain r${round}：本轮同意 $n 个任务"
        (( n == 0 )) && break
    done
    rl_as_admin
    return 0
}

todo_node() { # todo_node <user> <bizId> <bizType> → "节点名|taskId|instanceId"
    rl_login "$1" || return 1
    api_call GET '/api/req/approvals/todo?page=1&size=200'
    printf '%s' "$HTTP_BODY" | jq -r \
        "[.items[]? | select(.bizId == $2 and .bizType == \"$3\")][0] | if . == null then \"\" else \"\\(.nodeName)|\\(.taskId)|\\(.instanceId)\" end" 2>/dev/null
}

# 时间窗"放行"判据：本层不拦。契约 §8 S3 只验证时间窗这一层——
# 后续的 RELEASE_NOT_LOCKED / QUALITY_GATE_FAILED / ADMISSION_FAILED 是更后面的层，
# 不应算作本层失败（它们的存在正是"时间窗已放行"的证据）。
window_passed() {
    local code
    code="$(rl_err_code "$HTTP_BODY")"
    [[ "$code" != SUBMIT_WINDOW_EXCEEDED ]]
}

build_fixtures() {
    rl_section "夹具：自建版本 / 需求链 / 单据"
    RL_DOMAIN_ID="$(rl_sql "SELECT id FROM domain WHERE tenant_id=1 ORDER BY id LIMIT 1")"
    [[ -n "$RL_DOMAIN_ID" ]] || RL_DOMAIN_ID=1

    DEMO_ORDER_BASELINE="$(rl_sql_num "SELECT COUNT(*) FROM deploy_order WHERE tenant_id=1")"
    DEMO_REL_ORDER_BASELINE="$(rl_sql_num "SELECT COUNT(*) FROM deploy_order o JOIN \`release\` r
        ON r.id=o.release_id WHERE r.code='DEMO-REL-1'")"
    DEMO_INTERCONNECT_BASELINE="$(rl_sql_num "SELECT interconnect+0 FROM \`release\` WHERE code='DEMO-REL-1' LIMIT 1")"

    REL_PLAIN="$(mk_release PLAIN 10 12)" || rl_abort "夹具：建版本 ${RL_TAG}_PLAIN 失败"
    REL_W2="$(mk_release W2 2 12)" || rl_abort "夹具：建版本 ${RL_TAG}_W2 失败"
    REL_W3="$(mk_release W3 3 12)" || rl_abort "夹具：建版本 ${RL_TAG}_W3 失败"
    REL_ANCHOR="$(mk_release ANCHOR 2 30)" || rl_abort "夹具：建版本 ${RL_TAG}_ANCHOR 失败"
    REL_LATE="$(mk_release LATE 1 12)" || rl_abort "夹具：建版本 ${RL_TAG}_LATE 失败"
    REL_TODAY="$(mk_release TODAY 0 12)" || rl_abort "夹具：建版本 ${RL_TAG}_TODAY 失败"
    REL_FAIL="$(mk_release FAIL 10 12)" || rl_abort "夹具：建版本 ${RL_TAG}_FAIL 失败"
    REL_I1="$(mk_release I1 10 12)" || rl_abort "夹具：建版本 ${RL_TAG}_I1 失败"
    REL_I0="$(mk_release I0 10 12)" || rl_abort "夹具：建版本 ${RL_TAG}_I0 失败"
    REL_CF="$(mk_release CF 10 12)" || rl_abort "夹具：建版本 ${RL_TAG}_CF 失败"
    REL_GREEN="$(mk_release GREEN 10 12)" || rl_abort "夹具：建版本 ${RL_TAG}_GREEN 失败"
    REL_LEGACY="$(mk_release LEGACY 10 12)" || rl_abort "夹具：建版本 ${RL_TAG}_LEGACY 失败"

    # interconnect=1（R4 的场景），用完在 teardown 里随版本一起删
    api_call PUT "/api/req/releases/$REL_I1" "$(jq -cn '{interconnect:true}')"
    [[ "${HTTP_CODE:-}" == 200 ]] || rl_abort "夹具：版本 $REL_I1 置 interconnect=true 失败（HTTP ${HTTP_CODE}）"
    local got_ic
    got_ic="$(rl_sql_num "SELECT interconnect+0 FROM \`release\` WHERE id=$REL_I1")"
    [[ "$got_ic" == "1" ]] || rl_abort "夹具：版本 $REL_I1 的 interconnect 未落库为 1（读回 ${got_ic}）"

    build_green_requirement >/dev/null || rl_abort "夹具：绿需求链（BUS→PDR→RD + 两条 APPROVED 实例）构造失败"
    [[ -n "$RL_RD_ID" ]] || rl_abort "夹具：需求链未产出 RD"

    green_release "$REL_GREEN" GREEN || rl_abort "夹具：版本 $REL_GREEN 未能变成可提交状态（LOCKED + 质量门豁免）"
    green_release "$REL_LEGACY" LEGACY || rl_abort "夹具：版本 $REL_LEGACY 未能变成可提交状态（LOCKED + 质量门豁免）"

    S2_P0="$(mk_order S2_prod_gate "$REL_GREEN" PROD_RELEASE PROD)" || rl_abort "夹具：S2 生产发版单建单失败"
    S2_P1="$(mk_order S2_prod_second "$REL_GREEN" PROD_RELEASE PROD)" || rl_abort "夹具：S2 第二张生产发版单建单失败"

    S3_UT2="$(mk_order S3_ut_minus2 "$REL_W2" USER_TEST TEST)" || rl_abort "夹具：S3 用户测试单（计划日−2）建单失败"
    S3_UT3="$(mk_order S3_ut_minus3 "$REL_W3" USER_TEST TEST)" || rl_abort "夹具：S3 用户测试单（计划日−3）建单失败"
    S3_ANCHOR_UT="$(mk_order S3_ut_anchor "$REL_ANCHOR" USER_TEST TEST)" || rl_abort "夹具：S3 计划日锚定单建单失败"
    S3_LATE_UT="$(mk_order S3_ut_late "$REL_LATE" USER_TEST TEST)" || rl_abort "夹具：S3 用户测试单（−1 边界）建单失败"
    S3_LATE_PROD="$(mk_order S3_prod_late "$REL_LATE" PROD_RELEASE PROD)" || rl_abort "夹具：S3 生产单（−1 边界）建单失败"
    S3_TODAY_UT="$(mk_order S3_ut_today "$REL_TODAY" USER_TEST TEST)" || rl_abort "夹具：S3 用户测试单（当天）建单失败"
    S3_TODAY_PROD="$(mk_order S3_prod_today "$REL_TODAY" PROD_RELEASE PROD)" || rl_abort "夹具：S3 生产单（当天）建单失败"

    S4_UT_I1="$(mk_order S4_ut_interop "$REL_I1" USER_TEST TEST)" || rl_abort "夹具：S4 用户测试单（interconnect=1）建单失败"
    S4_P4="$(mk_order S4_prod_no_att "$REL_I1" PROD_RELEASE PROD)" || rl_abort "夹具：S4 生产单（未带附件）建单失败"
    S4_P5="$(mk_order S4_prod_bogus_att "$REL_I1" PROD_RELEASE PROD '{"interopReportAttachmentId":999999999}')" \
        || rl_abort "夹具：S4 生产单（不存在的附件 id）建单失败"
    S4_P6="$(mk_order S4_prod_real_att "$REL_I1" PROD_RELEASE PROD)" || rl_abort "夹具：S4 生产单（真实附件）建单失败"
    S4_UT_I0="$(mk_order S4_ut_no_interop "$REL_I0" USER_TEST TEST)" || rl_abort "夹具：S4 用户测试单（interconnect=0）建单失败"
    S4_P7="$(mk_order S4_prod_no_interop "$REL_I0" PROD_RELEASE PROD)" || rl_abort "夹具：S4 生产单（interconnect=0）建单失败"

    S5_P8="$(mk_order S5_prod_custom_field "$REL_CF" PROD_RELEASE PROD)" || rl_abort "夹具：S5 生产单建单失败"

    S2_UT_FAIL="$(mk_order S2_ut_fail "$REL_FAIL" USER_TEST TEST)" || rl_abort "夹具：S2 用户测试单（FAIL）建单失败"
    S2_P2="$(mk_order S2_prod_fail_ut "$REL_FAIL" PROD_RELEASE PROD)" || rl_abort "夹具：S2 生产单（FAIL 前置）建单失败"

    S7_LEG_UT="$(mk_order S7_ut_legacy "$REL_LEGACY" USER_TEST TEST)" || rl_abort "夹具：S7 用户测试单建单失败"
    S7_L0="$(mk_order S7_prod_legacy_form "$REL_LEGACY" - PROD)" || rl_abort "夹具：S7 老单形态建单失败"

    # 前提直改：这些单必须在"已执行 PASS/FAIL"态，才能把断言聚焦到 R3/R4/R5 那一层
    set_user_test_state "$S3_LATE_UT" EXECUTED PASS   || rl_abort "夹具：S3_LATE_UT 置 EXECUTED/PASS 失败"
    set_user_test_state "$S3_TODAY_UT" EXECUTED PASS  || rl_abort "夹具：S3_TODAY_UT 置 EXECUTED/PASS 失败"
    set_user_test_state "$S4_UT_I1" EXECUTED PASS     || rl_abort "夹具：S4_UT_I1 置 EXECUTED/PASS 失败"
    set_user_test_state "$S4_UT_I0" EXECUTED PASS     || rl_abort "夹具：S4_UT_I0 置 EXECUTED/PASS 失败"
    set_user_test_state "$S7_LEG_UT" EXECUTED PASS    || rl_abort "夹具：S7_LEG_UT 置 EXECUTED/PASS 失败"
    set_user_test_state "$S2_UT_FAIL" EXECUTED FAIL   || rl_abort "夹具：S2_UT_FAIL 置 EXECUTED/FAIL 失败"

    rl_note "夹具就绪：版本 $(reg_count release) 个 · 单据 $(reg_count order) 张 · 需求 $(reg_count requirement) 条 · 质量门豁免 $(reg_count waiver) 条"
}

# =============================================================================
# S1 类型与环境（R1）
# =============================================================================
check_s1() {
    rl_section "S1 类型与环境（R1）"
    local ok id body

    api_call POST /api/req/deploy-orders "$(jq -cn --argjson rel "$REL_PLAIN" --arg ws "${TODAY}T09:00:00+08:00" \
        --arg we "${TODAY}T18:00:00+08:00" --arg art "${RL_TAG}_S1_bad_ut_prod" --argjson req "$RL_RD_ID" \
        '{releaseId:$rel, orderType:"USER_TEST", targetEnv:"PROD", windowStart:$ws, windowEnd:$we,
          artifactVersion:$art, steps:[{name:"部署", order:1}], rollbackPlan:"回滚", impact:"无",
          requirementIds:[$req]}')"
    ok=1
    [[ "${HTTP_CODE:-}" == 400 && "$(rl_err_code "$HTTP_BODY")" == INVALID_TARGET_ENV ]] && ok=0
    rl_ck S1-1 "USER_TEST 单指定 targetEnv=PROD 被拒（400 INVALID_TARGET_ENV）" "$ok" \
        "$(rl_detail) detail=$(rl_err_detail "$HTTP_BODY")" \
        "R1：USER_TEST 只允许 TEST/UAT；检查 ReleaseOrderRules.requireValidTargetEnv 与 create 的调用顺序"

    api_call POST /api/req/deploy-orders "$(jq -cn --argjson rel "$REL_PLAIN" --arg ws "${TODAY}T09:00:00+08:00" \
        --arg we "${TODAY}T18:00:00+08:00" --arg art "${RL_TAG}_S1_bad_prod_uat" --argjson req "$RL_RD_ID" \
        '{releaseId:$rel, orderType:"PROD_RELEASE", targetEnv:"UAT", windowStart:$ws, windowEnd:$we,
          artifactVersion:$art, steps:[{name:"部署", order:1}], rollbackPlan:"回滚", impact:"无",
          requirementIds:[$req]}')"
    ok=1
    [[ "${HTTP_CODE:-}" == 400 && "$(rl_err_code "$HTTP_BODY")" == INVALID_TARGET_ENV ]] && ok=0
    rl_ck S1-2 "PROD_RELEASE 单指定 targetEnv=UAT 被拒（400 INVALID_TARGET_ENV）" "$ok" \
        "$(rl_detail)" "R1：PROD_RELEASE 只允许 PROD"

    id="$(mk_order S1_ut_uat "$REL_PLAIN" USER_TEST UAT)"
    local mk_http mk_code
    mk_http="$(last_http)"; mk_code="$(last_code)"
    ok=1
    [[ -n "$id" && "$mk_http" == 201 ]] && ok=0
    if [[ "$ok" -eq 0 ]]; then
        api_call GET "/api/req/deploy-orders/$id"
        local t e
        t="$(rl_pick "$HTTP_BODY" '.orderType')"
        e="$(rl_pick "$HTTP_BODY" '.targetEnv' '.env')"
        ok=1
        [[ "$t" == USER_TEST && "$e" == UAT ]] && ok=0
        rl_ck S1-3 "USER_TEST 单指定 targetEnv=UAT 建单成功（201，类型/环境回读一致）" "$ok" \
            "orderType=$t targetEnv=$e" "检查 detail 是否回填 orderType/targetEnv"
    else
        rl_ck S1-3 "USER_TEST 单指定 targetEnv=UAT 建单成功（201，类型/环境回读一致）" 1 \
            "建单 HTTP=$mk_http code=$mk_code id=${id:--}" \
            "R1 放行分支：USER_TEST 到 UAT 应 201"
    fi

    id="$(mk_order S1_prod_prod "$REL_PLAIN" PROD_RELEASE PROD)"
    mk_http="$(last_http)"; mk_code="$(last_code)"
    ok=1
    [[ -n "$id" && "$mk_http" == 201 ]] && ok=0
    rl_ck S1-4 "PROD_RELEASE 单指定 targetEnv=PROD 建单成功（201）" "$ok" \
        "建单 HTTP=$mk_http code=$mk_code id=${id:--}" \
        "R1 放行分支：PROD_RELEASE 到 PROD 应 201"

    if [[ -n "$id" ]]; then
        api_call PUT "/api/req/deploy-orders/$id" "$(jq -cn '{orderType:"USER_TEST"}')"
        ok=1
        [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == IMMUTABLE_ORDER_TYPE ]] && ok=0
        rl_ck S1-5 "已建单试图改 orderType → 409 IMMUTABLE_ORDER_TYPE" "$ok" \
            "$(rl_detail) detail=$(rl_err_detail "$HTTP_BODY")" \
            "update() 在改类型时必须抛 IMMUTABLE_ORDER_TYPE（不能静默忽略）"
    else
        rl_ck S1-5 "已建单试图改 orderType → 409 IMMUTABLE_ORDER_TYPE" 1 "S1-4 建单失败，无单可改" "先修 S1-4"
    fi
}

# =============================================================================
# S2 两段式（R2）
# =============================================================================
check_s2() {
    rl_section "S2 两段式（R2）"
    local ok d

    # S2-1：此刻 REL_GREEN 下还没有任何用户测试单
    api_call POST "/api/req/deploy-orders/$S2_P0/submit" '{}'
    d="$(rl_err_detail "$HTTP_BODY")"
    ok=1
    [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == USER_TEST_REQUIRED ]] && ok=0
    [[ -n "$(rl_pick "$d" '.status')" ]] && ok=1
    rl_ck S2-1 "同版本无用户测试单时提交生产发版单 → 409 USER_TEST_REQUIRED（detail 不带已有单状态）" "$ok" \
        "$(rl_detail) detail=$d" "R2：无候选单时 detail 里不应出现 status（契约 §5 R2）"

    # S2-2：建一张 DRAFT 的用户测试单，detail 应带出来它的状态
    S2_UT="$(mk_order S2_ut_main "$REL_GREEN" USER_TEST TEST)"
    if [[ -z "$S2_UT" ]]; then
        rl_ck S2-2 "用户测试单仍为 DRAFT 时提交生产发版单 → 409 且 detail.status=DRAFT" 1 \
            "$(rl_detail '建用户测试单')" "先修夹具建单"
    else
        api_call POST "/api/req/deploy-orders/$S2_P0/submit" '{}'
        d="$(rl_err_detail "$HTTP_BODY")"
        ok=1
        [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == USER_TEST_REQUIRED ]] && ok=0
        [[ "$(rl_pick "$d" '.status')" == DRAFT ]] || ok=1
        rl_ck S2-2 "用户测试单仍为 DRAFT 时提交生产发版单 → 409 且 detail.status=DRAFT" "$ok" \
            "$(rl_detail) detail=$d" "R2：候选单状态要透出，前端据此提示"
    fi

    # S2-3：用户测试单走完整 submit → 审批 → 登记 PASS
    api_call POST "/api/req/deploy-orders/$S2_UT/submit" '{}'
    [[ "${HTTP_CODE:-}" == 200 ]] || rl_abort \
        "夹具：用户测试单 $S2_UT 提交未通过（HTTP ${HTTP_CODE} code=$(rl_err_code "$HTTP_BODY") detail=$(rl_err_detail "$HTTP_BODY")）；S2-3 起的真实链路无法构造"
    S6_UT_TODO="$(todo_node qa1 "$S2_UT" REQ_USER_TEST)"
    approve_chain "$S2_UT" REQ_USER_TEST
    api_call PUT "/api/req/deploy-orders/$S2_UT/user-test-result" \
        "$(jq -cn --arg n "${RL_TAG} 门禁夹具：用户测试通过" '{result:"PASS",note:$n}')"
    local put_http="$HTTP_CODE" put_code put_body="$HTTP_BODY"
    put_code="$(rl_err_code "$put_body")"
    api_call GET "/api/req/deploy-orders/$S2_UT"
    local st ex exdb
    st="$(rl_pick "$HTTP_BODY" '.status')"
    ex="$(rl_pick "$HTTP_BODY" '.execution.result' '.executionResult')"
    exdb="$(rl_sql "SELECT COALESCE(execution_result,'-') FROM deploy_order WHERE id=$S2_UT")"
    ok=1
    [[ "$st" == EXECUTED && "$ex" == PASS && "$exdb" == PASS ]] && ok=0
    rl_ck S2-3 "用户测试单审批通过后登记 PASS → status=EXECUTED、executionResult=PASS" "$ok" \
        "PUT=HTTP $put_http code=$put_code · 回读 status=$st execution.result=$ex · 库 execution_result=$exdb" \
        "R7：PASS 才进 EXECUTED 终态；先确认 REQ_USER_TEST 审批链（qa1+qa2 会签）已走到 APPROVED"

    # S2-4：生产发版单再次提交，固化 userTestOrderId
    api_call POST "/api/req/deploy-orders/$S2_P0/submit" '{}'
    local sub_http="$HTTP_CODE" sub_code
    sub_code="$(rl_err_code "$HTTP_BODY")"
    api_call GET "/api/req/deploy-orders/$S2_P0"
    local fixed pst
    fixed="$(rl_pick "$HTTP_BODY" '.userTestOrderId')"
    pst="$(rl_pick "$HTTP_BODY" '.status')"
    ok=1
    [[ "$sub_http" == 200 ]] && ok=0
    [[ "$fixed" == "$S2_UT" ]] || ok=1
    rl_ck S2-4 "再次提交生产发版单 → 200 且 userTestOrderId 固化为该用户测试单" "$ok" \
        "submit=HTTP $sub_http code=$sub_code · userTestOrderId=${fixed}（期望 ${S2_UT}）· status=$pst" \
        "R2：命中候选单后要固化到 user_test_order_id，后续只认这张"

    # S2-5：第二张生产单复用同一用户测试单
    api_call POST "/api/req/deploy-orders/$S2_P1/submit" '{}'
    ok=1
    [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == USER_TEST_ALREADY_USED ]] && ok=0
    rl_ck S2-5 "第二张生产发版单复用同一用户测试单 → 409 USER_TEST_ALREADY_USED" "$ok" \
        "$(rl_detail) detail=$(rl_err_detail "$HTTP_BODY")" "R2 去重：一张用户测试单只能支撑一张生产单"

    # S2-6：用户测试单 FAIL 时生产单不放行
    api_call POST "/api/req/deploy-orders/$S2_P2/submit" '{}'
    d="$(rl_err_detail "$HTTP_BODY")"
    ok=1
    [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == USER_TEST_REQUIRED ]] && ok=0
    [[ "$(rl_pick "$d" '.executionResult')" == FAIL ]] || ok=1
    rl_ck S2-6 "用户测试单登记 FAIL 后提交生产发版单 → 409（detail.executionResult=FAIL）" "$ok" \
        "$(rl_detail) detail=$d" "R2：只有 EXECUTED+PASS 才算通过"
}

# =============================================================================
# S3 时间窗（R3）
# =============================================================================
check_s3() {
    rl_section "S3 时间窗（R3）"
    local ok d planned must

    # S3-1：用户测试单计划日前 2 天 → 已过最晚提交日（计划日−3）
    api_call POST "/api/req/deploy-orders/$S3_UT2/submit" '{}'
    d="$(rl_err_detail "$HTTP_BODY")"
    planned="$(rl_date_offset 2)"
    must="$(rl_date_offset -1)"
    ok=1
    [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == SUBMIT_WINDOW_EXCEEDED ]] && ok=0
    [[ "$(rl_pick "$d" '.plannedDate')" == "$planned" ]] || ok=1
    [[ "$(rl_pick "$d" '.mustSubmitBefore')" == "$must" ]] || ok=1
    rl_ck S3-1 "USER_TEST 计划日前 2 天提交 → 409 SUBMIT_WINDOW_EXCEEDED 且 mustSubmitBefore=计划日−3" "$ok" \
        "$(rl_detail) detail=${d}（期望 plannedDate=$planned mustSubmitBefore=${must}）" \
        "R3：deadline=plan−3（USER_TEST），today.isAfter(deadline) 才拦"

    # S3-2：恰好计划日前 3 天（边界放行）
    api_call POST "/api/req/deploy-orders/$S3_UT3/submit" '{}'
    ok=1
    window_passed && ok=0
    rl_ck S3-2 "USER_TEST 计划日前 3 天提交（边界）→ 时间窗放行" "$ok" \
        "$(rl_detail)（期望不是 SUBMIT_WINDOW_EXCEEDED；后续层失败不算本层）" \
        "R3 边界：today == plan−3 应放行"

    # S3-3：生产单恰好计划日前 1 天（边界放行）
    api_call POST "/api/req/deploy-orders/$S3_LATE_PROD/submit" '{}'
    ok=1
    window_passed && ok=0
    rl_ck S3-3 "PROD_RELEASE 计划日前 1 天提交（边界）→ 时间窗放行" "$ok" \
        "$(rl_detail)" "R3 边界：today == plan−1 应放行（PROD）"

    # S3-4：生产单计划日当天 → 已过（计划日−1）
    api_call POST "/api/req/deploy-orders/$S3_TODAY_PROD/submit" '{}'
    d="$(rl_err_detail "$HTTP_BODY")"
    must="$(rl_date_offset -1)"
    ok=1
    [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == SUBMIT_WINDOW_EXCEEDED ]] && ok=0
    [[ "$(rl_pick "$d" '.mustSubmitBefore')" == "$must" ]] || ok=1
    rl_ck S3-4 "PROD_RELEASE 计划日当天提交 → 409 SUBMIT_WINDOW_EXCEEDED 且 mustSubmitBefore=计划日−1" "$ok" \
        "$(rl_detail) detail=${d}（期望 mustSubmitBefore=${must}）" "R3：PROD 至少提前 1 天"

    # S3-5：计划日口径（planned_release_date 优先；缺失才回退 end_date）
    #
    # 说明：release.planned_release_date 在 V28 库里是 NOT NULL，API 不给这个字段会 500，
    # 所以"planned 为空 → 回退 end_date"这条分支在数据面不可达（见最终报告的偏离一节）。
    # 这里用三条可执行证据闭合这一条：
    #   ① 运行时：同一张单的 detail.plannedDate 取 planned_release_date（计划日+2），
    #      不是 end_date（+30）——证明计划日口径没被 end_date 污染；
    #   ② 源码：ReleaseOrderRules.plannedDate 存在 getEndDate() 回退分支；
    #   ③ 单测：ReleaseOrderRulesTest 覆盖"planned_release_date 为空才回退 end_date"。
    api_call POST "/api/req/deploy-orders/$S3_ANCHOR_UT/submit" '{}'
    d="$(rl_err_detail "$HTTP_BODY")"
    local pd md endd notnull fallback_src unit_test
    pd="$(rl_pick "$d" '.plannedDate')"
    md="$(rl_pick "$d" '.mustSubmitBefore')"
    endd="$(rl_date_offset 30)"
    notnull="$(rl_sql "SELECT IS_NULLABLE FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='release' AND column_name='planned_release_date'")"
    fallback_src="$(grep -c 'getEndDate' "$RFILE" 2>/dev/null)"
    unit_test="$(grep -c '回退 end_date' "$RTEST" 2>/dev/null)"
    ok=1
    [[ "$(rl_err_code "$HTTP_BODY")" == SUBMIT_WINDOW_EXCEEDED ]] && ok=0
    [[ "$pd" == "$(rl_date_offset 2)" && "$pd" != "$endd" ]] || ok=1
    [[ "$md" == "$(rl_date_offset -1)" ]] || ok=1
    [[ "${fallback_src:-0}" -ge 1 ]] || ok=1
    [[ "${unit_test:-0}" -ge 1 ]] || ok=1
    rl_ck S3-5 "计划日回退口径：planned_release_date 缺失按 end_date（数据面 NOT NULL 不可达 ⇒ 源码回退+单测+计划日锚定三证）" "$ok" \
        "plannedDate=${pd}（计划日 $(rl_date_offset 2) / end_date ${endd}）· mustSubmitBefore=$md · IS_NULLABLE=$notnull · 源码回退分支=${fallback_src:-0} 处 · 单测覆盖=${unit_test:-0} 处" \
        "R3：plannedDate(release) 必须先取 planned_release_date，为空才回退 end_date"
}

# =============================================================================
# S4 联调报告（R4）
# =============================================================================
check_s4() {
    rl_section "S4 联调报告（R4）"
    local ok d

    api_call POST "/api/req/deploy-orders/$S4_P4/submit" '{}'
    ok=1
    [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == INTEROP_REPORT_REQUIRED ]] && ok=0
    rl_ck S4-1 "interconnect=1 的生产发版单未带联调报告附件 → 409 INTEROP_REPORT_REQUIRED" "$ok" \
        "$(rl_detail) detail=$(rl_err_detail "$HTTP_BODY")" "R4：interconnect=true 的生产单必须带联调报告"

    api_call POST "/api/req/deploy-orders/$S4_P5/submit" '{}'
    d="$(rl_err_detail "$HTTP_BODY")"
    ok=1
    [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == INTEROP_REPORT_REQUIRED ]] && ok=0
    [[ "$(rl_pick "$d" '.attachmentId')" == "999999999" ]] || ok=1
    rl_ck S4-2 "interconnect=1 且带的附件 id 不存在 → 409 INTEROP_REPORT_REQUIRED（detail 指回该 id）" "$ok" \
        "$(rl_detail) detail=$d" "R4：附件必须真实存在且挂在本单上"

    # S4-3：上传真实 pdf → 固化到单据 → 联调层放行
    local pdf att
    pdf="$(mktemp "${TMPDIR:-/tmp}/releaseorder_interop.XXXXXX.pdf" 2>/dev/null)"
    if [[ -n "$pdf" ]]; then
        printf '%%PDF-1.4\n1 0 obj<</Type/Catalog>>endobj\ntrailer<</Root 1 0 R>>\n%%%%EOF\n' >"$pdf"
        rl_upload "/api/req/attachments?bizType=DEPLOY_ORDER&bizId=$S4_P6" "$pdf"
        att="$(rl_id_of "$HTTP_BODY")"
        rm -f "$pdf"
        if [[ -n "$att" ]]; then
            reg_att "$att"
            api_call PUT "/api/req/deploy-orders/$S4_P6" \
                "$(jq -cn --argjson a "$att" '{interopReportAttachmentId:$a}')"
            api_call POST "/api/req/deploy-orders/$S4_P6/submit" '{}'
            ok=1
            window_passed && ok=0
            [[ "$(rl_err_code "$HTTP_BODY")" == INTEROP_REPORT_REQUIRED ]] && ok=1
            rl_ck S4-3 "interconnect=1 且上传并固化真实附件 → 联调报告层放行" "$ok" \
                "$(rl_detail) attachmentId=$att" "R4：带真实附件后本层应放行（后续层失败不算本层）"
            api_call DELETE "/api/req/attachments/$att"
            [[ "${HTTP_CODE:-}" == 204 || "${HTTP_CODE:-}" == 200 ]] || rl_warn "附件 $att 删除返回 HTTP ${HTTP_CODE}"
        else
            rl_ck S4-3 "interconnect=1 且上传并固化真实附件 → 联调报告层放行" 1 \
                "$(rl_detail '上传附件')" "附件上传需 pdf/docx/xlsx/png/jpg/zip/csv/md 白名单内类型"
        fi
    else
        rl_ck S4-3 "interconnect=1 且上传并固化真实附件 → 联调报告层放行" 1 "mktemp 失败" "换可写临时目录"
    fi

    api_call POST "/api/req/deploy-orders/$S4_P7/submit" '{}'
    ok=1
    window_passed && ok=0
    [[ "$(rl_err_code "$HTTP_BODY")" == INTEROP_REPORT_REQUIRED ]] && ok=1
    rl_ck S4-4 "interconnect=0 时不要求联调报告（联调层不拦）" "$ok" \
        "$(rl_detail)" "R4：interconnect=false 时不得要求附件（不能改既有通过路径）"
}

# =============================================================================
# S5 自定义字段（R5）
# =============================================================================
check_s5() {
    rl_section "S5 自定义字段（R5）"
    local ok cft cfu

    api_call GET "/api/req/custom-fields/effective?bizType=DEPLOY_USER_TEST"
    local ut_ok=1
    rl_set_has "$HTTP_BODY" '.[] | .code' "test_scope" && ut_ok=0
    rl_set_has "$HTTP_BODY" '.[] | .code' "rollback_contact" && ut_ok=1
    local ut_body="$HTTP_BODY" ut_http="$HTTP_CODE"
    api_call GET "/api/req/custom-fields/effective?bizType=DEPLOY_PROD_RELEASE"
    local pr_ok=1
    rl_set_has "$HTTP_BODY" '.[] | .code' "rollback_contact" && pr_ok=0
    rl_set_has "$HTTP_BODY" '.[] | .code' "test_scope" && pr_ok=1
    ok=1
    [[ "$ut_ok" -eq 0 && "$pr_ok" -eq 0 ]] && ok=0
    rl_ck S5-1 "两个 bizType 的生效字段集各自正确（DEPLOY_USER_TEST / DEPLOY_PROD_RELEASE）" "$ok" \
        "DEPLOY_USER_TEST HTTP=$ut_http 含 test_scope=$((1 - ut_ok))（不应含 rollback_contact）· DEPLOY_PROD_RELEASE 含 rollback_contact=$((1 - pr_ok))（不应含 test_scope）" \
        "R5：DEPLOY_USER_TEST/DEPLOY_PROD_RELEASE 需进 CustomFieldRules 白名单，且各查各的"

    # S5-2：自建一个 DEPLOY_PROD_RELEASE 必填字段（不改演示字段 test_scope/rollback_contact）
    api_call POST /api/req/admin/custom-fields "$(jq -cn --arg code "${RL_TAG_LC}_cf_prod" \
        '{bizType:"DEPLOY_PROD_RELEASE", code:$code, name:"门禁必填字段", valueType:"TEXT",
          required:true, sortNo:90}')"
    cft="$(rl_id_of "$HTTP_BODY")"
    if [[ -z "$cft" ]]; then
        rl_ck S5-2 "DEPLOY_PROD_RELEASE 新增必填字段后提交 → 400 FIELD_REQUIRED（detail.fieldCode 指回该字段）" 1 \
            "$(rl_detail '建字段')" "自建必填字段失败：先修夹具（admin 权限 + 白名单）"
    else
        reg_cf "$cft"
        api_call POST "/api/req/deploy-orders/$S5_P8/submit" '{}'
        local d; d="$(rl_err_detail "$HTTP_BODY")"
        ok=1
        [[ "${HTTP_CODE:-}" == 400 && "$(rl_err_code "$HTTP_BODY")" == FIELD_REQUIRED ]] && ok=0
        [[ "$(rl_pick "$d" '.fieldCode')" == "${RL_TAG_LC}_cf_prod" ]] || ok=1
        rl_ck S5-2 "DEPLOY_PROD_RELEASE 新增必填字段后提交 → 400 FIELD_REQUIRED（detail.fieldCode 指回该字段）" "$ok" \
            "$(rl_detail) detail=$d" "R5：必填字段缺失应 400 FIELD_REQUIRED，detail 要能定位到字段"

        api_call PUT "/api/req/custom-fields/values?bizType=DEPLOY_PROD_RELEASE&bizId=$S5_P8" \
            "$(jq -cn --arg code "${RL_TAG_LC}_cf_prod" '{values:{($code):"张三"}}')"
        local fill_http="$HTTP_CODE"
        api_call POST "/api/req/deploy-orders/$S5_P8/submit" '{}'
        local s3_code; s3_code="$(rl_err_code "$HTTP_BODY")"
        ok=0
        [[ "$s3_code" == FIELD_REQUIRED ]] && ok=1
        rl_ck S5-3 "补齐该必填字段值后 → 不再 FIELD_REQUIRED" "$ok" \
            "填值 HTTP=$fill_http · 提交 code=${s3_code:-<空>}（R5 放行后由下一层两段式拒是预期推进）" \
            "R5：补齐必填后有值就走下一层（契约 §4 submit 顺序：自定义字段在两段式之前）"

        # S5-4：DEPLOY_USER_TEST 的必填字段不污染生产单
        api_call POST /api/req/admin/custom-fields "$(jq -cn --arg code "${RL_TAG_LC}_cf_ut" \
            '{bizType:"DEPLOY_USER_TEST", code:$code, name:"门禁必填字段（UT）", valueType:"TEXT",
              required:true, sortNo:91}')"
        cfu="$(rl_id_of "$HTTP_BODY")"
        api_call POST "/api/req/deploy-orders/$S5_P8/submit" '{}'
        local d2 s4_code; d2="$(rl_err_detail "$HTTP_BODY")"; s4_code="$(rl_err_code "$HTTP_BODY")"
        ok=0
        if [[ "$s4_code" == FIELD_REQUIRED && "$(rl_pick "$d2" '.fieldCode')" == "${RL_TAG_LC}_cf_ut" ]]; then
            ok=1
        fi
        rl_ck S5-4 "DEPLOY_USER_TEST 的必填字段不污染生产发版单（各查各的）" "$ok" \
            "提交 code=${s4_code:-<空>} detail=${d2}（DEPLOY_USER_TEST 字段 ${RL_TAG_LC}_cf_ut 不应拦 PROD 单）" \
            "R5：customFieldBizType(orderType) 决定查哪一组字段"
        [[ -n "$cfu" ]] && reg_cf "$cfu"

        # 复原：删掉自建字段（两个都删，避免污染后续运行）
        api_call DELETE "/api/req/admin/custom-fields/$cft"
        [[ -n "$cfu" ]] && api_call DELETE "/api/req/admin/custom-fields/$cfu"
        rl_as_admin
    fi
}

# =============================================================================
# S6 独立审批链（R6）
# =============================================================================
check_s6() {
    rl_section "S6 独立审批链（R6）"
    local ut_node ut_task ut_inst prod_node prod_task prod_inst ok

    S6_UT_TODO="$S6_UT_TODO"
    ut_node="${S6_UT_TODO%%|*}"
    ut_inst="${S6_UT_TODO##*|}"
    ok=1
    [[ -n "$ut_inst" && "$ut_node" == "QA 会签" ]] && ok=0
    rl_ck S6-1 "用户测试单提交后生成 REQ_USER_TEST 实例，首节点为 QA 会签" "$ok" \
        "todo=${S6_UT_TODO:-空}（期望 首节点=QA 会签 且有实例）" \
        "R6：REQ_USER_TEST 绑定槽首节点是 QA 会签，提单即生成实例"

    S6_PROD_TODO="$(todo_node tl1 "$S2_P0" REQ_PROD_RELEASE)"
    prod_node="${S6_PROD_TODO%%|*}"
    prod_inst="${S6_PROD_TODO##*|}"
    ok=1
    [[ -n "$prod_inst" && "$prod_node" == "PMO 会签" ]] && ok=0
    rl_ck S6-2 "生产发版单提交后生成 REQ_PROD_RELEASE 实例，首节点为 PMO 会签" "$ok" \
        "todo=${S6_PROD_TODO:-空}（期望 首节点=PMO 会签 且有实例）" \
        "R6：REQ_PROD_RELEASE 绑定槽首节点是 PMO 会签"

    rl_as_admin
    local def_ut def_prod bind_ut bind_prod
    def_ut="$(rl_sql "SELECT definition_id FROM wf_instance WHERE biz_type='REQ_USER_TEST' AND biz_id=$S2_UT ORDER BY id DESC LIMIT 1")"
    def_prod="$(rl_sql "SELECT definition_id FROM wf_instance WHERE biz_type='REQ_PROD_RELEASE' AND biz_id=$S2_P0 ORDER BY id DESC LIMIT 1")"
    api_call GET /api/req/admin/flow-bindings
    bind_ut="$(printf '%s' "$HTTP_BODY" | jq -r '[.[]? | select(.bizType=="REQ_USER_TEST") | .definitionId][0] // empty' 2>/dev/null)"
    bind_prod="$(printf '%s' "$HTTP_BODY" | jq -r '[.[]? | select(.bizType=="REQ_PROD_RELEASE") | .definitionId][0] // empty' 2>/dev/null)"
    ok=1
    [[ -n "$def_ut" && -n "$def_prod" && "$def_ut" != "$def_prod" ]] && ok=0
    [[ -n "$bind_ut" && "$def_ut" == "$bind_ut" ]] || ok=1
    [[ -n "$bind_prod" && "$def_prod" == "$bind_prod" ]] || ok=1
    rl_ck S6-3 "两条审批链各自独立（定义不同、实例不复用）" "$ok" \
        "UT 实例定义=${def_ut}（绑定槽 ${bind_ut}）· PROD 实例定义=${def_prod}（绑定槽 ${bind_prod}）· 实例 $ut_inst / $prod_inst" \
        "R6：USER_TEST→REQ_USER_TEST、PROD_RELEASE→REQ_PROD_RELEASE，不得复用同一条链"

    api_call GET /api/req/admin/flow-bindings
    local first_ut first_prod ok2
    first_ut="$(printf '%s' "$HTTP_BODY" | jq -r '[.[]? | select(.bizType=="REQ_USER_TEST") | .nodes[0].name][0] // empty' 2>/dev/null)"
    first_prod="$(printf '%s' "$HTTP_BODY" | jq -r '[.[]? | select(.bizType=="REQ_PROD_RELEASE") | .nodes[0].name][0] // empty' 2>/dev/null)"
    ok2=1
    [[ "$first_ut" == "QA 会签" && "$first_prod" == "PMO 会签" ]] && ok2=0
    rl_ck S6-4 "绑定槽可见两条新默认（REQ_USER_TEST 首节点 QA 会签、REQ_PROD_RELEASE 首节点 PMO 会签）" "$ok2" \
        "REQ_USER_TEST 首节点=${first_ut:-空} · REQ_PROD_RELEASE 首节点=${first_prod:-空}" \
        "R6：FlowChainSeedService.DEFAULTS 需 seed 两个新 bizType 的默认链与绑定槽"
}

# =============================================================================
# S7 回归与负向自检
# =============================================================================
check_s7() {
    rl_section "S7 回归与负向自检"

    # S7-1：老形态载荷（V29 起「不传 orderType + 不传 targetEnv」= legacy）→ orderType 为空，
    # 但 R1–R4 全部跳过，提交仍必须 200（老脚本/老夹具的载荷形态不能因为 r52 而失效）。
    local ok t
    api_call GET "/api/req/deploy-orders/$S7_L0"
    t="$(rl_pick "$HTTP_BODY" '.orderType')"
    ok=1
    [[ -z "$t" || "$t" == "null" ]] && ok=0
    api_call POST "/api/req/deploy-orders/$S7_L0/submit" '{}'
    local sub_http="$HTTP_CODE" sub_code
    sub_code="$(rl_err_code "$HTTP_BODY")"
    [[ "$sub_http" == 200 ]] || ok=1
    rl_ck S7-1 "老形态载荷（不传 orderType/targetEnv）建单 → 落 legacy（orderType 空）且提交仍 200" "$ok" \
        "orderType=${t:-空} · submit=HTTP $sub_http code=$sub_code" \
        "S7 回归：不传类型的旧载荷 = legacy，跳过 R1–R4，审批走 REQ_DEPLOY，不得被 r52 拦死"

    # S7-2：变异必红——把 S2 里已经通过的用户测试单改回 FAIL，
    # 同一判定（生产单必须命中 EXECUTED+PASS 的用户测试单）必须翻红。
    # 这不是 skip：真的把夹具从"绿"改成"红"，再要求断言跟着变红。
    local mutation_ok=1 before after
    before="$(rl_sql "SELECT CONCAT(status,'/',COALESCE(execution_result,'-')) FROM deploy_order WHERE id=$S2_UT")"
    set_user_test_state "$S2_UT" EXECUTED FAIL
    local new_prod
    new_prod="$(mk_order S7_prod_mutation "$REL_GREEN" PROD_RELEASE PROD)"
    if [[ -n "$new_prod" ]]; then
        api_call POST "/api/req/deploy-orders/$new_prod/submit" '{}'
        mutation_ok=1
        [[ "${HTTP_CODE:-}" == 409 && "$(rl_err_code "$HTTP_BODY")" == USER_TEST_REQUIRED ]] && mutation_ok=0
    fi
    local mutation_http="$HTTP_CODE" mutation_code
    mutation_code="$(rl_err_code "$HTTP_BODY")"
    set_user_test_state "$S2_UT" EXECUTED PASS
    after="$(rl_sql "SELECT CONCAT(status,'/',COALESCE(execution_result,'-')) FROM deploy_order WHERE id=$S2_UT")"
    rl_ck S7-2 "负向自检：把已通过的用户测试单改回 FAIL 后同一判定翻红（变异必红）" "$mutation_ok" \
        "变异前=$before 变异后=$after · 变异后提交=HTTP $mutation_http code=${mutation_code}（期望 409 USER_TEST_REQUIRED）" \
        "若变异后仍 200，说明 R2 判定没真正生效（门禁在自欺）"
}

# =============================================================================
# S8 清理
# =============================================================================
check_s8() {
    rl_section "S8 清理与演示数据"

    local ok=1
    [[ "$RL_RESIDUAL_BY_ID" == "0" ]] && ok=0
    rl_ck S8-1 "teardown 后按 id 口径残留 0" "$ok" \
        "by_id=${RL_RESIDUAL_BY_ID}（-1 表示 teardown 无法连库核验）" \
        "查 teardown_fixture 的删除顺序：子表(任务/快照/值/关联)→单据→需求→版本"

    local demo_ic demo_orders demo_rel_orders
    demo_ic="$(rl_sql_num "SELECT interconnect+0 FROM \`release\` WHERE code='DEMO-REL-1' LIMIT 1")"
    demo_orders="$(rl_sql_num "SELECT COUNT(*) FROM deploy_order WHERE tenant_id=1")"
    demo_rel_orders="$(rl_sql_num "SELECT COUNT(*) FROM deploy_order o JOIN \`release\` r
        ON r.id=o.release_id WHERE r.code='DEMO-REL-1'")"
    ok=1
    [[ "$RL_RESIDUAL_BY_TAG" == "0" ]] && ok=0
    [[ "$demo_ic" == "0" ]] || ok=1
    [[ "$demo_orders" == "$DEMO_ORDER_BASELINE" ]] || ok=1
    [[ "$demo_rel_orders" == "$DEMO_REL_ORDER_BASELINE" ]] || ok=1
    rl_ck S8-2 "teardown 后按 tag 口径残留 0，且演示数据未变（DEMO-REL-1 interconnect=0、发布单数不变）" "$ok" \
        "by_tag=$RL_RESIDUAL_BY_TAG · DEMO-REL-1 interconnect=${demo_ic}（基线 $DEMO_INTERCONNECT_BASELINE=0）· 租户发布单数 ${demo_orders}（基线 ${DEMO_ORDER_BASELINE}）· DEMO-REL-1 单数 ${demo_rel_orders}（基线 ${DEMO_REL_ORDER_BASELINE}）" \
        "夹具必须自建自删；不许借用演示版本，也不许 reset 整个租户"
}

# =============================================================================
# teardown：按 id 删 + 按 tag 兜底扫，双口径核验
# =============================================================================
teardown_fixture() {
    (( TEARDOWN_DONE )) && return 0
    TEARDOWN_DONE=1
    trap - EXIT INT TERM

    rl_section "teardown：清理夹具"
    if ! db_up; then
        RL_RESIDUAL_BY_ID=-1
        RL_RESIDUAL_BY_TAG=-1
        rl_warn "数据库不可达，残留未能核验（S8 将记 FAIL）"
        return 1
    fi

    local ords rels reqs cfs atts wvs
    ords="$(reg_ids order)"
    rels="$(reg_ids release)"
    reqs="$(reg_ids requirement)"
    cfs="$(reg_ids custom_field)"
    atts="$(reg_ids attachment)"
    wvs="$(reg_ids waiver)"

    # 审批：先任务/历史再实例（instance_id 是外键）
    rl_sql "DELETE FROM wf_task WHERE instance_id IN (SELECT id FROM wf_instance WHERE biz_id IN ($ords) OR biz_id IN ($reqs))" >/dev/null
    if rl_column_has wf_history instance_id; then
        rl_sql "DELETE FROM wf_history WHERE instance_id IN (SELECT id FROM wf_instance WHERE biz_id IN ($ords) OR biz_id IN ($reqs))" >/dev/null
    fi
    rl_sql "DELETE FROM wf_instance WHERE biz_id IN ($ords) OR biz_id IN ($reqs)" >/dev/null
    # 质量门：豁免 → 规则 → 快照 → 门
    rl_sql "DELETE FROM quality_gate_waiver WHERE id IN ($wvs) OR release_id IN ($rels)" >/dev/null
    rl_sql "DELETE FROM quality_gate_rule WHERE gate_id IN (SELECT id FROM quality_gate WHERE release_id IN ($rels))" >/dev/null
    rl_sql "DELETE FROM quality_gate_snapshot WHERE release_id IN ($rels) OR deploy_order_id IN ($ords)" >/dev/null
    rl_sql "DELETE FROM quality_gate WHERE release_id IN ($rels)" >/dev/null
    # 单据的子表
    rl_sql "DELETE FROM deploy_flow_snapshot WHERE deploy_order_id IN ($ords)" >/dev/null
    rl_sql "DELETE FROM deploy_order_requirement WHERE deploy_order_id IN ($ords)" >/dev/null
    rl_sql "DELETE FROM custom_field_value WHERE biz_id IN ($ords) OR biz_id IN ($reqs)" >/dev/null
    rl_sql "DELETE FROM custom_field_def WHERE id IN ($cfs)" >/dev/null
    rl_sql "DELETE FROM attachment WHERE id IN ($atts) OR (biz_type='DEPLOY_ORDER' AND biz_id IN ($ords))" >/dev/null
    rl_sql "DELETE FROM deploy_order WHERE id IN ($ords)" >/dev/null
    # 需求链与版本
    rl_sql "DELETE FROM release_requirement WHERE release_id IN ($rels) OR requirement_id IN ($reqs)" >/dev/null
    rl_sql "DELETE FROM requirement WHERE id IN ($reqs)" >/dev/null
    rl_sql "DELETE FROM \`release\` WHERE id IN ($rels)" >/dev/null

    # 按 tag 兜底扫（id 口径漏登记时的第二道）
    rl_sql "DELETE FROM deploy_order WHERE tenant_id=1 AND artifact_version LIKE '${RL_TAG}%'" >/dev/null
    rl_sql "DELETE FROM quality_gate_waiver WHERE reason LIKE '%${RL_TAG}%'" >/dev/null
    rl_sql "DELETE FROM custom_field_def WHERE tenant_id=1 AND (code LIKE '${RL_TAG_LC}%' OR code LIKE '${RL_TAG}%')" >/dev/null
    rl_sql "DELETE FROM requirement WHERE tenant_id=1 AND title LIKE '%${RL_TAG}%'" >/dev/null
    rl_sql "DELETE FROM quality_gate_snapshot WHERE release_id IN
        (SELECT id FROM \`release\` WHERE tenant_id=1 AND (code LIKE '${RL_TAG}%' OR name LIKE '${RL_TAG}%'))" >/dev/null
    rl_sql "DELETE FROM quality_gate WHERE release_id IN
        (SELECT id FROM \`release\` WHERE tenant_id=1 AND (code LIKE '${RL_TAG}%' OR name LIKE '${RL_TAG}%'))" >/dev/null
    rl_sql "DELETE FROM \`release\` WHERE tenant_id=1 AND (code LIKE '${RL_TAG}%' OR name LIKE '${RL_TAG}%')" >/dev/null

    RL_RESIDUAL_BY_ID=$(( \
        $(rl_sql_num "SELECT COUNT(*) FROM deploy_order WHERE id IN ($ords)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM quality_gate_waiver WHERE id IN ($wvs)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM quality_gate WHERE release_id IN ($rels)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM quality_gate_snapshot WHERE release_id IN ($rels)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM custom_field_def WHERE id IN ($cfs)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM custom_field_value WHERE biz_id IN ($ords)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM attachment WHERE id IN ($atts)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM requirement WHERE id IN ($reqs)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM wf_instance WHERE biz_id IN ($ords) OR biz_id IN ($reqs)") + \
        $(rl_sql_num "SELECT COUNT(*) FROM \`release\` WHERE id IN ($rels)") ))

    RL_RESIDUAL_BY_TAG=$(( \
        $(rl_sql_num "SELECT COUNT(*) FROM \`release\` WHERE name LIKE '${RL_TAG}%' OR code LIKE '${RL_TAG}%'") + \
        $(rl_sql_num "SELECT COUNT(*) FROM deploy_order WHERE artifact_version LIKE '${RL_TAG}%'") + \
        $(rl_sql_num "SELECT COUNT(*) FROM requirement WHERE title LIKE '%${RL_TAG}%'") + \
        $(rl_sql_num "SELECT COUNT(*) FROM custom_field_def WHERE (code LIKE '${RL_TAG_LC}%' OR code LIKE '${RL_TAG}%')") + \
        $(rl_sql_num "SELECT COUNT(*) FROM attachment WHERE file_name LIKE '%${RL_TAG}%'") + \
        $(rl_sql_num "SELECT COUNT(*) FROM quality_gate_waiver WHERE reason LIKE '%${RL_TAG}%'") ))

    rl_info "RELEASE_ORDER_TEARDOWN by_id=${RL_RESIDUAL_BY_ID} by_tag=${RL_RESIDUAL_BY_TAG} tag=${RL_TAG}"
    if [[ -n "$RL_REG_FILE" && -f "$RL_REG_FILE" ]]; then rm -f "$RL_REG_FILE"; fi
    return 0
}

on_exit() {
    local rc=$?
    teardown_fixture
    exit "$rc"
}

# =============================================================================
# 主流程
# =============================================================================
run_gate() {
    rl_section "前置检查"
    # 登记表必须在任何夹具之前建好：teardown 靠它按 id 删
    RL_REG_FILE="$(mktemp -t releaseorder_reg 2>/dev/null)"
    RL_LAST_FILE="${RL_REG_FILE:+${RL_REG_FILE}.last}"
    if [[ -z "$RL_REG_FILE" || ! -w "$RL_REG_FILE" ]]; then
        RL_REG_FILE="${TMPDIR:-/tmp}/releaseorder_reg.$$"
        : >"$RL_REG_FILE" 2>/dev/null || RL_REG_FILE=""
        rl_warn "临时登记表不可写，teardown 只能按 tag 兜底（S8-1 将记 FAIL）"
    fi
    db_up || rl_abort "数据库不可用（PLATFORM_DB_HOST=${PLATFORM_DB_HOST:-?} PLATFORM_DB_NAME=${PLATFORM_DB_NAME:-?}）；先 make platform-up"
    rl_as_admin || rl_abort "admin 登录失败（t1/admin，口令 Admin@12345）"
    [[ "${API_TENANT:-}" == "1" ]] || rl_warn "登录租户 id=${API_TENANT:-?}（门禁按 t1/租户 1 口径）"
    rl_wait_ready "req-service 健康检查" 60 rl_backend_ready || rl_abort \
        "req-service /internal/health 未就绪（db/flyway 检查未过）；先 make platform-up 并等 flyway 应用完"
    trap on_exit EXIT INT TERM

    local fwv
    fwv="$(rl_sql "SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1")"
    [[ -n "$fwv" ]] || rl_abort "读不到 flyway 版本（flyway_schema_history 为空？）"
    (( fwv >= 28 )) || rl_abort "flyway=${fwv} < 28：r52 的 V28 迁移未应用"

    local col
    for col in order_type user_test_order_id interop_report_attachment_id; do
        rl_column_has deploy_order "$col" || rl_abort "deploy_order.$col 不存在：V28 未应用"
    done
    rl_column_has release interconnect || rl_abort "release.interconnect 不存在：V28 未应用"
    rl_note "flyway=${fwv} · V28 列齐备（deploy_order.order_type/user_test_order_id/interop_report_attachment_id、release.interconnect）"

    build_fixtures

    check_s1
    check_s2
    check_s3
    check_s4
    check_s5
    check_s6
    check_s7

    teardown_fixture
    check_s8
}

if [[ "$MODE" == "static" ]]; then
    if run_static; then exit 0; else exit 1; fi
elif [[ "$MODE" == "dry" ]]; then
    rl_dry_run
    exit 0
fi

run_gate
if rl_summary; then
    exit 0
fi
exit 1

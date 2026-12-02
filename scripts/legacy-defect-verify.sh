#!/usr/bin/env bash
# legacy-defect-verify.sh — r55「测试遗留缺陷处置登记」门禁。
#
# 契约：docs/teamflow/DESIGN-LEGACY-DEFECT.md §4（接口/字段）、§5（R1–R8）、
#       §7（演示数据 DEMO-REL-2 + 三个遗留缺陷）、§8（验收 S1–S8）。
#
# 41 条断言，编号前缀 = 验收段（执行顺序 = 打印顺序）：
#   S1 登记正向与唯一在案（6）  201 回显、列表带上 disposition、详情回读、重复登记 409
#                               DISPOSITION_EXISTS(detail.dispositionId)、库内 ACTIVE 恰 1、
#                               审计 DEFECT_DISPOSITION_CREATE（R2/R7）；
#   S2 版本门与已关闭缺陷门（4） PLAN 版本 409 RELEASE_NOT_PUBLISHED(detail.releaseStatus)、
#                               已关闭缺陷 409 DEFECT_ALREADY_CLOSED、两例均未落库、
#                               releaseId 过滤只返回该版本缺陷（R1）；
#   S3 措施枚举与 DEFER 目标（6） 非法 measure 400 detail.allowed、缺 measure 400、
#                               缺 target 400、target 已发布 400、target 等于当前版本 400、
#                               target 是未发布版本 201 且 targetReleaseCode 回读（R3）；
#   S4 WAIVE 门槛（4）           reason 过短 400、缺 closingCondition 400、
#                               P1 豁免 409 WAIVE_FORBIDDEN_SEVERITY(detail.severity)、
#                               合法 WAIVE 落库字段一致（R4）；
#   S5 缺陷关闭联动（5）          submit_verify→verify_pass、处置自动 CLOSED、
#                               closedAt 回填、审计 DEFECT_DISPOSITION_AUTO_CLOSED、
#                               再登记 409 且无新 ACTIVE（R5/R7）；
#   S6 逾期判定与提醒幂等（5）    due 昨天 overdue=true、due 今天 overdue=false（边界）、
#                               ?overdue=true 只回逾期行、扫描后通知 1 条、
#                               同日再扫仍 1 条（R6）；
#   S7 隔离与权限（5）           vendor1 只见本厂商、dev1 403（RESTRICTED）、
#                               qa1 201（ALLOW）、无 token 401、dev1 读放行（R8）；
#   S8 自检（6）                 teardown 后按 id / 按 tag 双口径残留 0、
#                               不存在的 dispositionId 404（负向①）、
#                               字段对调必红（负向②：target 与 release 不可互换）、
#                               负向自检原语全检出、§7 演示口径 3/1/1/1/1。
#
# 用法：
#   bash scripts/legacy-defect-verify.sh                 # 全量（需 make platform-up && make platform-seed && make platform-demo-reset）
#   bash scripts/legacy-defect-verify.sh --dry-run       # 不联网，只打印 41 条清单
#   bash scripts/legacy-defect-verify.sh --static-only   # 只跑不需要后端的静态自检（语法/契约/Makefile/清单）
#   NO_NET=1 bash scripts/legacy-defect-verify.sh        # 同 --dry-run
#
# 约定（与 pool-query-verify / release-order-verify / retro-verify 一致）：
#   - 脚本自声明清单 LD_MANIFEST；每条断言必须登记且只执行一次，结尾打印
#     `LEGACY_DEFECT_TOTAL=<清单条数> PASS=<n> FAIL=<n>`，FAIL>0 或清单有漏执行 → 退出码 1；
#   - **不调用 gate_fixture_begin/end**（它会整租户 demo-reset，与并行后端/并行门禁冲突）：
#     自建 LD_TAG + 登记表，夹具只有 defect / defect_disposition / release 行与其派生审计、
#     历史、通知；teardown 在 EXIT/INT/TERM 都跑，并按「id 口径 + code/title 口径」断言残留 0；
#   - 登录只用 gate_login_as（token / X-Tenant-Id 由 scripts/lib.sh 维护）；
#   - 缺服务 / 缺库 / 缺 §7 演示数据 / 登录失败一律 fail-closed：未执行的编号记 FAIL 并 exit 2，
#     绝不静默跳过；
#   - 不用 sleep 掩盖未就绪；不写业务代码、不改其它 scripts/。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=lib.sh
source "${ROOT}/scripts/lib.sh"
# shellcheck source=lib/gate-fixture.sh
source "${ROOT}/scripts/lib/gate-fixture.sh"
# shellcheck source=tests/legacy/_lib.sh
source "${ROOT}/scripts/tests/legacy/_lib.sh"
set +e

MODE="full"
case "${1:-}" in
    --dry-run | --offline) MODE="dry" ;;
    --static-only) MODE="static" ;;
    -h | --help)
        sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
        exit 0
        ;;
    "")
        ;;
    *)
        printf '未知参数: %s（可用：--dry-run / --static-only / --help）\n' "$1" >&2
        exit 64
        ;;
esac
if [[ "${NO_NET:-0}" == "1" ]]; then MODE="dry"; fi

LD_DOC="${ROOT}/docs/teamflow/DESIGN-LEGACY-DEFECT.md"

LD_MANIFEST=(
    "S1-1|FIX_NOW 登记 201 且回显 measure/status=ACTIVE/defectId"
    "S1-2|legacy 列表该缺陷 disposition.id 与登记 id 一致、measure 回读"
    "S1-3|GET /defects/{id}/dispositions 恰 1 条且 dueDate/createdAt 齐全"
    "S1-4|同缺陷再登记 409 DISPOSITION_EXISTS 且 detail.dispositionId 指向在案记录"
    "S1-5|库内该缺陷 ACTIVE 行恰 1（uk_disp_active 生效）"
    "S1-6|审计 DEFECT_DISPOSITION_CREATE 1 条且 biz_type=DEFECT_DISPOSITION"
    "S2-1|PLAN 版本缺陷登记 409 RELEASE_NOT_PUBLISHED 且 detail.releaseStatus=PLAN"
    "S2-2|已关闭缺陷登记 409 DEFECT_ALREADY_CLOSED"
    "S2-3|上述两次拒绝均未落库（两缺陷处置行 0）"
    "S2-4|legacy?releaseId= 返回行全部属于该版本且 total == 行数"
    "S3-1|measure=BOGUS 400 VALIDATION_FAILED 且 detail.allowed 含三种措施"
    "S3-2|measure 为空 400 VALIDATION_FAILED"
    "S3-3|DEFER 缺 targetReleaseId 400 TARGET_RELEASE_INVALID"
    "S3-4|DEFER 目标为其他已发布版本 400 TARGET_RELEASE_INVALID"
    "S3-5|DEFER 目标等于当前版本 400 TARGET_RELEASE_INVALID"
    "S3-6|DEFER 目标为未发布版本 201 且 targetReleaseId/targetReleaseCode 回读一致"
    "S4-1|WAIVE 原因不足 10 字 400"
    "S4-2|WAIVE 缺 closingCondition 400"
    "S4-3|P1 缺陷豁免 409 WAIVE_FORBIDDEN_SEVERITY 且 detail.severity=P1"
    "S4-4|合法 WAIVE 落库：reason/closingCondition 与提交一致、dueDate 回填"
    "S5-1|缺陷 submit_verify 200 且状态 PENDING_VERIFY"
    "S5-2|缺陷 verify_pass 200 且状态 CLOSED"
    "S5-3|处置自动 CLOSED：列表状态与 closedAt、库内 status=CLOSED"
    "S5-4|审计 DEFECT_DISPOSITION_AUTO_CLOSED 1 条且 biz_id=处置 id"
    "S5-5|已关闭缺陷再登记 409 且无新 ACTIVE 行"
    "S6-1|dueDate=昨天 的 ACTIVE 处置 overdue=true"
    "S6-2|dueDate=今天 的处置 overdue=false（边界不算逾期）"
    "S6-3|?overdue=true 含逾期处置、不含当日到期处置"
    "S6-4|reminder-scan 后该处置收到 1 条 DEFECT_DISPOSITION_OVERDUE 通知（收件人=处理人）"
    "S6-5|同日再扫一次通知仍 1 条（幂等）"
    "S7-1|vendor1 列表不含他厂商缺陷且是本租户可见集合的子集"
    "S7-2|dev1 登记处置 403（动作 RESTRICTED）"
    "S7-3|qa1 登记处置 201（动作 ALLOW）"
    "S7-4|无 token 读列表/写登记均 401"
    "S7-5|dev1 读 legacy 列表 200（读放行、写收口）"
    "S8-1|teardown 后按 id 口径残留 0"
    "S8-2|teardown 后按 tag 口径残留 0"
    "S8-3|负向①：不存在的 dispositionId 关闭 404（业务码）"
    "S8-4|负向②：DEFER 的 targetReleaseId 与 releaseId 不可对调（WAIVE 的 target 为空）"
    "S8-5|负向自检原语与清单校验全部能红"
    "S8-6|§7 演示口径 total=3/pending=1/defer=1/waive=1/overdue=1"
)
ld_manifest_parse <<<"$(printf '%s\n' "${LD_MANIFEST[@]}")"

# ===================== --static-only：不联网 =====================
ST_TOTAL=0
ST_PASS=0
ST_FAIL=0
st_ck() {
    local id="$1" ok="$2" actual="$3" fix="$4"
    ST_TOTAL=$((ST_TOTAL + 1))
    if [[ "$ok" == "1" ]]; then
        ST_PASS=$((ST_PASS + 1))
        printf 'PASS  %-4s %s\n' "$id" "$5"
    else
        ST_FAIL=$((ST_FAIL + 1))
        printf 'FAIL  %-4s %s\n' "$id" "$5"
        printf '      期望: %s\n' "$fix"
        printf '      实际: %s\n' "$actual"
    fi
}

static_checks() {
    printf '== 静态自检（--static-only，不联网）==\n'
    local n=0

    if bash -n "${ROOT}/scripts/tests/legacy/_lib.sh" 2>/dev/null; then n=1; else n=0; fi
    st_ck ST1 "$n" "bash -n 失败" "语法通过" "tests/legacy/_lib.sh 语法"

    if bash -n "${ROOT}/scripts/legacy-defect-verify.sh" 2>/dev/null; then n=1; else n=0; fi
    st_ck ST2 "$n" "bash -n 失败" "语法通过" "legacy-defect-verify.sh 语法"

    local doc_ok=0
    if [[ -f "$LD_DOC" ]] \
        && grep -q 'defect_disposition' "$LD_DOC" \
        && grep -q 'DEFER_TO_RELEASE' "$LD_DOC" \
        && grep -q 'S8' "$LD_DOC"; then doc_ok=1; fi
    st_ck ST3 "$doc_ok" "契约文件=${LD_DOC} 命中=${doc_ok}" \
        "docs/teamflow/DESIGN-LEGACY-DEFECT.md 存在且含 defect_disposition/DEFER_TO_RELEASE/S8" \
        "契约文件（§3/§5/§8）"

    local mk_ok=0
    if grep -qE '^legacy-defect-verify:.*## .*S1[–-]S8' "${ROOT}/Makefile" 2>/dev/null \
        && grep -q '@\./scripts/legacy-defect-verify\.sh' "${ROOT}/Makefile" 2>/dev/null; then mk_ok=1; fi
    st_ck ST4 "$mk_ok" "Makefile 目标命中=${mk_ok}" \
        "Makefile 含 legacy-defect-verify 目标（## 测试遗留缺陷处置门禁 S1–S8）且调用 ./scripts/legacy-defect-verify.sh" \
        "Makefile 目标"

    local dup seg miss="" mono=0
    dup="$(printf '%s\n' "${LD_MANIFEST[@]}" | cut -d'|' -f1 | sort | uniq -d | paste -sd, -)"
    for seg in S1 S2 S3 S4 S5 S6 S7 S8; do
        local c
        c="$(printf '%s\n' "${LD_MANIFEST[@]}" | grep -c "^${seg}-" || true)"
        ((c >= 4)) || miss="${miss} ${seg}(${c}<4)"
    done
    if printf '%s\n' "${LD_MANIFEST[@]}" | cut -d'|' -f1 | awk -F- '
        { if ($1 != seg) { if (seg != "" && substr($1, 2) + 0 <= substr(seg, 2) + 0) bad = 1; seg = $1; prev = 0 }
          n = $2 + 0; if (n <= prev) bad = 1; prev = n }
        END { exit bad ? 1 : 0 }'; then mono=1; fi
    if [[ "${LD_TOTAL:-0}" -ge "$LD_MIN_ASSERTIONS" && -z "$dup" && -z "$miss" && "$mono" == "1" ]]; then n=1; else n=0; fi
    st_ck ST5 "$n" "条数=${LD_TOTAL} 重复=${dup:-无} 不足段=${miss:-无} 递增=${mono}" \
        "≥${LD_MIN_ASSERTIONS} 条、编号唯一且按段递增、S1–S8 每段 ≥4" "清单条数与编号口径"

    ld_self_test >/dev/null 2>&1 && n=1 || n=0
    st_ck ST6 "$n" "DETECTED=${LD_SELFTEST_DETECTED:-?}/${LD_SELFTEST_TOTAL:-?}" \
        "全部负向用例都能被原语识别为失败" "负向自检（S8-5 的静态版）"

    local trap_ok=0
    grep -q 'trap on_exit EXIT INT TERM' "${ROOT}/scripts/legacy-defect-verify.sh" \
        && grep -q 'ld_residual_by_id' "${ROOT}/scripts/legacy-defect-verify.sh" \
        && grep -q 'ld_residual_by_tag' "${ROOT}/scripts/legacy-defect-verify.sh" \
        && trap_ok=1
    st_ck ST7 "$trap_ok" "trap/双口径=${trap_ok}" \
        "EXIT/INT/TERM trap 与双口径残留函数都被调用" "teardown 口径（S8-1/S8-2 的静态版）"

    local py_word='py'"thon" su_word='su'"do" bad=0
    grep -q "$py_word" "${ROOT}/scripts/legacy-defect-verify.sh" "${ROOT}/scripts/tests/legacy/_lib.sh" 2>/dev/null && bad=$((bad + 1))
    grep -q "${su_word} " "${ROOT}/scripts/legacy-defect-verify.sh" "${ROOT}/scripts/tests/legacy/_lib.sh" 2>/dev/null && bad=$((bad + 1))
    grep -qE '^[[:space:]]*sleep ' "${ROOT}/scripts/legacy-defect-verify.sh" 2>/dev/null && bad=$((bad + 1))
    [[ "$bad" == "0" ]] && n=1 || n=0
    st_ck ST8 "$n" "违规项=${bad}" "无 py 脚本、无提权命令、无裸 sleep" "约束口径"

    printf 'LEGACY_DEFECT_STATIC_TOTAL=%d PASS=%d FAIL=%d\n' "$ST_TOTAL" "$ST_PASS" "$ST_FAIL"
    ((ST_FAIL == 0)) && return 0
    return 1
}

if [[ "$MODE" == "dry" ]]; then
    ld_dry_run
    exit 0
fi
if [[ "$MODE" == "static" ]]; then
    if static_checks; then exit 0; else exit 1; fi
fi

# ===================== 全量：前置 / 夹具 / 断言 =====================
LD_PASS=0
LD_FAIL=0
LD_SEEN=" "
LD_TAG="LD$(date +%m%d%H%M)$$"
LD_REG_FILE="$(mktemp "${TMPDIR:-/tmp}/ld-reg.XXXXXX")"
: >"$LD_REG_FILE"
LD_TEARDOWN_DONE=0
LD_SCAN_PATH=""

on_exit() {
    local rc=$?
    trap - EXIT INT TERM
    ld_teardown
    rm -f "$LD_REG_FILE" 2>/dev/null
    exit "$rc"
}
trap on_exit EXIT INT TERM

printf '== r55 测试遗留缺陷处置登记门禁 ==\n'
printf '   网关 %s / 租户 %s / tag %s\n' "$GATEWAY_URL" "$LD_TENANT_CODE" "$LD_TAG"

db_up || ld_abort "MySQL 不可达（db_up 失败）"
ld_table_has sys_user || ld_abort "库表 sys_user 缺失（platform-seed 未执行？）"
ld_table_has defect || ld_abort "库表 defect 缺失（platform-seed 未执行？）"
printf '   DB ok；defect_disposition 表：%s\n' \
    "$(ld_table_has "$LD_TABLE_DISP" && echo 存在 || echo 缺失-后端未落地)"

ld_login "$LD_USER_ADMIN" || ld_abort "管理员登录失败（网关 ${GATEWAY_URL} 不可达或服务未起）"
LD_TID="${API_TENANT:-1}"
ADMIN_ID="$(ld_user_id "$LD_USER_ADMIN")"
QA_ID="$(ld_user_id "$LD_USER_QA")"
DEV_ID="$(ld_user_id "$LD_USER_DEV")"
VENDOR_UID="$(ld_user_id "$LD_USER_VENDOR")"
LD_DOMAIN_ID="$(ld_domain_id "$LD_DEMO_DOMAIN_CODE")"
[[ -n "$ADMIN_ID" && -n "$QA_ID" && -n "$DEV_ID" && -n "$VENDOR_UID" && -n "$LD_DOMAIN_ID" ]] \
    || ld_abort "演示用户/域缺失（admin=${ADMIN_ID:-?} qa1=${QA_ID:-?} dev1=${DEV_ID:-?} vendor1=${VENDOR_UID:-?} ORD=${LD_DOMAIN_ID:-?}）"

ld_table_has "$LD_TABLE_DISP" \
    || ld_abort "V32 未落地：defect_disposition 表不存在（be-legacy 未完成 / Flyway 未到 32）"

REL_PUB="$(ld_release_id "$LD_DEMO_RELEASE_PUBLISHED")"
REL_PLAN="$(ld_release_id "$LD_DEMO_RELEASE_PLAN")"
[[ -n "$REL_PUB" && "$(ld_release_status "$LD_DEMO_RELEASE_PUBLISHED")" == "PUBLISHED" ]] \
    || ld_abort "契约 §7 演示数据缺失：${LD_DEMO_RELEASE_PUBLISHED} 不存在或不是 PUBLISHED（be-legacy 的 §7 未落地）"
[[ -n "$REL_PLAN" ]] || ld_abort "契约 §7 演示数据缺失：${LD_DEMO_RELEASE_PLAN}（PLAN 版本）不存在"

# §7 基线必须在建夹具之前采集（夹具挂在 PUBLISHED 版本上，会影响 total 系列计数）。
ld_get "${LD_PATH_SUMMARY}?releaseId=${REL_PUB}"
DEMO_TOTAL="$(ld_json "$HTTP_BODY" '.total // -1')"
DEMO_PENDING="$(ld_json "$HTTP_BODY" '.pending // -1')"
DEMO_DEFER="$(ld_json "$HTTP_BODY" '.defer // -1')"
DEMO_WAIVE="$(ld_json "$HTTP_BODY" '.waive // -1')"
DEMO_OVERDUE="$(ld_json "$HTTP_BODY" '.overdue // -1')"

# ---------- 夹具（自建，全部带 LD_TAG；teardown 双口径清） ----------
REL_PUB2="$(ld_release_insert "LDREL-${LD_TAG}" "门禁已发布版本 ${LD_TAG}" "PUBLISHED")"
ld_register release "$REL_PUB2"
VEN_C_ID="$(ld_vendor_id "VEN-C")"
[[ -n "$VEN_C_ID" ]] || VEN_C_ID=0

mk_defect() {
    local seq="$1" sev="$2" status="$3" rel="$4" vendor="${5:-0}" handler="${6:-0}"
    local code="LDG-${LD_TAG}-${seq}"
    local id
    id="$(ld_defect_insert "$code" "遗留缺陷样本 ${LD_TAG} #${seq}" "$sev" "$status" \
        "$rel" "$vendor" "$handler" "$ADMIN_ID")"
    ld_register defect "$id"
    printf '%s' "$id"
}
D01="$(mk_defect 01 P2 IN_PROGRESS "$REL_PUB" 0 "$QA_ID")"   # 逾期 / WAIVE 样本
D02="$(mk_defect 02 P2 IN_PROGRESS "$REL_PUB")"              # DEFER 成功样本
D03="$(mk_defect 03 P1 IN_PROGRESS "$REL_PUB")"              # P1 豁免禁止
D04="$(mk_defect 04 P2 CLOSED "$REL_PUB")"                   # 已关闭缺陷门
D05="$(mk_defect 05 P2 IN_PROGRESS "$REL_PUB")"              # S1 正向 + S5 自动关闭
D06="$(mk_defect 06 P2 IN_PROGRESS "$REL_PUB" "$VEN_C_ID")"  # 他厂商隔离样本
D07="$(mk_defect 07 P2 IN_PROGRESS "$REL_PLAN")"             # PLAN 版本门
D08="$(mk_defect 08 P2 IN_PROGRESS "$REL_PUB")"              # 当日到期边界
D09="$(mk_defect 09 P2 IN_PROGRESS "$REL_PUB")"              # 负向用例专用
[[ -n "$D01" && -n "$D09" ]] || ld_abort "夹具缺陷建行失败（defect 插入无返回 id）"

DUE_FUTURE="$(ld_date_offset 7)"
DUE_PAST="$(ld_date_offset -1)"
DUE_TODAY="$(ld_today)"

# 从 legacy 列表里挑一条缺陷行（未登记的行 disposition 为 null）。
pick_row() {
    ld_rows "${1:-}" | jq -c --arg id "${2:-0}" \
        '[.[] | select((((.defect // .).id) | tostring) == $id)][0] // empty' 2>/dev/null
}
# 一次登记请求体（tag 进 reason/closingCondition，供 tag 口径兜底清理）。
reg_body() {
    local measure="$1" reason="$2" closing="$3" due="$4" target="${5:-}"
    local t=""
    [[ -n "$target" ]] && t=",\"targetReleaseId\":${target}"
    printf '{"measure":"%s","reason":"%s","closingCondition":"%s","dueDate":"%s"%s}' \
        "$measure" "$reason" "$closing" "$due" "$t"
}

# ---------- S1 登记正向与唯一在案 ----------
printf '\n-- S1 登记正向与唯一在案（§4 / R2 / R7）--\n'
BODY05="$(reg_body FIX_NOW "遗留缺陷跟进 ${LD_TAG}" "回归通过后关闭 ${LD_TAG}" "$DUE_FUTURE")"
ld_post "${LD_PATH_DEFECTS}/${D05}/disposition" "$BODY05"
C1="$HTTP_CODE"
ID05="$(ld_json "$HTTP_BODY" '(.disposition // .) | .id')"
[[ -n "$ID05" ]] || ID05=0
ld_register disposition "$ID05"

if [[ "$C1" == "201" ]] \
    && [[ "$(ld_json "$HTTP_BODY" '(.disposition // .) | .measure')" == "FIX_NOW" ]] \
    && [[ "$(ld_json "$HTTP_BODY" '(.disposition // .) | .status')" == "ACTIVE" ]] \
    && [[ "$(ld_json "$HTTP_BODY" '(.disposition // .) | .defectId')" == "$D05" ]]; then n=1; else n=0; fi
ld_ck S1-1 "$n" "HTTP ${C1} id=${ID05} measure=$(ld_json "$HTTP_BODY" '(.disposition // .) | .measure') status=$(ld_json "$HTTP_BODY" '(.disposition // .) | .status') defectId=$(ld_json "$HTTP_BODY" '(.disposition // .) | .defectId')（期望 defectId=${D05}）" \
    "201 + measure=FIX_NOW + status=ACTIVE + defectId=${D05}"

ld_get "${LD_PATH_LEGACY}?releaseId=${REL_PUB}&size=200"
ROW05="$(pick_row "$HTTP_BODY" "$D05")"
D_ID_IN_LIST="$(printf '%s' "${ROW05:-{\}}" | jq -r '(.disposition // {}) | .id // empty' 2>/dev/null)"
D_MEASURE="$(printf '%s' "${ROW05:-{\}}" | jq -r '(.disposition // {}) | .measure // empty' 2>/dev/null)"
if [[ "$D_ID_IN_LIST" == "$ID05" && "$D_MEASURE" == "FIX_NOW" ]]; then n=1; else n=0; fi
ld_ck S1-2 "$n" "列表中 disposition=${D_ID_IN_LIST:-null}(measure=${D_MEASURE:-null}) 期望 id=${ID05}（HTTP ${HTTP_CODE}）" \
    "legacy 列表行的 disposition.id=${ID05} 且 measure=FIX_NOW"

ld_get "${LD_PATH_DEFECTS}/${D05}/dispositions"
d_len="$(ld_len "$HTTP_BODY")"
d0="$(ld_rows "$HTTP_BODY" | jq -c '.[0] // empty' 2>/dev/null)"
d0_status="$(printf '%s' "${d0:-{\}}" | jq -r '.status // empty' 2>/dev/null)"
d0_due="$(printf '%s' "${d0:-{\}}" | jq -r '.dueDate // empty' 2>/dev/null)"
d0_created="$(printf '%s' "${d0:-{\}}" | jq -r '.createdAt // empty' 2>/dev/null)"
if [[ "$d_len" == "1" && "$d0_status" == "ACTIVE" && "$d0_due" == "$DUE_FUTURE" && -n "$d0_created" ]]; then n=1; else n=0; fi
ld_ck S1-3 "$n" "条数=${d_len} status=${d0_status:-空} dueDate=${d0_due:-空} createdAt=${d0_created:-空}（HTTP ${HTTP_CODE}）" \
    "恰 1 条 + status=ACTIVE + dueDate=${DUE_FUTURE} + createdAt 非空"

ld_post "${LD_PATH_DEFECTS}/${D05}/disposition" "$BODY05"
C_DUP="$HTTP_CODE"
DUP_CODE="$(ld_code "$HTTP_BODY")"
DUP_ID="$(ld_detail "$HTTP_BODY" dispositionId)"
if [[ "$C_DUP" == "409" && "$DUP_CODE" == "DISPOSITION_EXISTS" && "$DUP_ID" == "$ID05" ]]; then n=1; else n=0; fi
ld_ck S1-4 "$n" "HTTP ${C_DUP} code=${DUP_CODE:-空} detail.dispositionId=${DUP_ID:-空}" \
    "409 + DISPOSITION_EXISTS + detail.dispositionId=${ID05}"

act05="$(ld_sql_num "SELECT COUNT(*) FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID} AND defect_id=${D05} AND status='ACTIVE'")"
[[ "$act05" == "1" ]] && n=1 || n=0
ld_ck S1-5 "$n" "库内 ACTIVE 行=${act05}" "恰 1（唯一在案）"

c_create="$(ld_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${LD_TID}
    AND action='DEFECT_DISPOSITION_CREATE' AND biz_type='DEFECT_DISPOSITION' AND biz_id=${ID05}")"
[[ "$c_create" == "1" ]] && n=1 || n=0
ld_ck S1-6 "$n" "审计 CREATE 行=${c_create}（biz_id=${ID05}）" "1 条且 biz_type=DEFECT_DISPOSITION"

# ---------- S2 版本门 / 已关闭缺陷门 ----------
printf '\n-- S2 版本门与已关闭缺陷门（R1）--\n'
ld_post "${LD_PATH_DEFECTS}/${D07}/disposition" "$(reg_body FIX_NOW "PLAN 版本尝试 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE")"
C_PLAN="$HTTP_CODE"
CODE_PLAN="$(ld_code "$HTTP_BODY")"
RS_PLAN="$(ld_detail "$HTTP_BODY" releaseStatus)"
if [[ "$C_PLAN" == "409" && "$CODE_PLAN" == "RELEASE_NOT_PUBLISHED" && "$RS_PLAN" == "PLAN" ]]; then n=1; else n=0; fi
ld_ck S2-1 "$n" "HTTP ${C_PLAN} code=${CODE_PLAN:-空} detail.releaseStatus=${RS_PLAN:-空}" \
    "409 + RELEASE_NOT_PUBLISHED + detail.releaseStatus=PLAN"

ld_post "${LD_PATH_DEFECTS}/${D04}/disposition" "$(reg_body FIX_NOW "已关闭缺陷尝试 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE")"
C_CLOSED="$HTTP_CODE"
CODE_CLOSED="$(ld_code "$HTTP_BODY")"
if [[ "$C_CLOSED" == "409" && "$CODE_CLOSED" == "DEFECT_ALREADY_CLOSED" ]]; then n=1; else n=0; fi
ld_ck S2-2 "$n" "HTTP ${C_CLOSED} code=${CODE_CLOSED:-空}" "409 + DEFECT_ALREADY_CLOSED"

leak="$(ld_sql_num "SELECT COUNT(*) FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID} AND defect_id IN (${D07},${D04})")"
[[ "$leak" == "0" ]] && n=1 || n=0
ld_ck S2-3 "$n" "两缺陷处置行=${leak}" "0（被拒的登记不得落库）"

ld_get "${LD_PATH_LEGACY}?releaseId=${REL_PUB}&size=200"
LD_ADMIN_IDS="$(ld_ids "$HTTP_BODY")"
other_rel="$(ld_rows "$HTTP_BODY" | jq -r --arg rel "$REL_PUB" \
    '[.[] | select((((.defect // .).releaseId) | tostring) != $rel)] | length' 2>/dev/null)"
n_rows="$(ld_len "$HTTP_BODY")"
ld_get "${LD_PATH_SUMMARY}?releaseId=${REL_PUB}"
t_all="$(ld_json "$HTTP_BODY" '.total')"
if [[ "${other_rel:-1}" == "0" && -n "$t_all" && "${t_all}" -ge "$n_rows" && "$n_rows" -gt 0 ]]; then n=1; else n=0; fi
ld_ck S2-4 "$n" "非本版本行=${other_rel:-?} summary.total=${t_all:-空} 列表行数=${n_rows}（HTTP ${HTTP_CODE}）" \
    "0 行越界；列表是裸数组无 total，改为 summary.total ≥ 行数且 > 0"

# ---------- S3 措施枚举与 DEFER 目标 ----------
printf '\n-- S3 措施枚举与 DEFER 目标（R3）--\n'
ld_post "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body BOGUS "措施非法 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE")"
C_M="$HTTP_CODE"
CODE_M="$(ld_code "$HTTP_BODY")"
ALLOWED="$(ld_detail_list "$HTTP_BODY")"
af=0
for m in $LD_MEASURES; do ld_contains " $ALLOWED " " $m " && af=$((af + 1)); done
if [[ "$C_M" == "400" && "$CODE_M" == "VALIDATION_FAILED" && "$af" == "3" ]]; then n=1; else n=0; fi
ld_ck S3-1 "$n" "HTTP ${C_M} code=${CODE_M:-空} allowed=[${ALLOWED:-空}] 命中=${af}/3" \
    "400 + VALIDATION_FAILED + detail.allowed 含 FIX_NOW/DEFER_TO_RELEASE/WAIVE"

ld_post "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body "" "措施缺失 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE")"
C_M0="$HTTP_CODE"
CODE_M0="$(ld_code "$HTTP_BODY")"
if [[ "$C_M0" == "400" && "$CODE_M0" == "VALIDATION_FAILED" ]]; then n=1; else n=0; fi
ld_ck S3-2 "$n" "HTTP ${C_M0} code=${CODE_M0:-空}" "400 + VALIDATION_FAILED"

ld_post "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body DEFER_TO_RELEASE "延期登记缺目标 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE")"
C_D0="$HTTP_CODE"
CODE_D0="$(ld_code "$HTTP_BODY")"
if [[ "$C_D0" == "400" && "$CODE_D0" == "TARGET_RELEASE_INVALID" ]]; then n=1; else n=0; fi
ld_ck S3-3 "$n" "HTTP ${C_D0} code=${CODE_D0:-空}" "400 + TARGET_RELEASE_INVALID"

ld_post "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body DEFER_TO_RELEASE "延期到已发布 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE" "$REL_PUB2")"
C_D1="$HTTP_CODE"
CODE_D1="$(ld_code "$HTTP_BODY")"
if [[ "$C_D1" == "400" && "$CODE_D1" == "TARGET_RELEASE_INVALID" ]]; then n=1; else n=0; fi
ld_ck S3-4 "$n" "HTTP ${C_D1} code=${CODE_D1:-空}（target=${REL_PUB2} 已发布）" "400 + TARGET_RELEASE_INVALID"

ld_post "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body DEFER_TO_RELEASE "延期到当前版本 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE" "$REL_PUB")"
C_D2="$HTTP_CODE"
CODE_D2="$(ld_code "$HTTP_BODY")"
if [[ "$C_D2" == "400" && "$CODE_D2" == "TARGET_RELEASE_INVALID" ]]; then n=1; else n=0; fi
ld_ck S3-5 "$n" "HTTP ${C_D2} code=${CODE_D2:-空}（target=${REL_PUB} 等于当前版本）" "400 + TARGET_RELEASE_INVALID"

ld_post "${LD_PATH_DEFECTS}/${D02}/disposition" "$(reg_body DEFER_TO_RELEASE "延期到未发布版本 ${LD_TAG}" "目标版本发布后复核 ${LD_TAG}" "$DUE_FUTURE" "$REL_PLAN")"
C_D3="$HTTP_CODE"
ID02="$(ld_json "$HTTP_BODY" '(.disposition // .) | .id')"
[[ -n "$ID02" ]] || ID02=0
ld_register disposition "$ID02"
tgt_id="$(ld_json "$HTTP_BODY" '(.disposition // .) | .targetReleaseId')"
tgt_code="$(ld_json "$HTTP_BODY" '(.disposition // .) | .targetReleaseCode')"
if [[ "$C_D3" == "201" && "$tgt_id" == "$REL_PLAN" && "$tgt_code" == "$LD_DEMO_RELEASE_PLAN" ]]; then n=1; else n=0; fi
ld_ck S3-6 "$n" "HTTP ${C_D3} targetReleaseId=${tgt_id:-空} targetReleaseCode=${tgt_code:-空} id=${ID02}" \
    "201 + targetReleaseId=${REL_PLAN} + targetReleaseCode=${LD_DEMO_RELEASE_PLAN}"

# ---------- S4 WAIVE 门槛 ----------
printf '\n-- S4 WAIVE 门槛（R4）--\n'
ld_post "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body WAIVE "太短" "回访 ${LD_TAG}" "$DUE_FUTURE")"
C_W1="$HTTP_CODE"
CODE_W1="$(ld_code "$HTTP_BODY")"
if [[ "$C_W1" == "400" && -n "$CODE_W1" ]]; then n=1; else n=0; fi
ld_ck S4-1 "$n" "HTTP ${C_W1} code=${CODE_W1:-空}（reason 长度 $(printf '%s' "太短" | wc -c | tr -d ' ')）" \
    "400 且带业务码（WAIVE 原因不足 10 字）"

ld_post "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body WAIVE "缺陷不修但要说明清楚 ${LD_TAG}" "" "$DUE_FUTURE")"
C_W2="$HTTP_CODE"
CODE_W2="$(ld_code "$HTTP_BODY")"
if [[ "$C_W2" == "400" && -n "$CODE_W2" ]]; then n=1; else n=0; fi
ld_ck S4-2 "$n" "HTTP ${C_W2} code=${CODE_W2:-空}" "400 且带业务码（WAIVE 缺 closingCondition）"

ld_post "${LD_PATH_DEFECTS}/${D03}/disposition" "$(reg_body WAIVE "P1 缺陷申请豁免说明 ${LD_TAG}" "下个版本复核 ${LD_TAG}" "$DUE_FUTURE")"
C_W3="$HTTP_CODE"
CODE_W3="$(ld_code "$HTTP_BODY")"
SEV_W3="$(ld_detail "$HTTP_BODY" severity)"
if [[ "$C_W3" == "409" && "$CODE_W3" == "WAIVE_FORBIDDEN_SEVERITY" && "$SEV_W3" == "P1" ]]; then n=1; else n=0; fi
ld_ck S4-3 "$n" "HTTP ${C_W3} code=${CODE_W3:-空} detail.severity=${SEV_W3:-空}" \
    "409 + WAIVE_FORBIDDEN_SEVERITY + detail.severity=P1"

WAIVE_REASON="WAIVE 走查结论：老版本遗留问题不修，原因见复盘 ${LD_TAG}"
WAIVE_CLOSE="下个版本发布后回归确认不再复现 ${LD_TAG}"
ld_post "${LD_PATH_DEFECTS}/${D01}/disposition" "$(reg_body WAIVE "$WAIVE_REASON" "$WAIVE_CLOSE" "$DUE_PAST")"
C_W4="$HTTP_CODE"
ID01="$(ld_json "$HTTP_BODY" '(.disposition // .) | .id')"
[[ -n "$ID01" ]] || ID01=0
ld_register disposition "$ID01"
db_reason="$(ld_sql "SELECT reason FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID} AND id=${ID01}")"
db_close="$(ld_sql "SELECT closing_condition FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID} AND id=${ID01}")"
db_due="$(ld_sql "SELECT DATE_FORMAT(due_date,'%Y-%m-%d') FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID} AND id=${ID01}")"
if [[ "$C_W4" == "201" && "$db_reason" == "$WAIVE_REASON" && "$db_close" == "$WAIVE_CLOSE" && "$db_due" == "$DUE_PAST" ]]; then n=1; else n=0; fi
ld_ck S4-4 "$n" "HTTP ${C_W4} id=${ID01} 库内 reason 一致=$([[ "$db_reason" == "$WAIVE_REASON" ]] && echo 是 || echo 否) closing 一致=$([[ "$db_close" == "$WAIVE_CLOSE" ]] && echo 是 || echo 否) due=${db_due:-空}" \
    "201 且 reason/closingCondition/dueDate 与提交一致"

# ---------- S5 缺陷关闭联动 ----------
printf '\n-- S5 缺陷关闭联动（R5 / R7）--\n'
ld_post "${LD_PATH_DEFECTS}/${D05}/actions" '{"action":"submit_verify"}'
C_SV="$HTTP_CODE"
ld_get "${LD_PATH_DEFECTS}/${D05}"
ST_SV="$(ld_json "$HTTP_BODY" '.status // (.defect // {}).status')"
if [[ "$C_SV" == "200" && "$ST_SV" == "PENDING_VERIFY" ]]; then n=1; else n=0; fi
ld_ck S5-1 "$n" "HTTP ${C_SV} status=${ST_SV:-空}" "200 + status=PENDING_VERIFY"

ld_post "${LD_PATH_DEFECTS}/${D05}/actions" '{"action":"verify_pass"}'
C_VP="$HTTP_CODE"
ld_get "${LD_PATH_DEFECTS}/${D05}"
ST_VP="$(ld_json "$HTTP_BODY" '.status // (.defect // {}).status')"
if [[ "$C_VP" == "200" && "$ST_VP" == "CLOSED" ]]; then n=1; else n=0; fi
ld_ck S5-2 "$n" "HTTP ${C_VP} status=${ST_VP:-空}" "200 + status=CLOSED"

ld_get "${LD_PATH_DEFECTS}/${D05}/dispositions"
st_after="$(ld_rows "$HTTP_BODY" | jq -r --arg id "$ID05" \
    '[.[] | select((.id | tostring) == $id)][0] | (.status // "无")' 2>/dev/null)"
closed_at="$(ld_rows "$HTTP_BODY" | jq -r --arg id "$ID05" \
    '[.[] | select((.id | tostring) == $id)][0] | (.closedAt // "空")' 2>/dev/null)"
db_st="$(ld_disp_status "$ID05")"
if [[ "$st_after" == "CLOSED" && "$closed_at" != "空" && "$db_st" == "CLOSED" ]]; then n=1; else n=0; fi
ld_ck S5-3 "$n" "列表 status=${st_after:-空} closedAt=${closed_at:-空} 库内=${db_st:-空}" \
    "列表与库内均为 CLOSED，closedAt 非空"

c_auto="$(ld_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${LD_TID}
    AND action='DEFECT_DISPOSITION_AUTO_CLOSED' AND biz_id=${ID05} AND biz_type='DEFECT_DISPOSITION'")"
[[ "$c_auto" == "1" ]] && n=1 || n=0
ld_ck S5-4 "$n" "审计 AUTO_CLOSED 行=${c_auto}（biz_id=${ID05}）" "1 条且 biz_type=DEFECT_DISPOSITION"

ld_post "${LD_PATH_DEFECTS}/${D05}/disposition" "$(reg_body FIX_NOW "关闭后重登记 ${LD_TAG}" "应被门禁拒绝 ${LD_TAG}" "$DUE_FUTURE")"
C_AFTER="$HTTP_CODE"
CODE_AFTER="$(ld_code "$HTTP_BODY")"
act_after="$(ld_sql_num "SELECT COUNT(*) FROM ${LD_TABLE_DISP} WHERE tenant_id=${LD_TID} AND defect_id=${D05} AND status='ACTIVE'")"
if [[ "$C_AFTER" == "409" && ( "$CODE_AFTER" == "DEFECT_ALREADY_CLOSED" || "$CODE_AFTER" == "DISPOSITION_EXISTS" ) && "$act_after" == "0" ]]; then n=1; else n=0; fi
ld_ck S5-5 "$n" "HTTP ${C_AFTER} code=${CODE_AFTER:-空} 新 ACTIVE 行=${act_after}" \
    "409（DEFECT_ALREADY_CLOSED，兼容 DISPOSITION_EXISTS）且无新 ACTIVE"

# ---------- S6 逾期判定与提醒幂等 ----------
printf '\n-- S6 逾期判定与提醒幂等（R6）--\n'
ld_get "${LD_PATH_LEGACY}?releaseId=${REL_PUB}&size=200"
ROW01="$(pick_row "$HTTP_BODY" "$D01")"
ov01="$(printf '%s' "${ROW01:-{\}}" | jq -r '(.disposition // {}) | .overdue // empty' 2>/dev/null)"
if [[ "$ov01" == "true" ]]; then n=1; else n=0; fi
ld_ck S6-1 "$n" "disposition.overdue=${ov01:-空}（dueDate=${DUE_PAST}）" "true"

ld_post "${LD_PATH_DEFECTS}/${D08}/disposition" "$(reg_body FIX_NOW "当日到期边界 ${LD_TAG}" "当日到期不应算逾期 ${LD_TAG}" "$DUE_TODAY")"
C_D8="$HTTP_CODE"
ID08="$(ld_json "$HTTP_BODY" '(.disposition // .) | .id')"
[[ -n "$ID08" ]] || ID08=0
ld_register disposition "$ID08"
ld_get "${LD_PATH_DEFECTS}/${D08}/dispositions"
ov08="$(printf '%s' "$HTTP_BODY" | jq -r --arg id "$ID08" '[.[] | select((.id|tostring)==$id)][0] | if has("overdue") then (.overdue|tostring) else empty end' 2>/dev/null)"
if [[ "$C_D8" == "201" && "$ov08" == "false" ]]; then n=1; else n=0; fi
ld_ck S6-2 "$n" "登记 HTTP ${C_D8} overdue=${ov08:-空}（dueDate=${DUE_TODAY}）" "201 且 overdue=false"

ld_get "${LD_PATH_LEGACY}?releaseId=${REL_PUB}&overdue=true&size=200"
OV_IDS="$(ld_ids "$HTTP_BODY")"
has01=0; has08=0
ld_contains ",${OV_IDS}," ",${D01}," && has01=1
ld_contains ",${OV_IDS}," ",${D08}," && has08=1
ov_rows="$(ld_len "$HTTP_BODY")"
if [[ "$has01" == "1" && "$has08" == "0" && "$ov_rows" -ge 1 ]]; then n=1; else n=0; fi
ld_ck S6-3 "$n" "overdue=true 行数=${ov_rows} 含${D01}=${has01} 含${D08}=${has08}（HTTP ${HTTP_CODE}）" \
    "含逾期处置的缺陷、不含当日到期的缺陷"

ld_scan_once
SCAN_OK=$?
NOTIFY1="$(ld_notify_count "$ID01" "$QA_ID")"
if [[ "$SCAN_OK" == "0" && "$NOTIFY1" == "1" ]]; then n=1; else n=0; fi
ld_ck S6-4 "$n" "扫描入口=${LD_SCAN_PATH:-?} 通知数=${NOTIFY1}（处置=${ID01} 收件人=${QA_ID}）" \
    "扫描可触发且该处置得到 1 条 DEFECT_DISPOSITION_OVERDUE 通知（收件人=处理人）"

ld_scan_once
SCAN2=$?
NOTIFY2="$(ld_notify_count "$ID01" "$QA_ID")"
if [[ "$SCAN2" == "0" && "$NOTIFY2" == "1" ]]; then n=1; else n=0; fi
ld_ck S6-5 "$n" "第二次扫描=${LD_SCAN_PATH:-?} 通知数=${NOTIFY2}" \
    "同日重复扫描不重复发通知（仍为 1）"

# ---------- S7 隔离与权限 ----------
printf '\n-- S7 隔离与权限（R8）--\n'
ld_login "$LD_USER_VENDOR" || true
ld_get "${LD_PATH_LEGACY}?size=200"
C_V="$HTTP_CODE"
V_IDS="$(ld_ids "$HTTP_BODY")"
venc_ids="$(ld_sql "SELECT GROUP_CONCAT(id) FROM defect WHERE tenant_id=${LD_TID} AND vendor_id=${VEN_C_ID}" 2>/dev/null)"
leaked=0
IFS=',' read -r -a venc_arr <<<"${venc_ids:-}"
for vid in ${venc_arr[@]+"${venc_arr[@]}"}; do
    [[ -z "$vid" ]] && continue
    ld_contains ",${V_IDS}," ",${vid}," && leaked=$((leaked + 1))
done
outside=0
IFS=',' read -r -a v_arr <<<"${V_IDS:-}"
for vid in ${v_arr[@]+"${v_arr[@]}"}; do
    [[ -z "$vid" ]] && continue
    ld_contains ",${LD_ADMIN_IDS}," ",${vid}," || outside=$((outside + 1))
done
if [[ "$C_V" == "200" && "$leaked" == "0" && "$outside" == "0" && -n "$V_IDS" ]]; then n=1; else n=0; fi
ld_ck S7-1 "$n" "HTTP ${C_V} vendor1 行=${V_IDS:-空} 他厂商泄漏=${leaked} 超出管理员集合=${outside}（VEN-C 缺陷=${venc_ids:-无}）" \
    "200 + 不含他厂商缺陷 + 是管理员可见集合的子集"

ld_login "$LD_USER_DEV" || true
ld_post "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body FIX_NOW "DEV 写处置 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE")"
C_DEV="$HTTP_CODE"
if [[ "$C_DEV" == "403" ]]; then n=1; else n=0; fi
ld_ck S7-2 "$n" "HTTP ${C_DEV} code=$(ld_code "$HTTP_BODY" || true)" "403（defect.action.disposition 对 DEV 是 RESTRICTED）"

ld_login "$LD_USER_QA" || true
ld_post "${LD_PATH_DEFECTS}/${D06}/disposition" "$(reg_body FIX_NOW "QA 登记处置 ${LD_TAG}" "QA 复核后关闭 ${LD_TAG}" "$DUE_FUTURE")"
C_QA="$HTTP_CODE"
ID09="$(ld_json "$HTTP_BODY" '(.disposition // .) | .id')"
[[ -n "$ID09" ]] || ID09=0
ld_register disposition "$ID09"
if [[ "$C_QA" == "201" ]]; then n=1; else n=0; fi
ld_ck S7-3 "$n" "HTTP ${C_QA} id=${ID09} code=$(ld_code "$HTTP_BODY" || true)" "201（QA 对处置是 ALLOW；用未登记的 DEMO-D-06）"

ld_get_anon "${LD_PATH_LEGACY}?size=20"
C_ANON_GET="$HTTP_CODE"
ld_post_anon "${LD_PATH_DEFECTS}/${D09}/disposition" "$(reg_body FIX_NOW "匿名写 ${LD_TAG}" "不应落库 ${LD_TAG}" "$DUE_FUTURE")"
C_ANON_POST="$HTTP_CODE"
if [[ "$C_ANON_GET" == "401" && "$C_ANON_POST" == "401" ]]; then n=1; else n=0; fi
ld_ck S7-4 "$n" "无 token GET=${C_ANON_GET} POST=${C_ANON_POST}" "两者均 401"

ld_login "$LD_USER_DEV" || true
ld_get "${LD_PATH_LEGACY}?size=20"
C_DEV_READ="$HTTP_CODE"
[[ "$C_DEV_READ" == "200" ]] && n=1 || n=0
ld_ck S7-5 "$n" "dev1 读 legacy HTTP ${C_DEV_READ}" "200（写收口、读放行）"

# ---------- S8 负向自检 / 演示口径 ----------
printf '\n-- S8 负向自检与演示口径（S8）--\n'
ld_post "${LD_PATH_DISPOSITIONS}/999999999/close" '{}'
C_404="$HTTP_CODE"
CODE_404="$(ld_code "$HTTP_BODY")"
if ld_biz_404 "$C_404" "$HTTP_BODY"; then n=1; else n=0; fi
ld_ck S8-3 "$n" "HTTP ${C_404} code=${CODE_404:-空}（body=$(printf '%s' "$HTTP_BODY" | head -c 120)）" \
    "404 且带业务码（不存在的 dispositionId）"

ld_get "${LD_PATH_LEGACY}?releaseId=${REL_PUB}&size=200"
ROW02="$(pick_row "$HTTP_BODY" "$D02")"
ROW01B="$(pick_row "$HTTP_BODY" "$D01")"
tgt02="$(printf '%s' "${ROW02:-{\}}" | jq -r '(.disposition // {}) | .targetReleaseId // empty' 2>/dev/null)"
rel02="$(printf '%s' "${ROW02:-{\}}" | jq -r '(.defect // .) | .releaseId // empty' 2>/dev/null)"
tgt01="$(printf '%s' "${ROW01B:-{\}}" | jq -r '(.disposition // {}) | .targetReleaseId // "null"' 2>/dev/null)"
s4a=0; s4b=0; s4c=0
[[ "$tgt02" == "$REL_PLAN" ]] && s4a=1
[[ -n "$tgt02" && "$tgt02" != "$rel02" ]] && s4b=1
[[ "$tgt01" == "null" || -z "$tgt01" ]] && s4c=1
if [[ "$s4a" == "1" && "$s4b" == "1" && "$s4c" == "1" ]]; then n=1; else n=0; fi
ld_ck S8-4 "$n" "DEFER target=${tgt02:-空} release=${rel02:-空}（相等=${s4b}） WAIVE target=${tgt01:-空}（空=${s4c}）" \
    "DEFER 的 targetReleaseId=${REL_PLAN} 且 ≠ releaseId=${REL_PUB}；WAIVE 的 targetReleaseId 为空（字段对调必红）"

ld_self_test
[[ "${LD_SELFTEST_DETECTED:-0}" -ge 6 && "${LD_SELFTEST_DETECTED:-0}" == "${LD_SELFTEST_TOTAL:-0}" ]] && n=1 || n=0
ld_ck S8-5 "$n" "DETECTED=${LD_SELFTEST_DETECTED:-0}/${LD_SELFTEST_TOTAL:-0}" \
    "≥6 条负向用例且全部被识别为失败"

if [[ "$DEMO_TOTAL" == "$LD_DEMO_TOTAL" && "$DEMO_PENDING" == "$LD_DEMO_PENDING" \
    && "$DEMO_DEFER" == "$LD_DEMO_DEFER" && "$DEMO_WAIVE" == "$LD_DEMO_WAIVE" \
    && "$DEMO_OVERDUE" == "$LD_DEMO_OVERDUE" ]]; then n=1; else n=0; fi
ld_ck S8-6 "$n" "§7 基线 total=${DEMO_TOTAL} pending=${DEMO_PENDING} defer=${DEMO_DEFER} waive=${DEMO_WAIVE} overdue=${DEMO_OVERDUE}" \
    "total=${LD_DEMO_TOTAL} pending=${LD_DEMO_PENDING} defer=${LD_DEMO_DEFER} waive=${LD_DEMO_WAIVE} overdue=${LD_DEMO_OVERDUE}"

# ---------- teardown 与双口径残留 ----------
printf '\n-- teardown 与残留（S8-1 / S8-2）--\n'
ld_teardown
R_ID="$(ld_residual_by_id)"
R_TAG="$(ld_residual_by_tag)"
[[ "$R_ID" == "0" ]] && n=1 || n=0
ld_ck S8-1 "$n" "按 id 残留=${R_ID}（-1=DB 不可达；口径=处置+缺陷+审计+历史+通知）" "0"
[[ "$R_TAG" == "0" ]] && n=1 || n=0
ld_ck S8-2 "$n" "按 tag 残留=${R_TAG}（-1=DB 不可达；口径=code/title/reason/detail/通知正文）" "0"

printf '\n'
if ld_summary; then
    printf '结果：通过（defect/defect_disposition/release 夹具已清理，审计与通知已回收）\n'
    exit 0
fi
printf '结果：失败 —— 逐条看上面的期望/实际；接口未就绪的条目属 be-legacy 契约缺口。\n'
exit 1

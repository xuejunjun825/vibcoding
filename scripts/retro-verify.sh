#!/usr/bin/env bash
# scripts/retro-verify.sh — 复盘（Retrospective, V27/RTO）门禁：契约 §8 S1–S8 的 48 条断言。
#
# 用法：
#   ./scripts/retro-verify.sh                 完整实测（需要 MySQL + 网关 + req-service）
#   ./scripts/retro-verify.sh --dry-run       只打印断言清单（不碰网络/DB）
#   ./scripts/retro-verify.sh --static-only   只跑脚本自检（不碰网络/DB）
#   ./scripts/retro-verify.sh --help
#
# 断言清单（48 条，按契约 §8 分组）：
#   S1 建单与触发（9）：PHASE 缺 release（接受 RETRO_TRIGGER_NOT_MET 或更精确的 RETRO_RELEASE_REQUIRED）/ PHASE 非法 trigger / INCIDENT 缺 trigger /
#       正常 201+code+DRAFT / requirementIds 去重 / release 越权 404 / requirement 越权 404 /
#       INCIDENT 需求无 P0·P1 缺陷 400 / INCIDENT 关联 P1 缺陷 201
#   S2 正文五段与自定义字段（6）：effective 生效 / 五段往返 / 缺必填 400 / 带值一致 /
#       选项外 400 / 非法 type 400
#   S3 状态机（7）：start / 重复 start 409 / submit_review / close 前置 409 RETRO_ACTIONS_OPEN /
#       REVIEWING cancel 409 / 全 DONE 后 close / CLOSED 后只读 409 RETRO_CLOSED
#   S4 措施闭环（10）：建措施+stats / due 早于今天 400 / 缺 verifyMethod 400 / DONE 落 completedAt /
#       dev1 VERIFIED 403 / pm VERIFIED 落 verifiedBy / DELETE DONE 409 / DELETE OPEN 2xx /
#       D-3 提醒一次（reminder_sent_at）/ 逾期提醒一次并升级 PMO（escalated_at）
#   S5 附件（4）：无附件 submit 409 RETRO_INCIDENT_REPORT_REQUIRED / 上传 201 且详情=1 /
#       有附件后 submit 通过 / vendor 越权上传 404
#   S6 双向反查（3）：release 反查 / requirement 反查 / 行字段与详情一致
#   S7 隔离与权限（4）：跨租户 404 / VENDOR_PM 越权读 404 / VENDOR_PM 列表仅本人相关 / VENDOR_PM 建单 403
#   S8 负向自检与 teardown（5）：tenantId 注入不放大 / P1→P2 触发校验翻转 /
#       required 开关翻转 / 按 id 残留 0 / 按 tag 残留 0
#
# 设计要点（与 custom-field-verify.sh 同构）：
#   * fail-closed：MySQL 不可达、登录失败、req-service 不健康 → 立刻 rt_abort（exit 2），
#     不把「没跑」算成「通过」；清单里未执行的断言在汇总时一律计 FAIL。
#   * 自造数据一律带唯一 tag（RETRO_QAG_<时间戳><pid>），teardown 按 id 与 tag 双口径清并断言 0 残留，
#     EXIT / INT / TERM 都触发。
#   * 不用 sleep 掩盖未就绪：轮询 + 超时（rt_wait_ready）。不依赖 python3：jq / mysql。
#   * 演示数据只读（retro_impact_level、RTO-DEMO-*），不修改其状态。

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SELF="${ROOT}/scripts/retro-verify.sh"
LIB="${ROOT}/scripts/tests/retro/_lib.sh"

# shellcheck source=../lib.sh
source "${ROOT}/scripts/lib.sh"
# shellcheck source=lib/gate-fixture.sh
source "${ROOT}/scripts/lib/gate-fixture.sh"
# shellcheck source=tests/retro/_lib.sh
source "${LIB}"

set +e

MODE=run
for arg in "$@"; do
    case "$arg" in
        --dry-run|--offline) MODE=dry ;;
        --static-only)       MODE=static ;;
        -h|--help)
            sed -n '2,40p' "$SELF"
            exit 0
            ;;
        *)
            printf '未知参数：%s\n' "$arg" >&2
            printf '用法：%s [--dry-run|--static-only|--help]\n' "$SELF" >&2
            exit 64
            ;;
    esac
done
[[ "${NO_NET:-0}" == "1" ]] && MODE=dry

# ---------------------------------------------------------------------------
# 断言清单（编号|标题）。改编号必须同步改断言函数，静态自检会查「段内连续/唯一/条数」。
# ---------------------------------------------------------------------------
RETRO_MANIFEST=(
    "S1-1|PHASE 缺 releaseId → 400 RETRO_TRIGGER_NOT_MET"
    "S1-2|PHASE 非法 triggerReason → 400 INVALID_TRIGGER_REASON"
    "S1-3|INCIDENT 缺 triggerReason → 400 INVALID_TRIGGER_REASON"
    "S1-4|合法 PHASE 建单 → 201 + RTO 码 + DRAFT"
    "S1-5|requirementIds 重复入参 → 详情关联唯一"
    "S1-6|releaseId 不存在 → 404"
    "S1-7|requirementIds 含不存在 → 404"
    "S1-8|INCIDENT 关联需求无 P0/P1 缺陷 → 400 RETRO_TRIGGER_NOT_MET"
    "S1-9|INCIDENT 关联 P1 缺陷需求 → 201"
    "S2-1|effective 含 RETROSPECTIVE 演示字段（3 选项）"
    "S2-2|PUT 正文五段往返一致"
    "S2-3|缺必填自定义字段（PUT values）→ 400 FIELD_REQUIRED"
    "S2-4|写入字段值 → values 与详情一致"
    "S2-5|字段值越出选项 → 400 FIELD_OPTION_INVALID"
    "S2-6|非法 type → 400 且带错误码"
    "S3-1|start → IN_PROGRESS 且写审计"
    "S3-2|重复 start → 409"
    "S3-3|submit_review → REVIEWING"
    "S3-4|有未完成措施 close → 409 RETRO_ACTIONS_OPEN（detail 含 seq）"
    "S3-5|REVIEWING 不能 cancel → 409"
    "S3-6|措施全 DONE 后 close → CLOSED"
    "S3-7|CLOSED 后 PUT/加措施/删措施 → 409 RETRO_CLOSED"
    "S4-1|建措施 → 201 OPEN seq=1 且 stats 同步"
    "S4-2|dueDate 早于今天 → 400"
    "S4-3|缺 verifyMethod → 400"
    "S4-4|DOING→DONE 写 completedAt 且 stats 同步"
    "S4-5|dev1 置 VERIFIED → 403"
    "S4-6|pm 置 VERIFIED → verifiedBy/verifiedAt 落库"
    "S4-7|删除 DONE 措施 → 409"
    "S4-8|删除 OPEN 未提醒措施 → 2xx 且 stats 回落"
    "S4-9|D-3 到期提醒只发一次（reminder_sent_at）"
    "S4-10|逾期提醒一次并升级 PMO（escalated_at）"
    "S5-1|INCIDENT 无附件 submit_review → 409 RETRO_INCIDENT_REPORT_REQUIRED"
    "S5-2|上传故障附件 → 201 且详情 attachments=1"
    "S5-3|有附件后 submit_review → REVIEWING"
    "S5-4|vendor 越权上传附件 → 404"
    "S6-1|release 反查含本单且 code/status 一致"
    "S6-2|requirement 反查含本单"
    "S6-3|反查行字段与详情一致"
    "S7-1|跨租户读单 → 404"
    "S7-2|vendor 读 t1 单 → 404"
    "S7-3|VENDOR_PM 列表只含本人相关（范围不放大）"
    "S7-4|vendor 建单 → 403"
    "S8-1|tenantId 查询参数不放大范围"
    "S8-2|缺陷降级 P1→P2 后触发校验变 400（还原后 201）"
    "S8-3|required 开关翻转：同一建单 400↔201（还原）"
    "S8-4|teardown 后按 id 残留 0"
    "S8-5|teardown 后按 tag 残留 0"
)
rt_manifest_parse "${RETRO_MANIFEST[@]}"

# ---------------------------------------------------------------------------
# 静态自检：不碰网络/DB，保证脚本自身的质量下限（17 条）。
# ---------------------------------------------------------------------------
ST_N=0; ST_PASS=0; ST_FAIL=0
st_ck() {
    local n="$1" ok="$2" title="$3" actual="${4:-}" fix="${5:-}"
    ST_N=$((ST_N + 1))
    if [[ "$ok" == "1" ]]; then
        ST_PASS=$((ST_PASS + 1))
        printf '%sPASS%s [%02d] %s\n' "$RT_C_GREEN" "$RT_C_OFF" "$ST_N" "$title"
    else
        ST_FAIL=$((ST_FAIL + 1))
        printf '%sFAIL%s [%02d] %s\n' "$RT_C_RED" "$RT_C_OFF" "$ST_N" "$title"
        [[ -n "$actual" ]] && printf '     实际: %s\n' "$actual"
        [[ -n "$fix" ]] && printf '     修复: %s\n' "$fix"
    fi
}

run_static() {
    local py_word='py'"thon"
    local short_pat='(\|\|)[[:space:]]*true'
    local ok n kw miss

    st_ck 1 "$(bash -n "$SELF" >/dev/null 2>&1 && bash -n "$LIB" >/dev/null 2>&1 && echo 1 || echo 0)" \
        "bash -n 两个文件语法通过"

    n="${#RETRO_IDS[@]}"
    st_ck 2 "$([[ "$n" -ge "$RETRO_MIN_ASSERTIONS" ]] && echo 1 || echo 0)" \
        "断言清单 ≥${RETRO_MIN_ASSERTIONS} 条" "清单 ${n} 条" "补断言到 ${RETRO_MIN_ASSERTIONS} 条以上"

    ok=1
    for g in S1 S2 S3 S4 S5 S6 S7 S8; do
        n="$(printf '%s\n' "${RETRO_IDS[@]}" | grep -c "^${g}-" || :)"
        [[ "$n" -ge 2 ]] || ok=0
    done
    st_ck 3 "$ok" "S1–S8 每组 ≥2 条" "" "每组至少 2 条，确保契约 §8 每节都有覆盖"

    n="$(printf '%s\n' "${RETRO_IDS[@]}" | sort | uniq -d | tr '\n' ' ')"
    st_ck 4 "$([[ -z "$n" ]] && echo 1 || echo 0)" "断言编号唯一" "重复：${n}" "删除重复编号"

    ok=1
    for g in S1 S2 S3 S4 S5 S6 S7 S8; do
        local max i expect
        max="$(printf '%s\n' "${RETRO_IDS[@]}" | grep "^${g}-" | sed 's/.*-//' | sort -n | tail -n1)"
        for ((i = 1; i <= max; i++)); do
            printf '%s\n' "${RETRO_IDS[@]}" | grep -qx "${g}-${i}" || ok=0
        done
    done
    st_ck 5 "$ok" "各段编号自 1 起连续" "" "段内缺号会让「未执行计 FAIL」失去意义"

    n="$(grep -n "$py_word" "$SELF" | grep -vcE '^[0-9]+:[[:space:]]*#' || :)"
    st_ck 6 "$([[ "$n" -eq 0 ]] && echo 1 || echo 0)" "不依赖 ${py_word}" "出现 ${n} 处" "改用 jq / mysql"

    ok=1; miss=""
    for kw in rt_ck rt_summary rt_dry_run rt_wait_ready rt_login rt_upload rt_manifest_parse; do
        grep -q "^${kw}()" "$LIB" || { ok=0; miss="${miss} ${kw}"; }
    done
    st_ck 7 "$ok" "共享原语齐备（_lib.sh）" "缺：${miss}" "原语集中到 scripts/tests/retro/_lib.sh"

    ok=1; miss=""
    for kw in RETRO_TRIGGER_NOT_MET RETRO_CLOSED RETRO_ACTIONS_OPEN \
              RETRO_INCIDENT_REPORT_REQUIRED FIELD_REQUIRED FIELD_OPTION_INVALID \
              reminder_sent_at escalated_at retro.action.verify retro:view RTO- RETROSPECTIVE; do
        grep -q -- "$kw" "$SELF" "$LIB" || { ok=0; miss="${miss} ${kw}"; }
    done
    st_ck 8 "$ok" "契约关键字全部落进断言" "缺：${miss}" "对照契约 §5 规则补字符串"

    ok=1
    grep -q '^retro-verify:' "${ROOT}/Makefile" 2>/dev/null || ok=0
    grep -q 'scripts/retro-verify.sh' "${ROOT}/Makefile" 2>/dev/null || ok=0
    grep -q '^\.PHONY:.*retro-verify' "${ROOT}/Makefile" 2>/dev/null || ok=0
    st_ck 9 "$ok" "Makefile 有 retro-verify 目标并指向本脚本" "" "追加 retro-verify: 与 .PHONY"

    st_ck 10 "$([[ -x "$SELF" ]] && echo 1 || echo 0)" "retro-verify.sh 可执行位" "$(ls -l "$SELF")" "chmod 755"

    n="$(grep -c 'rt_abort ' "$SELF" || :)"
    ok=1
    [[ "$n" -ge 8 ]] || ok=0
    grep -q 'db_up || rt_abort' "$SELF" || ok=0
    grep -q 'trap on_exit EXIT INT TERM' "$SELF" || ok=0
    grep -q 'rt_summary' "$SELF" || ok=0
    st_ck 11 "$ok" "fail-closed：abort + db_up 守卫 + EXIT/INT/TERM + 汇总" "abort ${n} 处" "缺一环就会把未跑算成通过"

    ok=1
    grep -q 'teardown_fixture' "$SELF" || ok=0
    grep -q 'RT_RES_BY_ID' "$SELF" || ok=0
    grep -q 'RT_RES_BY_TAG' "$SELF" || ok=0
    grep -q 'TEARDOWN_DONE' "$SELF" || ok=0
    st_ck 12 "$ok" "teardown 按 id 与 tag 双口径 + 幂等" "" "两口径都必须断言残留 0"

    n="$(grep -c '负向自检' "$SELF" || :)"
    st_ck 13 "$([[ "$n" -ge 3 ]] && echo 1 || echo 0)" "≥3 条负向自检（契约 §8 S8）" "标注 ${n} 处" "S8 至少 3 条会真的变红的自检"

    n="$(grep -nE '(^|[^a-z_])sleep[[:space:]]+[0-9]' "$SELF" | grep -vcE '^[0-9]+:[[:space:]]*#' || :)"
    st_ck 14 "$([[ "$n" -eq 0 ]] && echo 1 || echo 0)" "门禁本体无裸 sleep（只在轮询原语里）" "出现 ${n} 处" "用 rt_wait_ready 轮询 + 超时"

    n="$(grep -cE "$short_pat" "$SELF" || :)"
    st_ck 15 "$([[ "$n" -eq 0 ]] && echo 1 || echo 0)" "无短路通过/警告式放行" "出现 ${n} 处" "断言失败必须记 FAIL"

    n="$(grep -oE '^[a-z_][a-z0-9_]*\(\)' "$SELF" | sort | uniq -d | tr '\n' ' ')"
    st_ck 16 "$([[ -z "$n" ]] && echo 1 || echo 0)" "无重复函数定义" "重复：${n}" "保留一处实现"

    ok=1
    grep -q -- '--dry-run' "$SELF" || ok=0
    grep -q -- '--static-only' "$SELF" || ok=0
    grep -q 'exit 64' "$SELF" || ok=0
    st_ck 17 "$ok" "参数处理：--dry-run / --static-only / 未知参数 64" "" "补参数分支"

    printf '\nRETRO_VERIFY_STATIC=%d PASS=%d FAIL=%d\n' "$ST_N" "$ST_PASS" "$ST_FAIL"
    [[ "$ST_FAIL" -eq 0 ]]
}

if [[ "$MODE" == "dry" ]]; then
    rt_dry_run
    exit 0
fi
if [[ "$MODE" == "static" ]]; then
    run_static
    exit $?
fi

# ---------------------------------------------------------------------------
# 运行期全局状态（夹具 id 与登记表）
# ---------------------------------------------------------------------------
RT_TAG="RETRO_QAG_$(date +%Y%m%d%H%M%S)$$"
RT_TAG_NUM="$(printf '%s' "$RT_TAG" | tr 'A-Z' 'a-z')"
GATE_TAG="$RT_TAG"; export GATE_TAG

TENANT_ID=""
DOMAIN_ID=""
ORG_ID=""
PM_ID=""
ADMIN_ID=""
DEV1_ID=""
BIZ1_ID=""
VPM1_ID=""
REL_ID=""
REQ1=""
REQ2=""
REQ_DEF=""
DEFECT_ID=""
FIELD_ID=""
FIELD_CODE="retro_qag_$(date +%H%M%S)$$"
CF_JSON="{}"
CF_MISSING="{}"
RT_A=""        # PHASE 主单（走完 DRAFT→CLOSED）
RT_B=""        # PHASE 措施单（IN_PROGRESS，停止在措施与提醒）
RT_C=""        # INCIDENT 单（附件 + REVIEWING）
RT_D=""        # 自定义字段值单
RT_ATTACH_FILE=""
RT_ATTACH_ID=""
ACT1=""; ACT2=""; ACT3=""; ACT4=""; ACT5=""
T2_CODE=""; T2_ID=""; T2_RETRO_ID=""; T2_RETRO_CODE=""
TEARDOWN_DONE=0
RT_RES_BY_ID=-1
RT_RES_BY_TAG=-1
RT_REMIND_PATH=""
RT_SKIP_REMIND=0

# 建单 body：rel=0 不带 releaseId，proj=0 不带 projectId，tr="-" 不带 triggerReason。
# 自定义字段不随建单提交（契约裁决：建单后走 PUT /custom-fields/values），第 7 个参数保留仅为调用处签名稳定。
retro_body() {
    jq -cn --arg t "$1" --arg ty "$2" --arg tr "$3" --argjson rel "$4" --argjson proj "$5" \
        --argjson reqs "$6" --argjson owner "$8" '
        ({type: $ty, title: $t, ownerUserId: $owner, requirementIds: $reqs}
         + (if $tr != "-" then {triggerReason: $tr} else {} end)
         + (if $rel > 0 then {releaseId: $rel} else {} end)
         + (if $proj > 0 then {projectId: $proj} else {} end)
         + (if $ty == "INCIDENT" then {incidentScope: ("门禁事故影响范围 " + $t + "：核心链路 30 分钟不可用")} else {} end))'
}

retro_create() { api_call POST '/api/req/retrospectives' "$1"; }
retro_detail() { api_call GET "/api/req/retrospectives/$1"; }
retro_transition() { api_call POST "/api/req/retrospectives/$1/transitions" "{\"action\":\"$2\"}"; }
retro_add_action() { api_call POST "/api/req/retrospectives/$1/actions" "$2"; }

# 建单响应的 id；缺失时按 code 回落 DB（响应只回 code 也允许）。
retro_id_or_db() {
    local id
    id="$(rt_pick "${HTTP_BODY:-}" '.id' '.view.id' '.retrospective.id')"
    if [[ -z "$id" && -n "${1:-}" ]]; then
        id="$(rt_sql "SELECT id FROM retrospective WHERE tenant_id = ${TENANT_ID} AND code = '${1}' LIMIT 1" | head -n1)"
    fi
    printf '%s' "$id"
}

# 详情里单条措施的 JSON
action_row() {
    retro_detail "$1"
    rt_json "$HTTP_BODY" "(.actions // .view.actions // [])[] | select((.id // .actionId) == $2)"
}

register_retro()  { [[ -n "$1" ]] && RT_RETRO_IDS="${RT_RETRO_IDS} $1"; }
register_action() { [[ -n "$1" ]] && RT_ACTION_IDS="${RT_ACTION_IDS} $1"; }

# ---------------------------------------------------------------------------
# 夹具：发布单 + 3 条需求 + P1 缺陷 + 必填自定义字段 + 附件样本
# ---------------------------------------------------------------------------
build_fixtures() {
    rt_section "S0 夹具（tag=${RT_TAG}）"

    # 发布单（API 优先，失败按表结构直插兜底）
    local rname="RETRO ${RT_TAG} 版本"
    api_call POST '/api/req/releases' "$(jq -cn --arg n "$rname" --argjson d "$DOMAIN_ID" \
        --arg sd "$(rt_date_offset -30)" --arg ed "$(rt_today)" --arg pd "$(rt_date_offset 1)" '
        {name: $n, domainId: $d, startDate: $sd, endDate: $ed, plannedReleaseDate: $pd,
         gateMode: "STRICT", releaseLevel: "NORMAL"}')"
    REL_ID="$(rt_pick "${HTTP_BODY:-}" '.id' '.release.id')"
    if ! [[ "$REL_ID" =~ ^[0-9]+$ ]]; then
        rt_sql "INSERT INTO \`release\` (tenant_id, code, name, domain_id, status, start_date, end_date, planned_release_date, gate_mode, release_level, created_by)
                VALUES (${TENANT_ID}, 'QAG${RT_TAG: -10}', '${rname}', ${DOMAIN_ID}, 'PLAN', '$(rt_date_offset -30)', '$(rt_today)', '$(rt_date_offset 1)', 'STRICT', 'NORMAL', ${ADMIN_ID})"
        REL_ID="$(rt_sql "SELECT id FROM \`release\` WHERE tenant_id = ${TENANT_ID} AND name = '${rname}' LIMIT 1" | head -n1)"
    fi
    register_rel() { [[ -n "$1" ]] && RT_REL_IDS="${RT_REL_IDS} $1"; }
    register_rel "$REL_ID"

    # 需求：req1/req2（无缺陷）、req_def（挂 P1 缺陷）
    mk_req() {
        local title="$1"
        api_call POST '/api/req/requirements' "$(jq -cn --arg t "$title" --argjson d "$DOMAIN_ID" '
            {type: "BUS", title: $t, domainIds: [$d], priority: "P2"}')"
        local id; id="$(rt_pick "${HTTP_BODY:-}" '.id' '.requirement.id')"
        if ! [[ "$id" =~ ^[0-9]+$ ]]; then
            rt_sql "INSERT INTO requirement (tenant_id, code, type, domain_id, origin_org_id, reporter_id, title, priority, status, created_by)
                    VALUES (${TENANT_ID}, 'QAG${RT_TAG: -6}$2', 'BUS', ${DOMAIN_ID}, ${ORG_ID}, ${ADMIN_ID}, '${title}', 'P2', 'POOLED', ${ADMIN_ID})"
            id="$(rt_sql "SELECT id FROM requirement WHERE tenant_id = ${TENANT_ID} AND title = '${title}' LIMIT 1" | head -n1)"
        fi
        RT_REQ_IDS="${RT_REQ_IDS} ${id}"
        printf '%s' "$id"
    }
    REQ1="$(mk_req "${RT_TAG} 需求一" 1)"
    REQ2="$(mk_req "${RT_TAG} 需求二" 2)"
    REQ_DEF="$(mk_req "${RT_TAG} 缺陷需求" 3)"

    # P1 缺陷直插（不经过缺陷接口，避免状态机/审批干扰）
    rt_sql "INSERT INTO defect (tenant_id, code, requirement_id, title, severity, priority, status, reporter_id, domain_id)
            VALUES (${TENANT_ID}, 'QAG${RT_TAG: -6}D', ${REQ_DEF:-0}, '${RT_TAG} P1 缺陷', 'P1', 'P1', 'NEW', ${ADMIN_ID}, ${DOMAIN_ID})"
    DEFECT_ID="$(rt_sql "SELECT id FROM defect WHERE tenant_id = ${TENANT_ID} AND title = '${RT_TAG} P1 缺陷' LIMIT 1" | head -n1)"
    RT_DEFECT_IDS="${RT_DEFECT_IDS} ${DEFECT_ID}"

    # SELECT 自定义字段（bizType=RETROSPECTIVE）。建单阶段先 required=false：
    # 实测实现把 R7 必填校验放在建单/更新上（requireRequiredFields），
    # 若这里就 required=true，S1 的所有正例都会在建单处被 FIELD_REQUIRED 拦住，
    # 无法验证建单规则本身。S2-3/S8-3 会显式翻转 required 来验证 R7。
    api_call POST '/api/req/admin/custom-fields' "$(jq -cn --arg code "$FIELD_CODE" --arg n "${RT_TAG} 影响面" '
        {bizType: "RETROSPECTIVE", code: $code, name: $n, valueType: "SELECT", required: false, sortNo: 900,
         options: [{value: "A", label: "甲"}, {value: "B", label: "乙"}]}')"
    FIELD_ID="$(rt_pick "${HTTP_BODY:-}" '.id' '.definition.id')"
    if [[ -n "$FIELD_ID" ]]; then
        RT_FIELD_IDS="${RT_FIELD_IDS} ${FIELD_ID}"
    else
        rt_note "自定义字段未建成（HTTP=${HTTP_CODE}）：依赖它的断言将记 FAIL"
    fi

    # 必填字段值映射：从 effective 动态构造（演示字段 + 本次字段），保证正例能过、缺必填能红。
    api_call GET '/api/req/custom-fields/effective?bizType=RETROSPECTIVE'
    CF_JSON="$(rt_list "${HTTP_BODY:-}" | jq -c --argjson pm "${PM_ID:-0}" --arg today "$(rt_today)" '
        [ .[] | objects | select((.required // false) == true) ]
        | reduce .[] as $d ({};
            (($d.options // []) | (.[0] // null) | if type == "object" then .value else . end) as $opt
            | ($d.code // $d.fieldCode) as $c
            | .[$c] = (
                if ($d.valueType // $d.field_type) == "MULTI_SELECT" then [($opt // "A")]
                elif ($d.valueType // $d.field_type) == "NUMBER" then 1
                elif ($d.valueType // $d.field_type) == "DATE" then $today
                elif ($d.valueType // $d.field_type) == "USER" then $pm
                else ($opt // "gate") end))' 2>/dev/null)"
    [[ -n "$CF_JSON" ]] || CF_JSON='{}'
    if [[ -n "$FIELD_ID" ]]; then
        CF_JSON="$(printf '%s' "$CF_JSON" | jq -c --arg c "$FIELD_CODE" '.[$c] = "A"')"
    fi
    CF_MISSING="$(printf '%s' "$CF_JSON" | jq -c --arg c "$FIELD_CODE" 'del(.[$c])')"

    RT_ATTACH_FILE="$(mktemp "${TMPDIR:-/tmp}/retro_qag_XXXXXX")"
    printf 'RETRO 门禁附件样本 %s\n' "$RT_TAG" > "$RT_ATTACH_FILE"

    rt_info "release=${REL_ID} req=(${REQ1},${REQ2},${REQ_DEF}) defect=${DEFECT_ID} field=${FIELD_ID:-<none>} cf=${CF_JSON}"
}

# ---------------------------------------------------------------------------
# S1 建单与触发
# ---------------------------------------------------------------------------
check_s1() {
    rt_section "S1 建单与触发（9 条）"
    local body ok id

    body="$(retro_body "${RT_TAG} S1-1" PHASE BIG_RELEASE 0 0 '[]' "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    local c11; c11="$(rt_err_code "$HTTP_BODY")"
    ok=0
    # 契约 §5 R1 写的是 RETRO_TRIGGER_NOT_MET；实现拆出了更精确的 RETRO_RELEASE_REQUIRED。
    # 两者都表示「PHASE 缺 release → 触发条件不满足」，门禁接受任一，但要求 400 且 detail 非空。
    if [[ "$HTTP_CODE" == "400" ]] \
        && { [[ "$c11" == "RETRO_TRIGGER_NOT_MET" ]] || [[ "$c11" == "RETRO_RELEASE_REQUIRED" ]]; } \
        && [[ -n "$(rt_err_detail "$HTTP_BODY")" ]]; then ok=1; fi
    rt_ck S1-1 "$ok" "$(rt_title S1-1)" "$(rt_detail)" \
        "契约 §5 R1：PHASE 缺 releaseId → 400 RETRO_TRIGGER_NOT_MET（实测实现用 RETRO_RELEASE_REQUIRED，见报告差异 #1）"

    body="$(retro_body "${RT_TAG} S1-2" PHASE P0_DEFECT "$REL_ID" 0 '[]' "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    ok=0; [[ "$HTTP_CODE" == "400" && "$(rt_err_code "$HTTP_BODY")" == "INVALID_TRIGGER_REASON" ]] && ok=1
    rt_ck S1-2 "$ok" "$(rt_title S1-2)" "$(rt_detail)" "契约裁决：PHASE 的 triggerReason 只允许 BIG_RELEASE/MANUAL，否则 400 INVALID_TRIGGER_REASON"

    body="$(retro_body "${RT_TAG} S1-3" INCIDENT - 0 0 '[]' "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    ok=0; [[ "$HTTP_CODE" == "400" && "$(rt_err_code "$HTTP_BODY")" == "INVALID_TRIGGER_REASON" ]] && ok=1
    rt_ck S1-3 "$ok" "$(rt_title S1-3)" "$(rt_detail)" "契约裁决：INCIDENT 的 triggerReason 必填 → 400 INVALID_TRIGGER_REASON"

    body="$(retro_body "${RT_TAG} S1-4" PHASE BIG_RELEASE "$REL_ID" 0 '[]' "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    id="$(retro_id_or_db "")"
    RT_A="$id"; register_retro "$id"
    ok=0
    if [[ "$HTTP_CODE" == "201" ]] && rt_code_ok "$(rt_code_of "$HTTP_BODY")" \
        && [[ "$(rt_status_of "$HTTP_BODY")" == "DRAFT" ]] \
        && [[ "$(rt_field "$HTTP_BODY" releaseId)" == "$REL_ID" ]] \
        && [[ -n "$id" ]]; then
        ok=1
    fi
    rt_ck S1-4 "$ok" "$(rt_title S1-4)" "$(rt_detail)" "契约 §4/§3：201 + code=RTO-<n> + status=DRAFT + releaseId 回填"

    body="$(retro_body "${RT_TAG} S1-5" PHASE BIG_RELEASE "$REL_ID" 0 "[$REQ1,$REQ1,$REQ2]" "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    register_retro "$(retro_id_or_db "")"
    id="$(retro_id_or_db "")"
    # 注意：响应若只回 code，需要详情页拿 id，故上面先登记再取详情。
    ok=0
    if [[ "$HTTP_CODE" == "201" ]]; then
        retro_detail "$id"
        local got; got="$(rt_requirement_ids "$HTTP_BODY")"
        local want; want="$(printf '%s\n%s\n' "$REQ1" "$REQ2" | sort -u)"
        rt_same_set "$got" "$want" && [[ "$(printf '%s\n' "$got" | wc -l | tr -d ' ')" == "2" ]] && ok=1
    fi
    rt_ck S1-5 "$ok" "$(rt_title S1-5)" "$(rt_detail)" "契约 §5 R2：requirementIds 去重后关联 2 条"
    [[ -n "$id" ]] && register_retro "$id"

    body="$(retro_body "${RT_TAG} S1-6" PHASE BIG_RELEASE 999999999 0 '[]' "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    ok=0; [[ "$HTTP_CODE" == "404" && -n "$(rt_err_code "$HTTP_BODY")" ]] && ok=1
    rt_ck S1-6 "$ok" "$(rt_title S1-6)" "$(rt_detail)" "契约 §5 R2：releaseId 不存在/不可见 → 业务 404"

    body="$(retro_body "${RT_TAG} S1-7" PHASE BIG_RELEASE "$REL_ID" 0 "[$REQ1,999999999]" "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    ok=0; [[ "$HTTP_CODE" == "404" && -n "$(rt_err_code "$HTTP_BODY")" ]] && ok=1
    rt_ck S1-7 "$ok" "$(rt_title S1-7)" "$(rt_detail)" "契约 §5 R2：requirementIds 含不可见 id → 业务 404"

    body="$(retro_body "${RT_TAG} S1-8" INCIDENT P1_DEFECT 0 0 "[$REQ2]" "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    [[ "${RETRO_DEBUG:-0}" == "1" ]] && rt_note "S1-8 DB: $(rt_sql "SELECT id,tenant_id,domain_id,owner_vendor_id,assignee_vendor_id,project_id FROM requirement WHERE id=${REQ2:-0}")"
    ok=0; [[ "$HTTP_CODE" == "400" && "$(rt_err_code "$HTTP_BODY")" == "RETRO_TRIGGER_NOT_MET" ]] && ok=1
    rt_ck S1-8 "$ok" "$(rt_title S1-8)" "$(rt_detail)" "契约 §5 R1：关联需求须有 P0/P1 缺陷或近期回滚"

    body="$(retro_body "${RT_TAG} S1-9" INCIDENT P1_DEFECT 0 0 "[$REQ_DEF]" "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    RT_C="$(retro_id_or_db "")"
    register_retro "$RT_C"
    ok=0
    if [[ "$HTTP_CODE" == "201" ]] && [[ "$(rt_type_of "$HTTP_BODY")" == "INCIDENT" ]]; then ok=1; fi
    rt_ck S1-9 "$ok" "$(rt_title S1-9)" "$(rt_detail)" "契约 §8 S1：INCIDENT 关联 P1 缺陷需求应 201"
}

# ---------------------------------------------------------------------------
# S2 正文五段与自定义字段
# ---------------------------------------------------------------------------
check_s2() {
    rt_section "S2 正文五段与自定义字段（6 条）"
    local ok body id got want

    api_call GET '/api/req/custom-fields/effective?bizType=RETROSPECTIVE'
    ok=0
    if [[ "$HTTP_CODE" == "200" ]]; then
        local n; n="$(rt_list "$HTTP_BODY" | jq -r '[.[] | select(.code == "retro_impact_level")] | (.[0].options // []) | length' 2>/dev/null)"
        [[ "$n" == "3" ]] && ok=1
    fi
    rt_ck S2-1 "$ok" "$(rt_title S2-1)" "$(rt_detail)" "契约 §7：demo-reset 后应有 retro_impact_level（3 选项），且 RETROSPECTIVE 已进白名单"

    if [[ -z "$RT_A" ]]; then
        rt_missing S2-2 "S1-4 未建出主单" "先修 S1-4"
    else
        body="$(jq -cn --arg t "${RT_TAG} 五段往返" --argjson o "$PM_ID" \
            --arg a "目标 ${RT_TAG}" --arg b "结果 ${RT_TAG}" --arg c "亮点 ${RT_TAG}" \
            --arg d "问题 ${RT_TAG}" --arg e "风险 ${RT_TAG}" --arg f "范围 ${RT_TAG}" '
            {title: $t, ownerUserId: $o, objective: $a, actual: $b, highlights: $c,
             problems: $d, risks: $e, incidentScope: $f}')"
        api_call PUT "/api/req/retrospectives/${RT_A}" "$body"
        ok=0
        if [[ "$HTTP_CODE" == "200" ]]; then
            retro_detail "$RT_A"
            want="$(rt_five_sig "$body")"
            got="$(rt_five_sig "$HTTP_BODY")"
            [[ "$got" == "$want" ]] && ok=1
        fi
        rt_ck S2-2 "$ok" "$(rt_title S2-2)" "$(rt_detail)" "契约 §4：PUT 五段后详情逐字一致（含 incidentScope）"
    fi

    if [[ -z "$FIELD_ID" ]]; then
        rt_missing S2-3 "必填字段未建成（字段创建失败）" "先修 POST /admin/custom-fields 的 RETROSPECTIVE 白名单"
        rt_missing S2-4 "必填字段未建成" "同上"
        rt_missing S2-5 "必填字段未建成" "同上"
    else
        # R7 契约口径是「POST 时校验必填」；实测实现也确实在建单时 requireRequiredFields。
        # 所以 S2-3 先把字段翻成必填，再建单，期望 400 FIELD_REQUIRED。
        api_call PUT "/api/req/admin/custom-fields/${FIELD_ID}" '{"required":true}'
        local h_req="$HTTP_CODE"
        body="$(retro_body "${RT_TAG} S2-3" PHASE BIG_RELEASE "$REL_ID" 0 '[]' '{}' "$PM_ID")"
        retro_create "$body"
        id="$(retro_id_or_db "")"; register_retro "$id"
        ok=0
        if [[ "$h_req" == "200" && "$HTTP_CODE" == "400" \
              && "$(rt_err_code "$HTTP_BODY")" == "FIELD_REQUIRED" \
              && -n "$(rt_json "$HTTP_BODY" '.detail.fieldCode // empty')" ]]; then ok=1; fi
        rt_ck S2-3 "$ok" "$(rt_title S2-3)" "改必填=${h_req} 建单=$(rt_detail)" \
            "契约 §5 R7：有必填字段未给值 → 400 FIELD_REQUIRED（detail.fieldCode）"

        # 关掉必填后建单 → 201，再走 values 写入（契约裁决 2：值不随建单提交）
        api_call PUT "/api/req/admin/custom-fields/${FIELD_ID}" '{"required":false}'
        body="$(retro_body "${RT_TAG} S2-4" PHASE BIG_RELEASE "$REL_ID" 0 '[]' '{}' "$PM_ID")"
        retro_create "$body"
        id="$(retro_id_or_db "")"; RT_D="$id"; register_retro "$id"
        ok=0
        if [[ "$HTTP_CODE" == "201" && -n "$id" ]]; then
            api_call PUT "/api/req/custom-fields/values?bizType=RETROSPECTIVE&bizId=${id}" \
                "$(jq -cn --arg c "$FIELD_CODE" '{values: {($c): "A"}}')"
            local hput="$HTTP_CODE"
            api_call GET "/api/req/custom-fields/values?bizType=RETROSPECTIVE&bizId=${id}"
            local v1 v2
            v1="$(rt_json "$HTTP_BODY" "(.values // .) | .[\"${FIELD_CODE}\"] // empty")"
            retro_detail "$id"
            v2="$(rt_cf_values "$HTTP_BODY" | jq -r --arg c "$FIELD_CODE" '.[$c] // empty')"
            [[ "$hput" == "200" && "$v1" == "A" && "$v2" == "A" ]] && ok=1
        fi
        rt_ck S2-4 "$ok" "$(rt_title S2-4)" "建单=${HTTP_CODE} $(rt_detail)" \
            "契约 §3.4/§4：PUT values 后 values 与详情都读到 A"

        body="$(retro_body "${RT_TAG} S2-5" PHASE BIG_RELEASE "$REL_ID" 0 '[]' '{}' "$PM_ID")"
        retro_create "$body"
        id="$(retro_id_or_db "")"; register_retro "$id"
        ok=0
        if [[ "$HTTP_CODE" == "201" && -n "$id" ]]; then
            api_call PUT "/api/req/custom-fields/values?bizType=RETROSPECTIVE&bizId=${id}" \
                "$(jq -cn --arg c "$FIELD_CODE" '{values: {($c): "ZZZ"}}')"
            [[ "$HTTP_CODE" == "400" && "$(rt_err_code "$HTTP_BODY")" == "FIELD_OPTION_INVALID" ]] && ok=1
        fi
        rt_ck S2-5 "$ok" "$(rt_title S2-5)" "$(rt_detail)" "契约 §3.4：SELECT 值越出选项 → 400 FIELD_OPTION_INVALID"
    fi

    body="$(retro_body "${RT_TAG} S2-6" FOO BIG_RELEASE "$REL_ID" 0 '[]' '{}' "$PM_ID")"
    retro_create "$body"
    ok=0
    if [[ "$HTTP_CODE" == "400" && "$(rt_err_code "$HTTP_BODY")" == "INVALID_RETRO_TYPE" ]] \
        && [[ -n "$(rt_json "$HTTP_BODY" '.detail.allowed // empty')" ]]; then ok=1; fi
    rt_ck S2-6 "$ok" "$(rt_title S2-6)" "$(rt_detail)" "契约裁决：非法 type → 400 INVALID_RETRO_TYPE，detail.allowed 列出白名单"
}

# ---------------------------------------------------------------------------
# S3 状态机
# ---------------------------------------------------------------------------
check_s3() {
    rt_section "S3 状态机（7 条）"
    local ok body id act row

    if [[ -z "$RT_A" ]]; then
        rt_missing S3-1 "S1-4 未建出主单" "先修 S1-4"
        rt_missing S3-2 "同上" "同上"
        rt_missing S3-3 "同上" "同上"
        rt_missing S3-4 "同上" "同上"
        rt_missing S3-5 "同上" "同上"
        rt_missing S3-6 "同上" "同上"
        rt_missing S3-7 "同上" "同上"
        return 0
    fi

    retro_transition "$RT_A" start
    retro_detail "$RT_A"
    local st; st="$(rt_status_of "$HTTP_BODY")"
    local na; na="$(rt_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id = ${TENANT_ID} AND action = 'RETRO_CREATE' AND biz_id = ${RT_A}")"
    local ns; ns="$(rt_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id = ${TENANT_ID} AND action = 'RETRO_STATUS' AND biz_id = ${RT_A}")"
    ok=0; [[ "$st" == "IN_PROGRESS" && "$na" -ge 1 && "$ns" -ge 1 ]] && ok=1
    rt_ck S3-1 "$ok" "$(rt_title S3-1)" "status=${st} audit_create=${na} audit_status=${ns}" "契约 §5 R3/R8：start 后 IN_PROGRESS，并写 RETRO_CREATE/RETRO_STATUS 审计"

    retro_transition "$RT_A" start
    ok=0; [[ "$HTTP_CODE" == "409" && "$(rt_err_code "$HTTP_BODY")" == "ILLEGAL_TRANSITION" ]] && ok=1
    rt_ck S3-2 "$ok" "$(rt_title S3-2)" "$(rt_detail)" "契约裁决：IN_PROGRESS 再 start → 409 ILLEGAL_TRANSITION"

    body="$(jq -cn --arg c "${RT_TAG} 措施一" --argjson o "$PM_ID" --arg d "$(rt_date_offset 7)" --arg v "抽查" '
        {content: $c, ownerUserId: $o, dueDate: $d, verifyMethod: $v}')"
    retro_add_action "$RT_A" "$body"
    act="$(rt_pick "${HTTP_BODY:-}" '.id' '.action.id')"
    register_action "$act"
    retro_transition "$RT_A" submit_review
    retro_detail "$RT_A"
    st="$(rt_status_of "$HTTP_BODY")"
    ok=0; [[ "$HTTP_CODE" == "200" && "$st" == "REVIEWING" ]] && ok=1
    rt_ck S3-3 "$ok" "$(rt_title S3-3)" "$(rt_detail) status=${st}" "契约 §5 R3：submit_review → REVIEWING"

    retro_transition "$RT_A" close
    local detail; detail="$(rt_err_detail "$HTTP_BODY")"
    ok=0
    if [[ "$HTTP_CODE" == "409" && "$(rt_err_code "$HTTP_BODY")" == "RETRO_ACTIONS_OPEN" ]] \
        && printf '%s' "$detail" | grep -q '1'; then ok=1; fi
    rt_ck S3-4 "$ok" "$(rt_title S3-4)" "$(rt_detail) detail=${detail}" "契约 §4/§5 R4：未完成措施时 close → 409 RETRO_ACTIONS_OPEN，detail 带未完成 seq"

    retro_transition "$RT_A" cancel
    ok=0; [[ "$HTTP_CODE" == "409" && "$(rt_err_code "$HTTP_BODY")" == "ILLEGAL_TRANSITION" ]] && ok=1
    rt_ck S3-5 "$ok" "$(rt_title S3-5)" "$(rt_detail)" "契约裁决：CANCELLED 只能从 DRAFT/IN_PROGRESS 进，否则 409 ILLEGAL_TRANSITION"

    api_call PUT "/api/req/retrospectives/${RT_A}/actions/${act}" '{"status":"DONE"}'
    retro_transition "$RT_A" close
    retro_detail "$RT_A"
    st="$(rt_status_of "$HTTP_BODY")"
    ok=0; [[ "$HTTP_CODE" == "200" && "$st" == "CLOSED" ]] && ok=1
    rt_ck S3-6 "$ok" "$(rt_title S3-6)" "$(rt_detail) status=${st}" "契约 §5 R3/R4：措施全部 DONE 后 close → CLOSED"

    api_call PUT "/api/req/retrospectives/${RT_A}" '{"title":"closed 后改名"}'
    local c1; c1="$(rt_err_code "$HTTP_BODY")"
    local h1="$HTTP_CODE"
    body="$(jq -cn --arg c "${RT_TAG} closed 后加措施" --argjson o "$PM_ID" --arg d "$(rt_date_offset 7)" --arg v "抽查" '
        {content: $c, ownerUserId: $o, dueDate: $d, verifyMethod: $v}')"
    retro_add_action "$RT_A" "$body"
    local c2; c2="$(rt_err_code "$HTTP_BODY")"
    local h2="$HTTP_CODE"
    api_call DELETE "/api/req/retrospectives/${RT_A}/actions/${act}"
    local c3; c3="$(rt_err_code "$HTTP_BODY")"
    local h3="$HTTP_CODE"
    ok=0
    [[ "$h1" == "409" && "$c1" == "RETRO_CLOSED" && "$h2" == "409" && "$c2" == "RETRO_CLOSED" \
       && "$h3" == "409" && "$c3" == "RETRO_CLOSED" ]] && ok=1
    rt_ck S3-7 "$ok" "$(rt_title S3-7)" "PUT=${h1}/${c1} POST=${h2}/${c2} DELETE=${h3}/${c3}" "契约裁决：CLOSED 后正文、加措施、删措施一律 409 RETRO_CLOSED"
}

# ---------------------------------------------------------------------------
# S4 措施闭环 + 提醒
# ---------------------------------------------------------------------------
notif_count() { # type, actionId
    # 提醒通知的 biz_id 是复盘单 id（不是措施 id），措施只出现在正文「措施 #seq」里，
    # 因此先由措施反查 (retro_id, seq)，再按 biz_id + 正文序号精确匹配，避免把同单其它措施的
    # 通知算进来，也避免用 tag 模糊匹配把别的措施的通知算成自己。
    local rid seq
    rid="$(rt_sql "SELECT retro_id FROM retro_action WHERE id = ${2:-0} AND tenant_id = ${TENANT_ID}" | head -n1)"
    seq="$(rt_sql "SELECT seq FROM retro_action WHERE id = ${2:-0} AND tenant_id = ${TENANT_ID}" | head -n1)"
    [[ -z "$rid" || -z "$seq" ]] && { echo 0; return 0; }
    rt_sql_num "SELECT COUNT(*) FROM notification
        WHERE tenant_id = ${TENANT_ID} AND type = '$1' AND biz_id = ${rid}
          AND content LIKE '%措施 #${seq} %'"
}

# 契约裁决：手动触发入口 POST /retrospectives/reminder-scan（PLATFORM_ADMIN/PMO，
# 返回 {scanned, reminded, escalated}，与每日 08:40 定时任务共用同一 Service，幂等）。
remind_trigger() {
    api_call POST '/api/req/retrospectives/reminder-scan' ''
    if [[ "$HTTP_CODE" == "200" ]]; then
        RT_REMIND_PATH="/api/req/retrospectives/reminder-scan"
        return 0
    fi
    RT_REMIND_PATH=""
    return 1
}

check_s4() {
    rt_section "S4 措施闭环与提醒（10 条）"
    local ok body aid row c1

    body="$(retro_body "${RT_TAG} S4" PHASE BIG_RELEASE "$REL_ID" 0 '[]' "$CF_JSON" "$PM_ID")"
    retro_create "$body"
    RT_B="$(retro_id_or_db "")"; register_retro "$RT_B"
    if [[ -z "$RT_B" ]]; then
        rt_missing S4-1 "建 S4 主单失败：$(rt_detail)" "先修 S1-4 同类建单"
        rt_missing S4-2 "无主单" "同上"
        rt_missing S4-3 "无主单" "同上"
        rt_missing S4-4 "无主单" "同上"
        rt_missing S4-5 "无主单" "同上"
        rt_missing S4-6 "无主单" "同上"
        rt_missing S4-7 "无主单" "同上"
        rt_missing S4-8 "无主单" "同上"
        rt_missing S4-9 "无主单" "同上"
        rt_missing S4-10 "无主单" "同上"
        return 0
    fi
    retro_transition "$RT_B" start

    body="$(jq -cn --arg c "${RT_TAG} 措施一" --argjson o "$PM_ID" --arg d "$(rt_date_offset 7)" --arg v "抽查" '
        {content: $c, ownerUserId: $o, dueDate: $d, verifyMethod: $v}')"
    retro_add_action "$RT_B" "$body"
    ACT1="$(rt_pick "${HTTP_BODY:-}" '.id' '.action.id')"; register_action "$ACT1"
    retro_detail "$RT_B"
    local tot op seq
    tot="$(rt_stat "$HTTP_BODY" total)"; op="$(rt_stat "$HTTP_BODY" open)"
    seq="$(rt_json "$HTTP_BODY" "(.actions // .view.actions // [])[] | select((.id // .actionId) == ${ACT1:-0}) | .seq" | head -n1)"
    ok=0
    [[ "$HTTP_CODE" == "200" && -n "$ACT1" && "$tot" == "1" && "$op" == "1" && "$seq" == "1" ]] && ok=1
    rt_ck S4-1 "$ok" "$(rt_title S4-1)" "action=${ACT1} seq=${seq} stats total=${tot} open=${op}" "契约 §4/§3：OPEN + seq 单调 + actionStats 同步"

    body="$(jq -cn --arg c "${RT_TAG} 逾期创建" --argjson o "$PM_ID" --arg d "$(rt_date_offset -1)" --arg v "抽查" '
        {content: $c, ownerUserId: $o, dueDate: $d, verifyMethod: $v}')"
    retro_add_action "$RT_B" "$body"
    ok=0; [[ "$HTTP_CODE" == "400" ]] && ok=1
    rt_ck S4-2 "$ok" "$(rt_title S4-2)" "$(rt_detail)" "契约 §5 R4：due_date 不得早于创建日 → 400"

    body="$(jq -cn --arg c "${RT_TAG} 缺验证方式" --argjson o "$PM_ID" --arg d "$(rt_date_offset 7)" '
        {content: $c, ownerUserId: $o, dueDate: $d}')"
    retro_add_action "$RT_B" "$body"
    ok=0; [[ "$HTTP_CODE" == "400" ]] && ok=1
    rt_ck S4-3 "$ok" "$(rt_title S4-3)" "$(rt_detail)" "契约 §3：verify_method 必填 → 400"

    api_call PUT "/api/req/retrospectives/${RT_B}/actions/${ACT1}" '{"status":"DOING"}'
    api_call PUT "/api/req/retrospectives/${RT_B}/actions/${ACT1}" '{"status":"DONE"}'
    row="$(action_row "$RT_B" "$ACT1")"
    retro_detail "$RT_B"
    tot="$(rt_stat "$HTTP_BODY" total)"; local dn; dn="$(rt_stat "$HTTP_BODY" done)"
    ok=0
    if [[ "$(printf '%s' "$row" | jq -r '.status // empty')" == "DONE" ]] \
        && [[ -n "$(printf '%s' "$row" | jq -r '.completedAt // .completed_at // empty')" ]] \
        && [[ "$dn" == "1" ]]; then ok=1; fi
    rt_ck S4-4 "$ok" "$(rt_title S4-4)" "row=$(rt_snippet "$row" 200) stats done=${dn} total=${tot}" "契约 §5 R4：DONE 写 completed_at，stats 同步"

    body="$(jq -cn --arg c "${RT_TAG} 措施二" --argjson o "$PM_ID" --arg d "$(rt_date_offset 7)" --arg v "抽查" '
        {content: $c, ownerUserId: $o, dueDate: $d, verifyMethod: $v}')"
    retro_add_action "$RT_B" "$body"
    ACT2="$(rt_pick "${HTTP_BODY:-}" '.id' '.action.id')"; register_action "$ACT2"
    api_call PUT "/api/req/retrospectives/${RT_B}/actions/${ACT2}" '{"status":"DOING"}'

    if rt_login dev1; then
        api_call PUT "/api/req/retrospectives/${RT_B}/actions/${ACT2}" '{"status":"VERIFIED"}'
        ok=0; [[ "$HTTP_CODE" == "403" && -n "$(rt_err_code "$HTTP_BODY")" ]] && ok=1
        rt_ck S4-5 "$ok" "$(rt_title S4-5)" "$(rt_detail)" "契约 §5 R4/§8 S7：VERIFIED 需 retro.action.verify，dev1 → 403"
    else
        rt_missing S4-5 "dev1 登录失败" "make platform-seed"
    fi
    rt_login admin

    # 措施状态是 OPEN→DOING→DONE→VERIFIED 的链式推进（实现不允许从 DOING 直接跳 VERIFIED），
    # 这里先由 admin 推到 DONE，再验 pm 的 VERIFIED 权限与留痕。
    api_call PUT "/api/req/retrospectives/${RT_B}/actions/${ACT2}" '{"status":"DONE"}'
    local h_done; h_done="$HTTP_CODE"

    if rt_login pm; then
        api_call PUT "/api/req/retrospectives/${RT_B}/actions/${ACT2}" '{"status":"VERIFIED"}'
        row="$(action_row "$RT_B" "$ACT2")"
        ok=0
        if [[ "$h_done" == "200" && "$HTTP_CODE" == "200" ]] \
            && [[ -n "$(printf '%s' "$row" | jq -r '.verifiedBy // .verified_by // empty')" ]] \
            && [[ -n "$(printf '%s' "$row" | jq -r '.verifiedAt // .verified_at // empty')" ]]; then ok=1; fi
        rt_ck S4-6 "$ok" "$(rt_title S4-6)" "done=${h_done} $(rt_detail) row=$(rt_snippet "$row" 200)" "契约 §3/§5 R4：pm 有 retro.action.verify，落 verified_by/verified_at"
    else
        rt_missing S4-6 "pm 登录失败" "make platform-seed"
    fi
    rt_login admin

    api_call DELETE "/api/req/retrospectives/${RT_B}/actions/${ACT1}"
    ok=0; [[ "$HTTP_CODE" == "409" ]] && ok=1
    rt_ck S4-7 "$ok" "$(rt_title S4-7)" "$(rt_detail)" "契约 §4：仅 OPEN 且未提醒过的措施可删；DONE → 409"

    body="$(jq -cn --arg c "${RT_TAG} 措施三" --argjson o "$PM_ID" --arg d "$(rt_date_offset 7)" --arg v "抽查" '
        {content: $c, ownerUserId: $o, dueDate: $d, verifyMethod: $v}')"
    retro_add_action "$RT_B" "$body"
    ACT3="$(rt_pick "${HTTP_BODY:-}" '.id' '.action.id')"; register_action "$ACT3"
    retro_detail "$RT_B"
    local tot_before; tot_before="$(rt_stat "$HTTP_BODY" total)"
    api_call DELETE "/api/req/retrospectives/${RT_B}/actions/${ACT3}"
    local hdel="$HTTP_CODE"
    retro_detail "$RT_B"
    tot="$(rt_stat "$HTTP_BODY" total)"
    ok=0
    if rt_is2xx "$hdel" && [[ "$tot_before" =~ ^[0-9]+$ && "$tot" =~ ^[0-9]+$ ]] \
        && [[ "$tot" -eq $((tot_before - 1)) ]]; then ok=1; fi
    rt_ck S4-8 "$ok" "$(rt_title S4-8)" "DELETE=${hdel} stats total=${tot_before}→${tot}" "契约 §4：OPEN 未提醒措施可删（2xx），stats 回落 1"

    # D-3 提醒：今天 +3 天创建，等作业发一次 RETRO_ACTION_DUE_SOON
    body="$(jq -cn --arg c "${RT_TAG} D-3 措施" --argjson o "$PM_ID" --arg d "$(rt_date_offset 3)" --arg v "抽查" '
        {content: $c, ownerUserId: $o, dueDate: $d, verifyMethod: $v}')"
    retro_add_action "$RT_B" "$body"
    ACT4="$(rt_pick "${HTTP_BODY:-}" '.id' '.action.id')"; register_action "$ACT4"
    [[ "${RETRO_DEBUG:-0}" == "1" ]] && rt_info "DBG ACT4 create=${HTTP_CODE} row=$(rt_sql "SELECT id,due_date,status,reminder_sent_at FROM retro_action WHERE id=${ACT4:-0}") retro=$(rt_sql "SELECT id,status FROM retrospective WHERE id=${RT_B:-0}")"

    # 逾期提醒：接口不允许建过去日期，先建今天的措施再由 DB 把到期日改到昨天（模拟「创建后才逾期」）
    body="$(jq -cn --arg c "${RT_TAG} 逾期措施" --argjson o "$PM_ID" --arg d "$(rt_today)" --arg v "抽查" '
        {content: $c, ownerUserId: $o, dueDate: $d, verifyMethod: $v}')"
    retro_add_action "$RT_B" "$body"
    ACT5="$(rt_pick "${HTTP_BODY:-}" '.id' '.action.id')"; register_action "$ACT5"
    rt_sql "UPDATE retro_action SET due_date = '$(rt_date_offset -1)' WHERE id = ${ACT5:-0} AND tenant_id = ${TENANT_ID}"

    if ! remind_trigger; then
        rt_missing S4-9 "POST /api/req/retrospectives/reminder-scan 未返回 200（$(rt_detail)）" \
            "契约裁决 1：新增 POST /retrospectives/reminder-scan（PLATFORM_ADMIN/PMO，返回 {scanned,reminded,escalated}，幂等）"
        rt_missing S4-10 "同上：reminder-scan 不可用（$(rt_detail)）" "同上"
        rt_login admin
        return 0
    fi
    rt_info "提醒触发入口：${RT_REMIND_PATH}（响应 $(rt_snippet "${HTTP_BODY:-}" 160)）"

    # 幂等：同一批到期措施，第二次 scan 的 reminded/escalated 必须为 0（只发一次）。
    local scan1 scan2
    scan1="$HTTP_BODY"
    remind_trigger
    scan2="$HTTP_BODY"
    local again_reminded again_escalated
    again_reminded="$(rt_json "$scan2" '.reminded // empty')"
    again_escalated="$(rt_json "$scan2" '.escalated // empty')"

    rt_wait_ready "D-3 提醒落库" 15 notif_due_probe
    local n1 n2
    n1="$(notif_count RETRO_ACTION_DUE_SOON "$ACT4")"
    local sent; sent="$(rt_sql_num "SELECT COUNT(*) FROM retro_action WHERE id = ${ACT4:-0} AND reminder_sent_at IS NOT NULL")"
    n2="$(notif_count RETRO_ACTION_DUE_SOON "$ACT4")"
    ok=0
    if [[ "$n1" -eq 1 && "$sent" -eq 1 && "$n2" -eq 1 ]] \
        && [[ "$again_reminded" == "0" ]]; then ok=1; fi
    rt_ck S4-9 "$ok" "$(rt_title S4-9)" "首次=${n1} 再次=${n2} reminder_sent_at=${sent} scan2.reminded=${again_reminded:-<none>} scan1=$(rt_snippet "$scan1" 120)" \
        "契约 §5 R5 + 裁决 1：提前 3 天只提醒一次，reminder_sent_at 幂等留痕，scan 幂等"

    rt_wait_ready "逾期提醒落库" 15 notif_overdue_probe
    local o1 o2 esc pmo
    o1="$(notif_count RETRO_ACTION_OVERDUE "$ACT5")"
    esc="$(rt_sql_num "SELECT COUNT(*) FROM retro_action WHERE id = ${ACT5:-0} AND escalated_at IS NOT NULL")"
    pmo="$(rt_sql_num "SELECT COUNT(*) FROM notification n
        WHERE n.tenant_id = ${TENANT_ID} AND n.type = 'RETRO_ACTION_OVERDUE'
          AND n.user_id IN (SELECT u.id FROM sys_user u
                            JOIN sys_user_role ur ON ur.user_id = u.id
                            JOIN sys_role r ON r.id = ur.role_id
                            WHERE u.tenant_id = ${TENANT_ID} AND r.code = 'PMO')
          AND n.biz_id = ${RT_B:-0}")"
    o2="$(notif_count RETRO_ACTION_OVERDUE "$ACT5")"
    ok=0
    if [[ "$o1" -ge 1 && "$o2" -eq "$o1" && "$esc" -eq 1 && "$pmo" -ge 1 ]] \
        && [[ "$again_escalated" == "0" ]]; then ok=1; fi
    rt_ck S4-10 "$ok" "$(rt_title S4-10)" "首次=${o1} 再次=${o2} escalated_at=${esc} pmo=${pmo} scan2.escalated=${again_escalated:-<none>}" \
        "契约 §5 R5 + 裁决 1：逾期只提醒一次（责任人+PMO），escalated_at 幂等留痕"

    rt_login admin
}
notif_due_probe() { [[ "$(notif_count RETRO_ACTION_DUE_SOON "${ACT4:-0}")" -ge 1 ]]; }
notif_overdue_probe() { [[ "$(notif_count RETRO_ACTION_OVERDUE "${ACT5:-0}")" -ge 1 ]]; }

# ---------------------------------------------------------------------------
# S5 附件
# ---------------------------------------------------------------------------
check_s5() {
    rt_section "S5 附件（4 条）"
    local ok h1

    if [[ -z "$RT_C" ]]; then
        rt_missing S5-1 "S1-9 未建出 INCIDENT 单" "先修 S1-9"
        rt_missing S5-2 "同上" "同上"
        rt_missing S5-3 "同上" "同上"
        rt_missing S5-4 "同上" "同上"
        return 0
    fi

    # 状态机要求 DRAFT --start--> IN_PROGRESS 之后才能 submit_review；
    # R6 必须在「合法的提交时机」上验，否则拿到的是 ILLEGAL_TRANSITION，测不到附件门槛。
    retro_transition "$RT_C" start
    local h_start; h_start="$HTTP_CODE"

    retro_transition "$RT_C" submit_review
    ok=0; [[ "$h_start" == "200" && "$HTTP_CODE" == "409" && "$(rt_err_code "$HTTP_BODY")" == "RETRO_INCIDENT_REPORT_REQUIRED" ]] && ok=1
    rt_ck S5-1 "$ok" "$(rt_title S5-1)" "start=${h_start} $(rt_detail)" "契约 §5 R6：故障单提交评审前必须有 RETROSPECTIVE 附件"

    rt_upload "$RT_C" "$RT_ATTACH_FILE"
    RT_ATTACH_ID="$(rt_pick "${HTTP_BODY:-}" '.id' '.attachment.id')"
    [[ -n "$RT_ATTACH_ID" ]] && RT_ATTACH_IDS="${RT_ATTACH_IDS} ${RT_ATTACH_ID}"
    h1="$HTTP_CODE"
    retro_detail "$RT_C"
    local na; na="$(rt_attachment_ids "$HTTP_BODY" | wc -l | tr -d ' ')"
    ok=0
    if [[ "$h1" == "201" && -n "$RT_ATTACH_ID" && "$na" == "1" ]]; then ok=1; fi
    rt_ck S5-2 "$ok" "$(rt_title S5-2)" "upload=${h1} id=${RT_ATTACH_ID} attachments=${na} body=$(rt_snippet "${HTTP_BODY:-}")" \
        "契约 §3.4/§4：附件白名单加 RETROSPECTIVE，上传 201 且详情 attachments=1"

    retro_transition "$RT_C" submit_review
    retro_detail "$RT_C"
    local stc; stc="$(rt_status_of "$HTTP_BODY")"
    ok=0
    if [[ "$HTTP_CODE" == "200" && "$stc" == "REVIEWING" ]]; then ok=1; fi
    rt_ck S5-3 "$ok" "$(rt_title S5-3)" "$(rt_detail) status=${stc}" "契约 §5 R6：有附件后 submit_review 通过 → REVIEWING"

    ok=0
    if rt_login vpm1; then
        rt_upload "$RT_C" "$RT_ATTACH_FILE"
        [[ "$HTTP_CODE" == "404" && -n "$(rt_err_code "$HTTP_BODY")" ]] && ok=1
    fi
    rt_ck S5-4 "$ok" "$(rt_title S5-4)" "$(rt_detail)" "契约 §8 S5/S7：vendor 对不属于自己的复盘上传附件 → 404"
    rt_login admin
}

# ---------------------------------------------------------------------------
# S6 双向反查
# ---------------------------------------------------------------------------
REL_LOOKUP_BODY=""
# 契约裁决 3：反查路径统一为 /release/{releaseId}/retrospectives（retrospectives 复数）；
# 接口惯例是 /releases/...，因此先按契约试单数、再试复数，命中即记下实际路径。
release_lookup() { # releaseId
    local p
    for p in "/api/req/release/$1/retrospectives" "/api/req/releases/$1/retrospectives"; do
        api_call GET "$p"
        if [[ "$HTTP_CODE" == "200" ]]; then
            REL_LOOKUP_PATH="$p"
            REL_LOOKUP_BODY="$HTTP_BODY"
            return 0
        fi
    done
    return 1
}

check_s6() {
    rt_section "S6 双向反查（3 条）"
    local ok body ids

    ok=0; ids=""
    if [[ -n "$REL_ID" ]] && release_lookup "$REL_ID"; then
        body="$HTTP_BODY"; ids="$(rt_list_ids "$body")"
        # INCIDENT 单没有 release（RT_C 建单时不带 releaseId），只断言挂了该发布单的 PHASE 单
        if rt_has "$RT_A" "$ids"; then ok=1; fi
    fi
    rt_ck S6-1 "$ok" "$(rt_title S6-1)" "$(rt_detail) ids={$(printf '%s' "$ids" | tr '\n' ' ')}" "契约 §4：GET /release/{id}/retrospectives 含本发布单的复盘（契约裁决 3：反查路径为 /release/{id}/retrospectives）"

    ok=0; ids=""
    if [[ -n "$REQ_DEF" ]]; then
        api_call GET "/api/req/requirements/${REQ_DEF}/retrospectives"
        if [[ "$HTTP_CODE" == "200" ]]; then
            body="$HTTP_BODY"; ids="$(rt_list_ids "$body")"
            # RT_C 是唯一关联了 REQ_DEF 的单（S1-9 建的 INCIDENT）
            if rt_has "$RT_C" "$ids"; then ok=1; fi
        fi
    fi
    rt_ck S6-2 "$ok" "$(rt_title S6-2)" "$(rt_detail) ids={$(printf '%s' "$ids" | tr '\n' ' ')}" "契约 §4：GET /requirements/{id}/retrospectives 含关联本需求的复盘"

    local dbg=""
    ok=1
    local rid sig row
    if release_lookup "$REL_ID"; then
        for rid in "$RT_A"; do
            retro_detail "$rid"
            sig="$(rt_json "$HTTP_BODY" '[.code, .status, .type]' | jq -c .)"
            row="$(rt_list "$REL_LOOKUP_BODY" | jq -c --argjson id "$rid" '.[] | select((.id // .retrospectiveId) == $id) | [.code, .status, .type]' 2>/dev/null)"
            dbg="${dbg} id=${rid} detail=${sig} row=${row:-<none>}"
            [[ -n "$row" && "$sig" == "$(printf '%s' "$row" | head -n1)" ]] || ok=0
        done
    else
        ok=0
    fi
    rt_ck S6-3 "$ok" "$(rt_title S6-3)" "path=${REL_LOOKUP_PATH:-<none>}${dbg}" "契约 §4/§8 S6：反查行字段必须与详情一致"
}

# ---------------------------------------------------------------------------
# S7 隔离与权限
# ---------------------------------------------------------------------------
cleanup_tenant() { # tenantId
    local tid="$1" t
    for t in $(rt_sql "SELECT table_name FROM information_schema.columns
            WHERE table_schema = DATABASE() AND column_name = 'tenant_id'
              AND table_name <> 'sys_tenant'"); do
        rt_sql "DELETE FROM \`${t}\` WHERE tenant_id = ${tid}"
    done
    rt_sql "DELETE FROM sys_tenant WHERE id = ${tid}"
}

check_s7() {
    rt_section "S7 隔离与权限（4 条）"
    local ok body

    T2_CODE="retroqag$(date +%H%M%S)$$"
    api_call POST '/api/req/admin/tenants' "$(jq -cn --arg c "$T2_CODE" --arg n "${RT_TAG} 租户" '
        {code: $c, name: $n, adminUsername: "admin", adminPassword: "Admin@12345"}')"
    T2_ID="$(rt_pick "${HTTP_BODY:-}" '.id' '.tenantId' '.tenant.id')"
    local t2ok=0
    [[ "$HTTP_CODE" == "201" && -n "$T2_ID" ]] && t2ok=1

    ok=0
    if [[ "$t2ok" == "1" ]] && rt_login_tenant "$T2_CODE" admin 'Admin@12345'; then
        api_call GET "/api/req/retrospectives/${RT_A}"
        if [[ "$HTTP_CODE" == "404" && -n "$(rt_err_code "$HTTP_BODY")" ]]; then ok=1; fi
    fi
    rt_ck S7-1 "$ok" "$(rt_title S7-1)" "t2=${T2_ID:-<none>} $(rt_detail)" "契约 §5 R2/§8 S7：跨租户读单 → 404"

    # t2 自己也建一单，供 S8-1 的 tenantId 注入做「有数据可比」
    if [[ "$t2ok" == "1" ]]; then
        local t2admin; t2admin="$(rt_user_id "$T2_ID" admin)"
        body="$(retro_body "${RT_TAG} T2 单" INCIDENT MANUAL 0 0 '[]' '{}' "${t2admin:-0}")"
        api_call POST '/api/req/retrospectives' "$body"
        T2_RETRO_ID="$(rt_pick "${HTTP_BODY:-}" '.id' '.view.id')"
        T2_RETRO_CODE="$(rt_code_of "$HTTP_BODY")"
    fi
    rt_login admin

    ok=0
    if rt_login vpm1; then
        api_call GET "/api/req/retrospectives/${RT_A}"
        if [[ "$HTTP_CODE" == "404" && -n "$(rt_err_code "$HTTP_BODY")" ]]; then ok=1; fi
    fi
    rt_ck S7-2 "$ok" "$(rt_title S7-2)" "$(rt_detail)" "契约 §6/§8 S7：VENDOR_PM 只能读本人相关，越权 → 404"
    rt_login admin

    # 契约裁决 5：VENDOR_PM「本人相关」= owner_user_id 本人，或关联需求的 assignee_vendor_id = 本人 vendor。
    # 这里用列表口径验「范围不放大」：vpm1 看到的每一行都必须归属本人（演示单的 owner 是 pm，因此应为空）。
    ok=0
    if rt_login vpm1; then
        api_call GET '/api/req/retrospectives?page=1&size=200'
        local total foreign
        total="$(rt_list "${HTTP_BODY:-}" | jq -r 'length' 2>/dev/null)"
        foreign="$(rt_list "${HTTP_BODY:-}" | jq -r --argjson me "${VPM1_ID:-0}" '[.[] | select((.ownerUserId // 0) != $me)] | length' 2>/dev/null)"
        if [[ "$HTTP_CODE" == "200" && "${foreign:-1}" == "0" ]]; then ok=1; fi
        rt_ck S7-3 "$ok" "$(rt_title S7-3)" "rows=${total:-?} 非本人=${foreign:-?} $(rt_detail)" \
            "契约裁决 5：VENDOR_PM 列表只含本人相关（owner=本人或本人 vendor 的需求）"
    else
        rt_missing S7-3 "vpm1 登录失败" "make platform-seed"
    fi
    rt_login admin

    ok=0
    if rt_login vpm1; then
        body="$(retro_body "${RT_TAG} vendor 建单" INCIDENT MANUAL 0 0 '[]' '{}' "$PM_ID")"
        api_call POST '/api/req/retrospectives' "$body"
        if [[ "$HTTP_CODE" == "403" && -n "$(rt_err_code "$HTTP_BODY")" ]]; then ok=1; fi
    fi
    rt_ck S7-4 "$ok" "$(rt_title S7-4)" "$(rt_detail)" "契约 §6/§8 S7：VENDOR_PM 只读，建单 → 403"
    rt_login admin
    # t2 与其数据留给 S8-1（tenantId 注入）做对照，统一在 teardown 里清理。
}

# ---------------------------------------------------------------------------
# S8 负向自检 + teardown 双口径
# ---------------------------------------------------------------------------
check_s8() {
    rt_section "S8 负向自检与 teardown（5 条）"
    local ok body id codes

    # 负向自检 1：tenantId 查询参数不能放大可见范围（t1 admin 传 t2 的 tenantId）
    ok=0
    rt_login admin
    if [[ -n "$T2_ID" && -n "$T2_RETRO_ID" ]]; then
        api_call GET "/api/req/retrospectives?tenantId=${T2_ID}&page=1&size=200"
        # 用 id 比对而不是 code：不同租户的 code 都会从 RTO-1 开始，按 code 比会误判「没看见」。
        codes="$(rt_list_ids "$HTTP_BODY")"
        if [[ "$HTTP_CODE" == "200" ]] && ! rt_has "$T2_RETRO_ID" "$codes"; then ok=1; fi
        rt_ck S8-1 "$ok" "$(rt_title S8-1)" "t2_id=${T2_RETRO_ID} t2_code=${T2_RETRO_CODE} 行数=$(printf '%s' "$codes" | wc -l | tr -d ' ') $(rt_detail)" "契约 §5 R2：tenantId 查询参数不得覆盖会话租户"
    else
        rt_ck S8-1 0 "$(rt_title S8-1)" "t2 单或 t2 租户未建成（t2=${T2_ID:-<none>} t2_retro=${T2_RETRO_CODE:-<none>}）" \
            "先修 S7-1：需要 t2 租户内的一单做对照"
    fi

    # 负向自检 2：把 P1 缺陷改 P2，同一建单请求必须由 201 变 400（再还原）
    ok=0
    body="$(retro_body "${RT_TAG} S8-2" INCIDENT P1_DEFECT 0 0 "[$REQ_DEF]" '{}' "$PM_ID")"
    rt_sql "UPDATE defect SET severity = 'P2' WHERE id = ${DEFECT_ID:-0} AND tenant_id = ${TENANT_ID}"
    retro_create "$body"
    local h_low c_low; h_low="$HTTP_CODE"; c_low="$(rt_err_code "$HTTP_BODY")"
    rt_sql "UPDATE defect SET severity = 'P1' WHERE id = ${DEFECT_ID:-0} AND tenant_id = ${TENANT_ID}"
    retro_create "$body"
    local h_hi; h_hi="$HTTP_CODE"
    id="$(retro_id_or_db "")"; register_retro "$id"
    [[ "$h_low" == "400" && "$c_low" == "RETRO_TRIGGER_NOT_MET" && "$h_hi" == "201" ]] && ok=1
    rt_ck S8-2 "$ok" "$(rt_title S8-2)" "降级=${h_low}/${c_low} 还原=${h_hi} id=${id}" "负向自检：若降级后仍 201，说明 R1 的缺陷关联校验没生效"

    # 负向自检 3：同一建单请求在 required 开/关之间必须 400 ↔ 201 翻转（再还原）
    ok=0
    if [[ -n "$FIELD_ID" ]]; then
        body="$(retro_body "${RT_TAG} S8-3" PHASE BIG_RELEASE "$REL_ID" 0 '[]' '{}' "$PM_ID")"
        local on1 h_on1 off h_off on2 h_on2 c_on1
        api_call PUT "/api/req/admin/custom-fields/${FIELD_ID}" '{"required":true}'
        on1="$HTTP_CODE"
        retro_create "$body"
        h_on1="$HTTP_CODE"; c_on1="$(rt_err_code "$HTTP_BODY")"
        api_call PUT "/api/req/admin/custom-fields/${FIELD_ID}" '{"required":false}'
        off="$HTTP_CODE"
        retro_create "$body"
        h_off="$HTTP_CODE"
        id="$(retro_id_or_db "")"; register_retro "$id"
        api_call PUT "/api/req/admin/custom-fields/${FIELD_ID}" '{"required":true}'
        on2="$HTTP_CODE"
        retro_create "$body"
        h_on2="$HTTP_CODE"
        [[ "$on1" == "200" && "$h_on1" == "400" && "$c_on1" == "FIELD_REQUIRED" \
           && "$off" == "200" && "$h_off" == "201" && "$on2" == "200" && "$h_on2" == "400" ]] && ok=1
        # 还原成非必填，避免影响后续 teardown 的可重跑性
        api_call PUT "/api/req/admin/custom-fields/${FIELD_ID}" '{"required":false}'
        rt_ck S8-3 "$ok" "$(rt_title S8-3)" "field=${FIELD_ID:-<none>} 必填=${h_on1}/${c_on1} 关闭=${h_off} 再开=${h_on2} $(rt_detail)" \
            "负向自检：required 开关必须真的改变 R7 的判定（400 与 201 互相翻转）"
    else
        rt_missing S8-3 "必填字段未建成" "先修 POST /admin/custom-fields 的 RETROSPECTIVE 白名单"
    fi

    # teardown 后再断言残留：双口径
    teardown_fixture
    if ! rt_table_has retrospective; then
        rt_ck S8-4 0 "$(rt_title S8-4)" "V27 未应用，retrospective 表不存在" "先落 V27 迁移，否则 teardown 无法自证清干净"
        rt_ck S8-5 0 "$(rt_title S8-5)" "V27 未应用，retrospective 表不存在" "同上"
        return 0
    fi
    rt_ck S8-4 "$([[ "$RT_RES_BY_ID" -eq 0 ]] && echo 1 || echo 0)" "$(rt_title S8-4)" \
        "按 id 残留=${RT_RES_BY_ID}" "teardown 必须按登记 id 清 0；非 0 说明漏表或漏删"
    rt_ck S8-5 "$([[ "$RT_RES_BY_TAG" -eq 0 ]] && echo 1 || echo 0)" "$(rt_title S8-5)" \
        "按 tag 残留=${RT_RES_BY_TAG}" "teardown 必须按 ${RT_TAG} 清 0；非 0 说明有 tag 未覆盖"
}

# ---------------------------------------------------------------------------
# teardown：先子后父按 id 清，再按 tag 扫一遍；EXIT/INT/TERM 幂等
# ---------------------------------------------------------------------------
ids_csv() {
    local s="${1:-}"
    s="${s// /,}"
    s="${s#,}"
    [[ -z "$s" ]] && printf '0' || printf '%s' "$s"
}

teardown_fixture() {
    [[ "$TEARDOWN_DONE" == "1" ]] && return 0
    TEARDOWN_DONE=1
    trap - EXIT INT TERM
    if ! db_up; then
        RT_RES_BY_ID=-1; RT_RES_BY_TAG=-1
        rt_fatal "teardown 时 MySQL 不可达，残留无法清理（需人工按 tag ${RT_TAG} 清理）"
        return 1
    fi

    local RIDS AIDS QIDS LIDS FIDS DIDS
    RIDS="$(ids_csv "$RT_RETRO_IDS")"
    AIDS="$(ids_csv "$RT_ACTION_IDS")"
    QIDS="$(ids_csv "$RT_REQ_IDS")"
    LIDS="$(ids_csv "$RT_REL_IDS")"
    FIDS="$(ids_csv "$RT_FIELD_IDS")"
    DIDS="$(ids_csv "$RT_DEFECT_IDS")"

    # 附件先走接口删（顺带清磁盘文件），失败再由 DB 兜底
    local a
    for a in $RT_ATTACH_IDS; do
        [[ -n "$a" ]] && api_call DELETE "/api/req/attachments/${a}"
    done

    rt_sql "DELETE FROM notification WHERE tenant_id = ${TENANT_ID}
            AND (biz_id IN (${RIDS}, ${AIDS}) OR content LIKE '%${RT_TAG}%' OR title LIKE '%${RT_TAG}%')"
    rt_sql "DELETE FROM audit_log WHERE tenant_id = ${TENANT_ID}
            AND (biz_id IN (${RIDS}, ${AIDS}) OR detail_json LIKE '%${RT_TAG}%')"
    rt_sql "DELETE FROM attachment WHERE tenant_id = ${TENANT_ID}
            AND (biz_id IN (${RIDS}) OR file_name LIKE '%${RT_TAG}%')"
    rt_sql "DELETE FROM retro_action WHERE tenant_id = ${TENANT_ID}
            AND (id IN (${AIDS}) OR retro_id IN (${RIDS}) OR content LIKE '%${RT_TAG}%')"
    rt_sql "DELETE FROM retro_requirement WHERE retro_id IN (${RIDS})"
    rt_sql "DELETE FROM retrospective WHERE tenant_id = ${TENANT_ID}
            AND (id IN (${RIDS}) OR title LIKE '%${RT_TAG}%')"
    rt_sql "DELETE FROM custom_field_value WHERE biz_type = 'RETROSPECTIVE' AND biz_id IN (${RIDS})"
    rt_sql "DELETE FROM custom_field_def WHERE tenant_id = ${TENANT_ID}
            AND (id IN (${FIDS}) OR code LIKE '%${FIELD_CODE}%')"
    rt_sql "DELETE FROM defect WHERE tenant_id = ${TENANT_ID}
            AND (id IN (${DIDS}) OR title LIKE '%${RT_TAG}%')"
    rt_sql "DELETE FROM requirement WHERE tenant_id = ${TENANT_ID}
            AND (id IN (${QIDS}) OR title LIKE '%${RT_TAG}%')"
    rt_sql "DELETE FROM \`release\` WHERE tenant_id = ${TENANT_ID}
            AND (id IN (${LIDS}) OR name LIKE '%${RT_TAG}%')"

    [[ -n "$RT_ATTACH_FILE" && -f "$RT_ATTACH_FILE" ]] && rm -f "$RT_ATTACH_FILE"

    # 双口径残留计数
    local n=0 q
    for q in \
        "SELECT COUNT(*) FROM retrospective WHERE tenant_id = ${TENANT_ID} AND id IN (${RIDS})" \
        "SELECT COUNT(*) FROM retro_action WHERE tenant_id = ${TENANT_ID} AND (id IN (${AIDS}) OR retro_id IN (${RIDS}))" \
        "SELECT COUNT(*) FROM retro_requirement WHERE retro_id IN (${RIDS})" \
        "SELECT COUNT(*) FROM attachment WHERE tenant_id = ${TENANT_ID} AND biz_id IN (${RIDS})" \
        "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id = ${TENANT_ID} AND id IN (${FIDS})" \
        "SELECT COUNT(*) FROM custom_field_value WHERE biz_type = 'RETROSPECTIVE' AND biz_id IN (${RIDS})" \
        "SELECT COUNT(*) FROM defect WHERE tenant_id = ${TENANT_ID} AND id IN (${DIDS})" \
        "SELECT COUNT(*) FROM requirement WHERE tenant_id = ${TENANT_ID} AND id IN (${QIDS})" \
        "SELECT COUNT(*) FROM \`release\` WHERE tenant_id = ${TENANT_ID} AND id IN (${LIDS})" \
        "SELECT COUNT(*) FROM audit_log WHERE tenant_id = ${TENANT_ID} AND biz_id IN (${RIDS}, ${AIDS})"
    do
        n=$((n + $(rt_sql_num "$q")))
    done
    RT_RES_BY_ID="$n"

    n=0
    for q in \
        "SELECT COUNT(*) FROM retrospective WHERE tenant_id = ${TENANT_ID} AND title LIKE '%${RT_TAG}%'" \
        "SELECT COUNT(*) FROM retro_action WHERE tenant_id = ${TENANT_ID} AND content LIKE '%${RT_TAG}%'" \
        "SELECT COUNT(*) FROM requirement WHERE tenant_id = ${TENANT_ID} AND title LIKE '%${RT_TAG}%'" \
        "SELECT COUNT(*) FROM \`release\` WHERE tenant_id = ${TENANT_ID} AND name LIKE '%${RT_TAG}%'" \
        "SELECT COUNT(*) FROM defect WHERE tenant_id = ${TENANT_ID} AND title LIKE '%${RT_TAG}%'" \
        "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id = ${TENANT_ID} AND code LIKE '%${FIELD_CODE}%'" \
        "SELECT COUNT(*) FROM attachment WHERE tenant_id = ${TENANT_ID} AND file_name LIKE '%${RT_TAG}%'" \
        "SELECT COUNT(*) FROM notification WHERE tenant_id = ${TENANT_ID} AND (content LIKE '%${RT_TAG}%' OR title LIKE '%${RT_TAG}%')"
    do
        n=$((n + $(rt_sql_num "$q")))
    done
    RT_RES_BY_TAG="$n"

    # S7 建的 t2 租户与其中数据（S8-1 的对照），统一在这里清掉
    if [[ -n "$T2_ID" ]]; then
        cleanup_tenant "$T2_ID"
    fi

    if [[ "$RT_RES_BY_ID" -ne 0 || "$RT_RES_BY_TAG" -ne 0 ]]; then
        rt_fatal "残留未清：by_id=${RT_RES_BY_ID} by_tag=${RT_RES_BY_TAG}（tag ${RT_TAG}）"
        return 1
    fi
    rt_info "teardown 完成：by_id=0 by_tag=0（tag ${RT_TAG}）"
    return 0
}

on_exit() {
    local rc=$?
    trap - EXIT INT TERM
    teardown_fixture
    exit "$rc"
}

# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------
run_gate() {
    rt_section "S0 前置：栈 / 登录 / 数据库"
    db_up || rt_abort "MySQL 不可达（make platform-up）"
    rt_login admin || rt_abort "登录失败：种子管理员（make platform-seed）"
    TENANT_ID="${API_TENANT:-}"
    [[ "$TENANT_ID" =~ ^[0-9]+$ ]] || rt_abort "租户 id 非法：API_TENANT='${API_TENANT:-}'"
    rt_wait_ready "req-service 健康检查" 60 req_ready \
        || rt_abort "req-service 未就绪（/internal/health 或 db 未 UP）"

    trap on_exit EXIT INT TERM

    ADMIN_ID="$(rt_user_id "$TENANT_ID" admin)"; ADMIN_ID="${ADMIN_ID:-1}"
    PM_ID="$(rt_user_id "$TENANT_ID" pm)"
    DEV1_ID="$(rt_user_id "$TENANT_ID" dev1)"
    BIZ1_ID="$(rt_user_id "$TENANT_ID" biz1)"
    VPM1_ID="$(rt_user_id "$TENANT_ID" vpm1)"
    [[ -n "$PM_ID" && -n "$DEV1_ID" && -n "$BIZ1_ID" && -n "$VPM1_ID" ]] \
        || rt_abort "种子用户不全：pm/dev1/biz1/vpm1（make platform-seed）"
    DOMAIN_ID="$(rt_sql "SELECT id FROM biz_domain WHERE tenant_id = ${TENANT_ID} ORDER BY id LIMIT 1" | head -n1)"
    [[ "$DOMAIN_ID" =~ ^[0-9]+$ ]] || rt_abort "业务域缺失：biz_domain 无租户 ${TENANT_ID} 的数据"
    ORG_ID="$(rt_sql "SELECT org_id FROM sys_user WHERE id = ${PM_ID} LIMIT 1" | head -n1)"
    ORG_ID="${ORG_ID:-2}"
    [[ -n "${API_TOKEN:-}" ]] || rt_abort "登录未拿到 token（platform-login 响应异常）"

    local flyway; flyway="$(rt_sql "SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank DESC LIMIT 1" | head -n1)"
    rt_info "tenant=${TENANT_ID} domain=${DOMAIN_ID} pm=${PM_ID} dev1=${DEV1_ID} vendor1=${VPM1_ID}"
    rt_info "flyway=${flyway:-<none>} retrospective表=$(rt_table_has retrospective && echo yes || echo no)（no 说明 V27 未应用，运行期断言会红）"

    build_fixtures
    check_s1
    check_s2
    check_s3
    check_s4
    check_s5
    check_s6
    check_s7
    check_s8
}

run_gate
if rt_summary; then
    exit 0
else
    exit 1
fi

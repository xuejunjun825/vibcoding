#!/usr/bin/env bash
# custom-field-verify.sh — R50「自定义字段体系」门禁。
#
# 契约：docs/teamflow/DESIGN-CUSTOM-FIELDS.md §3（V26 两表）、§4（7 个接口）、§5（R1–R8 错误码）、
#       §7（演示数据）、§8（验收 S1–S8）、§9（计数同步）。
#
# 46 条断言，八段（编号前缀 = 验收段，执行顺序 = 打印顺序）：
#   S1 定义管理（10）      6 种 bizType × 7 种 valueType 建定义 201；非法 bizType/valueType/缺选项/code 格式
#                          → 400 对应码；同 (bizType,code) 重复 409 DUPLICATE_FIELD_CODE；
#                          code/valueType/bizType 不可改 IMMUTABLE_FIELD_PROPERTY；禁用后写值 400 FIELD_DISABLED；
#                          删定义级联删值（200/204 + DB 双 0）；
#   S2 生效集（5）        §7 三个演示字段、sortNo 升序、带 projectId 只回本项目+租户级、同 code 项目级覆盖、
#                          禁用字段不出现（启用回来）；
#   S3 值写入（9）        7 类型全量写入并按 §3.2 列落库；全量替换删旧值；必填缺失 400 FIELD_REQUIRED；
#                          NUMBER/DATE 类型不符 400 FIELD_TYPE_MISMATCH；USER 不存在 400 FIELD_USER_NOT_FOUND；
#                          SELECT 非法选项 400 FIELD_OPTION_INVALID；MULTI_SELECT 保序去重；空列表清空；
#   S4 四处同源（4）      详情 == values 接口；列表行 == 详情；导出 CSV 末尾列头=code 顺序=sortNo 且值同源；
#                          列表 20 行只发 ≤1 次 custom_field_value 查询（performance_schema digest 计数）；
#   S5 列表筛选（5）      cf_<code> / __in / __gte 与 SQL 真值集合相等且逐行值自洽；与既有筛选 AND 叠加；
#                          未知 code → 400 FIELD_NOT_FOUND；
#   S6 审批必填（3）      RELEASE 必填字段未填 → 发布单 submit 400 FIELD_REQUIRED；填后不再报必填
#                          （200 或准入 409，§8 S7 允许 409/200）；
#                          发布单详情/审批快照能读到该只读值；
#   S7 隔离与权限（4）    受限账号（vpm1/vendor2/dev1，按「列表看不到 + 详情 404」取证）读写越权 → 业务 404；
#                          t2 跨租户 404 且看不到 t1 定义；
#                          custom_field.manage：dev1/qa1/vpm1 → 403、admin/tl1(PMO) → 201；
#   S8 自检与回退（6）    总数 ≥30、负向自检①②③、回退（删定义后生效集与筛选同时失效）、
#                          teardown 按 id/按 tag 双口径残留 0。
#
# 用法：
#   bash scripts/custom-field-verify.sh                 # 全量（需 make platform-up && platform-seed && platform-demo-reset）
#   bash scripts/custom-field-verify.sh --dry-run       # 不联网，只打印 46 条断言（清单自检）
#   bash scripts/custom-field-verify.sh --static-only   # 只跑不需要后端的静态自检（语法/清单/常量/约束）
#   NO_NET=1 bash scripts/custom-field-verify.sh        # 同 --dry-run
#
# 约定（与 project-model-verify / baseline-verify / editability-verify 一致）：
#   - 脚本自声明清单 CUSTOM_FIELD_MANIFEST；每条断言登记且只执行一次，结尾打印
#     `CUSTOM_FIELD_TOTAL=<清单条数> PASS=<n> FAIL=<n>`；FAIL>0 或清单有漏执行 → 退出码 1；
#   - 登录只用 scripts/lib/gate-fixture.sh 的 gate_login_as，不用 gate_fixture_begin/end（那会整租户 reset）；
#   - 每轮自造夹具（定义/需求/版本/发布单/ t2 租户全带 GATE_TAG 或 TAG_NUM）：API 建 + DB 兜底直插；
#     结尾 teardown 只按本轮 id / tag 精确删，并按「按 id」「按 tag」双口径断言残留 0；
#   - 演示数据只由 S2-1 只读校验，teardown 不碰演示行；
#   - 后端可能尚未落地：每条断言先看 HTTP 码，404/000 记 FAIL 并指出「接口未就绪」，
#     绝不 unbound variable / jq 崩掉，更不降级成 WARN；
#   - 禁止 `sleep` 掩盖未就绪：就绪一律走 cf_wait_ready 条件轮询（超时打印哪一步没就绪）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=lib.sh
source "${ROOT}/scripts/lib.sh"
# shellcheck source=lib/gate-fixture.sh
source "${ROOT}/scripts/lib/gate-fixture.sh"
# shellcheck source=tests/customfield/_lib.sh
source "${ROOT}/scripts/tests/customfield/_lib.sh"
set +e

MODE="full"
case "${1:-}" in
    --dry-run | --offline) MODE="dry" ;;
    --static-only) MODE="static" ;;
    -h | --help)
        sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
        exit 0
        ;;
    "") ;;
    *)
        printf '未知参数: %s（可用：--dry-run / --static-only / --help）\n' "$1" >&2
        exit 64
        ;;
esac
if [[ "${NO_NET:-0}" == "1" ]]; then MODE="dry"; fi

# --------------------------------------------------------------------------- 断言清单
# 格式：编号|标题。编号唯一；执行顺序与清单顺序一致；少跑/多跑/重复都会在结尾被清点。
CUSTOM_FIELD_MANIFEST=(
    "S1-1|定义管理：6 种 bizType 各建 1 条定义 → 全部 201 且 DB 行存在（§3.1 白名单）"
    "S1-2|定义管理：7 种 valueType 各建 1 条 → 全部 201、value_type 落库一致、SELECT/MULTI 带选项"
    "S1-3|非法 bizType → 400 INVALID_BIZ_TYPE（不是 500，也不是静默落库）"
    "S1-4|非法 valueType → 400 INVALID_FIELD_TYPE"
    "S1-5|SELECT 缺 options / 选项重复 → 400 INVALID_OPTIONS（两条路径都要拦住）"
    "S1-6|code 格式非法（数字开头/大写/超长）→ 400 INVALID_FIELD_CODE"
    "S1-7|同 (bizType, code) 重复 → 409 DUPLICATE_FIELD_CODE"
    "S1-8|不可变属性：code/valueType/bizType 改任一 → IMMUTABLE_FIELD_PROPERTY（§5 R2）"
    "S1-9|禁用后写值 → 400 FIELD_DISABLED，且 enabled=false 仍可查回定义（§5 R5）"
    "S1-10|删除定义级联删值：200/204 + DB 定义 0 行、值 0 行（§4 DELETE）"
    "S2-1|生效集：§7 三个租户级演示字段都在（cost_center / impact_systems 多选 / go_live_window 日期）"
    "S2-2|生效集按 sortNo 升序：返回顺序的 DB sort_no 单调不减，且集合与 enabled 定义一致"
    "S2-3|生效集带 projectId：只含该项目的项目级 + 租户级，别的项目的项目级字段不出现"
    "S2-4|生效集覆盖语义：同 code 项目级覆盖租户级（§5 R6），无项目头只返回租户级"
    "S2-5|生效集：禁用字段不出现，重新启用后回来（与 S1-9 同一禁用开关）"
    "S3-1|值写入：7 种类型一次全量写入 → 2xx，DB 8 行（7 值 + 必填），按 §3.2 列口径落库"
    "S3-2|全量替换：第二次 PUT 只带 1 个字段 → 旧值行被删、DB 只剩 1 行（不是 upsert 叠加）"
    "S3-3|必填缺失被拦：400 FIELD_REQUIRED（写入期或审批期任一命中，实际里打印哪条路径）"
    "S3-4|NUMBER 传 \"abc\" → 400 FIELD_TYPE_MISMATCH"
    "S3-5|DATE 传 \"2026-13-01\" → 400 FIELD_TYPE_MISMATCH（不是静默落成空）"
    "S3-6|USER 传不存在的用户 id → 400 FIELD_USER_NOT_FOUND"
    "S3-7|SELECT 传非法选项 → 400 FIELD_OPTION_INVALID"
    "S3-8|MULTI_SELECT 保序去重：传 [ERP,WMS,ERP] → 读回 [ERP,WMS]"
    "S3-9|空列表清空值：MULTI_SELECT 传 [] → 该字段值行被删，同实体其他字段保留"
    "S4-1|四处同源①：详情 customFields == GET /custom-fields/values（逐字段签名相等）"
    "S4-2|四处同源②：列表行 customFields == 详情（同一条需求，逐字段签名相等）"
    "S4-3|四处同源③：导出 CSV 末尾追加列、列头=code、顺序=sortNo、行值与详情相等"
    "S4-4|批量口径：列表 20 行只发 ≤1 次 custom_field_value 查询（performance_schema digest 计数）"
    "S5-1|筛选 cf_<code>=v：结果集合与 SQL 真值相等，且每行该字段值 = v（真值比对，不只看条数）"
    "S5-2|筛选 cf_<code>__in=a,b：结果集合与 SQL 真值相等，且每行值 ∈ {a,b}"
    "S5-3|筛选 cf_<code>__gte=n：结果集合与 SQL 真值相等（NUMBER 数值比较）"
    "S5-4|筛选与既有筛选 AND 叠加：status + cf_ 的结果 = 两条真值的交集（且 ⊆ 单条件结果）"
    "S5-5|筛选未知 code：cf_<不存在> → 400 FIELD_NOT_FOUND（不静默忽略成全部）"
    "S6-1|审批必填：RELEASE/DEPLOY_ORDER 必填字段未填 → 发布单 submit 400 FIELD_REQUIRED"
    "S6-2|审批必填：同一发布单填上该字段后 submit 不再报 FIELD_REQUIRED（200 或准入 409，§8 S7）"
    "S6-3|审批可见：发布单详情能读到该字段的只读值，与写入值一致"
    "S7-1|隔离：受限账号（vpm1/vendor2/dev1）读范围外需求的值 → 业务 404（不是 403，不泄露存在性）"
    "S7-2|隔离：受限账号写范围外需求的值 → 业务 404（写入同样不能越权）"
    "S7-3|隔离：t2 跨租户读 t1 的值/定义 → 业务 404，且 t1 定义不出现在 t2 列表"
    "S7-4|权限：custom_field.manage —— dev1/qa1/vpm1 → 403，admin/tl1(PMO) → 201"
    "S8-1|自检：本轮断言总数 ≥30（清单条数为准，少一条都不算过）"
    "S8-2|负向自检①：非法 bizType 必须 400（不是 500、不是 201）——换新 code 再打一次"
    "S8-3|负向自检②：必填拦截确实拦住（同一需求填值后 submit → 200）"
    "S8-4|负向自检③：隔离可见性判据把可见范围改大必须变红（判据非永真）"
    "S8-5|回退：删除定义后生效集不再含该 code，且按该 code 筛选 → 400 FIELD_NOT_FOUND"
    "S8-6|收尾：teardown 后按 id 与按 tag 双口径残留均为 0"
)
cf_manifest_parse

# --------------------------------------------------------------------------- 离线 / 静态自检

if [[ "${MODE}" == "dry" ]]; then
    cf_dry_run
    exit 0
fi

if [[ "${MODE}" == "static" ]]; then
    ST_N=0
    ST_PASS=0
    ST_FAIL=0
    st_ck() { # <编号> <1|0> <标题> [实际] [修复]
        ST_N=$((ST_N + 1))
        if [[ "$2" == "1" ]]; then
            ST_PASS=$((ST_PASS + 1))
            printf 'PASS [%02d] %-6s %s\n' "${ST_N}" "$1" "$3"
        else
            ST_FAIL=$((ST_FAIL + 1))
            printf 'FAIL [%02d] %-6s %s\n' "${ST_N}" "$1" "$3"
            printf '     实际: %s\n' "${4:-<空>}"
            printf '     修复: %s\n' "${5:-见 docs/teamflow/DESIGN-CUSTOM-FIELDS.md §8}"
        fi
    }
    printf 'CUSTOM_FIELD_VERIFY_MODE=static\n'
    CF_LIB="${ROOT}/scripts/tests/customfield/_lib.sh"

    if bash -n "${BASH_SOURCE[0]}" >/dev/null 2>&1 && bash -n "${CF_LIB}" >/dev/null 2>&1; then
        st_ck S1 1 "脚本语法：bash -n custom-field-verify.sh 与 tests/customfield/_lib.sh 通过"
    else
        st_ck S1 0 "脚本语法：bash -n 失败" \
            "$(bash -n "${BASH_SOURCE[0]}" 2>&1 | head -n3)$(bash -n "${CF_LIB}" 2>&1 | head -n3)" \
            "先修语法：bash -n scripts/custom-field-verify.sh"
    fi

    if (( ${#CF_M_IDS[@]} >= CF_MIN_ASSERTIONS )); then
        st_ck S2 1 "清单：断言 ${#CF_M_IDS[@]} 条 ≥ ${CF_MIN_ASSERTIONS} 条"
    else
        st_ck S2 0 "清单：断言不足 ${CF_MIN_ASSERTIONS} 条" "实际 ${#CF_M_IDS[@]} 条" \
            "CUSTOM_FIELD_MANIFEST 至少登记 ${CF_MIN_ASSERTIONS} 条"
    fi

    SEG_MISS=""
    for seg in S1 S2 S3 S4 S5 S6 S7 S8; do
        seg_n=0
        for m_id in "${CF_M_IDS[@]}"; do
            case "${m_id}" in ${seg}-*) seg_n=$((seg_n + 1)) ;; esac
        done
        (( seg_n >= 2 )) || SEG_MISS="${SEG_MISS} ${seg}=${seg_n}"
    done
    if [[ -z "${SEG_MISS}" ]]; then
        st_ck S3 1 "分段：S1–S8 八段各 ≥2 条（契约 §8 每段都覆盖）"
    else
        st_ck S3 0 "分段不足（每段至少 2 条）" "${SEG_MISS}" "补齐对应段的断言"
    fi

    DUP=""
    for m_id in "${CF_M_IDS[@]}"; do
        dup_n=0
        for other in "${CF_M_IDS[@]}"; do
            [[ "${m_id}" == "${other}" ]] && dup_n=$((dup_n + 1))
        done
        (( dup_n > 1 )) && DUP="${DUP} ${m_id}"
    done
    if [[ -z "${DUP}" ]]; then
        st_ck S4 1 "编号唯一：${#CF_M_IDS[@]} 条无重复"
    else
        st_ck S4 0 "编号重复" "${DUP}" "每个编号只登记一次"
    fi

    # 编号连续性：每段的编号必须是 1..n 连号，不能跳号（清单被人删掉一条也不会悄悄通过）。
    GAP=""
    for seg in S1 S2 S3 S4 S5 S6 S7 S8; do
        max=0
        for m_id in "${CF_M_IDS[@]}"; do
            case "${m_id}" in ${seg}-*)
                num="${m_id#${seg}-}"
                case "${num}" in '' | *[!0-9]*) GAP="${GAP} ${m_id}" ;; *) (( num > max )) && max=${num} ;; esac
                ;;
            esac
        done
        for ((k = 1; k <= max; k++)); do
            cf_id_known "${seg}-${k}" || GAP="${GAP} ${seg}-${k}(缺)"
        done
    done
    if [[ -z "${GAP}" ]]; then
        st_ck S5 1 "编号连续：S1-1..S1-10 / S2-1..S2-5 / … / S8-1..S8-6 无跳号"
    else
        st_ck S5 0 "编号不连续（跳号会掩盖被删掉的断言）" "${GAP}" "补齐跳号或重排编号"
    fi

    # 常量表：§3.1 白名单（6 bizType × 7 valueType）与 §7 演示口径必须集中在 _lib.sh 顶部。
    CONST_MISS=""
    for key in CF_DEMO_FIELDS_REQ CF_DEMO_REQS CF_FX_REQS CF_MIN_ASSERTIONS; do
        grep -q "readonly ${key}=" "${CF_LIB}" || CONST_MISS="${CONST_MISS} ${key}"
    done
    for kw in cost_center impact_systems go_live_window root_cause_type PRJ-ORD PRJ-VEN-A \
        "REQUIREMENT DEFECT TASK TEST_CASE RELEASE DEPLOY_ORDER" "TEXT TEXTAREA NUMBER DATE SELECT MULTI_SELECT USER"; do
        grep -q -- "${kw}" "${CF_LIB}" || CONST_MISS="${CONST_MISS} ${kw}"
    done
    if [[ -z "${CONST_MISS}" ]]; then
        st_ck S6 1 "常量表：6 bizType / 7 valueType / §7 四个演示 code / 项目 code 均在 _lib.sh 一处定义"
    else
        st_ck S6 0 "常量表缺失或白名单漂移" "${CONST_MISS}" \
            "§3.1 白名单与 §7 演示口径只允许在 tests/customfield/_lib.sh 顶部定义一处"
    fi

    # 禁止裸 sleep：sleep 只许出现在 _lib.sh 的 cf_wait_ready 里（条件轮询），脚本本体不得出现。
    SLEEP_HITS="$(grep -nE '(^|[^_[:alnum:]])sleep[[:space:]]+[0-9]' "${BASH_SOURCE[0]}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    LIB_SLEEP="$(grep -nE '(^|[^_[:alnum:]])sleep[[:space:]]+1' "${CF_LIB}" 2>/dev/null | wc -l | tr -d ' ')"
    if [[ -z "${SLEEP_HITS}" ]] && (( LIB_SLEEP == 1 )); then
        st_ck S7 1 "就绪策略：脚本无裸 sleep，sleep 只出现在 cf_wait_ready（每秒条件探测）"
    else
        st_ck S7 0 "就绪策略：检测到裸 sleep 或轮询原语被改坏" \
            "脚本内: ${SLEEP_HITS:-无}；_lib.sh sleep 行数=${LIB_SLEEP}（期望 1）" \
            "用 cf_wait_ready <步骤> <秒> <探测函数> 轮询就绪，不要 sleep 掩盖"
    fi

    py_word='py'"thon"
    PY_HITS="$(grep -n "${py_word}" "${BASH_SOURCE[0]}" "${CF_LIB}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    if [[ -z "${PY_HITS}" ]]; then
        st_ck S8 1 "约束：scripts/ 不内联 PY 解释器，JSON 一律 jq"
    else
        st_ck S8 0 "约束：检测到内联 PY 解释器" "${PY_HITS}" "改用 jq；仓库禁止 scripts/ 调起 ${py_word}"
    fi

    PRIM_MISS=""
    for fn in cf_ck cf_summary cf_dry_run cf_wait_ready cf_login cf_put cf_get_p cf_same_set \
        cf_seq_eq cf_sig cf_values_get cf_values_put cf_export_csv cf_csv_cells cf_err_code cf_biz_404; do
        grep -q "^${fn}()" "${CF_LIB}" || PRIM_MISS="${PRIM_MISS} ${fn}"
    done
    if [[ -z "${PRIM_MISS}" ]]; then
        st_ck S9 1 "原语齐备：断言/收口/轮询/登录/请求/集合与顺序判据/值读写/导出/CSV 切分 16 个原语都在 _lib.sh"
    else
        st_ck S9 0 "原语缺失" "${PRIM_MISS}" "在 tests/customfield/_lib.sh 补齐"
    fi

    KW_MISS=""
    for kw in INVALID_BIZ_TYPE INVALID_FIELD_TYPE INVALID_OPTIONS INVALID_FIELD_CODE \
        DUPLICATE_FIELD_CODE IMMUTABLE_FIELD_PROPERTY FIELD_DISABLED FIELD_REQUIRED \
        FIELD_TYPE_MISMATCH FIELD_OPTION_INVALID FIELD_USER_NOT_FOUND FIELD_NOT_FOUND \
        custom_field_def custom_field_value custom-fields/effective custom-fields/values \
        X-Project-Id export.csv custom_field.manage; do
        grep -q -- "${kw}" "${BASH_SOURCE[0]}" "${CF_LIB}" || KW_MISS="${KW_MISS} ${kw}"
    done
    if [[ -z "${KW_MISS}" ]]; then
        st_ck S10 1 "契约关键字：12 个错误码 + 两表 + 3 个接口 + 项目头 + 导出 + 动作码，全在脚本里"
    else
        st_ck S10 0 "契约关键字缺失（脚本与契约漂移）" "${KW_MISS}" \
            "把对应验收点的关键字写进断言或修复提示，便于 grep 审计"
    fi

    MK_HIT="$(grep -n '^custom-field-verify:' "${ROOT}/Makefile" 2>/dev/null | head -n1)"
    if [[ -n "${MK_HIT}" ]] && grep -q 'scripts/custom-field-verify.sh' "${ROOT}/Makefile"; then
        st_ck S11 1 "入口：Makefile 有 custom-field-verify 目标且指向本脚本"
    else
        st_ck S11 0 "入口：Makefile 缺 custom-field-verify 目标" "实际: ${MK_HIT:-<无>}" \
            "在 Makefile 末尾加 'custom-field-verify:' + '@./scripts/custom-field-verify.sh'"
    fi

    if [[ -x "${BASH_SOURCE[0]}" ]]; then
        st_ck S12 1 "可执行位：scripts/custom-field-verify.sh 可直接执行"
    else
        st_ck S12 0 "可执行位：脚本没有 +x" "$(ls -l "${BASH_SOURCE[0]}")" \
            "chmod +x scripts/custom-field-verify.sh"
    fi

    # fail-closed：每条断言都必须先判夹具/HTTP，缺了就记 FAIL 而不是崩；收口必须挂 trap。
    FC_MISS=""
    grep -q 'fx_missing()' "${BASH_SOURCE[0]}" || FC_MISS="${FC_MISS} fx_missing"
    (( $(grep -c 'fx_missing ' "${BASH_SOURCE[0]}") >= 10 )) || FC_MISS="${FC_MISS} fx_missing<10处"
    grep -q 'trap on_exit EXIT INT TERM' "${BASH_SOURCE[0]}" || FC_MISS="${FC_MISS} trap"
    grep -q 'cf_abort "MySQL 不可达' "${BASH_SOURCE[0]}" || FC_MISS="${FC_MISS} db_abort"
    grep -q 'cf_summary' "${BASH_SOURCE[0]}" || FC_MISS="${FC_MISS} summary"
    if [[ -z "${FC_MISS}" ]]; then
        st_ck S13 1 "fail-closed：≥10 处夹具守卫 + EXIT/INT/TERM trap + DB 不可达中止 + 收口清点"
    else
        st_ck S13 0 "fail-closed 分支缺失" "${FC_MISS}" "缺夹具时记 FAIL 而不是崩；收口必须有 trap 与 summary"
    fi

    TEARDOWN_MISS=""
    grep -q 'TEARDOWN_DONE' "${BASH_SOURCE[0]}" || TEARDOWN_MISS="${TEARDOWN_MISS} 幂等标记"
    grep -q 'res_by_id' "${BASH_SOURCE[0]}" || TEARDOWN_MISS="${TEARDOWN_MISS} 按id"
    grep -q 'res_by_tag' "${BASH_SOURCE[0]}" || TEARDOWN_MISS="${TEARDOWN_MISS} 按tag"
    grep -q 'LIKE .%${GATE_TAG}%' "${BASH_SOURCE[0]}" || TEARDOWN_MISS="${TEARDOWN_MISS} tag匹配"
    if [[ -z "${TEARDOWN_MISS}" ]]; then
        st_ck S14 1 "teardown：幂等标记 + 按 id 与按 tag 双口径残留计数 + 只删自己造的 GATE_TAG 行"
    else
        st_ck S14 0 "teardown 双口径不完整" "${TEARDOWN_MISS}" \
            "按 id（记录集合）与按 tag（code/name/title LIKE GATE_TAG）各算一次残留，两者都必须 0"
    fi

    NEG_N="$(grep -c '负向自检' "${BASH_SOURCE[0]}" 2>/dev/null)"
    if (( ${NEG_N:-0} >= 3 )); then
        st_ck S15 1 "负向自检：至少 3 条（实际 ${NEG_N} 处）"
    else
        st_ck S15 0 "负向自检不足 3 条" "实际 ${NEG_N:-0} 处" \
            "至少保留「非法 bizType 必须 400」「必填拦截填值后 200」「隔离范围改大必须变红」三类"
    fi

    bar='|'"|"
    short_pat="${bar}[[:space:]]*true"
    SHORT_HITS="$(grep -nE "${short_pat}" "${BASH_SOURCE[0]}" "${CF_LIB}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    WARN_HITS="$(grep -nE '(^|[^_A-Za-z])warn[[:space:]]' "${BASH_SOURCE[0]}" "${CF_LIB}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    if [[ -z "${SHORT_HITS}" && -z "${WARN_HITS}" ]]; then
        st_ck S16 1 "失败策略：无短路容错、无 WARN 降级（失败必须红）"
    else
        st_ck S16 0 "失败策略：检测到短路容错或 WARN 降级" \
            "${SHORT_HITS}${WARN_HITS}" "删除短路容错/WARN；失败走 cf_ck 0 并给实际+修复"
    fi

    # S17：同名函数重复定义会让 bash 静默取「最后一个」——旧实现覆盖新实现，改了半天等于没改。
    DUP_FN="$(grep -oE '^(check_s[0-9]+_[0-9]+|[a-z_]+)\(\) \{' "${BASH_SOURCE[0]}" \
        | sed 's/() {//' | sort | uniq -d | tr '\n' ' ')"
    if [[ -z "${DUP_FN// /}" ]]; then
        st_ck S17 1 "无重复函数定义：check_* 与库函数各只定义一次（bash 取最后一份，重复会静默回退旧实现）"
    else
        st_ck S17 0 "重复函数定义：${DUP_FN}" "" \
            "删掉旧的一份；重复定义不会报错，只会让「最后一个」生效，改新实现等于没改"
    fi

    printf '\nCUSTOM_FIELD_VERIFY_STATIC=%d PASS=%d FAIL=%d\n' "${ST_N}" "${ST_PASS}" "${ST_FAIL}"
    (( ST_FAIL == 0 )) && exit 0
    exit 1
fi

# --------------------------------------------------------------------------- 运行参数

GATE_TAG="CFGATE$(date +%m%d%H%M%S)$$"
export GATE_TAG
TAG_NUM="$(date +%m%d%H%M%S)$$"
TENANT_ID=""
DOMAIN_ID=""
ORG_ID=""
PM_ID=""
U_DEV1=""
U_QA1=""
U_VPM1=""
D_ORD=""
D_VEN=""
# 定义 code（全部带 TAG_NUM，teardown 按 tag 兜底）
C_TXT="cf_txt${TAG_NUM}"
C_AREA="cf_area${TAG_NUM}"
C_NUM="cf_num${TAG_NUM}"
C_DATE="cf_date${TAG_NUM}"
C_SEL="cf_sel${TAG_NUM}"
C_MULTI="cf_multi${TAG_NUM}"
C_USER="cf_user${TAG_NUM}"
C_REQ="cf_req${TAG_NUM}"
C_DIS="cf_dis${TAG_NUM}"
C_DEL="cf_del${TAG_NUM}"
C_GONE="cf_gone${TAG_NUM}"
C_PROJ="cf_proj${TAG_NUM}"
C_OVR="cf_ovr${TAG_NUM}"
C_REL="cf_rel${TAG_NUM}"
C_PERM="cf_perm${TAG_NUM}"
# 定义 id
F_TXT=""
F_NUM=""
F_DATE=""
F_SEL=""
F_MULTI=""
F_USER=""
F_REQ=""
F_DIS=""
F_DEL=""
F_PROJ=""
F_OVR=""
F_OVR_P=""
F_REL_REL=""
F_REL_DEP=""
F_GONE=""
# 需求/版本/发布单/ t2
R1=""
R2=""
R3=""
R4=""
R4_PID=""
R5=""
R6=""
R7=""
R8=""
R1_CODE=""
CR_ID=""
DEP_ID=""
DEP_BIZ=""
DEP_PROBE_LOG=""
INV_ACCT=""
INV_ID=""
INV_VIS_N=""
INV_TOTAL=""
T2_CODE=""
T2_ID=""
RECORDED_FIELDS=""
RECORDED_REQS=""
TEARDOWN_DONE=0
CF_RESIDUE=0
CF_TABLES_OK=0
CF_PS_OK=0
CF_PS_DELTA=""
MK_MODE=""
CR_HTTP=""
CR_LOCK_HTTP=""
CR_STATUS=""
DEP_HTTP=""
SEED_FAILS=""
TMP_CSV="${TMPDIR:-/tmp}/custom-field-${TAG_NUM}.csv"

# --------------------------------------------------------------------------- 小工具

fx_missing() { # <编号> <缺什么> <修复>
    cf_ck "$1" 0 "夹具未就绪：$2" "${3:-先看 [S0 前置] 段：定义创建、需求创建、版本/发布单创建是否成功}"
}

record_fid() { # <定义 id>
    local id="$1"
    [[ -n "${id}" ]] || return 0
    case " ${RECORDED_FIELDS} " in *" ${id} "*) return 0 ;; esac
    RECORDED_FIELDS="${RECORDED_FIELDS} ${id}"
}

record_rid() { # <需求 id>
    local id="$1"
    [[ -n "${id}" ]] || return 0
    case " ${RECORDED_REQS} " in *" ${id} "*) return 0 ;; esac
    RECORDED_REQS="${RECORDED_REQS} ${id}"
}

db_exec() { db_q "$1" >/dev/null 2>&1; }

restore_admin() {
    if ! cf_login admin >/dev/null 2>&1; then
        cf_fatal "还原 admin 登录失败：后续断言会带着别人的 token 跑"
        return 1
    fi
    return 0
}

# 表不在（V26 未应用）时统一记 FAIL 并短路：不要让「表不存在 → 计数 0」伪装成 PASS。
tables_ready() { # <编号>
    if [[ "${CF_TABLES_OK}" == "1" ]]; then
        return 0
    fi
    cf_ck "$1" 0 "custom_field_def/custom_field_value 表不存在（V26 未应用，DB=${PLATFORM_DB_URL}）" \
        "先 make platform-up（Flyway 到 V26），再 make platform-demo-reset 种 §7 演示字段"
    return 1
}

# 建定义：def_create <bizType> <code> <name> <valueType> <required 0|1> <sortNo> [opts-json] [scopeProjectId]
def_create() {
    local biz="$1" code="$2" name="$3" vt="$4" req="$5" sort="$6" opts="${7:-}" scope="${8:-}" body
    body="$(jq -cn --arg b "${biz}" --arg c "${code}" --arg n "${name}" --arg v "${vt}" \
        --argjson r "${req}" --argjson s "${sort}" --arg o "${opts}" --arg sc "${scope}" '
        {bizType:$b, code:$c, name:$n, valueType:$v, required:($r == 1), sortNo:$s}
        + (if $o == "" then {} else {options:($o | fromjson)} end)
        + (if $sc == "" then {} else {scopeProjectId:($sc | tonumber)} end)')"
    cf_admin_create "${body}"
    DC_HTTP="${ADC_HTTP}"
    DC_BODY="${ADC_BODY}"
    DC_ID="${ADC_ID}"
    [[ -n "${DC_ID}" ]] && record_fid "${DC_ID}"
}

# 需求夹具：先走 HTTP（201 是接口契约），失败再 DB 兜底直插（夹具不是断言，创建路径由 S4-2 列表行覆盖）。
mk_req() { # <n> <title>
    local n="$1" title="$2" body sql pid_sql="NULL"
    body="$(jq -cn --arg t "${title}" --argjson d "${DOMAIN_ID:-0}" --argjson p "${D_ORD:-0}" '
        {type:"BUS", title:$t, domainIds:[$d], priority:"P2"}
        + (if $p > 0 then {projectId:$p} else {} end)')"
    cf_post /api/req/requirements "${body}"
    MK_HTTP="${HTTP_CODE}"
    MK_BODY="${HTTP_BODY}"
    MK_ID="$(cf_pick "${MK_BODY}" '.id' '.view.id' '.created.id')"
    case "${MK_ID}" in '' | *[!0-9]*) MK_ID="" ;; esac
    if [[ -z "${MK_ID}" ]]; then
        [[ -n "${D_ORD}" ]] && pid_sql="${D_ORD}"
        sql="INSERT INTO requirement
            (tenant_id, code, type, parent_id, domain_id, origin_org_id, reporter_id, owner_user_id,
             owner_vendor_id, assignee_vendor_id, title, description, priority, status,
             estimate_days, actual_days, release_id, expected_delivery_date,
             created_by, updated_by, version, project_id, product_id, module_id)
            VALUES
            (${TENANT_ID}, 'CF${n}-${TAG_NUM}', 'BUS', NULL, ${DOMAIN_ID}, ${ORG_ID}, ${PM_ID}, ${PM_ID},
             NULL, NULL, '${title}', '自定义字段门禁夹具', 'P2', 'DRAFT',
             0.0, 0.0, NULL, '2026-12-31',
             ${PM_ID}, ${PM_ID}, 0, ${pid_sql}, NULL, NULL);
            SELECT LAST_INSERT_ID();"
        MK_ID="$(db_q "${sql}" | tail -n1)"
        case "${MK_ID}" in '' | *[!0-9]*) MK_ID="" ;; esac
        MK_MODE="sql"
    else
        MK_MODE="http"
    fi
    record_rid "${MK_ID}"
}

mk_release() {
    local name="$1" body sql
    body="$(jq -cn --arg n "${name}" --argjson d "${DOMAIN_ID:-0}" '
        {name:$n, domainId:$d, startDate:"2026-12-01", endDate:"2026-12-31",
         plannedReleaseDate:"2027-01-05", gateMode:"STRICT", releaseLevel:"NORMAL"}')"
    cf_post /api/req/releases "${body}"
    CR_HTTP="${HTTP_CODE}"
    CR_BODY="${HTTP_BODY}"
    CR_ID="$(cf_pick "${CR_BODY}" '.id' '.release.id' '.view.id')"
    case "${CR_ID}" in '' | *[!0-9]*) CR_ID="" ;; esac
    if [[ -z "${CR_ID}" ]]; then
        sql="INSERT INTO \`release\`
            (tenant_id, code, name, domain_id, status, start_date, end_date, planned_release_date,
             gate_mode, created_by, updated_by, version)
            VALUES (${TENANT_ID}, 'CFR${TAG_NUM}', '${name}', ${DOMAIN_ID}, 'PLAN',
                    '2026-12-01', '2026-12-31', '2027-01-05', 'STRICT', ${PM_ID}, ${PM_ID}, 0);
            SELECT LAST_INSERT_ID();"
        CR_ID="$(db_q "${sql}" | tail -n1)"
        case "${CR_ID}" in '' | *[!0-9]*) CR_ID="" ;; esac
    fi
}

mk_deploy() {
    local body sql
    body="$(jq -cn --argjson r "${CR_ID:-0}" --argjson q "${R1:-0}" --argjson o "${PM_ID:-0}" \
        --arg tag "${GATE_TAG}" '
        {releaseId:$r, env:"TEST", windowStart:"2026-12-10T10:00:00+08:00",
         windowEnd:"2026-12-10T12:00:00+08:00", artifactVersion:("cf-" + $tag),
         steps:[{name:"发布", order:1}], rollbackPlan:"回滚", impact:"无", ownerId:$o,
         requirementIds:(if $q > 0 then [$q] else [] end)}')"
    cf_post /api/req/deploy-orders "${body}"
    DEP_HTTP="${HTTP_CODE}"
    DEP_BODY="${HTTP_BODY}"
    DEP_ID="$(cf_pick "${DEP_BODY}" '.id' '.order.id' '.view.id')"
    case "${DEP_ID}" in '' | *[!0-9]*) DEP_ID="" ;; esac
    if [[ -z "${DEP_ID}" && -n "${CR_ID}" ]]; then
        sql="INSERT INTO deploy_order
            (tenant_id, code, release_id, env, window_start, window_end, artifact_version, steps,
             rollback_plan, impact, owner_id, status, version, created_by, updated_by)
            VALUES (${TENANT_ID}, 'CFDO${TAG_NUM}', ${CR_ID}, 'TEST', '2026-12-10 10:00:00',
                    '2026-12-10 12:00:00', 'cf-${TAG_NUM}', '[{\"name\":\"发布\",\"order\":1}]',
                    '回滚', '无', ${PM_ID}, 'DRAFT', 0, ${PM_ID}, ${PM_ID});
            SELECT LAST_INSERT_ID();"
        DEP_ID="$(db_q "${sql}" | tail -n1)"
        case "${DEP_ID}" in '' | *[!0-9]*) DEP_ID="" ;; esac
    fi
}

# 值写入：vals_write <requirementId> <values-json>（bizType 固定 REQUIREMENT）
vals_write() {
    cf_values_put REQUIREMENT "$1" "$2"
    VW_HTTP="${VP_HTTP}"
    VW_BODY="${VP_BODY}"
}

req_detail() { cf_get "/api/req/requirements/$1"; RD_HTTP="${HTTP_CODE}"; RD_BODY="${HTTP_BODY}"; }

list_reqs() { # [query-string，含前导 &]
    cf_get "/api/req/requirements?page=1&size=${CF_PAGE_SIZE}${1:-}"
    LQ_HTTP="${HTTP_CODE}"
    LQ_BODY="${HTTP_BODY}"
}

# 列表里找某条需求（id 命中）的原始行。
row_of() { # <list-body> <id>
    cf_list "$1" | jq -c --argjson id "$2" \
        '.[] | select(((.id // .view.id) | tostring) == ($id | tostring))' 2>/dev/null
}

# 需求行/详情上的 customFields（列表是平铺、详情在 view 里，两者都必须有——这是「四处同源」）。
row_cf() { printf '%s' "${1:-}" | jq -c '(.customFields // .view.customFields // {})' 2>/dev/null; }

# 「同源」判据：先剔掉 null/""/[]，再比较签名。
# 为什么剔：一端可能把生效集里所有 code 都列出来（未填的给 null），另一端只返回有值行；
# 「未填」在两种表示下都等于没有值，不属于同源口径的差异。真差异（一端有值另一端没有）仍会被抓出。
sig_nonempty() { # <values-json> [date-codes]
    local filtered
    filtered="$(printf '%s' "${1:-}" | jq -c \
        'with_entries(select(.value != null and .value != "" and .value != []))' 2>/dev/null)"
    cf_sig "${filtered:-{\}}" "${2:-}"
}

# 生效集里某 code 出现次数 / 某字段值
eff_count() { printf '%s' "${1:-}" | jq -r --arg c "$2" '[((if type == "array" then . else (.items // .list // .rows // .records // .data // []) end) | .[]?) | select((.code // .fieldCode) == $c)] | length' 2>/dev/null; }
# 取字段值：显式区分「缺失」与「值为 false/0」——`// empty` 会把 false 当空，导致
# required=false 被读成 <空>（r50 集成时踩到）。null 仍视为缺失。
eff_field() { printf '%s' "${1:-}" | jq -r --arg c "$2" --arg f "$3" \
    '[((if type == "array" then . else (.items // .list // .rows // .records // .data // []) end) | .[]?) | select((.code // .fieldCode) == $c) | (if has($f) then .[$f] else empty end)] | (.[0] | if . == null then empty else tostring end)' 2>/dev/null; }

# 生效集顺序上每个 code 的 DB sort_no（用于「升序」断言）。
db_sort_no() { cf_sql "SELECT sort_no FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND biz_type='REQUIREMENT' AND code='$1' ORDER BY scope_project_id IS NULL DESC, id LIMIT 1" | head -n1; }

# 租户级 enabled 定义的 code（按 sort_no 升序）——生效集与导出列的期望值。
eff_tenant_codes_db() {
    cf_sql "SELECT code FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND biz_type='REQUIREMENT'
            AND enabled=1 AND scope_project_id IS NULL ORDER BY sort_no, id" | tr '\n' ' '
}

# 全部 DATE 定义的 code（跨源签名比对时把日期裁到 10 位）。
date_codes() { cf_sql "SELECT code FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND value_type='DATE'" | tr '\n' ' '; }

# SQL 真值：某字段满足条件的 demand id 集合（{1} = 字段 id，{2} = 额外 AND 条件）。
truth_ids() {
    cf_sql "SELECT DISTINCT r.id FROM requirement r
            JOIN custom_field_value v ON v.tenant_id=r.tenant_id AND v.biz_type='REQUIREMENT'
                 AND v.biz_id=r.id AND v.field_id=${1:-0}
            WHERE r.tenant_id=${TENANT_ID} ${2:-}" | tr '\n' ' '
}

# 单个字段的库内值（按 §3.2 列口径；多列兜底，见 cf_db_value_rows 的注释）。
db_value_of() { # <reqId> <code>
    cf_sql "SELECT CASE d.value_type
                     WHEN 'NUMBER' THEN COALESCE(CAST(v.value_number AS CHAR),'')
                     WHEN 'DATE' THEN COALESCE(DATE_FORMAT(v.value_date,'%Y-%m-%d'),'')
                     ELSE COALESCE(v.value_text, JSON_UNQUOTE(JSON_EXTRACT(v.value_json,'\$')),
                                   CAST(v.value_number AS CHAR), DATE_FORMAT(v.value_date,'%Y-%m-%d'), '')
                   END
            FROM custom_field_value v JOIN custom_field_def d ON d.id=v.field_id AND d.tenant_id=v.tenant_id
            WHERE v.tenant_id=${TENANT_ID} AND v.biz_type='REQUIREMENT' AND v.biz_id=${1:-0}
              AND d.code='$2' LIMIT 1" | head -n1
}

# --------------------------------------------------------------------------- 前置

if ! db_up; then
    cf_abort "MySQL 不可达（make platform-up）"
fi
if ! cf_wait_ready "req-service /internal/health + GET /api/req/products" 30 cf_backend_ready "make platform-up"; then
    cf_abort "req-service 或 /products 路由未就绪"
fi
if ! cf_login admin; then
    cf_abort "admin 登录失败（t1 / 密码见 gate-fixture.sh）"
fi
TENANT_ID="${API_TENANT}"
case "${TENANT_ID}" in '' | *[!0-9]*) cf_abort "登录响应 tenantId 非数字：${TENANT_ID}" ;; esac

DOMAIN_ID="$(cf_sql "SELECT id FROM biz_domain WHERE tenant_id=${TENANT_ID} AND code='ORD' LIMIT 1" | head -n1)"
ORG_ID="$(cf_sql "SELECT id FROM sys_org WHERE tenant_id=${TENANT_ID} AND type='ROOT' ORDER BY id LIMIT 1" | head -n1)"
PM_ID="$(cf_user_id "${TENANT_ID}" pm)"
U_DEV1="$(cf_user_id "${TENANT_ID}" dev1)"
U_QA1="$(cf_user_id "${TENANT_ID}" qa1)"
U_VPM1="$(cf_user_id "${TENANT_ID}" vpm1)"
MISS_SEED=""
for pair in "DOMAIN_ID:${DOMAIN_ID}" "ORG_ID:${ORG_ID}" "PM_ID:${PM_ID}" "dev1:${U_DEV1}" \
    "qa1:${U_QA1}" "vpm1:${U_VPM1}"; do
    [[ -n "${pair#*:}" ]] || MISS_SEED="${MISS_SEED} ${pair%%:*}"
done
if [[ -n "${MISS_SEED}" ]]; then
    cf_abort "种子缺失（ORD 域 / ROOT 组织 / pm / dev1 / qa1 / vpm1）：${MISS_SEED}"
fi

# 演示项目 id（只读；缺失时对应断言记 FAIL，不中止——后端可能还没跑 demo-reset）。
D_ORD="$(cf_sql "SELECT id FROM project WHERE tenant_id=${TENANT_ID} AND code='${CF_PROJ_ORD}' LIMIT 1" | head -n1)"
D_VEN="$(cf_sql "SELECT id FROM project WHERE tenant_id=${TENANT_ID} AND code='${CF_PROJ_VEN}' LIMIT 1" | head -n1)"

# V26 是否应用：表不在时 db_q 会静默返回空，计数会被误读成 0，所以先判一次。
if cf_table_has custom_field_def && cf_table_has custom_field_value; then
    CF_TABLES_OK=1
fi
if [[ "$(cf_ps_value_selects)" != "" ]]; then
    CF_PS_OK=1
else
    CF_PS_OK=0
fi
cf_info "表 V26：$([[ "${CF_TABLES_OK}" == "1" ]] && printf '已应用' || printf '未应用（本次相关断言将红）')；performance_schema：$([[ "${CF_PS_OK}" == "1" ]] && printf '可观测' || printf '不可观测（S4-4 走结构口径）')"

# --------------------------------------------------------------------------- 夹具

build_fixtures() {
    cf_section "S0 前置：自造夹具（全部带 ${GATE_TAG}）"

    # 租户级 REQUIREMENT 定义：必填/禁用/待删/待回退/项目级/覆盖/发布单必填。
    def_create REQUIREMENT "${C_REQ}" "门禁必填 ${GATE_TAG}" TEXT 1 80
    F_REQ="${DC_ID}"
    cf_info "必填字段 ${C_REQ}：HTTP=${DC_HTTP} id=${F_REQ:-<空>}"

    def_create REQUIREMENT "${C_DIS}" "门禁禁用 ${GATE_TAG}" TEXT 0 100
    F_DIS="${DC_ID}"
    def_create REQUIREMENT "${C_DEL}" "门禁删除 ${GATE_TAG}" TEXT 0 110
    F_DEL="${DC_ID}"
    def_create REQUIREMENT "${C_GONE}" "门禁回退 ${GATE_TAG}" TEXT 0 120
    F_GONE="${DC_ID}"
    def_create REQUIREMENT "${C_OVR}" "租户级覆盖 ${GATE_TAG}" TEXT 0 130
    F_OVR="${DC_ID}"
    if [[ -n "${D_VEN}" ]]; then
        def_create REQUIREMENT "${C_PROJ}" "项目级字段 ${GATE_TAG}" TEXT 0 140 "" "${D_VEN}"
        F_PROJ="${DC_ID}"
    fi
    # §3.1 白名单同时有 RELEASE 与 DEPLOY_ORDER；任务卡说「RELEASE 定必填、发布单 submit 拦」，
    # 两边各建一条同 code 的必填定义，运行期再用写入探测到底发布单挂哪个 bizType（见报告 G5）。
    def_create RELEASE "${C_REL}" "发布必填 ${GATE_TAG}" TEXT 1 150
    F_REL_REL="${DC_ID}"
    def_create DEPLOY_ORDER "${C_REL}" "发布必填 ${GATE_TAG}" TEXT 1 150
    F_REL_DEP="${DC_ID}"
    cf_info "夹具定义：禁用=${F_DIS:-<空>} 待删=${F_DEL:-<空>} 回退=${F_GONE:-<空>} 覆盖=${F_OVR:-<空>} 项目级=${F_PROJ:-<空>} 发布必填=${F_REL_REL:-<空>}/${F_REL_DEP:-<空>}"

    # 8 条需求夹具（S3 写值 / S4 同源 / S5 筛选真值）。
    local i
    for i in 1 2 3 4 5 6 7 8; do
        mk_req "${i}" "CF门禁需求${i} ${GATE_TAG}"
        case "${i}" in
            1) R1="${MK_ID}" ;;
            2) R2="${MK_ID}" ;;
            3) R3="${MK_ID}" ;;
            4) R4="${MK_ID}" ;;
            5) R5="${MK_ID}" ;;
            6) R6="${MK_ID}" ;;
            7) R7="${MK_ID}" ;;
            8) R8="${MK_ID}" ;;
        esac
        cf_info "需求${i}：HTTP=${MK_HTTP} id=${MK_ID:-<空>} 方式=${MK_MODE:-?} body=$(cf_snippet "${MK_BODY}")"
    done
    R1_CODE="$(cf_sql "SELECT code FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R1:-0}" | head -n1)"

    # 版本 + 发布单（S6 审批必填）。
    if [[ -n "${R1}" ]]; then
        mk_release "CF门禁版本 ${GATE_TAG}"
        if [[ -n "${CR_ID}" ]]; then
            db_exec "UPDATE requirement SET release_id=${CR_ID} WHERE tenant_id=${TENANT_ID} AND id=${R1}"
            db_exec "INSERT IGNORE INTO release_requirement (tenant_id, release_id, requirement_id, added_by) VALUES (${TENANT_ID}, ${CR_ID}, ${R1}, ${PM_ID})"
            mk_deploy
            # 发布单 submit 的前提是版本已锁定（PLAN 会 409 RELEASE_NOT_LOCKED），
            # 所以夹具创建完就把版本审批链走完；锁定失败由 S6-1/S6-2 如实红。
            cf_post "/api/req/releases/${CR_ID}/approval" '{}'
            CR_LOCK_HTTP="${HTTP_CODE}"
            CR_LOCK_BODY="${HTTP_BODY}"
            CR_STATUS="$(cf_sql "SELECT status FROM \`release\` WHERE tenant_id=${TENANT_ID} AND id=${CR_ID} LIMIT 1" | head -n1)"
        fi
        cf_info "版本=${CR_ID:-<空>}（锁定 HTTP=${CR_LOCK_HTTP:-?} status=${CR_STATUS:-?}）发布单=${DEP_ID:-<空>}（HTTP=${CR_HTTP:-?}/${DEP_HTTP:-?}）"
    fi
}

# --------------------------------------------------------------------------- S1 定义管理

guard_fixture() { # <断言编号> <requirementId...>；夹具在运行中消失时记 FAIL 并返回 1
    # 为什么要有这条：运行期间别人跑 platform-demo-reset 会把本轮夹具删掉，此时后面每条断言都会
    # 变成 404 NOT_FOUND，看上去像实现炸了。这里把「夹具没了」单独报出来，避免误导。
    local aid="$1" id n gone=""
    shift
    for id in "$@"; do
        [[ -z "${id}" ]] && continue
        n="$(cf_sql "SELECT COUNT(*) FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${id}" | head -n1)"
        [[ "${n}" == "1" ]] || gone="${gone} id=${id}"
    done
    if [[ -n "${gone}" ]]; then
        cf_ck "${aid}" 0 "本轮夹具在运行中消失（${gone# }）：库内已查不到这些 requirement 行" \
            "并发跑了 platform-demo-reset 会整租户重置；等数据重置停下来再跑本门禁（这不是实现缺陷）"
        return 1
    fi
    return 0
}

check_s1_1() {
    tables_ready S1-1 || return 0
    local i=0 b c http_list="" miss="" dbn
    for b in ${CF_BIZ_TYPES}; do
        i=$((i + 1))
        c="cf_b${i}${TAG_NUM}"
        def_create "${b}" "${c}" "门禁${b} ${GATE_TAG}" TEXT 0 "$((200 + i))"
        http_list="${http_list} ${b}=${DC_HTTP}"
        [[ "${DC_HTTP}" == "201" ]] || miss="${miss} ${b}(${DC_HTTP})"
        dbn="$(cf_def_count "${c}" "${b}")"
        [[ "${dbn}" == "1" ]] || miss="${miss} ${b}-db=${dbn}"
    done
    if [[ -z "${miss}" ]]; then
        cf_ck S1-1 1 "6 种 bizType 全 201 且 DB 各 1 行：${http_list}"
    else
        cf_ck S1-1 0 "期望 6 种 bizType 全 201 且 DB 1 行；实际 ${http_list}；问题：${miss}" \
            "§3.1 白名单 REQUIREMENT/DEFECT/TASK/TEST_CASE/RELEASE/DEPLOY_ORDER 必须全部接受；POST /api/req/admin/custom-fields 返回 201+id"
    fi
}

check_s1_2() {
    tables_ready S1-2 || return 0
    local miss="" vt row
    # 7 种 valueType（sortNo 决定导出列序；MULTI_SELECT 放最后，CSV 列序断言不被引号内逗号干扰）。
    def_create REQUIREMENT "${C_TXT}" "文本 ${GATE_TAG}" TEXT 0 10; F_TXT="${DC_ID}"
    [[ "${DC_HTTP}" == "201" ]] || miss="${miss} TEXT(${DC_HTTP})"
    def_create REQUIREMENT "${C_AREA}" "长文本 ${GATE_TAG}" TEXTAREA 0 20
    [[ "${DC_HTTP}" == "201" ]] || miss="${miss} TEXTAREA(${DC_HTTP})"
    def_create REQUIREMENT "${C_NUM}" "数字 ${GATE_TAG}" NUMBER 0 30; F_NUM="${DC_ID}"
    [[ "${DC_HTTP}" == "201" ]] || miss="${miss} NUMBER(${DC_HTTP})"
    def_create REQUIREMENT "${C_DATE}" "日期 ${GATE_TAG}" DATE 0 40; F_DATE="${DC_ID}"
    [[ "${DC_HTTP}" == "201" ]] || miss="${miss} DATE(${DC_HTTP})"
    def_create REQUIREMENT "${C_SEL}" "单选 ${GATE_TAG}" SELECT 0 50 "${CF_SELECT_OPTS_JSON}"; F_SEL="${DC_ID}"
    [[ "${DC_HTTP}" == "201" ]] || miss="${miss} SELECT(${DC_HTTP})"
    def_create REQUIREMENT "${C_USER}" "用户 ${GATE_TAG}" USER 0 60; F_USER="${DC_ID}"
    [[ "${DC_HTTP}" == "201" ]] || miss="${miss} USER(${DC_HTTP})"
    def_create REQUIREMENT "${C_MULTI}" "多选 ${GATE_TAG}" MULTI_SELECT 0 70 "${CF_MULTI_OPTS_JSON}"; F_MULTI="${DC_ID}"
    [[ "${DC_HTTP}" == "201" ]] || miss="${miss} MULTI_SELECT(${DC_HTTP})"

    for vt in TEXT TEXTAREA NUMBER DATE SELECT MULTI_SELECT USER; do
        case "${vt}" in
            TEXT) row="${C_TXT}" ;;
            TEXTAREA) row="${C_AREA}" ;;
            NUMBER) row="${C_NUM}" ;;
            DATE) row="${C_DATE}" ;;
            SELECT) row="${C_SEL}" ;;
            MULTI_SELECT) row="${C_MULTI}" ;;
            USER) row="${C_USER}" ;;
        esac
        local dbvt
        dbvt="$(cf_sql "SELECT value_type FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND biz_type='REQUIREMENT' AND code='${row}' LIMIT 1" | head -n1)"
        [[ "${dbvt}" == "${vt}" ]] || miss="${miss} ${vt}-db=${dbvt:-<空>}"
    done
    # SELECT/MULTI_SELECT 必须落下选项（否则 R4 的选项校验没有依据）。
    local opt_n
    opt_n="$(cf_sql_num "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND biz_type='REQUIREMENT' AND code IN ('${C_SEL}','${C_MULTI}') AND options_json IS NOT NULL")"
    [[ "${opt_n}" == "2" ]] || miss="${miss} options_json=${opt_n}/2"

    if [[ -z "${miss}" ]]; then
        cf_ck S1-2 1 "7 种 valueType 全 201，value_type 与 options_json 均落库（SELECT/MULTI 带选项）"
    else
        cf_ck S1-2 0 "期望 7 种 valueType 全 201 且落库一致；问题：${miss}" \
            "§3.1 valueType 白名单 TEXT/TEXTAREA/NUMBER/DATE/SELECT/MULTI_SELECT/USER；SELECT/MULTI_SELECT 必须带 [{value,label}]"
    fi
}

check_s1_3() {
    tables_ready S1-3 || return 0
    def_create "FOO_${TAG_NUM}" "cf_foo${TAG_NUM}" "非法类型 ${GATE_TAG}" TEXT 0 300
    local http="${DC_HTTP}" code="${ADC_BODY}"
    local ec; ec="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
    local dbn; dbn="$(cf_def_count "cf_foo${TAG_NUM}" "FOO_${TAG_NUM}")"
    if [[ "${http}" == "400" && "${ec}" == "INVALID_BIZ_TYPE" && "${dbn}" == "0" ]]; then
        cf_ck S1-3 1 "bizType=FOO_${TAG_NUM} → 400 INVALID_BIZ_TYPE，DB 未落库"
    else
        cf_ck S1-3 0 "期望 400 INVALID_BIZ_TYPE 且 DB 0 行；实际 HTTP=${http} code=${ec:-<空>} DB=${dbn} body=${code:0:200}" \
            "R1：bizType 必须按 §3.1 白名单校验并返回 400 INVALID_BIZ_TYPE（不是 500，也不是静默接受）"
    fi
}

check_s1_4() {
    tables_ready S1-4 || return 0
    local c="cf_badvt${TAG_NUM}"
    def_create REQUIREMENT "${c}" "非法值类型 ${GATE_TAG}" FOO 0 310
    local http="${DC_HTTP}" ec dbn
    ec="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
    dbn="$(cf_def_count "${c}")"
    if [[ "${http}" == "400" && "${ec}" == "INVALID_FIELD_TYPE" && "${dbn}" == "0" ]]; then
        cf_ck S1-4 1 "valueType=FOO → 400 INVALID_FIELD_TYPE，DB 未落库"
    else
        cf_ck S1-4 0 "期望 400 INVALID_FIELD_TYPE 且 DB 0 行；实际 HTTP=${http} code=${ec:-<空>} DB=${dbn}" \
            "R1：valueType 必须按 7 种白名单校验并返回 400 INVALID_FIELD_TYPE"
    fi
}

check_s1_5() {
    tables_ready S1-5 || return 0
    local miss="" http ec dbn_1 dbn_2 c1="cf_noopt${TAG_NUM}" c2="cf_dupopt${TAG_NUM}"
    # 路径 1：SELECT 不带 options
    def_create REQUIREMENT "${c1}" "缺选项 ${GATE_TAG}" SELECT 0 320
    http="${DC_HTTP}"; ec="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
    dbn_1="$(cf_def_count "${c1}")"
    [[ "${http}" == "400" && "${ec}" == "INVALID_OPTIONS" && "${dbn_1}" == "0" ]] || miss="${miss} 缺选项(http=${http},code=${ec:-<空>},db=${dbn_1})"
    # 路径 2：options 里同一 value 出现两次
    def_create REQUIREMENT "${c2}" "重复选项 ${GATE_TAG}" SELECT 0 321 '[{"value":"A","label":"甲"},{"value":"A","label":"乙"}]'
    http="${DC_HTTP}"; ec="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
    dbn_2="$(cf_def_count "${c2}")"
    [[ "${http}" == "400" && "${ec}" == "INVALID_OPTIONS" && "${dbn_2}" == "0" ]] || miss="${miss} 重复选项(http=${http},code=${ec:-<空>},db=${dbn_2})"
    if [[ -z "${miss}" ]]; then
        cf_ck S1-5 1 "SELECT 缺 options 与选项 value 重复两条路径都 400 INVALID_OPTIONS，且都没落库"
    else
        cf_ck S1-5 0 "期望两条路径都 400 INVALID_OPTIONS；实际：${miss}" \
            "R1：SELECT/MULTI_SELECT 的 options 缺失或 value 重复都必须 400 INVALID_OPTIONS（不是 500、不落库）"
    fi
}

check_s1_6() {
    tables_ready S1-6 || return 0
    local miss="" bad i=0 http ec
    for bad in "9digits${TAG_NUM}" "CFUPPER${TAG_NUM}" "$(printf 'cf_%050d' 1)"; do
        i=$((i + 1))
        def_create REQUIREMENT "${bad}" "非法 code ${GATE_TAG}" TEXT 0 "$((330 + i))"
        http="${DC_HTTP}"; ec="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
        [[ "${http}" == "400" && "${ec}" == "INVALID_FIELD_CODE" ]] || miss="${miss} [${bad:0:20}](http=${http},code=${ec:-<空>})"
        db_exec "DELETE FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND code='${bad}'"
    done
    if [[ -z "${miss}" ]]; then
        cf_ck S1-6 1 "3 个非法 code（数字开头/大写/超 48 位）全部 400 INVALID_FIELD_CODE"
    else
        cf_ck S1-6 0 "期望全部 400 INVALID_FIELD_CODE；不通过的：${miss}" \
            "R1：code 必须匹配 ^[a-z][a-z0-9_]{1,47}\$ 并返回 400 INVALID_FIELD_CODE"
    fi
}

check_s1_7() {
    tables_ready S1-7 || return 0
    # C_TXT 已在 S1-2 建好；再建一条同 (bizType, code) 必须 409。
    def_create REQUIREMENT "${C_TXT}" "重复 code ${GATE_TAG}" TEXT 0 340
    local http="${DC_HTTP}" ec; ec="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
    local dbn; dbn="$(cf_def_count "${C_TXT}")"
    if [[ "${http}" == "409" && "${ec}" == "DUPLICATE_FIELD_CODE" && "${dbn}" == "1" ]]; then
        cf_ck S1-7 1 "同 (REQUIREMENT,${C_TXT}) 再建 → 409 DUPLICATE_FIELD_CODE，DB 仍 1 行"
    else
        cf_ck S1-7 0 "期望 409 DUPLICATE_FIELD_CODE 且 DB 仍 1 行；实际 HTTP=${http} code=${ec:-<空>} DB=${dbn}" \
            "R1：uk_cfd_code(tenant_id,biz_type,code) 冲突必须映射 409 DUPLICATE_FIELD_CODE（不是 400/500）"
    fi
}

check_s1_8() {
    tables_ready S1-8 || return 0
    if [[ -z "${F_TXT}" ]]; then fx_missing S1-8 "S1-2 没建出 ${C_TXT}" "先看 S1-2 的 POST body 与响应"; return 0; fi
    local miss="" http ec
    cf_admin_update "${F_TXT}" "$(jq -cn --arg c "cf_mut${TAG_NUM}" '{code:$c}')"
    http="${ADU_HTTP}"; ec="$(cf_pick "${ADU_BODY}" '.code' '.error.code' '.detail.code')"
    case "${http}:${ec}" in 400:IMMUTABLE_FIELD_PROPERTY | 409:IMMUTABLE_FIELD_PROPERTY) ;; *) miss="${miss} code(${http}/${ec:-<空>})" ;; esac

    cf_admin_update "${F_TXT}" '{"valueType":"NUMBER"}'
    http="${ADU_HTTP}"; ec="$(cf_pick "${ADU_BODY}" '.code' '.error.code' '.detail.code')"
    case "${http}:${ec}" in 400:IMMUTABLE_FIELD_PROPERTY | 409:IMMUTABLE_FIELD_PROPERTY) ;; *) miss="${miss} valueType(${http}/${ec:-<空>})" ;; esac

    cf_admin_update "${F_TXT}" '{"bizType":"DEFECT"}'
    http="${ADU_HTTP}"; ec="$(cf_pick "${ADU_BODY}" '.code' '.error.code' '.detail.code')"
    case "${http}:${ec}" in 400:IMMUTABLE_FIELD_PROPERTY | 409:IMMUTABLE_FIELD_PROPERTY) ;; *) miss="${miss} bizType(${http}/${ec:-<空>})" ;; esac

    local dbvt dbcode
    dbvt="$(cf_sql "SELECT value_type FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND id=${F_TXT} LIMIT 1" | head -n1)"
    dbcode="$(cf_sql "SELECT code FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND id=${F_TXT} LIMIT 1" | head -n1)"
    [[ "${dbvt}" == "TEXT" && "${dbcode}" == "${C_TXT}" ]] || miss="${miss} DB被改(${dbcode}/${dbvt})"

    if [[ -z "${miss}" ]]; then
        cf_ck S1-8 1 "code/valueType/bizType 三次改动全部 IMMUTABLE_FIELD_PROPERTY（实测状态码见 §5 R2 两种口径），DB 未变"
    else
        cf_ck S1-8 0 "期望三次改动都被拒；不通过：${miss}" \
            "R2：code/valueType/bizType/scopeProjectId 不可改，返回 IMMUTABLE_FIELD_PROPERTY（§5 R2 写 400，任务卡写 409——两码均可，码必须对；见门禁报告 G1）"
    fi
}

check_s1_9() {
    tables_ready S1-9 || return 0
    if [[ -z "${F_DIS}" || -z "${R1}" ]]; then fx_missing S1-9 "禁用字段夹具或需求夹具缺失" "先看 S0 前置"; return 0; fi
    cf_admin_update "${F_DIS}" '{"enabled":false}'
    local dis_http="${ADU_HTTP}"
    vals_write "${R1}" "{\"${C_REQ}\":\"req-1\",\"${C_DIS}\":\"x\"}"
    local w_http="${VW_HTTP}" w_code; w_code="$(cf_pick "${VW_BODY}" '.code' '.error.code' '.detail.code')"
    cf_admin_list REQUIREMENT "" false
    local in_disabled=0
    case " $(cf_codes "${AFL_BODY}") " in *" ${C_DIS} "*) in_disabled=1 ;; esac
    if [[ "${dis_http}" == "200" && "${w_http}" == "400" && "${w_code}" == "FIELD_DISABLED" && "${in_disabled}" == "1" ]]; then
        cf_ck S1-9 1 "禁用成功(200)；写值 → 400 FIELD_DISABLED；enabled=false 列表仍能查到该定义"
    else
        cf_ck S1-9 0 "期望 禁用200 + 写值400 FIELD_DISABLED + 禁用列表可见；实际 禁用=${dis_http} 写值=${w_http}/${w_code:-<空>} 禁用列表可见=${in_disabled}" \
            "R5：禁用字段不参与写值（400 FIELD_DISABLED），但定义仍可查（GET /admin/custom-fields?enabled=false）"
    fi
}

check_s1_10() {
    tables_ready S1-10 || return 0
    if [[ -z "${F_DEL}" || -z "${R1}" ]]; then fx_missing S1-10 "待删定义/需求夹具缺失" "先看 S0 前置"; return 0; fi
    vals_write "${R1}" "{\"${C_REQ}\":\"req-1\",\"${C_DEL}\":\"to-delete\"}"
    local before; before="$(cf_val_count REQUIREMENT "${R1}" "${C_DEL}")"
    cf_admin_delete "${F_DEL}"
    local d_http="${ADD_HTTP}" deleted; deleted="$(cf_pick "${ADD_BODY}" '.deletedValues' '.deleted')"
    local after_def; after_def="$(cf_def_count "${C_DEL}")"
    local after_val; after_val="$(cf_val_count REQUIREMENT "${R1}" "${C_DEL}")"
    local ok=0
    case "${d_http}" in 200 | 204) ok=1 ;; esac
    if [[ "${before}" == "1" && "${ok}" == "1" && "${after_def}" == "0" && "${after_val}" == "0" ]]; then
        cf_ck S1-10 1 "删除前值行 1；DELETE → ${d_http}（deletedValues=${deleted:-<无>}）；删除后定义 0 行、值 0 行"
    else
        cf_ck S1-10 0 "期望 删除前 1 行、DELETE 200/204、删后定义与值均 0；实际 前=${before} 状态=${d_http} 定义=${after_def} 值=${after_val} body=$(cf_snippet "${ADD_BODY}")" \
            "§4：DELETE 定义必须级联删值（有值时 200 + {deletedValues:n}，任务卡写 204——见门禁报告 G2），且同一事务内值行清零"
    fi
}

# --------------------------------------------------------------------------- S2 生效集

check_s2_1() {
    tables_ready S2-1 || return 0
    cf_effective REQUIREMENT
    local body="${EFF_BODY}" miss="" req_flag multi_opts date_type
    local ec; ec="$(cf_pick "${body}" '.code' '.error.code')"
    if [[ "${EFF_HTTP}" != "200" ]]; then
        cf_ck S2-1 0 "GET /custom-fields/effective?bizType=REQUIREMENT → HTTP=${EFF_HTTP} code=${ec:-<空>} body=$(cf_snippet "${body}")" \
            "§4：生效集接口必须 200 返回定义数组（含 required/valueType/options/sortNo）"
        return 0
    fi
    local in_core in_multi in_window
    in_core="$(eff_count "${body}" "${CF_DEMO_COST_CENTER}")"
    in_multi="$(eff_count "${body}" "${CF_DEMO_IMPACT}")"
    in_window="$(eff_count "${body}" "${CF_DEMO_WINDOW}")"
    req_flag="$(eff_field "${body}" "${CF_DEMO_COST_CENTER}" required)"
    date_type="$(eff_field "${body}" "${CF_DEMO_WINDOW}" valueType)"
    multi_opts="$(printf '%s' "${body}" | jq -r --arg c "${CF_DEMO_IMPACT}" \
        '[((if type == "array" then . else (.items // .list // .rows // .records // .data // []) end) | .[]?) | select((.code // .fieldCode) == $c) | (.options // .optionsJson // [])] | (.[0] // []) | length' 2>/dev/null)"
    [[ "${in_core}" == "1" ]] || miss="${miss} 无 ${CF_DEMO_COST_CENTER}"
    [[ "${in_multi}" == "1" ]] || miss="${miss} 无 ${CF_DEMO_IMPACT}"
    [[ "${in_window}" == "1" ]] || miss="${miss} 无 ${CF_DEMO_WINDOW}"
    # r50 集成裁决：演示字段一律非必填（必填会拦所有脚本创建的演示/夹具需求），
    # required 语义由 S3-3 / S6 自建定义证明，这里只要求字段存在且属性正确。
    case "${req_flag}" in true | 1 | "1" | false | 0 | "0") ;; *) miss="${miss} ${CF_DEMO_COST_CENTER}.required=${req_flag:-<空>}" ;; esac
    [[ "${date_type}" == "DATE" ]] || miss="${miss} go_live_window.valueType=${date_type:-<空>}"
    [[ "${multi_opts}" == "3" ]] || miss="${miss} impact_systems.options=${multi_opts:-0}/3"
    if [[ -z "${miss}" ]]; then
        cf_ck S2-1 1 "§7 三字段齐备：cost_center(TEXT)/impact_systems(MULTI_SELECT,3 选项)/go_live_window(DATE)"
    else
        cf_ck S2-1 0 "§7 演示字段缺失或属性不符：${miss}" \
            "platform-demo-reset 必须按 §7 种 REQUIREMENT 租户级 cost_center/impact_systems(ERP,WMS,CRM)/go_live_window(DATE)"
    fi
}

check_s2_2() {
    tables_ready S2-2 || return 0
    cf_effective REQUIREMENT
    if [[ "${EFF_HTTP}" != "200" ]]; then
        cf_ck S2-2 0 "生效集 HTTP=${EFF_HTTP}（无法校验顺序）body=$(cf_snippet "${EFF_BODY}")" "先修 S2-1 的接口；顺序断言依赖同一响应"
        return 0
    fi
    local order codes_set db_set prev=-999999999 cur sn mono=1 miss=""
    order="$(cf_codes_ordered "${EFF_BODY}")"
    for cur in ${order}; do
        sn="$(db_sort_no "${cur}")"
        case "${sn}" in '' | *[!0-9-]*) miss="${miss} ${cur}(无sortNo)"; continue ;; esac
        (( sn < prev )) && mono=0
        prev="${sn}"
    done
    codes_set="$(cf_codes "${EFF_BODY}")"
    db_set="$(eff_tenant_codes_db)"
    db_set="$(printf '%s' "${db_set}" | tr ' ' '\n' | grep -v '^$' | sort | uniq | tr '\n' ' ')"
    # 生效集可能带项目级字段（无项目头时应只有租户级）；这里只要求「租户级定义 ⊆ 生效集」且顺序单调。
    cf_set_in "${db_set}" "${codes_set}" || miss="${miss} 生效集缺租户级定义"
    if [[ "${mono}" == "1" && -z "${miss}" ]]; then
        cf_ck S2-2 1 "返回顺序 sort_no 单调不减：${order}"
    else
        cf_ck S2-2 0 "期望按 sortNo 升序且包含全部租户级定义；实际顺序=[${order}] 单调=${mono} 问题=${miss}" \
            "§5 R6：生效集按 sortNo 升序返回（同 sortNo 按 id 兜底稳定）；租户级定义必须全部出现"
    fi
}

check_s2_3() {
    tables_ready S2-3 || return 0
    if [[ -z "${D_VEN}" || -z "${D_ORD}" ]]; then fx_missing S2-3 "演示项目 PRJ-VEN-A/PRJ-ORD 缺失" "先 make platform-demo-reset"; return 0; fi
    if [[ -z "${F_PROJ}" ]]; then fx_missing S2-3 "项目级定义 ${C_PROJ} 未建成" "先看 S0 前置的项目级定义创建（scopeProjectId）"; return 0; fi
    cf_effective REQUIREMENT "${D_VEN}"
    local ven_http="${EFF_HTTP}" ven_body="${EFF_BODY}" ven_in ven_tenant
    ven_in="$(eff_count "${ven_body}" "${C_PROJ}")"
    ven_tenant="$(eff_count "${ven_body}" "${CF_DEMO_COST_CENTER}")"
    cf_effective REQUIREMENT "${D_ORD}"
    local ord_http="${EFF_HTTP}" ord_in ord_tenant
    ord_in="$(eff_count "${EFF_BODY}" "${C_PROJ}")"
    ord_tenant="$(eff_count "${EFF_BODY}" "${CF_DEMO_COST_CENTER}")"
    if [[ "${ven_http}" == "200" && "${ord_http}" == "200" && "${ven_in}" == "1" && "${ven_tenant}" == "1" \
        && "${ord_in}" == "0" && "${ord_tenant}" == "1" ]]; then
        cf_ck S2-3 1 "VEN-A 生效集含项目级 ${C_PROJ} + 租户级；PRJ-ORD 生效集不含别的项目的项目级字段"
    else
        cf_ck S2-3 0 "期望 VEN-A: 项目级=1 租户级=1，ORD: 项目级=0 租户级=1；实际 VEN(${ven_http}) 项目级=${ven_in} 租户级=${ven_tenant}；ORD(${ord_http}) 项目级=${ord_in} 租户级=${ord_tenant}" \
            "§5 R6：带 projectId 时返回「该项目的项目级 + 租户级」，不得混入其它项目的项目级字段"
    fi
}

check_s2_4() {
    tables_ready S2-4 || return 0
    if [[ -z "${D_VEN}" ]]; then fx_missing S2-4 "演示项目 PRJ-VEN-A 缺失" "先 make platform-demo-reset"; return 0; fi
    if [[ -z "${F_OVR}" ]]; then fx_missing S2-4 "租户级覆盖定义 ${C_OVR} 未建成" "先看 S0 前置"; return 0; fi
    def_create REQUIREMENT "${C_OVR}" "项目级覆盖 ${GATE_TAG}" TEXT 0 131 "" "${D_VEN}"
    F_OVR_P="${DC_ID}"
    local crate_http="${DC_HTTP}" crate_code; crate_code="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
    if [[ "${crate_http}" != "201" ]]; then
        cf_ck S2-4 0 "项目级同 code 定义建不出来（HTTP=${crate_http} code=${crate_code:-<空>}）：§5 R6 的「项目级覆盖租户级」无从成立" \
            "§3.1 同时声明 uk_cfd_code(tenant_id,biz_type,code) 与 uk_cfd_project_code(tenant_id,biz_type,scope_project_id,code)：无条件 uk 会让同 code 的项目级定义 409。需把 scope 折进键（如生成列 IFNULL(scope_project_id,0)）——见门禁报告 G6"
        return 0
    fi
    cf_effective REQUIREMENT "${D_VEN}"
    local ven_n ven_name
    ven_n="$(eff_count "${EFF_BODY}" "${C_OVR}")"
    ven_name="$(eff_field "${EFF_BODY}" "${C_OVR}" name)"
    cf_effective REQUIREMENT
    local ten_n ten_name
    ten_n="$(eff_count "${EFF_BODY}" "${C_OVR}")"
    ten_name="$(eff_field "${EFF_BODY}" "${C_OVR}" name)"
    if [[ "${ven_n}" == "1" && "${ven_name}" == "项目级覆盖 ${GATE_TAG}" && "${ten_n}" == "1" && "${ten_name}" == "租户级覆盖 ${GATE_TAG}" ]]; then
        cf_ck S2-4 1 "带 VEN-A 只出现 1 条 ${C_OVR} 且取项目级（name=${ven_name}）；无项目头取租户级（name=${ten_name}）"
    else
        cf_ck S2-4 0 "期望 项目头下 1 条取项目级、无头 1 条取租户级；实际 VEN 条数=${ven_n} name=${ven_name:-<空>}；无头 条数=${ten_n} name=${ten_name:-<空>}" \
            "§5 R6：同 code 的项目级定义覆盖租户级（只出现一次，取项目级）；无 projectId 只回租户级"
    fi
}

check_s2_5() {
    tables_ready S2-5 || return 0
    if [[ -z "${F_DIS}" ]]; then fx_missing S2-5 "禁用定义 ${C_DIS} 未建成" "先看 S0 前置"; return 0; fi
    cf_effective REQUIREMENT
    local off_n; off_n="$(eff_count "${EFF_BODY}" "${C_DIS}")"
    cf_admin_update "${F_DIS}" '{"enabled":true}'
    local on_http="${ADU_HTTP}"
    cf_effective REQUIREMENT
    local on_n; on_n="$(eff_count "${EFF_BODY}" "${C_DIS}")"
    if [[ "${off_n}" == "0" && "${on_http}" == "200" && "${on_n}" == "1" ]]; then
        cf_ck S2-5 1 "禁用时生效集无 ${C_DIS}（0 条）；重新启用（200）后出现 1 条"
    else
        cf_ck S2-5 0 "期望 禁用 0 条 → 启用后 1 条；实际 禁用时=${off_n} 启用HTTP=${on_http} 启用后=${on_n}" \
            "R5：禁用字段不得出现在生效集；enabled 切换必须即时生效（不要再加第三条 enabled 判断口径）"
    fi
}

# --------------------------------------------------------------------------- S3 值写入

# S3 用的规范值集合（含必填，保证「写入期校验必填」的实现也能过 S3-1）。
canonical_vals() {
    printf '{"%s":"alpha","%s":"area-one","%s":7,"%s":"2026-12-01","%s":"B","%s":["ERP","WMS"],"%s":"%s","%s":"req-1"}' \
        "${C_TXT}" "${C_AREA}" "${C_NUM}" "${C_DATE}" "${C_SEL}" "${C_MULTI}" "${C_USER}" "${PM_ID}" "${C_REQ}"
}

check_s3_1() {
    tables_ready S3-1 || return 0
    if [[ -z "${R1}" || -z "${F_TXT}" || -z "${F_NUM}" || -z "${F_DATE}" ]]; then
        fx_missing S3-1 "需求夹具或 7 类型定义缺失" "先看 S0 前置与 S1-2"
        return 0
    fi
    vals_write "${R1}" "$(canonical_vals)"
    local http="${VW_HTTP}" code; code="$(cf_pick "${VW_BODY}" '.code' '.error.code' '.detail.code')"
    local n rows v_text v_area v_num v_date v_user v_sel v_multi
    n="$(cf_val_count REQUIREMENT "${R1}")"
    rows="$(cf_db_value_rows REQUIREMENT "${R1}")"
    v_text="$(db_value_of "${R1}" "${C_TXT}")"
    v_area="$(db_value_of "${R1}" "${C_AREA}")"
    v_num="$(db_value_of "${R1}" "${C_NUM}")"
    v_date="$(db_value_of "${R1}" "${C_DATE}")"
    v_user="$(db_value_of "${R1}" "${C_USER}")"
    v_sel="$(db_value_of "${R1}" "${C_SEL}")"
    v_multi="$(db_value_of "${R1}" "${C_MULTI}")"
    # 被写坏的旧值：S3-2 会把 R1 之外的需求改掉，这里只在 R1 上断言「全部落地」。
    if ! cf_is2xx "${http}"; then
        cf_ck S3-1 0 "全量写入 → HTTP=${http} code=${code:-<空>} body=$(cf_snippet "${VW_BODY}")" \
            "§4：PUT /custom-fields/values 必须 2xx 并落库；先看错误码（FIELD_DISABLED/FIELD_TYPE_MISMATCH/FIELD_REQUIRED）"
        return 0
    fi
    local miss=""
    [[ "${n}" == "8" ]] || miss="${miss} 行数=${n}/8"
    [[ "${v_text}" == "alpha" ]] || miss="${miss} value_text=[${v_text}]"
    case "${v_area}" in *area-one*) ;; *) miss="${miss} TEXTAREA=[${v_area}]" ;; esac
    cf_eq_num "${v_num}" "7" || miss="${miss} value_number=[${v_num}]"
    [[ "${v_date}" == "2026-12-01" ]] || miss="${miss} value_date=[${v_date}]"
    [[ "${v_user}" == "${PM_ID}" ]] || miss="${miss} USER.value_text=[${v_user}]"
    [[ -n "${v_sel}" ]] || miss="${miss} SELECT 无落库值"
    [[ -n "${v_multi}" ]] || miss="${miss} MULTI_SELECT 无落库值"
    if [[ -z "${miss}" ]]; then
        cf_ck S3-1 1 "HTTP=${http}；DB 8 行；value_text/area/number=7/date/USER/SELECT/MULTI 均按 §3.2 落库（${rows} 行）"
    else
        cf_ck S3-1 0 "期望 DB 8 行且各列正确；问题：${miss}" \
            "§3.2：TEXT/TEXTAREA/USER→value_text、NUMBER→value_number、DATE→value_date、MULTI_SELECT→value_json；SELECT 的列 §3.2 未写死（见报告 G7）"
    fi
}

check_s3_2() {
    tables_ready S3-2 || return 0
    if [[ -z "${R3}" ]]; then fx_missing S3-2 "需求 R3 夹具缺失" "先看 S0 前置"; return 0; fi
    vals_write "${R3}" "{\"${C_REQ}\":\"req-r3\",\"${C_TXT}\":\"beta\"}"
    local h1="${VW_HTTP}" n1; n1="$(cf_val_count REQUIREMENT "${R3}")"
    vals_write "${R3}" "{\"${C_REQ}\":\"req-r3\"}"
    local h2="${VW_HTTP}" n2; n2="$(cf_val_count REQUIREMENT "${R3}")"
    local left_txt; left_txt="$(db_value_of "${R3}" "${C_TXT}")"
    if cf_is2xx "${h1}" && cf_is2xx "${h2}" && [[ "${n1}" == "2" && "${n2}" == "1" && -z "${left_txt}" ]]; then
        cf_ck S3-2 1 "第一次 2 行（C_TXT+C_REQ）→ 第二次只带 C_REQ 后 DB 1 行、C_TXT 已删（全量替换不是 upsert）"
    else
        cf_ck S3-2 0 "期望 2 行 → 1 行且 C_TXT 消失；实际 HTTP=${h1}/${h2} 行数=${n1}→${n2} 残留 C_TXT=[${left_txt}]" \
            "§4：PUT /custom-fields/values 是「全量替换」——body 未出现的 code 必须删行（同事务）"
    fi
}

check_s3_3() {
    tables_ready S3-3 || return 0
    if [[ -z "${R2}" || -z "${F_REQ}" ]]; then fx_missing S3-3 "需求 R2 或必填定义缺失" "先看 S0 前置"; return 0; fi
    # 必填拦截有两条合法落点：写入期（任务卡）或审批期（§5 R3）。两条都试，命中哪条就把路径写进证据。
    vals_write "${R2}" "{\"${C_TXT}\":\"beta\"}"
    local w_http="${VW_HTTP}" w_code; w_code="$(cf_pick "${VW_BODY}" '.code' '.error.code' '.detail.code')"
    local path="" s_http="" s_code=""
    if [[ "${w_http}" == "400" && "${w_code}" == "FIELD_REQUIRED" ]]; then
        path="PUT（写入期）"
    else
        cf_post "/api/req/requirements/${R2}/actions" '{"action":"submit"}'
        s_http="${HTTP_CODE}"
        s_code="$(cf_pick "${HTTP_BODY}" '.code' '.error.code' '.detail.code')"
        if [[ "${s_http}" == "400" && "${s_code}" == "FIELD_REQUIRED" ]]; then
            path="submit（审批期）"
        fi
    fi
    if [[ -n "${path}" ]]; then
        cf_ck S3-3 1 "必填 ${C_REQ} 缺失被拦：400 FIELD_REQUIRED（命中路径 ${path}；PUT=${w_http}/${w_code:-<空>} submit=${s_http:-未打}/${s_code:-<空>}）"
    else
        cf_ck S3-3 0 "期望 400 FIELD_REQUIRED（写入期或审批期任一）；实际 PUT=${w_http}/${w_code:-<空>}、submit=${s_http:-未打}/${s_code:-<空>}" \
            "§5 R3：required 字段在对象进入审批时必须校验（400 FIELD_REQUIRED，detail 带 fieldCode）；任务卡把拦截放在 PUT（见报告 G3，两处任一成立即可）"
    fi
}

# 类型/选项错值：统一带必填值，避免被 FIELD_REQUIRED 抢先。
bad_write_expect() { # <reqId> <json> <期望码>
    vals_write "$1" "$2"
    BW_HTTP="${VW_HTTP}"
    BW_CODE="$(cf_pick "${VW_BODY}" '.code' '.error.code' '.detail.code')"
    BW_BODY="${VW_BODY}"
}

check_s3_4() {
    tables_ready S3-4 || return 0
    if [[ -z "${R1}" || -z "${C_NUM}" ]]; then fx_missing S3-4 "需求/数字定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    bad_write_expect "${R1}" "{\"${C_REQ}\":\"req-1\",\"${C_NUM}\":\"abc\"}"
    if [[ "${BW_HTTP}" == "400" && "${BW_CODE}" == "FIELD_TYPE_MISMATCH" ]]; then
        cf_ck S3-4 1 "NUMBER 传 \"abc\" → 400 FIELD_TYPE_MISMATCH"
    else
        cf_ck S3-4 0 "期望 400 FIELD_TYPE_MISMATCH；实际 HTTP=${BW_HTTP} code=${BW_CODE:-<空>} body=$(cf_snippet "${BW_BODY}")" \
            "R4：NUMBER 字段必须做十进制校验，非数字 400 FIELD_TYPE_MISMATCH"
    fi
}

check_s3_5() {
    tables_ready S3-5 || return 0
    if [[ -z "${R1}" || -z "${C_DATE}" ]]; then fx_missing S3-5 "需求/日期定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    bad_write_expect "${R1}" "{\"${C_REQ}\":\"req-1\",\"${C_DATE}\":\"2026-13-01\"}"
    if [[ "${BW_HTTP}" == "400" && "${BW_CODE}" == "FIELD_TYPE_MISMATCH" ]]; then
        cf_ck S3-5 1 "DATE 传 \"2026-13-01\" → 400 FIELD_TYPE_MISMATCH"
    else
        cf_ck S3-5 0 "期望 400 FIELD_TYPE_MISMATCH；实际 HTTP=${BW_HTTP} code=${BW_CODE:-<空>} body=$(cf_snippet "${BW_BODY}")" \
            "R4：DATE 必须按 YYYY-MM-DD 严格解析（13 月必须 400 FIELD_TYPE_MISMATCH，不能静默落空）"
    fi
}

check_s3_6() {
    tables_ready S3-6 || return 0
    if [[ -z "${R1}" || -z "${C_USER}" ]]; then fx_missing S3-6 "需求/用户定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    bad_write_expect "${R1}" "{\"${C_REQ}\":\"req-1\",\"${C_USER}\":\"${CF_NEG_ID}\"}"
    if [[ "${BW_HTTP}" == "400" && "${BW_CODE}" == "FIELD_USER_NOT_FOUND" ]]; then
        cf_ck S3-6 1 "USER 传不存在 id=${CF_NEG_ID} → 400 FIELD_USER_NOT_FOUND"
    else
        cf_ck S3-6 0 "期望 400 FIELD_USER_NOT_FOUND；实际 HTTP=${BW_HTTP} code=${BW_CODE:-<空>} body=$(cf_snippet "${BW_BODY}")" \
            "R4：USER 值必须是同租户存在的用户 id，否则 400 FIELD_USER_NOT_FOUND（跨租户 id 同样按不存在处理）"
    fi
}

check_s3_7() {
    tables_ready S3-7 || return 0
    if [[ -z "${R1}" || -z "${C_SEL}" ]]; then fx_missing S3-7 "需求/单选定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    bad_write_expect "${R1}" "{\"${C_REQ}\":\"req-1\",\"${C_SEL}\":\"Z\"}"
    if [[ "${BW_HTTP}" == "400" && "${BW_CODE}" == "FIELD_OPTION_INVALID" ]]; then
        cf_ck S3-7 1 "SELECT 传非法选项 Z → 400 FIELD_OPTION_INVALID"
    else
        cf_ck S3-7 0 "期望 400 FIELD_OPTION_INVALID；实际 HTTP=${BW_HTTP} code=${BW_CODE:-<空>} body=$(cf_snippet "${BW_BODY}")" \
            "R4：SELECT/MULTI_SELECT 的每个值都必须在 options 里，否则 400 FIELD_OPTION_INVALID"
    fi
}

check_s3_8() {
    tables_ready S3-8 || return 0
    if [[ -z "${R1}" || -z "${C_MULTI}" ]]; then fx_missing S3-8 "需求/多选定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    vals_write "${R1}" "{\"${C_REQ}\":\"req-1\",\"${C_MULTI}\":[\"ERP\",\"WMS\",\"ERP\"]}"
    local http="${VW_HTTP}"
    cf_values_get REQUIREMENT "${R1}"
    local got; got="$(printf '%s' "${VG_VALUES}" | jq -c --arg c "${C_MULTI}" '(.[$c] // [])' 2>/dev/null)"
    if cf_is2xx "${http}" && [[ "${got}" == '["ERP","WMS"]' ]]; then
        cf_ck S3-8 1 "传 [ERP,WMS,ERP] → 读回 ${got}（保序且去重）"
    else
        cf_ck S3-8 0 "期望 读回 [\"ERP\",\"WMS\"]；实际 HTTP=${http} 读回=${got:-<空>} values=$(cf_snippet "${VG_BODY}")" \
            "R4：MULTI_SELECT 去重但保持首次出现顺序（不要排序成 [\"ERP\",\"WMS\"] 之外的形式，不要保留重复）"
    fi
}

check_s3_9() {
    tables_ready S3-9 || return 0
    if [[ -z "${R1}" || -z "${C_MULTI}" || -z "${C_TXT}" ]]; then fx_missing S3-9 "需求/多选定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    vals_write "${R1}" "{\"${C_REQ}\":\"req-1\",\"${C_TXT}\":\"alpha\",\"${C_MULTI}\":[]}"
    local http="${VW_HTTP}"
    local n_multi; n_multi="$(cf_val_count REQUIREMENT "${R1}" "${C_MULTI}")"
    local n_txt; n_txt="$(cf_val_count REQUIREMENT "${R1}" "${C_TXT}")"
    if cf_is2xx "${http}" && [[ "${n_multi}" == "0" && "${n_txt}" == "1" ]]; then
        cf_ck S3-9 1 "MULTI_SELECT 传 [] → 该字段值行被删（0 行），同实体 TEXT 值保留（1 行）"
    else
        cf_ck S3-9 0 "期望 多选 0 行、TEXT 1 行；实际 HTTP=${http} 多选=${n_multi} TEXT=${n_txt}" \
            "§4：空数组等于「清空该字段」——必须删行，不能留一条 value_json='[]' 的空壳"
    fi
}

# --------------------------------------------------------------------------- S4 四处同源

check_s4_1() {
    tables_ready S4-1 || return 0
    if [[ -z "${R1}" ]]; then fx_missing S4-1 "需求 R1 夹具缺失" "先看 S0 前置"; return 0; fi
    vals_write "${R1}" "$(canonical_vals)"
    local w_http="${VW_HTTP}"
    req_detail "${R1}"
    local d_http="${RD_HTTP}" d_cf; d_cf="$(row_cf "${RD_BODY}")"
    cf_values_get REQUIREMENT "${R1}"
    local v_http="${VG_HTTP}"
    local dates s1 s2
    dates="$(date_codes)"
    s1="$(sig_nonempty "${d_cf}" "${dates}")"
    s2="$(sig_nonempty "${VG_VALUES}" "${dates}")"
    if cf_is2xx "${w_http}" && [[ "${d_http}" == "200" && "${v_http}" == "200" ]] && [[ -n "${s1}" && "${s1}" == "${s2}" ]]; then
        cf_ck S4-1 1 "详情 customFields 与 values 接口逐字段相等：${s1}"
    else
        cf_ck S4-1 0 "期望 详情 == values；实际 写=${w_http} 详情=${d_http} values=${v_http}；详情[${s1}]；values[${s2}]" \
            "R8：GET /requirements/{id} 的 customFields 必须与 GET /custom-fields/values 同源同值（同一份批量查询）"
    fi
}

check_s4_2() {
    tables_ready S4-2 || return 0
    if [[ -z "${R1}" ]]; then fx_missing S4-2 "需求 R1 夹具缺失" "先看 S0 前置"; return 0; fi
    req_detail "${R1}"
    local d_cf; d_cf="$(row_cf "${RD_BODY}")"
    list_reqs ""
    local l_http="${LQ_HTTP}" row l_cf
    row="$(row_of "${LQ_BODY}" "${R1}")"
    l_cf="$(row_cf "${row}")"
    local dates s1 s2
    dates="$(date_codes)"
    s1="$(sig_nonempty "${d_cf}" "${dates}")"
    s2="$(sig_nonempty "${l_cf}" "${dates}")"
    if [[ "${l_http}" == "200" && -n "${row}" && -n "${s1}" && "${s1}" == "${s2}" ]]; then
        cf_ck S4-2 1 "列表行 id=${R1} 的 customFields 与详情逐字段相等：${s1}"
    else
        cf_ck S4-2 0 "期望 列表行 == 详情；实际 列表=${l_http} 命中行=${row:+有}；详情[${s1}]；列表[${s2}]" \
            "R8：列表每行都要带 customFields，且与详情同值（列表必须批量取，不能只给详情实现）"
    fi
}

check_s4_3() {
    tables_ready S4-3 || return 0
    if [[ -z "${R1}" || -z "${R1_CODE}" ]]; then fx_missing S4-3 "需求 R1/code 缺失" "先看 S0 前置"; return 0; fi
    cf_export_csv "/api/req/requirements/export.csv" "${TMP_CSV}"
    local http="${EXPORT_HTTP}"
    if [[ "${http}" != "200" ]]; then
        cf_ck S4-3 0 "导出 → HTTP=${http} ctype=${EXPORT_CTYPE:-<空>}" \
            "GET /api/req/requirements/export.csv 必须 200 且沿用 produces=ALL_VALUE"
        return 0
    fi
    local hdr ncols exp k=0 x
    hdr="$(cf_csv_line "${TMP_CSV}" 2)"
    ncols="$(cf_csv_ncols "${hdr}")"
    exp="$(eff_tenant_codes_db)"
    for x in ${exp}; do k=$((k + 1)); done
    # ① 末尾 k 列必须正是「租户级 enabled 定义 × sortNo 升序」（列头用 code，不取 name）。
    local first=$((ncols - k + 1)) i cell suffix="" miss=""
    for ((i = first; i <= ncols; i++)); do
        cell="$(cf_csv_cell "${hdr}" "${i}")"
        suffix="${suffix} ${cell}"
    done
    cf_seq_eq "${suffix}" "${exp}" || miss="${miss} 末尾列=[${suffix}] 期望=[${exp}]"
    # ② 行值同源：同一行的每一格都跟「详情返回的 customFields」逐字段比，不在脚本里另写期望值
    #    （写死期望值会把「导出与详情不一致」和「脚本猜错」混成同一条红）。多选按逗号拼接。
    local row
    row="$(cf_csv_row_of "${TMP_CSV}" "${R1_CODE}")"
    if [[ -z "${row}" ]]; then
        miss="${miss} 导出行里找不到 code=${R1_CODE}"
    else
        req_detail "${R1}"
        local d_cf; d_cf="$(row_cf "${RD_BODY}")"
        if [[ -z "${d_cf}" || "${d_cf}" == "{}" ]]; then
            miss="${miss} 详情无 customFields（无法做同源比对，HTTP=${RD_HTTP}）"
        else
            local col v_got v_exp
            for x in ${exp}; do
                col="$(cf_csv_col_index "${hdr}" "${x}")"
                if [[ -z "${col}" ]]; then miss="${miss} 表头无 ${x}"; continue; fi
                v_got="$(cf_csv_cell "${row}" "${col}")"
                v_exp="$(printf '%s' "${d_cf}" | jq -r --arg kk "${x}" \
                    '.[$kk] | if type=="array" then join(",") elif .==null then "" else tostring end' 2>/dev/null)"
                # 数字按数值比（7 / 7.0000），其余按字符串比；多选两端都可能是 "ERP,WMS"。
                if [[ -n "${v_exp}" ]] && cf_eq_num "${v_got}" "${v_exp}" 2>/dev/null; then
                    continue
                fi
                [[ "${v_got}" == "${v_exp}" ]] || miss="${miss} ${x}:导出=[${v_got}]详情=[${v_exp}]"
            done
        fi
    fi
    if [[ -z "${miss}" ]]; then
        cf_ck S4-3 1 "导出 ${ncols} 列，末尾 ${k} 列头=[${suffix}] 与 sortNo 顺序一致；行 ${R1_CODE} 的 ${k} 格与详情逐字段相等"
    else
        cf_ck S4-3 0 "期望 末尾 ${k} 列=定义 code（sortNo 升序）且行值与详情同源；问题：${miss}" \
            "R8：导出列追加在末尾，列头用字段 code，顺序 = 定义 sortNo；值取自与列表/详情同一份查询"
    fi
}

check_s4_4() {
    tables_ready S4-4 || return 0
    local before="" after="" delta="" ps="0"
    if [[ "${CF_PS_OK}" == "1" ]]; then
        before="$(cf_ps_value_selects)"
        [[ -n "${before}" ]] && ps=1
    fi
    list_reqs "&size=${CF_LIST_BATCH}"
    local http="${LQ_HTTP}" body="${LQ_BODY}"
    if [[ "${ps}" == "1" ]]; then
        after="$(cf_ps_value_selects)"
        case "${before}" in '' | *[!0-9]*) before=0 ;; esac
        case "${after}" in '' | *[!0-9]*) after=0 ;; esac
        delta=$((after - before))
        CF_PS_DELTA="${delta}"
    fi
    # 结构口径：每一行都要带 customFields 键，且已有值的夹具行必须看得到值。
    # 只数「查询 ≤1 次」会假绿：完全不取值的实现也是 0 次；而 digest 表饱和时计数根本不动（delta=0），
    # 所以只在「计数确实涨过」时才拿它判批量，否则如实降级为结构口径并写明原因。
    local n rows_with_cf=0 with_values=0 fixture_rows=0 r id cfv miss=""
    n="$(cf_len "${body}")"
    while IFS= read -r r; do
        [[ -n "${r}" ]] || continue
        id="$(printf '%s' "${r}" | jq -r '(.id // .view.id) | tostring' 2>/dev/null)"
        if printf '%s' "${r}" | jq -e 'has("customFields") or (.view | has("customFields"))' >/dev/null 2>&1; then
            rows_with_cf=$((rows_with_cf + 1))
            cfv="$(row_cf "${r}")"
            [[ "${cfv}" == "{}" ]] || with_values=$((with_values + 1))
        fi
        case " ${RECORDED_REQS} " in *" ${id} "*) fixture_rows=$((fixture_rows + 1)) ;; esac
    done < <(cf_list "${body}" | jq -c '.[]?' 2>/dev/null)
    local note
    [[ "${http}" == "200" ]] || miss="${miss} HTTP=${http}"
    [[ "${n}" -ge "${CF_LIST_BATCH}" ]] || miss="${miss} 行数=${n}/${CF_LIST_BATCH}"
    [[ "${rows_with_cf}" -ge "${n}" ]] || miss="${miss} 带 customFields 的行=${rows_with_cf}/${n}"
    # S3 只写了前 4 条夹具（R1..R4）就跑到这里，S5 的批量值更晚；3 是「确有值可看」的下限。
    [[ "${with_values}" -ge 3 ]] || miss="${miss} 有值的行=${with_values}/3（列表必须真取值，否则「同源」是空的）"
    [[ "${fixture_rows}" -ge 8 ]] || miss="${miss} 夹具行出现=${fixture_rows}/8"
    if [[ "${ps}" == "1" && "${delta}" -ge 1 ]]; then
        note="performance_schema：本次列表 value 查询 ${delta} 次（批量口径 ≤1）"
        [[ "${delta}" -le 1 ]] || miss="${miss} value 查询 ${delta} 次（N+1）"
    else
        note="performance_schema 观测不到该语句（digest 已饱和/被淘汰，增量 ${delta:-?}），降级为结构口径"
    fi
    if [[ -z "${miss}" ]]; then
        cf_ck S4-4 1 "列表 ${n} 行全部带 customFields（有值 ${with_values} 行、夹具 ${fixture_rows} 行）；${note}"
    else
        cf_ck S4-4 0 "期望 ${CF_LIST_BATCH} 行且每行带 customFields、已有值的行看得到值、value 查询 ≤1 次；问题：${miss}；${note}" \
            "R8：列表的 customFields 必须一条 SQL 批量取（RequirementPoolQuery 的 tagsByRow/followsByRow 模式），不得逐行 N+1；且不能整列缺失"
    fi
}

# --------------------------------------------------------------------------- S5 列表筛选与 SQL 真值

# S5 的筛选真值矩阵（覆盖 alpha/beta、数值 3/7/11/99/1，便于 __gte 区分）。
seed_filter_values() {
    local n req v t
    # 为什么记 SEED_FAILS：S5 的真值来自 SQL。若某行写入失败，SQL 真值与接口结果会「一起少一行」，
    # 集合比对仍然相等——这是会把失败读成通过的假绿。所以写入失败必须在 S5-1 里单独红出来。
    SEED_FAILS=""
    for n in 1 2 3 4 5 6 7 8; do
        case "${n}" in
            1) req="${R1}"; t=alpha; v=3 ;;
            2) req="${R2}"; t=beta; v=7 ;;
            3) req="${R3}"; t=alpha; v=11 ;;
            4) req="${R4}"; t=beta; v=3 ;;
            5) req="${R5}"; t=alpha; v=7 ;;
            6) req="${R6}"; t=beta; v=11 ;;
            7) req="${R7}"; t=alpha; v=99 ;;
            8) req="${R8}"; t=beta; v=1 ;;
        esac
        [[ -n "${req}" ]] || continue
        vals_write "${req}" "{\"${C_REQ}\":\"req-${n}\",\"${C_TXT}\":\"${t}\",\"${C_NUM}\":${v}}"
        case "${VW_HTTP}" in
            2??) ;;
            *) SEED_FAILS="${SEED_FAILS} 需求${n}=${req}:HTTP=${VW_HTTP}" ;;
        esac
    done
}

filter_expect() { # <编号> <查询串> <SQL 额外条件> <字段 code 列> <期望子集：每个返回行该字段值必须满足的判定函数>
    local id="$1" qs="$2" sqlc="$3" fcode="$4" expect_mode="$5" truth ids miss="" n row v id_got
    truth="$(truth_ids "$(cf_def_id "${fcode}")" "${sqlc}")"
    list_reqs "&${qs}"
    local http="${LQ_HTTP}" body="${LQ_BODY}"
    if [[ "${http}" != "200" ]]; then
        cf_ck "${id}" 0 "筛选 ${qs} → HTTP=${http} body=$(cf_snippet "${body}")" \
            "§4：cf_<code>=v / __in / __gte 必须与既有筛选 AND 叠加；未知 code 才 400 FIELD_NOT_FOUND"
        return 0
    fi
    ids="$(cf_ids "${body}")"
    cf_same_set "${ids}" "${truth}" || miss="${miss} 集合不同(结果=[${ids}] 真值=[${truth}])"
    n="$(cf_len "${body}")"
    while IFS= read -r row; do
        [[ -n "${row}" ]] || continue
        id_got="$(printf '%s' "${row}" | jq -r '(.id // .view.id) | tostring' 2>/dev/null)"
        v="$(printf '%s' "$(row_cf "${row}")" | jq -r --arg c "${fcode}" '(.[$c] // empty) | tostring' 2>/dev/null)"
        case "${expect_mode}" in
            eq_alpha) [[ "${v}" == "alpha" ]] || miss="${miss} 行${id_got} 值=[${v}]≠alpha" ;;
            in_ab) case "${v}" in alpha | beta) ;; *) miss="${miss} 行${id_got} 值=[${v}]∉{alpha,beta}" ;; esac ;;
            gte7) case "${v}" in '' | *[!0-9.-]*) miss="${miss} 行${id_got} 值=[${v}]非数字" ;; *) awk -v a="${v}" 'BEGIN{exit !(a+0>=7)}' || miss="${miss} 行${id_got} 值=[${v}]<7" ;; esac ;;
        esac
    done < <(cf_list "${body}" | jq -c '.[]?' 2>/dev/null)
    if [[ -z "${miss}" && -n "${ids// /}" ]]; then
        cf_ck "${id}" 1 "结果 ${n} 行与 SQL 真值集合相等，且逐行 ${fcode} 值自洽：[${ids}]"
    else
        cf_ck "${id}" 0 "期望 集合=[${truth}] 且逐行值自洽；实际 HTTP=${http} 行数=${n} 结果=[${ids}]；问题：${miss:-结果为空}" \
            "§4：筛选必须在 SQL 里下推（cf_<code> 走 custom_field_value 的连接），并沿用既有租户/项目/厂商 scope"
    fi
}

check_s5_1() {
    tables_ready S5-1 || return 0
    if [[ -z "${R1}" || -z "${F_TXT}" ]]; then fx_missing S5-1 "需求/文本定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    seed_filter_values
    if [[ -n "${SEED_FAILS}" ]]; then
        cf_ck S5-1 0 "筛选夹具写入失败（真值比对会假绿，必须先红）：${SEED_FAILS}" \
            "先修 PUT /custom-fields/values（S3-1 同类问题）再看筛选"
        return 0
    fi
    filter_expect S5-1 "cf_${C_TXT}=alpha" "AND v.value_text='alpha'" "${C_TXT}" eq_alpha
}

check_s5_2() {
    tables_ready S5-2 || return 0
    if [[ -z "${R1}" || -z "${F_TXT}" ]]; then fx_missing S5-2 "需求/文本定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    filter_expect S5-2 "cf_${C_TXT}__in=alpha,beta" "AND v.value_text IN ('alpha','beta')" "${C_TXT}" in_ab
}

check_s5_3() {
    tables_ready S5-3 || return 0
    if [[ -z "${R1}" || -z "${F_NUM}" ]]; then fx_missing S5-3 "需求/数字定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    filter_expect S5-3 "cf_${C_NUM}__gte=7" "AND v.value_number >= 7" "${C_NUM}" gte7
}

check_s5_4() {
    tables_ready S5-4 || return 0
    if [[ -z "${R1}" || -z "${F_TXT}" ]]; then fx_missing S5-4 "需求/文本定义缺失" "先看 S0 前置与 S1-2"; return 0; fi
    # 既有筛选取「夹具需求真实所处的状态」，写死 DRAFT 会退化成 空∩空 的假绿。
    local st
    st="$(cf_sql "SELECT status FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R1} LIMIT 1" | head -n1)"
    if [[ -z "${st}" ]]; then fx_missing S5-4 "取不到夹具需求 ${R1} 的状态" "先看 S0 前置需求创建"; return 0; fi
    local truth ids_all ids_and miss="" n
    truth="$(cf_sql "SELECT DISTINCT r.id FROM requirement r
            JOIN custom_field_value v ON v.tenant_id=r.tenant_id AND v.biz_type='REQUIREMENT'
                 AND v.biz_id=r.id AND v.field_id=$(cf_def_id "${C_TXT}")
            WHERE r.tenant_id=${TENANT_ID} AND v.value_text='alpha' AND r.status='${st}'" | tr '\n' ' ')"
    list_reqs "&cf_${C_TXT}=alpha"
    ids_all="$(cf_ids "${LQ_BODY}")"
    list_reqs "&status=${st}&cf_${C_TXT}=alpha"
    local http="${LQ_HTTP}"
    ids_and="$(cf_ids "${LQ_BODY}")"
    n="$(cf_len "${LQ_BODY}")"
    [[ -n "${truth// /}" ]] || miss="${miss} 真值为空（夹具没落 alpha 值 + 状态 ${st}，无法证 AND）"
    cf_same_set "${ids_and}" "${truth}" || miss="${miss} 集合不同(结果=[${ids_and}] 真值=[${truth}])"
    cf_set_in "${ids_and}" "${ids_all}" || miss="${miss} AND 结果不是单条件结果的子集"
    # 还要证明 cf_ 单条件比 AND 更宽：否则「忽略 status」也会通过。
    cf_set_in "${ids_all}" "${ids_and}" || miss="${miss} 单条件结果不比 AND 宽（status 可能被忽略）"
    if [[ "${http}" == "200" && -z "${miss}" ]]; then
        cf_ck S5-4 1 "status=${st} AND cf_${C_TXT}=alpha → ${n} 行，等于两条真值交集 [${ids_and}]，且单条件结果 [${ids_all}] 严格更宽"
    else
        cf_ck S5-4 0 "期望 AND 叠加后=[${truth}]；实际 HTTP=${http} 行数=${n} 结果=[${ids_and}] 单条件=[${ids_all}]；问题：${miss}" \
            "§4：cf_ 参数必须与既有筛选（status/projectId/keyword…）AND 叠加，不能互相覆盖或忽略一个"
    fi
}

check_s5_5() {
    tables_ready S5-5 || return 0
    local c="cf_none${TAG_NUM}"
    list_reqs "&cf_${c}=x"
    local http="${LQ_HTTP}" ec; ec="$(cf_pick "${LQ_BODY}" '.code' '.error.code' '.detail.code')"
    if [[ "${http}" == "400" && "${ec}" == "FIELD_NOT_FOUND" ]]; then
        cf_ck S5-5 1 "未知 code cf_${c} → 400 FIELD_NOT_FOUND"
    else
        cf_ck S5-5 0 "期望 400 FIELD_NOT_FOUND；实际 HTTP=${http} code=${ec:-<空>} body=$(cf_snippet "${LQ_BODY}")" \
            "§4：cf_<code> 的 code 必须查定义；未知 code 一律 400 FIELD_NOT_FOUND（静默忽略会让前端打错字也『筛选成功』）"
    fi
}

# --------------------------------------------------------------------------- S6 审批必填

# 探测发布单挂哪个 bizType：§3.1 同时有 RELEASE 与 DEPLOY_ORDER，任务卡写 RELEASE、§8 写发布单（见报告 G5）。
dep_biz_probe() {
    # 发布单的字段挂在哪一级：契约 §8 S7 说「发布单 submit 拦」，§3.1 白名单同时有 RELEASE 与
    # DEPLOY_ORDER，两处都没写死 biz_id 是谁（报告 G5）。先按 RELEASE + biz_id=版本 id 探，
    # 写不进再用 DEPLOY_ORDER + biz_id=单据 id 兜底；探到的组合写进 DEP_BIZ 供后续用例复用。
    DEP_PROBE_LOG=""
    cf_values_put RELEASE "${CR_ID}" "{\"${C_REL}\":\"probe\"}"
    DEP_PROBE_LOG="RELEASE/bizId=${CR_ID} → HTTP=${VP_HTTP} $(cf_snippet "${VP_BODY}")"
    if cf_is2xx "${VP_HTTP}"; then
        DEP_BIZ="RELEASE"
        return 0
    fi
    cf_values_put DEPLOY_ORDER "${DEP_ID}" "{\"${C_REL}\":\"probe\"}"
    DEP_PROBE_LOG="${DEP_PROBE_LOG}；DEPLOY_ORDER/bizId=${DEP_ID} → HTTP=${VP_HTTP} $(cf_snippet "${VP_BODY}")"
    if cf_is2xx "${VP_HTTP}"; then
        DEP_BIZ="DEPLOY_ORDER"
        return 0
    fi
    DEP_BIZ=""
    return 1
}

# 清空该 bizType 的值（必填场景：先确保未填）。
dep_clear() {
    if [[ "${DEP_BIZ}" == "RELEASE" ]]; then
        cf_values_put RELEASE "${CR_ID}" '{}'
    else
        cf_values_put DEPLOY_ORDER "${DEP_ID}" '{}'
    fi
}

dep_fill_others() { # 把「除 C_REL 以外」的必填生效字段都填上，避免别人新加的必填字段把 submit 拦在别处
    # 背景：实现方在演示数据里加了 release_train 这类必填字段（§7 之外），发布单 submit 会先报它。
    # 本门禁只证明「C_REL 这一条必填拦得住、填上就放行」，所以先替其它必填字段填合规值，
    # 否则断言会被无关字段挡住而假红（这是环境事实，不是契约要件）。
    local biz="${DEP_BIZ:-RELEASE}" id body="{}" row code vt opt
    if [[ "${biz}" == "RELEASE" ]]; then id="${CR_ID}"; else id="${DEP_ID}"; fi
    cf_effective "${biz}"
    [[ "${EFF_HTTP}" == "200" ]] || { echo ""; return 1; }
    while IFS=$'\t' read -r code vt opt; do
        [[ -z "${code}" || "${code}" == "${C_REL}" ]] && continue
        case "${vt}" in
            NUMBER) body="$(printf '%s' "${body}" | jq -c --arg k "${code}" '. + {($k): 1}')" ;;
            DATE) body="$(printf '%s' "${body}" | jq -c --arg k "${code}" '. + {($k): "2026-12-01"}')" ;;
            SELECT) body="$(printf '%s' "${body}" | jq -c --arg k "${code}" --arg v "${opt}" '. + {($k): $v}')" ;;
            MULTI_SELECT) body="$(printf '%s' "${body}" | jq -c --arg k "${code}" --arg v "${opt}" '. + {($k): [$v]}')" ;;
            USER) body="$(printf '%s' "${body}" | jq -c --arg k "${code}" --argjson v "${PM_ID:-1}" '. + {($k): ($v|tostring)}')" ;;
            *) body="$(printf '%s' "${body}" | jq -c --arg k "${code}" '. + {($k): "gate"}')" ;;
        esac
    done < <(printf '%s' "${EFF_BODY}" | jq -r '
        (if type=="array" then . else (.items // .list // .rows // .records // .data // []) end)
        | .[] | select(.required == true)
        | [ .code, .valueType, ((.options // []) | (.[0].value // "")) ] | @tsv' 2>/dev/null)
    dep_put "${body}"
    echo "${body}"
    return 0
}

dep_put() { # <values-json>
    if [[ "${DEP_BIZ}" == "RELEASE" ]]; then
        cf_values_put RELEASE "${CR_ID}" "$1"
    else
        cf_values_put DEPLOY_ORDER "${DEP_ID}" "$1"
    fi
}

check_s6_1() {
    tables_ready S6-1 || return 0
    if [[ -z "${DEP_ID}" || -z "${CR_ID}" ]]; then fx_missing S6-1 "版本/发布单夹具缺失" "先看 S0 前置（POST /releases、POST /deploy-orders）"; return 0; fi
    if [[ -z "${F_REL_REL}" && -z "${F_REL_DEP}" ]]; then fx_missing S6-1 "发布必填定义未建成" "先看 S0 前置（bizType=RELEASE/DEPLOY_ORDER 的必填字段）"; return 0; fi
    if ! dep_biz_probe; then
        cf_ck S6-1 0 "RELEASE 与 DEPLOY_ORDER 两个 bizType 都写不进发布单的值：${DEP_PROBE_LOG}" \
            "§4：PUT /custom-fields/values?bizType=…&bizId= 必须支持发布单实体；§3.1 白名单含 RELEASE 与 DEPLOY_ORDER，契约没写发布单用哪个（报告 G5）"
        return 0
    fi
    dep_clear
    # 先把「别的」必填字段填上，只留 C_REL 空着，这样 400 FIELD_REQUIRED 才指向本门禁要证的字段。
    local others; others="$(dep_fill_others)"
    cf_post "/api/req/deploy-orders/${DEP_ID}/submit" '{}'
    local http="${HTTP_CODE}" ec; ec="$(cf_pick "${HTTP_BODY}" '.code' '.error.code' '.detail.code')"
    local fcode; fcode="$(cf_pick "${HTTP_BODY}" '.detail.fieldCode' '.fieldCode')"
    if [[ "${http}" == "400" && "${ec}" == "FIELD_REQUIRED" && "${fcode}" == "${C_REL}" ]]; then
        cf_ck S6-1 1 "发布单（bizType=${DEP_BIZ}）必填 ${C_REL} 未填 → submit 400 FIELD_REQUIRED（detail.fieldCode=${fcode:-<无>}；其它必填已预填 ${others}）"
    else
        cf_ck S6-1 0 "期望 submit 400 FIELD_REQUIRED；实际 HTTP=${http} code=${ec:-<空>} body=$(cf_snippet "${HTTP_BODY}")" \
            "R3：发布单 submit 前必须校验必填自定义字段（400 FIELD_REQUIRED + detail.fieldCode），且排在准入判定之前"
    fi
}

check_s6_2() {
    tables_ready S6-2 || return 0
    if [[ -z "${DEP_ID}" || -z "${DEP_BIZ}" ]]; then fx_missing S6-2 "发布单或 bizType 探测失败" "先看 S6-1"; return 0; fi
    # 填上 C_REL 的同时把其它必填字段一并填合规（别人新加的必填字段不该让本断言红）。
    local base; base="$(dep_fill_others)"
    dep_put "$(printf '%s' "${base}" | jq -c --arg k "${C_REL}" '. + {($k): "gate-rel"}')"
    local put_http="${VP_HTTP}"
    cf_post "/api/req/deploy-orders/${DEP_ID}/submit" '{}'
    local http="${HTTP_CODE}" ec; ec="$(cf_pick "${HTTP_BODY}" '.code' '.error.code' '.detail.code')"
    # R3 要证明的是「拦的是值，不是流程」：填上值以后同一个 submit 不得再报 FIELD_REQUIRED。
    # 设计 §8 S7 原文允许「填好后 409/200」——409 若是准入/GatePort 的业务码（ADMISSION_FAILED、
    # GATE_BLOCKED 等），说明自定义字段这一关已经放行了，属于放行；只有仍报 FIELD_REQUIRED
    # 或压根没到业务层（5xx/404）才算没放行。这里把观察到的码打出来，不猜。
    local released=0
    if [[ "${http}" == "200" ]]; then
        released=1
    elif [[ "${http}" == "409" && -n "${ec}" && "${ec}" != "FIELD_REQUIRED" ]]; then
        released=1
    fi
    if cf_is2xx "${put_http}" && ((released == 1)); then
        if [[ "${http}" == "200" ]]; then
            cf_ck S6-2 1 "填上 ${C_REL}=gate-rel（PUT ${put_http}）后同一单 submit → 200（必填闸门放行且准入通过）"
        else
            cf_ck S6-2 1 "填上 ${C_REL}=gate-rel（PUT ${put_http}）后同一单 submit → ${http} ${ec}（自定义字段闸门已放行，停在准入判定；§8 S7 允许 409/200）"
        fi
    else
        cf_ck S6-2 0 "期望 PUT 2xx + submit 不再报 FIELD_REQUIRED；实际 PUT=${put_http} submit=${http} code=${ec:-<空>} 版本状态=${CR_STATUS:-?}（锁定 HTTP=${CR_LOCK_HTTP:-?}）body=$(cf_snippet "${HTTP_BODY}")" \
            "R3：必填字段填上后必须放行（仍 400 FIELD_REQUIRED = 校验的是别的实体/bizType；5xx = 必填校验自己炸了；RELEASE_NOT_LOCKED = 先 POST /releases/{id}/approval 锁版本）"
    fi
}

check_s6_3() {
    tables_ready S6-3 || return 0
    if [[ -z "${DEP_ID}" || -z "${DEP_BIZ}" ]]; then fx_missing S6-3 "发布单/bizType 探测失败" "先看 S6-1"; return 0; fi
    # 「审批实例能看到只读值」有两条合法入口：① 发布单所属实体的值接口；② 发布单详情自带的
    # customFields。实现把值挂在版本上（biz_id=release.id），所以①按 DEP_BIZ 对应的 id 去读。
    if [[ "${DEP_BIZ}" == "RELEASE" ]]; then
        cf_values_get RELEASE "${CR_ID}"
    else
        cf_values_get DEPLOY_ORDER "${DEP_ID}"
    fi
    local v_http="${VG_HTTP}" vsig; vsig="$(cf_sig "${VG_VALUES}" "")"
    cf_get "/api/req/deploy-orders/${DEP_ID}"
    local http="${HTTP_CODE}" csig; csig="$(cf_sig "$(row_cf "${HTTP_BODY}")" "")"
    local ok=0
    case "${vsig}" in *"${C_REL}=gate-rel"*) ok=1 ;; esac
    case "${csig}" in *"${C_REL}=gate-rel"*) ok=1 ;; esac
    if [[ "${ok}" == "1" ]]; then
        cf_ck S6-3 1 "审批侧能读到只读值：值接口 ${DEP_BIZ}#${CR_ID} HTTP=${v_http} → ${vsig:-<空>}；发布单详情 customFields=${csig:-<空>}"
    else
        cf_ck S6-3 0 "期望 发布单/版本侧能读到 ${C_REL}=gate-rel；实际 值接口(${DEP_BIZ}) HTTP=${v_http} [${vsig:-<空>}]，发布单详情 HTTP=${http} customFields=[${csig:-<空>}]" \
            "R3/§4：审批实例必须能读到只读值（同一份 queries），否则审批人看不到必填内容"
    fi
}

# --------------------------------------------------------------------------- S7 隔离与权限

# 可见性真值不臆测角色名：以账号自己的需求列表为准，挑一条「它列表里没有、但租户内存在」的需求。
# （vendor1 在本库是 PMO 角色，看得见全部；拿它当「厂商不可见」的反例会假红——见报告 G4。）
s7_probe_req() { # 造一条「不属于任何受限账号厂商」的需求，作为范围外取证对象；返回 id
    # 为什么需要它：种子里受限账号的可视范围取决于当时的项目/厂商分配，demo-reset 会重排；
    # 光靠「列表里没有」不一定是范围外（还可能是 PoolFilter 过滤），所以这里造一条确定范围外的：
    # PRJ-ORD 项目 + assignee_vendor_id=VEN-C，vpm1(VEN-A)/vendor2(VEN-B) 都不该看见。
    local dom org proj venc code id
    dom="$(cf_sql "SELECT id FROM biz_domain WHERE tenant_id=${TENANT_ID} AND code='ORD' LIMIT 1" | head -n1)"
    org="$(cf_sql "SELECT id FROM sys_org WHERE tenant_id=${TENANT_ID} ORDER BY id LIMIT 1" | head -n1)"
    proj="${D_ORD:-0}"
    venc="$(cf_sql "SELECT id FROM sys_vendor WHERE tenant_id=${TENANT_ID} AND code='VEN-C' LIMIT 1" | head -n1)"
    S7_PROBE_N=$(( ${S7_PROBE_N:-0} + 1 ))
    code="CFS7P${TAG_NUM}${S7_PROBE_N}"
    cf_sql "INSERT INTO requirement
        (tenant_id, code, type, status, priority, title, domain_id, origin_org_id, project_id,
         reporter_id, assignee_vendor_id, owner_vendor_id, created_by, updated_by, version)
        VALUES (${TENANT_ID}, '${code}', 'BUS', 'DRAFT', 'P2', 'S7 范围外探针 ${GATE_TAG}',
                ${dom:-0}, ${org:-0}, ${proj:-0}, ${PM_ID:-1}, ${venc:-0}, ${venc:-0},
                ${PM_ID:-1}, ${PM_ID:-1}, 0)"
    id="$(cf_sql "SELECT id FROM requirement WHERE tenant_id=${TENANT_ID} AND code='${code}' LIMIT 1" | head -n1)"
    case "${id}" in '' | *[!0-9]*) printf ''; return 1 ;; esac
    record_rid "${id}"
    printf '%s' "${id}"
}

pick_invisible_req() { # <account>；成功时设置 INV_ACCT/INV_ID/INV_VIS_N/INV_TOTAL 并返回 0
    # 「不可见」必须是**范围不可见**，不能只是「列表里没有」：
    # /requirements 还要过 PoolFilter（status/type 等），一条 DRAFT 需求可能只是被池子过滤掉，
    # 而它的值对同一账号仍然属于可见范围——拿这种 id 断言 values 必须 404 会假红。
    # 所以候选 id 要再过一道详情：GET /requirements/{id} 对该账号回业务 404 才算范围不可见。
    INV_ACCT="$1"; INV_ID=""; INV_VIS_N=""; INV_TOTAL=""
    cf_login "${INV_ACCT}" || return 1
    list_reqs "&size=${CF_PAGE_SIZE}"
    local vis; vis="$(cf_ids "${LQ_BODY}")"
    INV_VIS_N="$(printf '%s' "${vis}" | wc -w | tr -d ' ')"
    INV_TOTAL="$(cf_sql "SELECT COUNT(*) FROM requirement WHERE tenant_id=${TENANT_ID}" | head -n1)"
    local cand dhttp
    for cand in $(cf_sql "SELECT id FROM requirement WHERE tenant_id=${TENANT_ID} ORDER BY id DESC LIMIT 60"); do
        case " ${vis} " in *" ${cand} "*) continue ;; esac
        cf_get "/api/req/requirements/${cand}"
        dhttp="${HTTP_CODE}"
        # 「范围外」的取证口径：详情 404（业务码）或 403 OUT_OF_SCOPE——都表示这个账号看不到它；
        # 200 说明只是被池子过滤（status/type），不属于范围不可见，跳过（拿它断言会假红）。
        if cf_biz_404 "${dhttp}" "${HTTP_BODY}" \
            || { [[ "${dhttp}" == "403" ]] && [[ -n "$(cf_err_code "${HTTP_BODY}")" ]]; }; then
            INV_ID="${cand}"
            return 0
        fi
    done
    # 现有需求里找不到范围外的，就造一条（PRJ-ORD + VEN-C）再验一次详情 404。
    local probe_id
    probe_id="$(s7_probe_req)"
    if [[ -n "${probe_id}" ]]; then
        cf_get "/api/req/requirements/${probe_id}"
        if cf_biz_404 "${HTTP_CODE}" "${HTTP_BODY}" \
            || { [[ "${HTTP_CODE}" == "403" ]] && [[ -n "$(cf_err_code "${HTTP_BODY}")" ]]; }; then
            INV_ID="${probe_id}"
            return 0
        fi
    fi
    return 1
}

check_s7_1() {
    tables_ready S7-1 || return 0
    local acct found="" http="" code="" acct_used="" id_used="" admin_http=""
    for acct in vpm1 vendor2 dev1; do
        if pick_invisible_req "${acct}"; then found="${acct}"; break; fi
    done
    if [[ -z "${found}" ]]; then
        restore_admin
        cf_ck S7-1 0 "构造不出「不可见需求」：vpm1/vendor2/dev1 的列表都覆盖了租户内全部需求" \
            "隔离断言需要一个看得见范围受限的账号；请确认 t1 种子里 vpm1/vendor2 的项目可见范围（R7）"
        return 0
    fi
    acct_used="${INV_ACCT}"; id_used="${INV_ID}"
    cf_values_get REQUIREMENT "${id_used}"
    http="${VG_HTTP}"; code="$(cf_pick "${VG_BODY}" '.code' '.error.code' '.detail.code')"
    local body="${VG_BODY}"
    restore_admin
    cf_values_get REQUIREMENT "${id_used}"
    admin_http="${VG_HTTP}"
    if [[ "${http}" == "404" && -n "${code}" && "${admin_http}" == "200" ]]; then
        cf_ck S7-1 1 "${acct_used} 读不可见需求 id=${id_used} 的值 → 404 ${code}（业务 404，不泄露存在性）；同一 id 管理员 200"
    else
        cf_ck S7-1 0 "期望 ${acct_used} 读 id=${id_used} → 404 且管理员 200；实际 ${acct_used} HTTP=${http} code=${code:-<空>} 管理员 HTTP=${admin_http} body=$(cf_snippet "${body}")" \
            "R7：值读写必须经过 ScopeSql + 项目过滤；不可见实体一律 404（403 会泄露「这条需求存在」）"
    fi
}

check_s7_2() {
    tables_ready S7-2 || return 0
    local acct found=""
    for acct in vpm1 vendor2 dev1; do
        if pick_invisible_req "${acct}"; then found="${acct}"; break; fi
    done
    if [[ -z "${found}" ]]; then
        restore_admin
        cf_ck S7-2 0 "构造不出「不可见需求」：vpm1/vendor2/dev1 都看得见全部需求（同 S7-1）" \
            "隔离断言需要一个范围受限的账号；先修 S7-1 的前提"
        return 0
    fi
    local acct_used="${INV_ACCT}" id_used="${INV_ID}" before after http code
    restore_admin
    # 管理员先写一个哨兵值，再让受限账号去改它；被拒时库内必须还是哨兵。
    cf_values_put REQUIREMENT "${id_used}" "{\"${C_REQ}\":\"s7-sentinel\"}"
    before="$(db_value_of "${id_used}" "${C_REQ}")"
    cf_login "${acct_used}" || { restore_admin; cf_ck S7-2 0 "${acct_used} 登录失败" "看 gate-fixture 种子"; return 0; }
    cf_values_put REQUIREMENT "${id_used}" "{\"${C_REQ}\":\"hacked\"}"
    http="${VP_HTTP}"; code="$(cf_pick "${VP_BODY}" '.code' '.error.code' '.detail.code')"
    restore_admin
    after="$(db_value_of "${id_used}" "${C_REQ}")"
    if [[ "${http}" == "404" && -n "${code}" && "${after}" == "s7-sentinel" ]]; then
        cf_ck S7-2 1 "${acct_used} 写不可见需求 id=${id_used} → 404 ${code}，库内值仍是 s7-sentinel（未越权改写）"
    else
        cf_ck S7-2 0 "期望 ${acct_used} 写 id=${id_used} → 404 且库内不变（哨兵 s7-sentinel）；实际 HTTP=${http} code=${code:-<空>} 写前=[${before}] 写后=[${after}]" \
            "R7：写入同样要过 scope 校验（404 而非 403），并且被拒时不得留下半条值行"
    fi
}


check_s7_3() {
    tables_ready S7-3 || return 0
    if [[ -z "${R1}" ]]; then fx_missing S7-3 "需求 R1 夹具缺失" "先看 S0 前置"; return 0; fi
    T2_CODE="cf${TAG_NUM}"
    cf_post /api/req/admin/tenants "$(jq -cn --arg c "${T2_CODE}" --arg n "自定义字段门禁租户 ${GATE_TAG}" '{code:$c,name:$n}')"
    local t_http="${HTTP_CODE}"
    T2_ID="$(cf_pick "${HTTP_BODY}" '.id' '.tenantId' '.tenant.id')"
    case "${T2_ID}" in '' | *[!0-9]*) T2_ID="" ;; esac
    if [[ -z "${T2_ID}" || "${t_http}" != "201" ]]; then
        restore_admin
        cf_ck S7-3 0 "t2 租户建不出来（HTTP=${t_http} body=$(cf_snippet "${HTTP_BODY}")）" \
            "POST /api/req/admin/tenants 必须能建租户（跨租户用例的前提）；建不出来就无法证明跨租户 404"
        return 0
    fi
    if ! cf_login_tenant "${T2_CODE}" admin "${CF_ADMIN_PASS}"; then
        restore_admin
        cf_ck S7-3 0 "t2(${T2_CODE}) admin 登录失败" "检查 TenantProvisioner 是否给新租户建了 admin 用户"
        return 0
    fi
    local t2_tenant="${API_TENANT}"
    cf_values_get REQUIREMENT "${R1}"
    local v_http="${VG_HTTP}" v_code; v_code="$(cf_pick "${VG_BODY}" '.code' '.error.code' '.detail.code')"
    cf_admin_list REQUIREMENT
    local l_http="${AFL_HTTP}" t1_leak=0 code
    for code in ${C_TXT} ${C_NUM} ${C_REQ}; do
        case " $(cf_codes "${AFL_BODY}") " in *" ${code} "*) t1_leak=1 ;; esac
    done
    restore_admin
    if [[ "${v_http}" == "404" && -n "${v_code}" && "${l_http}" == "200" && "${t1_leak}" == "0" ]]; then
        cf_ck S7-3 1 "t2(id=${T2_ID}) 读 t1 需求值 → 404 ${v_code}；t2 定义列表 0 条 t1 定义（租户隔离：t2 tenant=${t2_tenant}）"
    else
        cf_ck S7-3 0 "期望 t2 读值 404（带 code）且看不到 t1 定义；实际 值 HTTP=${v_http} code=${v_code:-<空>} 定义列表=${l_http} t1 泄露=${t1_leak}" \
            "R7：租户隔离由 TENANT_ID 承担；值/定义都必须带 tenant_id 过滤，跨租户 404 且列表不串租户"
    fi
}

check_s7_4() {
    tables_ready S7-4 || return 0
    local miss="" u http ec perm_body
    # 显式 DENY 的三个角色（§6：DEV/QA/VENDOR_PM）
    for u in dev1 qa1 vpm1; do
        if ! cf_login "${u}"; then miss="${miss} ${u}登录失败"; continue; fi
        perm_body="$(jq -cn --arg b REQUIREMENT --arg c "${C_PERM}${u}" --arg n "权限探针 ${u} ${GATE_TAG}" \
            '{bizType:$b, code:$c, name:$n, valueType:"TEXT", required:false, sortNo:400}')"
        cf_admin_create "${perm_body}"
        http="${ADC_HTTP}"; ec="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
        [[ "${http}" == "403" ]] || miss="${miss} ${u}(${http}/${ec:-<空>})"
        [[ -n "${ADC_ID}" ]] && db_exec "DELETE FROM custom_field_def WHERE tenant_id=${TENANT_ID} AND id=${ADC_ID}"
    done
    # ALLOW 的两个角色（PLATFORM_ADMIN + PMO）
    local allow_miss="" allow_ok=0
    for u in admin tl1; do
        if ! cf_login "${u}"; then allow_miss="${allow_miss} ${u}登录失败"; continue; fi
        perm_body="$(jq -cn --arg b REQUIREMENT --arg c "${C_PERM}${u}" --arg n "权限探针 ${u} ${GATE_TAG}" \
            '{bizType:$b, code:$c, name:$n, valueType:"TEXT", required:false, sortNo:401}')"
        cf_admin_create "${perm_body}"
        http="${ADC_HTTP}"
        if [[ "${http}" == "201" ]]; then allow_ok=$((allow_ok + 1)); fi
        [[ -n "${ADC_ID}" ]] && record_fid "${ADC_ID}"
    done
    restore_admin
    if [[ -z "${miss}" && "${allow_ok}" == "2" && -z "${allow_miss}" ]]; then
        cf_ck S7-4 1 "custom_field.manage：dev1/qa1/vpm1 → 403；admin/tl1(PMO) → 201（2/2）"
    else
        cf_ck S7-4 0 "期望 dev1/qa1/vpm1 403 且 admin/tl1 201；实际 DENY：${miss:-全部 403}；ALLOW 成功 ${allow_ok}/2 ${allow_miss}" \
            "§6：新动作 custom_field.manage（PLATFORM_ADMIN/PMO ALLOW，DEV/QA/VENDOR_PM DENY）+ 新页面 admin.custom-fields；改矩阵要同步 §9 的计数。注意 vendor1 的种子角色就是 PMO（任务卡写 vendor1→403 与 §6 的 PMO ALLOW 冲突，见报告 G4）"
    fi
}

# --------------------------------------------------------------------------- S8 自检与回退

check_s8_1() {
    local n="${#CF_M_IDS[@]}"
    if (( n >= CF_MIN_ASSERTIONS )); then
        cf_ck S8-1 1 "本轮断言 ${n} 条 ≥ ${CF_MIN_ASSERTIONS}（S1–S8 全覆盖）"
    else
        cf_ck S8-1 0 "断言只有 ${n} 条（<${CF_MIN_ASSERTIONS}）" "CUSTOM_FIELD_MANIFEST 至少登记 ${CF_MIN_ASSERTIONS} 条"
    fi
}

check_s8_2() {
    tables_ready S8-2 || return 0
    # 负向自检①：同一个非法 bizType 判据必须给出 400（不是 500、不是 201）——换新 code 再打一次。
    def_create "NOT_A_BIZ_${TAG_NUM}" "cf_neg${TAG_NUM}" "负向自检 bizType ${GATE_TAG}" TEXT 0 500
    local http="${DC_HTTP}" ec; ec="$(cf_pick "${ADC_BODY}" '.code' '.error.code' '.detail.code')"
    local dbn; dbn="$(cf_def_count "cf_neg${TAG_NUM}" "NOT_A_BIZ_${TAG_NUM}")"
    if [[ "${http}" == "400" && "${ec}" == "INVALID_BIZ_TYPE" && "${dbn}" == "0" ]]; then
        cf_ck S8-2 1 "负向自检①：bizType=NOT_A_BIZ_${TAG_NUM} → 400 INVALID_BIZ_TYPE（不是 500/201），DB 0 行"
    else
        cf_ck S8-2 0 "负向自检①失败：期望 400 INVALID_BIZ_TYPE；实际 HTTP=${http} code=${ec:-<空>} DB=${dbn}" \
            "若这里是 500，说明白名单校验抛的是 NPE/IllegalArgument 而不是 ApiException(400, INVALID_BIZ_TYPE)"
    fi
}

required_json_sql() { # <bizType> <projectId> <excludeCode>：按 DB 定义生成合规值对象（不含 excludeCode）
    # 用途：别人新加的必填字段不该把本门禁的「填了就放行」断言挡在别处，
    # 但也不能瞎填——按 value_type 给合规值，SELECT/MULTI 取第一个选项，USER 用 PM。
    local biz="${1:-REQUIREMENT}" pid="${2:-0}" excl="${3:-}" out="{}" code vt opt
    while IFS=$'\t' read -r code vt opt; do
        [[ -z "${code}" || "${code}" == "${excl}" ]] && continue
        case "${vt}" in
            NUMBER) out="$(printf '%s' "${out}" | jq -c --arg k "${code}" '. + {($k): 1}')" ;;
            DATE) out="$(printf '%s' "${out}" | jq -c --arg k "${code}" '. + {($k): "2026-12-01"}')" ;;
            SELECT) out="$(printf '%s' "${out}" | jq -c --arg k "${code}" --arg v "${opt}" '. + {($k): $v}')" ;;
            MULTI_SELECT) out="$(printf '%s' "${out}" | jq -c --arg k "${code}" --arg v "${opt}" '. + {($k): [$v]}')" ;;
            USER) out="$(printf '%s' "${out}" | jq -c --arg k "${code}" --argjson v "${PM_ID:-1}" '. + {($k): ($v|tostring)}')" ;;
            *) out="$(printf '%s' "${out}" | jq -c --arg k "${code}" '. + {($k): "gate"}')" ;;
        esac
    done < <(cf_sql "SELECT d.code, d.value_type,
                COALESCE(JSON_UNQUOTE(JSON_EXTRACT(d.options_json,'\$[0].value')),'')
            FROM custom_field_def d
            WHERE d.tenant_id=${TENANT_ID} AND d.biz_type='${biz}' AND d.required=1 AND d.enabled=1
              AND (d.scope_project_id IS NULL OR d.scope_project_id=${pid:-0})
            ORDER BY d.sort_no, d.id")
    printf '%s' "${out}"
}

check_s8_3() {
    tables_ready S8-3 || return 0
    if [[ -z "${R4}" ]]; then fx_missing S8-3 "需求 R4 夹具缺失" "先看 S0 前置"; return 0; fi
    guard_fixture S8-3 "${R4}" || return 0
    R4_PID="$(cf_sql "SELECT COALESCE(project_id,0) FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R4} LIMIT 1" | head -n1)"
    # 负向自检②：必填拦截确实拦住——同一需求先被拦（400 FIELD_REQUIRED），填值后同一请求 200。
    vals_write "${R4}" "{\"${C_TXT}\":\"beta\"}"
    local blocked=0 w="$VW_HTTP" wc; wc="$(cf_pick "${VW_BODY}" '.code' '.error.code' '.detail.code')"
    if [[ "${w}" == "400" && "${wc}" == "FIELD_REQUIRED" ]]; then
        blocked=1
    else
        cf_post "/api/req/requirements/${R4}/actions" '{"action":"submit"}'
        if [[ "${HTTP_CODE}" == "400" && "$(cf_pick "${HTTP_BODY}" '.code' '.error.code' '.detail.code')" == "FIELD_REQUIRED" ]]; then
            blocked=1
        fi
    fi
    # 填值时把「其它」必填字段也填合规（别人新加的必填字段不该让本断言红）。
    local others fill_body
    others="$(required_json_sql REQUIREMENT "${R4_PID:-0}" "${C_REQ}")"
    fill_body="$(printf '%s' "${others}" | jq -c --arg k "${C_REQ}" '. + {($k): "filled"}')"
    vals_write "${R4}" "${fill_body}"
    local fill_http="${VW_HTTP}"
    cf_post "/api/req/requirements/${R4}/actions" '{"action":"submit"}'
    local s_http="${HTTP_CODE}" s_code s_field
    s_code="$(cf_pick "${HTTP_BODY}" '.code' '.error.code' '.detail.code')"
    s_field="$(cf_pick "${HTTP_BODY}" '.detail.fieldCode' '.fieldCode')"
    if [[ "${blocked}" == "1" ]] && cf_is2xx "${fill_http}" && [[ "${s_http}" == "200" ]]; then
        cf_ck S8-3 1 "负向自检②：未填必填时被拦（400 FIELD_REQUIRED），填值后同一 submit → 200"
    else
        cf_ck S8-3 0 "负向自检②失败：期望 先拦后放；实际 被拦=${blocked} 填值=${fill_http} submit=${s_http}/${s_code:-<空>} fieldCode=${s_field:-<无>} 已填=${fill_body}" \
            "必填校验不能只拦不放（也不能只放不拦）：填值后同一请求必须 200；若 fieldCode 是别的字段，说明还有未预填的必填项"
    fi
}

check_s8_4() {
    tables_ready S8-4 || return 0
    if [[ -z "${R1}" ]]; then fx_missing S8-4 "需求 R1 夹具缺失" "先看 S0 前置"; return 0; fi
    guard_fixture S8-4 "${R1}" || return 0
    # 负向自检③：隔离可见性判据——把可见范围改大（换成 admin）必须让「不可见」判定变红。
    if ! cf_login vendor1; then
        cf_ck S8-4 0 "负向自检③失败：vendor1 登录失败" "t1 种子里必须有 vendor1"
        restore_admin
        return 0
    fi
    list_reqs ""
    local v_ids; v_ids="$(cf_ids "${LQ_BODY}")"
    local v_http="${LQ_HTTP}"
    restore_admin
    list_reqs ""
    local a_ids; a_ids="$(cf_ids "${LQ_BODY}")"
    local a_http="${LQ_HTTP}"
    local in_v=0 in_a=0
    case " ${v_ids} " in *" ${R1} "*) in_v=1 ;; esac
    case " ${a_ids} " in *" ${R1} "*) in_a=1 ;; esac
    if [[ "${v_http}" == "200" && "${a_http}" == "200" && "${in_v}" == "0" && "${in_a}" == "1" ]] && ! cf_same_set "${v_ids}" "${a_ids}"; then
        cf_ck S8-4 1 "负向自检③：R1 对 vendor1 不可见（${#v_ids} 字符集）、对 admin 可见 → 判据随范围变化，不是永真"
    else
        cf_ck S8-4 0 "负向自检③失败：期望 R1 ∈ admin 列表且 ∉ vendor1 列表、两集合不同；实际 vendor1(HTTP=${v_http}) 含R1=${in_v} admin(HTTP=${a_http}) 含R1=${in_a} 集合相同=$([[ "$(cf_same_set "${v_ids}" "${a_ids}" && echo yes)" == yes ]] && echo yes || echo no)" \
            "若两者集合相同，说明隔离口径没生效（S7-1/S7-2 会一起失去意义）；先查 ScopeSql 与 vendor_id 过滤"
    fi
}

check_s8_5() {
    tables_ready S8-5 || return 0
    if [[ -z "${R6}" || -z "${C_GONE}" ]]; then fx_missing S8-5 "需求 R6 / 回退定义缺失" "先看 S0 前置"; return 0; fi
    guard_fixture S8-5 "${R6}" || return 0
    vals_write "${R6}" "{\"${C_REQ}\":\"req-6\",\"${C_GONE}\":\"bye\"}"
    local w="${VW_HTTP}"
    cf_admin_delete "$(cf_def_id "${C_GONE}")"
    local d_http="${ADD_HTTP}"
    cf_effective REQUIREMENT
    local in_eff; in_eff="$(eff_count "${EFF_BODY}" "${C_GONE}")"
    list_reqs "&cf_${C_GONE}=bye"
    local f_http="${LQ_HTTP}" f_code; f_code="$(cf_pick "${LQ_BODY}" '.code' '.error.code' '.detail.code')"
    local dbn; dbn="$(cf_def_count "${C_GONE}")"
    if cf_is2xx "${w}" && [[ "${d_http}" == "200" || "${d_http}" == "204" ]] && [[ "${in_eff}" == "0" && "${dbn}" == "0" \
        && "${f_http}" == "400" && "${f_code}" == "FIELD_NOT_FOUND" ]]; then
        cf_ck S8-5 1 "回退：删定义（${d_http}）后生效集无该 code、DB 0 行、按该 code 筛选 → 400 FIELD_NOT_FOUND"
    else
        cf_ck S8-5 0 "期望 写值2xx + 删除200/204 + 生效集0 + DB0 + 筛选400 FIELD_NOT_FOUND；实际 写=${w} 删除=${d_http} 生效集=${in_eff} DB=${dbn} 筛选=${f_http}/${f_code:-<空>}" \
            "回退必须双向一致：定义删了，生效集与筛选都不得再认这个 code（否则前端缓存/筛选仍会 200 返回空集）"
    fi
}

# --------------------------------------------------------------------------- teardown

cleanup_tenant() { # <tenantId> <tenantCode>
    local tid="$1" code="$2" tables tbl
    case "${tid}" in '' | *[!0-9]*) return 0 ;; esac
    tables="$(cf_sql "SELECT table_name FROM information_schema.columns WHERE table_schema=DATABASE() AND column_name='tenant_id' AND table_name<>'sys_tenant'")"
    for tbl in ${tables}; do
        db_exec "DELETE FROM \`${tbl}\` WHERE tenant_id=${tid}"
    done
    db_exec "DELETE FROM sys_tenant WHERE id=${tid}"
    cf_info "t2 清理：tenant_id=${tid} code=${code} tables=$(printf '%s' "${tables}" | wc -l | tr -d ' ')"
}

teardown_fixture() {
    if [[ "${TEARDOWN_DONE}" == "1" ]]; then
        return 0
    fi
    TEARDOWN_DONE=1
    trap - EXIT INT TERM
    if ! db_up; then
        cf_fatal "teardown 时 MySQL 不可达：无法确认残留（按残留未知处理）"
        CF_RESIDUE=-1
        return 0
    fi
    local T="${TENANT_ID:-0}"
    case "${T}" in '' | *[!0-9]*) T=0 ;; esac
    local fld_csv req_csv
    fld_csv="$(cf_csv_or0 "${RECORDED_FIELDS}")"
    req_csv="$(cf_csv_or0 "${RECORDED_REQS}")"
    cf_info "teardown：定义=[${fld_csv}] 需求=[${req_csv}] 版本=${CR_ID:-<空>} 发布单=${DEP_ID:-<空>} t2=${T2_ID:-<空>}"

    # 先子后父：值 → 定义 → 需求附属 → 需求 → 版本 → 发布单 → t2。
    # custom_field_value 按 field_id 与 biz_id 两条口径都删（漏一条就会算残留）。
    db_exec "DELETE FROM custom_field_value WHERE tenant_id=${T} AND field_id IN (${fld_csv})"
    db_exec "DELETE FROM custom_field_value WHERE tenant_id=${T} AND biz_id IN (${req_csv},${DEP_ID:-0})"
    db_exec "DELETE FROM custom_field_def WHERE tenant_id=${T} AND (id IN (${fld_csv}) OR code LIKE '%${TAG_NUM}%')"
    db_exec "DELETE FROM release_requirement WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM requirement_domain_rel WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM requirement_tag WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM requirement_follow WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM task WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM notification WHERE tenant_id=${T} AND biz_id IN (${req_csv},${DEP_ID:-0})"
    db_exec "DELETE FROM audit_log WHERE tenant_id=${T} AND biz_id IN (${req_csv},${DEP_ID:-0},${fld_csv})"
    db_exec "DELETE FROM attachment WHERE tenant_id=${T} AND biz_id IN (${req_csv})"
    db_exec "DELETE FROM wf_history WHERE tenant_id=${T} AND instance_id IN (SELECT id FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv},${DEP_ID:-0}))"
    db_exec "DELETE FROM wf_task WHERE tenant_id=${T} AND instance_id IN (SELECT id FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv},${DEP_ID:-0}))"
    db_exec "DELETE FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv},${DEP_ID:-0})"
    db_exec "DELETE FROM requirement WHERE tenant_id=${T} AND (id IN (${req_csv}) OR title LIKE '%${GATE_TAG}%')"
    db_exec "DELETE FROM deploy_order_requirement WHERE tenant_id=${T} AND (deploy_order_id=${DEP_ID:-0} OR requirement_id IN (${req_csv}))"
    db_exec "DELETE FROM deploy_flow_snapshot WHERE tenant_id=${T} AND deploy_order_id=${DEP_ID:-0}"
    db_exec "DELETE FROM deploy_order WHERE tenant_id=${T} AND (id=${DEP_ID:-0} OR code LIKE '%${TAG_NUM}%')"
    db_exec "DELETE FROM milestone WHERE tenant_id=${T} AND release_id=${CR_ID:-0}"
    db_exec "DELETE FROM release_review WHERE tenant_id=${T} AND release_id=${CR_ID:-0}"
    db_exec "DELETE FROM \`release\` WHERE tenant_id=${T} AND (id=${CR_ID:-0} OR code LIKE '%${TAG_NUM}%')"

    if [[ -n "${T2_ID}" ]]; then
        cleanup_tenant "${T2_ID}" "${T2_CODE}"
    fi

    # 双口径残留：按 id（本轮记录集合）与按 tag（code/title LIKE GATE_TAG 或 TAG_NUM）。
    local res_by_id res_by_tag
    local i_f i_v i_r i_d i_rel i_dep
    i_f="$(cf_sql_num "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id=${T} AND id IN (${fld_csv})")"
    i_v="$(cf_sql_num "SELECT COUNT(*) FROM custom_field_value WHERE tenant_id=${T} AND field_id IN (${fld_csv})")"
    i_r="$(cf_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${T} AND id IN (${req_csv})")"
    i_d="$(cf_sql_num "SELECT COUNT(*) FROM deploy_order WHERE tenant_id=${T} AND id=${DEP_ID:-0}")"
    i_rel="$(cf_sql_num "SELECT COUNT(*) FROM \`release\` WHERE tenant_id=${T} AND id=${CR_ID:-0}")"
    i_dep="$(cf_sql_num "SELECT COUNT(*) FROM deploy_order_requirement WHERE tenant_id=${T} AND requirement_id IN (${req_csv})")"
    res_by_id=$((i_f + i_v + i_r + i_d + i_rel + i_dep))

    local t_f t_v t_r t_rel t_dep
    t_f="$(cf_sql_num "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id=${T} AND code LIKE '%${TAG_NUM}%'")"
    t_v="$(cf_sql_num "SELECT COUNT(*) FROM custom_field_value WHERE tenant_id=${T} AND field_id IN (SELECT id FROM custom_field_def WHERE code LIKE '%${TAG_NUM}%')")"
    t_r="$(cf_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${T} AND title LIKE '%${GATE_TAG}%'")"
    t_rel="$(cf_sql_num "SELECT COUNT(*) FROM \`release\` WHERE tenant_id=${T} AND name LIKE '%${GATE_TAG}%'")"
    t_dep="$(cf_sql_num "SELECT COUNT(*) FROM deploy_order WHERE tenant_id=${T} AND code LIKE '%${TAG_NUM}%'")"
    res_by_tag=$((t_f + t_v + t_r + t_rel + t_dep))

    local t2_res=0
    if [[ -n "${T2_ID}" ]]; then
        t2_res=$(( $(cf_sql_num "SELECT COUNT(*) FROM sys_tenant WHERE id=${T2_ID} OR code='${T2_CODE}'") \
            + $(cf_sql_num "SELECT COUNT(*) FROM sys_user WHERE tenant_id=${T2_ID}") \
            + $(cf_sql_num "SELECT COUNT(*) FROM custom_field_def WHERE tenant_id=${T2_ID}") \
            + $(cf_sql_num "SELECT COUNT(*) FROM custom_field_value WHERE tenant_id=${T2_ID}") ))
    fi
    CF_RESIDUE=$((res_by_id + res_by_tag + t2_res))
    cf_info "残留按 id：定义=${i_f} 值=${i_v} 需求=${i_r} 发布单=${i_d} 版本=${i_rel} 关联=${i_dep} → ${res_by_id}"
    cf_info "残留按 tag：定义=${t_f} 值=${t_v} 需求=${t_r} 版本=${t_rel} 发布单=${t_dep}；t2=${t2_res} → $((res_by_tag + t2_res))"
    [[ "${CF_RESIDUE}" == "0" ]] || cf_fatal "teardown 后仍有 ${CF_RESIDUE} 行残留（见上方双口径计数）"
    return 0
}

on_exit() {
    local rc=$?
    trap - EXIT INT TERM
    teardown_fixture
    exit "${rc}"
}
trap on_exit EXIT INT TERM

check_s8_6() {
    teardown_fixture
    if [[ "${CF_RESIDUE}" == "0" ]]; then
        cf_ck S8-6 1 "双口径残留 0（按 id 与按 tag 均为 0，含 t2 租户）"
    else
        cf_ck S8-6 0 "残留=${CF_RESIDUE}（按 id/tag 明细见 teardown 两行）" \
            "按 teardown 打印的表名补删；不要用 demo-reset 掩盖残余，也不要在断言里放宽成 >0 也 PASS"
    fi
}

# --------------------------------------------------------------------------- 主流程

build_fixtures

cf_section "S1 定义管理（6 bizType × 7 valueType / 错误码 / 不可变 / 禁用 / 级联删）"
check_s1_1
check_s1_2
check_s1_3
check_s1_4
check_s1_5
check_s1_6
check_s1_7
check_s1_8
check_s1_9
check_s1_10

cf_section "S2 生效集（演示字段 / sortNo 升序 / 项目级 / 覆盖 / 禁用）"
check_s2_1
check_s2_2
check_s2_3
check_s2_4
check_s2_5

cf_section "S3 值写入（全量替换 / 必填 / 类型 / 选项 / 保序去重 / 清空）"
check_s3_1
check_s3_2
check_s3_3
check_s3_4
check_s3_5
check_s3_6
check_s3_7
check_s3_8
check_s3_9

cf_section "S4 四处同源（详情 / 列表 / 导出 / 批量口径）"
check_s4_1
check_s4_2
check_s4_3
check_s4_4

cf_section "S5 列表筛选与 SQL 真值"
check_s5_1
check_s5_2
check_s5_3
check_s5_4
check_s5_5

cf_section "S6 审批必填（发布单 submit）"
check_s6_1
check_s6_2
check_s6_3

cf_section "S7 隔离与权限（厂商 / 跨租户 / 动作矩阵）"
check_s7_1
check_s7_2
check_s7_3
check_s7_4

cf_section "S8 自检、回退与收尾"
check_s8_1
check_s8_2
check_s8_3
check_s8_4
check_s8_5
check_s8_6

cf_summary
exit $?

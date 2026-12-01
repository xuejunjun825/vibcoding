#!/usr/bin/env bash
# project-model-verify.sh — R49「项目组 / 项目 / 产品 / 模块 + 项目级隔离」门禁。
#
# 契约：docs/teamflow/DESIGN-PROJECT-MODEL.md §3（V25 表）、§4（接口）、§5（隔离 R1–R7）、
#       §7（演示数据）、§8（验收 S1–S8）、§9（计数同步）。
#
# 36 条断言，八段（编号前缀 = 验收段，执行顺序 = 打印顺序）：
#   S1 主数据 CRUD（6）   项目组/产品/模块各建 1 条并可改、列表可见、code 重复 409、
#                         模块必须挂产品、/products/{id}/modules 恰 2 条且按 sort_no；
#   S2 多对多（4）        STOCK 同时启用给 ORD 与 INV、夹具项目两处启用同一产品、
#                         全量替换后多余产品消失、未启用产品挂需求 400 PRODUCT_NOT_IN_PROJECT；
#   S3 需求挂产品模块（6） PUT 落库、详情/列表/导出/版本详情四处同源（7 字段）、
#                         module 与 product 不匹配 400 MODULE_MISMATCH；
#   S4 列表筛选（3）      projectId/productId/moduleId 三组结果与 SQL 真值集合相等；
#   S5 项目隔离（5）      biz1 列表看不到 VEN-A、按 id 读 → 404、带头 → 403 PROJECT_FORBIDDEN、
#                         vpm1 带头只剩 VEN-A、admin 与 PMO 不受限；
#   S6 /projects/mine（3）dev1=2 / vpm1=1 / biz1=1；移除成员即时少 1；移除最后成员后列表变空；
#   S7 厂商与租户（3）    vendor1 只见本厂商行、vendor2 看不到 VEN-A 行、跨租户 t2 → 404；
#   S8 演示口径与收尾（6）3 项目/3 产品/8 模块/13 需求、project_product 归属、
#                         负向自检①②③（不存在 id→404、集合判据对多 1 个判异、隔离头确实改变结果）、
#                         teardown 按 id/按 tag 双口径残留 0。
#
# 用法：
#   bash scripts/project-model-verify.sh                 # 全量（需 make platform-up && platform-seed && platform-demo-reset）
#   bash scripts/project-model-verify.sh --dry-run       # 不联网，只打印 36 条断言（清单自检）
#   bash scripts/project-model-verify.sh --static-only   # 只跑不需要后端的静态自检（语法/清单/常量/约束）
#   NO_NET=1 bash scripts/project-model-verify.sh        # 同 --dry-run
#
# 约定（与 baseline-verify / editability-verify 一致）：
#   - 脚本自声明清单 PROJECT_MANIFEST；每条断言登记且只执行一次，结尾打印
#     `PROJECT_TOTAL=<清单条数> PASS=<n> FAIL=<n>`；FAIL>0 或清单有漏执行 → 退出码 1；
#   - 登录只用 scripts/lib/gate-fixture.sh 的 gate_login_as，不用 gate_fixture_begin/end（那会整租户 reset）；
#   - 每轮自造夹具（项目组/项目/产品/模块/需求全带 GATE_TAG 或 TAG_NUM）：API 建主数据 + DB 直插 5 条需求；
#     结尾 teardown 只按本轮 id / tag 精确删，并按「按 id」「按 tag」双口径断言残留 0；
#   - 演示数据只由 S2-1/S5/S6/S7/S8 只读校验，teardown 不碰演示行；
#   - 后端可能尚未落地：每条断言先看 HTTP 码，404/000 记 FAIL 并指出「接口未就绪」，
#     绝不 unbound variable / jq 崩掉，更不降级成 WARN；
#   - 禁止 `sleep` 掩盖未就绪：就绪一律走 pj_wait_ready 条件轮询（超时打印哪一步没就绪）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=lib.sh
source "${ROOT}/scripts/lib.sh"
# shellcheck source=lib/gate-fixture.sh
source "${ROOT}/scripts/lib/gate-fixture.sh"
# shellcheck source=tests/project/_lib.sh
source "${ROOT}/scripts/tests/project/_lib.sh"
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
PROJECT_MANIFEST=(
    "S1-1|项目组 CRUD：POST 201 → 列表可见 → PUT 改名生效（DB 复核）"
    "S1-2|项目组 code 重复 → 409 DUPLICATE_CODE（不带 code 的 409 不算）"
    "S1-3|产品 CRUD：POST 201 → GET /products 可见 → PUT 改名生效（DB 复核）"
    "S1-4|产品 code 重复 → 409 DUPLICATE_CODE"
    "S1-5|模块挂产品：2 条模块按 sort_no 升序返回，且 /products/{id}/modules 恰 2 条"
    "S1-6|模块守卫：缺 productId 非 2xx、同产品下 code 重复 409（不留孤儿模块）"
    "S2-1|多对多读：演示 STOCK 同时启用给 ORD 与 INV，两项目 ?projectId= 都含它"
    "S2-2|多对多写：夹具产品 F1 同时启用给 P_A 与 P_B，两项目列表都含 F1"
    "S2-3|全量替换：P_B 只留 F1 后 F2 从该项目列表消失，F1 仍在，重复 PUT 幂等"
    "S2-4|未启用产品挂需求 → 400 PRODUCT_NOT_IN_PROJECT 且 detail 带 projectId/productId"
    "S3-1|需求写口径：PUT productId/moduleId 后 requirement 行落库（DB 复核）"
    "S3-2|详情同源：view 上 projectId/projectCode/projectName/productId/productName/moduleId/moduleName"
    "S3-3|列表同源：?projectId= 的行与详情同 7 字段同名同值"
    "S3-4|导出同源：export.csv 表头含 project/product/module 列，数据行含项目 code/产品名/模块名"
    "S3-5|版本详情同源：GET /releases/{id} 的 requirements[] 行带同 7 字段"
    "S3-6|模块不属产品：module 属 F2 而 product=F1 → 400 MODULE_MISMATCH"
    "S4-1|筛选 projectId：列表 id 集合与 SQL 真值集合相等（非空）"
    "S4-2|筛选 productId：列表 id 集合与 SQL 真值集合相等（非空）"
    "S4-3|筛选 moduleId：列表 id 集合与 SQL 真值集合相等（非空）"
    "S5-1|隔离 R1：biz1 无头列表不含 PRJ-VEN-A 需求，且仍有 ORD 行（不是全空）"
    "S5-2|隔离 R2：biz1 按 id 读 VEN-A 需求 → 业务 404 NOT_FOUND"
    "S5-3|隔离 R6：biz1 带 X-Project-Id=PRJ-VEN-A → 403 PROJECT_FORBIDDEN"
    "S5-4|隔离 R6：vpm1 带该头 → 列表只剩 VEN-A 需求，无 ORD 行"
    "S5-5|隔离 R3：admin 与 PMO(tl1) 不受限，两个项目的需求都可见"
    "S6-1|/projects/mine：dev1=2、vpm1=1、biz1=1，且项目 code 集合精确"
    "S6-2|移除成员即时生效：biz1 移出 P_B 后 mine 少 1 个"
    "S6-3|移除最后成员后列表变空：biz1 看不到 P_B 任何需求，但别处仍有可见行（非全空）"
    "S7-1|厂商叠加：vendor1 只见本厂商（VEN-A）承接的行（⊆ SQL 真值且非空）"
    "S7-2|厂商叠加：vendor2（VEN-B）看不到 VEN-A 项目任何需求（0 行）"
    "S7-3|跨租户：t2 读 t1 项目/需求 → 业务 404（不泄露存在性）"
    "S8-1|演示口径：3 项目 / 3 产品 / 8 模块 / 13 需求（11 ORD + 2 VEN-A）"
    "S8-2|演示归属：project_product 三组关系齐全，13 条需求按项目归属正确"
    "S8-3|负向自检①：不存在的 projectId/productId → 业务 404（判据非永真）"
    "S8-4|负向自检②：集合判据对同集合判同、对多 1 个判异（S1/S4/S6 的判据非永真）"
    "S8-5|负向自检③：去掉 X-Project-Id 后结果必须变宽（隔离头确实改变结果）"
    "S8-6|收尾：teardown 后按 id 与按 tag 双口径残留均为 0"
)
pj_manifest_parse

# --------------------------------------------------------------------------- 离线 / 静态自检

if [[ "${MODE}" == "dry" ]]; then
    pj_dry_run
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
            printf '     修复: %s\n' "${5:-见 docs/teamflow/DESIGN-PROJECT-MODEL.md §8}"
        fi
    }
    printf 'PROJECT_VERIFY_MODE=static\n'
    PJ_LIB="${ROOT}/scripts/tests/project/_lib.sh"

    if bash -n "${BASH_SOURCE[0]}" >/dev/null 2>&1 && bash -n "${PJ_LIB}" >/dev/null 2>&1; then
        st_ck S1 1 "脚本语法：bash -n project-model-verify.sh 与 tests/project/_lib.sh 通过"
    else
        st_ck S1 0 "脚本语法：bash -n 失败" \
            "$(bash -n "${BASH_SOURCE[0]}" 2>&1 | head -n3)$(bash -n "${PJ_LIB}" 2>&1 | head -n3)" \
            "先修语法：bash -n scripts/project-model-verify.sh"
    fi

    if (( ${#PJ_M_IDS[@]} >= PJ_MIN_ASSERTIONS )); then
        st_ck S2 1 "清单：断言 ${#PJ_M_IDS[@]} 条 ≥ ${PJ_MIN_ASSERTIONS} 条"
    else
        st_ck S2 0 "清单：断言不足 ${PJ_MIN_ASSERTIONS} 条" "实际 ${#PJ_M_IDS[@]} 条" \
            "PROJECT_MANIFEST 至少登记 ${PJ_MIN_ASSERTIONS} 条"
    fi

    SEG_MISS=""
    for seg in S1 S2 S3 S4 S5 S6 S7 S8; do
        seg_n=0
        for m_id in "${PJ_M_IDS[@]}"; do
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
    for m_id in "${PJ_M_IDS[@]}"; do
        dup_n=0
        for other in "${PJ_M_IDS[@]}"; do
            [[ "${m_id}" == "${other}" ]] && dup_n=$((dup_n + 1))
        done
        (( dup_n > 1 )) && DUP="${DUP} ${m_id}"
    done
    if [[ -z "${DUP}" ]]; then
        st_ck S4 1 "编号唯一：${#PJ_M_IDS[@]} 条无重复"
    else
        st_ck S4 0 "编号重复" "${DUP}" "每个编号只登记一次"
    fi

    # 编号连续性：每段的编号必须是 1..n 连号，不能跳号（清单被人删掉一条也不会悄悄通过）。
    GAP=""
    for seg in S1 S2 S3 S4 S5 S6 S7 S8; do
        max=0
        for m_id in "${PJ_M_IDS[@]}"; do
            case "${m_id}" in ${seg}-*)
                num="${m_id#${seg}-}"
                case "${num}" in '' | *[!0-9]*) GAP="${GAP} ${m_id}" ;; *) (( num > max )) && max=${num} ;; esac
                ;;
            esac
        done
        for ((k = 1; k <= max; k++)); do
            pj_id_known "${seg}-${k}" || GAP="${GAP} ${seg}-${k}(缺)"
        done
    done
    if [[ -z "${GAP}" ]]; then
        st_ck S5 1 "编号连续：S1-1..S1-6 / S2-1..S2-4 / … / S8-1..S8-6 无跳号"
    else
        st_ck S5 0 "编号不连续（跳号会掩盖被删掉的断言）" "${GAP}" "补齐跳号或重排编号"
    fi

    # 常量表：§7 演示口径与夹具数量必须集中在 _lib.sh 顶部，不散落在断言里。
    CONST_MISS=""
    for pair in "PJ_DEMO_GROUPS:2" "PJ_DEMO_PROJECTS:3" "PJ_DEMO_PRODUCTS:3" "PJ_DEMO_MODULES:8" \
        "PJ_DEMO_REQS:13" "PJ_DEMO_ORD_REQS:11" "PJ_DEMO_VEN_REQS:2" \
        "PJ_MINE_DEV1:2" "PJ_MINE_VPM1:1" "PJ_MINE_BIZ1:1" \
        "PJ_FX_GROUPS:1" "PJ_FX_PROJECTS:2" "PJ_FX_PRODUCTS:2" "PJ_FX_MODULES:3" "PJ_FX_REQS:5"; do
        key="${pair%%:*}"
        val="${pair#*:}"
        grep -q "readonly ${key}=" "${PJ_LIB}" || CONST_MISS="${CONST_MISS} ${key}"
        grep -q "readonly ${key}=\"\${${key}:-${val}}\"" "${PJ_LIB}" || CONST_MISS="${CONST_MISS} ${key}=${val}"
    done
    for kw in PG-SUPPLY PG-DIGITAL PRJ-ORD PRJ-INV PRJ-VEN-A PRD-TRADE PRD-STOCK PRD-PORTAL; do
        grep -q -- "${kw}" "${PJ_LIB}" || CONST_MISS="${CONST_MISS} ${kw}"
    done
    if [[ -z "${CONST_MISS}" ]]; then
        st_ck S6 1 "常量表：2 组/3 项目/3 产品/8 模块/13 需求(11+2)/成员 2-1-1 与 8 个演示 code 均在 _lib.sh"
    else
        st_ck S6 0 "常量表缺失或数值漂移" "${CONST_MISS}" \
            "§7 的演示口径只允许在 tests/project/_lib.sh 顶部定义一处"
    fi

    # 禁止裸 sleep：sleep 只许出现在 _lib.sh 的 pj_wait_ready 里（条件轮询），脚本本体不得出现。
    SLEEP_HITS="$(grep -nE '(^|[^_[:alnum:]])sleep[[:space:]]+[0-9]' "${BASH_SOURCE[0]}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    LIB_SLEEP="$(grep -nE '(^|[^_[:alnum:]])sleep[[:space:]]+1' "${PJ_LIB}" 2>/dev/null | wc -l | tr -d ' ')"
    if [[ -z "${SLEEP_HITS}" ]] && (( LIB_SLEEP == 1 )); then
        st_ck S7 1 "就绪策略：脚本无裸 sleep，sleep 只出现在 pj_wait_ready（每秒条件探测）"
    else
        st_ck S7 0 "就绪策略：检测到裸 sleep 或轮询原语被改坏" \
            "脚本内: ${SLEEP_HITS:-无}；_lib.sh sleep 行数=${LIB_SLEEP}（期望 1）" \
            "用 pj_wait_ready <步骤> <秒> <探测函数> 轮询就绪，不要 sleep 掩盖"
    fi

    py_word='py'"thon"
    PY_HITS="$(grep -n "${py_word}" "${BASH_SOURCE[0]}" "${PJ_LIB}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    if [[ -z "${PY_HITS}" ]]; then
        st_ck S8 1 "约束：scripts/ 不内联 PY 解释器，JSON 一律 jq"
    else
        st_ck S8 0 "约束：检测到内联 PY 解释器" "${PY_HITS}" "改用 jq；仓库禁止 scripts/ 调起 ${py_word}"
    fi

    PRIM_MISS=""
    for fn in pj_ck pj_summary pj_dry_run pj_wait_ready pj_login pj_put pj_get_p pj_same_set \
        pj_req_field pj_export_csv pj_err_code pj_biz_404; do
        grep -q "^${fn}()" "${PJ_LIB}" || PRIM_MISS="${PRIM_MISS} ${fn}"
    done
    if [[ -z "${PRIM_MISS}" ]]; then
        st_ck S9 1 "原语齐备：断言/收口/轮询/登录/带项目头请求/集合判据/导出 12 个原语都在 _lib.sh"
    else
        st_ck S9 0 "原语缺失" "${PRIM_MISS}" "在 tests/project/_lib.sh 补齐"
    fi

    KW_MISS=""
    for kw in DUPLICATE_CODE PRODUCT_NOT_IN_PROJECT MODULE_MISMATCH PROJECT_FORBIDDEN NOT_FOUND \
        X-Project-Id projects/mine project-groups products modules project_product \
        project.action.manage PRODUCT_MANIFEST_NOOP; do
        [[ "${kw}" == "PRODUCT_MANIFEST_NOOP" ]] && continue
        grep -q -- "${kw}" "${BASH_SOURCE[0]}" "${PJ_LIB}" || KW_MISS="${KW_MISS} ${kw}"
    done
    if [[ -z "${KW_MISS}" ]]; then
        st_ck S10 1 "契约关键字：四级主数据/6 个错误码/项目头/mine/关系表 13 个关键字均在脚本中"
    else
        st_ck S10 0 "契约关键字缺失（脚本与契约漂移）" "${KW_MISS}" \
            "把对应验收点的关键字写进断言或修复提示，便于 grep 审计"
    fi

    MK_HIT="$(grep -n '^project-model-verify:' "${ROOT}/Makefile" 2>/dev/null | head -n1)"
    if [[ -n "${MK_HIT}" ]] && grep -q 'scripts/project-model-verify.sh' "${ROOT}/Makefile"; then
        st_ck S11 1 "入口：Makefile 有 project-model-verify 目标且指向本脚本"
    else
        st_ck S11 0 "入口：Makefile 缺 project-model-verify 目标" "实际: ${MK_HIT:-<无>}" \
            "在 Makefile 末尾加 'project-model-verify:' + '@./scripts/project-model-verify.sh'"
    fi

    if [[ -x "${BASH_SOURCE[0]}" ]]; then
        st_ck S12 1 "可执行位：scripts/project-model-verify.sh 可直接执行"
    else
        st_ck S12 0 "可执行位：脚本没有 +x" "$(ls -l "${BASH_SOURCE[0]}")" \
            "chmod +x scripts/project-model-verify.sh"
    fi

    # fail-closed：每条断言都必须先判夹具/HTTP，缺了就记 FAIL 而不是崩；收口必须挂 trap。
    FC_MISS=""
    grep -q 'fx_missing()' "${BASH_SOURCE[0]}" || FC_MISS="${FC_MISS} fx_missing"
    (( $(grep -c 'fx_missing ' "${BASH_SOURCE[0]}") >= 10 )) || FC_MISS="${FC_MISS} fx_missing<10处"
    grep -q 'trap on_exit EXIT INT TERM' "${BASH_SOURCE[0]}" || FC_MISS="${FC_MISS} trap"
    grep -q 'pj_abort "MySQL 不可达' "${BASH_SOURCE[0]}" || FC_MISS="${FC_MISS} db_abort"
    grep -q 'pj_summary' "${BASH_SOURCE[0]}" || FC_MISS="${FC_MISS} summary"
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
            "按 id（记录集合）与按 tag（name/code/note LIKE GATE_TAG）各算一次残留，两者都必须 0"
    fi

    NEG_N="$(grep -c '负向自检' "${BASH_SOURCE[0]}" 2>/dev/null)"
    if (( ${NEG_N:-0} >= 3 )); then
        st_ck S15 1 "负向自检：至少 3 条（实际 ${NEG_N} 处）"
    else
        st_ck S15 0 "负向自检不足 3 条" "实际 ${NEG_N:-0} 处" \
            "至少保留「不存在 id → 404」「集合多 1 个必须判异」「去掉隔离头结果必须变宽」三类"
    fi

    bar='|'"|"
    short_pat="${bar}[[:space:]]*true"
    SHORT_HITS="$(grep -nE "${short_pat}" "${BASH_SOURCE[0]}" "${PJ_LIB}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    WARN_HITS="$(grep -nE '(^|[^_A-Za-z])warn[[:space:]]' "${BASH_SOURCE[0]}" "${PJ_LIB}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    if [[ -z "${SHORT_HITS}" && -z "${WARN_HITS}" ]]; then
        st_ck S16 1 "失败策略：无短路容错、无 WARN 降级（失败必须红）"
    else
        st_ck S16 0 "失败策略：检测到短路容错或 WARN 降级" \
            "${SHORT_HITS}${WARN_HITS}" "删除短路容错/WARN；失败走 pj_ck 0 并给实际+修复"
    fi

    printf '\nPROJECT_VERIFY_STATIC=%d PASS=%d FAIL=%d\n' "${ST_N}" "${ST_PASS}" "${ST_FAIL}"
    (( ST_FAIL == 0 )) && exit 0
    exit 1
fi

# --------------------------------------------------------------------------- 运行参数

GATE_TAG="PROJGATE$(date +%m%d%H%M%S)$$"
export GATE_TAG
TAG_NUM="$(date +%m%d%H%M%S)$$"
TENANT_ID=""
DOMAIN_ID=""
ORG_ID=""
PM_ID=""
U_DEV1=""
U_VPM1=""
U_BIZ1=""
VEN_A=""
VEN_B=""
G1=""
F1=""
F2=""
M11=""
M12=""
M21=""
P_A=""
P_B=""
R_A1=""
R_A2=""
R_A3=""
R_B1=""
R_N=""
REL_ID=""
T2_CODE=""
T2_ID=""
D_ORD=""
D_INV=""
D_VEN=""
D_TRADE=""
D_STOCK=""
D_PORTAL=""
RECORDED_GROUPS=""
RECORDED_PROJECTS=""
RECORDED_PRODUCTS=""
RECORDED_MODULES=""
RECORDED_REQS=""
TEARDOWN_DONE=0
PJ_RESIDUE=0
TMP_CSV="${TMPDIR:-/tmp}/project-model-${TAG_NUM}.csv"

# --------------------------------------------------------------------------- 小工具

fx_missing() { # <编号> <缺什么> <修复>
    pj_ck "$1" 0 "夹具未就绪：$2" "${3:-先看 [S0 前置] 段：主数据建/改、DB 直插需求、版本创建是否成功}"
}

record_id() { # <变量名> <id>
    local name="$1" id="$2" cur
    [[ -n "${id}" ]] || return 0
    eval "cur=\${${name}}"
    case " ${cur} " in *" ${id} "*) return 0 ;; esac
    eval "${name}=\"\${${name}} ${id}\""
}

db_exec() { db_q "$1" >/dev/null 2>&1; }

# 建项目组/产品/模块/项目 —— 响应形状未写死，用 pj_pick 多口径取 id。
mk_group() { # <code> <name>
    pj_post /api/req/project-groups \
        "$(jq -cn --arg c "$1" --arg n "$2" --arg note "project-model 门禁 ${GATE_TAG}" \
            '{code:$c,name:$n,note:$note}')"
    MK_HTTP="${HTTP_CODE}"
    MK_BODY="${HTTP_BODY}"
    MK_ID="$(pj_pick "${HTTP_BODY}" '.id' '.group.id' '.view.id')"
    case "${MK_ID}" in '' | *[!0-9]*) MK_ID="" ;; esac
}

mk_product() { # <code> <name>
    # CreateProduct(code,name,ownerUserId,status,note)：note 带上 GATE_TAG，teardown 才能按 tag 兜底定位。
    pj_post /api/req/products "$(jq -cn --arg c "$1" --arg n "$2" --arg note "project-model 门禁 ${GATE_TAG}" \
        '{code:$c,name:$n,note:$note}')"
    MK_HTTP="${HTTP_CODE}"
    MK_BODY="${HTTP_BODY}"
    MK_ID="$(pj_pick "${HTTP_BODY}" '.id' '.product.id' '.view.id')"
    case "${MK_ID}" in '' | *[!0-9]*) MK_ID="" ;; esac
}

mk_module() { # <productId> <code> <name> <sortNo>
    pj_post /api/req/modules \
        "$(jq -cn --argjson p "$1" --arg c "$2" --arg n "$3" --argjson s "$4" \
            '{productId:$p,code:$c,name:$n,sortNo:$s}')"
    MK_HTTP="${HTTP_CODE}"
    MK_BODY="${HTTP_BODY}"
    MK_ID="$(pj_pick "${HTTP_BODY}" '.id' '.module.id' '.view.id')"
    case "${MK_ID}" in '' | *[!0-9]*) MK_ID="" ;; esac
}

mk_project() { # <code> <name> <groupId> <line> <vendorId|0>
    local body
    if [[ "${5}" == "0" ]]; then
        body="$(jq -cn --arg c "$1" --arg n "$2" --argjson g "${3:-0}" --arg line "${4:-SELF}" --argjson d "${DOMAIN_ID:-0}" \
            --argjson o "${PM_ID:-0}" \
            '{code:$c,name:$n,groupId:$g,line:$line,domainId:$d,ownerUserId:$o}')"
    else
        body="$(jq -cn --arg c "$1" --arg n "$2" --argjson g "${3:-0}" --arg line "${4:-SELF}" --argjson v "${5:-0}" \
            --argjson d "${DOMAIN_ID:-0}" --argjson o "${PM_ID:-0}" \
            '{code:$c,name:$n,groupId:$g,line:$line,vendorId:$v,domainId:$d,ownerUserId:$o}')"
    fi
    pj_post /api/req/projects "${body}"
    MK_HTTP="${HTTP_CODE}"
    MK_BODY="${HTTP_BODY}"
    MK_ID="$(pj_project_id "${HTTP_BODY}")"
    case "${MK_ID}" in '' | *[!0-9]*) MK_ID="" ;; esac
}

add_member() { # <projectId> <userId> <role>
    pj_post "/api/req/projects/$1/members" \
        "$(jq -cn --argjson u "$2" --arg r "$3" '{userId:$u,roleInProject:$r}')"
    AM_HTTP="${HTTP_CODE}"
    AM_BODY="${HTTP_BODY}"
}

put_project_products() { # <projectId> <id1> [id2...]
    local pid="$1" arr
    shift
    arr="$(printf '%s\n' "$@" | jq -R . | jq -s .)"
    pj_put "/api/req/projects/${pid}/products" "$(jq -cn --argjson ids "${arr}" '{productIds:$ids}')"
    PPP_HTTP="${HTTP_CODE}"
    PPP_BODY="${HTTP_BODY}"
}

create_release() { # <name>
    local name="$1" body
    body="$(jq -cn --arg n "${name}" --argjson d "${DOMAIN_ID:-0}" \
        '{name:$n, domainId:$d, startDate:"2026-12-01", endDate:"2026-12-31", plannedReleaseDate:"2027-01-05", gateMode:"STRICT", releaseLevel:"NORMAL"}')"
    pj_post /api/req/releases "${body}"
    CR_HTTP="${HTTP_CODE}"
    CR_BODY="${HTTP_BODY}"
    CR_ID="$(pj_pick "${CR_BODY}" '.id' '.release.id' '.view.id')"
    case "${CR_ID}" in '' | *[!0-9]*) CR_ID="" ;; esac
}

insert_req() { # <n> <projectId> <productId|0> <moduleId|0> <title>
    local n="$1" pid="$2" prid="$3" mid="$4" title="$5"
    local prod_sql_v="NULL" md_sql_v="NULL"
    [[ "${prid}" != "0" && -n "${prid}" ]] && prod_sql_v="${prid}"
    [[ "${mid}" != "0" && -n "${mid}" ]] && md_sql_v="${mid}"
    local sql
    sql="INSERT INTO requirement
        (tenant_id, code, type, parent_id, domain_id, origin_org_id, reporter_id, owner_user_id,
         owner_vendor_id, assignee_vendor_id, title, description, priority, status,
         estimate_days, actual_days, release_id, expected_delivery_date,
         created_by, updated_by, version, project_id, product_id, module_id)
        VALUES
        (${TENANT_ID}, 'PJ${n}-${TAG_NUM}', 'PDR', NULL, ${DOMAIN_ID}, ${ORG_ID}, ${PM_ID}, ${PM_ID},
         NULL, NULL, '${title}', 'project-model 门禁夹具', 'P2', 'SCHEDULED',
         2.0, 0.0, NULL, '2026-12-31',
         ${PM_ID}, ${PM_ID}, 0, ${pid}, ${prod_sql_v}, ${md_sql_v});
        SELECT LAST_INSERT_ID();"
    IF_ID="$(db_q "${sql}" | tail -n1)"
    case "${IF_ID}" in '' | *[!0-9]*) IF_ID="" ;; esac
}

attach_req_to_release() {
    db_exec "UPDATE requirement SET release_id=${REL_ID}, updated_by=${PM_ID}, version=version+1 WHERE tenant_id=${TENANT_ID} AND id=$1"
    db_exec "INSERT IGNORE INTO release_requirement (tenant_id, release_id, requirement_id, added_by) VALUES (${TENANT_ID}, ${REL_ID}, $1, ${PM_ID})"
}

# 需求 7 个「四处同源」字段拼成一行，便于期望/实际逐字段对比。
req_seven() { # <row-json>
    local row="$1" f out=""
    for f in projectId projectCode projectName productId productName moduleId moduleName; do
        out="${out}$(pj_req_field "${row}" "${f}")|"
    done
    printf '%s' "${out}"
}

# 列表里找某条需求（id 命中）的原始行。
req_row_in_list() { # <list-body> <id>
    pj_list "$1" | jq -c --argjson id "$2" \
        '.[] | select(((.id // .view.id) | tostring) == ($id | tostring))' 2>/dev/null
}

reqs_of_project_sql() { # <projectId>
    pj_sql "SELECT id FROM requirement WHERE tenant_id=${TENANT_ID} AND project_id=${1:-0}" | tr '\n' ' '
}
reqs_by_product_sql() {
    pj_sql "SELECT id FROM requirement WHERE tenant_id=${TENANT_ID} AND product_id=${1:-0}" | tr '\n' ' '
}
reqs_by_module_sql() {
    pj_sql "SELECT id FROM requirement WHERE tenant_id=${TENANT_ID} AND module_id=${1:-0}" | tr '\n' ' '
}

list_reqs() { # [query-string]
    pj_get "/api/req/requirements?page=1&size=${PJ_PAGE_SIZE}${1:-}"
    LQ_HTTP="${HTTP_CODE}"
    LQ_BODY="${HTTP_BODY}"
}

mine_projects() { # 当前登录用户
    pj_get /api/req/projects/mine
    MINE_HTTP="${HTTP_CODE}"
    MINE_BODY="${HTTP_BODY}"
}

# --------------------------------------------------------------------------- 前置

if ! db_up; then
    pj_abort "MySQL 不可达（make platform-up）"
fi
if ! pj_wait_ready "req-service /internal/health + GET /api/req/products" 30 pj_backend_ready "make platform-up"; then
    pj_abort "req-service 或 /products 路由未就绪"
fi
if ! pj_login admin; then
    pj_abort "admin 登录失败（t1 / 密码见 gate-fixture.sh）"
fi
TENANT_ID="${API_TENANT}"
case "${TENANT_ID}" in '' | *[!0-9]*) pj_abort "登录响应 tenantId 非数字：${TENANT_ID}" ;; esac

DOMAIN_ID="$(pj_sql "SELECT id FROM biz_domain WHERE tenant_id=${TENANT_ID} AND code='ORD' LIMIT 1" | head -n1)"
ORG_ID="$(pj_sql "SELECT id FROM sys_org WHERE tenant_id=${TENANT_ID} AND type='ROOT' ORDER BY id LIMIT 1" | head -n1)"
PM_ID="$(pj_user_id "${TENANT_ID}" pm)"
U_DEV1="$(pj_user_id "${TENANT_ID}" dev1)"
U_VPM1="$(pj_user_id "${TENANT_ID}" vpm1)"
U_BIZ1="$(pj_user_id "${TENANT_ID}" biz1)"
VEN_A="$(pj_sql "SELECT id FROM sys_vendor WHERE tenant_id=${TENANT_ID} AND code='VEN-A' LIMIT 1" | head -n1)"
VEN_B="$(pj_sql "SELECT id FROM sys_vendor WHERE tenant_id=${TENANT_ID} AND code='VEN-B' LIMIT 1" | head -n1)"
MISS_SEED=""
for pair in "DOMAIN_ID:${DOMAIN_ID}" "ORG_ID:${ORG_ID}" "PM_ID:${PM_ID}" "dev1:${U_DEV1}" \
    "vpm1:${U_VPM1}" "biz1:${U_BIZ1}" "VEN_A:${VEN_A}" "VEN_B:${VEN_B}"; do
    [[ -n "${pair#*:}" ]] || MISS_SEED="${MISS_SEED} ${pair%%:*}"
done
if [[ -n "${MISS_SEED}" ]]; then
    pj_abort "种子缺失（ORD 域 / ROOT 组织 / pm / dev1 / vpm1 / biz1 / VEN-A / VEN-B）：${MISS_SEED}"
fi

# 演示口径 id（只读；缺失时对应断言记 FAIL，不中止——后端可能还没跑 demo-reset）。
D_ORD="$(pj_sql "SELECT id FROM project WHERE tenant_id=${TENANT_ID} AND code='${PJ_PROJ_ORD}' LIMIT 1" | head -n1)"
D_INV="$(pj_sql "SELECT id FROM project WHERE tenant_id=${TENANT_ID} AND code='${PJ_PROJ_INV}' LIMIT 1" | head -n1)"
D_VEN="$(pj_sql "SELECT id FROM project WHERE tenant_id=${TENANT_ID} AND code='${PJ_PROJ_VEN}' LIMIT 1" | head -n1)"
D_TRADE="$(pj_sql "SELECT id FROM product WHERE tenant_id=${TENANT_ID} AND code='${PJ_PRODUCT_TRADE}' LIMIT 1" | head -n1)"
D_STOCK="$(pj_sql "SELECT id FROM product WHERE tenant_id=${TENANT_ID} AND code='${PJ_PRODUCT_STOCK}' LIMIT 1" | head -n1)"
D_PORTAL="$(pj_sql "SELECT id FROM product WHERE tenant_id=${TENANT_ID} AND code='${PJ_PRODUCT_PORTAL}' LIMIT 1" | head -n1)"

# --------------------------------------------------------------------------- 夹具

PA_CODE="PRJ-GA-${TAG_NUM}"
PA_NAME="项目门禁A ${GATE_TAG}"
PB_CODE="PRJ-GB-${TAG_NUM}"
PB_NAME="项目门禁B ${GATE_TAG}"
G1_CODE="PG-GATE-${TAG_NUM}"
G1_NAME="项目组门禁 ${GATE_TAG}"
F1_CODE="PRD-G1-${TAG_NUM}"
F1_NAME="产品门禁一 ${GATE_TAG}"
F2_CODE="PRD-G2-${TAG_NUM}"
F2_NAME="产品门禁二 ${GATE_TAG}"
M11_CODE="MOD-G11-${TAG_NUM}"
M11_NAME="模块门禁下单 ${GATE_TAG}"
M12_CODE="MOD-G12-${TAG_NUM}"
M12_NAME="模块门禁结算 ${GATE_TAG}"
M21_CODE="MOD-G21-${TAG_NUM}"
M21_NAME="模块门禁入库 ${GATE_TAG}"
R_A1_CODE="PJ1-${TAG_NUM}"
R_A2_CODE="PJ2-${TAG_NUM}"
R_A3_CODE="PJ3-${TAG_NUM}"
R_B1_CODE="PJ4-${TAG_NUM}"
R_N_CODE="PJ5-${TAG_NUM}"

build_fixtures() {
    pj_section "S0 前置：自造夹具（全部带 ${GATE_TAG}）"

    mk_group "${G1_CODE}" "${G1_NAME}"
    G1="${MK_ID}"
    record_id RECORDED_GROUPS "${G1}"
    pj_info "项目组：HTTP=${MK_HTTP} id=${G1:-<空>} body=$(pj_snippet "${MK_BODY}")"

    mk_product "${F1_CODE}" "${F1_NAME}"
    F1="${MK_ID}"
    record_id RECORDED_PRODUCTS "${F1}"
    pj_info "产品1：HTTP=${MK_HTTP} id=${F1:-<空>}"
    mk_product "${F2_CODE}" "${F2_NAME}"
    F2="${MK_ID}"
    record_id RECORDED_PRODUCTS "${F2}"
    pj_info "产品2：HTTP=${MK_HTTP} id=${F2:-<空>}"

    if [[ -n "${F1}" ]]; then
        mk_module "${F1}" "${M11_CODE}" "${M11_NAME}" 10
        M11="${MK_ID}"
        record_id RECORDED_MODULES "${M11}"
        mk_module "${F1}" "${M12_CODE}" "${M12_NAME}" 20
        M12="${MK_ID}"
        record_id RECORDED_MODULES "${M12}"
    fi
    if [[ -n "${F2}" ]]; then
        mk_module "${F2}" "${M21_CODE}" "${M21_NAME}" 10
        M21="${MK_ID}"
        record_id RECORDED_MODULES "${M21}"
    fi
    pj_info "模块：M11=${M11:-<空>} M12=${M12:-<空>} M21=${M21:-<空>}"

    mk_project "${PA_CODE}" "${PA_NAME}" "${G1:-0}" "SELF" "0"
    P_A="${MK_ID}"
    record_id RECORDED_PROJECTS "${P_A}"
    pj_info "项目A：HTTP=${MK_HTTP} id=${P_A:-<空>} body=$(pj_snippet "${MK_BODY}")"
    mk_project "${PB_CODE}" "${PB_NAME}" "${G1:-0}" "VENDOR" "${VEN_A}"
    P_B="${MK_ID}"
    record_id RECORDED_PROJECTS "${P_B}"
    pj_info "项目B：HTTP=${MK_HTTP} id=${P_B:-<空>}"

    # 注意：这里故意**不**把 biz1 加进自造项目。
    # S6-1 要断言 biz1 的 /projects/mine 只有演示里的 1 个项目；若夹具提前加成员，S6-1 会被自己的夹具污染。
    # biz1 入组放在 check_s6_2 的开头（那时 S6-1 已经跑完）。

    if [[ -n "${P_A}" && -n "${F1}" && -n "${F2}" ]]; then
        put_project_products "${P_A}" "${F1}" "${F2}"
        pj_info "P_A 启用产品 {F1,F2}：HTTP=${PPP_HTTP}"
    fi
    if [[ -n "${P_B}" && -n "${F1}" && -n "${F2}" ]]; then
        put_project_products "${P_B}" "${F1}" "${F2}"
        pj_info "P_B 启用产品 {F1,F2}：HTTP=${PPP_HTTP}"
    fi

    R_A1=""; R_A2=""; R_A3=""; R_B1=""; R_N=""
    if [[ -n "${P_A}" && -n "${F1}" && -n "${F2}" ]]; then
        insert_req 1 "${P_A}" "${F1}" "${M11}" "门禁需求A1 ${GATE_TAG}"
        R_A1="${IF_ID}"
        record_id RECORDED_REQS "${R_A1}"
        insert_req 2 "${P_A}" "${F1}" "${M12}" "门禁需求A2 ${GATE_TAG}"
        R_A2="${IF_ID}"
        record_id RECORDED_REQS "${R_A2}"
        insert_req 3 "${P_A}" "${F2}" "${M21}" "门禁需求A3 ${GATE_TAG}"
        R_A3="${IF_ID}"
        record_id RECORDED_REQS "${R_A3}"
    fi
    if [[ -n "${P_B}" && -n "${F1}" && -n "${M11}" ]]; then
        insert_req 4 "${P_B}" "${F1}" "${M11}" "门禁需求B1 ${GATE_TAG}"
        R_B1="${IF_ID}"
        record_id RECORDED_REQS "${R_B1}"
        insert_req 5 "${P_B}" "${F1}" "${M11}" "门禁需求N ${GATE_TAG}"
        R_N="${IF_ID}"
        record_id RECORDED_REQS "${R_N}"
    fi
    pj_info "需求：A1=${R_A1:-<空>} A2=${R_A2:-<空>} A3=${R_A3:-<空>} B1=${R_B1:-<空>} N=${R_N:-<空>}"

    REL_ID=""
    if [[ -n "${R_A1}" ]]; then
        create_release "项目门禁版本 ${GATE_TAG}"
        REL_ID="${CR_ID}"
        if [[ -n "${REL_ID}" ]]; then
            attach_req_to_release "${R_A1}"
        fi
        pj_info "版本：HTTP=${CR_HTTP} id=${REL_ID:-<空>}"
    fi
}

# --------------------------------------------------------------------------- S1 主数据 CRUD

check_s1_1() {
    if [[ -z "${G1}" ]]; then
        fx_missing S1-1 "POST /project-groups 未返回 id（HTTP=${MK_HTTP}）：$(pj_snippet "${MK_BODY}")" \
            "§4 POST /api/req/project-groups 需 201 且返回 id；检查 CreateGroup 的 code/name/note 字段名"
        return 0
    fi
    pj_get "/api/req/project-groups?page=1&size=${PJ_PAGE_SIZE}"
    local list_http="${HTTP_CODE}" body="${HTTP_BODY}"
    local in_list=0 put_http="" db_name=""
    case " $(pj_ids "${body}") " in *" ${G1} "*) in_list=1 ;; esac
    local new_name="${G1_NAME}-改"
    pj_put "/api/req/project-groups/${G1}" "$(jq -cn --arg n "${new_name}" '{name:$n}')"
    put_http="${HTTP_CODE}"
    db_name="$(pj_sql "SELECT name FROM project_group WHERE tenant_id=${TENANT_ID} AND id=${G1} LIMIT 1" | head -n1)"
    if [[ "${in_list}" == "1" && "${put_http}" == "200" && "${db_name}" == "${new_name}" ]]; then
        pj_ck S1-1 1 "组 id=${G1} 列表可见；PUT 200；DB name=${db_name}"
    else
        pj_ck S1-1 0 "期望 列表可见+PUT 200+DB name=${new_name}；实际 列表HTTP=${list_http} 可见=${in_list} PUT=${put_http} DB name=${db_name:-<空>} body=$(pj_snippet "${body}")" \
            "GET/PUT /api/req/project-groups/${G1}：列表必须含新建组，PUT 后 project_group.name 必须落库；$(pj_hint)"
    fi
}

check_s1_2() {
    if [[ -z "${G1}" ]]; then fx_missing S1-2 "项目组未创建" "先让 S1-1 绿"; return 0; fi
    pj_post /api/req/project-groups \
        "$(jq -cn --arg c "${G1_CODE}" --arg n "${G1_NAME}-重复" --arg note "duplicate ${GATE_TAG}" \
            '{code:$c,name:$n,note:$note}')"
    local code
    code="$(pj_err_code)"
    if [[ "${HTTP_CODE}" == "409" && "${code}" == "DUPLICATE_CODE" ]]; then
        pj_ck S1-2 1 "重复 code=${G1_CODE} → 409 DUPLICATE_CODE"
    else
        pj_ck S1-2 0 "期望 409 DUPLICATE_CODE；实际 $(pj_detail)" \
            "POST /api/req/project-groups 的 uk_pg_code(tenant_id,code) 冲突必须映射成 409 DUPLICATE_CODE（§4）"
    fi
}

check_s1_3() {
    if [[ -z "${F1}" || -z "${F2}" ]]; then
        fx_missing S1-3 "POST /products 未返回 id（F1=${F1:-<空>} F2=${F2:-<空>}）" \
            "§4 POST /api/req/products 需 201 且返回 id；检查 CreateProduct 的 code/name/note"
        return 0
    fi
    pj_get "/api/req/products?page=1&size=${PJ_PAGE_SIZE}"
    local body="${HTTP_BODY}" list_http="${HTTP_CODE}" in_list=0 put_http="" db_name="" new_name
    local ids
    ids=" $(pj_ids "${body}") "
    case "${ids}" in *" ${F1} "*) case "${ids}" in *" ${F2} "*) in_list=1 ;; esac ;; esac
    new_name="${F1_NAME}-改"
    pj_put "/api/req/products/${F1}" "$(jq -cn --arg n "${new_name}" '{name:$n}')"
    put_http="${HTTP_CODE}"
    db_name="$(pj_sql "SELECT name FROM product WHERE tenant_id=${TENANT_ID} AND id=${F1} LIMIT 1" | head -n1)"
    if [[ "${in_list}" == "1" && "${put_http}" == "200" && "${db_name}" == "${new_name}" ]]; then
        pj_ck S1-3 1 "产品 id=${F1}/${F2} 列表可见；PUT 200；DB name=${db_name}"
    else
        pj_ck S1-3 0 "期望 两条产品列表可见+PUT 200+DB name=${new_name}；实际 列表HTTP=${list_http} 可见=${in_list} PUT=${put_http} DB name=${db_name:-<空>} body=$(pj_snippet "${body}")" \
            "GET/PUT /api/req/products：列表必须含自造产品，PUT 后 product.name 必须落库；$(pj_hint)"
    fi
}

check_s1_4() {
    if [[ -z "${F1}" ]]; then fx_missing S1-4 "产品未创建" "先让 S1-3 绿"; return 0; fi
    pj_post /api/req/products "$(jq -cn --arg c "${F1_CODE}" --arg n "${F1_NAME}-重复" '{code:$c,name:$n}')"
    local code
    code="$(pj_err_code)"
    if [[ "${HTTP_CODE}" == "409" && "${code}" == "DUPLICATE_CODE" ]]; then
        pj_ck S1-4 1 "重复 code=${F1_CODE} → 409 DUPLICATE_CODE"
    else
        pj_ck S1-4 0 "期望 409 DUPLICATE_CODE；实际 $(pj_detail)" \
            "POST /api/req/products 的 uk_product_code(tenant_id,code) 冲突必须映射成 409 DUPLICATE_CODE"
    fi
}

check_s1_5() {
    if [[ -z "${F1}" || -z "${M11}" || -z "${M12}" ]]; then
        fx_missing S1-5 "模块未创建（F1=${F1:-<空>} M11=${M11:-<空>} M12=${M12:-<空>}）" \
            "§4 POST /api/req/modules {productId,code,name,sortNo} 需 201 且返回 id"
        return 0
    fi
    pj_get "/api/req/products/${F1}/modules"
    local body="${HTTP_BODY}" http="${HTTP_CODE}" ids first second order_ok=0
    ids="$(pj_ids "${body}")"
    first="$(printf '%s' "${ids}" | awk '{print $1}')"
    second="$(printf '%s' "${ids}" | awk '{print $2}')"
    if [[ "${first}" == "${M11}" && "${second}" == "${M12}" ]]; then order_ok=1; fi
    local db_n
    db_n="$(pj_sql_num "SELECT COUNT(*) FROM module WHERE tenant_id=${TENANT_ID} AND product_id=${F1}")"
    if [[ "${http}" == "200" && "${order_ok}" == "1" && "${db_n}" == "2" ]]; then
        pj_ck S1-5 1 "HTTP=200 ids=[${ids}] sort_no 10→20 升序，DB=2 条"
    else
        pj_ck S1-5 0 "期望 HTTP=200 且 ids=[${M11} ${M12}]（sort_no 10/20 升序）、DB=2；实际 HTTP=${http} ids=[${ids}] DB=${db_n} body=$(pj_snippet "${body}")" \
            "GET /api/req/products/${F1}/modules 必须按 sort_no 升序返回本产品的 2 个模块；$(pj_hint)"
    fi
}

check_s1_6() {
    if [[ -z "${F1}" || -z "${M11}" ]]; then
        fx_missing S1-6 "产品/模块未创建" "先让 S1-3/S1-5 绿"
        return 0
    fi
    # 守卫①：缺 productId 不能建出孤儿模块。
    pj_post /api/req/modules "$(jq -cn --arg c "MOD-X-${TAG_NUM}" --arg n "孤儿模块 ${GATE_TAG}" '{code:$c,name:$n,sortNo:30}')"
    local no_prod_http="${HTTP_CODE}" no_prod_code
    no_prod_code="$(pj_err_code)"
    # 守卫②：同产品下 code 重复 → 409。
    pj_post /api/req/modules "$(jq -cn --argjson p "${F1}" --arg c "${M11_CODE}" --arg n "模块重复 ${GATE_TAG}" \
        '{productId:$p,code:$c,name:$n,sortNo:30}')"
    local dup_http="${HTTP_CODE}" dup_code
    dup_code="$(pj_err_code)"
    local orphan
    orphan="$(pj_sql_num "SELECT COUNT(*) FROM module WHERE tenant_id=${TENANT_ID} AND code='MOD-X-${TAG_NUM}'")"
    if [[ "${no_prod_http}" != 2* && "${orphan}" == "0" && "${dup_http}" == "409" && "${dup_code}" == "DUPLICATE_CODE" ]]; then
        pj_ck S1-6 1 "缺 productId → HTTP=${no_prod_http} code=${no_prod_code:-<空>}（未落库）；重复 code → 409 DUPLICATE_CODE"
    else
        pj_ck S1-6 0 "期望 缺 productId 非 2xx 且 DB 无孤儿、重复 code 409 DUPLICATE_CODE；实际 缺参HTTP=${no_prod_http} 孤儿行=${orphan} 重复HTTP=${dup_http} code=${dup_code:-<空>}" \
            "POST /api/req/modules 必须校验 productId 非空、uk_module_code(tenant_id,code) 冲突映射 409"
    fi
}

# --------------------------------------------------------------------------- S2 多对多

check_s2_1() {
    if [[ -z "${D_ORD}" || -z "${D_INV}" || -z "${D_STOCK}" ]]; then
        fx_missing S2-1 "演示项目/产品缺失（ORD=${D_ORD:-<空>} INV=${D_INV:-<空>} STOCK=${D_STOCK:-<空>}）" \
            "先 make platform-seed && make platform-demo-reset（§7 演示数据）"
        return 0
    fi
    pj_get "/api/req/products?projectId=${D_ORD}&page=1&size=${PJ_PAGE_SIZE}"
    local ord_http="${HTTP_CODE}" ord_ids
    ord_ids="$(pj_ids "${HTTP_BODY}")"
    pj_get "/api/req/products?projectId=${D_INV}&page=1&size=${PJ_PAGE_SIZE}"
    local inv_http="${HTTP_CODE}" inv_ids
    inv_ids="$(pj_ids "${HTTP_BODY}")"
    local db_n
    db_n="$(pj_sql_num "SELECT COUNT(*) FROM project_product WHERE product_id=${D_STOCK} AND project_id IN (${D_ORD},${D_INV}) AND active=1")"
    local ok=0
    case " ${ord_ids} " in *" ${D_STOCK} "*) case " ${inv_ids} " in *" ${D_STOCK} "*) ok=1 ;; esac ;; esac
    if [[ "${ord_http}" == "200" && "${inv_http}" == "200" && "${ok}" == "1" && "${db_n}" == "2" ]]; then
        pj_ck S2-1 1 "STOCK=${D_STOCK} 在 ORD 与 INV 的 ?projectId= 列表中都出现；project_product active=2 行"
    else
        pj_ck S2-1 0 "期望 STOCK 同属 ORD/INV 且 project_product=2；实际 ORD(HTTP=${ord_http})=[${ord_ids}] INV(HTTP=${inv_http})=[${inv_ids}] DB=${db_n}" \
            "§7：project_product 必须 ORD→TRADE+STOCK、INV→STOCK；GET /api/req/products?projectId= 只返回 active=1"
    fi
}

check_s2_2() {
    if [[ -z "${P_A}" || -z "${P_B}" || -z "${F1}" ]]; then
        fx_missing S2-2 "夹具项目/产品未就绪（P_A=${P_A:-<空>} P_B=${P_B:-<空>} F1=${F1:-<空>}）" \
            "先看 S0：POST /projects 与 PUT /projects/{id}/products 是否 2xx"
        return 0
    fi
    pj_get "/api/req/products?projectId=${P_A}&page=1&size=${PJ_PAGE_SIZE}"
    local a_ids
    a_ids="$(pj_ids "${HTTP_BODY}")"
    pj_get "/api/req/products?projectId=${P_B}&page=1&size=${PJ_PAGE_SIZE}"
    local b_ids
    b_ids="$(pj_ids "${HTTP_BODY}")"
    local ok=0
    case " ${a_ids} " in *" ${F1} "*) case " ${b_ids} " in *" ${F1} "*) ok=1 ;; esac ;; esac
    if [[ "${ok}" == "1" ]]; then
        pj_ck S2-2 1 "F1=${F1} 同时在 P_A=[${a_ids}] 与 P_B=[${b_ids}]"
    else
        pj_ck S2-2 0 "期望 F1 同属 P_A 与 P_B；实际 P_A=[${a_ids}] P_B=[${b_ids}]（PUT 时 HTTP=${PPP_HTTP}）" \
            "PUT /api/req/projects/{id}/products {productIds:[...]} 必须多对多写入 project_product；两项目各自查询都要出现同一产品"
    fi
}

check_s2_3() {
    if [[ -z "${P_B}" || -z "${F1}" || -z "${F2}" ]]; then
        fx_missing S2-3 "夹具未就绪" "先看 S0"
        return 0
    fi
    put_project_products "${P_B}" "${F1}"
    local put1="${PPP_HTTP}"
    pj_get "/api/req/products?projectId=${P_B}&page=1&size=${PJ_PAGE_SIZE}"
    local ids
    ids="$(pj_ids "${HTTP_BODY}")"
    put_project_products "${P_B}" "${F1}"
    local put2="${PPP_HTTP}"
    pj_get "/api/req/products?projectId=${P_B}&page=1&size=${PJ_PAGE_SIZE}"
    local ids2
    ids2="$(pj_ids "${HTTP_BODY}")"
    local db_n
    db_n="$(pj_sql_num "SELECT COUNT(*) FROM project_product WHERE project_id=${P_B} AND active=1")"
    local ok=1
    pj_is2xx "${put1}" || ok=0
    pj_is2xx "${put2}" || ok=0
    pj_same_set "${ids}" "${F1}" || ok=0
    pj_same_set "${ids2}" "${F1}" || ok=0
    [[ "${db_n}" == "1" ]] || ok=0
    if [[ "${ok}" == "1" ]]; then
        pj_ck S2-3 1 "PUT 全量替换为 [${F1}] 后 P_B 只有 F1；重复 PUT 幂等，DB active=1 行"
    else
        pj_ck S2-3 0 "期望 PUT 后 P_B 列表=[${F1}] 且 DB=1（重复 PUT 不变）；实际 PUT1=${put1} PUT2=${put2} 列表=[${ids}]/[${ids2}] DB=${db_n}" \
            "PUT /api/req/projects/${P_B}/products 是幂等全量替换：先删/停用未出现的，再 upsert，重复调用不得产生重复行"
    fi
}

check_s2_4() {
    if [[ -z "${P_B}" || -z "${R_N}" || -z "${F2}" ]]; then
        fx_missing S2-4 "夹具未就绪（P_B=${P_B:-<空>} R_N=${R_N:-<空>} F2=${F2:-<空>}）" \
            "先看 S0：DB 直插的 5 条需求与 PUT 产品集合"
        return 0
    fi
    # P_B 上一段已只启用 F1，这里给 F2 → 必须 400 PRODUCT_NOT_IN_PROJECT，detail 带两个 id。
    pj_put "/api/req/requirements/${R_N}" "$(jq -cn --argjson p "${F2}" '{productId:$p}')"
    local http="${HTTP_CODE}" body="${HTTP_BODY}" code detail
    code="$(pj_err_code "${body}")"
    detail="$(pj_err_detail "${body}")"
    local has_pid=0 has_prid=0 d_pid d_prid
    d_pid="$(printf '%s' "${body}" | jq -r '.detail.projectId // .detail.project_id // empty' 2>/dev/null)"
    d_prid="$(printf '%s' "${body}" | jq -r '.detail.productId // .detail.product_id // empty' 2>/dev/null)"
    [[ "${d_pid}" == "${P_B}" ]] && has_pid=1
    [[ "${d_prid}" == "${F2}" ]] && has_prid=1
    if [[ "${has_pid}" == "0" || "${has_prid}" == "0" ]]; then
        # detail 不是对象（是字符串）时退回文本包含判定。
        case "${detail}" in *"${P_B}"*) has_pid=1 ;; esac
        case "${detail}" in *"${F2}"*) has_prid=1 ;; esac
    fi
    local db_prod
    db_prod="$(pj_sql "SELECT product_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_N} LIMIT 1" | head -n1)"
    if [[ "${http}" == "400" && "${code}" == "PRODUCT_NOT_IN_PROJECT" && "${has_pid}" == "1" && "${has_prid}" == "1" \
        && "${db_prod}" == "${F1}" ]]; then
        pj_ck S2-4 1 "400 PRODUCT_NOT_IN_PROJECT，detail 含 projectId=${P_B}/productId=${F2}，需求未被改写（product_id 仍 ${F1}）"
    else
        pj_ck S2-4 0 "期望 400 PRODUCT_NOT_IN_PROJECT + detail 带 ${P_B}/${F2} + 不改库；实际 HTTP=${http} code=${code:-<空>} detail=${detail:-<空>} DB product_id=${db_prod:-<空>}" \
            "PUT /api/req/requirements/${R_N} 设 productId=${F2} 时，先查 project_product(project=${P_B},product=${F2})；未启用即 400（R4）"
    fi
}

# --------------------------------------------------------------------------- S3 需求挂产品模块

check_s3_1() {
    if [[ -z "${R_A1}" || -z "${F1}" || -z "${M12}" ]]; then
        fx_missing S3-1 "夹具需求未就绪（R_A1=${R_A1:-<空>} F1=${F1:-<空>} M12=${M12:-<空>}）" \
            "DB 直插 requirement 需 V25 的 project_id/product_id/module_id 三列；先跑 Flyway V25"
        return 0
    fi
    pj_put "/api/req/requirements/${R_A1}" "$(jq -cn --argjson p "${F1}" --argjson m "${M12}" '{productId:$p,moduleId:$m}')"
    local http="${HTTP_CODE}" body="${HTTP_BODY}"
    local db_p db_m
    db_p="$(pj_sql "SELECT product_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1} LIMIT 1" | head -n1)"
    db_m="$(pj_sql "SELECT module_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1} LIMIT 1" | head -n1)"
    if pj_is2xx "${http}" && [[ "${db_p}" == "${F1}" && "${db_m}" == "${M12}" ]]; then
        pj_ck S3-1 1 "PUT 200；DB product_id=${db_p} module_id=${db_m}"
    else
        pj_ck S3-1 0 "期望 PUT 2xx 且 DB product_id=${F1}/module_id=${M12}；实际 HTTP=${http} DB=(product_id=${db_p:-<空>},module_id=${db_m:-<空>}) body=$(pj_snippet "${body}")" \
            "§4 PUT /api/req/requirements/{id} 必须接受 productId/moduleId 并落 requirement 两列（否则「四处同源」无从谈起）"
    fi
}

check_s3_2() {
    if [[ -z "${R_A1}" ]]; then fx_missing S3-2 "需求夹具未就绪" "先看 S0"; return 0; fi
    local exp_p exp_pcode exp_pname exp_pr exp_prname exp_m exp_mname
    exp_p="$(pj_sql "SELECT project_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1}" | head -n1)"
    exp_pcode="$(pj_sql "SELECT code FROM project WHERE tenant_id=${TENANT_ID} AND id=${exp_p}" | head -n1)"
    exp_pname="$(pj_sql "SELECT name FROM project WHERE tenant_id=${TENANT_ID} AND id=${exp_p}" | head -n1)"
    exp_pr="$(pj_sql "SELECT product_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1}" | head -n1)"
    exp_prname="$(pj_sql "SELECT name FROM product WHERE tenant_id=${TENANT_ID} AND id=${exp_pr}" | head -n1)"
    exp_m="$(pj_sql "SELECT module_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1}" | head -n1)"
    exp_mname="$(pj_sql "SELECT name FROM module WHERE tenant_id=${TENANT_ID} AND id=${exp_m}" | head -n1)"
    local expected="${exp_p}|${exp_pcode}|${exp_pname}|${exp_pr}|${exp_prname}|${exp_m}|${exp_mname}|"
    pj_get "/api/req/requirements/${R_A1}"
    local http="${HTTP_CODE}" body="${HTTP_BODY}" actual
    actual="$(req_seven "${body}")"
    if [[ "${http}" == "200" && "${actual}" == "${expected}" ]]; then
        pj_ck S3-2 1 "详情 7 字段 = ${actual}"
    else
        pj_ck S3-2 0 "期望 ${expected}；实际 HTTP=${http} ${actual:-<空>} body=$(pj_snippet "${body}")" \
            "GET /api/req/requirements/${R_A1} 的 view 上要同时带 projectId/projectCode/projectName/productId/productName/moduleId/moduleName（§4 四处同源）"
    fi
}

check_s3_3() {
    if [[ -z "${R_A1}" || -z "${P_A}" ]]; then fx_missing S3-3 "夹具未就绪" "先看 S0"; return 0; fi
    pj_get "/api/req/requirements/${R_A1}"
    local detail_http="${HTTP_CODE}" detail_body="${HTTP_BODY}" expected
    expected="$(req_seven "${detail_body}")"
    list_reqs "&projectId=${P_A}"
    local http="${LQ_HTTP}" body="${LQ_BODY}" row actual
    row="$(req_row_in_list "${body}" "${R_A1}")"
    actual="$(req_seven "${row}")"
    if [[ "${detail_http}" == "200" && "${http}" == "200" && -n "${row}" && "${actual}" == "${expected}" ]]; then
        pj_ck S3-3 1 "列表行与详情 7 字段一致：${actual}"
    else
        pj_ck S3-3 0 "期望 列表行=详情=${expected}；实际 详情HTTP=${detail_http} 列表HTTP=${http} 行=${row:-<未命中>} 字段=${actual:-<空>}" \
            "GET /api/req/requirements?projectId=${P_A} 的 items[] 必须与详情同名同值（列表与详情同源，r27 的教训）"
    fi
}

check_s3_4() {
    if [[ -z "${R_A1}" || -z "${P_A}" ]]; then fx_missing S3-4 "夹具未就绪" "先看 S0"; return 0; fi
    pj_export_csv "/api/req/requirements/export.csv?projectId=${P_A}&page=1&size=${PJ_PAGE_SIZE}" "${TMP_CSV}"
    local http="${EXPORT_HTTP}" header row
    header="$(pj_csv_line "${TMP_CSV}" 2)"
    row="$(pj_csv_row_of "${TMP_CSV}" "${R_A1_CODE}")"
    local norm
    norm="$(printf '%s' "${header}" | tr -d '_' | tr 'A-Z' 'a-z')"
    local h_p=0 h_pr=0 h_m=0 v_p=0 v_pr=0 v_m=0
    # 期望值取自 DB（产品的 PUT 改名只有 S1-3 通过时才生效，所以这里按库里的真值比）。
    local exp_pname exp_mname exp_prid
    exp_prid="$(pj_sql "SELECT product_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1} LIMIT 1" | head -n1)"
    exp_pname="$(pj_sql "SELECT name FROM product WHERE tenant_id=${TENANT_ID} AND id=${exp_prid:-0} LIMIT 1" | head -n1)"
    exp_mname="$(pj_sql "SELECT name FROM module WHERE tenant_id=${TENANT_ID} AND id=${M12} LIMIT 1" | head -n1)"
    case "${norm}" in *projectcode*) h_p=1 ;; esac
    case "${norm}" in *productname*) h_pr=1 ;; esac
    case "${norm}" in *modulename*) h_m=1 ;; esac
    case "${row}" in *"${PA_CODE}"*) v_p=1 ;; esac
    if [[ -n "${exp_pname}" ]]; then case "${row}" in *"${exp_pname}"*) v_pr=1 ;; esac; fi
    if [[ -n "${exp_mname}" ]]; then case "${row}" in *"${exp_mname}"*) v_m=1 ;; esac; fi
    if [[ "${http}" == "200" && "${h_p}" == "1" && "${h_pr}" == "1" && "${h_m}" == "1" \
        && "${v_p}" == "1" && "${v_pr}" == "1" && "${v_m}" == "1" ]]; then
        pj_ck S3-4 1 "表头含 projectCode/productName/moduleName；行含 ${PA_CODE}/产品名/模块名"
    else
        pj_ck S3-4 0 "期望 HTTP=200 表头含三列、行含项目/产品/模块值；实际 HTTP=${http} 表头=${header:-<空>} 行=${row:-<空>} 标志 h=${h_p}${h_pr}${h_m} v=${v_p}${v_pr}${v_m}" \
            "GET /api/req/requirements/export.csv?projectId=${P_A} 必须与列表同源（RequirementExport.writeHeader/writeRows 加同 7 字段）"
    fi
}

check_s3_5() {
    if [[ -z "${REL_ID}" || -z "${R_A1}" ]]; then
        fx_missing S3-5 "版本未创建或需求未挂版本（REL_ID=${REL_ID:-<空>} R_A1=${R_A1:-<空>}）" \
            "POST /api/req/releases + release_requirement 关联；§4「版本详情」指 GET /api/req/releases/{id}"
        return 0
    fi
    pj_get "/api/req/releases/${REL_ID}"
    local http="${HTTP_CODE}" body="${HTTP_BODY}"
    local row
    row="$(printf '%s' "${body}" | jq -c --argjson id "${R_A1}" \
        '(.requirements // .items // [])[] | select(((.id // .view.id) | tostring) == ($id | tostring))' 2>/dev/null)"
    local actual
    actual="$(req_seven "${row}")"
    local exp_p exp_pr exp_m
    exp_p="$(pj_sql "SELECT project_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1}" | head -n1)"
    exp_pr="$(pj_sql "SELECT product_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1}" | head -n1)"
    exp_m="$(pj_sql "SELECT module_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_A1}" | head -n1)"
    local ok=0
    [[ "${http}" == "200" && -n "${row}" ]] || ok=0
    if [[ "${http}" == "200" && -n "${row}" ]]; then
        case "${actual}" in "${exp_p}|"*) case "${actual}" in *"|${exp_pr}|"*) case "${actual}" in *"|${exp_m}|"*) ok=1 ;; esac ;; esac ;; esac
    fi
    if [[ "${ok}" == "1" ]]; then
        pj_ck S3-5 1 "版本 ${REL_ID} 的 requirements[] 行带 7 字段：${actual}"
    else
        pj_ck S3-5 0 "期望 requirements[] 命中 R_A1 且带 project/product/module 7 字段；实际 HTTP=${http} 行=${row:-<未命中>} 字段=${actual:-<空>}" \
            "GET /api/req/releases/${REL_ID} 的 RequirementViews.View 也要带这 7 个字段（版本详情是「四处同源」的第四处）"
    fi
}

check_s3_6() {
    if [[ -z "${R_N}" || -z "${F1}" || -z "${M21}" ]]; then
        fx_missing S3-6 "夹具未就绪（R_N=${R_N:-<空>} F1=${F1:-<空>} M21=${M21:-<空>}）" "先看 S0"
        return 0
    fi
    # M21 属 F2；需求 product 仍为 F1（上一条 PRODUCT_NOT_IN_PROJECT 未改库）→ 400 MODULE_MISMATCH。
    pj_put "/api/req/requirements/${R_N}" "$(jq -cn --argjson p "${F1}" --argjson m "${M21}" '{productId:$p,moduleId:$m}')"
    local http="${HTTP_CODE}" body="${HTTP_BODY}" code
    code="$(pj_err_code "${body}")"
    local db_m
    db_m="$(pj_sql "SELECT module_id FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R_N}" | head -n1)"
    if [[ "${http}" == "400" && "${code}" == "MODULE_MISMATCH" && "${db_m}" != "${M21}" ]]; then
        pj_ck S3-6 1 "400 MODULE_MISMATCH（module ${M21} 属 F2，product=F1），需求 module_id 未被改写"
    else
        pj_ck S3-6 0 "期望 400 MODULE_MISMATCH 且不改库；实际 HTTP=${http} code=${code:-<空>} DB module_id=${db_m:-<空>} body=$(pj_snippet "${body}")" \
            "§5 R5：PUT /api/req/requirements/${R_N} 时 module_id 的父产品必须等于 product_id，否则 400 MODULE_MISMATCH"
    fi
}

# --------------------------------------------------------------------------- S4 列表筛选

check_s4_1() {
    if [[ -z "${P_A}" ]]; then fx_missing S4-1 "夹具项目未就绪" "先看 S0"; return 0; fi
    local sql_ids
    sql_ids="$(reqs_of_project_sql "${P_A}")"
    list_reqs "&projectId=${P_A}"
    local api_ids
    api_ids="$(pj_ids "${LQ_BODY}")"
    if [[ -n "${sql_ids// /}" ]] && pj_same_set "${api_ids}" "${sql_ids}"; then
        pj_ck S4-1 1 "projectId=${P_A}：API=[${api_ids}] = SQL=[${sql_ids}]"
    else
        pj_ck S4-1 0 "期望 API 集合=SQL 集合；实际 API=[${api_ids}] SQL=[${sql_ids}] HTTP=${LQ_HTTP} body=$(pj_snippet "${LQ_BODY}")" \
            "GET /api/req/requirements?projectId= 必须与 requirement.project_id 真值一致（§4 筛选 + §8 S4-1）"
    fi
}

check_s4_2() {
    if [[ -z "${F1}" ]]; then fx_missing S4-2 "产品夹具未就绪" "先看 S0"; return 0; fi
    local sql_ids
    sql_ids="$(reqs_by_product_sql "${F1}")"
    list_reqs "&productId=${F1}"
    local api_ids
    api_ids="$(pj_ids "${LQ_BODY}")"
    if [[ -n "${sql_ids// /}" ]] && pj_same_set "${api_ids}" "${sql_ids}"; then
        pj_ck S4-2 1 "productId=${F1}：API=[${api_ids}] = SQL=[${sql_ids}]"
    else
        pj_ck S4-2 0 "期望 API 集合=SQL 集合；实际 API=[${api_ids}] SQL=[${sql_ids}] HTTP=${LQ_HTTP} body=$(pj_snippet "${LQ_BODY}")" \
            "GET /api/req/requirements?productId= 必须与 requirement.product_id 真值一致"
    fi
}

check_s4_3() {
    if [[ -z "${M11}" ]]; then fx_missing S4-3 "模块夹具未就绪" "先看 S0"; return 0; fi
    local sql_ids
    sql_ids="$(reqs_by_module_sql "${M11}")"
    list_reqs "&moduleId=${M11}"
    local api_ids
    api_ids="$(pj_ids "${LQ_BODY}")"
    if [[ -n "${sql_ids// /}" ]] && pj_same_set "${api_ids}" "${sql_ids}"; then
        pj_ck S4-3 1 "moduleId=${M11}：API=[${api_ids}] = SQL=[${sql_ids}]"
    else
        pj_ck S4-3 0 "期望 API 集合=SQL 集合；实际 API=[${api_ids}] SQL=[${sql_ids}] HTTP=${LQ_HTTP} body=$(pj_snippet "${LQ_BODY}")" \
            "GET /api/req/requirements?moduleId= 必须与 requirement.module_id 真值一致"
    fi
}

# --------------------------------------------------------------------------- S5 项目隔离

check_s5_1() {
    if [[ -z "${D_VEN}" || -z "${D_ORD}" ]]; then
        fx_missing S5-1 "演示项目缺失（VEN=${D_VEN:-<空>} ORD=${D_ORD:-<空>}）" "先 make platform-demo-reset（§7）"
        return 0
    fi
    local ven_ids ord_ids
    ven_ids="$(reqs_of_project_sql "${D_VEN}")"
    ord_ids="$(reqs_of_project_sql "${D_ORD}")"
    if ! pj_login biz1; then
        pj_ck S5-1 0 "biz1 登录失败" "t1 种子里必须有 biz1（gate-fixture.sh）"
        return 0
    fi
    list_reqs ""
    local http="${LQ_HTTP}" body="${LQ_BODY}" api_ids inter ord_visible=1
    api_ids="$(pj_ids "${body}")"
    inter="$(pj_intersect "${api_ids}" "${ven_ids}")"
    # 列表里只要出现一条 VEN-A 的需求就越权；另外必须仍有可见行，否则「不可见」可能是全空造成的假通过。
    pj_set_in "${api_ids}" "${ord_ids}" || ord_visible=0
    if [[ "${http}" == "200" && -z "${inter// /}" && -n "${api_ids// /}" && "${ord_visible}" == "1" ]]; then
        pj_ck S5-1 1 "biz1 列表 [${api_ids}] 与 VEN-A [${ven_ids}] 无交集，且全部落在 ORD [${ord_ids}] 内"
    else
        pj_ck S5-1 0 "期望 VEN-A 需求不可见且仍有 ORD 行；实际 HTTP=${http} 列表=[${api_ids}] VEN-A=[${ven_ids}] 交集=[${inter}] 全在ORD内=${ord_visible} body=$(pj_snippet "${body}")" \
            "§5 R1：无 X-Project-Id 时非管理员只按「参与的活跃项目」过滤；biz1 只参与 PRJ-ORD（可见集合必须是 ORD 的非空子集）"
    fi
}

check_s5_2() {
    if [[ -z "${D_VEN}" ]]; then fx_missing S5-2 "演示项目缺失" "先 make platform-demo-reset"; return 0; fi
    local ven_ids first
    ven_ids="$(reqs_of_project_sql "${D_VEN}")"
    first="$(printf '%s' "${ven_ids}" | awk '{print $1}')"
    if [[ -z "${first}" ]]; then fx_missing S5-2 "VEN-A 项目下没有需求（§7 期望 2 条）" "demo-reset 必须把新增 2 条需求挂到 PRJ-VEN-A"; return 0; fi
    if ! pj_login biz1; then
        pj_ck S5-2 0 "biz1 登录失败" "检查 gate-fixture.sh 的种子账号"
        return 0
    fi
    pj_get "/api/req/requirements/${first}"
    local http="${HTTP_CODE}" body="${HTTP_BODY}" code
    code="$(pj_err_code "${body}")"
    if [[ "${http}" == "404" && "${code}" == "NOT_FOUND" ]]; then
        pj_ck S5-2 1 "biz1 读 VEN-A 需求 id=${first} → 404 NOT_FOUND（不泄露存在性）"
    else
        pj_ck S5-2 0 "期望 404 NOT_FOUND（业务码）；实际 HTTP=${http} code=${code:-<空>} body=$(pj_snippet "${body}")" \
            "§5 R2：非成员按 id 读需求必须业务 404 NOT_FOUND；裸 404（路由未落地）不算通过"
    fi
}

check_s5_3() {
    if [[ -z "${D_VEN}" ]]; then fx_missing S5-3 "演示项目缺失" "先 make platform-demo-reset"; return 0; fi
    if ! pj_login biz1; then
        pj_ck S5-3 0 "biz1 登录失败" "检查 gate-fixture.sh 的种子账号"
        return 0
    fi
    pj_get_p "${D_VEN}" "/api/req/requirements?page=1&size=${PJ_PAGE_SIZE}"
    local http="${HTTP_CODE}" body="${HTTP_BODY}" code
    code="$(pj_err_code "${body}")"
    if [[ "${http}" == "403" && "${code}" == "PROJECT_FORBIDDEN" ]]; then
        pj_ck S5-3 1 "X-Project-Id=${D_VEN} → 403 PROJECT_FORBIDDEN"
    else
        pj_ck S5-3 0 "期望 403 PROJECT_FORBIDDEN；实际 HTTP=${http} code=${code:-<空>} body=$(pj_snippet "${body}")" \
            "§5 R6：X-Project-Id 指向非成员项目 → 403 PROJECT_FORBIDDEN（biz1 不是 PRJ-VEN-A 成员）"
    fi
}

check_s5_4() {
    if [[ -z "${D_VEN}" || -z "${D_ORD}" ]]; then fx_missing S5-4 "演示项目缺失" "先 make platform-demo-reset"; return 0; fi
    local ven_ids ord_ids
    ven_ids="$(reqs_of_project_sql "${D_VEN}")"
    ord_ids="$(reqs_of_project_sql "${D_ORD}")"
    if ! pj_login vpm1; then
        pj_ck S5-4 0 "vpm1 登录失败" "t1 种子里必须有 vpm1（VENDOR_PM，vendor=VEN-A）"
        return 0
    fi
    pj_get_p "${D_VEN}" "/api/req/requirements?page=1&size=${PJ_PAGE_SIZE}"
    local http="${HTTP_CODE}" body="${HTTP_BODY}" api_ids inter in_ven=1
    api_ids="$(pj_ids "${body}")"
    inter="$(pj_intersect "${api_ids}" "${ord_ids}")"
    pj_set_in "${api_ids}" "${ven_ids}" || in_ven=0
    if [[ "${http}" == "200" && -n "${api_ids// /}" && -z "${inter// /}" && "${in_ven}" == "1" ]]; then
        pj_ck S5-4 1 "vpm1 带头 ${D_VEN} → [${api_ids}]，全部落在 VEN-A [${ven_ids}] 内且无 ORD 行"
    else
        pj_ck S5-4 0 "期望 列表非空且 ⊆ VEN-A [${ven_ids}]、无 ORD [${ord_ids}]；实际 HTTP=${http} 列表=[${api_ids}] 交集ORD=[${inter}] 全在VEN=${in_ven} body=$(pj_snippet "${body}")" \
            "§5 R6：成员带 X-Project-Id 时列表自动追加 project_id=:current；vpm1 只参与 PRJ-VEN-A"
    fi
}

check_s5_5() {
    if [[ -z "${D_VEN}" || -z "${D_ORD}" ]]; then fx_missing S5-5 "演示项目缺失" "先 make platform-demo-reset"; return 0; fi
    local ven_ids ord_ids
    ven_ids="$(reqs_of_project_sql "${D_VEN}")"
    ord_ids="$(reqs_of_project_sql "${D_ORD}")"
    local admin_ok=0 pmo_ok=0 a_ids p_ids a_http p_http
    if pj_login admin; then
        list_reqs ""
        a_http="${LQ_HTTP}"
        a_ids="$(pj_ids "${LQ_BODY}")"
        pj_set_in "${ven_ids}" "${a_ids}" && pj_set_in "${ord_ids}" "${a_ids}" && admin_ok=1
    fi
    if pj_login tl1; then
        list_reqs ""
        p_http="${LQ_HTTP}"
        p_ids="$(pj_ids "${LQ_BODY}")"
        pj_set_in "${ven_ids}" "${p_ids}" && pj_set_in "${ord_ids}" "${p_ids}" && pmo_ok=1
    fi
    if [[ "${admin_ok}" == "1" && "${pmo_ok}" == "1" ]]; then
        pj_ck S5-5 1 "admin 与 PMO(tl1) 都能看到两项目的需求（VEN-A ${ven_ids} / ORD ${ord_ids}）"
    else
        pj_ck S5-5 0 "期望两者都不受限；实际 admin(HTTP=${a_http:-?} 全见=${admin_ok} [${a_ids:-}]) PMO(tl1)(HTTP=${p_http:-?} 全见=${pmo_ok} [${p_ids:-}])" \
            "§5 R3：PLATFORM_ADMIN 与拥有 project:manage 的 PMO 不受项目限制；tl1 必须是 PMO 且被授予 project:manage"
    fi
}

# --------------------------------------------------------------------------- S6 /projects/mine

check_s6_1() {
    if [[ -z "${D_VEN}" || -z "${D_ORD}" ]]; then fx_missing S6-1 "演示项目缺失" "先 make platform-demo-reset"; return 0; fi
    local dev_codes vpm_codes biz_codes dev_n vpm_n biz_n http_ok=1
    if pj_login dev1; then
        mine_projects
        [[ "${MINE_HTTP}" == "200" ]] || http_ok=0
        dev_n="$(pj_len "${MINE_BODY}")"
        dev_codes="$(pj_codes "${MINE_BODY}")"
    else
        http_ok=0
    fi
    if pj_login vpm1; then
        mine_projects
        [[ "${MINE_HTTP}" == "200" ]] || http_ok=0
        vpm_n="$(pj_len "${MINE_BODY}")"
        vpm_codes="$(pj_codes "${MINE_BODY}")"
    else
        http_ok=0
    fi
    if pj_login biz1; then
        mine_projects
        [[ "${MINE_HTTP}" == "200" ]] || http_ok=0
        biz_n="$(pj_len "${MINE_BODY}")"
        biz_codes="$(pj_codes "${MINE_BODY}")"
    else
        http_ok=0
    fi
    local ok=1
    [[ "${http_ok}" == "1" ]] || ok=0
    [[ "${dev_n}" == "${PJ_MINE_DEV1}" ]] || ok=0
    [[ "${vpm_n}" == "${PJ_MINE_VPM1}" ]] || ok=0
    [[ "${biz_n}" == "${PJ_MINE_BIZ1}" ]] || ok=0
    [[ "${dev_codes}" == "$(printf '%s\n' "${PJ_PROJ_ORD}" "${PJ_PROJ_VEN}" | sort | tr '\n' ' ')" ]] || ok=0
    [[ "${vpm_codes}" == "$(printf '%s\n' "${PJ_PROJ_VEN}" | sort | tr '\n' ' ')" ]] || ok=0
    [[ "${biz_codes}" == "$(printf '%s\n' "${PJ_PROJ_ORD}" | sort | tr '\n' ' ')" ]] || ok=0
    if [[ "${ok}" == "1" ]]; then
        pj_ck S6-1 1 "dev1=${dev_n}[${dev_codes}] vpm1=${vpm_n}[${vpm_codes}] biz1=${biz_n}[${biz_codes}]"
    else
        pj_ck S6-1 0 "期望 dev1=${PJ_MINE_DEV1}/vpm1=${PJ_MINE_VPM1}/biz1=${PJ_MINE_BIZ1}；实际 dev1=${dev_n:-?}[${dev_codes:-}] vpm1=${vpm_n:-?}[${vpm_codes:-}] biz1=${biz_n:-?}[${biz_codes:-}]" \
            "GET /api/req/projects/mine 必须只回当前用户参与的活跃项目（code/name/groupName/line/vendorName/memberRole）"
    fi
}

check_s6_2() {
    if [[ -z "${P_A}" || -z "${P_B}" || -z "${U_BIZ1}" ]]; then fx_missing S6-2 "夹具项目/成员未就绪" "先看 S0"; return 0; fi
    # 成员夹具在这里才加（S6-1 已跑完，biz1 的 mine 不会被夹具污染）。
    # 身份必须先回 admin：S6-1 结束时环境里是 biz1/vpm1 的 token，拿它去加成员会被 403，
    # 那是夹具自己的身份错，不是契约缺陷。
    if ! pj_login admin; then
        pj_ck S6-2 0 "admin 重新登录失败（加成员前置）" "t1 种子里必须有 admin/Admin@12345"
        return 0
    fi
    add_member "${P_A}" "${U_BIZ1}" "DEV"
    local add_a="${AM_HTTP}"
    add_member "${P_B}" "${U_BIZ1}" "DEV"
    local add_b="${AM_HTTP}"
    if ! pj_is2xx "${add_a}" || ! pj_is2xx "${add_b}"; then
        pj_ck S6-2 0 "加成员失败：POST /projects/${P_A}/members → ${add_a}；POST /projects/${P_B}/members → ${add_b}" \
            "POST /api/req/projects/{id}/members {userId,roleInProject} 需 2xx；biz1 用户 id=${U_BIZ1}"
        return 0
    fi
    if ! pj_login biz1; then
        pj_ck S6-2 0 "biz1 登录失败" "检查 gate-fixture.sh 的种子账号"
        return 0
    fi
    mine_projects
    local before_n
    before_n="$(pj_len "${MINE_BODY}")"
    # 移出成员同样是管理动作：用 biz1 自己的 token 删自己必然 403（那是权限正确），
    # 必须先回 admin 再删，然后用 biz1 的口径看 mine 是否立即少 1。
    pj_login admin >/dev/null 2>&1
    pj_delete "/api/req/projects/${P_B}/members/${U_BIZ1}"
    local del_http="${HTTP_CODE}" del_body="${HTTP_BODY}"
    pj_login biz1 >/dev/null 2>&1
    mine_projects
    local after_n after_codes after_http="${MINE_HTTP}"
    after_n="$(pj_len "${MINE_BODY}")"
    after_codes="$(pj_codes "${MINE_BODY}")"
    if pj_is2xx "${del_http}" && [[ "${after_n}" == "$((before_n - 1))" ]] && [[ "${after_http}" == "200" ]]; then
        pj_ck S6-2 1 "移除前 ${before_n} → 移除后 ${after_n}（[${after_codes}]）"
    else
        pj_ck S6-2 0 "期望 DELETE 2xx 且 mine 少 1；实际 DELETE=${del_http}(body=$(pj_snippet "${del_body}")) 前=${before_n} 后=${after_n}[${after_codes}] HTTP=${after_http}" \
            "DELETE /api/req/projects/${P_B}/members/${U_BIZ1} 后 /projects/mine 必须立即少 1（active=0 就不算参与）"
    fi
}

check_s6_3() {
    if [[ -z "${P_B}" || -z "${P_A}" ]]; then fx_missing S6-3 "夹具项目未就绪" "先看 S0"; return 0; fi
    local b_ids a_ids
    b_ids="$(reqs_of_project_sql "${P_B}")"
    a_ids="$(reqs_of_project_sql "${P_A}")"
    if ! pj_login biz1; then
        pj_ck S6-3 0 "biz1 登录失败" "检查 gate-fixture.sh 的种子账号"
        return 0
    fi
    list_reqs ""
    local http="${LQ_HTTP}" body="${LQ_BODY}" api_ids inter
    api_ids="$(pj_ids "${body}")"
    inter="$(pj_intersect "${api_ids}" "${b_ids}")"
    if [[ "${http}" == "200" && -z "${inter// /}" && -n "${api_ids// /}" && -n "${b_ids// /}" ]]; then
        pj_ck S6-3 1 "移出 P_B 后 biz1 列表 [${api_ids}] 不含 P_B [${b_ids}]，且不是全空（仍在 P_A/其它项目有可见行）"
    else
        pj_ck S6-3 0 "期望 P_B 需求为空、其余仍可见（过滤生效而非恰好全空）；实际 HTTP=${http} 列表=[${api_ids}] P_B=[${b_ids}] 交集=[${inter}]" \
            "§8 S8-2：删掉最后一个成员后该项目列表必须变空——同时别处仍可见，证明不是「过滤没生效但恰好为空」"
    fi
}

# --------------------------------------------------------------------------- S7 厂商与租户

check_s7_1() {
    if [[ -z "${VEN_A}" ]]; then fx_missing S7-1 "VEN-A 缺失" "make platform-seed"; return 0; fi
    local sql_ids
    sql_ids="$(pj_sql "SELECT id FROM requirement WHERE tenant_id=${TENANT_ID} AND (owner_vendor_id=${VEN_A} OR assignee_vendor_id=${VEN_A})" | tr '\n' ' ')"
    if ! pj_login vendor1; then
        pj_ck S7-1 0 "vendor1 登录失败" "t1 种子里必须有 vendor1（PMO，vendor=VEN-A）"
        return 0
    fi
    list_reqs ""
    local http="${LQ_HTTP}" body="${LQ_BODY}" api_ids in_ven=1
    api_ids="$(pj_ids "${body}")"
    pj_set_in "${api_ids}" "${sql_ids}" || in_ven=0
    if [[ "${http}" == "200" ]] && [[ "${in_ven}" == "1" ]] && [[ -n "${api_ids// /}" ]]; then
        pj_ck S7-1 1 "vendor1 列表=[${api_ids}] ⊆ SQL 本厂商真值=[${sql_ids}]（只看到自己厂商承接的行）"
    else
        pj_ck S7-1 0 "期望 列表 ⊆ SQL 本厂商集合且非空；实际 HTTP=${http} 列表=[${api_ids}] SQL=[${sql_ids}] 全在本厂商=${in_ven} body=$(pj_snippet "${body}")" \
            "§5 R7：项目过滤是在 ScopeSql 的 domain/vendor/org 条件之外再叠加；vendor1 只能看 owner_vendor_id/assignee_vendor_id=VEN-A 的行"
    fi
}

check_s7_2() {
    if [[ -z "${D_VEN}" || -z "${VEN_B}" ]]; then fx_missing S7-2 "VEN-A 项目/VEN-B 缺失" "make platform-seed && platform-demo-reset"; return 0; fi
    local ven_ids sql_b
    ven_ids="$(reqs_of_project_sql "${D_VEN}")"
    sql_b="$(pj_sql "SELECT id FROM requirement WHERE tenant_id=${TENANT_ID} AND (owner_vendor_id=${VEN_B} OR assignee_vendor_id=${VEN_B})" | tr '\n' ' ')"
    if ! pj_login vendor2; then
        pj_ck S7-2 0 "vendor2 登录失败" "t1 种子里必须有 vendor2（DEV，vendor=VEN-B）"
        return 0
    fi
    list_reqs ""
    local http="${LQ_HTTP}" body="${LQ_BODY}" api_ids inter
    api_ids="$(pj_ids "${body}")"
    inter="$(pj_intersect "${api_ids}" "${ven_ids}")"
    if [[ "${http}" == "200" ]] && [[ -z "${inter// /}" ]] && [[ -z "${sql_b// /}" ]]; then
        pj_ck S7-2 1 "vendor2 列表=[${api_ids}]，VEN-A 项目 [${ven_ids}] 一行都看不到；SQL VEN-B 真值 0"
    else
        pj_ck S7-2 0 "期望 VEN-A 行 0 且 SQL VEN-B=0；实际 HTTP=${http} 列表=[${api_ids}] 交集=[${inter}] SQL VEN-B=[${sql_b}]" \
            "§5 R7：VEN-B 用户看不到 VEN-A 承接的需求；demo 数据里 VEN-B 承接应为 0 条（§7 两条新需求挂 VEN-A 厂商）"
    fi
}

check_s7_3() {
    local t1_proj="${P_A}" t1_req="${R_A1}"
    if [[ -z "${t1_proj}" || -z "${t1_req}" ]]; then fx_missing S7-3 "夹具项目/需求未就绪" "先看 S0"; return 0; fi
    # S7-2 结束时环境里是 vendor2 的 token；建租户必须用 t1 admin，否则 403 是身份错而不是契约问题。
    if ! pj_login admin; then
        pj_ck S7-3 0 "admin 重新登录失败（建租户前置）" "t1 种子里必须有 admin/Admin@12345"
        return 0
    fi
    T2_CODE="pj${TAG_NUM}"
    pj_post /api/req/admin/tenants "$(jq -cn --arg c "${T2_CODE}" --arg n "项目门禁租户 ${GATE_TAG}" \
        --arg a "admin" --arg p "${PJ_ADMIN_PASS}" \
        '{code:$c,name:$n,adminUsername:$a,adminPassword:$p}')"
    T2_ID="$(pj_pick "${HTTP_BODY}" '.id' '.tenantId')"
    case "${T2_ID}" in '' | *[!0-9]*) T2_ID="" ;; esac
    if [[ -z "${T2_ID}" ]]; then
        pj_ck S7-3 0 "建 t2 租户失败 HTTP=${HTTP_CODE} body=$(pj_snippet)" \
            "POST /api/req/admin/tenants 需 201 返回 id；t1 的 admin 必须能建租户"
        return 0
    fi
    if ! pj_login_as "${T2_CODE}" admin "${PJ_ADMIN_PASS}"; then
        pj_ck S7-3 0 "t2 admin 登录失败（租户 ${T2_CODE}）" "检查 TenantProvisioner 是否建了 admin 用户"
        pj_login admin >/dev/null 2>&1
        return 0
    fi
    pj_get "/api/req/projects/${t1_proj}"
    local p_http="${HTTP_CODE}" p_body="${HTTP_BODY}" p_code req_http req_body req_code
    p_code="$(pj_err_code "${p_body}")"
    pj_get "/api/req/requirements/${t1_req}"
    req_http="${HTTP_CODE}"
    req_body="${HTTP_BODY}"
    req_code="$(pj_err_code "${req_body}")"
    pj_login admin >/dev/null 2>&1
    if [[ "${p_http}" == "404" && -n "${p_code}" && "${req_http}" == "404" && -n "${req_code}" ]]; then
        pj_ck S7-3 1 "t2(${T2_CODE}) 读 t1 项目 id=${t1_proj} → 404 ${p_code}；读需求 id=${t1_req} → 404 ${req_code}"
    else
        pj_ck S7-3 0 "期望两处都业务 404；实际 项目 HTTP=${p_http} code=${p_code:-<空>}；需求 HTTP=${req_http} code=${req_code:-<空>}" \
            "跨租户必须业务 404（带 code）；用 t2 自己的 token，不要 t1 token + t2 头（网关会 403）"
    fi
}

# --------------------------------------------------------------------------- S8 演示口径与收尾

check_s8_1() {
    local miss=""
    [[ -n "${D_ORD}" ]] || miss="${miss} ${PJ_PROJ_ORD}"
    [[ -n "${D_INV}" ]] || miss="${miss} ${PJ_PROJ_INV}"
    [[ -n "${D_VEN}" ]] || miss="${miss} ${PJ_PROJ_VEN}"
    [[ -n "${D_TRADE}" ]] || miss="${miss} ${PJ_PRODUCT_TRADE}"
    [[ -n "${D_STOCK}" ]] || miss="${miss} ${PJ_PRODUCT_STOCK}"
    [[ -n "${D_PORTAL}" ]] || miss="${miss} ${PJ_PRODUCT_PORTAL}"
    if [[ -n "${miss}" ]]; then
        fx_missing S8-1 "演示主数据缺失：${miss}" "先 make platform-seed && make platform-demo-reset（§7）"
        return 0
    fi
    local groups projects products modules reqs ord_reqs ven_reqs
    groups="$(pj_sql_num "SELECT COUNT(*) FROM project_group WHERE tenant_id=${TENANT_ID} AND code IN ('${PJ_GROUP_SUPPLY}','${PJ_GROUP_DIGITAL}')")"
    projects="$(pj_sql_num "SELECT COUNT(*) FROM project WHERE tenant_id=${TENANT_ID} AND code IN ('${PJ_PROJ_ORD}','${PJ_PROJ_INV}','${PJ_PROJ_VEN}')")"
    products="$(pj_sql_num "SELECT COUNT(*) FROM product WHERE tenant_id=${TENANT_ID} AND code IN ('${PJ_PRODUCT_TRADE}','${PJ_PRODUCT_STOCK}','${PJ_PRODUCT_PORTAL}')")"
    modules="$(pj_sql_num "SELECT COUNT(*) FROM module WHERE tenant_id=${TENANT_ID} AND product_id IN (${D_TRADE},${D_STOCK},${D_PORTAL})")"
    reqs="$(pj_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${TENANT_ID} AND project_id IN (${D_ORD},${D_VEN})")"
    ord_reqs="$(pj_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${TENANT_ID} AND project_id=${D_ORD}")"
    ven_reqs="$(pj_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${TENANT_ID} AND project_id=${D_VEN}")"
    local ok=1
    [[ "${groups}" == "${PJ_DEMO_GROUPS}" ]] || ok=0
    [[ "${projects}" == "${PJ_DEMO_PROJECTS}" ]] || ok=0
    [[ "${products}" == "${PJ_DEMO_PRODUCTS}" ]] || ok=0
    [[ "${modules}" == "${PJ_DEMO_MODULES}" ]] || ok=0
    [[ "${reqs}" == "${PJ_DEMO_REQS}" ]] || ok=0
    [[ "${ord_reqs}" == "${PJ_DEMO_ORD_REQS}" ]] || ok=0
    [[ "${ven_reqs}" == "${PJ_DEMO_VEN_REQS}" ]] || ok=0
    if [[ "${ok}" == "1" ]]; then
        pj_ck S8-1 1 "组=${groups} 项目=${projects} 产品=${products} 模块=${modules} 需求=${reqs}（ORD=${ord_reqs} + VEN-A=${ven_reqs}）"
    else
        pj_ck S8-1 0 "期望 组=${PJ_DEMO_GROUPS} 项目=${PJ_DEMO_PROJECTS} 产品=${PJ_DEMO_PRODUCTS} 模块=${PJ_DEMO_MODULES} 需求=${PJ_DEMO_REQS}(ORD ${PJ_DEMO_ORD_REQS}+VEN ${PJ_DEMO_VEN_REQS})；实际 组=${groups} 项目=${projects} 产品=${products} 模块=${modules} 需求=${reqs}(ORD ${ord_reqs}+VEN ${ven_reqs})" \
            "§7/§8 S8-1：demo-reset 必须落 2 组/3 项目/3 产品/8 模块/13 需求（11 ORD + 2 VEN-A）"
    fi
}

check_s8_2() {
    if [[ -z "${D_ORD}" || -z "${D_INV}" || -z "${D_VEN}" || -z "${D_TRADE}" || -z "${D_STOCK}" || -z "${D_PORTAL}" ]]; then
        fx_missing S8-2 "演示项目缺失" "先 make platform-demo-reset"
        return 0
    fi
    local rel_stock_ord rel_stock_inv rel_portal_ven trade_ord bad_reqs bad_pp
    rel_stock_ord="$(pj_sql_num "SELECT COUNT(*) FROM project_product WHERE project_id=${D_ORD} AND product_id=${D_STOCK} AND active=1")"
    rel_stock_inv="$(pj_sql_num "SELECT COUNT(*) FROM project_product WHERE project_id=${D_INV} AND product_id=${D_STOCK} AND active=1")"
    rel_portal_ven="$(pj_sql_num "SELECT COUNT(*) FROM project_product WHERE project_id=${D_VEN} AND product_id=${D_PORTAL} AND active=1")"
    trade_ord="$(pj_sql_num "SELECT COUNT(*) FROM project_product WHERE project_id=${D_ORD} AND product_id=${D_TRADE} AND active=1")"
    # 「数据自洽」而不是「都挂同两个项目」：S8-1 已经数过 11+2，这里看的是每条演示需求的
    # (project, product, module) 三元组本身说不说得通——产品必须在该项目启用、模块必须属于该产品。
    # 只对演示项目判：本门禁自造的 P_A/P_B 与 F1/F2 也在库里，把夹具算进来会让正确数据判红。
    bad_reqs="$(pj_sql_num "SELECT COUNT(*) FROM requirement r
        WHERE r.tenant_id=${TENANT_ID} AND r.project_id IN (${D_ORD},${D_VEN})
          AND ((r.product_id IS NOT NULL AND NOT EXISTS (
                  SELECT 1 FROM project_product pp
                  WHERE pp.project_id=r.project_id AND pp.product_id=r.product_id AND pp.active=1))
               OR (r.module_id IS NOT NULL AND NOT EXISTS (
                  SELECT 1 FROM module m WHERE m.id=r.module_id AND m.product_id=r.product_id)))")"
    bad_pp="$(pj_sql_num "SELECT COUNT(*) FROM project_product
        WHERE project_id IN (${D_ORD},${D_INV},${D_VEN})
          AND (product_id NOT IN (${D_TRADE},${D_STOCK},${D_PORTAL})
               OR (project_id=${D_ORD} AND product_id NOT IN (${D_TRADE},${D_STOCK}))
               OR (project_id=${D_INV} AND product_id<>${D_STOCK})
               OR (project_id=${D_VEN} AND product_id<>${D_PORTAL}))")"
    if [[ "${rel_stock_ord}" == "1" && "${rel_stock_inv}" == "1" && "${rel_portal_ven}" == "1" \
        && "${trade_ord}" == "1" && "${bad_reqs}" == "0" && "${bad_pp}" == "0" ]]; then
        pj_ck S8-2 1 "project_product：ORD→TRADE+STOCK、INV→STOCK、VEN-A→PORTAL 齐全；演示需求三元组自洽、无越界关系"
    else
        pj_ck S8-2 0 "期望 三组关系齐全（ORD-STOCK=${rel_stock_ord} INV-STOCK=${rel_stock_inv} VEN-PORTAL=${rel_portal_ven} ORD-TRADE=${trade_ord} 自洽违例=${bad_reqs} 越界关系=${bad_pp}）" \
            "§7：project_product 必须 ORD→TRADE+STOCK、INV→STOCK、VEN-A→PORTAL；13 条需求只挂 ORD/VEN-A"
    fi
}

check_s8_3() {
    # 负向自检①：不存在的 id 必须业务 404（证明 S5-2/S7-3 的 404 判据不是永真）。
    pj_get "/api/req/projects/${PJ_NEG_ID}"
    local p_http="${HTTP_CODE}" p_body="${HTTP_BODY}" p_code
    p_code="$(pj_err_code "${p_body}")"
    pj_get "/api/req/products/${PJ_NEG_ID}/modules"
    local m_http="${HTTP_CODE}" m_body="${HTTP_BODY}" m_code
    m_code="$(pj_err_code "${m_body}")"
    if [[ "${p_http}" == "404" && -n "${p_code}" && "${m_http}" == "404" && -n "${m_code}" ]]; then
        pj_ck S8-3 1 "负向自检①：projectId=${PJ_NEG_ID} → 404 ${p_code}；productId=${PJ_NEG_ID}/modules → 404 ${m_code}"
    else
        pj_ck S8-3 0 "负向自检①失败：GET /projects/${PJ_NEG_ID} → HTTP=${p_http} code=${p_code:-<空>}；GET /products/${PJ_NEG_ID}/modules → HTTP=${m_http} code=${m_code:-<空>}" \
            "不存在的 id 必须业务 404（带 code）；裸 404 说明路由可能没落地，判据会假通过"
    fi
}

check_s8_4() {
    # 负向自检②：同一个集合判据必须既能判同、也能对「多 1 个」判异。
    local same_rc diff_rc subset_rc
    pj_same_set "1 2 3" "3 2 1"; same_rc=$?
    pj_same_set "1 2 3 4" "1 2 3"; diff_rc=$?
    pj_set_in "1 2" "1 2 3"; subset_rc=$?
    if [[ "${same_rc}" == "0" && "${diff_rc}" == "1" ]]; then
        pj_ck S8-4 1 "负向自检②：同集合判同(rc=0)、多 1 个判异(rc=1)、子集判据 rc=${subset_rc}"
    else
        pj_ck S8-4 0 "负向自检②失败：同集合 rc=${same_rc}（期望 0）多 1 个 rc=${diff_rc}（期望 1）" \
            "pj_same_set 必须逐项比较排序去重后的集合；判据永真会让 S1/S4/S6 全部失去意义"
    fi
}

check_s8_5() {
    # 负向自检③：隔离头必须真的改变结果——去掉头后可见集合必须变宽（若头被忽略，两者相等 → 红）。
    if [[ -z "${D_VEN}" || -z "${D_ORD}" ]]; then fx_missing S8-5 "演示项目缺失" "先 make platform-demo-reset"; return 0; fi
    local ven_ids ord_ids
    ven_ids="$(reqs_of_project_sql "${D_VEN}")"
    ord_ids="$(reqs_of_project_sql "${D_ORD}")"
    if ! pj_login dev1; then
        pj_ck S8-5 0 "负向自检③失败：dev1 登录失败" "t1 种子里必须有 dev1，且 §7 要求 dev1 参与 ORD + VEN-A"
        return 0
    fi
    list_reqs ""
    local all_http="${LQ_HTTP}" all_ids
    all_ids="$(pj_ids "${LQ_BODY}")"
    pj_get_p "${D_VEN}" "/api/req/requirements?page=1&size=${PJ_PAGE_SIZE}"
    local hdr_http="${HTTP_CODE}" hdr_ids
    hdr_ids="$(pj_ids "${HTTP_BODY}")"
    local in_ven=1 wider=0
    pj_set_in "${hdr_ids}" "${ven_ids}" || in_ven=0
    # 无头时必须比带头多出至少一行（严格变宽），否则说明头被忽略。
    pj_set_in "${all_ids}" "${hdr_ids}" || wider=1
    if [[ "${all_http}" == "200" && "${hdr_http}" == "200" && -n "${hdr_ids// /}" ]] \
        && [[ "${in_ven}" == "1" ]] && [[ "${wider}" == "1" ]] && ! pj_same_set "${all_ids}" "${hdr_ids}"; then
        pj_ck S8-5 1 "负向自检③：dev1 无头=[${all_ids}]，带头 VEN-A=[${hdr_ids}]（⊆ VEN-A 且严格更窄）——头确实收窄了结果"
    else
        pj_ck S8-5 0 "负向自检③失败：期望 带头 ⊆ VEN-A [${ven_ids}]、无头严格更宽；实际 无头 HTTP=${all_http} [${all_ids}]、带头 HTTP=${hdr_http} [${hdr_ids}] 带头⊆VEN=${in_ven} 无头更宽=${wider}" \
            "若两者相等，说明 X-Project-Id 没生效（S5-4/S5-1 会一起失去意义）；先查 ProjectContext 解析与 project_id 追加"
    fi
}

# --------------------------------------------------------------------------- teardown

cleanup_tenant() { # <tenantId> <tenantCode>
    local tid="$1" code="$2" tables tbl
    case "${tid}" in '' | *[!0-9]*) return 0 ;; esac
    tables="$(pj_sql "SELECT table_name FROM information_schema.columns WHERE table_schema=DATABASE() AND column_name='tenant_id' AND table_name<>'sys_tenant'")"
    for tbl in ${tables}; do
        db_exec "DELETE FROM \`${tbl}\` WHERE tenant_id=${tid}"
    done
    db_exec "DELETE FROM sys_tenant WHERE id=${tid}"
    pj_info "t2 清理：tenant_id=${tid} code=${code} tables=$(printf '%s' "${tables}" | wc -l | tr -d ' ')"
}

teardown_fixture() {
    [[ "${TEARDOWN_DONE}" == "1" ]] && return 0
    TEARDOWN_DONE=1
    PJ_RESIDUE=0
    trap - EXIT INT TERM
    if ! db_up; then
        PJ_RESIDUE=-1
        pj_fatal "teardown 无法执行：MySQL 不可达；GATE_TAG=${GATE_TAG} 的夹具残留未清理"
        return 0
    fi
    local T="${TENANT_ID:-0}"
    case "${T}" in '' | *[!0-9]*) T=0 ;; esac
    local grp_csv proj_csv prod_csv mod_csv req_csv rel_csv
    grp_csv="$(pj_csv_or0 "${G1} ${RECORDED_GROUPS}")"
    proj_csv="$(pj_csv_or0 "${P_A} ${P_B} ${RECORDED_PROJECTS}")"
    prod_csv="$(pj_csv_or0 "${F1} ${F2} ${RECORDED_PRODUCTS}")"
    mod_csv="$(pj_csv_or0 "${M11} ${M12} ${M21} ${RECORDED_MODULES}")"
    req_csv="$(pj_csv_or0 "${R_A1} ${R_A2} ${R_A3} ${R_B1} ${R_N} ${RECORDED_REQS}")"
    rel_csv="$(pj_csv_or0 "${REL_ID}")"

    pj_info "teardown：项目组=[${grp_csv}] 项目=[${proj_csv}] 产品=[${prod_csv}] 模块=[${mod_csv}] 需求=[${req_csv}] 版本=[${rel_csv}]"

    # 先子后父；表可能尚未建（V25 未落地）时 db_exec 静默失败，残留断言会把它算红。
    db_exec "DELETE FROM release_requirement WHERE tenant_id=${T} AND (release_id IN (${rel_csv}) OR requirement_id IN (${req_csv}))"
    db_exec "DELETE FROM requirement_domain_rel WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM requirement_tag WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM requirement_follow WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM pdr_review WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM task WHERE tenant_id=${T} AND requirement_id IN (${req_csv})"
    db_exec "DELETE FROM notification WHERE tenant_id=${T} AND biz_id IN (${req_csv},${proj_csv},${prod_csv},${grp_csv})"
    db_exec "DELETE FROM audit_log WHERE tenant_id=${T} AND biz_id IN (${req_csv},${proj_csv},${prod_csv},${grp_csv})"
    db_exec "DELETE FROM attachment WHERE tenant_id=${T} AND biz_id IN (${req_csv},${proj_csv})"
    db_exec "DELETE FROM wf_history WHERE tenant_id=${T} AND instance_id IN (SELECT id FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv}))"
    db_exec "DELETE FROM wf_task WHERE tenant_id=${T} AND instance_id IN (SELECT id FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv}))"
    db_exec "DELETE FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv})"
    db_exec "DELETE FROM requirement WHERE tenant_id=${T} AND (id IN (${req_csv}) OR title LIKE '%${GATE_TAG}%')"
    db_exec "DELETE FROM milestone WHERE tenant_id=${T} AND release_id IN (${rel_csv})"
    db_exec "DELETE FROM release_review WHERE tenant_id=${T} AND release_id IN (${rel_csv})"
    db_exec "DELETE FROM \`release\` WHERE tenant_id=${T} AND (id IN (${rel_csv}) OR name LIKE '%${GATE_TAG}%')"
    db_exec "DELETE FROM project_product WHERE project_id IN (${proj_csv}) OR product_id IN (${prod_csv})"
    db_exec "DELETE FROM project_member WHERE tenant_id=${T} AND project_id IN (${proj_csv})"
    db_exec "DELETE FROM module WHERE tenant_id=${T} AND (id IN (${mod_csv}) OR product_id IN (${prod_csv}) OR code LIKE '%${TAG_NUM}%')"
    db_exec "DELETE FROM project WHERE tenant_id=${T} AND (id IN (${proj_csv}) OR code LIKE '%${TAG_NUM}%')"
    db_exec "DELETE FROM product WHERE tenant_id=${T} AND (id IN (${prod_csv}) OR code LIKE '%${TAG_NUM}%')"
    db_exec "DELETE FROM project_group WHERE tenant_id=${T} AND (id IN (${grp_csv}) OR code LIKE '%${TAG_NUM}%' OR name LIKE '%${GATE_TAG}%')"

    [[ -n "${T2_ID}" ]] && cleanup_tenant "${T2_ID}" "${T2_CODE}"

    # 双口径残留：按 id（本轮记录集合）与按 tag（code/name/title LIKE GATE_TAG 或 TAG_NUM）。
    local res_by_id res_by_tag
    local id_g id_p id_pr id_m id_r id_req id_pp id_pm
    id_g="$(pj_sql_num "SELECT COUNT(*) FROM project_group WHERE tenant_id=${T} AND id IN (${grp_csv})")"
    id_p="$(pj_sql_num "SELECT COUNT(*) FROM project WHERE tenant_id=${T} AND id IN (${proj_csv})")"
    id_pr="$(pj_sql_num "SELECT COUNT(*) FROM product WHERE tenant_id=${T} AND id IN (${prod_csv})")"
    id_m="$(pj_sql_num "SELECT COUNT(*) FROM module WHERE tenant_id=${T} AND id IN (${mod_csv})")"
    id_req="$(pj_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${T} AND id IN (${req_csv})")"
    id_pp="$(pj_sql_num "SELECT COUNT(*) FROM project_product WHERE project_id IN (${proj_csv}) OR product_id IN (${prod_csv})")"
    id_pm="$(pj_sql_num "SELECT COUNT(*) FROM project_member WHERE tenant_id=${T} AND project_id IN (${proj_csv})")"
    id_r="$(pj_sql_num "SELECT COUNT(*) FROM \`release\` WHERE tenant_id=${T} AND id IN (${rel_csv})")"
    res_by_id=$((id_g + id_p + id_pr + id_m + id_req + id_pp + id_pm + id_r))

    local tg_g tg_p tg_pr tg_m tg_r tg_pp tg_pm
    tg_g="$(pj_sql_num "SELECT COUNT(*) FROM project_group WHERE tenant_id=${T} AND (code LIKE '%${TAG_NUM}%' OR name LIKE '%${GATE_TAG}%')")"
    tg_p="$(pj_sql_num "SELECT COUNT(*) FROM project WHERE tenant_id=${T} AND code LIKE '%${TAG_NUM}%'")"
    tg_pr="$(pj_sql_num "SELECT COUNT(*) FROM product WHERE tenant_id=${T} AND code LIKE '%${TAG_NUM}%'")"
    tg_m="$(pj_sql_num "SELECT COUNT(*) FROM module WHERE tenant_id=${T} AND code LIKE '%${TAG_NUM}%'")"
    tg_r="$(pj_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${T} AND title LIKE '%${GATE_TAG}%'")"
    tg_pp="$(pj_sql_num "SELECT COUNT(*) FROM project_product pp JOIN project p ON p.id=pp.project_id WHERE p.tenant_id=${T} AND p.code LIKE '%${TAG_NUM}%'")"
    tg_pm="$(pj_sql_num "SELECT COUNT(*) FROM project_member pm JOIN project p ON p.id=pm.project_id WHERE p.tenant_id=${T} AND p.code LIKE '%${TAG_NUM}%'")"
    res_by_tag=$((tg_g + tg_p + tg_pr + tg_m + tg_r + tg_pp + tg_pm))

    local t2_res=0
    if [[ -n "${T2_ID}" ]]; then
        t2_res=$(( $(pj_sql_num "SELECT COUNT(*) FROM sys_tenant WHERE id=${T2_ID} OR code='${T2_CODE}'") \
            + $(pj_sql_num "SELECT COUNT(*) FROM sys_user WHERE tenant_id=${T2_ID}") ))
    fi
    PJ_RESIDUE=$((res_by_id + res_by_tag + t2_res))
    pj_info "残留按 id：组=${id_g} 项目=${id_p} 产品=${id_pr} 模块=${id_m} 需求=${id_req} 关系=${id_pp} 成员=${id_pm} 版本=${id_r} → ${res_by_id}"
    pj_info "残留按 tag：组=${tg_g} 项目=${tg_p} 产品=${tg_pr} 模块=${tg_m} 需求=${tg_r} 关系=${tg_pp} 成员=${tg_pm} t2=${t2_res} → $((res_by_tag + t2_res))"
    [[ "${PJ_RESIDUE}" == "0" ]] || pj_fatal "teardown 后仍有 ${PJ_RESIDUE} 行残留（见上方双口径计数）"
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
    if [[ "${PJ_RESIDUE}" == "0" ]]; then
        pj_ck S8-6 1 "双口径残留 0（按 id 与按 tag 均为 0）"
    else
        pj_ck S8-6 0 "残留=${PJ_RESIDUE}（按 id/tag 明细见 teardown 两行）" \
            "按 teardown 打印的表名补删；不要用 demo-reset 掩盖残余，也不要在断言里放宽成 >0 也 PASS"
    fi
}

# --------------------------------------------------------------------------- 主流程

build_fixtures

pj_section "S1 四级主数据 CRUD"
check_s1_1
check_s1_2
check_s1_3
check_s1_4
check_s1_5
check_s1_6

pj_section "S2 多对多与启用校验"
check_s2_1
check_s2_2
check_s2_3
check_s2_4

pj_section "S3 需求挂产品模块（四处同源）"
check_s3_1
check_s3_2
check_s3_3
check_s3_4
check_s3_5
check_s3_6

pj_section "S4 列表筛选与 SQL 真值"
check_s4_1
check_s4_2
check_s4_3

pj_section "S5 项目级隔离"
check_s5_1
check_s5_2
check_s5_3
check_s5_4
check_s5_5

pj_section "S6 /projects/mine 与成员变更"
check_s6_1
check_s6_2
check_s6_3

pj_section "S7 厂商隔离与跨租户"
check_s7_1
check_s7_2
check_s7_3

pj_section "S8 演示口径、负向自检与收尾"
check_s8_1
check_s8_2
check_s8_3
check_s8_4
check_s8_5
check_s8_6

pj_summary
exit $?

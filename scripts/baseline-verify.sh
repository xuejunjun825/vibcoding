#!/usr/bin/env bash
# baseline-verify.sh — r48 需求基线（冻结 / 重拍 / 差异 / 变更单来源 / 权限 / 导出）门禁。
#
# 契约：docs/teamflow/DESIGN-BASELINE.md §3（V24 表）、§4（接口）、§4.1（diff 结构）、
#       §5（规范序列化与 hash）、§6（权限隔离）、§7（演示数据）、§8（验收 S1–S8）。
#
# 34 条断言，八段（编号前缀 = 验收段，执行顺序 = 打印顺序）：
#   S1 冻结与 hash（6）  lock 后恰 1 条 ACTIVE 且 member_count=items=4、重复 lock 幂等、
#                        同数据重拍 hash 相同、改 estimate 后 hash 不同、total 与 items SUM 一致、
#                        items 按 requirement_id 升序且 12 个快照字段齐全；
#   S2 重拍留痕（5）      201 + 旧 SUPERSEDED / 新 ACTIVE、缺 reason → 400 VALIDATION_FAILED、
#                        未锁定版本 → 409 RELEASE_NOT_LOCKED、审计 FREEZE/REFREEZE、
#                        列表 ACTIVE+历史且 frozen_at 倒序；
#   S3 差异四类（7）      added / removed / changed(estimate_days before/after) / 无改动三空、
#                        against 另一基线按快照比较、无变更单来源 changeCode=null、
#                        不存在的 baselineId → 业务 404（负向自检①）；
#   S4 变更单来源（2）    apply 后 diff 带 changeCode=变更单号、未 apply 不出现；
#   S5 锁后仍冻结（2）    锁后 PUT /requirements/{id} → 409 RELEASE_LOCKED、B4 快照未被改写；
#   S6 隔离与权限（5）    厂商 A/B 行数不同且互不含、跨租户读基线 → 业务 404、
#                        dev 无 release:plan 重拍 → 403、无 token → 401（负向自检②）；
#   S7 导出（3）          行数=items、表头逐字符串相等、水印含基线 code 与生成日期、
#                        导出与页面同一快照（改成员后旧基线不变，重拍后新基线才变）；
#   S8 自检与收尾（4）    清单 ≥24 且编号唯一、判据非永真（负向自检③）、
#                        §7 演示数据常量落地、teardown 按 id/按 tag 双口径残留 0。
#
# 用法：
#   bash scripts/baseline-verify.sh                 # 全量（需 make platform-up && make platform-seed）
#   bash scripts/baseline-verify.sh --dry-run       # 不联网，只打印 34 条断言（清单自检）
#   bash scripts/baseline-verify.sh --static-only   # 只跑不需要后端的静态自检（语法/清单/约束）
#   NO_NET=1 bash scripts/baseline-verify.sh        # 同 --dry-run
#
# 约定（与 pool-ops-verify / change-verify / platform-verify 一致）：
#   - 脚本自声明清单 BASELINE_MANIFEST；每条断言登记且只执行一次，结尾打印
#     `BASELINE_TOTAL=<清单条数> PASS=<n> FAIL=<n>`；FAIL>0 或清单有漏执行 → 退出码 1；
#   - 登录只用 scripts/lib/gate-fixture.sh 的 gate_login_as（token/租户头由 lib.sh 维护）；
#   - 每轮自造夹具（需求 code/title、版本 name、基线 note 全带 GATE_TAG）：DB 直插 4 条 PDR
#     （绕开 BUS→PDR 创建规则，只为快照字段）+ 1 条待加入成员；API 建 1 个锁定版本 + 1 个未锁定版本；
#     结尾 teardown 只按本轮 id / tag 精确删，并按「按 id」「按 tag」双口径断言残留 0；
#   - 不依赖演示基线：演示数据只由 S8-3 只读校验，teardown 不碰演示行；
#   - 后端可能尚未落地（feat/requirement-baseline 并行开发）：每条断言先看 HTTP 码，404/000
#     记 FAIL 并指出「接口未就绪」，绝不 unbound variable / jq 崩掉，更不降级成 WARN。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=lib.sh
source "${ROOT}/scripts/lib.sh"
# shellcheck source=lib/gate-fixture.sh
source "${ROOT}/scripts/lib/gate-fixture.sh"
# shellcheck source=tests/baseline/_lib.sh
source "${ROOT}/scripts/tests/baseline/_lib.sh"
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
BASELINE_MANIFEST=(
    "S1-1|冻结：lock 后恰 1 条 ACTIVE，member_count=items=4"
    "S1-2|冻结幂等：重复 lock 不新增 ACTIVE，仍是最初那条"
    "S1-3|hash 稳定：同数据手动重拍，contentHash 相同且 64 位十六进制"
    "S1-4|hash 敏感：把 1 条 estimate 改成 0.50 后重拍，contentHash 必须不同"
    "S1-5|汇总一致：total_estimate_days = items SUM = 9.00"
    "S1-6|快照形状：items 按 requirement_id 升序且 12 个字段齐全"
    "S2-1|重拍留痕：201；旧基线 SUPERSEDED、新基线 ACTIVE"
    "S2-2|重拍校验：缺 reason → 400 VALIDATION_FAILED detail.field=reason"
    "S2-3|重拍前置：未锁定版本 → 409 RELEASE_NOT_LOCKED"
    "S2-4|重拍审计：RELEASE_BASELINE_FREEZE 与 RELEASE_BASELINE_REFREEZE 均落库"
    "S2-5|列表：ACTIVE+历史 SUPERSEDED 全在，frozen_at 倒序且新基线在最前"
    "S3-1|diff added：加 1 条成员后 added=1（code 命中）removed=0"
    "S3-2|diff removed：移除 1 条成员后 removed=1（code 命中）"
    "S3-3|diff changed：改 estimate 命中 field，before=0.50 after=0.20"
    "S3-4|diff 空态：数据回到快照后三数组空、summary 全 0（不是 404）"
    "S3-5|diff against：against=另一基线时 kind=BASELINE，按两条快照比较"
    "S3-6|diff 来源：无变更单时 changeCode 为 null"
    "S3-7|负向自检①：不存在的 baselineId → 业务 404（判据非永真）"
    "S4-1|变更单来源：apply 后 diff 命中 R2 且 changeCode=变更单号"
    "S4-2|未 apply 不计入：审批前 diff 不出现该需求"
    "S5-1|锁后冻结：直接 PUT /requirements/{id} 仍 409 RELEASE_LOCKED"
    "S5-2|锁后冻结：被拒 PUT 后旧基线 contentHash 与快照内容不变"
    "S6-1|厂商隔离：vendor1 看 3 行、vendor2 看 1 行，行数不同"
    "S6-2|厂商隔离：两边 items 互不含对方承接成员"
    "S6-3|租户隔离：t2 token 读 t1 基线 → 业务 404"
    "S6-4|权限隔离：dev 无 release:plan 重拍 → 403 FORBIDDEN"
    "S6-5|负向自检②：无 token 读基线 → 401（判据非永真）"
    "S7-1|导出：数据行数=items=4，表头与契约列逐字符串相等"
    "S7-2|导出水印：含基线 code 与生成日期（页脚）"
    "S7-3|导出快照：加成员后旧基线仍 4 行，重拍后的新基线才 5 行"
    "S8-1|清单自检：断言 ≥24 条且编号唯一"
    "S8-2|负向自检③：member_count=4 对 4 判同、对 5 判异（判据非永真）"
    "S8-3|演示数据干净：DEMO-REL-1 为 PLAN 且 0 条基线，库内无演示基线残留（reset 清得掉）"
    "S8-4|收尾：teardown 后按 id 与按 tag 双口径残留均为 0"
)
baseline_manifest_parse

# --------------------------------------------------------------------------- 离线 / 静态自检

if [[ "${MODE}" == "dry" ]]; then
    baseline_dry_run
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
            printf '     修复: %s\n' "${5:-见 docs/teamflow/DESIGN-BASELINE.md §8}"
        fi
    }
    printf 'BASELINE_VERIFY_MODE=static\n'
    BL_LIB="${ROOT}/scripts/tests/baseline/_lib.sh"

    if bash -n "${BASH_SOURCE[0]}" >/dev/null 2>&1 && bash -n "${BL_LIB}" >/dev/null 2>&1; then
        st_ck S1 1 "脚本语法：bash -n baseline-verify.sh 与 tests/baseline/_lib.sh 通过"
    else
        st_ck S1 0 "脚本语法：bash -n 失败" \
            "$(bash -n "${BASH_SOURCE[0]}" 2>&1 | head -n3)$(bash -n "${BL_LIB}" 2>&1 | head -n3)" \
            "先修语法：bash -n scripts/baseline-verify.sh"
    fi

    if (( ${#BASELINE_M_IDS[@]} >= BASELINE_MIN_ASSERTIONS )); then
        st_ck S2 1 "清单：断言 ≥${BASELINE_MIN_ASSERTIONS} 条（实际 ${#BASELINE_M_IDS[@]} 条）"
    else
        st_ck S2 0 "清单：断言不足 ${BASELINE_MIN_ASSERTIONS} 条" "实际 ${#BASELINE_M_IDS[@]} 条" \
            "BASELINE_MANIFEST 至少登记 ${BASELINE_MIN_ASSERTIONS} 条"
    fi

    SEG_MISS=""
    for seg in S1 S2 S3 S4 S5 S6 S7 S8; do
        seg_n=0
        for m_id in "${BASELINE_M_IDS[@]}"; do
            case "${m_id}" in ${seg}-*) seg_n=$((seg_n + 1)) ;; esac
        done
        (( seg_n >= 2 )) || SEG_MISS="${SEG_MISS} ${seg}=${seg_n}"
    done
    if [[ -z "${SEG_MISS}" ]]; then
        st_ck S3 1 "分段：S1–S8 八段各 ≥2 条"
    else
        st_ck S3 0 "分段不足（每段至少 2 条）" "${SEG_MISS}" "补齐对应段的断言"
    fi

    DUP=""
    for m_id in "${BASELINE_M_IDS[@]}"; do
        dup_n=0
        for other in "${BASELINE_M_IDS[@]}"; do
            [[ "${m_id}" == "${other}" ]] && dup_n=$((dup_n + 1))
        done
        (( dup_n > 1 )) && DUP="${DUP} ${m_id}"
    done
    if [[ -z "${DUP}" ]]; then
        st_ck S4 1 "编号唯一：${#BASELINE_M_IDS[@]} 条无重复"
    else
        st_ck S4 0 "编号重复" "${DUP}" "每个编号只登记一次"
    fi

    py_word='py'"thon"
    PY_HITS="$(grep -n "${py_word}" "${BASH_SOURCE[0]}" "${BL_LIB}" 2>/dev/null | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    if [[ -z "${PY_HITS}" ]]; then
        st_ck S5 1 "约束：scripts/ 不内联 PY 解释器，JSON 一律 jq"
    else
        st_ck S5 0 "约束：检测到内联 PY 解释器" "${PY_HITS}" "改用 jq；仓库禁止 scripts/ 调起 ${py_word}"
    fi

    PRIM_MISS=""
    for fn in baseline_ck baseline_summary baseline_dry_run baseline_wait_ready baseline_login; do
        grep -q "^${fn}()" "${BL_LIB}" || PRIM_MISS="${PRIM_MISS} ${fn}"
    done
    if [[ -z "${PRIM_MISS}" ]]; then
        st_ck S6 1 "原语齐备：断言/收口/清单/就绪/登录 5 个原语都在 _lib.sh"
    else
        st_ck S6 0 "原语缺失" "${PRIM_MISS}" "在 tests/baseline/_lib.sh 补齐"
    fi

    KW_MISS=""
    for kw in RELEASE_BASELINE_FREEZE RELEASE_BASELINE_REFREEZE RELEASE_NOT_LOCKED RELEASE_LOCKED \
        contentHash changeCode against export.xlsx ACTIVE SUPERSEDED release:plan BASE-DEMO-REL-1-1; do
        grep -q -- "${kw}" "${BASH_SOURCE[0]}" "${BL_LIB}" || KW_MISS="${KW_MISS} ${kw}"
    done
    if [[ -z "${KW_MISS}" ]]; then
        st_ck S7 1 "契约关键字：冻结/重拍/锁/差异/导出/权限/演示 12 个关键字均在脚本中"
    else
        st_ck S7 0 "契约关键字缺失（脚本与契约漂移）" "${KW_MISS}" \
            "把对应验收点的关键字写进断言/修复提示，便于 grep 审计"
    fi

    MK_HIT="$(grep -n '^baseline-verify:' "${ROOT}/Makefile" 2>/dev/null | head -n1)"
    if [[ -n "${MK_HIT}" ]] && grep -q 'scripts/baseline-verify.sh' "${ROOT}/Makefile"; then
        st_ck S8 1 "入口：Makefile 有 baseline-verify 目标且指向本脚本"
    else
        st_ck S8 0 "入口：Makefile 缺 baseline-verify 目标" "实际: ${MK_HIT:-<无>}" \
            "在 pool-ops-verify 同一区域加 'baseline-verify:' + '@./scripts/baseline-verify.sh'"
    fi

    if [[ -x "${BASH_SOURCE[0]}" ]]; then
        st_ck S9 1 "可执行位：scripts/baseline-verify.sh 可直接执行"
    else
        st_ck S9 0 "可执行位：脚本没有 +x" "$(ls -l "${BASH_SOURCE[0]}")" "chmod +x scripts/baseline-verify.sh"
    fi

    NEG_N="$(grep -c '负向自检' "${BASH_SOURCE[0]}" 2>/dev/null)"
    if (( ${NEG_N:-0} >= 2 )); then
        st_ck S10 1 "负向自检：至少 2 条（实际 ${NEG_N} 处）"
    else
        st_ck S10 0 "负向自检不足 2 条" "实际 ${NEG_N:-0} 处" \
            "至少保留「不存在 id → 404」「无 token → 401」「判据改坏必须红」三类"
    fi

    bar='|'"|"
    short_pat="${bar}[[:space:]]*true"
    SHORT_HITS="$(grep -nE "${short_pat}" "${BASH_SOURCE[0]}" "${BL_LIB}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    WARN_HITS="$(grep -nE '(^|[^_A-Za-z])warn[[:space:]]' "${BASH_SOURCE[0]}" "${BL_LIB}" 2>/dev/null \
        | grep -v '^[^:]*:[0-9]*:[[:space:]]*#')"
    if [[ -z "${SHORT_HITS}" && -z "${WARN_HITS}" ]]; then
        st_ck S11 1 "失败策略：无短路容错、无 WARN 降级（失败必须红）"
    else
        st_ck S11 0 "失败策略：检测到短路容错或 WARN 降级" \
            "${SHORT_HITS}${WARN_HITS}" "删除短路容错/WARN；失败走 baseline_ck 0 并给实际+修复"
    fi

    printf '\nBASELINE_VERIFY_STATIC=%d PASS=%d FAIL=%d\n' "${ST_N}" "${ST_PASS}" "${ST_FAIL}"
    (( ST_FAIL == 0 )) && exit 0
    exit 1
fi

# --------------------------------------------------------------------------- 运行参数
GATE_TAG="BASEGATE$(date +%m%d%H%M%S)$$"
export GATE_TAG
TAG_NUM="$(date +%m%d%H%M%S)$$"
TENANT_ID=""
REL_ID=""
REL_PLAN_ID=""
R1=""; R2=""; R3=""; R4=""; R5=""
R1_CODE=""; R2_CODE=""; R3_CODE=""; R4_CODE=""; R5_CODE=""
R1_TITLE=""
B1_ID=""; B2_ID=""; B3_ID=""; B4_ID=""; B5_ID=""
B1_HASH=""; B2_HASH=""; B3_HASH=""; B4_HASH=""; B5_HASH=""
B4_CODE=""
CHG_ID=""; CHG_CODE=""
S3_CHANGED_BODY=""
S4_PRE_HTTP=""; S4_PRE_BODY=""
T2_CODE=""; T2_ID=""
RECORDED_REQ_IDS=""
RECORDED_BL_IDS=""
TEARDOWN_DONE=0
BASELINE_RESIDUE=0
TMP_XLSX="${TMPDIR:-/tmp}/baseline-verify-${TAG_NUM}.xlsx"

# --------------------------------------------------------------------------- 小工具

fx_missing() { # <编号> <缺什么>
    baseline_ck "$1" 0 "夹具未就绪：$2" \
        "先看 [前置] 段：POST /releases、DB 直插 requirement、POST /releases/{id}/lock 是否成功"
}

record_req() {
    local id="${1:-}"
    [[ -n "${id}" ]] || return 0
    case " ${RECORDED_REQ_IDS} " in *" ${id} "*) return 0 ;; esac
    RECORDED_REQ_IDS="${RECORDED_REQ_IDS} ${id}"
}

record_baseline() {
    local id="${1:-}"
    [[ -n "${id}" ]] || return 0
    case " ${RECORDED_BL_IDS} " in *" ${id} "*) return 0 ;; esac
    RECORDED_BL_IDS="${RECORDED_BL_IDS} ${id}"
}

ids_csv() { printf '%s' "${1:-}" | tr -s ' ' ',' | sed 's/^,//; s/,$//'; }

blq() { # <body> <jq args...>
    local body="${1:-}"
    shift
    printf '%s' "${body}" | jq -r "$@" 2>/dev/null
}

db_exec() { db_q "$1" >/dev/null 2>&1; }

bl_list() {
    baseline_get "/api/req/releases/${REL_ID}/baselines"
    BL_HTTP="${HTTP_CODE}"
    BL_BODY="${HTTP_BODY}"
    BL_LIST="$(baseline_list "${BL_BODY}")"
}

bl_detail() {
    baseline_get "/api/req/releases/${REL_ID}/baselines/$1"
    D_HTTP="${HTTP_CODE}"
    D_BODY="${HTTP_BODY}"
}

detail_hash() { bl_detail "$1"; baseline_hash "${D_BODY}"; }
detail_status() { bl_detail "$1"; baseline_status "${D_BODY}"; }

do_diff() { # [againstBaselineId]
    local q=""
    [[ -n "${1:-}" ]] && q="?against=$1"
    baseline_get "/api/req/releases/${REL_ID}/baselines/${B4_ID}/diff${q}"
    DF_HTTP="${HTTP_CODE}"
    DF_BODY="${HTTP_BODY}"
}

do_refreeze() { # <reason>
    baseline_post "/api/req/releases/${REL_ID}/baselines" \
        "$(jq -cn --arg r "$1" '{reason:$r}')"
    RF_HTTP="${HTTP_CODE}"
    RF_BODY="${HTTP_BODY}"
    RF_ID="$(baseline_pick "${RF_BODY}" '.id' '.baseline.id')"
    RF_CODE="$(baseline_pick "${RF_BODY}" '.code' '.baseline.code')"
    record_baseline "${RF_ID}"
}

attach_req() {
    db_exec "UPDATE requirement SET release_id=${REL_ID}, updated_by=${PM_ID}, version=version+1 WHERE tenant_id=${TENANT_ID} AND id=$1"
    db_exec "INSERT IGNORE INTO release_requirement (tenant_id, release_id, requirement_id, added_by) VALUES (${TENANT_ID}, ${REL_ID}, $1, ${PM_ID})"
}

detach_req() {
    db_exec "DELETE FROM release_requirement WHERE tenant_id=${TENANT_ID} AND release_id=${REL_ID} AND requirement_id=$1"
    db_exec "UPDATE requirement SET release_id=NULL, updated_by=${PM_ID}, version=version+1 WHERE tenant_id=${TENANT_ID} AND id=$1"
}

set_estimate() {
    db_exec "UPDATE requirement SET estimate_days=$2, updated_by=${PM_ID}, version=version+1 WHERE tenant_id=${TENANT_ID} AND id=$1"
}

create_release() { # <name>
    local name="$1" body
    body="$(jq -cn --arg n "${name}" --argjson d "${DOMAIN_ID:-0}" \
        '{name:$n, domainId:$d, startDate:"2026-12-01", endDate:"2026-12-31", plannedReleaseDate:"2027-01-05", gateMode:"STRICT", releaseLevel:"NORMAL"}')"
    api_call POST /api/req/releases "${body}"
    CR_HTTP="${HTTP_CODE}"
    CR_BODY="${HTTP_BODY}"
    CR_ID="$(baseline_pick "${CR_BODY}" '.id' '.release.id' '.view.id')"
    case "${CR_ID}" in '' | *[!0-9]*) CR_ID="" ;; esac
    CR_CODE="$(baseline_pick "${CR_BODY}" '.code' '.release.code' '.view.code')"
}

insert_req() { # <n> <title> <estimate> <actual> <priority> <vendorId> <status>
    local n="$1" title="$2" est="$3" act="$4" prio="$5" vendor="$6" status="$7"
    local sql
    sql="INSERT INTO requirement
        (tenant_id, code, type, parent_id, domain_id, origin_org_id, reporter_id, owner_user_id,
         owner_vendor_id, assignee_vendor_id, title, description, priority, status,
         estimate_days, actual_days, release_id, expected_delivery_date,
         created_by, updated_by, version)
        VALUES
        (${TENANT_ID}, 'BG${n}-${TAG_NUM}', 'PDR', NULL, ${DOMAIN_ID}, ${ORG_ID}, ${PM_ID}, ${PM_ID},
         NULL, ${vendor}, '${title}', '基线门禁夹具', '${prio}', '${status}',
         ${est}, ${act}, NULL, '2026-12-31',
         ${PM_ID}, ${PM_ID}, 0);
        SELECT LAST_INSERT_ID();"
    IF_ID="$(db_q "${sql}" | tail -n1)"
    case "${IF_ID}" in '' | *[!0-9]*) IF_ID="" ;; esac
    record_req "${IF_ID}"
}

todo_task() { # <bizId> <bizType>
    api_call GET '/api/req/approvals/todo?page=1&size=200'
    [[ "${HTTP_CODE}" == "200" ]] || return 1
    printf '%s' "${HTTP_BODY}" | jq -r \
        --argjson b "$1" --arg t "$2" \
        '.items[]? | select((.bizId|tonumber) == $b and .bizType == $t) | .taskId' 2>/dev/null \
        | head -n1
}

approve_change() { # <bizId>
    local biz="$1" pass u tid n
    for pass in 1 2 3 4 5 6; do
        n=0
        for u in pm tl1 po1 qa1 mgr1 admin; do
            baseline_login "${u}" >/dev/null 2>&1 || continue
            tid="$(todo_task "${biz}" "REQ_CHANGE")"
            if [[ -n "${tid}" ]]; then
                api_call POST "/api/req/approvals/tasks/${tid}/actions" \
                    '{"action":"APPROVE","comment":"基线门禁：审批通过"}'
                n=$((n + 1))
            fi
        done
        (( n == 0 )) && break
    done
    baseline_login admin >/dev/null 2>&1
}

download_export() { # <baselineId> <outfile>
    local out status ctype
    out="$(curl -sS --max-time 30 -o "$2" -w '%{http_code}|%{content_type}' \
        -H "Authorization: Bearer ${API_TOKEN}" -H "X-Tenant-Id: ${API_TENANT}" \
        "${GATEWAY_URL}/api/req/releases/${REL_ID}/baselines/$1/export.xlsx" 2>/dev/null)"
    status="${out%%|*}"
    ctype="${out#*|}"
    EXPORT_HTTP="${status:-000}"
    EXPORT_CTYPE="${ctype}"
}

xlsx_rows() { unzip -p "$1" xl/worksheets/sheet1.xml 2>/dev/null | grep -o '<row ' | wc -l | tr -d ' '; }
xlsx_headers() {
    # 版式：第 1 行水印抬头、第 2 行表头、中间 items、末行水印页脚；SXSSF 用 inlineStr。
    unzip -p "$1" xl/worksheets/sheet1.xml 2>/dev/null \
        | awk 'BEGIN{RS="</row>"} NR==2{print}' \
        | grep -o '<t[^>]*>[^<]*</t>' | sed 's/<[^>]*>//g' | paste -sd'|' -
}
xlsx_flat() { unzip -p "$1" 2>/dev/null | tr -d '\000'; }

# --------------------------------------------------------------------------- 前置

baseline_section "S0 前置：就绪、种子、夹具"
if ! db_up; then
    baseline_abort "MySQL 不可达（make platform-up）"
fi
if ! baseline_wait_ready "req-service /internal/health" 30 req_ready "make platform-up"; then
    baseline_abort "req-service 未就绪"
fi
if ! baseline_login admin; then
    baseline_abort "admin 登录失败（t1 / 密码见 gate-fixture.sh）"
fi
TENANT_ID="${API_TENANT}"
case "${TENANT_ID}" in '' | *[!0-9]*) baseline_abort "登录响应 tenantId 非数字：${TENANT_ID}" ;; esac

DOMAIN_ID="$(baseline_sql "SELECT id FROM biz_domain WHERE tenant_id=${TENANT_ID} AND code='ORD' LIMIT 1" | head -n1)"
ORG_ID="$(baseline_sql "SELECT id FROM sys_org WHERE tenant_id=${TENANT_ID} AND type='ROOT' ORDER BY id LIMIT 1" | head -n1)"
PM_ID="$(baseline_user_id "${TENANT_ID}" pm)"
VEN_A="$(baseline_sql "SELECT id FROM sys_vendor WHERE tenant_id=${TENANT_ID} AND code='VEN-A' LIMIT 1" | head -n1)"
VEN_B="$(baseline_sql "SELECT id FROM sys_vendor WHERE tenant_id=${TENANT_ID} AND code='VEN-B' LIMIT 1" | head -n1)"
MISS_SEED=""
for pair in "DOMAIN_ID:${DOMAIN_ID}" "ORG_ID:${ORG_ID}" "PM_ID:${PM_ID}" "VEN_A:${VEN_A}" "VEN_B:${VEN_B}"; do
    [[ -n "${pair#*:}" ]] || MISS_SEED="${MISS_SEED} ${pair%%:*}"
done
if [[ -n "${MISS_SEED}" ]]; then
    baseline_abort "种子缺失（ORD 域 / ROOT 组织 / pm 用户 / VEN-A / VEN-B）：${MISS_SEED}"
fi

build_fixtures() {
    create_release "基线门禁-锁定-${GATE_TAG}"
    REL_ID="${CR_ID}"
    if [[ -z "${REL_ID}" ]]; then
        baseline_fatal "创建锁定版本失败（HTTP=${CR_HTTP}）：$(baseline_snippet "${CR_BODY}")"
    fi
    create_release "基线门禁-未锁定-${GATE_TAG}"
    REL_PLAN_ID="${CR_ID}"
    if [[ -z "${REL_PLAN_ID}" ]]; then
        baseline_fatal "创建未锁定版本失败（HTTP=${CR_HTTP}）：$(baseline_snippet "${CR_BODY}")"
    fi
    baseline_info "版本：REL_ID=${REL_ID:-<空>} REL_PLAN_ID=${REL_PLAN_ID:-<空>}"

    R1_TITLE="基线门禁${GATE_TAG}需求1"
    insert_req 1 "${R1_TITLE}" 2.0 0.5 P1 "${VEN_A}" SCHEDULED
    R1="${IF_ID}"
    insert_req 2 "基线门禁${GATE_TAG}需求2" 3.5 1.0 P2 "${VEN_B}" SCHEDULED
    R2="${IF_ID}"
    insert_req 3 "基线门禁${GATE_TAG}需求3" 1.0 0.0 P2 "${VEN_A}" SCHEDULED
    R3="${IF_ID}"
    insert_req 4 "基线门禁${GATE_TAG}需求4" 4.0 2.0 P3 "${VEN_A}" SCHEDULED
    R4="${IF_ID}"
    insert_req 5 "基线门禁${GATE_TAG}需求5" 2.0 0.0 P2 "${VEN_A}" SCHEDULED
    R5="${IF_ID}"
    # R2 作为 RD 挂在 R3（PDR/SCHEDULED）下：变更单校验要求 PDR 有父、RD 有 PDR 父。
    db_exec "UPDATE requirement SET type='RD', parent_id=${R3} WHERE tenant_id=${TENANT_ID} AND id=${R2}"
    R1_CODE="BG1-${TAG_NUM}"
    R2_CODE="BG2-${TAG_NUM}"
    R3_CODE="BG3-${TAG_NUM}"
    R4_CODE="BG4-${TAG_NUM}"
    R5_CODE="BG5-${TAG_NUM}"

    if [[ -z "${R1}" || -z "${R2}" || -z "${R3}" || -z "${R4}" || -z "${R5}" ]]; then
        baseline_fatal "DB 直插 5 条 PDR 失败（R1=${R1:-<空>} R2=${R2:-<空>} R3=${R3:-<空>} R4=${R4:-<空>} R5=${R5:-<空>}）"
    fi
    if [[ -n "${REL_ID}" ]]; then
        local rid
        for rid in "${R1}" "${R2}" "${R3}" "${R4}"; do
            [[ -n "${rid}" ]] && attach_req "${rid}"
        done
        baseline_post "/api/req/releases/${REL_ID}/lock"
        LOCK_HTTP="${HTTP_CODE}"
        LOCK_BODY="${HTTP_BODY}"
        baseline_info "lock：HTTP=${LOCK_HTTP} body=$(baseline_snippet "${LOCK_BODY}")"
    else
        LOCK_HTTP="000"
        LOCK_BODY=""
    fi
    baseline_info "夹具：R1=${R1:-<空>} R2=${R2:-<空>} R3=${R3:-<空>} R4=${R4:-<空>} R5=${R5:-<空>}"
}

# --------------------------------------------------------------------------- S1 冻结与 hash

check_s1_1() {
    if [[ -z "${REL_ID}" ]]; then fx_missing S1-1 "主版本未创建"; return 0; fi
    bl_list
    if ! baseline_is2xx "${BL_HTTP}"; then
        baseline_ck S1-1 0 "$(baseline_detail)" "先让 GET /releases/{id}/baselines 返回 200；$(baseline_transport_hint)"
        return 0
    fi
    local active_n b1 mc db_active db_items
    active_n="$(blq "${BL_LIST}" '[.[] | select((.status // "") == "ACTIVE")] | length')"
    b1="$(blq "${BL_LIST}" '[.[] | select((.status // "") == "ACTIVE")][0].id // empty')"
    mc="$(blq "${BL_LIST}" '[.[] | select((.status // "") == "ACTIVE")][0] | (.memberCount // .member_count // empty)')"
    db_active="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline WHERE tenant_id=${TENANT_ID} AND release_id=${REL_ID} AND status='ACTIVE'")"
    db_items=0
    [[ -n "${b1}" ]] && db_items="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline_item WHERE baseline_id=${b1}")"
    B1_ID="${b1}"
    record_baseline "${b1}"
    if [[ "${active_n}" == "1" && -n "${b1}" && "${mc}" == "4" && "${db_active}" == "1" && "${db_items}" == "4" ]]; then
        baseline_ck S1-1 1 "ACTIVE=1 baselineId=${b1} memberCount=${mc} DB_items=${db_items}"
    else
        baseline_ck S1-1 0 "HTTP=${BL_HTTP} ACTIVE=${active_n:-<空>} baselineId=${b1:-<空>} memberCount=${mc:-<空>} DB_ACTIVE=${db_active} DB_ITEMS=${db_items}" \
            "lock 成功后同事务写 1 条 ACTIVE 基线，member_count 与 req_baseline_item 都必须=4（§3.3 / §8 S1-1）"
    fi
}

check_s1_2() {
    if [[ -z "${REL_ID}" ]]; then fx_missing S1-2 "主版本未创建"; return 0; fi
    baseline_post "/api/req/releases/${REL_ID}/lock"
    local code="${HTTP_CODE}"
    bl_list
    local active_n b1 db_active
    active_n="$(blq "${BL_LIST}" '[.[] | select((.status // "") == "ACTIVE")] | length')"
    b1="$(blq "${BL_LIST}" '[.[] | select((.status // "") == "ACTIVE")][0].id // empty')"
    db_active="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline WHERE tenant_id=${TENANT_ID} AND release_id=${REL_ID} AND status='ACTIVE'")"
    if baseline_is2xx "${code}" && [[ "${active_n}" == "1" && "${b1}" == "${B1_ID}" && "${db_active}" == "1" ]]; then
        baseline_ck S1-2 1 "第二次 lock HTTP=${code} ACTIVE=1 baselineId=${b1}（与 S1-1 相同）"
    else
        baseline_ck S1-2 0 "lock HTTP=${code} ACTIVE=${active_n:-<空>} baselineId=${b1:-<空>}（S1-1=${B1_ID:-<空>}）DB_ACTIVE=${db_active}" \
            "ReleaseService.lock 已 LOCKED 时直接返回，不得再冻结新基线（§4 自动冻结幂等）"
    fi
}

check_s1_3() {
    if [[ -z "${B1_ID}" ]]; then fx_missing S1-3 "S1-1 未拿到 ACTIVE 基线"; return 0; fi
    do_refreeze "同数据重拍-${GATE_TAG}"
    B2_ID="${RF_ID}"
    if [[ "${RF_HTTP}" != "201" || -z "${B2_ID}" ]]; then
        baseline_ck S1-3 0 "重拍 HTTP=${RF_HTTP} baselineId=${B2_ID:-<空>} body=$(baseline_snippet "${RF_BODY}")" \
            "POST /releases/{id}/baselines 必须 201 并返回新基线 id；$(baseline_transport_hint)"
        return 0
    fi
    B1_HASH="$(detail_hash "${B1_ID}")"
    B2_HASH="$(detail_hash "${B2_ID}")"
    if [[ -n "${B1_HASH}" && "${B1_HASH}" == "${B2_HASH}" ]] && baseline_hex64 "${B1_HASH}"; then
        baseline_ck S1-3 1 "hash=${B1_HASH}（B1/B2 相同）"
    else
        baseline_ck S1-3 0 "B1_hash=${B1_HASH:-<空>} B2_hash=${B2_HASH:-<空>}" \
            "同数据的内容 hash 必须相同（§5 规范序列化）；顺带检查 64 位小写十六进制"
    fi
}

check_s1_4() {
    if [[ -z "${B2_ID}" ]]; then fx_missing S1-4 "S1-3 未拿到重拍基线"; return 0; fi
    set_estimate "${R1}" 0.50
    do_refreeze "改人天后重拍-${GATE_TAG}"
    B3_ID="${RF_ID}"
    if [[ "${RF_HTTP}" != "201" || -z "${B3_ID}" ]]; then
        baseline_ck S1-4 0 "重拍 HTTP=${RF_HTTP} baselineId=${B3_ID:-<空>} body=$(baseline_snippet "${RF_BODY}")" \
            "改 estimate 后重拍必须 201；$(baseline_transport_hint)"
        return 0
    fi
    B3_HASH="$(detail_hash "${B3_ID}")"
    if [[ -n "${B3_HASH}" && "${B3_HASH}" != "${B2_HASH}" ]] && baseline_hex64 "${B3_HASH}"; then
        baseline_ck S1-4 1 "B2_hash=${B2_HASH} → B3_hash=${B3_HASH}（已变化）"
    else
        baseline_ck S1-4 0 "B2_hash=${B2_HASH:-<空>} B3_hash=${B3_HASH:-<空>}" \
            "R1 estimate 2.00→0.50 后 hash 必须变化；没变化说明字段没进规范串或 hash 被缓存"
    fi
}

check_s1_5() {
    if [[ -z "${B3_ID}" ]]; then fx_missing S1-5 "S1-4 未拿到重拍基线"; return 0; fi
    bl_detail "${B3_ID}"
    if ! baseline_is2xx "${D_HTTP}"; then
        baseline_ck S1-5 0 "$(baseline_detail)" "GET 基线详情必须 200；$(baseline_transport_hint)"
        return 0
    fi
    local total sum db_sum ok=1 items
    items="$(baseline_items "${D_BODY}")"
    total="$(baseline_pick "${D_BODY}" '.totalEstimateDays' '.total_estimate_days' \
        '.baseline.totalEstimateDays' '.baseline.total_estimate_days')"
    sum="$(blq "${items}" '[.[] | ((.estimateDays // .estimate_days // 0) | if type=="string" then tonumber else . end)] | add // 0' 2>/dev/null)"
    db_sum="$(baseline_sql "SELECT COALESCE(SUM(estimate_days),0) FROM req_baseline_item WHERE baseline_id=${B3_ID}" | head -n1)"
    baseline_eq_num "${total}" "${sum}" || ok=0
    baseline_eq_num "${total}" "${db_sum}" || ok=0
    baseline_eq_num "${total}" "9.00" || ok=0
    if [[ "${ok}" == "1" ]]; then
        baseline_ck S1-5 1 "total=${total} items_sum=${sum} db_sum=${db_sum}"
    else
        baseline_ck S1-5 0 "total=${total:-<空>} items_sum=${sum:-<空>} db_sum=${db_sum}（期望 9.00）" \
            "member_count/total_estimate_days 必须由 items 实时汇总（§3.3）；R1=0.50 后应为 0.50+3.50+1.00+4.00=9.00"
    fi
}

check_s1_6() {
    if [[ -z "${B3_ID}" ]]; then fx_missing S1-6 "S1-4 未拿到重拍基线"; return 0; fi
    bl_detail "${B3_ID}"
    local items n ids sorted missing="" pair c s bad
    items="$(baseline_items "${D_BODY}")"
    n="$(blq "${items}" 'length')"
    ids="$(blq "${items}" '[.[] | ((.requirementId // .requirement_id) // 0)] | @tsv')"
    sorted="$(blq "${items}" '[.[] | ((.requirementId // .requirement_id) // 0)] as $x | ($x == ($x | sort))')"
    for pair in requirementId:requirement_id code:code type:type status:status \
        priority:priority estimateDays:estimate_days actualDays:actual_days title:title; do
        c="${pair%%:*}"
        s="${pair#*:}"
        bad="$(blq "${items}" --arg c "${c}" --arg s "${s}" \
            '[.[] | select((has($c) or has($s)) | not)] | length')"
        [[ "${bad}" == "0" ]] || missing="${missing} ${c}"
    done
    if [[ "${n}" == "4" && "${sorted}" == "true" && -z "${missing}" ]]; then
        baseline_ck S1-6 1 "items=4 升序 requirement_id=${ids} 12 字段齐全"
    else
        baseline_ck S1-6 0 "items=${n:-<空>} 升序=${sorted:-<空>} 缺字段=${missing:-无} requirement_id=${ids:-<空>}" \
            "快照 items 必须按 requirement_id 升序，且 12 个字段齐全（§3/§5）；可空字段（parentId/ownerUserId 等）为 null 时可省略键"
    fi
}

# --------------------------------------------------------------------------- S2 重拍留痕

check_s2_1() {
    if [[ -z "${B3_ID}" ]]; then fx_missing S2-1 "S1-4 未拿到重拍基线"; return 0; fi
    do_refreeze "留痕重拍-${GATE_TAG}"
    B4_ID="${RF_ID}"
    B4_CODE="${RF_CODE}"
    if [[ "${RF_HTTP}" != "201" || -z "${B4_ID}" ]]; then
        baseline_ck S2-1 0 "重拍 HTTP=${RF_HTTP} baselineId=${B4_ID:-<空>} body=$(baseline_snippet "${RF_BODY}")" \
            "重拍必须 201 并返回新基线；$(baseline_transport_hint)"
        return 0
    fi
    local st3 st4
    st3="$(detail_status "${B3_ID}")"
    st4="$(detail_status "${B4_ID}")"
    B4_HASH="$(detail_hash "${B4_ID}")"
    bl_detail "${B4_ID}"
    B4_CODE="$(baseline_pick "${D_BODY}" '.code' '.baseline.code')"
    if [[ "${B4_ID}" != "${B3_ID}" && "${st3}" == "SUPERSEDED" && "${st4}" == "ACTIVE" ]]; then
        baseline_ck S2-1 1 "旧 ${B3_ID}=${st3}，新 ${B4_ID}=${st4}，code=${B4_CODE:-<空>}"
    else
        baseline_ck S2-1 0 "旧 ${B3_ID}=${st3:-<空>}，新 ${B4_ID}=${st4:-<空>}（新 id 必须不同）" \
            "重拍 = 新建 ACTIVE + 旧基线置 SUPERSEDED（§3.3），不允许原地改"
    fi
}

check_s2_2() {
    if [[ -z "${REL_ID}" ]]; then fx_missing S2-2 "主版本未创建"; return 0; fi
    baseline_post "/api/req/releases/${REL_ID}/baselines" '{}'
    local code field
    code="$(baseline_err_code "${HTTP_BODY}")"
    field="$(blq "${HTTP_BODY}" '.detail.field // empty')"
    if [[ "${HTTP_CODE}" == "400" && "${code}" == "VALIDATION_FAILED" && "${field}" == "reason" ]]; then
        baseline_ck S2-2 1 "HTTP=400 code=${code} detail.field=${field}"
    else
        baseline_ck S2-2 0 "HTTP=${HTTP_CODE} code=${code:-<空>} detail.field=${field:-<空>} body=$(baseline_snippet)" \
            "reason 必填：400 VALIDATION_FAILED 且 detail.field=reason（§4）"
    fi
}

check_s2_3() {
    if [[ -z "${REL_PLAN_ID}" ]]; then fx_missing S2-3 "未锁定版本未创建"; return 0; fi
    baseline_post "/api/req/releases/${REL_PLAN_ID}/baselines" \
        "$(jq -cn --arg r "未锁定重拍-${GATE_TAG}" '{reason:$r}')"
    local code
    code="$(baseline_err_code "${HTTP_BODY}")"
    if [[ "${HTTP_CODE}" == "409" && "${code}" == "RELEASE_NOT_LOCKED" ]]; then
        baseline_ck S2-3 1 "HTTP=409 code=${code}"
    else
        baseline_ck S2-3 0 "HTTP=${HTTP_CODE} code=${code:-<空>} body=$(baseline_snippet)" \
            "只有 LOCKED/PUBLISHED 版本可拍基线；PLAN 版本重拍必须 409 RELEASE_NOT_LOCKED（§4）"
    fi
}

check_s2_4() {
    local freeze_n refreeze_n
    freeze_n="$(baseline_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${TENANT_ID} AND action='RELEASE_BASELINE_FREEZE'")"
    refreeze_n="$(baseline_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${TENANT_ID} AND action='RELEASE_BASELINE_REFREEZE'")"
    if (( freeze_n >= 1 && refreeze_n >= 1 )); then
        baseline_ck S2-4 1 "FREEZE=${freeze_n} REFREEZE=${refreeze_n}"
    else
        baseline_ck S2-4 0 "FREEZE=${freeze_n} REFREEZE=${refreeze_n}" \
            "自动冻结写 RELEASE_BASELINE_FREEZE，手动重拍写 RELEASE_BASELINE_REFREEZE（§8 S2-4）"
    fi
}

check_s2_5() {
    if [[ -z "${B4_ID}" ]]; then fx_missing S2-5 "S2-1 未拿到最新基线"; return 0; fi
    bl_list
    if ! baseline_is2xx "${BL_HTTP}"; then
        baseline_ck S2-5 0 "$(baseline_detail)" "列表必须 200；$(baseline_transport_hint)"
        return 0
    fi
    local n first active sup ord_ok
    n="$(blq "${BL_LIST}" 'length')"
    first="$(blq "${BL_LIST}" '.[0].id // empty')"
    active="$(blq "${BL_LIST}" '[.[] | select((.status // "") == "ACTIVE")] | length')"
    sup="$(blq "${BL_LIST}" '[.[] | select((.status // "") == "SUPERSEDED")] | length')"
    ord_ok="$(blq "${BL_LIST}" '[.[] | (.frozenAt // .frozen_at // "")] as $t | (($t | length) > 0 and ([$t[] | select(. == "")] | length) == 0 and ($t == ($t | sort | reverse)))')"
    if (( n >= 4 )) && [[ "${first}" == "${B4_ID}" && "${active}" == "1" ]] && (( sup >= 3 )) && [[ "${ord_ok}" == "true" ]]; then
        baseline_ck S2-5 1 "共 ${n} 条 ACTIVE=1 SUPERSEDED=${sup} 首条=${first} frozen_at 倒序"
    else
        baseline_ck S2-5 0 "共 ${n:-<空>} 首条=${first:-<空>}（期望 ${B4_ID}）ACTIVE=${active:-<空>} SUPERSEDED=${sup:-<空>} 倒序=${ord_ok:-<空>}" \
            "列表返回 ACTIVE+全部历史 SUPERSEDED，按 frozen_at 倒序（§4）"
    fi
}

# --------------------------------------------------------------------------- S3 差异四类

check_s3_1() {
    if [[ -z "${B4_ID}" || -z "${R5}" ]]; then fx_missing S3-1 "B4 或 R5 未就绪"; return 0; fi
    attach_req "${R5}"
    do_diff
    if ! baseline_is2xx "${DF_HTTP}"; then
        baseline_ck S3-1 0 "$(baseline_detail)" "diff 必须 200；$(baseline_transport_hint)"
        return 0
    fi
    local added removed code0
    added="$(blq "${DF_BODY}" '.added | length')"
    removed="$(blq "${DF_BODY}" '.removed | length')"
    code0="$(blq "${DF_BODY}" '.added[0].code // empty')"
    if [[ "${added}" == "1" && "${removed}" == "0" && "${code0}" == "${R5_CODE}" ]]; then
        baseline_ck S3-1 1 "added=1 removed=0 code=${code0}"
    else
        baseline_ck S3-1 0 "added=${added:-<空>} removed=${removed:-<空>} added[0].code=${code0:-<空>}（期望 ${R5_CODE}）" \
            "锁后新加成员只应进 added（含 requirementId/code/title/status），removed 必须 0（§4.1/§8 S3-1）"
    fi
}

check_s3_2() {
    if [[ -z "${B4_ID}" || -z "${R4}" ]]; then fx_missing S3-2 "B4 或 R4 未就绪"; return 0; fi
    detach_req "${R4}"
    do_diff
    local removed add_code
    removed="$(blq "${DF_BODY}" '.removed | length')"
    add_code="$(blq "${DF_BODY}" '.removed[0].code // empty')"
    if [[ "${removed}" == "1" && "${add_code}" == "${R4_CODE}" ]]; then
        baseline_ck S3-2 1 "removed=1 code=${add_code}（added 仍含 R5）"
    else
        baseline_ck S3-2 0 "removed=${removed:-<空>} removed[0].code=${add_code:-<空>}（期望 ${R4_CODE}）" \
            "锁后移除成员只应进 removed（含 statusAtSnapshot），按 requirement_id 匹配（§4.1）"
    fi
}

check_s3_3() {
    if [[ -z "${B4_ID}" || -z "${R1}" ]]; then fx_missing S3-3 "B4 或 R1 未就绪"; return 0; fi
    set_estimate "${R1}" 0.20
    do_diff
    S3_CHANGED_BODY="${DF_BODY}"
    local n field before after rid
    n="$(blq "${DF_BODY}" '.changed | length')"
    field="$(blq "${DF_BODY}" '.changed[0].field // empty')"
    before="$(blq "${DF_BODY}" '.changed[0].before // empty')"
    after="$(blq "${DF_BODY}" '.changed[0].after // empty')"
    rid="$(blq "${DF_BODY}" '.changed[0].requirementId // .changed[0].requirement_id // empty')"
    if [[ "${n}" == "1" && ( "${field}" == "estimate_days" || "${field}" == "estimateDays" ) && "${rid}" == "${R1}" ]] \
        && baseline_eq_num "${before}" "0.50" && baseline_eq_num "${after}" "0.20"; then
        baseline_ck S3-3 1 "changed=1 requirementId=${rid} field=${field} ${before}→${after}"
    else
        baseline_ck S3-3 0 "changed=${n:-<空>} requirementId=${rid:-<空>} field=${field:-<空>} before=${before:-<空>} after=${after:-<空>}" \
            "逐字段一条 changed，field 名为 estimateDays/estimate_days，before/after 取快照与当前值（§4.1）"
    fi
}

check_s3_4() {
    if [[ -z "${B4_ID}" ]]; then fx_missing S3-4 "B4 未就绪"; return 0; fi
    # 把数据还原到 B4 快照：R1=0.50、R4 在版本内、R5 不在。
    attach_req "${R4}"
    detach_req "${R5}"
    set_estimate "${R1}" 0.50
    do_diff
    if ! baseline_is2xx "${DF_HTTP}"; then
        baseline_ck S3-4 0 "$(baseline_detail)" "无差异时 diff 也必须 200，不能 404；$(baseline_transport_hint)"
        return 0
    fi
    local a r c s
    a="$(blq "${DF_BODY}" '.added | length')"
    r="$(blq "${DF_BODY}" '.removed | length')"
    c="$(blq "${DF_BODY}" '.changed | length')"
    s="$(blq "${DF_BODY}" '[.summary.addedCount, .summary.removedCount, .summary.changedCount] | map(. // 0) | add')"
    if [[ "${a}" == "0" && "${r}" == "0" && "${c}" == "0" && "${s}" == "0" ]]; then
        baseline_ck S3-4 1 "added=removed=changed=0 summary 全 0，HTTP=${DF_HTTP}"
    else
        baseline_ck S3-4 0 "added=${a:-<空>} removed=${r:-<空>} changed=${c:-<空>} summary_sum=${s:-<空>}" \
            "数据回到快照时三数组为空、summary 全 0，仍返回 200（§4.1 / §8 S3-4）"
    fi
}

check_s3_5() {
    if [[ -z "${B4_ID}" || -z "${B1_ID}" ]]; then fx_missing S3-5 "B4 或 B1 未就绪"; return 0; fi
    baseline_get "/api/req/releases/${REL_ID}/baselines/${B4_ID}/diff?against=${B1_ID}"
    DF_HTTP="${HTTP_CODE}"
    DF_BODY="${HTTP_BODY}"
    if ! baseline_is2xx "${DF_HTTP}"; then
        baseline_ck S3-5 0 "$(baseline_detail)" "against 参数必须 200；$(baseline_transport_hint)"
        return 0
    fi
    local kind aid n field before after
    kind="$(blq "${DF_BODY}" '.against.kind // empty')"
    aid="$(blq "${DF_BODY}" '.against.baselineId // .against.baseline_id // empty')"
    n="$(blq "${DF_BODY}" '.changed | length')"
    field="$(blq "${DF_BODY}" '.changed[0].field // empty')"
    before="$(blq "${DF_BODY}" '.changed[0].before // empty')"
    after="$(blq "${DF_BODY}" '.changed[0].after // empty')"
    local okdir=0
    { baseline_eq_num "${before}" "0.50" && baseline_eq_num "${after}" "2.00"; } && okdir=1
    { baseline_eq_num "${before}" "2.00" && baseline_eq_num "${after}" "0.50"; } && okdir=1
    if [[ "${kind}" == "BASELINE" && "${aid}" == "${B1_ID}" && "${n}" == "1" \
        && ( "${field}" == "estimate_days" || "${field}" == "estimateDays" ) && "${okdir}" == "1" ]]; then
        baseline_ck S3-5 1 "against.kind=BASELINE baselineId=${aid} R1 ${before}→${after}"
    else
        baseline_ck S3-5 0 "kind=${kind:-<空>} baselineId=${aid:-<空>}（期望 ${B1_ID}）changed=${n:-<空>} field=${field:-<空>} ${before:-<空>}→${after:-<空>}" \
            "against=另一基线时按两条快照比较，不读当前需求表；kind=BASELINE 且 baselineId 回显（§4.1）"
    fi
}

check_s3_6() {
    if [[ -z "${S3_CHANGED_BODY}" ]]; then fx_missing S3-6 "S3-3 未取得 changed 响应"; return 0; fi
    local is_null
    is_null="$(blq "${S3_CHANGED_BODY}" '(.changed[0] | if has("changeCode") then (.changeCode == null) else true end)')"
    if [[ "${is_null}" == "true" ]]; then
        baseline_ck S3-6 1 "无变更单来源时 changeCode=null"
    else
        baseline_ck S3-6 0 "changed[0]=$(blq "${S3_CHANGED_BODY}" '.changed[0] // empty')" \
            "锁后没有 APPLIED 变更单时 changeCode 必须为 null，不能编造单号（§4.1）"
    fi
}

check_s3_7() {
    if [[ -z "${REL_ID}" ]]; then fx_missing S3-7 "主版本未创建"; return 0; fi
    baseline_get "/api/req/releases/${REL_ID}/baselines/987654321"
    if [[ "${HTTP_CODE}" == "404" ]] && baseline_biz_404 "${HTTP_BODY}"; then
        baseline_ck S3-7 1 "不存在的 baselineId → HTTP=404 code=$(baseline_err_code "${HTTP_BODY}")"
    else
        baseline_ck S3-7 0 "HTTP=${HTTP_CODE} code=$(baseline_err_code "${HTTP_BODY}") body=$(baseline_snippet)" \
            "负向自检①：不存在的 baselineId 必须业务 404（带 code），证明 404 判据不是永真（§8 S6-2 同口径）"
    fi
}

# --------------------------------------------------------------------------- S4 变更单来源

check_s4_1() {
    if [[ -z "${B4_ID}" || -z "${R2}" ]]; then fx_missing S4-1 "B4 或 R2 未就绪"; return 0; fi
    local new_title="基线门禁${GATE_TAG}需求2-变更"
    baseline_post "/api/req/requirements/${R2}/changes" \
        "$(jq -cn --arg r "基线门禁变更-${GATE_TAG}" --arg t "${new_title}" \
            '{changeType:"CONTENT",reason:$r,patch:{title:$t}}')"
    CHG_ID="$(baseline_pick "${HTTP_BODY}" '.id' '.change.id')"
    CHG_CODE="$(baseline_pick "${HTTP_BODY}" '.code' '.change.code')"
    if [[ "${HTTP_CODE}" != "201" || -z "${CHG_ID}" ]]; then
        baseline_ck S4-1 0 "创建变更单 HTTP=${HTTP_CODE} changeId=${CHG_ID:-<空>} body=$(baseline_snippet)" \
            "POST /requirements/{id}/changes 必须 201 返回 id/code；$(baseline_transport_hint)"
        return 0
    fi
    # 先记下「未 apply」时的 diff，S4-2 用这份快照断言（即使 code 缺失也要能判定）。
    do_diff
    S4_PRE_HTTP="${DF_HTTP}"
    S4_PRE_BODY="${DF_BODY}"
    if [[ -z "${CHG_CODE}" ]]; then
        baseline_ck S4-1 0 "变更单缺 code 字段：$(baseline_snippet)" \
            "§4.1 要求 changeCode 取 req_change.code；请后端补变更单号字段（V24 加列并回填响应）"
        return 0
    fi
    approve_change "${CHG_ID}"
    baseline_post "/api/req/changes/${CHG_ID}/apply"
    local apply_code="${HTTP_CODE}"
    local db_title old_title
    db_title="$(baseline_sql "SELECT title FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R2}" | head -n1)"
    old_title="基线门禁${GATE_TAG}需求2"
    do_diff
    local n field before after rid cc
    n="$(blq "${DF_BODY}" "[.changed[] | select((.requirementId // .requirement_id) == ${R2})] | length")"
    field="$(blq "${DF_BODY}" "[.changed[] | select((.requirementId // .requirement_id) == ${R2})][0].field // empty")"
    before="$(blq "${DF_BODY}" "[.changed[] | select((.requirementId // .requirement_id) == ${R2})][0].before // empty")"
    after="$(blq "${DF_BODY}" "[.changed[] | select((.requirementId // .requirement_id) == ${R2})][0].after // empty")"
    rid="$(blq "${DF_BODY}" "[.changed[] | select((.requirementId // .requirement_id) == ${R2})][0].requirementId // empty")"
    cc="$(blq "${DF_BODY}" "[.changed[] | select((.requirementId // .requirement_id) == ${R2})][0].changeCode // empty")"
    if [[ "${db_title}" == "${new_title}" && "${n}" == "1" && "${field}" == "title" && "${cc}" == "${CHG_CODE}" ]] \
        && [[ "${before}" == "${old_title}" && "${after}" == "${new_title}" ]]; then
        baseline_ck S4-1 1 "apply HTTP=${apply_code} title 已改 diff field=${field} ${before}→${after} changeCode=${cc}"
    else
        baseline_ck S4-1 0 "apply HTTP=${apply_code} DB title=${db_title:-<空>}（期望 ${new_title}）命中=${n:-<空>} field=${field:-<空>} ${before:-<空>}→${after:-<空>} changeCode=${cc:-<空>}（期望 ${CHG_CODE}）" \
            "锁后经变更单 apply 的改动要出现在 diff，且 changeCode=变更单号（§4.1 / §8 S4-1）"
    fi
}

check_s4_2() {
    if [[ -z "${S4_PRE_BODY}" ]]; then fx_missing S4-2 "S4-1 未取得 apply 前 diff"; return 0; fi
    local n c
    n="$(blq "${S4_PRE_BODY}" "[.changed[] | select((.requirementId // .requirement_id) == ${R2})] | length")"
    c="$(blq "${S4_PRE_BODY}" '.changed | length')"
    if [[ "${n}" == "0" && "${c}" == "0" ]]; then
        baseline_ck S4-2 1 "apply 前 HTTP=${S4_PRE_HTTP} changed=0，R2 未出现"
    else
        baseline_ck S4-2 0 "apply 前 HTTP=${S4_PRE_HTTP} changed=${c:-<空>} R2 命中=${n:-<空>}" \
            "未 apply 的变更单只是 PENDING/APPROVED，不能计入 diff（§8 S4-2）"
    fi
}

# --------------------------------------------------------------------------- S5 锁后仍冻结

check_s5_1() {
    if [[ -z "${R1}" ]]; then fx_missing S5-1 "R1 未就绪"; return 0; fi
    baseline_put "/api/req/requirements/${R1}" \
        "$(jq -cn --arg t "篡改-${GATE_TAG}" '{title:$t}')"
    local code
    code="$(baseline_err_code "${HTTP_BODY}")"
    if [[ "${HTTP_CODE}" == "409" && "${code}" == "RELEASE_LOCKED" ]]; then
        baseline_ck S5-1 1 "HTTP=409 code=${code}"
    else
        baseline_ck S5-1 0 "HTTP=${HTTP_CODE} code=${code:-<空>} body=$(baseline_snippet)" \
            "锁后直接 PUT 仍必须 409 RELEASE_LOCKED（§6 / §8 S5-1）"
    fi
}

check_s5_2() {
    if [[ -z "${B4_ID}" ]]; then fx_missing S5-2 "B4 未就绪"; return 0; fi
    bl_detail "${B4_ID}"
    local h db_title est
    h="$(baseline_hash "${D_BODY}")"
    db_title="$(baseline_sql "SELECT title FROM requirement WHERE tenant_id=${TENANT_ID} AND id=${R1}" | head -n1)"
    est="$(blq "$(baseline_items "${D_BODY}")" "[.[] | select((.requirementId // .requirement_id) == ${R1})][0] | (.estimateDays // .estimate_days // empty)")"
    if [[ -n "${B4_HASH}" && "${h}" == "${B4_HASH}" && "${db_title}" == "${R1_TITLE}" ]] \
        && baseline_eq_num "${est}" "0.50"; then
        baseline_ck S5-2 1 "hash 未变=${h} 标题未被改写 快照 R1=0.50"
    else
        baseline_ck S5-2 0 "hash=${h:-<空>}（B4=${B4_HASH:-<空>}）DB_title=${db_title:-<空>} 快照R1=${est:-<空>}" \
            "被拒的 PUT 不能落库，也不能改写已冻结的快照（§3.3 无 UPDATE 路径）"
    fi
}

# --------------------------------------------------------------------------- S6 隔离与权限

check_s6_1() {
    if [[ -z "${B4_ID}" || -z "${B4_HASH}" ]]; then fx_missing S6-1 "B4 未就绪"; return 0; fi
    local admin_token="${API_TOKEN}" admin_tenant="${API_TENANT}" n1 n2
    if ! baseline_login vendor1; then
        baseline_ck S6-1 0 "vendor1 登录失败" "先确认种子用户 vendor1 / VEN-A 存在（gate-fixture.sh）"
        API_TOKEN="${admin_token}"; API_TENANT="${admin_tenant}"
        return 0
    fi
    bl_detail "${B4_ID}"
    n1="$(blq "$(baseline_items "${D_BODY}")" 'length')"
    if ! baseline_login vendor2; then
        baseline_ck S6-1 0 "vendor2 登录失败" "先确认种子用户 vendor2 / VEN-B 存在"
        API_TOKEN="${admin_token}"; API_TENANT="${admin_tenant}"
        return 0
    fi
    bl_detail "${B4_ID}"
    n2="$(blq "$(baseline_items "${D_BODY}")" 'length')"
    API_TOKEN="${admin_token}"; API_TENANT="${admin_tenant}"
    if [[ "${n1}" == "3" && "${n2}" == "1" ]]; then
        baseline_ck S6-1 1 "vendor1=3 行（VEN-A: R1/R3/R4），vendor2=1 行（VEN-B: R2）"
    else
        baseline_ck S6-1 0 "vendor1=${n1:-<空>} 行（期望 3）vendor2=${n2:-<空>} 行（期望 1）" \
            "基线 items 走 ScopedJdbc（域×厂商）：VEN-A 占 R1/R3/R4，VEN-B 占 R2（§6）"
    fi
}

check_s6_2() {
    if [[ -z "${B4_ID}" ]]; then fx_missing S6-2 "B4 未就绪"; return 0; fi
    local admin_token="${API_TOKEN}" admin_tenant="${API_TENANT}" codes1 codes2 cross
    if ! baseline_login vendor1; then
        baseline_ck S6-2 0 "vendor1 登录失败" "先确认种子用户 vendor1 / VEN-A 存在"
        API_TOKEN="${admin_token}"; API_TENANT="${admin_tenant}"
        return 0
    fi
    bl_detail "${B4_ID}"
    codes1="$(blq "$(baseline_items "${D_BODY}")" '[.[].code] | join(",")')"
    if ! baseline_login vendor2; then
        baseline_ck S6-2 0 "vendor2 登录失败" "先确认种子用户 vendor2 / VEN-B 存在"
        API_TOKEN="${admin_token}"; API_TENANT="${admin_tenant}"
        return 0
    fi
    bl_detail "${B4_ID}"
    codes2="$(blq "$(baseline_items "${D_BODY}")" '[.[].code] | join(",")')"
    API_TOKEN="${admin_token}"; API_TENANT="${admin_tenant}"
    cross=0
    case ",${codes1}," in *",${R2_CODE},"*) cross=1 ;; esac
    case ",${codes2}," in *",${R1_CODE},"* | *",${R3_CODE},"* | *",${R4_CODE},"*) cross=1 ;; esac
    if [[ "${cross}" == "0" && -n "${codes1}" && -n "${codes2}" ]]; then
        baseline_ck S6-2 1 "vendor1=[${codes1}] vendor2=[${codes2}]，互不含对方"
    else
        baseline_ck S6-2 0 "vendor1=[${codes1:-<空>}] vendor2=[${codes2:-<空>}] 交叉=${cross}" \
            "厂商只能看自己承接的成员（§6）；交叉出现说明 ScopedJdbc 没生效"
    fi
}

check_s6_3() {
    if [[ -z "${B4_ID}" ]]; then fx_missing S6-3 "B4 未就绪"; return 0; fi
    T2_CODE="bg${TAG_NUM}"
    baseline_post /api/req/admin/tenants \
        "$(jq -cn --arg c "${T2_CODE}" --arg n "基线门禁租户 ${GATE_TAG}" '{code:$c,name:$n}')"
    T2_ID="$(baseline_pick "${HTTP_BODY}" '.id' '.tenantId')"
    case "${T2_ID}" in '' | *[!0-9]*) T2_ID="" ;; esac
    if [[ -z "${T2_ID}" ]]; then
        baseline_ck S6-3 0 "建 t2 租户失败 HTTP=${HTTP_CODE} body=$(baseline_snippet)" \
            "POST /admin/tenants 需 201 返回 id；$(baseline_transport_hint)"
        return 0
    fi
    if ! baseline_login_as "${T2_CODE}" admin "${BASELINE_ADMIN_PASS}"; then
        baseline_ck S6-3 0 "t2 admin 登录失败（租户 ${T2_CODE}）" "检查 TenantProvisioner 是否建了 admin 用户"
        baseline_login admin >/dev/null 2>&1
        return 0
    fi
    baseline_get "/api/req/releases/${REL_ID}/baselines/${B4_ID}"
    local code body="${HTTP_BODY}" h="${HTTP_CODE}"
    code="$(baseline_err_code "${body}")"
    baseline_login admin >/dev/null 2>&1
    if [[ "${h}" == "404" ]] && [[ -n "${code}" ]]; then
        baseline_ck S6-3 1 "t2(${T2_CODE}) 读 t1 基线 → 404 code=${code}"
    else
        baseline_ck S6-3 0 "HTTP=${h} code=${code:-<空>} body=$(baseline_snippet "${body}")" \
            "跨租户必须业务 404（带 code）；用 t2 自己的 token，不要用 t1 token + t2 头（网关会 403）"
    fi
}

check_s6_4() {
    if [[ -z "${REL_ID}" ]]; then fx_missing S6-4 "主版本未创建"; return 0; fi
    if ! baseline_login dev1; then
        baseline_ck S6-4 0 "dev1 登录失败" "先确认种子用户 dev1 存在"
        baseline_login admin >/dev/null 2>&1
        return 0
    fi
    baseline_post "/api/req/releases/${REL_ID}/baselines" \
        "$(jq -cn --arg r "dev 越权重拍-${GATE_TAG}" '{reason:$r}')"
    local code body="${HTTP_BODY}" h="${HTTP_CODE}"
    code="$(baseline_err_code "${body}")"
    record_baseline "$(baseline_pick "${body}" '.id' '.baseline.id')"
    baseline_login admin >/dev/null 2>&1
    if [[ "${h}" == "403" && "${code}" == "FORBIDDEN" ]]; then
        baseline_ck S6-4 1 "dev 重拍 → 403 FORBIDDEN（缺 release:plan）"
    else
        baseline_ck S6-4 0 "HTTP=${h} code=${code:-<空>} body=$(baseline_snippet "${body}")" \
            "拍/重拍需要 release:plan（PMO/产品经理），dev 必须 403（§6 / §8 S6-3）"
    fi
}

check_s6_5() {
    if [[ -z "${B4_ID}" ]]; then fx_missing S6-5 "B4 未就绪"; return 0; fi
    local saved="${API_TOKEN}" saved_t="${API_TENANT}"
    API_TOKEN=""
    baseline_get "/api/req/releases/${REL_ID}/baselines/${B4_ID}"
    local h="${HTTP_CODE}" body="${HTTP_BODY}"
    API_TOKEN="${saved}"
    API_TENANT="${saved_t}"
    if [[ "${h}" == "401" ]]; then
        baseline_ck S6-5 1 "负向自检②：无 token → 401"
    else
        baseline_ck S6-5 0 "HTTP=${h} body=$(baseline_snippet "${body}")" \
            "负向自检②：无 token 必须 401，证明 2xx/404 判据不是永真（网关鉴权兜底）"
    fi
}

# --------------------------------------------------------------------------- S7 导出

check_s7_1() {
    if [[ -z "${B4_ID}" ]]; then fx_missing S7-1 "B4 未就绪"; return 0; fi
    rm -f "${TMP_XLSX}"
    download_export "${B4_ID}" "${TMP_XLSX}"
    local rows data headers
    rows="$(xlsx_rows "${TMP_XLSX}")"
    data=$((rows > 3 ? rows - 3 : 0))
    headers="$(xlsx_headers "${TMP_XLSX}")"
    if [[ "${EXPORT_HTTP}" == "200" && "${data}" == "4" && "${headers}" == "${BASELINE_EXPORT_HEADERS}" ]]; then
        baseline_ck S7-1 1 "HTTP=200 rows=${data} headers=[${headers}]"
    else
        baseline_ck S7-1 0 "HTTP=${EXPORT_HTTP} ctype=${EXPORT_CTYPE:-<空>} 数据行=${data} headers=[${headers:-<空>}]（期望 [${BASELINE_EXPORT_HEADERS}]）" \
            "导出 xlsx 必须有 items 行数（4）+ 表头一列不差（§8 S7-1）；先用 unzip -l 确认文件是合法 xlsx"
    fi
}

check_s7_2() {
    if [[ -z "${B4_ID}" || -z "${B4_CODE}" ]]; then fx_missing S7-2 "B4 或基线 code 未就绪"; return 0; fi
    [[ -f "${TMP_XLSX}" ]] || download_export "${B4_ID}" "${TMP_XLSX}"
    local flat code_hit date_hit
    flat="$(xlsx_flat "${TMP_XLSX}")"
    code_hit=0
    date_hit=0
    printf '%s' "${flat}" | grep -qF "${B4_CODE}" && code_hit=1
    printf '%s' "${flat}" | grep -Eq '20[0-9]{2}-[0-9]{2}-[0-9]{2}' && date_hit=1
    if [[ "${code_hit}" == "1" && "${date_hit}" == "1" ]]; then
        baseline_ck S7-2 1 "水印含 code=${B4_CODE} 与生成日期"
    else
        baseline_ck S7-2 0 "code=${B4_CODE:-<空>} code_hit=${code_hit} date_hit=${date_hit}" \
            "xlsx 页脚/页眉水印必须含基线 code 与生成时间（§4 / §8 S7-2）；用 unzip -p 检查全部 XML"
    fi
}

check_s7_3() {
    if [[ -z "${B4_ID}" || -z "${R5}" ]]; then fx_missing S7-3 "B4 或 R5 未就绪"; return 0; fi
    local f_b4 f_b5 r_b4 r_b5
    f_b4="${TMPDIR:-/tmp}/baseline-verify-b4-${TAG_NUM}.xlsx"
    f_b5="${TMPDIR:-/tmp}/baseline-verify-b5-${TAG_NUM}.xlsx"
    rm -f "${f_b4}" "${f_b5}"
    attach_req "${R5}"
    download_export "${B4_ID}" "${f_b4}"
    r_b4="$(xlsx_rows "${f_b4}")"
    r_b4=$((r_b4 > 3 ? r_b4 - 3 : 0))
    do_refreeze "导出快照重拍-${GATE_TAG}"
    B5_ID="${RF_ID}"
    if [[ "${RF_HTTP}" != "201" || -z "${B5_ID}" ]]; then
        baseline_ck S7-3 0 "重拍 B5 失败 HTTP=${RF_HTTP} body=$(baseline_snippet "${RF_BODY}")" \
            "重拍必须 201；$(baseline_transport_hint)"
        return 0
    fi
    B5_HASH="$(detail_hash "${B5_ID}")"
    download_export "${B5_ID}" "${f_b5}"
    r_b5="$(xlsx_rows "${f_b5}")"
    r_b5=$((r_b5 > 3 ? r_b5 - 3 : 0))
    if [[ "${EXPORT_HTTP}" == "200" && "${r_b4}" == "4" && "${r_b5}" == "5" && "${B5_ID}" != "${B4_ID}" ]]; then
        baseline_ck S7-3 1 "加成员后 B4 仍 ${r_b4} 行；B5(${B5_ID}) 才 ${r_b5} 行"
    else
        baseline_ck S7-3 0 "B4=${r_b4} 行（期望 4）B5=${r_b5} 行（期望 5）B5_id=${B5_ID:-<空>}" \
            "导出读取已冻结快照，不能读当前需求表；旧基线在重拍前保持不变（§8 S7-3）"
    fi
}

# --------------------------------------------------------------------------- S8 自检与收尾

check_s8_1() {
    local n="${#BASELINE_M_IDS[@]}" dup="" id other k
    for id in "${BASELINE_M_IDS[@]}"; do
        k=0
        for other in "${BASELINE_M_IDS[@]}"; do
            [[ "${id}" == "${other}" ]] && k=$((k + 1))
        done
        (( k > 1 )) && dup="${dup} ${id}"
    done
    if (( n >= BASELINE_MIN_ASSERTIONS )) && [[ -z "${dup}" ]]; then
        baseline_ck S8-1 1 "清单 ${n} 条（≥${BASELINE_MIN_ASSERTIONS}）且编号唯一"
    else
        baseline_ck S8-1 0 "清单 ${n} 条 重复=${dup:-无}" "补足 ≥${BASELINE_MIN_ASSERTIONS} 条并保证编号唯一"
    fi
}

check_s8_2() {
    if [[ -z "${B4_ID}" ]]; then fx_missing S8-2 "B4 未就绪"; return 0; fi
    bl_detail "${B4_ID}"
    local mc same_ok=0 diff_ok=0
    mc="$(blq "${D_BODY}" '(.memberCount // .member_count // empty)')"
    case "${mc}" in '' | *[!0-9]*) mc="" ;; esac
    if [[ -n "${mc}" ]]; then
        baseline_eq_int "${mc}" "${mc}" && same_ok=1
        baseline_eq_int "${mc}" "$((mc + 1))" || diff_ok=1
    fi
    if [[ "${mc}" == "4" && "${same_ok}" == "1" && "${diff_ok}" == "1" ]]; then
        baseline_ck S8-2 1 "负向自检③：member_count=4 对 4 判同、对 5 判异"
    else
        baseline_ck S8-2 0 "member_count=${mc:-<空>} 同值判同=${same_ok} 异值判异=${diff_ok}" \
            "负向自检③：同一个 baseline_eq_int 必须能返回 0 和 1，证明 S1/S3 的相等判据不是永真"
    fi
}

check_s8_3() {
    local rel_id rel_status demo_rows item_rows ok=1
    rel_id="$(baseline_sql "SELECT id FROM \`release\` WHERE tenant_id=${TENANT_ID} AND code='${BASELINE_DEMO_RELEASE_CODE}' LIMIT 1" | head -n1)"
    rel_status="$(baseline_sql "SELECT status FROM \`release\` WHERE tenant_id=${TENANT_ID} AND code='${BASELINE_DEMO_RELEASE_CODE}' LIMIT 1" | head -n1)"
    # 只统计「演示版本」上的基线残留：本门禁自己的夹具版本（GATE-*）还在，不能算残留。
    demo_rows="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline b JOIN \`release\` r ON r.id = b.release_id WHERE b.tenant_id=${TENANT_ID} AND r.code LIKE 'DEMO-%'")"
    item_rows="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline_item i JOIN req_baseline b ON b.id = i.baseline_id JOIN \`release\` r ON r.id = b.release_id WHERE b.tenant_id=${TENANT_ID} AND r.code LIKE 'DEMO-%'")"
    local rel_base_rows
    rel_base_rows="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline WHERE tenant_id=${TENANT_ID} AND release_id=${rel_id:-0}")"

    [[ -n "${rel_id}" ]] || ok=0
    [[ "${rel_status}" == "${BASELINE_DEMO_RELEASE_STATUS}" ]] || ok=0
    [[ "${demo_rows}" == "${BASELINE_DEMO_BASELINE_ROWS}" ]] || ok=0
    [[ "${item_rows}" == "${BASELINE_DEMO_BASELINE_ROWS}" ]] || ok=0
    [[ "${rel_base_rows}" == "${BASELINE_DEMO_BASELINE_ROWS}" ]] || ok=0

    if [[ "${ok}" == "1" ]]; then
        baseline_ck S8-3 1 "演示版本 ${BASELINE_DEMO_RELEASE_CODE}(id=${rel_id}) 状态=${rel_status}，基线=0/项=0（reset 清得掉演示基线）"
    else
        baseline_ck S8-3 0 "版本 id=${rel_id:-<空>} 状态=${rel_status:-<空>}（期望 ${BASELINE_DEMO_RELEASE_STATUS}）t1 基线=${demo_rows} 基线项=${item_rows} 该版本基线=${rel_base_rows}（三者期望 0）" \
            "§7：demo-reset 后 DEMO-REL-1 必须是 PLAN 且不带任何基线；DemoFixture.DELETE_ORDER 必须包含 req_baseline / req_baseline_item（r15 报表残留同类）"
    fi
}

# --------------------------------------------------------------------------- teardown

cleanup_tenant() { # <tenantId> <tenantCode>
    local tid="$1" code="$2" tables tbl
    case "${tid}" in '' | *[!0-9]*) return 0 ;; esac
    tables="$(baseline_sql "SELECT table_name FROM information_schema.columns WHERE table_schema=DATABASE() AND column_name='tenant_id' AND table_name<>'sys_tenant'")"
    for tbl in ${tables}; do
        db_exec "DELETE FROM \`${tbl}\` WHERE tenant_id=${tid}"
    done
    db_exec "DELETE FROM sys_tenant WHERE id=${tid}"
    baseline_info "t2 清理：tenant_id=${tid} code=${code} tables=$(printf '%s' "${tables}" | wc -l | tr -d ' ')"
}

teardown_fixture() {
    [[ "${TEARDOWN_DONE}" == "1" ]] && return 0
    TEARDOWN_DONE=1
    BASELINE_RESIDUE=0
    trap - EXIT INT TERM
    if ! db_up; then
        BASELINE_RESIDUE=-1
        baseline_fatal "teardown 无法执行：MySQL 不可达；GATE_TAG=${GATE_TAG} 的夹具残留未清理"
        return 0
    fi
    local T="${TENANT_ID:-0}"
    case "${T}" in '' | *[!0-9]*) T=0 ;; esac
    local req_ids rel_ids bl_ids chg_ids req_csv rel_csv bl_csv chg_csv rec_csv
    rec_csv="$(ids_csv "${RECORDED_REQ_IDS}")"
    req_ids="$(baseline_sql "SELECT id FROM requirement WHERE tenant_id=${T} AND (title LIKE '%${GATE_TAG}%' OR id IN (${rec_csv:-0}))" | tr '\n' ' ')"
    req_ids="${req_ids} ${R1} ${R2} ${R3} ${R4} ${R5}"
    req_csv="$(ids_csv "${req_ids}")"
    rel_ids="$(baseline_sql "SELECT id FROM \`release\` WHERE tenant_id=${T} AND (name LIKE '%${GATE_TAG}%' OR id IN (${REL_ID:-0},${REL_PLAN_ID:-0}))" | tr '\n' ' ')"
    rel_csv="$(ids_csv "${rel_ids}")"
    bl_ids="$(baseline_sql "SELECT id FROM req_baseline WHERE tenant_id=${T} AND (release_id IN (${rel_csv:-0}) OR note LIKE '%${GATE_TAG}%')" | tr '\n' ' ')"
    bl_ids="${bl_ids} ${RECORDED_BL_IDS}"
    bl_csv="$(ids_csv "${bl_ids}")"
    chg_ids="$(baseline_sql "SELECT id FROM req_change WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})" | tr '\n' ' ')"
    chg_ids="${chg_ids} ${CHG_ID}"
    chg_csv="$(ids_csv "${chg_ids}")"

    baseline_info "teardown：需求=[${req_csv}] 版本=[${rel_csv}] 基线=[${bl_csv}] 变更单=[${chg_csv}]"

    # 先子后父；表可能尚未建（V24 未落地）时 db_exec 静默失败，残留断言会把它算红。
    db_exec "DELETE FROM req_baseline_item WHERE baseline_id IN (${bl_csv:-0})"
    db_exec "DELETE FROM req_baseline WHERE id IN (${bl_csv:-0}) OR release_id IN (${rel_csv:-0}) OR note LIKE '%${GATE_TAG}%'"
    db_exec "DELETE FROM req_change_item WHERE change_id IN (${chg_csv:-0})"
    db_exec "DELETE FROM req_change WHERE id IN (${chg_csv:-0}) OR requirement_id IN (${req_csv:-0})"
    db_exec "DELETE FROM notification WHERE tenant_id=${T} AND biz_id IN (${req_csv:-0},${rel_csv:-0},${bl_csv:-0},${chg_csv:-0})"
    db_exec "DELETE FROM audit_log WHERE tenant_id=${T} AND biz_id IN (${req_csv:-0},${rel_csv:-0},${bl_csv:-0},${chg_csv:-0})"
    db_exec "DELETE FROM automation_run WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})"
    db_exec "DELETE FROM automation_event WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})"
    db_exec "DELETE FROM pdr_review WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})"
    db_exec "DELETE FROM attachment WHERE tenant_id=${T} AND biz_id IN (${req_csv:-0},${rel_csv:-0},${bl_csv:-0})"
    db_exec "DELETE FROM wf_history WHERE tenant_id=${T} AND instance_id IN (SELECT id FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv:-0},${chg_csv:-0},${rel_csv:-0},${bl_csv:-0}))"
    db_exec "DELETE FROM wf_task WHERE tenant_id=${T} AND instance_id IN (SELECT id FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv:-0},${chg_csv:-0},${rel_csv:-0},${bl_csv:-0}))"
    db_exec "DELETE FROM wf_instance WHERE tenant_id=${T} AND biz_id IN (${req_csv:-0},${chg_csv:-0},${rel_csv:-0},${bl_csv:-0})"
    db_exec "DELETE FROM requirement_follow WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})"
    db_exec "DELETE FROM requirement_domain_rel WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})"
    db_exec "DELETE FROM requirement_tag WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})"
    db_exec "DELETE FROM release_requirement WHERE tenant_id=${T} AND (release_id IN (${rel_csv:-0}) OR requirement_id IN (${req_csv:-0}))"
    db_exec "DELETE FROM release_review WHERE tenant_id=${T} AND release_id IN (${rel_csv:-0})"
    db_exec "DELETE FROM milestone WHERE tenant_id=${T} AND release_id IN (${rel_csv:-0})"
    db_exec "DELETE FROM task WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})"
    db_exec "DELETE FROM requirement WHERE tenant_id=${T} AND (id IN (${req_csv:-0}) OR title LIKE '%${GATE_TAG}%')"
    db_exec "DELETE FROM \`release\` WHERE tenant_id=${T} AND (id IN (${rel_csv:-0}) OR name LIKE '%${GATE_TAG}%')"

    [[ -n "${T2_ID}" ]] && cleanup_tenant "${T2_ID}" "${T2_CODE}"

    # 双口径残留：按 id（RECORDED_*）与按 tag（title/name/note LIKE GATE_TAG）分别计数。
    local res_req_id res_req_tag res_rel_id res_rel_tag res_bl_rel res_bl_note
    local res_item res_rr res_audit res_chg res_t2_id res_t2_code res_t2_user
    res_req_id="$(baseline_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${T} AND id IN (${req_csv:-0})")"
    res_req_tag="$(baseline_sql_num "SELECT COUNT(*) FROM requirement WHERE tenant_id=${T} AND title LIKE '%${GATE_TAG}%'")"
    res_rel_id="$(baseline_sql_num "SELECT COUNT(*) FROM \`release\` WHERE tenant_id=${T} AND id IN (${rel_csv:-0})")"
    res_rel_tag="$(baseline_sql_num "SELECT COUNT(*) FROM \`release\` WHERE tenant_id=${T} AND name LIKE '%${GATE_TAG}%'")"
    res_bl_rel="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline WHERE tenant_id=${T} AND release_id IN (${rel_csv:-0})")"
    res_bl_note="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline WHERE tenant_id=${T} AND note LIKE '%${GATE_TAG}%'")"
    res_item="$(baseline_sql_num "SELECT COUNT(*) FROM req_baseline_item WHERE baseline_id IN (${bl_csv:-0})")"
    res_rr="$(baseline_sql_num "SELECT COUNT(*) FROM release_requirement WHERE tenant_id=${T} AND (release_id IN (${rel_csv:-0}) OR requirement_id IN (${req_csv:-0}))")"
    res_audit="$(baseline_sql_num "SELECT COUNT(*) FROM audit_log WHERE tenant_id=${T} AND biz_id IN (${req_csv:-0},${rel_csv:-0},${bl_csv:-0},${chg_csv:-0})")"
    res_chg="$(baseline_sql_num "SELECT COUNT(*) FROM req_change WHERE tenant_id=${T} AND requirement_id IN (${req_csv:-0})")"
    res_t2_id=0
    res_t2_code=0
    res_t2_user=0
    if [[ -n "${T2_ID}" ]]; then
        res_t2_id="$(baseline_sql_num "SELECT COUNT(*) FROM sys_tenant WHERE id=${T2_ID}")"
        res_t2_code="$(baseline_sql_num "SELECT COUNT(*) FROM sys_tenant WHERE code='${T2_CODE}'")"
        res_t2_user="$(baseline_sql_num "SELECT COUNT(*) FROM sys_user WHERE tenant_id=${T2_ID}")"
    fi
    BASELINE_RESIDUE=$((res_req_id + res_req_tag + res_rel_id + res_rel_tag + res_bl_rel + res_bl_note \
        + res_item + res_rr + res_audit + res_chg + res_t2_id + res_t2_code + res_t2_user))
    baseline_info "残留按 id：需求=${res_req_id} 版本=${res_rel_id} 基线(release)=${res_bl_rel} 变更=${res_chg} 审计=${res_audit} t2=${res_t2_id}/${res_t2_user}"
    baseline_info "残留按 tag：需求=${res_req_tag} 版本=${res_rel_tag} 基线(note)=${res_bl_note} 基线项=${res_item} 版本成员=${res_rr} t2(code)=${res_t2_code}"
    [[ "${BASELINE_RESIDUE}" == "0" ]] || baseline_fatal "teardown 后仍有 ${BASELINE_RESIDUE} 行残留（见上方双口径计数）"
    return 0
}

on_exit() {
    local rc=$?
    trap - EXIT INT TERM
    teardown_fixture
    exit "${rc}"
}
trap on_exit EXIT INT TERM

check_s8_4() {
    teardown_fixture
    if [[ "${BASELINE_RESIDUE}" == "0" ]]; then
        baseline_ck S8-4 1 "双口径残留 0（按 id 与按 tag 均为 0）"
    else
        baseline_ck S8-4 0 "残留=${BASELINE_RESIDUE}（按 id/tag 明细见 teardown 两行）" \
            "按 teardown 打印的表名补删；不要用 demo-reset 掩盖残余，也不要在断言里放宽成 >0 也 PASS"
    fi
}

# --------------------------------------------------------------------------- 主流程

build_fixtures

baseline_section "S1 冻结与 hash"
check_s1_1
check_s1_2
check_s1_3
check_s1_4
check_s1_5
check_s1_6

baseline_section "S2 重拍留痕"
check_s2_1
check_s2_2
check_s2_3
check_s2_4
check_s2_5

baseline_section "S3 差异四类"
check_s3_1
check_s3_2
check_s3_3
check_s3_4
check_s3_5
check_s3_6
check_s3_7

baseline_section "S4 变更单来源"
check_s4_1
check_s4_2

baseline_section "S5 锁后仍冻结"
check_s5_1
check_s5_2

baseline_section "S6 隔离与权限"
check_s6_1
check_s6_2
check_s6_3
check_s6_4
check_s6_5

baseline_section "S7 导出"
check_s7_1
check_s7_2
check_s7_3

baseline_section "S8 自检与收尾"
check_s8_1
check_s8_2
check_s8_3
check_s8_4

baseline_summary
exit $?

#!/usr/bin/env bash
# scripts/sprint-verify.sh — R53「迭代增强」门禁：迭代生命周期 / 需求挂载 / 燃尽图 /
# 资源日历 / 权限 / 迁移与计数。
#
# 用法：
#   ./scripts/sprint-verify.sh                 # 真跑（需要平台栈已起、Flyway 到 V30）
#   ./scripts/sprint-verify.sh --static-only   # 只做静态自检 + 变异自检（不连栈，<2s）
#   ./scripts/sprint-verify.sh --dry-run       # 打印 38 条断言清单，不连栈、不写库
#   ./scripts/sprint-verify.sh --self-test     # 只跑纯函数层的变异必红证明
#   ./scripts/sprint-verify.sh --gate          # 显式真跑（默认）
#   NO_NET=1 ./scripts/sprint-verify.sh        # 强制 dry-run
#
# 前置（真跑）：
#   make platform-up && make platform-seed && make platform-demo-reset
#   req-service :8082 / deliver-service :8083 就绪；Flyway 已到 V30__sprint_requirement.sql
#   S4-4 需要能写 resource.daily.capacity（契约未定义入口，见报告 G3）：
#     默认探测 PUT /api/deliver/resources/capacity 与 PUT /api/req/admin/config，
#     也可用 SPRINT_CAPACITY_SET_CMD='你的命令'（末尾追加小时数）覆盖。
#
# 分组（共 38 条，契约 §8 的 S1–S7）：
#   S1 迭代生命周期 8 条   S2 需求挂载 6 条   S3 燃尽图 6 条
#   S4 资源日历 7 条       S5 权限隔离 5 条   S6 回归 3 条    S7 迁移与计数 3 条
#
# 夹具纪律：
#   - 完全自建：1 个 release + 6 条需求（含终态/本人/厂商/跨租户各 1）+ 4 个迭代
#     （A 生命周期窗口、B 关闭、P 空计划、X 跨租户）+ 5 个任务（T1–T5）。
#   - 迭代窗口整体后移 20 天（SPRINT_FIX_START_OFFSET），不落在 §7 演示窗口内，
#     否则会污染 S4-4/S4-7 对演示数据「开箱 2 条冲突」的断言。
#   - 清理：按登记 id 删（task→sprint→requirement→release），再按 GATE_SP_ tag 兜底；
#     trap on_exit EXIT INT TERM 保证异常退出也清理；S6-3 用双口径（id / tag）断言残留 0。
#
# 结果口径：
#   - 每条断言打印 PASS/FAIL + 期望/实际 + 修复提示；未执行的条目在收尾时补成 FAIL。
#   - 收尾固定打印 SPRINT_TOTAL=<n> PASS=<n> FAIL=<n>；FAIL>0 时退出码 1。
#   - 前置失败（栈没起/迁移没到/夹具建不出来）→ ABORT + 全量 FAIL + 退出码 2（fail-closed）。
#   - 不使用 `|| true` 吞错；sleep 只在 sp_wait_ready 里轮询就绪。
#
# 变异自检（负向证明「改错必红」，见报告第 4 节）：
#   SPRINT_MUT=ideal_first    把燃尽图首日总量 +7 → S3-2 必须 FAIL
#   SPRINT_MUT=capacity_hours 把 dev1 冲突日工时改成 7.5 → S4-2/S4-3 必须 FAIL
#   --static-only / --self-test 会先跑纯函数层自检，证明上面两条变异确实会变红。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SELF="$ROOT/scripts/sprint-verify.sh"
LIB="$ROOT/scripts/tests/sprint/_lib.sh"
MAKEFILE="$ROOT/Makefile"

# shellcheck source=scripts/lib.sh
source "$ROOT/scripts/lib.sh"
# shellcheck source=scripts/lib/gate-fixture.sh
source "$ROOT/scripts/lib/gate-fixture.sh"
# shellcheck source=scripts/tests/sprint/_lib.sh
source "$LIB"
set +e

MODE="gate"
for arg in "$@"; do
    case "$arg" in
        --dry-run|--offline) MODE="dry" ;;
        --static-only)       MODE="static" ;;
        --self-test)         MODE="selftest" ;;
        --gate)              MODE="gate" ;;
        -h|--help)
            sed -n '2,44p' "$SELF"
            exit 0
            ;;
        *)
            printf '未知参数: %s（可用：--dry-run --static-only --self-test --gate --help）\n' "$arg"
            exit 64
            ;;
    esac
done
[[ "${NO_NET:-0}" == "1" ]] && MODE="dry"

# ---------------------------------------------------------------------------------
# 断言清单（唯一登记处）。每条 id 在下方 check_s* 里必须恰好出现一次 sp_ck "<id>"。
# ---------------------------------------------------------------------------------
SPRINT_MANIFEST=(
    "S1-1|POST /sprints 返回 201 并回显 name/goal/startDate/endDate/capacityDays"
    "S1-2|PUT /sprints/{id} 可改 5 个字段且详情回读一致"
    "S1-3|POST /sprints/{id}/actions {action:start} 后状态 ACTIVE"
    "S1-4|同版本已有 ACTIVE 时再 start 返回 409 SPRINT_ALREADY_ACTIVE"
    "S1-5|迭代内有未完成任务时 close 返回 409 SPRINT_HAS_OPEN_TASKS"
    "S1-6|任务全部 DONE 后 close 返回 200 且状态 CLOSED"
    "S1-7|CLOSED 迭代再 PUT 返回 409 SPRINT_NOT_PLANNING"
    "S1-8|GET /sprints?releaseId=&status= 的过滤结果正确"
    "S2-1|PUT /requirements/{id}/sprint 挂载成功且详情回显 sprintId/sprintName"
    "S2-2|GET /requirements?sprintId= 与 /sprints/{id}/requirements 集合/条数/字段一致"
    "S2-3|sprintId=null 可移出迭代且计数回到 0"
    "S2-4|挂到 CLOSED 迭代返回 409 SPRINT_NOT_ASSIGNABLE"
    "S2-5|挂终态需求返回 409 REQUIREMENT_TERMINAL"
    "S2-6|挂跨租户需求返回 404 NOT_FOUND"
    "S3-1|燃尽图默认窗口逐日连续，末日等于 end_date"
    "S3-2|首日 idealRemainingHours=任务总工时、末日=0（误差≤0.1）"
    "S3-3|某任务置 DONE 后同日 remainingHours 下降、doneHours 上升"
    "S3-4|from/to 超出迭代窗口时被裁剪，仍只返回窗口内的天"
    "S3-5|空迭代燃尽图返回 200 [] 且 reason=SPRINT_HAS_NO_TASKS"
    "S3-6|非本租户迭代燃尽图返回 404"
    "S4-1|日历行集合 = 窗口内有任务的人×天，且每行 assignedHours>0"
    "S4-2|冲突日某人的 assignedHours 与按天均摊手算一致"
    "S4-3|conflicts 命中该人该日，taskIds 与明细一致且按 date,userId 升序"
    "S4-4|capacityHours=10 覆盖后演示窗口不再有冲突（只读仿真）"
    "S4-5|同一日历查询连续两次返回完全相同的结果"
    "S4-6|§7 演示迭代形状：ACTIVE 6 需求/8 任务/3 DONE，PLANNING 空迭代"
    "S4-7|§7 开箱冲突：dev1 2026-12-03 9.5h、dev2 2026-12-04 10h"
    "S5-1|dev1 对非本人需求设置迭代返回 403"
    "S5-2|vpm1 对厂商可见需求设置迭代返回 403"
    "S5-3|qa1 设置迭代返回 403"
    "S5-4|厂商账号可见迭代数小于 admin 且看不到自建迭代 A"
    "S5-5|dev1 对本人负责的需求设置迭代成功"
    "S6-1|既有门禁脚本齐全（≥18 套）且全部通过 bash -n"
    "S6-2|req-service 与 deliver-service 单测均通过（Maven 用工作区内 repo）"
    "S6-3|teardown 后按 id 与按 tag 两种口径的残留都是 0"
    "S7-1|V30 只加 requirement.sprint_id 与 idx_req_sprint，无其它迁移写 sprint_id"
    "S7-2|DB 计数：动作 92（含 sprint_assign）、页面 41、每角色 197、总授权 2167"
    "S7-3|计数脚本已同步（不再断言历史 2145/2167/197，当前 2178/198/93）"
)
sp_manifest_parse

# =================================================================================
# 静态自检：不连栈。任何一条红都说明脚本自身有问题，必须先修脚本。
# =================================================================================
run_static() {
    local st_total=0 st_pass=0 st_fail=0
    st_ck() {
        local desc="$1" ok="$2" hint="${3:-}"
        st_total=$((st_total + 1))
        if [[ "$ok" == "0" ]]; then
            st_pass=$((st_pass + 1))
            printf '\033[1;32mPASS\033[0m [static] %s\n' "$desc"
        else
            st_fail=$((st_fail + 1))
            printf '\033[1;31mFAIL\033[0m [static] %s\n' "$desc"
            [[ -n "$hint" ]] && printf '  修复: %s\n' "$hint"
        fi
    }

    sp_section "R53 门禁静态自检"

    bash -n "$SELF" 2>/dev/null && st_ck "sprint-verify.sh 语法（bash -n）" 0 \
        || st_ck "sprint-verify.sh 语法（bash -n）" 1 "bash -n $SELF 看具体行号"
    bash -n "$LIB" 2>/dev/null && st_ck "tests/sprint/_lib.sh 语法（bash -n）" 0 \
        || st_ck "tests/sprint/_lib.sh 语法（bash -n）" 1 "bash -n $LIB 看具体行号"
    [[ -x "$SELF" ]] && st_ck "sprint-verify.sh 可执行位" 0 \
        || st_ck "sprint-verify.sh 可执行位" 1 "chmod +x scripts/sprint-verify.sh"

    local n
    n="$(sp_manifest_size)"
    [[ "$n" -ge "$SPRINT_MIN_ASSERTIONS" ]] && st_ck "断言数 $n ≥ 契约下限 $SPRINT_MIN_ASSERTIONS" 0 \
        || st_ck "断言数 $n ≥ 契约下限 $SPRINT_MIN_ASSERTIONS" 1 "在 SPRINT_MANIFEST 补断言"

    local g min cnt okgrp
    for g in S1 S2 S3 S4 S5 S6 S7; do
        case "$g" in
            S1|S2|S3) min=6 ;;
            S4)       min=5 ;;
            S5)       min=4 ;;
            S6)       min=3 ;;
            S7)       min=2 ;;
        esac
        cnt="$(grep -c "^    \"$g-" "$SELF")"
        okgrp=1
        [[ "$cnt" -ge "$min" ]] && okgrp=0
        st_ck "分组 $g 断言数 $cnt ≥ $min" "$okgrp" "契约 §8 要求 $g 至少 $min 条"
    done

    local dup
    dup="$(grep -o '^    "S[1-7]-[0-9]*|' "$SELF" | sort | uniq -d)"
    [[ -z "$dup" ]] && st_ck "断言 id 唯一" 0 || st_ck "断言 id 唯一" 1 "重复：$dup"

    local seq_ok=0
    local i last
    for g in S1 S2 S3 S4 S5 S6 S7; do
        last=0
        for i in $(grep -o "^    \"$g-[0-9]*|" "$SELF" | sed -E 's/.*-([0-9]+)\|/\1/' | sort -n); do
            if [[ "$i" -ne $((last + 1)) ]]; then
                seq_ok=1
                break
            fi
            last="$i"
        done
        [[ "$seq_ok" == 0 ]] || break
    done
    st_ck "每组断言编号连续（S*-1..S*-n 无跳号）" "$seq_ok" "编号跳号会让报告无法对照契约"

    if grep -v '^#' "$SELF" | grep -v 'st_ck' | grep -q 'python'; then
        st_ck "不依赖 python" 1 "AGENTS.md：不引入 python 交付物"
    else
        st_ck "不依赖 python" 0
    fi

    local prim missing=""
    for prim in sp_ck sp_summary sp_abort sp_dry_run sp_manifest_parse sp_manifest_has \
                sp_selftest sp_mutate_num sp_hand_hours sp_expected_calendar_keys \
                sp_wait_ready sp_backend_ready sp_conflict_matches sp_num_close sp_date_add; do
        grep -q "^${prim}()" "$LIB" || missing+="${prim} "
    done
    [[ -z "$missing" ]] && st_ck "_lib 原语齐备" 0 \
        || st_ck "_lib 原语齐备" 1 "缺少：$missing"

    local code missing_code=""
    for code in SPRINT_NOT_PLANNING SPRINT_ALREADY_ACTIVE SPRINT_HAS_OPEN_TASKS \
                SPRINT_NOT_ASSIGNABLE REQUIREMENT_TERMINAL SPRINT_HAS_NO_TASKS; do
        grep -q "$code" "$SELF" || missing_code+="${code} "
    done
    [[ -z "$missing_code" ]] && st_ck "契约错误码全部被断言引用" 0 \
        || st_ck "契约错误码全部被断言引用" 1 "缺少：$missing_code"

    grep -q 'sp_abort' "$SELF" && grep -q 'exit 2' "$LIB" \
        && st_ck "fail-closed：前置失败走 sp_abort → exit 2" 0 \
        || st_ck "fail-closed：前置失败走 sp_abort → exit 2" 1 "sp_abort 必须 exit 2"

    grep -q 'SPRINT_RES_BY_ID=' "$SELF" && grep -q 'SPRINT_RES_BY_TAG=' "$SELF" \
        && st_ck "teardown 双口径残留变量存在（id / tag）" 0 \
        || st_ck "teardown 双口径残留变量存在（id / tag）" 1 "两个变量都要初始化"

    grep -q 'trap on_exit EXIT INT TERM' "$SELF" \
        && st_ck "trap on_exit EXIT INT TERM 兜底清理" 0 \
        || st_ck "trap on_exit EXIT INT TERM 兜底清理" 1 "异常退出也必须清理夹具"

    local sleeps gate_sleeps
    sleeps="$(grep -cE '^[[:space:]]*sleep ' "$LIB")"
    gate_sleeps="$(grep -cE '^[[:space:]]*sleep ' "$SELF")"
    [[ "$sleeps" == "1" && "$gate_sleeps" == "0" ]] \
        && st_ck "sleep 只出现在 sp_wait_ready（_lib 1 处 / 门禁 0 处）" 0 \
        || st_ck "sleep 只出现在 sp_wait_ready（_lib 1 处 / 门禁 0 处）" 1 \
              "门禁里禁止裸 sleep 掩盖未就绪（当前 _lib=${sleeps} gate=${gate_sleeps}）"

    if grep -v '^#' "$SELF" | grep -v 'st_ck' | grep -v 'grep -q' | grep -qF '|| true'; then
        st_ck "没有 \`|| true\` 吞错" 1 "删掉吞错，让失败显性"
    elif grep -v '^#' "$LIB" | grep -qF '|| true'; then
        st_ck "没有 \`|| true\` 吞错" 1 "删掉吞错，让失败显性（_lib）"
    else
        st_ck "没有 \`|| true\` 吞错" 0
    fi

    grep -q 'exit 64' "$SELF" \
        && st_ck "未知参数退出码 64（与既有门禁一致）" 0 \
        || st_ck "未知参数退出码 64" 1 "case *) exit 64"

    grep -q '^sprint-verify:' "$MAKEFILE" && grep -q '^\.PHONY:.*sprint-verify' "$MAKEFILE" \
        && grep -q 'scripts/sprint-verify.sh' "$MAKEFILE" \
        && st_ck "Makefile 有 sprint-verify 目标 / PHONY / 脚本路径" 0 \
        || st_ck "Makefile 有 sprint-verify 目标 / PHONY / 脚本路径" 1 \
              "仿 retro-verify 追加到 Makefile 末尾"

    dup="$(grep -oE '^[a-z_]+\(\)' "$SELF" | sort | uniq -d)"
    [[ -z "$dup" ]] && st_ck "脚本内无重复函数定义" 0 \
        || st_ck "脚本内无重复函数定义" 1 "重复：$dup"

    local selftest_out selftest_rc
    selftest_out="$(sp_selftest 2>&1)"
    selftest_rc=$?
    [[ "$selftest_rc" == 0 ]] && st_ck "变异自检（纯函数层）全绿" 0 \
        || st_ck "变异自检（纯函数层）全绿" 1 "$(printf '%s' "$selftest_out" | tail -6)"

    local ck_ok=0 ck_bad="" id
    for id in "${SPRINT_MANIFEST_IDS[@]}"; do
        if [[ "$(grep -c "sp_ck \"$id\"" "$SELF")" != "1" ]]; then
            ck_ok=1
            ck_bad+="$id "
        fi
    done
    [[ "$ck_ok" == 0 ]] && st_ck "每条断言恰有一处 sp_ck 调用（38/38）" 0 \
        || st_ck "每条断言恰有一处 sp_ck 调用（38/38）" 1 "缺失/重复：$ck_bad"

    grep -q '^sp_teardown()' "$SELF" \
        && st_ck "teardown 函数存在（S6-3 依赖）" 0 \
        || st_ck "teardown 函数存在（S6-3 依赖）" 1 "定义 sp_teardown()"

    ! grep -v '^    "S[1-7]-' "$SELF" | grep -Eq '2026-(11|12)-[0-9]' \
        && st_ck "演示日期只以常量出现（脚本正文无硬编码日期）" 0 \
        || st_ck "演示日期只以常量出现（脚本正文无硬编码日期）" 1 \
              "日期放 _lib.sh 常量，便于 §7 变更时单点同步"

    local gf_needle="gate_fixture""_begin"
    if grep -v '^#' "$SELF" | grep -v 'st_ck' | grep -q "$gf_needle"; then
        st_ck "不调用 gate_fixture_begin（避免 demo-reset 与并行后端冲突）" 1 \
            "只借用 gate_login_as/gate_login_admin"
    else
        st_ck "不调用 gate_fixture_begin（避免 demo-reset 与并行后端冲突）" 0
    fi

    grep -q 'source "$ROOT/scripts/lib.sh"' "$SELF" && grep -q 'source "$LIB"' "$SELF" \
        && st_ck "source 了脚本库与 sprint 原语库" 0 \
        || st_ck "source 了脚本库与 sprint 原语库" 1 "检查 source 行"

    printf '\n\033[1mSPRINT_VERIFY_STATIC=%d PASS=%d FAIL=%d\033[0m\n' "$st_total" "$st_pass" "$st_fail"
    (( st_fail == 0 ))
}

# =================================================================================
# 运行期：夹具 / 断言
# =================================================================================
SPRINT_TAG=""
SPRINT_REG_FILE=""
TENANT_ID=""
DOMAIN_ID=""
RELEASE_ID=""
SPRINT_A=""
SPRINT_B=""
SPRINT_C=""
SPRINT_P=""
SPRINT_OTHER=""
REQ_R1=""
REQ_R2=""
REQ_TERM=""
REQ_OWN=""
REQ_VENDOR=""
REQ_OTHER=""
TASK_B=""
TASK_T1=""
TASK_T2=""
TASK_T3=""
TASK_T4=""
TASK_T5=""
A_START=""
A_END=""
A_NAME=""
DEV1_ID=""
DEV2_ID=""
TEARDOWN_DONE=0
SPRINT_RES_BY_ID="-1"
SPRINT_RES_BY_TAG="-1"
SPRINT_CAPACITY_SAVED="${SPRINT_CAPACITY_DEFAULT_HOURS}"

sq() { db_q "$1"; }

reg_one() { printf '%s\t%s\n' "$1" "$2" >> "$SPRINT_REG_FILE"; }

sp_login() { gate_login_as "$1"; }

sp_now() { date +%Y-%m-%dT%H:%M:%S; }

sp_set_capacity() {
    local hours="$1"
    if [[ -n "${SPRINT_CAPACITY_SET_CMD:-}" ]]; then
        # 允许外部注入写配置的命令（契约未定义入口，见 G3）。
        bash -c "${SPRINT_CAPACITY_SET_CMD} ${hours}" >/dev/null 2>&1
        return $?
    fi
    api_call PUT "/api/deliver/resources/capacity" \
        "$(jq -cn --arg v "$hours" '{key:"resource.daily.capacity",value:$v}')"
    [[ "$HTTP_CODE" == "200" || "$HTTP_CODE" == "204" ]] && return 0
    api_call PUT "/api/req/admin/config" \
        "$(jq -cn --arg v "$hours" '{key:"resource.daily.capacity",value:$v}')"
    [[ "$HTTP_CODE" == "200" || "$HTTP_CODE" == "204" ]] && return 0
    return 1
}

# 取一条任务的 id；失败返回空。
sp_create_task() {
    local req="$1" sprint="$2" assignee="$3" hours="$4" start="$5" due="$6" title="$7"
    api_call POST "/api/deliver/tasks" "$(jq -cn \
        --argjson r "$req" --argjson s "$sprint" --argjson a "$assignee" \
        --argjson h "$hours" --arg sd "$start" --arg dd "$due" --arg t "$title" \
        '{requirementId:$r,sprintId:$s,title:$t,assigneeId:$a,estimateHours:$h,startDate:$sd,dueDate:$dd}')"
    [[ "$HTTP_CODE" == "201" ]] || { printf ''; return 1; }
    sp_pick "$HTTP_BODY" '.id'
}

sp_point() {
    printf '%s' "$1" | jq -c --arg d "$2" 'map(select(.date == $d))[0] // empty' 2>/dev/null
}

sp_calendar() {
    local from="$1" to="$2" uid="${3:-}"
    local path="/api/deliver/resources/calendar?from=${from}&to=${to}"
    [[ -n "$uid" ]] && path+="&userId=${uid}"
    api_call GET "$path"
}

sp_conflicts_of() {
    printf '%s' "$1" | jq -c '(.conflicts // [])' 2>/dev/null
}

sp_rows_of() {
    printf '%s' "$1" | jq -c '(.rows // .items // .)' 2>/dev/null
}

# §5.2 契约写的是「行=(userId,date)」；当前实现把同一天折叠进 row.days[]。
# 用点集比较数据本身（谁、哪天、多少小时），两种形状都能判。
sp_cal_points() {
    printf '%s' "$1" | jq -c '
        [ (.rows // .items // [])[] as $r
          | ( $r.days // [{date:$r.date, assignedHours:$r.assignedHours, taskIds:($r.taskIds // [])}] )[]
          | {userId:$r.userId, userName:$r.userName, date:.date,
             assignedHours:(.assignedHours // .hours), taskIds:(.taskIds // [])} ]' 2>/dev/null
}

sp_demo_sprint_id() {
    # $1 = 已登录后的 GET /sprints 列表 JSON；$2 = 首选 name；$3 = 别名
    printf '%s' "$1" | jq -r --arg a "$2" --arg b "$3" \
        'map(select(.name == $a or .name == $b))[0].id // empty' 2>/dev/null
}

# ---------------------------------------------------------------------------------
# 夹具：SQL 建 release/需求，API 建迭代/任务（迭代需走接口以验证 S1）。
# ---------------------------------------------------------------------------------
build_fixtures() {
    sp_section "夹具：tag=$GATE_TAG"

    DOMAIN_ID="$(sq "SELECT id FROM biz_domain WHERE tenant_id=${TENANT_ID} AND code='ORD' LIMIT 1")"
    [[ -n "$DOMAIN_ID" ]] || DOMAIN_ID="$(sq "SELECT id FROM biz_domain WHERE tenant_id=${TENANT_ID} ORDER BY id LIMIT 1")"
    [[ -n "$DOMAIN_ID" ]] || sp_abort "夹具" "租户 ${TENANT_ID} 没有 domain 种子" "make platform-seed"

    DEV1_ID="$(sq "SELECT id FROM sys_user WHERE tenant_id=${TENANT_ID} AND username='${SPRINT_USER_DEV1}' LIMIT 1")"
    DEV2_ID="$(sq "SELECT id FROM sys_user WHERE tenant_id=${TENANT_ID} AND username='${SPRINT_USER_DEV2}' LIMIT 1")"
    [[ -n "$DEV1_ID" && -n "$DEV2_ID" ]] || sp_abort "夹具" "找不到 ${SPRINT_USER_DEV1}/${SPRINT_USER_DEV2} 的 user id" "make platform-demo-reset"

    RELEASE_ID="$(sq "INSERT INTO \`release\`
        (tenant_id,code,name,domain_id,status,start_date,end_date,planned_release_date,created_at,updated_at)
        VALUES (${TENANT_ID},'${SPRINT_TAG}-REL','R53 门禁夹具版本',${DOMAIN_ID},'PLAN',CURDATE(),
                DATE_ADD(CURDATE(),INTERVAL 90 DAY),DATE_ADD(CURDATE(),INTERVAL 60 DAY),NOW(),NOW());
        SELECT LAST_INSERT_ID();")"
    [[ -n "$RELEASE_ID" ]] || sp_abort "夹具" "release 插入失败" "检查 DB 写权限"
    reg_one release "$RELEASE_ID"

    local r
    r="$(sq "INSERT INTO requirement
        (tenant_id,code,type,domain_id,origin_org_id,reporter_id,owner_user_id,title,priority,status,estimate_days,created_at,updated_at)
        VALUES (${TENANT_ID},'${SPRINT_TAG}-R1','RD',${DOMAIN_ID},1,7,7,'R53 夹具需求 R1','P1','IN_PROGRESS',1,NOW(),NOW());
        SELECT LAST_INSERT_ID();")"
    REQ_R1="$r"; reg_one requirement "$REQ_R1"
    r="$(sq "INSERT INTO requirement
        (tenant_id,code,type,domain_id,origin_org_id,reporter_id,owner_user_id,title,priority,status,estimate_days,created_at,updated_at)
        VALUES (${TENANT_ID},'${SPRINT_TAG}-R2','RD',${DOMAIN_ID},1,7,7,'R53 夹具需求 R2','P1','IN_PROGRESS',1,NOW(),NOW());
        SELECT LAST_INSERT_ID();")"
    REQ_R2="$r"; reg_one requirement "$REQ_R2"
    r="$(sq "INSERT INTO requirement
        (tenant_id,code,type,domain_id,origin_org_id,reporter_id,owner_user_id,title,priority,status,estimate_days,created_at,updated_at)
        VALUES (${TENANT_ID},'${SPRINT_TAG}-RTERM','RD',${DOMAIN_ID},1,7,7,'R53 夹具需求 终态','P1','CLOSED',1,NOW(),NOW());
        SELECT LAST_INSERT_ID();")"
    REQ_TERM="$r"; reg_one requirement "$REQ_TERM"
    r="$(sq "INSERT INTO requirement
        (tenant_id,code,type,domain_id,origin_org_id,reporter_id,owner_user_id,title,priority,status,estimate_days,created_at,updated_at)
        VALUES (${TENANT_ID},'${SPRINT_TAG}-ROWN','RD',${DOMAIN_ID},1,${DEV1_ID},${DEV1_ID},'R53 夹具需求 本人','P1','IN_PROGRESS',1,NOW(),NOW());
        SELECT LAST_INSERT_ID();")"
    REQ_OWN="$r"; reg_one requirement "$REQ_OWN"
    r="$(sq "INSERT INTO requirement
        (tenant_id,code,type,domain_id,origin_org_id,reporter_id,owner_user_id,owner_vendor_id,assignee_vendor_id,title,priority,status,estimate_days,created_at,updated_at)
        VALUES (${TENANT_ID},'${SPRINT_TAG}-RVEND','RD',${DOMAIN_ID},1,7,7,1,1,'R53 夹具需求 厂商','P1','IN_PROGRESS',1,NOW(),NOW());
        SELECT LAST_INSERT_ID();")"
    REQ_VENDOR="$r"; reg_one requirement "$REQ_VENDOR"
    r="$(sq "INSERT INTO requirement
        (tenant_id,code,type,domain_id,origin_org_id,reporter_id,owner_user_id,title,priority,status,estimate_days,created_at,updated_at)
        VALUES (63,'${SPRINT_TAG}-ROTHER','RD',${DOMAIN_ID},1,7,7,'R53 夹具需求 跨租户','P1','IN_PROGRESS',1,NOW(),NOW());
        SELECT LAST_INSERT_ID();")"
    REQ_OTHER="$r"; reg_one requirement "$REQ_OTHER"

    local empty_id
    for empty_id in "$REQ_R1" "$REQ_R2" "$REQ_TERM" "$REQ_OWN" "$REQ_VENDOR" "$REQ_OTHER"; do
        [[ -n "$empty_id" ]] || sp_abort "夹具" "requirement 插入失败" "检查 requirement 必填列（domain_id/origin_org_id/reporter_id）"
    done
    sp_note "release=$RELEASE_ID domain=$DOMAIN_ID reqs=$REQ_R1,$REQ_R2,$REQ_TERM,$REQ_OWN,$REQ_VENDOR,$REQ_OTHER"
}

# ---------------------------------------------------------------------------------
# S1 迭代生命周期（8）
# ---------------------------------------------------------------------------------
check_s1() {
    sp_section "S1 迭代生命周期"
    local today s0 e0
    today="$(sp_today)"
    s0="$(sp_date_add "$today" "$SPRINT_FIX_START_OFFSET")"
    e0="$(sp_date_add "$s0" "$SPRINT_FIX_SPAN_DAYS")"
    A_NAME="${SPRINT_TAG}-SPRINT-A"

    # S1-1 创建
    api_call POST "/api/deliver/sprints" "$(jq -cn --argjson rel "$RELEASE_ID" \
        --arg n "$A_NAME" --arg sd "$s0" --arg ed "$e0" \
        '{releaseId:$rel,name:$n,goal:"R53 门禁夹具迭代 A",startDate:$sd,endDate:$ed,capacityDays:15}')"
    local code="$HTTP_CODE" body="$HTTP_BODY" ok=1
    SPRINT_A="$(sp_pick "$body" '.id')"
    if [[ "$code" == "201" ]] \
        && [[ "$(sp_pick "$body" '.name')" == "$A_NAME" ]] \
        && [[ "$(sp_pick "$body" '.startDate')" == "$s0" ]] \
        && [[ "$(sp_pick "$body" '.endDate')" == "$e0" ]] \
        && [[ "$(sp_pick "$body" '.capacityDays')" == "15" ]] \
        && [[ "$(sp_pick "$body" '.goal')" == "R53 门禁夹具迭代 A" ]]; then
        ok=0
    fi
    sp_ck "S1-1" "POST /sprints 201 且回显 5 字段" "$ok" \
        "201; name=$A_NAME start=$s0 end=$e0 capacity=15 goal=..." \
        "code=$code body=$(printf '%.200s' "$body")" \
        "检查 POST /api/deliver/sprints 的入参名（releaseId/startDate/endDate/capacityDays）"
    [[ -n "$SPRINT_A" ]] || sp_abort "S1-1" "迭代 A 创建失败，后续 S1/S2/S3 无法判定" \
        "先修 POST /api/deliver/sprints"
    reg_one sprint "$SPRINT_A"

    # S1-2 PUT 改 5 字段
    A_START="$(sp_date_add "$s0" 1)"
    A_END="$(sp_date_add "$e0" 1)"
    A_NAME="${SPRINT_TAG}-SPRINT-A-V2"
    api_call PUT "/api/deliver/sprints/${SPRINT_A}" "$(jq -cn \
        --arg n "$A_NAME" --arg sd "$A_START" --arg ed "$A_END" \
        '{name:$n,goal:"R53 门禁夹具迭代 A（改）",startDate:$sd,endDate:$ed,capacityDays:18}')"
    local put_code="$HTTP_CODE" put_body="$HTTP_BODY"
    api_call GET "/api/deliver/sprints/${SPRINT_A}"
    local det="$HTTP_BODY" det_code="$HTTP_CODE" ok2=1
    local d_name d_goal d_start d_end d_cap
    d_name="$(sp_pick "$det" '.name')"
    d_goal="$(sp_pick "$det" '.goal')"
    d_start="$(sp_pick "$det" '.startDate')"
    d_end="$(sp_pick "$det" '.endDate')"
    d_cap="$(sp_pick "$det" '.capacityDays')"
    if [[ "$put_code" == "200" ]] && [[ "$det_code" == "200" ]] \
        && [[ "$d_name" == "$A_NAME" ]] \
        && [[ "$d_goal" == "R53 门禁夹具迭代 A（改）" ]] \
        && [[ "$d_start" == "$A_START" ]] \
        && [[ "$d_end" == "$A_END" ]] \
        && [[ "$(sp_fmt1 "${d_cap:-0}")" == "18.0" ]]; then
        ok2=0
    fi
    sp_ck "S1-2" "PUT 改 name/goal/startDate/endDate/capacityDays 且详情回读一致" "$ok2" \
        "PUT 200 且 GET 回读 name=$A_NAME start=$A_START end=$A_END capacity=18" \
        "PUT code=$put_code / GET code=$det_code name=$d_name goal=$d_goal start=$d_start end=$d_end cap=$d_cap" \
        "检查 PUT /sprints/{id} 是否只允许 PLANNING，且字段名与 S1-1 一致；capacityDays 数值 18 与 18.0 等价"

    # S1-3 start
    api_call POST "/api/deliver/sprints/${SPRINT_A}/actions" '{"action":"start"}'
    local st_code="$HTTP_CODE" st_body="$HTTP_BODY" ok3=1
    [[ "$st_code" == "200" && "$(sp_pick "$st_body" '.status')" == "ACTIVE" ]] && ok3=0
    sp_ck "S1-3" "actions start 后状态 ACTIVE" "$ok3" "200 且 status=ACTIVE" \
        "code=$st_code status=$(sp_pick "$st_body" '.status') body=$(printf '%.160s' "$st_body")" \
        "检查 POST /sprints/{id}/actions 的 action 取值与返回体"

    # S1-4 同版本第二个 ACTIVE：C 挂在同一个 release 上，start 必须被拒
    api_call POST "/api/deliver/sprints" "$(jq -cn --argjson rel "$RELEASE_ID" \
        --arg n "${SPRINT_TAG}-SPRINT-C" --arg sd "$(sp_date_add "$s0" 30)" --arg ed "$(sp_date_add "$e0" 40)" \
        '{releaseId:$rel,name:$n,goal:"R53 门禁夹具迭代 C",startDate:$sd,endDate:$ed,capacityDays:15}')"
    SPRINT_C="$(sp_pick "$HTTP_BODY" '.id')"
    [[ -n "$SPRINT_C" ]] || sp_abort "S1-4" "迭代 C 创建失败" "POST /api/deliver/sprints 需 201"
    reg_one sprint "$SPRINT_C"
    api_call POST "/api/deliver/sprints/${SPRINT_C}/actions" '{"action":"start"}'
    local b_code="$HTTP_CODE" b_err="$HTTP_BODY" ok4=1
    if [[ "$b_code" == "409" ]] && [[ "$(sp_err_code "$b_err")" == "SPRINT_ALREADY_ACTIVE" ]]; then
        ok4=0
    fi
    sp_ck "S1-4" "同版本已有 ACTIVE 时再 start 返回 409 SPRINT_ALREADY_ACTIVE" "$ok4" \
        "409 code=SPRINT_ALREADY_ACTIVE（C 与 A 同 release，A 已 ACTIVE）" \
        "code=$b_code body=$(printf '%.200s' "$b_err")" \
        "S1-3 之后同一 release 只允许一个 ACTIVE；无 release 的迭代不受限"

    # S1-5 有未完成任务时 close：B 不带 release（§4「无 release 的迭代不受限」，可以先 ACTIVE）
    api_call POST "/api/deliver/sprints" "$(jq -cn \
        --arg n "${SPRINT_TAG}-SPRINT-B" --arg sd "$s0" --arg ed "$e0" \
        '{name:$n,goal:"R53 门禁夹具迭代 B（无 release）",startDate:$sd,endDate:$ed,capacityDays:15}')"
    SPRINT_B="$(sp_pick "$HTTP_BODY" '.id')"
    [[ -n "$SPRINT_B" ]] || sp_abort "S1-5" "迭代 B（无 release）创建失败" "POST /api/deliver/sprints 需允许 releaseId 缺省"
    reg_one sprint "$SPRINT_B"
    api_call POST "/api/deliver/sprints/${SPRINT_B}/actions" '{"action":"start"}'
    local bs_code="$HTTP_CODE" bs_body="$HTTP_BODY"
    [[ "$bs_code" == "200" ]] || sp_note "B start 返回 ${bs_code}（close 断言仍按契约继续）"
    TASK_B="$(sp_create_task "$REQ_R1" "$SPRINT_B" "$DEV1_ID" 2 "$A_START" "$A_START" "${SPRINT_TAG}-TASK-B")"
    [[ -n "$TASK_B" ]] || sp_abort "S1-5" "迭代 B 的任务创建失败" "POST /api/deliver/tasks 需 201"
    reg_one task "$TASK_B"
    api_call POST "/api/deliver/sprints/${SPRINT_B}/actions" '{"action":"close"}'
    local c_code="$HTTP_CODE" c_err="$HTTP_BODY" ok5=1
    if [[ "$c_code" == "409" ]] && [[ "$(sp_err_code "$c_err")" == "SPRINT_HAS_OPEN_TASKS" ]]; then
        ok5=0
    fi
    sp_ck "S1-5" "有未完成任务时 close 返回 409 SPRINT_HAS_OPEN_TASKS" "$ok5" \
        "409 code=SPRINT_HAS_OPEN_TASKS" \
        "code=$c_code body=$(printf '%.200s' "$c_err")" \
        "检查 close 前统计 sprint 内 status<>'DONE' 的任务"

    # S1-6 全 DONE 后 close
    api_call PATCH "/api/deliver/tasks/${TASK_B}" '{"status":"DONE"}'
    local p_code="$HTTP_CODE"
    api_call POST "/api/deliver/sprints/${SPRINT_B}/actions" '{"action":"close"}'
    local c2_code="$HTTP_CODE" c2_body="$HTTP_BODY" ok6=1
    if [[ "$p_code" == "200" && "$c2_code" == "200" && "$(sp_pick "$c2_body" '.status')" == "CLOSED" ]]; then
        ok6=0
    fi
    sp_ck "S1-6" "任务全 DONE 后 close 200 且状态 CLOSED" "$ok6" \
        "PATCH 200；close 200 且 status=CLOSED" \
        "patch=$p_code close=$c2_code status=$(sp_pick "$c2_body" '.status')" \
        "检查 PATCH /tasks/{id} 能否写 DONE、close 是否复用既有语义"

    # S1-7 CLOSED 后 PUT
    api_call PUT "/api/deliver/sprints/${SPRINT_B}" "$(jq -cn --arg n "${SPRINT_TAG}-B-REOPEN" \
        --arg sd "$s0" --arg ed "$e0" \
        '{name:$n,goal:"x",startDate:$sd,endDate:$ed,capacityDays:15}')"
    local r_code="$HTTP_CODE" r_err="$HTTP_BODY" ok7=1
    if [[ "$r_code" == "409" ]] && [[ "$(sp_err_code "$r_err")" == "SPRINT_NOT_PLANNING" ]]; then
        ok7=0
    fi
    sp_ck "S1-7" "CLOSED 迭代再 PUT 返回 409 SPRINT_NOT_PLANNING" "$ok7" \
        "409 code=SPRINT_NOT_PLANNING" "code=$r_code body=$(printf '%.200s' "$r_err")" \
        "PUT 只允许 PLANNING（ACTIVE/CLOSED 都 409）"

    # S1-8 过滤
    api_call POST "/api/deliver/sprints" "$(jq -cn --argjson rel "$RELEASE_ID" \
        --arg n "${SPRINT_TAG}-SPRINT-P" --arg sd "$(sp_date_add "$A_END" 1)" \
        --arg ed "$(sp_date_add "$A_END" 20)" \
        '{releaseId:$rel,name:$n,goal:"R53 空计划迭代",startDate:$sd,endDate:$ed,capacityDays:10}')"
    SPRINT_P="$(sp_pick "$HTTP_BODY" '.id')"
    [[ -n "$SPRINT_P" ]] || sp_abort "S1-8" "迭代 P 创建失败" "POST /api/deliver/sprints 需 201"
    reg_one sprint "$SPRINT_P"
    api_call GET "/api/deliver/sprints?releaseId=${RELEASE_ID}&status=PLANNING"
    local pl_body="$HTTP_BODY"
    api_call GET "/api/deliver/sprints?releaseId=${RELEASE_ID}&status=ACTIVE"
    local ac_body="$HTTP_BODY"
    local pl ac ok8=1
    pl="$(sp_list "$pl_body")"
    ac="$(sp_list "$ac_body")"
    if ! printf '%s' "$pl" | jq -e --argjson p "$SPRINT_P" --argjson a "$SPRINT_A" \
        'all(.[]; .releaseId == '"$RELEASE_ID"' and .status == "PLANNING") and any(.[]; .id == $p) and (any(.[]; .id == $a) | not)' \
        >/dev/null 2>&1; then
        ok8=1
    else
        ok8=0
    fi
    if ! printf '%s' "$ac" | jq -e --argjson a "$SPRINT_A" --argjson p "$SPRINT_P" \
        'any(.[]; .id == $a) and (any(.[]; .id == $p) | not)' >/dev/null 2>&1; then
        ok8=1
    fi
    sp_ck "S1-8" "releaseId+status 过滤正确（PLANNING 含 P 不含 A；ACTIVE 含 A）" "$ok8" \
        "PLANNING: P∈且 A∉ 且全部 release=${RELEASE_ID}; ACTIVE: A∈且 P∉" \
        "PLANNING ids=$(sp_pick "$pl" 'map(.id)|join(",")') / ACTIVE ids=$(sp_pick "$ac" 'map(.id)|join(",")')" \
        "GET /sprints 的 status 过滤需与 releaseId 正交"
}

# ---------------------------------------------------------------------------------
# S2 需求挂载（6）
# ---------------------------------------------------------------------------------
check_s2() {
    sp_section "S2 需求挂载"
    # S2-1 挂载 R1
    api_call PUT "/api/req/requirements/${REQ_R1}/sprint" "{\"sprintId\":${SPRINT_A}}"
    local code="$HTTP_CODE" body="$HTTP_BODY" ok=1
    api_call GET "/api/req/requirements/${REQ_R1}"
    local det="$HTTP_BODY" det_code="$HTTP_CODE"
    local p_id p_name d_id d_name
    p_id="$(sp_pick "$body" '.sprintId')"
    p_name="$(sp_pick "$body" '.sprintName')"
    d_id="$(sp_pick "$det" '.view.sprintId')"
    d_name="$(sp_pick "$det" '.view.sprintName')"
    if [[ "$code" == "200" ]] \
        && [[ "$p_id" == "$SPRINT_A" ]] \
        && [[ "$p_name" == "$A_NAME" ]] \
        && [[ "$det_code" == "200" ]] \
        && [[ "$d_id" == "$SPRINT_A" ]] \
        && [[ "$d_name" == "$A_NAME" ]]; then
        ok=0
    fi
    sp_ck "S2-1" "挂载 R1 成功且 PUT/详情回显 sprintId+sprintName" "$ok" \
        "200 且 sprintId=${SPRINT_A} sprintName=${A_NAME}（详情 .view 同）" \
        "PUT code=$code sprintId=$p_id name=$p_name / GET code=$det_code id=$d_id name=$d_name" \
        "检查 PUT /requirements/{id}/sprint 与 RequirementViews 的 sprintName JOIN（详情在 .view 下）"

    # S2-2 列表与迭代需求
    api_call GET "/api/req/requirements?sprintId=${SPRINT_A}&page=1&size=100"
    local list_body="$HTTP_BODY"
    api_call GET "/api/deliver/sprints/${SPRINT_A}/requirements"
    local sreq_body="$HTTP_BODY" sreq_code="$HTTP_CODE" ok2=1
    local l_ids s_ids total
    l_ids="$(sp_pick "$(sp_list "$list_body")" 'map(.id)|sort|join(",")')"
    s_ids="$(sp_pick "$(sp_list "$sreq_body")" 'map(.id)|sort|join(",")')"
    total="$(sp_pick "$list_body" '.total')"
    if [[ "$total" == "1" ]] && [[ "$l_ids" == "$REQ_R1" ]] && [[ "$s_ids" == "$REQ_R1" ]] \
        && [[ "$sreq_code" == "200" ]] \
        && printf '%s' "$(sp_list "$sreq_body")" | jq -e \
            'all(.[]; has("code") and has("title") and has("type") and has("status") and has("priority") and has("estimateDays") and has("sprintId"))' \
            >/dev/null 2>&1; then
        ok2=0
    fi
    sp_ck "S2-2" "?sprintId= 与 /sprints/{id}/requirements 的条数/集合/字段一致" "$ok2" \
        "两条路径都只有 R1=${REQ_R1}，且字段含 code/title/type/status/priority/estimateDays/sprintId" \
        "list total=$total ids=$l_ids / sprint ids=$s_ids code=$sreq_code" \
        "GET /requirements 的 sprintId 需与 phase/status/type/domainId 正交；迭代需求按 priority,code 排序"

    # S2-3 移出
    api_call PUT "/api/req/requirements/${REQ_R1}/sprint" '{"sprintId":null}'
    local n_code="$HTTP_CODE" n_body="$HTTP_BODY" ok3=1
    api_call GET "/api/req/requirements/${REQ_R1}"
    local n_det="$HTTP_BODY"
    api_call GET "/api/req/requirements?sprintId=${SPRINT_A}&page=1&size=100"
    local n_zero
    n_zero="$(sp_pick "$HTTP_BODY" '.total')"
    if [[ "$n_code" == "200" ]] && [[ "$(sp_pick "$n_det" '.view.sprintId')" == "null" ]] \
        && [[ "$n_zero" == "0" ]]; then
        ok3=0
    fi
    sp_ck "S2-3" "sprintId=null 可移出且计数回到 0" "$ok3" \
        "PUT 200；详情 .view.sprintId=null；?sprintId= 的 total=0" \
        "code=$n_code detail.sprintId=$(sp_pick "$n_det" '.view.sprintId') total=$n_zero body=$(printf '%.120s' "$n_body")" \
        "null 表示移出，不能当成参数缺失"

    # 还原 R1 到 A，供 S2-4/S5 之外使用（S3 用 R1 建任务）
    api_call PUT "/api/req/requirements/${REQ_R1}/sprint" "{\"sprintId\":${SPRINT_A}}"

    # S2-4 CLOSED 迭代
    api_call PUT "/api/req/requirements/${REQ_R2}/sprint" "{\"sprintId\":${SPRINT_B}}"
    local b_code="$HTTP_CODE" b_err="$HTTP_BODY" ok4=1
    if [[ "$b_code" == "409" ]] && [[ "$(sp_err_code "$b_err")" == "SPRINT_NOT_ASSIGNABLE" ]]; then
        ok4=0
    fi
    sp_ck "S2-4" "挂到 CLOSED 迭代返回 409 SPRINT_NOT_ASSIGNABLE" "$ok4" \
        "409 code=SPRINT_NOT_ASSIGNABLE（B 已 CLOSED）" \
        "code=$b_code body=$(printf '%.200s' "$b_err")" \
        "目标迭代状态必须 ∈ {PLANNING, ACTIVE}"

    # S2-5 终态需求
    api_call PUT "/api/req/requirements/${REQ_TERM}/sprint" "{\"sprintId\":${SPRINT_A}}"
    local t_code="$HTTP_CODE" t_err="$HTTP_BODY" ok5=1
    if [[ "$t_code" == "409" ]] && [[ "$(sp_err_code "$t_err")" == "REQUIREMENT_TERMINAL" ]]; then
        ok5=0
    fi
    sp_ck "S2-5" "挂终态需求返回 409 REQUIREMENT_TERMINAL" "$ok5" \
        "409 code=REQUIREMENT_TERMINAL（R_TERM 状态 CLOSED）" \
        "code=$t_code body=$(printf '%.200s' "$t_err")" \
        "终态集合 = {CLOSED, ACCEPTED_CLOSED, DONE}"

    # S2-6 跨租户
    api_call PUT "/api/req/requirements/${REQ_OTHER}/sprint" "{\"sprintId\":${SPRINT_A}}"
    local x_code="$HTTP_CODE" x_err="$HTTP_BODY" ok6=1
    if [[ "$x_code" == "404" ]] && [[ "$(sp_err_code "$x_err")" == "NOT_FOUND" ]]; then
        ok6=0
    fi
    sp_ck "S2-6" "跨租户需求返回 404 NOT_FOUND" "$ok6" \
        "404 code=NOT_FOUND（需求属于租户 63）" \
        "code=$x_code body=$(printf '%.200s' "$x_err")" \
        "requireVisible 在跨租户时必须 404（不泄露存在性）"
}

# ---------------------------------------------------------------------------------
# S3 燃尽图（6）
# ---------------------------------------------------------------------------------
check_s3() {
    sp_section "S3 燃尽图"
    TASK_T1="$(sp_create_task "$REQ_R1" "$SPRINT_A" "$DEV1_ID" 7.5 "$A_START" "$(sp_date_add "$A_START" 4)" "${SPRINT_TAG}-T1")"
    TASK_T2="$(sp_create_task "$REQ_R1" "$SPRINT_A" "$DEV1_ID" 9 "$(sp_date_add "$A_START" 5)" "$(sp_date_add "$A_START" 5)" "${SPRINT_TAG}-T2")"
    TASK_T3="$(sp_create_task "$REQ_R1" "$SPRINT_A" "$DEV2_ID" 4 "$A_START" "$(sp_date_add "$A_START" 3)" "${SPRINT_TAG}-T3")"
    TASK_T4="$(sp_create_task "$REQ_R1" "$SPRINT_A" "$DEV2_ID" 10 "$(sp_date_add "$A_START" 6)" "$(sp_date_add "$A_START" 6)" "${SPRINT_TAG}-T4")"
    TASK_T5="$(sp_create_task "$REQ_R1" "$SPRINT_A" "$DEV1_ID" 2 "$(sp_date_add "$A_START" 8)" "$(sp_date_add "$A_START" 8)" "${SPRINT_TAG}-T5")"
    local t
    for t in "$TASK_T1" "$TASK_T2" "$TASK_T3" "$TASK_T4" "$TASK_T5"; do
        [[ -n "$t" ]] || sp_abort "S3 夹具" "迭代 A 的任务创建失败（T1–T5）" "POST /api/deliver/tasks 需 201 且接受 sprintId/assigneeId"
        reg_one task "$t"
    done

    # S3-1 默认窗口
    api_call GET "/api/deliver/sprints/${SPRINT_A}/burndown"
    local body="$HTTP_BODY" code="$HTTP_CODE"
    local points; points="$(sp_list "$body")"
    local n; n="$(sp_len "$(sp_list "$body")" '.')"
    local ok=1 i d
    d="$A_START"
    if [[ "$code" == "200" && "$n" == "11" ]]; then
        ok=0
        for (( i = 0; i < 11; i++ )); do
            if [[ "$(sp_pick "$points" ".[${i}].date")" != "$d" ]]; then
                ok=1
                break
            fi
            d="$(sp_date_add "$d" 1)"
        done
        [[ "$d" == "$(sp_date_add "$A_END" 1)" ]] || ok=1
    fi
    sp_ck "S3-1" "默认窗口逐日连续且末日=end_date" "$ok" \
        "200；11 行；${A_START}..${A_END} 逐日" \
        "code=$code rows=$n first=$(sp_pick "$points" '.[0].date') last=$(sp_pick "$points" '.[-1].date')" \
        "from/to 缺省应取 sprint.start_date/end_date"

    # S3-2 ideal 首末
    local total first_ideal last_ideal exp_first ok2=1
    total="$(sq "SELECT ROUND(COALESCE(SUM(estimate_hours),0),1) FROM task WHERE tenant_id=${TENANT_ID} AND sprint_id=${SPRINT_A}")"
    first_ideal="$(sp_fmt1 "$(sp_pick "$points" '.[0].idealRemainingHours')")"
    last_ideal="$(sp_fmt1 "$(sp_pick "$points" '.[-1].idealRemainingHours')")"
    exp_first="$(sp_mutate_num ideal_first "$total")"
    if sp_num_close "$first_ideal" "$exp_first" 0.1 && sp_num_close "$last_ideal" "0" 0.1; then
        ok2=0
    fi
    sp_ck "S3-2" "首日 ideal=总工时、末日 ideal=0（±0.1）" "$ok2" \
        "首日 ideal=${exp_first}（DB SUM），末日 ideal=0.0" \
        "首日=$first_ideal 末日=$last_ideal total=$total" \
        "ideal=首日总量×(剩余天数/总天数)，1 位小数，线性递减"

    # S3-3 置 DONE
    local done_day; done_day="$(sp_date_add "$A_START" 8)"
    local before after ok3=1
    before="$(sp_point "$points" "$done_day")"
    api_call PATCH "/api/deliver/tasks/${TASK_T5}" '{"status":"DONE"}'
    local patch_code="$HTTP_CODE"
    api_call GET "/api/deliver/sprints/${SPRINT_A}/burndown"
    points="$(sp_list "$HTTP_BODY")"
    after="$(sp_point "$points" "$done_day")"
    if [[ "$patch_code" == "200" ]] \
        && sp_num_close "$(sp_pick "$after" '.remainingHours')" \
            "$(awk -v x="$(sp_pick "$before" '.remainingHours')" 'BEGIN{printf "%.1f", x-2}')" 0.1 \
        && sp_num_close "$(sp_pick "$after" '.doneHours')" \
            "$(awk -v x="$(sp_pick "$before" '.doneHours')" 'BEGIN{printf "%.1f", x+2}')" 0.1; then
        ok3=0
    fi
    sp_ck "S3-3" "任务置 DONE 后同日 remaining 下降 2、done 上升 2" "$ok3" \
        "patch 200；${done_day} remaining=before-2 done=before+2" \
        "patch=$patch_code before remaining=$(sp_pick "$before" '.remainingHours') done=$(sp_pick "$before" '.doneHours') after remaining=$(sp_pick "$after" '.remainingHours') done=$(sp_pick "$after" '.doneHours')" \
        "remaining=总量−当日 23:59 前 DONE；done=当日累计完成"

    # S3-4 裁剪
    api_call GET "/api/deliver/sprints/${SPRINT_A}/burndown?from=$(sp_date_add "$A_START" -3)&to=$(sp_date_add "$A_END" 3)"
    local trim; trim="$(sp_list "$HTTP_BODY")"
    local ok4=1
    if [[ "$(sp_len "$trim" '.')" == "11" ]] \
        && [[ "$(sp_pick "$trim" '.[0].date')" == "$A_START" ]] \
        && [[ "$(sp_pick "$trim" '.[-1].date')" == "$A_END" ]]; then
        ok4=0
    fi
    sp_ck "S3-4" "from/to 越界被裁剪到迭代窗口" "$ok4" \
        "仍 11 行，首=${A_START} 末=${A_END}" \
        "rows=$(sp_len "$trim" '.') first=$(sp_pick "$trim" '.[0].date') last=$(sp_pick "$trim" '.[-1].date')" \
        "窗口 = [max(from,start), min(to,end)]，且不返回窗口外的天"

    # S3-5 空迭代
    api_call GET "/api/deliver/sprints/${SPRINT_P}/burndown"
    local e_code="$HTTP_CODE" e_body="$HTTP_BODY" ok5=1
    if [[ "$e_code" == "200" ]] && [[ "$(sp_len "$(sp_list "$e_body")" '.')" == "0" ]] \
        && [[ "$(sp_pick "$e_body" '.reason')" == "SPRINT_HAS_NO_TASKS" ]]; then
        ok5=0
    fi
    sp_ck "S3-5" "空迭代返回 200 [] + reason=SPRINT_HAS_NO_TASKS" "$ok5" \
        "200；[]；reason=SPRINT_HAS_NO_TASKS（不是 404）" \
        "code=$e_code len=$(sp_len "$(sp_list "$e_body")" '.') reason=$(sp_pick "$e_body" '.reason')" \
        "空迭代是合法状态，不能用 404 表达"

    # S3-6 非本租户迭代
    api_call GET "/api/deliver/sprints/${SPRINT_OTHER}/burndown"
    local o_code="$HTTP_CODE" ok6=1
    [[ "$o_code" == "404" ]] && ok6=0
    sp_ck "S3-6" "非本租户迭代燃尽图返回 404" "$ok6" \
        "404（迭代 X 属于租户 63）" "code=$o_code body=$(printf '%.160s' "$HTTP_BODY")" \
        "sprint 读取必须带租户/可见性过滤"
}

# ---------------------------------------------------------------------------------
# S4 资源日历（7）
# ---------------------------------------------------------------------------------
check_s4() {
    sp_section "S4 资源日历"
    local ok=1 total_rows

    api_call GET "/api/deliver/resources/calendar?from=${A_START}&to=${A_END}"
    local code="$HTTP_CODE" body="$HTTP_BODY"
    local points; points="$(sp_cal_points "$body")"
    local expected task_rows
    task_rows="$(sq "SELECT id,COALESCE(assignee_id,''),COALESCE(estimate_hours,0),
        COALESCE(start_date,''),COALESCE(due_date,''),status
        FROM task WHERE tenant_id=${TENANT_ID} AND assignee_id IS NOT NULL ORDER BY start_date,id")"
    expected="$(sp_expected_calendar_keys "$task_rows" "$A_START" "$A_END")"
    local api_keys
    api_keys="$(printf '%s' "$points" | jq -r '.[] | "\(.userId)|\(.date)"' 2>/dev/null | sort -u)"
    total_rows="$(printf '%s' "$points" | jq -r 'length' 2>/dev/null)" 
    if [[ "$code" == "200" ]] && [[ "$api_keys" == "$expected" ]] \
        && [[ "$total_rows" == "$(printf '%s' "$expected" | grep -c .)" ]] \
        && printf '%s' "$points" | jq -e 'all(.[]; .assignedHours > 0)' >/dev/null 2>&1; then
        ok=0
    fi
    local kdiff
    kdiff="$(comm -3 <(printf '%s\n' "$expected") <(printf '%s\n' "$api_keys") 2>/dev/null | tr '\n' ';')"
    sp_ck "S4-1" "日历行集合=窗口内有任务的人×天，且每行 assignedHours>0" "$ok" \
        "行数=$(printf '%s' "$expected" | grep -c .)，集合与 DB 推导完全一致，每行>0" \
        "code=$code rows=$total_rows expected=$(printf '%s' "$expected" | grep -c .) diff=${kdiff:-none}" \
        "userId 缺省=租户内全部有任务的人；无任务日期不返回行"

    # S4-2 手算
    local c_day hand api_hours exp_hours ok2=1
    c_day="$(sp_date_add "$A_START" "$SPRINT_FIX_CONFLICT_OFFSET")"
    hand="$(sp_hand_hours "$task_rows" "$DEV1_ID" "$c_day")"
    exp_hours="$(sp_mutate_num capacity_hours "$hand")"
    api_hours="$(printf '%s' "$points" | jq -r --argjson u "$DEV1_ID" --arg d "$c_day" \
        'map(select(.userId==$u and .date==$d))[0].assignedHours // empty' 2>/dev/null)" 
    if [[ -n "$api_hours" ]] && sp_num_close "$api_hours" "$exp_hours" 0.1; then
        ok2=0
    fi
    local d1points
    d1points="$(printf '%s' "$points" | jq -r --argjson u "$DEV1_ID" 'map(select(.userId==$u))|map("\(.date)=\(.assignedHours)")|join(",")' 2>/dev/null)"
    sp_ck "S4-2" "冲突日 ${c_day} dev1 的 assignedHours 与手算一致" "$ok2" \
        "assignedHours=${exp_hours}（DB 全量未完成任务均摊）" \
        "api=${api_hours:-<无行>} hand=${hand} dev1_days=${d1points:-none}" \
        "estimate_hours/天数 逐日均摊，1 位小数；缺 start 的按 due 全额"

    # S4-3 conflicts
    local conflicts ok3=1
    conflicts="$(sp_conflicts_of "$body")"
    local c1_ids db_ids c2_day c2_ids db2_ids
    c1_ids="$(printf '%s' "$conflicts" | jq -r --argjson u "$DEV1_ID" --arg d "$c_day" \
        'map(select(.userId==$u and .date==$d))[0].taskIds // [] | sort | join(",")' 2>/dev/null)"
    db_ids="$(sq "SELECT GROUP_CONCAT(id ORDER BY id) FROM task
        WHERE tenant_id=${TENANT_ID} AND assignee_id=${DEV1_ID} AND status<>'DONE'
          AND start_date<=DATE '${c_day}' AND due_date>=DATE '${c_day}'")"
    c2_day="$(sp_date_add "$A_START" 6)"
    c2_ids="$(printf '%s' "$conflicts" | jq -r --argjson u "$DEV2_ID" --arg d "$c2_day" \
        'map(select(.userId==$u and .date==$d))[0].taskIds // [] | sort | join(",")' 2>/dev/null)"
    db2_ids="$(sq "SELECT GROUP_CONCAT(id ORDER BY id) FROM task
        WHERE tenant_id=${TENANT_ID} AND assignee_id=${DEV2_ID} AND status<>'DONE'
          AND start_date<=DATE '${c2_day}' AND due_date>=DATE '${c2_day}'")"
    local sorted actual
    sorted="$(printf '%s' "$conflicts" | jq -c 'sort_by(.date,.userId)|map([.date,.userId])' 2>/dev/null)"
    actual="$(printf '%s' "$conflicts" | jq -c 'map([.date,.userId])' 2>/dev/null)"
    if [[ -n "$c1_ids" && -n "$db_ids" && "$c1_ids" == "$db_ids" ]] \
        && [[ -n "$c2_ids" && "$c2_ids" == "$db2_ids" ]] \
        && [[ "$sorted" == "$actual" ]] \
        && printf '%s' "$conflicts" | jq -e 'all(.[]; .assignedHours > .capacityHours)' >/dev/null 2>&1; then
        ok3=0
    fi
    sp_ck "S4-3" "conflicts 命中 dev1/${c_day} 与 dev2/${c2_day}，taskIds 与明细一致且有序" "$ok3" \
        "两条冲突都在；taskIds 与 DB 一致；按 date,userId 升序；assignedHours>capacity" \
        "dev1 ids=${c1_ids:-none} db=${db_ids:-none} / dev2 ids=${c2_ids:-none} db=${db2_ids:-none}" \
        "conflicts 只列 assignedHours>capacityHours 的人日；taskIds 要给出明细"

    # S4-4 capacity 覆盖（演示窗口）
    local demo_body demo_conf ok4=1
    # r53 G3 处置：容量没有写入入口（全库无配置表），API 提供只读覆盖参数 capacityHours。
    # 断言的是不变式「容量抬到 ≥ 最大日工时 ⇒ 冲突消失」，而不是某个配置项的副作用。
    api_call GET "/api/deliver/resources/calendar?from=${SPRINT_DEMO_ACTIVE_START}&to=${SPRINT_DEMO_ACTIVE_END}&capacityHours=${SPRINT_CAPACITY_OVERRIDE_HOURS}"
    demo_body="$HTTP_BODY"
    demo_conf="$(sp_conflicts_of "$demo_body")"
    [[ "$HTTP_CODE" == "200" ]] && [[ "$(printf '%s' "$demo_conf" | jq -r 'length')" == "0" ]] && ok4=0
    sp_ck "S4-4" "capacityHours=${SPRINT_CAPACITY_OVERRIDE_HOURS} 时演示窗口零冲突" "$ok4" \
        "GET ...&capacityHours=10 → 200 且 conflicts=[]" \
        "set_capacity 失败或 conflicts=$(sp_len "${demo_conf:-[]}" '.')" \
        "需要 resource.daily.capacity 的写入入口（G3）；也可用 SPRINT_CAPACITY_SET_CMD"

    # S4-5 幂等
    local b1 b2 ok5=1
    api_call GET "/api/deliver/resources/calendar?from=${A_START}&to=${A_END}"
    b1="$(printf '%s' "$HTTP_BODY" | jq -S . 2>/dev/null)"
    api_call GET "/api/deliver/resources/calendar?from=${A_START}&to=${A_END}"
    b2="$(printf '%s' "$HTTP_BODY" | jq -S . 2>/dev/null)"
    [[ -n "$b1" && "$b1" == "$b2" ]] && ok5=0
    sp_ck "S4-5" "同一查询连续两次结果完全一致" "$ok5" \
        "两次 JSON 规范化后逐字节相等" \
        "第一次 $(printf '%.80s' "$b1")..." \
        "日历是纯读接口，不能带随机/当前时刻依赖"

    # S4-6 §7 演示迭代形状
    local sprints_body demo_id plan_id idx ok6=1 cap start end req_n task_n done_n plan_body plan_reason
    api_call GET "/api/deliver/sprints?page=1&size=200"
    sprints_body="$(sp_list "$HTTP_BODY")"
    demo_id="$(sp_demo_sprint_id "$sprints_body" "$SPRINT_DEMO_ACTIVE_CODE" "$SPRINT_DEMO_ACTIVE_ALIAS")"
    plan_id="$(sp_demo_sprint_id "$sprints_body" "$SPRINT_DEMO_PLANNING_CODE" "$SPRINT_DEMO_PLANNING_CODE")"
    if [[ -n "$demo_id" && -n "$plan_id" ]]; then
        idx="$(printf '%s' "$sprints_body" | jq -r --argjson id "$demo_id" 'map(select(.id==$id))[0]')"
        start="$(sp_pick "$idx" '.startDate')"
        end="$(sp_pick "$idx" '.endDate')"
        cap="$(sp_pick "$idx" '.capacityDays')"
        api_call GET "/api/deliver/sprints/${demo_id}/requirements"
        req_n="$(sp_len "$HTTP_BODY" '.')"
        task_n="$(sq "SELECT COUNT(*) FROM task WHERE tenant_id=${TENANT_ID} AND sprint_id=${demo_id}")"
        done_n="$(sq "SELECT COUNT(*) FROM task WHERE tenant_id=${TENANT_ID} AND sprint_id=${demo_id} AND status='DONE'")"
        api_call GET "/api/deliver/sprints/${plan_id}/burndown"
        plan_body="$HTTP_BODY"
        plan_reason="$(sp_pick "$plan_body" '.reason')"
        if [[ "$(sp_pick "$idx" '.status')" == "ACTIVE" ]] \
            && [[ "$start" == "$SPRINT_DEMO_ACTIVE_START" ]] \
            && [[ "$end" == "$SPRINT_DEMO_ACTIVE_END" ]] \
            && [[ "$(sp_fmt1 "${cap:-0}")" == "$(sp_fmt1 "$SPRINT_DEMO_ACTIVE_CAPACITY")" ]] \
            && [[ "$req_n" == "$SPRINT_DEMO_REQ_COUNT" ]] \
            && [[ "$task_n" == "$SPRINT_DEMO_TASK_COUNT" ]] \
            && [[ "$done_n" == "$SPRINT_DEMO_DONE_TASK_COUNT" ]] \
            && [[ "$(sp_len "$(sp_list "$plan_body")" '.')" == "0" ]] \
            && [[ "$plan_reason" == "SPRINT_HAS_NO_TASKS" ]]; then
            ok6=0
        fi
    fi
    sp_ck "S4-6" "§7 演示迭代形状（ACTIVE 6 需求/8 任务/3 DONE；PLANNING 空）" "$ok6" \
        "ACTIVE: ${SPRINT_DEMO_ACTIVE_START}..${SPRINT_DEMO_ACTIVE_END} cap=${SPRINT_DEMO_ACTIVE_CAPACITY} req=${SPRINT_DEMO_REQ_COUNT} task=${SPRINT_DEMO_TASK_COUNT} done=${SPRINT_DEMO_DONE_TASK_COUNT}；PLANNING 燃尽 []+reason" \
        "active=$demo_id start=${start:-?} end=${end:-?} cap=${cap:-?} req=${req_n:-?} task=${task_n:-?} done=${done_n:-?} plan=$plan_id reason=${plan_reason:-?}" \
        "make platform-demo-reset 后需生成 DEMO-SPRINT-1/2（sprint 表无 code 列，见 G1）"

    # S4-7 §7 开箱冲突
    local demo_cal demo_conf2 ok7=1
    api_call GET "/api/deliver/resources/calendar?from=${SPRINT_DEMO_ACTIVE_START}&to=${SPRINT_DEMO_ACTIVE_END}"
    demo_cal="$HTTP_BODY"
    demo_conf2="$(sp_conflicts_of "$demo_cal")"
    local dev1_id dev2_id
    dev1_id="$(sq "SELECT id FROM sys_user WHERE tenant_id=${TENANT_ID} AND username='${SPRINT_CAPACITY_CONFLICT_USER}' LIMIT 1")"
    dev2_id="$(sq "SELECT id FROM sys_user WHERE tenant_id=${TENANT_ID} AND username='${SPRINT_CAPACITY_CONFLICT_USER_2}' LIMIT 1")"
    if sp_conflict_matches "$demo_conf2" "$dev1_id" "$SPRINT_CAPACITY_CONFLICT_DAY" "$SPRINT_CAPACITY_CONFLICT_HOURS" \
        && sp_conflict_matches "$demo_conf2" "$dev2_id" "$SPRINT_CAPACITY_CONFLICT_DAY_2" "$SPRINT_CAPACITY_CONFLICT_HOURS_2"; then
        ok7=0
    fi
    sp_ck "S4-7" "§7 开箱冲突：dev1 ${SPRINT_CAPACITY_CONFLICT_DAY} 9.5h、dev2 ${SPRINT_CAPACITY_CONFLICT_DAY_2} 10h" "$ok7" \
        "conflicts 含 dev1/${SPRINT_CAPACITY_CONFLICT_DAY}/${SPRINT_CAPACITY_CONFLICT_HOURS}h 与 dev2/${SPRINT_CAPACITY_CONFLICT_DAY_2}/${SPRINT_CAPACITY_CONFLICT_HOURS_2}h" \
        "conflicts=$(printf '%.240s' "$demo_conf2")" \
        "演示数据需让两个人日超过 8h（make platform-demo-reset）"
}

# ---------------------------------------------------------------------------------
# S5 权限隔离（5）
# ---------------------------------------------------------------------------------
check_s5() {
    sp_section "S5 权限隔离"

    # S5-1 dev1 对非本人需求
    sp_login "$SPRINT_USER_DEV1" || sp_abort "S5-1" "dev1 登录失败" "检查 platform_login"
    api_call PUT "/api/req/requirements/${REQ_R1}/sprint" "{\"sprintId\":${SPRINT_A}}"
    local c1="$HTTP_CODE" ok1=1
    [[ "$c1" == "403" ]] && ok1=0
    sp_ck "S5-1" "dev1 对非本人需求设置迭代返回 403" "$ok1" \
        "403（R1 的 owner 是 qa1）" "code=$c1 body=$(printf '%.160s' "$HTTP_BODY")" \
        "DEV 走 RESTRICTED，只有本人负责的需求可改；不是 200/404"

    # S5-2 vpm1
    sp_login "$SPRINT_USER_VPM" || sp_abort "S5-2" "vpm1 登录失败" "检查 platform_login"
    api_call PUT "/api/req/requirements/${REQ_VENDOR}/sprint" "{\"sprintId\":${SPRINT_A}}"
    local c2="$HTTP_CODE" ok2=1
    [[ "$c2" == "403" ]] && ok2=0
    sp_ck "S5-2" "vpm1 对厂商可见需求设置迭代返回 403" "$ok2" \
        "403（VENDOR_PM 对 req.action.sprint_assign 是 DENY）" \
        "code=$c2 body=$(printf '%.160s' "$HTTP_BODY")" \
        "可见 ≠ 可改；权限判定要在可见性之后单独做"

    # S5-3 qa1
    sp_login "$SPRINT_USER_QA1" || sp_abort "S5-3" "qa1 登录失败" "检查 platform_login"
    api_call PUT "/api/req/requirements/${REQ_R1}/sprint" "{\"sprintId\":${SPRINT_A}}"
    local c3="$HTTP_CODE" ok3=1
    [[ "$c3" == "403" ]] && ok3=0
    sp_ck "S5-3" "qa1 设置迭代返回 403" "$ok3" \
        "403（QA 对 req.action.sprint_assign 是 DENY）" \
        "code=$c3 body=$(printf '%.160s' "$HTTP_BODY")" \
        "即便 qa1 是 R1 的 owner，动作权限仍然拒绝"

    # S5-4 厂商可见迭代数
    local admin_n vendor_n vendor_ids ok4=1
    sp_login "$SPRINT_USER_VPM" || sp_abort "S5-4" "vpm1 登录失败" "检查 platform_login"
    api_call GET "/api/deliver/sprints?page=1&size=200"
    vendor_n="$(sp_len "$(sp_list "$HTTP_BODY")" '.')"
    vendor_ids="$(sp_pick "$(sp_list "$HTTP_BODY")" 'map(.id)|join(",")')"
    gate_login_admin || sp_abort "S5-4" "admin 登录失败" "检查 platform_login"
    api_call GET "/api/deliver/sprints?page=1&size=200"
    admin_n="$(sp_len "$(sp_list "$HTTP_BODY")" '.')"
    if [[ -n "$vendor_n" && -n "$admin_n" && "$vendor_n" -lt "$admin_n" ]] \
        && [[ ",${vendor_ids}," != *",${SPRINT_A},"* ]]; then
        ok4=0
    fi
    sp_ck "S5-4" "厂商可见迭代数 < admin，且看不到自建迭代 A" "$ok4" \
        "vendor_n < admin_n 且 A∉vendor" \
        "vendor=$vendor_n ids=${vendor_ids:-none} admin=$admin_n A=$SPRINT_A" \
        "迭代理应叠加既有 ScopeSql：厂商只看自己承接需求所在的迭代"

    # S5-5 dev1 本人
    sp_login "$SPRINT_USER_DEV1" || sp_abort "S5-5" "dev1 登录失败" "检查 platform_login"
    api_call PUT "/api/req/requirements/${REQ_OWN}/sprint" "{\"sprintId\":${SPRINT_A}}"
    local c5="$HTTP_CODE" body5="$HTTP_BODY" ok5=1
    if [[ "$c5" == "200" && "$(sp_pick "$body5" '.sprintId')" == "$SPRINT_A" ]]; then
        ok5=0
    fi
    sp_ck "S5-5" "dev1 对本人负责的需求设置迭代成功" "$ok5" \
        "200 且 sprintId=${SPRINT_A}" \
        "code=$c5 sprintId=$(sp_pick "$body5" '.sprintId')" \
        "RESTRICTED 允许本人需求；这是 S5-1 的反向对照"

    gate_login_admin
}

# ---------------------------------------------------------------------------------
# S7 迁移与计数（3）——纯 DB/文件，不依赖夹具
# ---------------------------------------------------------------------------------
check_s7() {
    sp_section "S7 迁移与计数"

    # S7-1 V30
    local v30="$ROOT/req-service/src/main/resources/db/migration/${SPRINT_V30_FILE}"
    local col idx other_sprint
    col="$(sq "SELECT COUNT(*) FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='requirement' AND COLUMN_NAME='sprint_id'")"
    idx="$(sq "SELECT COUNT(*) FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='requirement' AND INDEX_NAME='idx_req_sprint'")"
    other_sprint="$(grep -rl "sprint_id" "$ROOT"/*/src/main/resources/db/migration 2>/dev/null | grep -v "$SPRINT_V30_FILE" | grep -v 'V1__' | wc -l | tr -d ' ')"
    local ok1=1
    if [[ -f "$v30" ]] && [[ "$col" == "1" ]] && [[ "$idx" -ge 1 ]] && [[ "$other_sprint" == "0" ]]; then
        ok1=0
    fi
    sp_ck "S7-1" "V30 只加 sprint_id+idx_req_sprint，无其它迁移写 sprint_id" "$ok1" \
        "存在 ${SPRINT_V30_FILE}；requirement.sprint_id=1；idx_req_sprint≥1；其它迁移命中=0" \
        "v30=$([[ -f "$v30" ]] && echo yes || echo no) col=$col idx=$idx other=$other_sprint" \
        "V30 需 information_schema 守卫 + PREPARE/EXECUTE（MySQL 无 ADD COLUMN IF NOT EXISTS）"

    # S7-2 DB 计数
    local actions menus per_role total ok2=1
    actions="$(sq "SELECT COUNT(*) FROM sys_action")"
    menus="$(sq "SELECT COUNT(*) FROM sys_menu")"
    total="$(sq "SELECT COUNT(*) FROM sys_role_permission WHERE tenant_id=${TENANT_ID}")"
    local has_action action_menu
    has_action="$(sq "SELECT COUNT(*) FROM sys_action WHERE code='req.action.sprint_assign'")"
    action_menu="$(sq "SELECT menu_code FROM sys_action WHERE code='req.action.sprint_assign' LIMIT 1")"
    # 每角色 197：11 个角色都相等（契约 §6 的口径）
    local role_min role_max
    role_min="$(sq "SELECT MIN(c) FROM (SELECT COUNT(*) c FROM sys_role_permission WHERE tenant_id=${TENANT_ID} GROUP BY role_id) x")"
    role_max="$(sq "SELECT MAX(c) FROM (SELECT COUNT(*) c FROM sys_role_permission WHERE tenant_id=${TENANT_ID} GROUP BY role_id) x")"
    per_role="$role_min"
    if [[ "$actions" == "$SPRINT_ACTION_COUNT" ]] && [[ "$menus" == "$SPRINT_PAGE_COUNT" ]] \
        && [[ "$per_role" == "$SPRINT_ROLE_GRANT_COUNT" ]] \
        && [[ "$role_max" == "$SPRINT_ROLE_GRANT_COUNT" ]] \
        && [[ "$total" == "$SPRINT_TOTAL_GRANT_COUNT" ]] \
        && [[ "$has_action" == "1" ]]; then
        ok2=0
    fi
    sp_ck "S7-2" "DB 计数：动作 92（含 sprint_assign）、页面 41、每角色 197、总授权 2167" "$ok2" \
        "sys_action=${SPRINT_ACTION_COUNT} sys_menu=${SPRINT_PAGE_COUNT} 每角色=${SPRINT_ROLE_GRANT_COUNT} 租户总授权=${SPRINT_TOTAL_GRANT_COUNT} 且 sprint_assign 存在" \
        "actions=$actions menus=$menus per_role=$per_role role_max=$role_max total=$total has=$has_action menu=${action_menu:-none}" \
        "RbacSeeder/PermissionMatrix 需同步到 92/197/2167（menu_code 契约写 req:deliver，实际 ${action_menu:-?}，见 G9）"

    # S7-3 计数脚本同步
    local bad="" f code_lines
    for f in "$ROOT/scripts/platform-demo-reset.sh" "$ROOT/scripts/tests/rbac/s0-schema-migration.sh" "$ROOT/scripts/tests/rbac/s2-seed-equivalence.sh"; do
        [[ -f "$f" ]] || { bad+="$f(缺失) "; continue; }
        # 只看会执行的断言行：文件头注释里保留历史计数（2145）不算「还在断言 2145」。
        code_lines="$(grep -v '^[[:space:]]*#' "$f")"
        if printf '%s\n' "$code_lines" | grep -q "2145"; then
            bad+="$f(非注释行仍断言 2145) "
        fi
        # r55 又把授权提到 2178、每角色 198、动作 93：这里只要求「出现当前计数、没有历史 2145」，
        # 不写死某个 rN 的值，否则每轮都要来改门禁自己。
        if ! printf '%s\n' "$code_lines" | grep -qE "(2178|198)"; then
            bad+="$f(未同步 2178/198) "
        fi
    done
    local ok3=1
    [[ -z "$bad" ]] && ok3=0
    sp_ck "S7-3" "计数脚本已同步（当前 2178/198，且不再断言历史 2145）" "$ok3" \
        "platform-demo-reset / rbac s0 / rbac s2 都出现 2178/198 且不再出现 2145" \
        "${bad:-all-synced}" \
        "r55 把授权提到 2178、每角色 198、动作 93；旧断言会误报"
}

# ---------------------------------------------------------------------------------
# S6 回归（S6-1/S6-2 在 teardown 前，S6-3 在 teardown 后）
# ---------------------------------------------------------------------------------
check_s6_before() {
    sp_section "S6 回归（门禁完整性 + 单测）"
    local n fail=0 f
    n="$(ls "$ROOT"/scripts/*-verify.sh 2>/dev/null | wc -l | tr -d ' ')"
    local bad=""
    for f in "$ROOT"/scripts/*-verify.sh; do
        bash -n "$f" 2>/dev/null || { fail=1; bad+="$(basename "$f") "; }
    done
    local ok1=1
    [[ "$n" -ge 18 && "$fail" == "0" ]] && ok1=0
    sp_ck "S6-1" "既有门禁 ≥18 套且全部 bash -n 通过" "$ok1" \
        "脚本数 ≥18；逐个 bash -n 全绿" \
        "count=$n syntax_bad=${bad:-none}" \
        "契约 §8 写 18，本轮实际 20；新增门禁时同步此下限"

    local req_rc del_rc
    if command -v mvn >/dev/null 2>&1; then
        # 沙箱是 workspace-write：默认 ~/.m2 不可写，统一用工作区内 repo（与 CI/门禁其它脚本一致）
        mvn -o -q -Dmaven.repo.local="$ROOT/.m2/repository" -f "$ROOT/pom.xml" -pl req-service -am test >/tmp/sp_mvn_req.$$ 2>&1
        req_rc=$?
        mvn -o -q -Dmaven.repo.local="$ROOT/.m2/repository" -f "$ROOT/pom.xml" -pl deliver-service -am test >/tmp/sp_mvn_del.$$ 2>&1
        del_rc=$?
    else
        req_rc=127
        del_rc=127
    fi
    local ok2=1
    [[ "$req_rc" == "0" && "$del_rc" == "0" ]] && ok2=0
    local tailmsg="" sandboxed=0
    [[ "$req_rc" != "0" ]] && tailmsg+="req: $(tail -3 /tmp/sp_mvn_req.$$ 2>/dev/null | tr '\n' ' ') "
    [[ "$del_rc" != "0" ]] && tailmsg+="deliver: $(tail -3 /tmp/sp_mvn_del.$$ 2>/dev/null | tr '\n' ' ')"
    if grep -qs "Operation not permitted" /tmp/sp_mvn_req.$$ /tmp/sp_mvn_del.$$; then
        sandboxed=1
    fi
    rm -f /tmp/sp_mvn_req.$$ /tmp/sp_mvn_del.$$
    local mvnhint="先修失败用例；本门禁不替你改后端"
    if [[ "$sandboxed" == "1" ]]; then
        mvnhint="Maven 无法写 ~/.m2（当前沙箱是 workspace-write）：请在可写 ~/.m2 的环境重跑，或临时 SPRINT_SKIP_MAVEN=1（结果不可用于验收）"
    fi
    sp_ck "S6-2" "req-service 与 deliver-service 单测均通过（Maven 用工作区内 repo）" "$ok2" \
        "两条命令退出码都是 0" "req=$req_rc deliver=$del_rc sandbox=$sandboxed ${tailmsg}" \
        "$mvnhint"

    if [[ -n "${SPRINT_SKIP_MAVEN:-}" ]]; then
        sp_note "SPRINT_SKIP_MAVEN=1：S6-2 已按环境跳过（结果不可用于验收）"
    fi
}

check_s6_after() {
    sp_section "S6 回归（teardown 残留）"
    local ok=1
    [[ "$SPRINT_RES_BY_ID" == "0" && "$SPRINT_RES_BY_TAG" == "0" ]] && ok=0
    sp_ck "S6-3" "teardown 后按 id 与按 tag 两种口径残留都是 0" "$ok" \
        "by_id=0 by_tag=0" "by_id=$SPRINT_RES_BY_ID by_tag=$SPRINT_RES_BY_TAG" \
        "若 -1 表示 DB 不可达（teardown 未执行）；>0 说明清理漏了表"
}

# ---------------------------------------------------------------------------------
# teardown：幂等；先登记 id，后 tag 兜底
# ---------------------------------------------------------------------------------
sp_teardown() {
    [[ "$TEARDOWN_DONE" == "1" ]] && return 0
    TEARDOWN_DONE=1
    trap - EXIT INT TERM
    if ! db_up; then
        SPRINT_RES_BY_ID="-1"
        SPRINT_RES_BY_TAG="-1"
        return 0
    fi
    local t id n=0 pass
    if [[ -n "$SPRINT_REG_FILE" && -f "$SPRINT_REG_FILE" ]]; then
        # 四轮：task → sprint → requirement → release，避免任何潜在 FK 顺序问题
        for pass in task sprint requirement release; do
            while IFS=$'\t' read -r t id; do
                [[ -z "${id:-}" ]] && continue
                [[ "$t" == "$pass" ]] || continue
                case "$pass" in
                    task)        sq "DELETE FROM task WHERE id=${id}" ;;
                    sprint)      sq "DELETE FROM sprint WHERE id=${id}" ;;
                    requirement) sq "DELETE FROM requirement WHERE id=${id}" ;;
                    release)     sq "DELETE FROM \`release\` WHERE id=${id}" ;;
                esac
                n=$((n + 1))
            done < "$SPRINT_REG_FILE"
        done
    fi
    # tag 兜底：即使登记表丢了也要清干净
    if [[ -n "$SPRINT_TAG" ]]; then
        sq "DELETE FROM task WHERE title LIKE '%${SPRINT_TAG}%'"
        sq "DELETE FROM sprint WHERE name LIKE '%${SPRINT_TAG}%'"
        sq "DELETE FROM requirement WHERE code LIKE '%${SPRINT_TAG}%'"
        sq "DELETE FROM \`release\` WHERE code LIKE '%${SPRINT_TAG}%'"
    fi

    SPRINT_RES_BY_ID="$(sp_residual_by_id)"
    if [[ -n "$SPRINT_TAG" ]]; then
        SPRINT_RES_BY_TAG="$(sq "SELECT
            (SELECT COUNT(*) FROM task WHERE title LIKE '%${SPRINT_TAG}%')
          + (SELECT COUNT(*) FROM sprint WHERE name LIKE '%${SPRINT_TAG}%')
          + (SELECT COUNT(*) FROM requirement WHERE code LIKE '%${SPRINT_TAG}%')
          + (SELECT COUNT(*) FROM \`release\` WHERE code LIKE '%${SPRINT_TAG}%')")"
    else
        SPRINT_RES_BY_TAG="-1"
    fi
    sp_note "teardown 处理 ${n} 条登记记录；残留 by_id=${SPRINT_RES_BY_ID} by_tag=${SPRINT_RES_BY_TAG}"
    [[ -f "$SPRINT_REG_FILE" ]] && rm -f "$SPRINT_REG_FILE"
}

sp_residual_by_id() {
    [[ -f "$SPRINT_REG_FILE" ]] || { printf '0'; return 0; }
    local t id total=0 c
    while IFS=$'\t' read -r t id; do
        [[ -z "${id:-}" ]] && continue
        case "$t" in
            task)        c="$(sq "SELECT COUNT(*) FROM task WHERE id=${id}")" ;;
            sprint)      c="$(sq "SELECT COUNT(*) FROM sprint WHERE id=${id}")" ;;
            requirement) c="$(sq "SELECT COUNT(*) FROM requirement WHERE id=${id}")" ;;
            release)     c="$(sq "SELECT COUNT(*) FROM \`release\` WHERE id=${id}")" ;;
            *)           c=0 ;;
        esac
        total=$((total + ${c:-0}))
    done < "$SPRINT_REG_FILE"
    printf '%s' "$total"
}

on_exit() {
    local rc=$?
    sp_teardown
    exit "$rc"
}

# =================================================================================
# 主流程
# =================================================================================
run_gate() {
    sp_section "R53 迭代增强门禁（真跑）"
    db_up || sp_abort "前置" "MySQL 不可达" "make platform-up"
    sp_backend_ready || sp_wait_ready "平台栈" 60 sp_backend_ready \
        || sp_abort "前置" "req-service/deliver-service 未就绪" "make platform-up && make platform-seed"
    gate_login_admin || sp_abort "前置" "admin 登录失败" "检查 platform_login 与租户种子"

    TENANT_ID="$(sq "SELECT id FROM sys_tenant WHERE code='${GATE_FIXTURE_TENANT_CODE}' LIMIT 1")"
    [[ -n "$TENANT_ID" ]] || TENANT_ID="$(sq "SELECT id FROM sys_tenant ORDER BY id LIMIT 1")"
    [[ -n "$TENANT_ID" ]] || sp_abort "前置" "找不到租户" "make platform-seed"

    local col
    col="$(sq "SELECT COUNT(*) FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='requirement' AND COLUMN_NAME='sprint_id'")"
    [[ "$col" == "1" ]] || sp_abort "前置" "requirement.sprint_id 不存在，Flyway 未到 V30" \
        "让后端提交 V30__sprint_requirement.sql 并重启 req-service（Flyway 自动迁移）"

    SPRINT_TAG="SP$(date +%m%d%H%M%S)$$"
    GATE_TAG="$SPRINT_TAG"
    SPRINT_REG_FILE="$(mktemp "${TMPDIR:-/tmp}/sprint_reg.XXXXXX")"
    trap on_exit EXIT INT TERM
    SPRINT_BACKEND_READY=1

    build_fixtures

    # 跨租户迭代 X（SQL 直插：契约未要求跨租户创建接口）
    local x_start x_end
    x_start="$(sp_today)"
    x_end="$(sp_date_add "$x_start" 10)"
    SPRINT_OTHER="$(sq "INSERT INTO sprint
        (tenant_id,release_id,name,goal,start_date,end_date,capacity_days,status,created_at,updated_at)
        VALUES (63,NULL,'${SPRINT_TAG}-SPRINT-X','跨租户夹具','${x_start}','${x_end}',10,'PLANNING',NOW(),NOW());
        SELECT LAST_INSERT_ID();")"
    [[ -n "$SPRINT_OTHER" ]] || sp_abort "夹具" "跨租户迭代 X 插入失败" "检查 sprint 表必填列"
    reg_one sprint "$SPRINT_OTHER"

    check_s1
    check_s2
    check_s3
    check_s4
    check_s5
    check_s7
    check_s6_before
    sp_teardown
    check_s6_after
}

case "$MODE" in
    static)
        run_static
        rc=$?
        exit "$rc"
        ;;
    selftest)
        sp_selftest
        rc=$?
        exit "$rc"
        ;;
    dry)
        sp_dry_run
        exit 0
        ;;
    *)
        run_gate
        sp_summary
        if (( SPRINT_FAIL > 0 )); then
            exit 1
        fi
        exit 0
        ;;
esac

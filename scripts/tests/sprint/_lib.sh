#!/usr/bin/env bash
# scripts/tests/sprint/_lib.sh — R53「迭代增强」门禁的共享原语与演示常量。
#
# 只被 scripts/sprint-verify.sh source，不单独执行（单独执行没有任何意义：
# 这里没有一条会改库的语句，断言引擎的计数器也由门禁脚本持有）。
#
# 分三层，和 releaseorder/_lib.sh 同构：
#   1) 契约常量（唯一同步点）：§7 演示数据的编码/日期/计数、§6 的 41/64/92/197/2167、
#      §5.2 的默认日容量 8。这些值只在这里出现一次；Lead 调整演示数据时只改这一段。
#   2) 无状态纯函数：JSON 取值、日期推导、数值比较、冲突匹配、变异钩子。这一层不碰
#      HTTP/DB，因此可以被 --self-test 在无栈环境下逐条证明「改错期望值必然变红」。
#   3) 断言引擎：sp_ck 记账（期望/实际/修复提示）、sp_missing 兜底、sp_summary 收尾、
#      sp_abort fail-closed。未登记或重复执行的断言 id 直接记 FAIL，不允许静默通过。
#
# 设计约束（与 scripts/lib.sh 一致）：
#   - 不用 python；jq 是唯一 JSON 解析器，awk 是唯一浮点比较器。
#   - 不写 `|| true`：静默吞错会让「接口不存在」看起来像「断言通过」。
#   - sleep 只允许出现在 sp_wait_ready：轮询就绪，不用 sleep 掩盖未就绪。

# =====================================================================================
# 1. 契约常量（DESIGN-SPRINT-ENHANCE §4–§8；Lead 同步只改这一段）
# =====================================================================================

# §8 断言下限：契约要求 ≥28 条，且按组有下限（S1≥6 S2≥6 S3≥6 S4≥5 S5≥4 S6≥3 S7≥2）。
SPRINT_MIN_ASSERTIONS=28

# §7 演示数据（make platform-demo-reset 之后必须成立）。
# 注：sprint 表没有 code 列，§7 的 DEMO-SPRINT-1/2 只能落在 name 上；这里两个都接受，
# 因为 r52 之前的演示迭代名是「演示迭代-1」。这是契约缺口 G1，见门禁报告。
SPRINT_DEMO_ACTIVE_CODE="${SPRINT_DEMO_ACTIVE_CODE:-DEMO-SPRINT-1}"
SPRINT_DEMO_ACTIVE_ALIAS="${SPRINT_DEMO_ACTIVE_ALIAS:-演示迭代-1}"
SPRINT_DEMO_PLANNING_CODE="${SPRINT_DEMO_PLANNING_CODE:-DEMO-SPRINT-2}"
SPRINT_DEMO_RELEASE_CODE="${SPRINT_DEMO_RELEASE_CODE:-DEMO-REL-1}"
SPRINT_DEMO_REQ_COUNT="${SPRINT_DEMO_REQ_COUNT:-6}"
SPRINT_DEMO_TASK_COUNT="${SPRINT_DEMO_TASK_COUNT:-8}"
SPRINT_DEMO_DONE_TASK_COUNT="${SPRINT_DEMO_DONE_TASK_COUNT:-3}"
SPRINT_DEMO_ACTIVE_START="${SPRINT_DEMO_ACTIVE_START:-2026-11-20}"
SPRINT_DEMO_ACTIVE_END="${SPRINT_DEMO_ACTIVE_END:-2026-12-10}"
SPRINT_DEMO_ACTIVE_CAPACITY="${SPRINT_DEMO_ACTIVE_CAPACITY:-20}"
SPRINT_DEMO_PLANNING_START="${SPRINT_DEMO_PLANNING_START:-2026-12-11}"
SPRINT_DEMO_PLANNING_END="${SPRINT_DEMO_PLANNING_END:-2026-12-31}"
SPRINT_DEMO_PLANNING_CAPACITY="${SPRINT_DEMO_PLANNING_CAPACITY:-15}"

# §7 开箱冲突：dev1 在 2026-12-03 当天 9.5h、dev2 在 2026-12-04 当天 10h（都 > 默认 8）。
SPRINT_CAPACITY_CONFLICT_DAY="${SPRINT_CAPACITY_CONFLICT_DAY:-2026-12-03}"
SPRINT_CAPACITY_CONFLICT_USER="${SPRINT_CAPACITY_CONFLICT_USER:-dev1}"
SPRINT_CAPACITY_CONFLICT_HOURS="${SPRINT_CAPACITY_CONFLICT_HOURS:-9.5}"
SPRINT_CAPACITY_CONFLICT_DAY_2="${SPRINT_CAPACITY_CONFLICT_DAY_2:-2026-12-04}"
SPRINT_CAPACITY_CONFLICT_USER_2="${SPRINT_CAPACITY_CONFLICT_USER_2:-dev2}"
SPRINT_CAPACITY_CONFLICT_HOURS_2="${SPRINT_CAPACITY_CONFLICT_HOURS_2:-10}"

# §5.2 默认日容量；§8 S4 要求「改成 10 后同一数据不再冲突」——9.5≤10 且 10≤10。
SPRINT_CAPACITY_DEFAULT_HOURS="${SPRINT_CAPACITY_DEFAULT_HOURS:-8}"
SPRINT_CAPACITY_OVERRIDE_HOURS="${SPRINT_CAPACITY_OVERRIDE_HOURS:-10}"

# §3/§8 S7：迁移与计数。
SPRINT_V30_FILE="${SPRINT_V30_FILE:-V30__sprint_requirement.sql}"
SPRINT_PAGE_COUNT="${SPRINT_PAGE_COUNT:-41}"
SPRINT_FUNCTION_COUNT="${SPRINT_FUNCTION_COUNT:-64}"
SPRINT_ACTION_COUNT="${SPRINT_ACTION_COUNT:-92}"
SPRINT_ROLE_COUNT="${SPRINT_ROLE_COUNT:-11}"
SPRINT_ROLE_GRANT_COUNT="${SPRINT_ROLE_GRANT_COUNT:-197}"
SPRINT_TOTAL_GRANT_COUNT="${SPRINT_TOTAL_GRANT_COUNT:-2167}"

# 自建夹具的相对日期布局（全部相对 A 的 start_date 推导，避免硬编码 2026-11-xx）。
#   T1 dev1 7.5h  [S, S+4]  → 1.5h/天
#   T2 dev1 9.0h  [S+5]     → 冲突日 ≥9h（保证 >8；演示任务可能再多，见 S4-2 手算）
#   T3 dev2 4.0h  [S, S+3]  → 1.0h/天
#   T4 dev2 10.0h [S+6]     → 冲突日 10h（契约 §7 的 10）
#   T5 dev1 2.0h  [S+8]     → S3-3 的「置 DONE」样本，不制造冲突（2h 单日 <8）
SPRINT_FIX_TOTAL_HOURS="${SPRINT_FIX_TOTAL_HOURS:-32.5}"
# 夹具窗口整体后移 20 天：§7 演示窗口 2026-11-20~12-10 固定，若夹具落在其中
# 会污染 S4-4「capacity 改 10 后演示窗口零冲突」和 S4-7「开箱 2 条冲突」。
SPRINT_FIX_START_OFFSET="${SPRINT_FIX_START_OFFSET:-20}"
SPRINT_FIX_SPAN_DAYS="${SPRINT_FIX_SPAN_DAYS:-10}"      # S..S+10 = 11 天
SPRINT_FIX_CONFLICT_OFFSET="${SPRINT_FIX_CONFLICT_OFFSET:-5}"
SPRINT_FIX_DONE_OFFSET="${SPRINT_FIX_DONE_OFFSET:-8}"

# §8 S5 的账号（口令由 gate-fixture.sh 决定：admin 用 Admin@12345，其余 Passw0rd!）。
SPRINT_USER_ADMIN="${SPRINT_USER_ADMIN:-admin}"
SPRINT_USER_DEV1="${SPRINT_USER_DEV1:-dev1}"
SPRINT_USER_DEV2="${SPRINT_USER_DEV2:-dev2}"
SPRINT_USER_QA1="${SPRINT_USER_QA1:-qa1}"
SPRINT_USER_VPM="${SPRINT_USER_VPM:-vpm1}"
SPRINT_USER_VENDOR="${SPRINT_USER_VENDOR:-vendor1}"

# =====================================================================================
# 2. 纯函数层：JSON / 日期 / 数值 / 变异钩子（--self-test 直接证明这一层）
# =====================================================================================

SPRINT_LIB_LOADED=1

sp_section() { printf '\n\033[1;36m== %s ==\033[0m\n' "$*"; }
sp_info()    { printf '\033[1;34m→\033[0m %s\n' "$*"; }
sp_note()    { printf '  \033[2m%s\033[0m\n' "$*"; }
sp_warn()    { printf '\033[1;33m!\033[0m %s\n' "$*"; }
sp_snippet() { printf '  \033[2m%s\033[0m\n' "$(printf '%s' "$1" | head -c 400)"; }

# json 有效性 / 取值 / 数组化：响应可能是裸数组，也可能包在 items/rows/points 里。
sp_json() { printf '%s' "$1" | jq -e . >/dev/null 2>&1; }
sp_pick() { printf '%s' "$1" | jq -r "$2" 2>/dev/null; }
sp_len()  { printf '%s' "$1" | jq -r "($2) | length" 2>/dev/null; }
sp_has()  { printf '%s' "$1" | jq -e "$2" >/dev/null 2>&1; }

sp_list() {
    printf '%s' "$1" | jq -c '
        if type == "array" then .
        elif (.items? | type) == "array" then .items
        elif (.rows? | type) == "array" then .rows
        elif (.points? | type) == "array" then .points
        elif (.records? | type) == "array" then .records
        else [] end' 2>/dev/null
}

sp_ids() {
    printf '%s' "$1" | jq -r 'sort | map(.id) | join(",")' 2>/dev/null
}

sp_err_code() { sp_pick "$1" '.code // .errorCode // .error.code // empty'; }
sp_err_msg()  { sp_pick "$1" '.message // .msg // .error.message // empty'; }

# 日期：macOS（BSD date -v/-j）与 GNU（date -d）双兜底。
sp_today() { date +%F; }

sp_date_offset() {
    local n="${1:-0}" e
    e="$(sp_epoch "$(sp_today)")"
    sp_from_epoch $(( e + n * 86400 ))
}

sp_date_add() {
    local base="$1" n="$2" e
    e="$(sp_epoch "$base")"
    sp_from_epoch $(( e + n * 86400 ))
}

sp_from_epoch() {
    local e="$1"
    if date -r "$e" +%F >/dev/null 2>&1; then
        date -r "$e" +%F
    else
        date -d "@$e" +%F
    fi
}

sp_epoch() {
    local d="$1"
    if date -j -f '%Y-%m-%d' "$d" +%s >/dev/null 2>&1; then
        date -j -f '%Y-%m-%d' "$d" +%s
    else
        date -d "$d" +%s
    fi
}

sp_days_between() {
    local a b
    a="$(sp_epoch "$1")"
    b="$(sp_epoch "$2")"
    printf '%s' "$(( (b - a) / 86400 ))"
}

# 1 位小数的规范写法：接口按 §5 只保留 1 位，比较前先归一，避免 9.50 vs 9.5 误判。
sp_fmt1() { awk -v x="$1" 'BEGIN { printf "%.1f", x }'; }

# a 与 b 的差是否在 tol 内（0=是）。浮点比较唯一入口：所有工时断言都走这里。
sp_num_close() {
    local a="$1" b="$2" tol="${3:-0.1}"
    awk -v a="$a" -v b="$b" -v t="$tol" 'BEGIN { d = a - b; if (d < 0) d = -d; exit !(d <= t + 1e-9) }'
}

# 变异钩子：只在显式 SPRINT_MUT / 第三参数命中时改期望值，用于证明「改错就红」。
#   ideal_first     → 首日总量 +7（S3-2 必红）
#   capacity_hours  → 该人工时 7.5（S4-2/S4-3 必红，§8 S4 的「工时改错」样本）
sp_mutate_num() {
    local kind="$1" value="$2" mut="${3:-${SPRINT_MUT:-}}"
    if [[ "$mut" == "$kind" ]]; then
        case "$kind" in
            ideal_first)    awk -v x="$value" 'BEGIN { printf "%.1f", x + 7 }' ;;
            capacity_hours) printf '7.5' ;;
            *)              printf '%s' "$value" ;;
        esac
    else
        printf '%s' "$value"
    fi
}

# conflicts[] 中是否存在 (userId,date,assignedHours) 这一行。S4-3 与 --self-test 共用。
sp_conflict_matches() {
    local json="$1" uid="$2" date="$3" hours="$4"
    printf '%s' "$json" | jq -e \
        --argjson uid "$uid" --arg d "$date" --argjson h "$hours" \
        'any(.[]; (.userId == $uid) and (.date == $d)
                 and (((.assignedHours - $h) | if . < 0 then -. else . end) < 0.05))' \
        >/dev/null 2>&1
}

# 某天某人的手算工时：该人所有未完成任务按 [start_date,due_date] 均摊到该天。
# 输入是 DB 行（tab 分隔：id assignee estimate start due status），输出 1 位小数。
# 逐日口径与 §5.2 一致：每天 hours/天数（1 位），余数补在最后一天，保证合计不漂移。
sp_hand_hours() {
    local rows="$1" uid="$2" day="$3" sum="0"
    local id assignee est start due status
    while IFS=$'\t' read -r id assignee est start due status; do
        [[ -z "${id:-}" ]] && continue
        [[ "$status" == "DONE" ]] && continue
        [[ "$assignee" != "$uid" ]] && continue
        # §5.2：两者都缺跳过；只有 due 的按当天全额；只有 start 的口径未定义（G5），不计入。
        if [[ -z "${start:-}" && -z "${due:-}" ]]; then continue; fi
        if [[ -z "${start:-}" ]]; then start="$due"; fi
        if [[ -z "${due:-}" ]]; then continue; fi
        local n span off per last
        n="$(sp_days_between "$start" "$due")"
        (( n < 0 )) && continue
        span=$((n + 1))
        off="$(sp_days_between "$start" "$day")"
        (( off < 0 || off >= span )) && continue
        per="$(awk -v h="$est" -v s="$span" 'BEGIN { printf "%.1f", h / s }')"
        if (( off == span - 1 )); then
            last="$(awk -v h="$est" -v p="$per" -v s="$span" \
                'BEGIN { printf "%.1f", h - p * (s - 1) }')"
            sum="$(awk -v a="$sum" -v x="$last" 'BEGIN { printf "%.1f", a + x }')"
        else
            sum="$(awk -v a="$sum" -v x="$per" 'BEGIN { printf "%.1f", a + x }')"
        fi
    done <<< "$rows"
    printf '%s' "$sum"
}

# 期望的日历行集合：非 DONE 任务按天展开，返回排序后的 "userId|date" 列表。
# 输入 DB 行（id assignee estimate start due status），窗口 [from,to]。
sp_expected_calendar_keys() {
    local rows="$1" from="$2" to="$3"
    local out="" id assignee est start due status i n cur
    while IFS=$'\t' read -r id assignee est start due status; do
        [[ -z "${id:-}" ]] && continue
        [[ "$status" == "DONE" ]] && continue
        [[ -z "${assignee:-}" ]] && continue
        if [[ -z "${start:-}" && -z "${due:-}" ]]; then
            continue
        fi
        if [[ -z "${start:-}" ]]; then
            start="$due"                     # §5.2：只有 due 的按当天全额
        fi
        if [[ -z "${due:-}" ]]; then
            continue                         # §5.2 未定义「只有 start」的口径（G5）
        fi
        n="$(sp_days_between "$start" "$due")"
        (( n < 0 )) && continue
        for (( i = 0; i <= n; i++ )); do
            cur="$(sp_date_add "$start" "$i")"
            [[ "$cur" < "$from" || "$cur" > "$to" ]] && continue
            out+="${assignee}|${cur}"$'\n'
        done
    done <<< "$rows"
    printf '%s' "$out" | sed '/^$/d' | sort -u
}

# 变异自检（不连栈）：证明「把首日总量改错」「把某人工时改成 7.5h」都会让断言变红。
# 这两条不在 manifest 里（不是产品断言），由 --static-only 调用并计入静态自检。
sp_selftest() {
    local pass=0 fail=0
    local total first mutated
    total="29.5"; first="29.5"
    mutated="$(sp_mutate_num ideal_first "$total" ideal_first)"
    if [[ "$mutated" == "36.5" ]]; then
        pass=$((pass + 1)); sp_note "变异 1 生效：首日总量 29.5 → ${mutated}（S3-2 期望被改错）"
    else
        fail=$((fail + 1)); sp_warn "变异 1 未生效：sp_mutate_num ideal_first 返回 ${mutated}，期望 36.5"
    fi
    if sp_num_close "$mutated" "$first" 0.1; then
        fail=$((fail + 1)); sp_warn "变异 1 必红证明失败：36.5 被判定等于 29.5"
    else
        pass=$((pass + 1)); sp_note "变异 1 必红：36.5 与 29.5 的差 > 0.1，S3-2 会 FAIL"
    fi

    local conflicts='[{"userId":5,"userName":"dev1","date":"2026-12-03","assignedHours":9.5,"capacityHours":8,"taskIds":[1,2]}]'
    local hours
    hours="$(sp_mutate_num capacity_hours 9.5 capacity_hours)"
    if [[ "$hours" == "7.5" ]]; then
        pass=$((pass + 1)); sp_note "变异 2 生效：dev1 工时 9.5 → ${hours}（S4-2/S4-3 期望被改错）"
    else
        fail=$((fail + 1)); sp_warn "变异 2 未生效：sp_mutate_num capacity_hours 返回 ${hours}，期望 7.5"
    fi
    if sp_conflict_matches "$conflicts" 5 "2026-12-03" "$hours"; then
        fail=$((fail + 1)); sp_warn "变异 2 必红证明失败：7.5h 的期望仍匹配到 9.5h 的冲突行"
    else
        pass=$((pass + 1)); sp_note "变异 2 必红：9.5h 的冲突行匹配不到 7.5h 的期望，S4-2/S4-3 会 FAIL"
    fi

    # 反向锚：真值必须仍然匹配，否则「必红」可能只是恒假。
    if sp_conflict_matches "$conflicts" 5 "2026-12-03" "9.5"; then
        pass=$((pass + 1)); sp_note "变异 2 对照：真值 9.5h 仍匹配（证明匹配器不是恒假）"
    else
        fail=$((fail + 1)); sp_warn "变异 2 对照失败：真值 9.5h 匹配不到冲突行（匹配器坏了）"
    fi
    if sp_num_close "9.5" "9.5" 0.1; then
        pass=$((pass + 1)); sp_note "变异 1 对照：真值 29.5 仍通过 sp_num_close"
    else
        fail=$((fail + 1)); sp_warn "变异 1 对照失败：真值 29.5 不通过 sp_num_close"
    fi

    printf 'SPRINT_SELFTEST PASS=%d FAIL=%d\n' "$pass" "$fail"
    (( fail == 0 ))
}

# =====================================================================================
# 3. 断言引擎：登记 / 期望-实际 / 未执行兜底 / fail-closed
# =====================================================================================

SPRINT_TOTAL=0
SPRINT_PASS=0
SPRINT_FAIL=0
SPRINT_MANIFEST_IDS=()
SPRINT_MANIFEST_TITLES=()
SPRINT_SEEN_IDS=()
SPRINT_BACKEND_READY=0

sp_manifest_parse() {
    local entry id title
    SPRINT_MANIFEST_IDS=()
    SPRINT_MANIFEST_TITLES=()
    for entry in ${SPRINT_MANIFEST[@]+"${SPRINT_MANIFEST[@]}"}; do
        id="${entry%%|*}"
        title="${entry#*|}"
        SPRINT_MANIFEST_IDS+=("$id")
        SPRINT_MANIFEST_TITLES+=("$title")
    done
}

sp_manifest_size() { printf '%s' "${#SPRINT_MANIFEST_IDS[@]}"; }

sp_manifest_has() {
    local id="$1" x
    for x in ${SPRINT_MANIFEST_IDS[@]+"${SPRINT_MANIFEST_IDS[@]}"}; do
        [[ "$x" == "$id" ]] && return 0
    done
    return 1
}

sp_manifest_title() {
    local id="$1" i
    for (( i = 0; i < ${#SPRINT_MANIFEST_IDS[@]}; i++ )); do
        if [[ "${SPRINT_MANIFEST_IDS[$i]}" == "$id" ]]; then
            printf '%s' "${SPRINT_MANIFEST_TITLES[$i]}"
            return 0
        fi
    done
    printf '%s' "未登记断言"
    return 1
}

sp_manifest_seen() {
    local id="$1" x
    for x in ${SPRINT_SEEN_IDS[@]+"${SPRINT_SEEN_IDS[@]}"}; do
        [[ "$x" == "$id" ]] && return 0
    done
    return 1
}

# sp_ck <id> <描述> <ok:0=通过> <期望> <实际> <修复提示>
# 返回值只表达这条断言本身（0=通过），脚本整体退出码由 sp_summary 决定。
sp_ck() {
    local id="$1" desc="$2" ok="$3" expected="${4:-}" actual="${5:-}" fix="${6:-}"
    if ! sp_manifest_has "$id"; then
        SPRINT_FAIL=$((SPRINT_FAIL + 1))
        printf '\033[1;31mFAIL\033[0m [%s] %s\n' "$id" "$desc"
        printf '  期望: 断言已登记在 SPRINT_MANIFEST\n  实际: id 未登记（脚本 bug，不是产品失败）\n'
        printf '  修复: 在 scripts/sprint-verify.sh 的 SPRINT_MANIFEST 补 "%s|..."\n' "$id"
        return 1
    fi
    if sp_manifest_seen "$id"; then
        SPRINT_FAIL=$((SPRINT_FAIL + 1))
        printf '\033[1;31mFAIL\033[0m [%s] %s\n' "$id" "$desc"
        printf '  期望: 每条断言只执行一次\n  实际: 重复执行（脚本 bug）\n'
        printf '  修复: 检查 %s 是否在两个 check_s* 里被调用两次\n' "$id"
        return 1
    fi
    SPRINT_SEEN_IDS+=("$id")
    SPRINT_TOTAL=$((SPRINT_TOTAL + 1))
    if [[ "$ok" == "0" ]]; then
        SPRINT_PASS=$((SPRINT_PASS + 1))
        printf '\033[1;32mPASS\033[0m [%s] %s\n' "$id" "$desc"
        return 0
    fi
    SPRINT_FAIL=$((SPRINT_FAIL + 1))
    printf '\033[1;31mFAIL\033[0m [%s] %s\n' "$id" "$desc"
    [[ -n "$expected" ]] && printf '  期望: %s\n' "$expected"
    [[ -n "$actual" ]]   && printf '  实际: %s\n' "$actual"
    [[ -n "$fix" ]]      && printf '  修复: %s\n' "$fix"
    return 1
}

# 把「未执行」补成 FAIL：fail-closed 的核心——abort 或异常退出时不允许出现「没跑=通过」。
sp_missing() {
    local i id
    for (( i = 0; i < ${#SPRINT_MANIFEST_IDS[@]}; i++ )); do
        id="${SPRINT_MANIFEST_IDS[$i]}"
        if ! sp_manifest_seen "$id"; then
            SPRINT_TOTAL=$((SPRINT_TOTAL + 1))
            SPRINT_FAIL=$((SPRINT_FAIL + 1))
            printf '\033[1;31mFAIL\033[0m [%s] %s\n' "$id" "${SPRINT_MANIFEST_TITLES[$i]}"
            printf '  期望: 该断言被执行并给出结论\n  实际: 未执行（前置失败/脚本提前退出）\n'
            printf '  修复: 先修上面的 ABORT 原因；未执行条目按失败计，不按通过计\n'
        fi
    done
}

sp_summary() {
    sp_missing
    printf '\n\033[1mSPRINT_TOTAL=%d PASS=%d FAIL=%d\033[0m\n' \
        "$SPRINT_TOTAL" "$SPRINT_PASS" "$SPRINT_FAIL"
    (( SPRINT_FAIL == 0 )) && (( SPRINT_TOTAL == $(sp_manifest_size) ))
}

# 前置失败：打印原因 + 收尾（未执行全记 FAIL）+ exit 2。任何「栈没起/迁移没到」都走这里。
sp_abort() {
    local step="$1" reason="$2" fix="${3:-}"
    printf '\n\033[1;31mABORT\033[0m [%s] %s\n' "$step" "$reason"
    [[ -n "$fix" ]] && printf '  修复: %s\n' "$fix"
    sp_summary
    exit 2
}

sp_dry_run() {
    local i id
    printf 'R53 迭代增强门禁 — 断言清单（--dry-run，不连栈、不写库）\n'
    printf '共 %d 条；分组下限 S1≥6 S2≥6 S3≥6 S4≥5 S5≥4 S6≥3 S7≥2\n\n' "$(sp_manifest_size)"
    for (( i = 0; i < ${#SPRINT_MANIFEST_IDS[@]}; i++ )); do
        id="${SPRINT_MANIFEST_IDS[$i]}"
        printf '  %-6s %s\n' "$id" "${SPRINT_MANIFEST_TITLES[$i]}"
    done
    printf '\n运行前置：make platform-up && make platform-seed && make platform-demo-reset\n'
    printf '  （Flyway 需到 V30；req-service :8082 / deliver-service :8083 就绪）\n'
    printf '夹具：自建 release/requirement/task + 3 个迭代（A 窗口、B 关闭、P 空），全部按 tag 清理\n'
    printf '演示数据：S4-6/S4-7 读 §7 的 DEMO-SPRINT-1/2（make platform-demo-reset 生成）\n'
    printf '变异自检：SPRINT_MUT=ideal_first|capacity_hours 可复现「改错必红」\n'
}

# 轮询就绪：唯一允许 sleep 的地方。
sp_wait_ready() {
    local label="$1" seconds="$2" probe="$3" i
    sp_info "等待 ${label} 就绪（最多 ${seconds}s）"
    for (( i = 0; i < seconds; i++ )); do
        if "$probe" >/dev/null 2>&1; then
            sp_note "${label} 就绪（${i}s）"
            return 0
        fi
        sleep 1
    done
    return 1
}

sp_backend_ready() {
    req_ready && deliver_ready
}

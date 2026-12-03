#!/usr/bin/env bash
# temp-tenants.sh — 门禁临时租户（code LIKE 't2-%'）的「计数 / 清理 / 安全闸」单点真源（r47，T-AC-3/T-AC-4）。
# Source it, do not execute it.
#
# 背景：platform-verify 每轮建一个 t2-<RUN_TAG> 租户做跨租户隔离用例，建完从不删除；
# 实测 sys_tenant 攒到 146 行（145 个 t2-* + 1 个 t1）。r36/r37/r38 的教训是
# 「断言查的谓词」与「清理删的谓词」被各消费方复制后各自演化（527/413 条残留），
# 所以本轮不是给某个门禁加一段 DELETE，而是补上语义层：谓词、子表清单、清理只在本文件存在。
#
# 依赖方向单向：lib.sh（db_q / db_up）→ 本模块 → {platform-demo-reset.sh, platform-verify.sh}
# 本文件**不** source lib.sh：租户清理是门禁语义而非通用环境层，塞进被 30+ 脚本 source 的 lib.sh
# 会污染所有调用方；调用方先 source scripts/lib.sh，再 source 本文件（与 temp-accounts.sh 同一约定）。
#
# 用法：
#   source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/temp-tenants.sh"
#   temp_tenants_db_ready   || exit 1
#   n="$(temp_tenant_purge)" || exit 1        # stdout 只给「删除前」的 t2 租户行数
#   l="$(temp_tenant_left)"  || exit 1        # 删后同口径残留，期望 0
#   t="$(temp_tenant_total)" || exit 1        # sys_tenant 总行数（只用于消息里的 <before>→<after>）
#
# 约定：所有计数函数只在 stdout 打一个数字，失败一律 return 1 并在 stderr 说明；
#      绝不把「查不到」当 0（DB 不可连时假绿比残留更难查）。

if [[ -n "${TEMP_TENANTS_LIB_LOADED:-}" ]]; then
    return 0
fi
TEMP_TENANTS_LIB_LOADED=1

# ---- 谓词常量：全仓唯一，不开放外部覆盖（TEMP_TENANT_CODE_LIKE 一旦可注入，误删面就不可控）----
TEMP_TENANT_CODE_LIKE='t2-%'

# ---- 安全闸：连错库/连到没有业务的空库时，这些表不可能同时在；缺任一即零删除 ----
TEMP_TENANT_REQUIRED_TABLES=(sys_role sys_user sys_role_permission)

# ---- 父表与所属列：子表从 information_schema 动态取（新增租户级表自动覆盖，无需改本文件）----
TEMP_TENANT_PARENT_TABLE='sys_tenant'
TEMP_TENANT_OWNER_COLUMN='tenant_id'

_tt_err() { printf '[temp-tenants] %s\n' "$*" >&2; }

# 计数闸门：db_q 把 mysql 的 stderr 丢掉，DB 不可连时返回空串而不报错——空串被当 0 就是假绿。
# 唯一出口是「首行必须匹配 ^[0-9]+$」，否则 return 1。
_tt_count() { # _tt_count <sql> <label> → stdout 一个非负整数
    local sql="$1" label="$2" out
    out="$(db_q "${sql}" 2>/dev/null | head -n1)" || true
    if [[ ! "${out}" =~ ^[0-9]+$ ]]; then
        _tt_err "${label}：返回 '${out}' 不是计数（DB 不可连或查询失败：先 make platform-up，连接参数用 PLATFORM_DB_* 覆盖）"
        return 1
    fi
    printf '%s\n' "${out}"
}

temp_tenants_db_ready() {
    if ! declare -F db_q >/dev/null 2>&1 || ! declare -F db_up >/dev/null 2>&1; then
        _tt_err '缺少 db_q / db_up：请先 source scripts/lib.sh，再 source scripts/lib/temp-tenants.sh'
        return 1
    fi
    if ! db_up; then
        _tt_err "MySQL 不可连（${PLATFORM_DB_HOST:-?}:${PLATFORM_DB_PORT:-?}/${PLATFORM_DB_NAME:-?}）：先 make platform-up；连接参数用 PLATFORM_DB_* 覆盖（如 PLATFORM_DB_PORT=3306）"
        return 1
    fi
    return 0
}

# 含 tenant_id 的表清单（每行一个，排除父表 sys_tenant）。失败 return 1——空清单等同于「库连错了」，
# 不能返回 0：那会让 purge 只删父行、留一库孤儿。
temp_tenant_tables() { # → stdout 每行一个表名；失败 return 1
    local out t n=0
    out="$(db_q "SELECT table_name FROM information_schema.columns WHERE table_schema = DATABASE() AND column_name = '${TEMP_TENANT_OWNER_COLUMN}' AND table_name <> '${TEMP_TENANT_PARENT_TABLE}' ORDER BY table_name" 2>/dev/null)" || {
        _tt_err '查询 information_schema.columns 失败：DB 不可读（先 make platform-up）'
        return 1
    }
    while IFS= read -r t; do
        [[ -z "${t}" ]] && continue
        # 表名要拼进 DELETE：只接受标识符字符，杜绝任何拼接面
        if [[ ! "${t}" =~ ^[A-Za-z0-9_]+$ ]]; then
            _tt_err "information_schema 返回非法表名 '${t}'：拒绝拼接 SQL"
            return 1
        fi
        printf '%s\n' "${t}"
        n=$((n + 1))
    done <<< "${out}"
    if [[ "${n}" -eq 0 ]]; then
        _tt_err "库 ${PLATFORM_DB_NAME:-?} 里查不到任何含 ${TEMP_TENANT_OWNER_COLUMN} 的表：连错库或未初始化（先 make platform-up && make platform-seed），拒绝继续"
        return 1
    fi
    return 0
}

# 安全闸：必备表必须在清单里，否则**零删除** return 1（连到空库时删父行 = 造孤儿）
_tt_guard_tables() { # _tt_guard_tables <表清单（每行一个）>
    local tables="$1" want missing=''
    for want in "${TEMP_TENANT_REQUIRED_TABLES[@]}"; do
        printf '%s\n' "${tables}" | grep -qx -- "${want}" || missing+="${want} "
    done
    if [[ -n "${missing}" ]]; then
        _tt_err "表清单缺少必备表 ${missing% }（当前 $(printf '%s\n' "${tables}" | grep -c .) 张）：疑似连错库，拒绝清理（零删除）"
        return 1
    fi
    return 0
}

temp_tenant_total() { # sys_tenant 总行数（仅用于消息里的 <before>→<after>）
    _tt_count "SELECT COUNT(*) FROM ${TEMP_TENANT_PARENT_TABLE}" "${TEMP_TENANT_PARENT_TABLE} 总行数"
}

temp_tenant_left() { # 谓词唯一的「查」：与 purge 的「删」共用 TEMP_TENANT_CODE_LIKE，期望 0
    _tt_count "SELECT COUNT(*) FROM ${TEMP_TENANT_PARENT_TABLE} WHERE code LIKE '${TEMP_TENANT_CODE_LIKE}'" \
        "临时租户（code LIKE '${TEMP_TENANT_CODE_LIKE}'）"
}

# 清理：先子后父，**单次 db_q** 批量执行（quit 幂等；每次门禁 teardown 都会跑，95 次 spawn 太贵）。
# 返回删除前的 t2 租户行数（0 表示无事可做，调用方据此判断幂等；失败绝不回 0，一律 return 1）。
temp_tenant_purge() {
    local tables before sql t n=0 left
    temp_tenants_db_ready || return 1
    tables="$(temp_tenant_tables)" || return 1
    _tt_guard_tables "${tables}" || return 1
    before="$(temp_tenant_left)" || return 1
    if [[ "${before}" == '0' ]]; then
        printf '0\n'
        return 0
    fi

    # 逐表 DELETE 共用同一子查询谓词（id ∈ 父表 t2-*），最后删父行；顺序即依赖序。
    sql=''
    while IFS= read -r t; do
        [[ -z "${t}" ]] && continue
        sql+="DELETE FROM \`${t}\` WHERE ${TEMP_TENANT_OWNER_COLUMN} IN (SELECT id FROM ${TEMP_TENANT_PARENT_TABLE} WHERE code LIKE '${TEMP_TENANT_CODE_LIKE}');"
        n=$((n + 1))
    done <<< "${tables}"
    sql+="DELETE FROM ${TEMP_TENANT_PARENT_TABLE} WHERE code LIKE '${TEMP_TENANT_CODE_LIKE}';"

    db_q "${sql}" >/dev/null 2>&1 || {
        _tt_err "批量删除失败（${n} 张含 ${TEMP_TENANT_OWNER_COLUMN} 的子表 + ${TEMP_TENANT_PARENT_TABLE}）：DB 拒写或中途出错，先 make platform-up 查 MySQL；不要手工删 ${TEMP_TENANT_PARENT_TABLE} 父行（会留孤儿）"
        return 1
    }

    # 复核：删后同口径计数必须归零（可能还有并发新建），不是「删了 N 条」就算完
    left="$(temp_tenant_left)" || return 1
    if [[ "${left}" != '0' ]]; then
        _tt_err "删后仍有 ${left} 个临时租户（code LIKE '${TEMP_TENANT_CODE_LIKE}'，可能有并发门禁在写）：确认无并行门禁后重跑"
        return 1
    fi
    printf '%s\n' "${before}"
}

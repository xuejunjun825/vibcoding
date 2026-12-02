package com.example.req.requirement;

import com.example.platform.common.error.ApiException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 需求池筛选参数的统一解析（r54 / DESIGN-POOL-QUERY §4.1）。
 *
 * <p>r54 之前池子只有 16 个单值参数，每个维度一种写法；运算符只有自定义字段有
 * （{@code cf_x__in/__gte/__lte}，见 {@code CustomFieldFilters}）。本类把那套「基础名 + 后缀」
 * 语法扩展成池子自己的公共语法：</p>
 *
 * <ul>
 *   <li>{@code status=POOLED,SCHEDULED} —— 逗号多值 → {@code IN}；</li>
 *   <li>{@code status__in=A,B} —— 与上一条等价，显式写法；</li>
 *   <li>{@code priority__ne=P0} / {@code priority__ne=P0,P1} —— 单值或列表 → {@code NOT IN}；</li>
 *   <li>{@code priority__isnull=true|false} —— {@code IS NULL} / {@code IS NOT NULL}。</li>
 * </ul>
 *
 * <p><b>为什么解析产物不是 PoolFilter 而是「条件列表 + 单值分量」</b>：既有 16 个单值参数背后是
 * {@code RequirementPoolQuery.where} 里 16 个 {@code :param IS NULL OR col = :param} 谓词，一次性
 * 全部改写成 {@code IN} 会动到导出、统计、既有单测共用的口径；而 {@link PoolFilter} 的兼容构造器
 * 又必须保持（几十处 {@code new PoolFilter(...)} 不该为了一个筛选维度全部改写）。所以解析器只把
 * <b>多值/后缀</b>的部分翻译成 {@link Condition}，单值仍走原路——两条路最终在同一个 WHERE 里
 * AND 到一起（§5 R1 的「同一份 WHERE」由此成立，列表/导出/视图不会各算一套）。</p>
 *
 * <p><b>白名单而不是任意列名</b>：{@link Condition} 只带 {@code field}（参数基础名），列名由
 * {@code RequirementPoolQuery} 在自己的 switch 里映射——用户输入永远不进 SQL 文本，
 * 因此不存在「把 {@code status} 换成子查询」的注入面（§9 明确不做任意表达式）。</p>
 *
 * <p><b>非法值一律 400</b>：未知参数名的后缀写法、数字维度给非数字、{@code __isnull} 给非布尔、
 * 逗号列表里出现空元素、单参数超过 {@link #MAX_VALUES} 个值——全部抛
 * {@code 400 VALIDATION_FAILED}，{@code detail.field} 是<b>原始参数名</b>（前端能直接高亮那个输入框，
 * 契约 §4.1 与 §8 S1 都按这个字段断言）。</p>
 *
 * <p><b>空值 = 不筛选</b>：{@code status=} 与「不带 status」同义（§4.1）。这不只是为了宽容：
 * 前端把「全部」映射成空串提交是既有行为，把空串当条件会让「清空筛选」反而筛出 0 行。</p>
 */
public final class PoolQueryParser {

    /** 单个参数的取值上限（契约 §4.1）：超过这个数说明调用方在拼 SQL，而不是在筛选。 */
    public static final int MAX_VALUES = 200;

    public static final String SUFFIX_IN = "__in";
    public static final String SUFFIX_NE = "__ne";
    public static final String SUFFIX_ISNULL = "__isnull";

    /** 默认排序：与 r54 之前池子的 {@code ORDER BY r.updated_at DESC, r.id DESC} 逐字一致。 */
    public static final String DEFAULT_SORT_BY = "updatedAt";
    public static final boolean DEFAULT_SORT_DESC = true;

    /**
     * 可排序字段（视图定义 §4.2 的 {@code sort.by} 白名单）。
     *
     * <p>白名单而不是「把 by 拼进 ORDER BY」：排序方向与列名都来自用户提交的 JSON，直接拼接
     * 就是 SQL 注入；这里只允许「最近更新/创建、编号、优先级、状态、计划完成、估算」六种业务上
     * 说得通的顺序，列名映射在 {@code RequirementPoolQuery} 一处完成。</p>
     */
    public static final Set<String> SORTABLE = Set.of(
            DEFAULT_SORT_BY, "createdAt", "code", "priority", "status", "planEndDate", "estimateDays");

    /** 运算符：与 §4.1 的三种后缀一一对应。 */
    public enum Op {
        IN, NOT_IN, IS_NULL, IS_NOT_NULL
    }

    /**
     * 一条多值/运算符条件。
     *
     * @param field 参数基础名（{@code status}/{@code priority}/{@code type}/{@code ownerId}/
     *              {@code domainId}/{@code vendorId}），由 {@link #FIELDS} 白名单产生，
     *              <b>不含</b>后缀——列名映射只看它
     * @param op    运算符
     * @param values 已按字段类型转换过的值（字符串维度的值是 String，数字维度是 Long）；
     *               {@link Op#IS_NULL}/{@link Op#IS_NOT_NULL} 恒为空列表
     */
    public record Condition(String field, Op op, List<Object> values) {

        public Condition {
            values = values == null ? List.of() : List.copyOf(values);
        }
    }

    /**
     * 解析结果：六个「可多值」维度各留一个单值分量（多值时该分量为 {@code null}，值在
     * {@link #conditions} 里），外加条件列表。顺序固定（见 {@link #FIELDS}），所以同一个请求
     * 每次拼出的 SQL 逐字一致。
     */
    public record Parsed(String type, String priority, String status, Long ownerId, Long domainId,
                         Long vendorId, List<Condition> conditions) {

        public Parsed {
            conditions = conditions == null ? List.of() : List.copyOf(conditions);
        }

        public static final Parsed EMPTY =
                new Parsed(null, null, null, null, null, null, List.of());
    }

    /**
     * 维度表：参数名 → 是否数字维度。用 {@link LinkedHashMap} 固定遍历顺序，
     * 让「同一个请求 → 同一段 SQL」成为可断言的事实（导出与列表的口径比对依赖它）。
     */
    private static final Map<String, Boolean> FIELDS = new LinkedHashMap<>();

    static {
        // 顺序即 SQL 里条件出现的顺序：类型 → 优先级 → 状态 → 负责人 → 域 → 厂商。
        FIELDS.put("type", Boolean.FALSE);
        FIELDS.put("priority", Boolean.FALSE);
        FIELDS.put("status", Boolean.FALSE);
        FIELDS.put("ownerId", Boolean.TRUE);
        FIELDS.put("domainId", Boolean.TRUE);
        FIELDS.put("vendorId", Boolean.TRUE);
    }

    private PoolQueryParser() {
    }

    /** 类型枚举（{@code BUS/PDR/RD}）。 */
    public static final java.util.Set<String> TYPE_VALUES = java.util.Set.of("BUS", "PDR", "RD");
    /** 优先级枚举（{@code P0..P3}）。 */
    public static final java.util.Set<String> PRIORITY_VALUES = java.util.Set.of("P0", "P1", "P2", "P3");
    /**
     * 状态枚举：由 {@link com.example.platform.contract.StateTables#statuses(String)} 三类求并集，
     * 再加 r48 变更单之外的历史状态兜底，避免「契约里有的状态筛不出来」。
     */
    public static final java.util.Set<String> STATUS_VALUES = buildStatusValues();

    private static java.util.Set<String> buildStatusValues() {
        java.util.Set<String> all = new java.util.LinkedHashSet<>();
        for (String t : TYPE_VALUES) {
            all.addAll(com.example.platform.contract.StateTables.statuses(t));
        }
        // statuses(type) 只给「非终态」的迁移键；终态在 StateTables.TERMINAL 里，
        // 而筛选必须能筛「已关闭/已交付」这类终态（业务最常查的就是它们）。
        all.add("CLOSED");          // BUS
        all.add("ACCEPTED_CLOSED"); // PDR
        all.add("DONE");            // RD
        return java.util.Collections.unmodifiableSet(all);
    }

    /** 前端「全部」档的哨兵值：等价于不带该参数（否则会被枚举校验判成非法）。 */
    private static final java.util.Set<String> SENTINELS = java.util.Set.of("ALL", "ANY", "*");

    /**
     * 把 {@code status=ALL} / {@code status=ALL,POOLED} 这类写法规整成「不带该参数」/「只剩 POOLED」。
     * 只在六个枚举/数字维度上生效，值里的空白与大小写一并收敛。
     */
    private static Map<String, String> withoutGranularitySentinels(Map<String, String> raw) {
        Map<String, String> copy = new LinkedHashMap<>(raw);
        for (String field : FIELDS.keySet()) {
            for (String key : List.of(field, field + SUFFIX_IN, field + SUFFIX_NE)) {
                String value = copy.get(key);
                if (value == null || value.isBlank()) {
                    continue;
                }
                List<String> parts = new ArrayList<>();
                for (String part : value.split(",")) {
                    parts.add(part.trim());
                }
                boolean allSentinels = true;
                boolean anySentinel = false;
                for (String v : parts) {
                    boolean sentinel = !v.isEmpty() && SENTINELS.contains(v.toUpperCase(Locale.ROOT));
                    allSentinels &= sentinel;
                    anySentinel |= sentinel;
                }
                if (allSentinels) {
                    copy.remove(key);
                } else if (anySentinel) {
                    // 只摘哨兵，保留空元素——空元素仍由下面的校验判 400（不静默丢弃）。
                    StringBuilder sb = new StringBuilder();
                    for (String v : parts) {
                        boolean sentinel = !v.isEmpty() && SENTINELS.contains(v.toUpperCase(Locale.ROOT));
                        if (sentinel) {
                            continue;
                        }
                        if (sb.length() > 0) {
                            sb.append(',');
                        }
                        sb.append(v);
                    }
                    copy.put(key, sb.toString());
                }
            }
        }
        return copy;
    }

    /**
     * 枚举维度校验：{@code field}/{@code field__in}/{@code field__ne} 里出现的每个值都必须在白名单内，
     * 否则 400 {@code VALIDATION_FAILED} + {@code detail.field}（原始参数名）。
     */
    private static void requireEnum(Map<String, String> raw, String field, java.util.Set<String> allowed) {
        for (String key : List.of(field, field + SUFFIX_IN, field + SUFFIX_NE)) {
            String rawValue = raw.get(key);
            if (rawValue == null || rawValue.isBlank()) {
                continue;
            }
            for (String part : rawValue.split(",")) {
                String v = part.trim();
                if (v.isEmpty()) {
                    continue;
                }
                if (!allowed.contains(v.toUpperCase(java.util.Locale.ROOT))) {
                    throw new ApiException(400, "VALIDATION_FAILED",
                            "参数 " + key + " 的取值非法：" + v,
                            Map.of("field", key, "allowed", new ArrayList<>(allowed)));
                }
            }
        }
    }

    /** 六个可多值维度（视图定义 §4.2 的 filters 键白名单，不含后缀）。 */
    public static Set<String> fields() {
        return java.util.Collections.unmodifiableSet(FIELDS.keySet());
    }

    /** 该维度是否是数字维度（定义 JSON 里必须是数字、导出的筛选参数必须是十进制整数）。 */
    public static boolean numeric(String field) {
        return Boolean.TRUE.equals(FIELDS.get(field));
    }

    /** 某维度的全部合法参数名：基础名 + 三种后缀（视图定义白名单与 400 判定共用）。 */
    public static Set<String> keysOf(String field) {
        return Set.of(field, field + SUFFIX_IN, field + SUFFIX_NE, field + SUFFIX_ISNULL);
    }

    /**
     * 解析一组参数（查询串或「视图定义摊平后的参数」；两者走同一条路，§5 R1）。
     *
     * <p>未知参数名<b>不</b>报错也不参与筛选：{@code page}/{@code size}/{@code view}/{@code viewId}/
     * {@code projectId}/{@code keyword} 与 {@code cf_*} 都走各自既有的路径，本类只认
     * {@link #FIELDS} 里的六个维度。但「六个维度之一 + 合法后缀」而值非法时一定 400——静默忽略
     * 会让「筛不成」表现成「筛选结果不对」，那是更难查的一类线上问题。</p>
     */
    public static Parsed parse(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Parsed.EMPTY;
        }
        raw = withoutGranularitySentinels(raw);
        String type = null;
        String priority = null;
        String status = null;
        Long ownerId = null;
        Long domainId = null;
        Long vendorId = null;
        List<Condition> conditions = new ArrayList<>();

        for (Map.Entry<String, Boolean> entry : FIELDS.entrySet()) {
            String field = entry.getKey();
            boolean numeric = entry.getValue();

            List<Object> plain = values(raw.get(field), field, numeric);
            if (plain != null) {
                if (plain.size() == 1) {
                    Object single = plain.get(0);
                    switch (field) {
                        case "type" -> type = (String) single;
                        case "priority" -> priority = (String) single;
                        case "status" -> status = (String) single;
                        case "ownerId" -> ownerId = (Long) single;
                        case "domainId" -> domainId = (Long) single;
                        case "vendorId" -> vendorId = (Long) single;
                        default -> {
                            // FIELDS 是编译期常量表，走不到这里；保留默认分支让 switch 对未来
                            // 追加入口是安全的（新增维度忘了分配单值分量会静默落空，但条件仍在）。
                        }
                    }
                } else {
                    conditions.add(new Condition(field, Op.IN, plain));
                }
            }

            List<Object> in = values(raw.get(field + SUFFIX_IN), field + SUFFIX_IN, numeric);
            if (in != null) {
                conditions.add(new Condition(field, Op.IN, in));
            }
            List<Object> ne = values(raw.get(field + SUFFIX_NE), field + SUFFIX_NE, numeric);
            if (ne != null) {
                conditions.add(new Condition(field, Op.NOT_IN, ne));
            }
            String isnull = raw.get(field + SUFFIX_ISNULL);
            if (isnull != null && !isnull.isBlank()) {
                conditions.add(new Condition(field,
                        isNull(isnull, field + SUFFIX_ISNULL) ? Op.IS_NULL : Op.IS_NOT_NULL,
                        List.of()));
            }
        }
        // 枚举维度必须校验：写错一个值而拿回空集，会被当成「筛出来就是没有」——
        // 这是线上最难查的一类「结果不对但不报错」。白名单来自契约常量，不查库。
        requireEnum(raw, "type", TYPE_VALUES);
        requireEnum(raw, "priority", PRIORITY_VALUES);
        requireEnum(raw, "status", STATUS_VALUES);
        return new Parsed(type, priority, status, ownerId, domainId, vendorId, conditions);
    }

    /**
     * 逗号列表 → 值列表；空白（含 {@code null}）返回 {@code null} 表示「不筛选」。
     */
    private static List<Object> values(String raw, String param, boolean numeric) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String[] parts = raw.split(",", -1);
        if (parts.length > MAX_VALUES) {
            throw invalid(param, "参数值过多：" + parts.length + " 个，上限 " + MAX_VALUES);
        }
        List<Object> values = new ArrayList<>(parts.length);
        for (String part : parts) {
            String token = part.trim();
            if (token.isEmpty()) {
                // "1,,2" / "1," —— 空元素几乎总是前端 join 时多拼了一个分隔符；静默丢掉会让
                // 「筛出来的比想的多一行」，所以按非法值处理（§4.1）。
                throw invalid(param, "多值列表里不能有空元素");
            }
            if (values.size() >= MAX_VALUES) {
                throw invalid(param, "参数值过多，上限 " + MAX_VALUES);
            }
            if (numeric) {
                values.add(number(token, param));
            } else {
                values.add(token);
            }
        }
        return values;
    }

    private static Long number(String token, String param) {
        try {
            return Long.valueOf(token);
        } catch (NumberFormatException ex) {
            throw invalid(param, "需要整数，收到：" + token);
        }
    }

    /**
     * {@code __isnull} 的取值：{@code true/false}（大小写不敏感）与 {@code 1/0}。
     */
    private static boolean isNull(String raw, String param) {
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> throw invalid(param, "需要 true/false，收到：" + raw);
        };
    }

    private static ApiException invalid(String param, String reason) {
        return new ApiException(400, "VALIDATION_FAILED",
                "筛选参数 " + param + " 非法：" + reason,
                Map.of("field", param, "reason", reason));
    }
}

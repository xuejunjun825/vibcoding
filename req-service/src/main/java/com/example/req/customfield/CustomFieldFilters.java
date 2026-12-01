package com.example.req.customfield;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;

/**
 * 列表筛选参数 {@code cf_<code>} 的解析与 SQL 片段（契约 §4）。
 *
 * <p>四种写法：{@code cf_<code>=v}（等于）、{@code cf_<code>__in=a,b}（集合）、
 * {@code cf_<code>__gte}/{@code __lte}（范围，仅 NUMBER/DATE）。规则集中在这里，而不是让
 * {@code RequirementPoolQuery} 自己认后缀：筛选语法属于契约，实现只有一处才不会被两个调用方
 * （列表与导出）解释成两种语义。</p>
 *
 * <p><b>为什么生成 {@code EXISTS} 子查询</b>：值是窄表 {@code custom_field_value}，一条需求一行值。
 * 直接 JOIN 会让「筛三个字段」变成三处 JOIN + 行数乘积，还得 DISTINCT 去重；{@code EXISTS}
 * 每个条件一个半连接，MySQL 能走 {@code uk_cfv (tenant_id, biz_type, biz_id, field_id)}，
 * 且与既有筛选条件天然 AND 叠加（不改变原来那串 {@code AND} 的语义）。</p>
 *
 * <p>未定义的 code 报 400 {@code FIELD_NOT_FOUND}（契约 §4 明确是 400，不是 404）——筛选参数
 * 写错属于请求格式问题；按 id 找定义不存在才是 404。</p>
 */
public final class CustomFieldFilters {

    public static final String PREFIX = "cf_";
    public static final String OP_EQ = "eq";
    public static final String OP_IN = "in";
    public static final String OP_GTE = "gte";
    public static final String OP_LTE = "lte";

    /** SQL 里统一绑定的业务对象类型参数名（避免把 bizType 拼进 SQL）。 */
    public static final String BIZ_PARAM = "cfBiz";

    private CustomFieldFilters() {
    }

    /**
     * 一个已解析、已类型转换的筛选条件。
     *
     * <p>{@code values} 里是<b>转换后</b>的值（NUMBER → {@link BigDecimal}，DATE → {@link LocalDate}）：
     * 转换发生在解析阶段，SQL 与绑定只负责搬运，不会出现「参数是字符串、列是 DECIMAL」导致
     * MySQL 隐式转换把索引丢掉的情况。</p>
     */
    public record Filter(String code, String op, List<Object> values,
                         CustomFieldViews.DefView def) {
    }

    /** 从请求参数里挑出所有 {@code cf_} 开头的键（保持请求顺序，便于报错定位）。 */
    public static Map<String, String> raw(Map<String, String> params) {
        Map<String, String> result = new LinkedHashMap<>();
        if (params == null || params.isEmpty()) {
            return result;
        }
        params.forEach((key, value) -> {
            if (key != null && key.startsWith(PREFIX) && value != null && !value.isBlank()) {
                result.put(key, value);
            }
        });
        return result;
    }

    /**
     * 解析 + 校验：未知 code、类型不符、值不在选项内都在这里抛（错误码与写值路径一致）。
     *
     * @param effective 该业务对象当前生效的字段（含停用与否的判定已在外层完成）
     */
    public static List<Filter> resolve(Map<String, String> rawParams, List<CustomFieldViews.DefView> effective,
                                       String bizType) {
        List<Filter> filters = new ArrayList<>();
        for (Map.Entry<String, String> entry : raw(rawParams).entrySet()) {
            String key = entry.getKey().substring(PREFIX.length());
            String op = OP_EQ;
            String code = key;
            if (key.endsWith("__in")) {
                op = OP_IN;
                code = key.substring(0, key.length() - 4);
            } else if (key.endsWith("__gte")) {
                op = OP_GTE;
                code = key.substring(0, key.length() - 5);
            } else if (key.endsWith("__lte")) {
                op = OP_LTE;
                code = key.substring(0, key.length() - 5);
            }
            CustomFieldViews.DefView def = CustomFieldRules.byCode(effective, code);
            if (def == null) {
                throw CustomFieldErrors.fieldNotFoundForFilter(code, bizType);
            }
            filters.add(new Filter(code, op, coerceValues(def, op, entry.getValue()), def));
        }
        return filters;
    }

    private static List<Object> coerceValues(CustomFieldViews.DefView def, String op, String rawValue) {
        if (OP_GTE.equals(op) || OP_LTE.equals(op)) {
            CustomFieldRules.requireRangeType(def.code(), def.valueType());
        }
        List<Object> values = new ArrayList<>();
        Iterable<String> pieces = OP_IN.equals(op) ? List.of(rawValue.split(",")) : List.of(rawValue);
        for (String piece : pieces) {
            // 逗号分隔的值按 URL 习惯可能带空格（"a, b"），逐个去空白后再做类型转换，
            // 否则 TEXT 会把 " b" 当成另一个值存进比较参数里。
            Object coerced = CustomFieldRules.coerce(def.code(), def.valueType(), def.options(),
                    piece.trim());
            if (coerced == null) {
                // `cf_x=` 的空值按「不过滤」处理：URL 里空参数是常态（表单未填），
                // 报 400 会让「清空筛选框」变成一次错误请求。
                continue;
            }
            if (coerced instanceof List<?> multi) {
                // MULTI_SELECT 的转换结果是一组成员（`cf_x=A` 与 `cf_x__in=A,B` 都允许）。
                // 这里必须摊平成一个个成员：JSON_CONTAINS 的候选值是「单个成员」的 JSON 标量，
                // 若把整个 List 塞进参数会变成 `["A","B"]` 再去 contains，永远不匹配（实测 0 行）。
                values.addAll(multi);
            } else {
                values.add(coerced);
            }
        }
        return values;
    }

    /**
     * SQL 片段：每个条件一段 {@code AND EXISTS (...)}，直接拼进 {@code WHERE}。
     *
     * @param alias 业务表别名（需求池是 {@code r}）
     */
    public static String sql(List<Filter> filters, String alias) {
        if (filters == null || filters.isEmpty()) {
            return "";
        }
        StringBuilder sql = new StringBuilder();
        for (int i = 0; i < filters.size(); i++) {
            Filter filter = filters.get(i);
            String column = CustomFieldRules.columnOf(filter.def().valueType());
            sql.append(" AND EXISTS (SELECT 1 FROM custom_field_value v").append(i)
                    .append(" WHERE v").append(i).append(".tenant_id = ").append(alias)
                    .append(".tenant_id AND v").append(i).append(".biz_type = :").append(BIZ_PARAM)
                    .append(" AND v").append(i).append(".biz_id = ").append(alias).append(".id")
                    .append(" AND v").append(i).append(".field_id = :cfField").append(i);
            if (filter.values().isEmpty()) {
                // 空集合：`IN ()` 是语法错误，这里直接判不匹配（与 ProjectScope 的 0 占位同理）。
                sql.append(" AND 1 = 0");
            } else {
                sql.append(" AND ").append(predicate(i, filter, column));
            }
            sql.append(')');
        }
        return sql.toString();
    }

    private static String predicate(int index, Filter filter, String column) {
        String alias = "v" + index;
        List<Object> values = filter.values();
        List<String> parts = new ArrayList<>();
        for (int j = 0; j < values.size(); j++) {
            String param = ":cfVal" + index + (values.size() == 1 ? "" : "_" + j);
            String term;
            if ("MULTI_SELECT".equals(filter.def().valueType())) {
                // value_json 是数组：用 JSON_CONTAINS 判成员，而不是把 JSON 当字符串 LIKE。
                term = "JSON_CONTAINS(" + alias + ".value_json, JSON_QUOTE(" + param + "))";
            } else if (OP_GTE.equals(filter.op())) {
                term = alias + "." + column + " >= " + param;
            } else if (OP_LTE.equals(filter.op())) {
                term = alias + "." + column + " <= " + param;
            } else {
                term = alias + "." + column + " = " + param;
            }
            parts.add(term);
        }
        if (parts.size() == 1) {
            return parts.get(0);
        }
        // 多选字段的「等于」是集合包含：`cf_x=A,B` 表示同时包含 A 与 B（AND）；
        // 而 `cf_x__in=A,B` 是集合相交（OR，命中任一即可）。其余类型两种连接都不会出现多值。
        String glue = "MULTI_SELECT".equals(filter.def().valueType()) && OP_EQ.equals(filter.op())
                ? " AND " : " OR ";
        return "(" + String.join(glue, parts) + ")";
    }

    /** 绑定参数：{@code cfBiz} + 每个条件的 {@code cfFieldN} / {@code cfValN[_j]}。 */
    public static void bind(List<Filter> filters, String bizType, Map<String, Object> params) {
        if (filters == null || filters.isEmpty()) {
            return;
        }
        params.put(BIZ_PARAM, bizType);
        for (int i = 0; i < filters.size(); i++) {
            Filter filter = filters.get(i);
            params.put("cfField" + i, filter.def().id());
            for (int j = 0; j < filter.values().size(); j++) {
                String param = "cfVal" + i + (filter.values().size() == 1 ? "" : "_" + j);
                params.put(param, stored(filter.def().valueType(), filter.values().get(j)));
            }
        }
    }

    /** 值 → 列可比较的类型：USER 落 value_text（字符串 id），其余保持转换后的类型。 */
    private static Object stored(String valueType, Object coerced) {
        if ("USER".equals(valueType)) {
            return String.valueOf(coerced);
        }
        if (coerced instanceof LocalDate || coerced instanceof BigDecimal) {
            return coerced;
        }
        return coerced instanceof String text ? text : String.valueOf(coerced);
    }

    /** 契约错误透传（服务层组合校验时保留原始码）。 */
    static ApiException propagate(ApiException ex) {
        return ex;
    }
}

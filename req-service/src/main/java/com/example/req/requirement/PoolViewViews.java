package com.example.req.requirement;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.example.platform.common.error.ApiException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 保存视图的对外形态 + 定义 JSON 的规范化（契约 §4.2）。
 *
 * <p><b>规范形是写入的唯一形态</b>：{@code {"version":1,"filters":{…},"sort":{…},"columns":[…]}}，
 * 键顺序固定（version → filters → sort → columns；filters 内按维度顺序、维度内按
 * 基础名 → __in → __ne → __isnull）。好处有两个：一是 {@code GET /views/{id}} 返回的定义与
 * 提交的定义逐字可比，用户能看出「我保存的到底是什么」；二是测试可以断言字符串相等，而不必
 * 用 JSON 相等去回避键序噪声。</p>
 *
 * <p><b>未知键 400 而不是忽略</b>（§4.2）：前端把 {@code filter} 写成单数、把 {@code sortBy}
 * 放到顶层、把 {@code columns} 写成对象——这些都会让「保存成功但筛选没生效」。忽略未知键等于
 * 把拼写错误变成静默失效，所以一律 {@code 400 INVALID_VIEW_DEFINITION}，{@code detail.field}
 * 指到具体的键。<b>列名</b>是唯一的例外：{@code columns} 里不认识的列<b>静默裁剪</b>——列是
 * 展示层的白名单，前端版本比后端新时多传一列不应该让整个视图保存失败。</p>
 */
public final class PoolViewViews {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Set<String> DEFINITION_KEYS = Set.of("version", "filters", "sort", "columns");
    private static final Set<String> SORT_KEYS = Set.of("by", "desc");

    /**
     * 列白名单（顺序即默认展示顺序）。
     *
     * <p>与 {@code RequirementExport.writeHeader} 的固定列一一对应（导出与列表同源，§5 R1），
     * 再加 {@code ownerName/domainName/vendorName/createdAt} 四个列表页展示用的人读列。</p>
     */
    public static final List<String> COLUMNS = List.of(
            "code", "type", "status", "priority", "title", "parentCode", "domainId",
            "assigneeVendorId", "ownerUserId", "estimateDays", "actualDays", "mrUrl",
            "expectedDeliveryDate", "planEndDate", "updatedAt", "projectId", "projectCode",
            "projectName", "productId", "productName", "moduleId", "moduleName", "sprintId",
            "sprintName", "ownerName", "domainName", "vendorName", "createdAt");

    private static final Set<String> COLUMN_SET = Set.copyOf(COLUMNS);

    /** 列表项 / 详情（同一形态：列表页也要能直接展示定义摘要与列）。 */
    public record View(long id,
                       String name,
                       String scope,
                       boolean isDefault,
                       Map<String, Object> definition,
                       List<String> columns,
                       long ownerId,
                       String ownerName,
                       boolean owner,
                       String createdAt,
                       String updatedAt) {
    }

    /** 列表响应：{@code items} + {@code total}（视图不分页，但前端要显示计数）。 */
    public record ListResponse(List<View> items, long total) {
    }

    /**
     * 创建请求。字段可空：{@code scope} 缺省 PRIVATE、{@code definition} 缺省「无筛选 + 默认排序」、
     * {@code isDefault} 缺省 false——这样 {@code POST {"name":"我的待评审"}} 就是合法的空视图。
     */
    public record CreateRequest(String name, String scope, Map<String, Object> definition,
                                Boolean isDefault) {
    }

    /** 更新请求：与创建同形，未提供的字段保持不变（PATCH 语义，但契约把它挂在 PUT 上）。 */
    public record UpdateRequest(String name, String scope, Map<String, Object> definition,
                                Boolean isDefault) {
    }

    private PoolViewViews() {
    }

    // ------------------------------------------------------------------ 规范化

    /**
     * 把任意的定义 JSON 规范化成契约 §4.2 的形态；非法则 400 {@code INVALID_VIEW_DEFINITION}。
     *
     * @return 键序固定的 {@link LinkedHashMap}，可直接交给 Jackson 序列化
     */
    public static Map<String, Object> normalizeDefinition(Map<String, Object> raw) {
        Map<String, Object> source = raw == null ? Map.of() : raw;
        for (String key : source.keySet()) {
            if (!DEFINITION_KEYS.contains(key)) {
                throw invalid("definition." + key, "视图定义不支持键 " + key);
            }
        }

        Object versionRaw = source.get("version");
        if (versionRaw != null && !isVersionOne(versionRaw)) {
            throw invalid("definition.version", "目前只支持 version=1");
        }

        Map<String, Object> filters = normalizeFilters(source.get("filters"));
        Map<String, Object> sort = normalizeSort(source.get("sort"));
        List<String> columns = normalizeColumns(source.get("columns"));

        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("version", 1);
        normalized.put("filters", filters);
        normalized.put("sort", sort);
        normalized.put("columns", columns);
        return normalized;
    }

    /** 规范化 + 序列化（写库的唯一入口）。 */
    public static String canonicalJson(Map<String, Object> raw) {
        try {
            return MAPPER.writeValueAsString(normalizeDefinition(raw));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("视图定义序列化失败", ex);
        }
    }

    /** 读库里的规范化 JSON。库里是坏数据属于服务端问题（500），不是客户端 400。 */
    public static Map<String, Object> parse(String json) {
        if (json == null || json.isBlank()) {
            return normalizeDefinition(null);
        }
        try {
            Map<String, Object> parsed = MAPPER.readValue(json,
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            return normalizeDefinition(parsed);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("库里的视图定义不是合法 JSON：" + json, ex);
        }
    }

    /**
     * 定义 → 查询参数（摊平），供 {@code ?viewId=} 复用列表那条解析路径（§5 R1）。
     *
     * <p>与 {@link PoolQueryParser} 是同一套参数名：{@code filters} 的每个键原样成为参数名，
     * 列表（多值）用逗号连接——于是「按视图查」与「手写同样的查询串」走完全相同的解析、
     * 相同的 WHERE，结果逐行一致（§8 S4 断言的正是这一点）。</p>
     */
    public static Map<String, String> toParams(Map<String, Object> definition) {
        Map<String, Object> normalized = normalizeDefinition(definition);
        Map<String, String> params = new LinkedHashMap<>();
        Object filters = normalized.get("filters");
        if (filters instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                Object value = entry.getValue();
                if (value instanceof Collection<?> list) {
                    List<String> parts = new ArrayList<>(list.size());
                    for (Object element : list) {
                        parts.add(String.valueOf(element));
                    }
                    if (!parts.isEmpty()) {
                        params.put(key, String.join(",", parts));
                    }
                } else if (value != null) {
                    params.put(key, String.valueOf(value));
                }
            }
        }
        return params;
    }

    /** 定义里的排序（已规范化，一定有值）。 */
    public static Sort sortOf(Map<String, Object> definition) {
        Map<String, Object> normalized = normalizeDefinition(definition);
        Object sort = normalized.get("sort");
        if (sort instanceof Map<?, ?> map) {
            String by = stringOr(map.get("by"), PoolQueryParser.DEFAULT_SORT_BY);
            boolean desc = !(map.get("desc") instanceof Boolean flag) || flag;
            return new Sort(by, desc);
        }
        return new Sort(PoolQueryParser.DEFAULT_SORT_BY, PoolQueryParser.DEFAULT_SORT_DESC);
    }

    /** 排序：字段名已在白名单内。 */
    public record Sort(String by, boolean desc) {
    }

    /** 定义里的列（已裁剪）。空列表 = 全部默认列。 */
    public static List<String> columnsOf(Map<String, Object> definition) {
        Object columns = normalizeDefinition(definition).get("columns");
        if (columns instanceof List<?> list) {
            List<String> result = new ArrayList<>(list.size());
            for (Object element : list) {
                result.add(String.valueOf(element));
            }
            return result;
        }
        return List.of();
    }

    // ------------------------------------------------------------------ 各段

    private static Map<String, Object> normalizeFilters(Object raw) {
        Map<String, Object> filters = new LinkedHashMap<>();
        if (raw == null) {
            return filters;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw invalid("definition.filters", "filters 必须是对象");
        }
        for (Object key : map.keySet()) {
            String name = String.valueOf(key);
            if (!isFilterKey(name)) {
                throw invalid("definition.filters." + name, "不支持的筛选维度 " + name);
            }
        }
        // 固定顺序：维度按参数表顺序，维度内 基础名 → __in → __ne → __isnull。
        for (String field : PoolQueryParser.fields()) {
            Object plain = mapValue(map, field);
            if (plain != null) {
                List<Object> values = filterValues(plain, field, "definition.filters." + field);
                if (!values.isEmpty()) {
                    filters.put(field, values);
                }
            }
            for (String suffix : List.of(PoolQueryParser.SUFFIX_IN, PoolQueryParser.SUFFIX_NE)) {
                Object value = mapValue(map, field + suffix);
                if (value != null) {
                    List<Object> values = filterValues(value, field, "definition.filters." + field + suffix);
                    if (!values.isEmpty()) {
                        filters.put(field + suffix, values);
                    }
                }
            }
            Object isnull = mapValue(map, field + PoolQueryParser.SUFFIX_ISNULL);
            if (isnull != null) {
                filters.put(field + PoolQueryParser.SUFFIX_ISNULL,
                        booleanOf(isnull, "definition.filters." + field + PoolQueryParser.SUFFIX_ISNULL));
            }
        }
        return filters;
    }

    private static boolean isFilterKey(String name) {
        for (String field : PoolQueryParser.fields()) {
            if (PoolQueryParser.keysOf(field).contains(name)) {
                return true;
            }
        }
        return false;
    }

    private static Object mapValue(Map<?, ?> map, String key) {
        return map.containsKey(key) ? map.get(key) : null;
    }

    /** 单个维度的取值 → 规范化列表（字符串维度 String，数字维度 Long，去重但保序）。 */
    private static List<Object> filterValues(Object raw, String field, String location) {
        List<Object> values = new ArrayList<>();
        if (raw instanceof Collection<?> collection) {
            for (Object element : collection) {
                addValue(values, element, field, location);
            }
        } else {
            addValue(values, raw, field, location);
        }
        if (values.size() > PoolQueryParser.MAX_VALUES) {
            throw invalid(location, "取值过多，上限 " + PoolQueryParser.MAX_VALUES);
        }
        return dedupe(values);
    }

    private static void addValue(List<Object> values, Object element, String field, String location) {
        if (element == null) {
            throw invalid(location, "筛选值不能为 null");
        }
        if (element instanceof Collection<?> || element instanceof Map<?, ?>) {
            throw invalid(location, "筛选值必须是标量或标量数组");
        }
        String text = String.valueOf(element).trim();
        if (text.isEmpty()) {
            throw invalid(location, "筛选值不能为空");
        }
        // 容忍 "POOLED,SCHEDULED" 这种「字符串里带逗号」的写法：与查询串的多值语义一致，
        // 前端从 URL 复制过来一整个串时不该保存成「一个叫 POOLED,SCHEDULED 的值」。
        for (String token : text.split(",", -1)) {
            String part = token.trim();
            if (part.isEmpty()) {
                throw invalid(location, "筛选值不能有空元素");
            }
            values.add(PoolQueryParser.numeric(field) ? number(part, location) : part);
        }
    }

    private static List<Object> dedupe(List<Object> values) {
        return new ArrayList<>(new LinkedHashSet<>(values));
    }

    private static Long number(String token, String location) {
        try {
            return Long.valueOf(token);
        } catch (NumberFormatException ex) {
            throw invalid(location, "需要整数，收到：" + token);
        }
    }

    private static Map<String, Object> normalizeSort(Object raw) {
        Map<String, Object> sort = new LinkedHashMap<>();
        if (raw == null) {
            sort.put("by", PoolQueryParser.DEFAULT_SORT_BY);
            sort.put("desc", PoolQueryParser.DEFAULT_SORT_DESC);
            return sort;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw invalid("definition.sort", "sort 必须是对象");
        }
        for (Object key : map.keySet()) {
            if (!SORT_KEYS.contains(String.valueOf(key))) {
                throw invalid("definition.sort." + key, "sort 不支持键 " + key);
            }
        }
        String by = map.get("by") == null
                ? PoolQueryParser.DEFAULT_SORT_BY
                : String.valueOf(map.get("by")).trim();
        if (!PoolQueryParser.SORTABLE.contains(by)) {
            throw invalid("definition.sort.by", "不支持按 " + by + " 排序");
        }
        Object descRaw = map.get("desc");
        boolean desc = descRaw == null ? PoolQueryParser.DEFAULT_SORT_DESC : booleanOf(descRaw, "definition.sort.desc");
        sort.put("by", by);
        sort.put("desc", desc);
        return sort;
    }

    private static boolean booleanOf(Object raw, String location) {
        if (raw instanceof Boolean flag) {
            return flag;
        }
        String text = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return switch (text) {
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> throw invalid(location, "需要 true/false，收到：" + raw);
        };
    }

    private static List<String> normalizeColumns(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof Collection<?> collection)) {
            throw invalid("definition.columns", "columns 必须是数组");
        }
        Set<String> columns = new LinkedHashSet<>();
        for (Object element : collection) {
            if (element == null) {
                continue;
            }
            String column = String.valueOf(element).trim();
            if (column.isEmpty()) {
                continue;
            }
            // 未知名静默裁剪：列是展示层白名单，前端版本更靠前时多传一列不该让保存失败。
            if (COLUMN_SET.contains(column)) {
                columns.add(column);
            }
        }
        return List.copyOf(columns);
    }

    private static boolean isVersionOne(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue() == 1L && number.doubleValue() == 1.0d;
        }
        return "1".equals(String.valueOf(raw).trim());
    }

    private static String stringOr(Object raw, String fallback) {
        return raw == null ? fallback : String.valueOf(raw);
    }

    private static ApiException invalid(String field, String message) {
        return new ApiException(400, "INVALID_VIEW_DEFINITION",
                "视图定义非法：" + message, Map.of("field", field, "reason", message));
    }
}

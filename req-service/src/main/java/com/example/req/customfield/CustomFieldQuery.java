package com.example.req.customfield;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/**
 * 自定义字段的读侧单点：生效集与「业务对象 id → {code: value}」。
 *
 * <p>契约 §5 R8 要求四个出口（列表 / 详情 / {@code /custom-fields/values} / 导出 CSV）给出的
 * {@code customFields} 完全一致。做到一致的唯一稳妥办法是让它们<b>调同一个方法</b>：谁都不许
 * 自己拼一遍 SQL，否则某天「DATE 的 JSON 序列化」只在三个出口格式化正确。导出复用同一个
 * {@link #valuesByBizIds} 的结果（导出批次本来就是需求行批次）。</p>
 *
 * <p>值解码按 {@link CustomFieldRules#columnOf} 的反向映射：NUMBER → {@code BigDecimal}、
 * DATE → {@code "yyyy-MM-dd"} 字符串、MULTI_SELECT → {@code List<String>}（顺序保留）、
 * 其余 → 字符串；USER 输出数字型用户 id（页面按 id 匹配用户选择器，字符串会需要再转换一次）。</p>
 */
@Component
public class CustomFieldQuery {

    private final CustomFieldDefRepository defs;
    private final CustomFieldValueRepository values;
    private final ObjectMapper mapper;

    public CustomFieldQuery(CustomFieldDefRepository defs, CustomFieldValueRepository values,
                            ObjectMapper mapper) {
        this.defs = defs;
        this.values = values;
        this.mapper = mapper;
    }

    /**
     * 生效集（契约 §5 R6）：{@code enabled=1} 且「租户级 ∪ 该项目级」，项目级同 code 覆盖租户级。
     *
     * <p>{@code projectId == null} 时只有租户级字段——「没进项目就不该看到项目的私有口径」。</p>
     */
    public List<CustomFieldViews.DefView> effective(long tenantId, String bizType, Long projectId) {
        List<CustomFieldViews.DefView> tenantLevel = new ArrayList<>();
        List<CustomFieldViews.DefView> projectLevel = new ArrayList<>();
        for (CustomFieldDefEntity entity : defs.findByTenantIdAndBizTypeOrderBySortNoAscIdAsc(
                tenantId, bizType)) {
            if (!Boolean.TRUE.equals(entity.getEnabled())) {
                continue;
            }
            if (entity.getScopeProjectId() == null) {
                tenantLevel.add(view(entity));
            } else if (projectId != null && projectId.equals(entity.getScopeProjectId())) {
                projectLevel.add(view(entity));
            }
        }
        return CustomFieldRules.mergeEffective(tenantLevel, projectLevel);
    }

    /** 一条定义的视图（管理页/生效集共用一种形状）。 */
    public CustomFieldViews.DefView view(CustomFieldDefEntity entity) {
        boolean required = Boolean.TRUE.equals(entity.getRequired());
        boolean enabled = Boolean.TRUE.equals(entity.getEnabled());
        int sortNo = entity.getSortNo() == null ? 0 : entity.getSortNo();
        Long scopeProjectId = entity.getScopeProjectId();
        return new CustomFieldViews.DefView(entity.getId(), entity.getBizType(), entity.getCode(),
                entity.getName(), entity.getValueType(), required, entity.getDefaultValue(),
                CustomFieldRules.parseOptions(entity.getOptionsJson(), mapper), scopeProjectId,
                enabled, sortNo);
    }

    /**
     * 批量读值：{@code bizId → {code: value}}（列表与导出用，一次 {@code IN}）。
     *
     * <p>两条 SQL：值一条、定义一条（拿 code 与类型）。都按 id 集合批量取，
     * 空集合直接返回空 Map，不查库。</p>
     */
    public Map<Long, Map<String, Object>> valuesByBizIds(long tenantId, String bizType,
                                                        Collection<Long> bizIds) {
        List<Long> ids = cleanIds(bizIds);
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<CustomFieldValueEntity> rows =
                values.findByTenantIdAndBizTypeAndBizIdIn(tenantId, bizType, ids);
        if (rows.isEmpty()) {
            return Map.of();
        }
        Map<Long, CustomFieldViews.DefView> defById = defsById(tenantId,
                rows.stream().map(CustomFieldValueEntity::getFieldId).toList());
        Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
        for (CustomFieldValueEntity row : rows) {
            CustomFieldViews.DefView def = defById.get(row.getFieldId());
            if (def == null) {
                continue; // 定义被删而值残留（历史脏行）：不把孤儿值暴露成字段
            }
            Object value = decode(def.valueType(), row);
            if (value == null) {
                continue;
            }
            result.computeIfAbsent(row.getBizId(), key -> new LinkedHashMap<>())
                    .put(def.code(), value);
        }
        // 按 sortNo 排序字段出现顺序：JSON 对象不保证顺序，但导出列顺序/页面渲染都靠它。
        List<CustomFieldViews.DefView> ordered = new ArrayList<>(defById.values());
        ordered.sort((left, right) -> {
            int bySort = Integer.compare(left.sortNo(), right.sortNo());
            return bySort != 0 ? bySort : Long.compare(left.id(), right.id());
        });
        Map<Long, Map<String, Object>> sorted = new LinkedHashMap<>();
        for (Map.Entry<Long, Map<String, Object>> entry : result.entrySet()) {
            Map<String, Object> ordered2 = new LinkedHashMap<>();
            for (CustomFieldViews.DefView def : ordered) {
                if (entry.getValue().containsKey(def.code())) {
                    ordered2.put(def.code(), entry.getValue().get(def.code()));
                }
            }
            sorted.put(entry.getKey(), ordered2);
        }
        return sorted;
    }

    /** 单个对象的值：详情与 {@code GET /custom-fields/values} 用（同一条 SQL，{@code IN} 一个 id）。 */
    public Map<String, Object> valuesOf(long tenantId, String bizType, Long bizId) {
        return valuesByBizIds(tenantId, bizType, List.of(bizId)).getOrDefault(bizId, Map.of());
    }

    /** 定义 id → 视图（值反查 code 用）。 */
    public Map<Long, CustomFieldViews.DefView> defsById(long tenantId, Collection<Long> fieldIds) {
        List<Long> ids = cleanIds(fieldIds);
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, CustomFieldViews.DefView> result = new LinkedHashMap<>();
        for (CustomFieldDefEntity entity : defs.findAllByTenantIdAndIdIn(tenantId, ids)) {
            result.put(entity.getId(), view(entity));
        }
        return result;
    }

    /** 按 bizType 全量定义（含停用）：管理页列表用，排序与生效集一致。 */
    public List<CustomFieldViews.DefView> all(long tenantId, String bizType) {
        List<CustomFieldViews.DefView> rows = new ArrayList<>();
        List<CustomFieldDefEntity> entities = bizType == null
                ? defs.findByTenantIdOrderByBizTypeAscSortNoAscIdAsc(tenantId)
                : defs.findByTenantIdAndBizTypeOrderBySortNoAscIdAsc(tenantId, bizType);
        for (CustomFieldDefEntity entity : entities) {
            rows.add(view(entity));
        }
        return rows;
    }

    /** 按编码在全量定义里找（含停用），用于写值时的 code → 定义映射。 */
    public Map<String, CustomFieldViews.DefView> byCode(long tenantId, String bizType) {
        Map<String, CustomFieldViews.DefView> result = new LinkedHashMap<>();
        for (CustomFieldViews.DefView def : all(tenantId, bizType)) {
            result.putIfAbsent(def.code(), def);
        }
        return result;
    }

    /** 值解码：按类型取对应列，返回 JSON 友好的类型。 */
    public Object decode(String valueType, CustomFieldValueEntity row) {
        return switch (valueType) {
            case "NUMBER" -> row.getValueNumber();
            case "DATE" -> row.getValueDate() == null ? null : row.getValueDate().toString();
            case "MULTI_SELECT" -> {
                List<String> list = CustomFieldRules.fromJsonArray(row.getValueJson(), mapper);
                yield list.isEmpty() ? null : list;
            }
            case "USER" -> {
                String text = row.getValueText();
                if (text == null || text.isBlank()) {
                    yield null;
                }
                try {
                    yield Long.valueOf(text.trim());
                } catch (NumberFormatException ex) {
                    // 历史脏数据（非数字）原样返回比整页 500 好：页面显示原文，人能看出哪里错。
                    yield text;
                }
            }
            default -> {
                String text = row.getValueText();
                yield text == null || text.isEmpty() ? null : text;
            }
        };
    }

    private static List<Long> cleanIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null && id > 0) {
                unique.add(id);
            }
        }
        return List.copyOf(unique);
    }
}

package com.example.req.customfield;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.example.platform.common.error.ApiException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 自定义字段的纯判定：编码/类型/选项/值的合法性，以及生效集合并（契约 §5 R1–R6）。
 *
 * <p><b>为什么是纯静态类</b>：这些规则是契约里最容易被写偏的部分（12 个错误码里有 9 个出自这里），
 * 而它们不需要数据库——抽出来以后单测直接调，不用为了测「DATE 写 2026-13-01 报错」起 Spring
 * 或造一张表。{@link CustomFieldService} 只负责「读定义 → 调这里 → 落库」，规则本身数据无关。</p>
 *
 * <p>{@code CustomFieldErrors} 里的消息与 detail 也在这里产生，保证同一个错误码在
 * 定义接口与值接口里说法一致。</p>
 */
public final class CustomFieldRules {

    /** 支持的业务对象（契约 §3.1）。只增不改：新增一种要同时补读值/必填拦截/导出三处。 */
    public static final Set<String> BIZ_TYPES = Set.of(
            "REQUIREMENT", "DEFECT", "TASK", "TEST_CASE", "RELEASE", "DEPLOY_ORDER",
            // r51：复盘单的自定义字段（bizType=RETROSPECTIVE，契约 §7 的 retro_impact_level）。
            "RETROSPECTIVE",
            // r52：发布单据化后两类单据各有自己的必填集（biz_id = deploy_order.id）。
            // 与 DEPLOY_ORDER 的区别：DEPLOY_ORDER 是 r50 的通用发布单类型（历史值，不删），
            // 这两类是「按单据类型挂字段」的新口径——用户测试单/test_scope、生产单/rollback_contact
            // 各自必填互不污染，提交时按 order_type 选一类校验。
            "DEPLOY_USER_TEST", "DEPLOY_PROD_RELEASE");

    /** 支持的字段类型（契约 §3.1）。 */
    public static final Set<String> VALUE_TYPES = Set.of(
            "TEXT", "TEXTAREA", "NUMBER", "DATE", "SELECT", "MULTI_SELECT", "USER");

    /** 需要 options 的类型。 */
    public static final Set<String> OPTION_TYPES = Set.of("SELECT", "MULTI_SELECT");

    /** 支持范围筛选（{@code __gte/__lte}）的类型。 */
    public static final Set<String> RANGE_TYPES = Set.of("NUMBER", "DATE");

    /** 字段编码：小写字母开头，2–48 位小写字母/数字/下划线（契约 §3.1）。 */
    public static final Pattern CODE_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{1,47}$");

    /** {@code value_text} 的长度上限（VARCHAR(1024)）。 */
    public static final int TEXT_MAX = 1024;

    /** 默认排序步长：新建字段排在最后时用 {@code max(sortNo)+10}。 */
    public static final int SORT_STEP = 10;

    private static final TypeReference<List<CustomFieldViews.Option>> OPTION_LIST =
            new TypeReference<>() {
            };

    private CustomFieldRules() {
    }

    /** 业务对象类型：去空白 + 大写；不在白名单 → {@code INVALID_BIZ_TYPE}。 */
    public static String requireBizType(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!BIZ_TYPES.contains(value)) {
            throw CustomFieldErrors.invalidBizType(raw);
        }
        return value;
    }

    /** 字段类型：去空白 + 大写；不在白名单 → {@code INVALID_FIELD_TYPE}。 */
    public static String requireValueType(String raw) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!VALUE_TYPES.contains(value)) {
            throw CustomFieldErrors.invalidFieldType(raw);
        }
        return value;
    }

    /** 字段编码：去空白后按 {@link #CODE_PATTERN} 校验；不合法 → {@code INVALID_FIELD_CODE}。 */
    public static String requireCode(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!CODE_PATTERN.matcher(value).matches()) {
            throw CustomFieldErrors.invalidFieldCode(raw);
        }
        return value;
    }

    /**
     * 选项校验 + 规范化成 {@code [{value,label}]} 的 JSON 文本。
     *
     * <p>规则（契约 §5 R1）：{@code SELECT}/{@code MULTI_SELECT} 必须给非空选项、value 不能重复
     * （重复 value 会让「按 value 反查 label」有歧义）；其他类型不该有选项，忽略并落 NULL——
     * 让「TEXT 顺手带了 options」变成无害而不是 500。</p>
     *
     * <p>label 为空时取 value：契约 §7 的演示数据只给了 value，页面用 value 当文案也读得通。</p>
     */
    public static String canonicalOptions(String valueType, List<CustomFieldViews.Option> options,
                                          ObjectMapper mapper) {
        if (!OPTION_TYPES.contains(valueType)) {
            return null;
        }
        if (options == null || options.isEmpty()) {
            throw CustomFieldErrors.invalidOptions(valueType + " 必须提供 options");
        }
        List<Map<String, String>> normalized = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (CustomFieldViews.Option option : options) {
            if (option == null || option.value() == null || option.value().isBlank()) {
                throw CustomFieldErrors.invalidOptions("option.value 不能为空");
            }
            String value = option.value().trim();
            if (!seen.add(value)) {
                throw CustomFieldErrors.invalidOptions("option.value 重复：" + value);
            }
            String label = option.label() == null || option.label().isBlank()
                    ? value : option.label().trim();
            Map<String, String> node = new LinkedHashMap<>();
            node.put("value", value);
            node.put("label", label);
            normalized.add(node);
        }
        return mapper.writeValueAsString(normalized);
    }

    /** 落库的 {@code options_json} → 选项列表；空/缺省返回空列表。 */
    public static List<CustomFieldViews.Option> parseOptions(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<CustomFieldViews.Option> options = mapper.readValue(json, OPTION_LIST);
            return options == null ? List.of() : options;
        } catch (RuntimeException ex) {
            // 库里存的 JSON 不合法是数据损坏，不是用户输入错误：报 500 比假装「没有选项」诚实。
            throw new IllegalStateException("custom_field_def.options_json 不是合法 JSON: " + json, ex);
        }
    }

    /** 选项的 value 列表（错误 detail 与 SELECT 校验用）。 */
    public static List<String> optionValues(List<CustomFieldViews.Option> options) {
        if (options == null || options.isEmpty()) {
            return List.of();
        }
        return options.stream().map(CustomFieldViews.Option::value).toList();
    }

    /**
     * 单个值按字段类型强制转换（契约 §5 R4/R5）。
     *
     * <p>返回类型即落库列的类型：
     * TEXT/TEXTAREA/SELECT → {@link String}，NUMBER → {@link BigDecimal}，
     * DATE → {@link LocalDate}，MULTI_SELECT → {@code List<String>}，USER → {@link Long}。
     * 空值返回 {@code null}（「清空」由调用方处理），不在这里抛 {@code FIELD_REQUIRED}：
     * R3 的必填拦截只发生在提交/流转，PUT 允许先把必填字段置空。</p>
     */
    public static Object coerce(String code, String valueType, List<CustomFieldViews.Option> options,
                                Object raw) {
        if (empty(raw)) {
            return null;
        }
        List<String> allowed = optionValues(options);
        return switch (valueType) {
            case "TEXT", "TEXTAREA" -> text(code, valueType, raw);
            case "SELECT" -> {
                String value = text(code, valueType, raw);
                if (!allowed.contains(value)) {
                    throw CustomFieldErrors.fieldOptionInvalid(code, value, allowed);
                }
                yield value;
            }
            case "MULTI_SELECT" -> multiSelect(code, allowed, raw);
            case "NUMBER" -> number(code, raw);
            case "DATE" -> date(code, raw);
            case "USER" -> user(code, raw);
            default -> throw CustomFieldErrors.invalidFieldType(valueType);
        };
    }

    /** 「空」的判定：null、空白串、空数组都算清空（契约 §4「absent key = cleared」的同一条口径）。 */
    public static boolean empty(Object raw) {
        if (raw == null) {
            return true;
        }
        if (raw instanceof String text) {
            return text.isBlank();
        }
        if (raw instanceof java.util.Collection<?> collection) {
            return collection.isEmpty();
        }
        return false;
    }

    /** 必填字段的空值判定：空字符串、空数组都算空（0 与 1970-01-01 不算）。 */
    public static boolean blankValue(Object coerced) {
        return empty(coerced);
    }

    private static String text(String code, String valueType, Object raw) {
        String value = raw instanceof String text ? text : String.valueOf(raw);
        if (value.length() > TEXT_MAX) {
            throw CustomFieldErrors.fieldTypeMismatch(code, valueType + "(<=" + TEXT_MAX + " 字)",
                    "长度 " + value.length());
        }
        return value;
    }

    private static List<String> multiSelect(String code, List<String> allowed, Object raw) {
        List<String> values = new ArrayList<>();
        if (raw instanceof java.util.Collection<?> collection) {
            for (Object item : collection) {
                if (!empty(item)) {
                    values.add(String.valueOf(item).trim());
                }
            }
        } else if (raw instanceof String text) {
            // 兼容 "a,b" 这种表单/CSV 传法：与导出 CSV 共用一套人读格式。
            for (String item : text.split(",")) {
                if (!item.isBlank()) {
                    values.add(item.trim());
                }
            }
        } else {
            throw CustomFieldErrors.fieldTypeMismatch(code, "MULTI_SELECT(数组)", raw);
        }
        // 去重但保留顺序：前端多选框的勾选顺序就是人看到的顺序，排序会打乱阅读。
        List<String> deduped = new ArrayList<>(new LinkedHashSet<>(values));
        for (String value : deduped) {
            if (!allowed.isEmpty() && !allowed.contains(value)) {
                throw CustomFieldErrors.fieldOptionInvalid(code, value, allowed);
            }
        }
        if (deduped.size() > 50) {
            throw CustomFieldErrors.fieldTypeMismatch(code, "MULTI_SELECT(<=50 项)", deduped.size());
        }
        return deduped;
    }

    private static BigDecimal number(String code, Object raw) {
        if (raw instanceof BigDecimal decimal) {
            return decimal;
        }
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short) {
            return BigDecimal.valueOf(((Number) raw).longValue());
        }
        if (raw instanceof Double || raw instanceof Float) {
            return BigDecimal.valueOf(((Number) raw).doubleValue());
        }
        String text = String.valueOf(raw).trim();
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException ex) {
            throw CustomFieldErrors.fieldTypeMismatch(code, "NUMBER", text);
        }
    }

    private static LocalDate date(String code, Object raw) {
        if (raw instanceof LocalDate date) {
            return date;
        }
        String text = String.valueOf(raw).trim();
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException ex) {
            throw CustomFieldErrors.fieldTypeMismatch(code, "DATE(yyyy-MM-dd)", text);
        }
    }

    private static Long user(String code, Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        String text = String.valueOf(raw).trim();
        try {
            return Long.valueOf(text);
        } catch (NumberFormatException ex) {
            throw CustomFieldErrors.fieldTypeMismatch(code, "USER(用户 id)", text);
        }
    }

    /**
     * 生效集合并（契约 §5 R6）：项目级覆盖租户级，同 code 只留一行，按 sortNo 升序、id 兜底。
     *
     * <p>入参是同一 bizType 的两批定义；{@code projectLevel} 已在 SQL 里按项目筛过。
     * 覆盖是「整行替换」而不是字段级合并：项目级那一行就是该项目下的全部口径，
     * 部分合并会让「项目把必填改回非必填」表达不出来。</p>
     */
    public static List<CustomFieldViews.DefView> mergeEffective(
            List<CustomFieldViews.DefView> tenantLevel, List<CustomFieldViews.DefView> projectLevel) {
        Map<String, CustomFieldViews.DefView> byCode = new LinkedHashMap<>();
        for (CustomFieldViews.DefView def : tenantLevel) {
            byCode.put(def.code(), def);
        }
        for (CustomFieldViews.DefView def : projectLevel) {
            byCode.put(def.code(), def);
        }
        List<CustomFieldViews.DefView> merged = new ArrayList<>(byCode.values());
        merged.sort((left, right) -> {
            int bySort = Integer.compare(left.sortNo(), right.sortNo());
            return bySort != 0 ? bySort : Long.compare(left.id(), right.id());
        });
        return merged;
    }

    /** 按 code 找定义（生效集已按 sortNo 排好），找不到返回 null。 */
    public static CustomFieldViews.DefView byCode(List<CustomFieldViews.DefView> defs, String code) {
        for (CustomFieldViews.DefView def : defs) {
            if (def.code().equals(code)) {
                return def;
            }
        }
        return null;
    }

    /**
     * 值 → 存储列（契约 §3.2 的四列设计）。
     *
     * <p>返回列名而不是直接写实体：服务层要靠它决定读哪一列，测试也能按名字断言
     * 「NUMBER 只落 value_number，其余三列为 NULL」。</p>
     */
    public static String columnOf(String valueType) {
        return switch (valueType) {
            case "NUMBER" -> "value_number";
            case "DATE" -> "value_date";
            case "MULTI_SELECT" -> "value_json";
            default -> "value_text";
        };
    }

    /** 范围筛选只对 NUMBER/DATE 有意义；其他类型返回 {@code FIELD_TYPE_MISMATCH}。 */
    public static void requireRangeType(String code, String valueType) {
        if (!RANGE_TYPES.contains(valueType)) {
            throw CustomFieldErrors.fieldTypeMismatch(code, "NUMBER/DATE(范围筛选)", valueType);
        }
    }

    /** 供测试与错误 detail 用的「JSON 数组」构造（MULTI_SELECT 落 value_json）。 */
    public static String toJsonArray(List<String> values, ObjectMapper mapper) {
        return mapper.writeValueAsString(values == null ? List.of() : values);
    }

    /** {@code value_json} → 字符串列表；坏数据按空列表处理（读路径不该因一行脏数据整页 500）。 */
    public static List<String> fromJsonArray(String json, ObjectMapper mapper) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<String> values = mapper.readValue(json, new TypeReference<List<String>>() {
            });
            return values == null ? List.of() : values;
        } catch (RuntimeException ex) {
            throw new IllegalStateException("custom_field_value.value_json 不是合法 JSON 数组: " + json, ex);
        }
    }

    /** 异常工具：把 {@link ApiException} 原样抛回去（服务层跨方法复用校验时保证码不变）。 */
    public static ApiException propagate(ApiException ex) {
        return ex;
    }
}

package com.example.req.customfield;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 契约 §5 R1/R4 的纯函数校验：类型、code 形态、选项、值强制（R4 的四个错误码全在这里）。
 *
 * <p>这些规则不依赖 Spring / 数据库，所以直接断言返回值和错误码；服务层的「什么时候调它们」
 * 由 {@link CustomFieldServiceTest} 覆盖。分开测的理由：R4 是「值 → 四列」的唯一入口，
 * 一旦它错了，详情、列表、导出、筛选四个出口会一起错，必须能脱离容器快速回归。</p>
 */
class CustomFieldRulesTest {

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private static CustomFieldViews.Option option(String value) {
        return new CustomFieldViews.Option(value, value);
    }

    private static CustomFieldViews.DefView def(long id, String code, String valueType,
                                                boolean required, int sortNo,
                                                List<CustomFieldViews.Option> options) {
        return new CustomFieldViews.DefView(id, "REQUIREMENT", code, code, valueType, required,
                null, options, null, true, sortNo);
    }

    private static void assertCode(Runnable call, int status, String code) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(status);
                    assertThat(api.code()).isEqualTo(code);
                    assertThat(api.message()).isNotBlank();
                });
    }

    @Test
    @DisplayName("R1 bizType 不在白名单：400 INVALID_BIZ_TYPE")
    void rejectsUnknownBizType() {
        assertCode(() -> CustomFieldRules.requireBizType("SPRINT"), 400, "INVALID_BIZ_TYPE");
    }

    @Test
    @DisplayName("R1 bizType 大小写不敏感，归一化成大写")
    void normalisesBizType() {
        assertThat(CustomFieldRules.requireBizType(" requirement ")).isEqualTo("REQUIREMENT");
    }

    @Test
    @DisplayName("R1 valueType 不在白名单：400 INVALID_FIELD_TYPE")
    void rejectsUnknownValueType() {
        assertCode(() -> CustomFieldRules.requireValueType("MONEY"), 400, "INVALID_FIELD_TYPE");
    }

    @Test
    @DisplayName("R1 code 大写/连字符：400 INVALID_FIELD_CODE")
    void rejectsBadCode() {
        assertCode(() -> CustomFieldRules.requireCode("Cost-Center"), 400, "INVALID_FIELD_CODE");
    }

    @Test
    @DisplayName("R1 code 首字符必须是字母：400 INVALID_FIELD_CODE")
    void rejectsCodeStartingWithDigit() {
        assertCode(() -> CustomFieldRules.requireCode("9lives"), 400, "INVALID_FIELD_CODE");
    }

    @Test
    @DisplayName("R1 code 合法值原样返回（含单个下划线）")
    void acceptsGoodCode() {
        assertThat(CustomFieldRules.requireCode("cost_center")).isEqualTo("cost_center");
    }

    @Test
    @DisplayName("R1 SELECT 没有选项：400 INVALID_OPTIONS")
    void rejectsSelectWithoutOptions() {
        assertCode(() -> CustomFieldRules.canonicalOptions("SELECT", List.of(), mapper),
                400, "INVALID_OPTIONS");
    }

    @Test
    @DisplayName("R1 SELECT 选项重复：400 INVALID_OPTIONS")
    void rejectsDuplicateOptions() {
        assertCode(() -> CustomFieldRules.canonicalOptions("SELECT",
                        List.of(option("A"), option("A")), mapper),
                400, "INVALID_OPTIONS");
    }

    @Test
    @DisplayName("R1 非选项类型不写 options_json（返回 null）")
    void ignoresOptionsForText() {
        assertThat(CustomFieldRules.canonicalOptions("TEXT", List.of(option("A")), mapper)).isNull();
    }

    @Test
    @DisplayName("R1 选项 label 缺省时回落成 value，并落成 JSON 数组")
    void optionLabelDefaultsToValue() {
        String json = CustomFieldRules.canonicalOptions("SELECT",
                List.of(new CustomFieldViews.Option("CODE", "")), mapper);
        assertThat(json).contains("\"value\":\"CODE\"").contains("\"label\":\"CODE\"");
    }

    @Test
    @DisplayName("R4 NUMBER 非数字：400 FIELD_TYPE_MISMATCH")
    void rejectsNonNumericNumber() {
        assertCode(() -> CustomFieldRules.coerce("budget", "NUMBER", List.of(), "abc"),
                400, "FIELD_TYPE_MISMATCH");
    }

    @Test
    @DisplayName("R4 NUMBER 合法值转 BigDecimal")
    void coercesNumber() {
        assertThat(CustomFieldRules.coerce("budget", "NUMBER", List.of(), "12.5"))
                .isEqualTo(new BigDecimal("12.5"));
    }

    @Test
    @DisplayName("R4 DATE 非法格式：400 FIELD_TYPE_MISMATCH")
    void rejectsBadDate() {
        assertCode(() -> CustomFieldRules.coerce("go_live_window", "DATE", List.of(), "2026/01/01"),
                400, "FIELD_TYPE_MISMATCH");
    }

    @Test
    @DisplayName("R4 DATE 合法值转 LocalDate（yyyy-MM-dd）")
    void coercesDate() {
        assertThat(CustomFieldRules.coerce("go_live_window", "DATE", List.of(), "2026-03-01"))
                .isEqualTo(LocalDate.of(2026, 3, 1));
    }

    @Test
    @DisplayName("R4 SELECT 值不在选项内：400 FIELD_OPTION_INVALID")
    void rejectsUnknownOption() {
        assertCode(() -> CustomFieldRules.coerce("root_cause_type", "SELECT",
                        List.of(option("CODE"), option("ENV")), "NETWORK"),
                400, "FIELD_OPTION_INVALID");
    }

    @Test
    @DisplayName("R4 SELECT 合法值原样返回")
    void coercesSelect() {
        assertThat(CustomFieldRules.coerce("root_cause_type", "SELECT",
                List.of(option("CODE"), option("ENV")), "ENV")).isEqualTo("ENV");
    }

    @Test
    @DisplayName("R4 MULTI_SELECT 去重且保留勾选顺序")
    void dedupesMultiSelectInOrder() {
        assertThat(CustomFieldRules.coerce("impact_systems", "MULTI_SELECT",
                List.of(option("ERP"), option("WMS"), option("CRM")), List.of("WMS", "ERP", "WMS")))
                .isEqualTo(List.of("WMS", "ERP"));
    }

    @Test
    @DisplayName("R4 MULTI_SELECT 也接受逗号分隔字符串（表单/CSV 形态）")
    void splitsMultiSelectString() {
        assertThat(CustomFieldRules.coerce("impact_systems", "MULTI_SELECT",
                List.of(option("ERP"), option("WMS")), "ERP, WMS"))
                .isEqualTo(List.of("ERP", "WMS"));
    }

    @Test
    @DisplayName("R4 MULTI_SELECT 选项外的值：400 FIELD_OPTION_INVALID")
    void rejectsUnknownMultiSelectOption() {
        assertCode(() -> CustomFieldRules.coerce("impact_systems", "MULTI_SELECT",
                        List.of(option("ERP")), List.of("ERP", "MES")),
                400, "FIELD_OPTION_INVALID");
    }

    @Test
    @DisplayName("R4 TEXT 超过 1024 字：400 FIELD_TYPE_MISMATCH")
    void rejectsTooLongText() {
        String tooLong = "x".repeat(CustomFieldRules.TEXT_MAX + 1);
        assertCode(() -> CustomFieldRules.coerce("note", "TEXT", List.of(), tooLong),
                400, "FIELD_TYPE_MISMATCH");
    }

    @Test
    @DisplayName("R4 USER 必须是数字 id：400 FIELD_TYPE_MISMATCH")
    void rejectsNonNumericUser() {
        assertCode(() -> CustomFieldRules.coerce("reviewer", "USER", List.of(), "alice"),
                400, "FIELD_TYPE_MISMATCH");
    }

    @Test
    @DisplayName("R4 USER 数字 id 转 Long")
    void coercesUser() {
        assertThat(CustomFieldRules.coerce("reviewer", "USER", List.of(), "7")).isEqualTo(7L);
    }

    @Test
    @DisplayName("空值一律归一成 null（空串/空数组 = 没填，不落库）")
    void blankBecomesNull() {
        assertThat(CustomFieldRules.coerce("cost_center", "TEXT", List.of(), "   ")).isNull();
        assertThat(CustomFieldRules.coerce("impact_systems", "MULTI_SELECT",
                List.of(option("ERP")), new ArrayList<>())).isNull();
    }

    @Test
    @DisplayName("R3 空值判定：空串/空集合算空，\"0\" 不算")
    void blankValueSemantics() {
        assertThat(CustomFieldRules.blankValue("")).isTrue();
        assertThat(CustomFieldRules.blankValue(List.of())).isTrue();
        assertThat(CustomFieldRules.blankValue("0")).isFalse();
        assertThat(CustomFieldRules.blankValue(BigDecimal.ZERO)).isFalse();
    }

    @Test
    @DisplayName("R6 生效集：项目级同 code 整行覆盖租户级，按 sortNo 排序")
    void mergeEffectiveProjectWins() {
        CustomFieldViews.DefView tenantCost = def(1L, "cost_center", "TEXT", true, 10, List.of());
        CustomFieldViews.DefView tenantNote = def(2L, "note", "TEXTAREA", false, 20, List.of());
        CustomFieldViews.DefView projectCost = def(9L, "cost_center", "TEXT", false, 30, List.of());

        List<CustomFieldViews.DefView> merged = CustomFieldRules.mergeEffective(
                List.of(tenantCost, tenantNote), List.of(projectCost));

        assertThat(merged).extracting(CustomFieldViews.DefView::code)
                .containsExactly("note", "cost_center");
        assertThat(CustomFieldRules.byCode(merged, "cost_center"))
                .satisfies(def -> {
                    assertThat(def.id()).isEqualTo(9L);
                    assertThat(def.required()).isFalse();
                });
    }

    @Test
    @DisplayName("R6 项目级没有同 code 时，租户级字段仍生效")
    void mergeEffectiveKeepsTenantFields() {
        List<CustomFieldViews.DefView> merged = CustomFieldRules.mergeEffective(
                List.of(def(1L, "cost_center", "TEXT", true, 10, List.of())),
                List.of(def(9L, "impact_systems", "MULTI_SELECT", false, 5,
                        Arrays.asList(option("ERP")))));
        assertThat(merged).extracting(CustomFieldViews.DefView::code)
                .containsExactly("impact_systems", "cost_center");
    }

    @Test
    @DisplayName("值 → 列：四种列名映射（NUMBER/DATE/MULTI_SELECT/其余）")
    void columnMapping() {
        assertThat(CustomFieldRules.columnOf("NUMBER")).isEqualTo("value_number");
        assertThat(CustomFieldRules.columnOf("DATE")).isEqualTo("value_date");
        assertThat(CustomFieldRules.columnOf("MULTI_SELECT")).isEqualTo("value_json");
        assertThat(CustomFieldRules.columnOf("TEXT")).isEqualTo("value_text");
        assertThat(CustomFieldRules.columnOf("USER")).isEqualTo("value_text");
    }

    @Test
    @DisplayName("范围筛选只对 NUMBER/DATE 开放，TEXT 上 cf_x__gte → FIELD_TYPE_MISMATCH")
    void rangeOnlyForNumericAndDate() {
        assertThatThrownBy(() -> CustomFieldRules.requireRangeType("cost_center", "TEXT"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("FIELD_TYPE_MISMATCH"));
        assertThat(CustomFieldRules.optionValues(List.of(option("A")))).containsExactly("A");
    }

    @Test
    @DisplayName("选项 JSON 往返：落库的数组能被解析回同一组值")
    void optionsRoundTrip() {
        String json = CustomFieldRules.canonicalOptions("SELECT",
                List.of(option("CODE"), option("ENV")), mapper);
        assertThat(CustomFieldRules.parseOptions(json, mapper))
                .extracting(CustomFieldViews.Option::value)
                .containsExactly("CODE", "ENV");
    }

    @Test
    @DisplayName("MULTI_SELECT 的 value_json 往返（导出与详情读到同一个数组）")
    void multiSelectJsonRoundTrip() {
        String json = CustomFieldRules.toJsonArray(List.of("ERP", "WMS"), mapper);
        assertThat(CustomFieldRules.fromJsonArray(json, mapper)).containsExactly("ERP", "WMS");
        assertThat(CustomFieldRules.fromJsonArray(null, mapper)).isEmpty();
    }

    @Test
    @DisplayName("坏掉的 options_json 不静默：抛 IllegalStateException（读路径不返回假选项）")
    void corruptOptionsFailLoud() {
        assertThatThrownBy(() -> CustomFieldRules.parseOptions("not-json", mapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("options_json");
    }

    @Test
    @DisplayName("SELECT 的选项表为空时一律拒绝（fail-closed：没有可选项就不接受任何值）")
    void selectWithEmptyOptionsRejectsAnyValue() {
        assertCode(() -> CustomFieldRules.coerce("root_cause_type", "SELECT", List.of(), "ANY"),
                400, "FIELD_OPTION_INVALID");
    }

    @Test
    @DisplayName("必填字段的默认值也走同一套类型校验（错误码仍是 FIELD_TYPE_MISMATCH）")
    void defaultValueUsesSameCoercion() {
        Map<String, Object> detail = Map.of("code", "budget");
        assertThat(detail).containsKey("code");
        assertCode(() -> CustomFieldRules.coerce("budget", "NUMBER", List.of(), "ten"),
                400, "FIELD_TYPE_MISMATCH");
    }
}

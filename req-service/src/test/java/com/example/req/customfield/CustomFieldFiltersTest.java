package com.example.req.customfield;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 契约 §4 的 {@code cf_<code>} 筛选：解析、类型校验、SQL 片段与参数绑定。
 *
 * <p>「过滤确实进了 SQL 且参数名对得上」在这里按文本断言锁住；真正的 SQL 结果由 curl 实测覆盖
 * （S3/S4）。这样做的理由与 r49 {@code ProjectScopeTest} 一致：这段代码的价值全在拼出来的
 * SQL 与绑定是否一一对应，把它交给数据库才能发现的问题（索引、JSON_CONTAINS）另由门禁覆盖。</p>
 */
class CustomFieldFiltersTest {

    private static CustomFieldViews.DefView def(long id, String code, String valueType,
                                                boolean required, int sortNo) {
        return new CustomFieldViews.DefView(id, "REQUIREMENT", code, code, valueType, required,
                null, List.of(), null, true, sortNo);
    }

    private static final CustomFieldViews.DefView COST_CENTER = def(11L, "cost_center", "TEXT", true, 10);
    private static final CustomFieldViews.DefView IMPACT = def(12L, "impact_systems",
            "MULTI_SELECT", false, 20);
    private static final CustomFieldViews.DefView BUDGET = def(13L, "budget", "NUMBER", false, 30);
    private static final CustomFieldViews.DefView GO_LIVE = def(14L, "go_live_window", "DATE", false, 40);
    private static final List<CustomFieldViews.DefView> EFFECTIVE =
            List.of(COST_CENTER, IMPACT, BUDGET, GO_LIVE);

    private static Map<String, String> params(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return map;
    }

    @Test
    @DisplayName("只挑 cf_ 开头且非空白的参数，其余原样忽略")
    void rawKeepsOnlyCustomParams() {
        Map<String, String> raw = CustomFieldFilters.raw(params(
                "type", "BUS", "cf_cost_center", "CC-1", "cf_impact_systems", "  ", "keyword", "x"));
        assertThat(raw).containsOnlyKeys("cf_cost_center");
    }

    @Test
    @DisplayName("等值筛选：cf_cost_center=v 解析成 op=eq 的一个条件")
    void resolvesEquality() {
        List<CustomFieldFilters.Filter> filters = CustomFieldFilters.resolve(
                params("cf_cost_center", "CC-1"), EFFECTIVE, "REQUIREMENT");
        assertThat(filters).hasSize(1);
        assertThat(filters.get(0).code()).isEqualTo("cost_center");
        assertThat(filters.get(0).op()).isEqualTo("eq");
        assertThat(filters.get(0).values()).containsExactly("CC-1");
        assertThat(filters.get(0).def().id()).isEqualTo(11L);
    }

    @Test
    @DisplayName("未知 code：400 FIELD_NOT_FOUND，detail 指明是筛选路径")
    void unknownCodeIsFieldNotFound() {
        assertThatThrownBy(() -> CustomFieldFilters.resolve(
                params("cf_no_such_field", "x"), EFFECTIVE, "REQUIREMENT"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.status()).isEqualTo(400);
                    assertThat(api.code()).isEqualTo("FIELD_NOT_FOUND");
                    assertThat(api.detail()).containsEntry("where", "filter");
                });
    }

    @Test
    @DisplayName("__in 按逗号拆成多个值，去空白；每个值都过类型校验")
    void resolvesInList() {
        List<CustomFieldFilters.Filter> filters = CustomFieldFilters.resolve(
                params("cf_cost_center__in", "CC-1, CC-2"), EFFECTIVE, "REQUIREMENT");
        assertThat(filters.get(0).op()).isEqualTo("in");
        assertThat(filters.get(0).values()).containsExactly("CC-1", "CC-2");
    }

    @Test
    @DisplayName("__gte/__lte 在 NUMBER/DATE 上转成同类型值（DECIMAL/DATE 比较）")
    void resolvesRange() {
        List<CustomFieldFilters.Filter> gte = CustomFieldFilters.resolve(
                params("cf_budget__gte", "100.5"), EFFECTIVE, "REQUIREMENT");
        assertThat(gte.get(0).op()).isEqualTo("gte");
        assertThat(gte.get(0).values()).containsExactly(new BigDecimal("100.5"));

        List<CustomFieldFilters.Filter> lte = CustomFieldFilters.resolve(
                params("cf_go_live_window__lte", "2026-06-30"), EFFECTIVE, "REQUIREMENT");
        assertThat(lte.get(0).op()).isEqualTo("lte");
        assertThat(lte.get(0).values()).containsExactly(LocalDate.of(2026, 6, 30));
    }

    @Test
    @DisplayName("TEXT 上用 __gte：400 FIELD_TYPE_MISMATCH（范围筛选只给数字/日期）")
    void rangeOnTextIsRejected() {
        assertThatThrownBy(() -> CustomFieldFilters.resolve(
                params("cf_cost_center__gte", "a"), EFFECTIVE, "REQUIREMENT"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("FIELD_TYPE_MISMATCH"));
    }

    @Test
    @DisplayName("NUMBER 上给非数字：400 FIELD_TYPE_MISMATCH")
    void badNumberIsRejected() {
        assertThatThrownBy(() -> CustomFieldFilters.resolve(
                params("cf_budget", "many"), EFFECTIVE, "REQUIREMENT"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).code())
                        .isEqualTo("FIELD_TYPE_MISMATCH"));
    }

    @Test
    @DisplayName("空值参数视为不过滤（清空筛选框不该报 400）")
    void blankValueProducesNoFilter() {
        assertThat(CustomFieldFilters.resolve(
                params("cf_cost_center", ""), EFFECTIVE, "REQUIREMENT")).isEmpty();
    }

    @Test
    @DisplayName("无 cf_ 参数时不产生任何 SQL 片段")
    void emptyFiltersProduceNoSql() {
        assertThat(CustomFieldFilters.sql(List.of(), "r")).isEmpty();
        assertThat(CustomFieldFilters.sql(null, "r")).isEmpty();
    }

    @Test
    @DisplayName("SQL：每条件一段 AND EXISTS，租户与 biz 都从行上带，不靠调用方拼")
    void sqlIsExistsSubquery() {
        List<CustomFieldFilters.Filter> filters = CustomFieldFilters.resolve(
                params("cf_cost_center", "CC-1", "cf_impact_systems", "ERP"),
                EFFECTIVE, "REQUIREMENT");
        String sql = CustomFieldFilters.sql(filters, "r");

        assertThat(sql).contains("AND EXISTS (SELECT 1 FROM custom_field_value v0");
        assertThat(sql).contains("v0.tenant_id = r.tenant_id");
        assertThat(sql).contains("v0.biz_type = :cfBiz");
        assertThat(sql).contains("v0.biz_id = r.id");
        assertThat(sql).contains("v0.field_id = :cfField0");
        assertThat(sql).contains("v0.value_text = :cfVal0");
        // MULTI_SELECT 用 JSON_CONTAINS 判成员，而不是把一个 JSON 数组当字符串比较。
        assertThat(sql).contains("JSON_CONTAINS(v1.value_json, JSON_QUOTE(:cfVal1))");
        assertThat(sql).contains("v1.field_id = :cfField1");
    }

    @Test
    @DisplayName("SQL：__in 生成 OR 组，参数名带下标；__gte/__lte 生成比较符")
    void sqlBuildsInAndRange() {
        List<CustomFieldFilters.Filter> filters = CustomFieldFilters.resolve(
                params("cf_cost_center__in", "A,B", "cf_budget__gte", "10"),
                EFFECTIVE, "REQUIREMENT");
        String sql = CustomFieldFilters.sql(filters, "r");
        assertThat(sql).contains("(v0.value_text = :cfVal0_0 OR v0.value_text = :cfVal0_1)");
        assertThat(sql).contains("v1.value_number >= :cfVal1");
    }

    @Test
    @DisplayName("SQL：空值列表退化成 1 = 0（IN () 是语法错误）")
    void emptyValuesBecomeImpossible() {
        CustomFieldFilters.Filter empty = new CustomFieldFilters.Filter("cost_center", "in",
                List.of(), COST_CENTER);
        assertThat(CustomFieldFilters.sql(List.of(empty), "r")).contains("AND 1 = 0");
    }

    @Test
    @DisplayName("绑定：cfBiz + 每条件的 cfFieldN/cfValN，USER 值按字符串绑")
    void bindPutsNamedParams() {
        Map<String, Object> bound = new LinkedHashMap<>();
        List<CustomFieldFilters.Filter> filters = CustomFieldFilters.resolve(
                params("cf_cost_center", "CC-1", "cf_budget", "12.5"), EFFECTIVE, "REQUIREMENT");
        CustomFieldFilters.bind(filters, "REQUIREMENT", bound);

        assertThat(bound).containsEntry("cfBiz", "REQUIREMENT");
        assertThat(bound).containsEntry("cfField0", 11L);
        assertThat(bound).containsEntry("cfVal0", "CC-1");
        assertThat(bound).containsEntry("cfField1", 13L);
        assertThat(bound).containsEntry("cfVal1", new BigDecimal("12.5"));
    }

    @Test
    @DisplayName("多选 __in：每个成员各一个 JSON_CONTAINS，OR 连接（任一命中即可）")
    void multiSelectInMatchesAnyMember() {
        List<CustomFieldFilters.Filter> filters = CustomFieldFilters.resolve(
                params("cf_impact_systems__in", "ERP,WMS"), EFFECTIVE, "REQUIREMENT");
        // 值必须摊平成两个成员：整只 List 绑进去会变成 ["ERP","WMS"]，JSON_CONTAINS 永远不命中
        // （curl 实测 0 行就是这个原因）。这里同时锁住摊平与 OR 连接。
        assertThat(filters.get(0).values()).containsExactly("ERP", "WMS");

        String sql = CustomFieldFilters.sql(filters, "r");
        assertThat(sql).contains(
                "(JSON_CONTAINS(v0.value_json, JSON_QUOTE(:cfVal0_0))"
                        + " OR JSON_CONTAINS(v0.value_json, JSON_QUOTE(:cfVal0_1)))");

        Map<String, Object> bound = new LinkedHashMap<>();
        CustomFieldFilters.bind(filters, "REQUIREMENT", bound);
        assertThat(bound).containsEntry("cfVal0_0", "ERP").containsEntry("cfVal0_1", "WMS");
    }

    @Test
    @DisplayName("多选等于多值：AND 连接（要求同时包含），与 __in 的 OR 语义不同")
    void multiSelectEqualityRequiresAll() {
        List<CustomFieldFilters.Filter> filters = CustomFieldFilters.resolve(
                params("cf_impact_systems", "ERP,WMS"), EFFECTIVE, "REQUIREMENT");
        String sql = CustomFieldFilters.sql(filters, "r");
        assertThat(sql).contains(
                "(JSON_CONTAINS(v0.value_json, JSON_QUOTE(:cfVal0_0))"
                        + " AND JSON_CONTAINS(v0.value_json, JSON_QUOTE(:cfVal0_1)))");
    }

    @Test
    @DisplayName("没有筛选时绑定是空操作（不会塞一个孤立的 cfBiz 进参数表）")
    void bindIsNoOpWithoutFilters() {
        Map<String, Object> bound = new LinkedHashMap<>();
        CustomFieldFilters.bind(List.of(), "REQUIREMENT", bound);
        assertThat(bound).isEmpty();
    }
}

package com.example.req.requirement;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * r54 筛选参数解析（DESIGN-POOL-QUERY §4.1 / §8 S1–S2）。
 *
 * <p>这一层是「列表、导出、保存视图」三条路径的唯一入口，所以断言分三类：
 * 单值仍走原来的单值分量（既有口径不动）、多值/后缀变成 {@link PoolQueryParser.Condition}、
 * 非法值 400 且 {@code detail.field} 指回原始参数名。</p>
 */
class PoolQueryParserTest {

    private static Map<String, String> params(String... pairs) {
        Map<String, String> raw = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            raw.put(pairs[i], pairs[i + 1]);
        }
        return raw;
    }

    private static ApiException badRequest(Map<String, String> raw) {
        try {
            PoolQueryParser.parse(raw);
        } catch (ApiException ex) {
            return ex;
        }
        throw new AssertionError("期望 400，但解析成功：" + raw);
    }

    @Test
    void singleValueStillFillsTheDedicatedComponent() {
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(params(
                "type", "BUS", "priority", "P0", "status", "POOLED",
                "ownerId", "5", "domainId", "1", "vendorId", "3"));

        assertThat(parsed.type()).isEqualTo("BUS");
        assertThat(parsed.priority()).isEqualTo("P0");
        assertThat(parsed.status()).isEqualTo("POOLED");
        assertThat(parsed.ownerId()).isEqualTo(5L);
        assertThat(parsed.domainId()).isEqualTo(1L);
        assertThat(parsed.vendorId()).isEqualTo(3L);
        assertThat(parsed.conditions()).isEmpty();
    }

    @Test
    void commaListBecomesInConditionAndLeavesTheSingleComponentNull() {
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(params("status", "POOLED,SCHEDULED"));

        assertThat(parsed.status()).isNull();
        assertThat(parsed.conditions()).containsExactly(new PoolQueryParser.Condition(
                "status", PoolQueryParser.Op.IN, List.of("POOLED", "SCHEDULED")));
    }

    @Test
    void inSuffixIsEquivalentToTheCommaList() {
        PoolQueryParser.Parsed suffixed = PoolQueryParser.parse(params("priority__in", "P0,P1"));
        PoolQueryParser.Parsed plain = PoolQueryParser.parse(params("priority", "P0,P1"));

        assertThat(suffixed.conditions()).isEqualTo(plain.conditions());
        assertThat(suffixed.priority()).isNull();
    }

    @Test
    void inSuffixWithASingleValueIsStillACondition() {
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(params("ownerId__in", "7"));

        assertThat(parsed.ownerId()).isNull();
        assertThat(parsed.conditions()).containsExactly(new PoolQueryParser.Condition(
                "ownerId", PoolQueryParser.Op.IN, List.of(7L)));
    }

    @Test
    void neAcceptsBothASingleValueAndAList() {
        assertThat(PoolQueryParser.parse(params("priority__ne", "P0")).conditions())
                .containsExactly(new PoolQueryParser.Condition(
                        "priority", PoolQueryParser.Op.NOT_IN, List.of("P0")));
        assertThat(PoolQueryParser.parse(params("priority__ne", "P0,P1")).conditions())
                .containsExactly(new PoolQueryParser.Condition(
                        "priority", PoolQueryParser.Op.NOT_IN, List.of("P0", "P1")));
    }

    @Test
    void isnullMapsTrueToIsNullAndFalseToIsNotNull() {
        assertThat(PoolQueryParser.parse(params("ownerId__isnull", "true")).conditions())
                .containsExactly(new PoolQueryParser.Condition(
                        "ownerId", PoolQueryParser.Op.IS_NULL, List.of()));
        assertThat(PoolQueryParser.parse(params("ownerId__isnull", "FALSE")).conditions())
                .containsExactly(new PoolQueryParser.Condition(
                        "ownerId", PoolQueryParser.Op.IS_NOT_NULL, List.of()));
        // 1/0 与 true/false 同义：前端复选框提交的是 0/1 的既有习惯。
        assertThat(PoolQueryParser.parse(params("vendorId__isnull", "1")).conditions())
                .containsExactly(new PoolQueryParser.Condition(
                        "vendorId", PoolQueryParser.Op.IS_NULL, List.of()));
    }

    @Test
    void blankValueMeansNoFilter() {
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(params("status", "", "ownerId", "  "));

        assertThat(parsed.status()).isNull();
        assertThat(parsed.ownerId()).isNull();
        assertThat(parsed.conditions()).isEmpty();
    }

    @Test
    void unknownParametersAreLeftToTheirOwnPaths() {
        // page/size/view/viewId/keyword/projectId/cf_* 都不是本类的六个维度：不报错、不参与筛选。
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(params(
                "page", "2", "size", "50", "view", "flat", "viewId", "9",
                "keyword", "盘点", "projectId", "PRJ-ORD", "cf_region", "华东", "foo", "bar"));

        assertThat(parsed.conditions()).isEmpty();
        assertThat(parsed.status()).isNull();
        assertThat(parsed.ownerId()).isNull();
    }

    @Test
    void nonNumericValueOnANumericDimensionIsRejected() {
        ApiException ex = badRequest(params("ownerId", "abc"));

        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(ex.detail()).containsEntry("field", "ownerId");
    }

    @Test
    void oneBadElementInTheListRejectsTheWholeParameter() {
        ApiException ex = badRequest(params("domainId", "1,x"));

        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.detail()).containsEntry("field", "domainId");
    }

    @Test
    void blankElementInTheListIsRejectedRatherThanDropped() {
        ApiException trailing = badRequest(params("status", "POOLED,"));
        ApiException middle = badRequest(params("status", "POOLED,,SCHEDULED"));

        assertThat(trailing.detail()).containsEntry("field", "status");
        assertThat(middle.detail()).containsEntry("field", "status");
    }

    @Test
    void isnullOnlyAcceptsBooleans() {
        ApiException ex = badRequest(params("vendorId__isnull", "yes"));

        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.detail()).containsEntry("field", "vendorId__isnull");
    }

    @Test
    void moreThanTwoHundredValuesIsRejected() {
        String tooMany = String.join(",", java.util.Collections.nCopies(
                PoolQueryParser.MAX_VALUES + 1, "POOLED"));

        ApiException ex = badRequest(params("status", tooMany));

        assertThat(ex.status()).isEqualTo(400);
        assertThat(ex.detail()).containsEntry("field", "status");
        // 恰好 200 个是合法的：上限是「不超过」，不是「小于」。
        assertThat(PoolQueryParser.parse(params("status", String.join(",",
                java.util.Collections.nCopies(PoolQueryParser.MAX_VALUES, "POOLED"))))
                .conditions()).hasSize(1);
    }

    @Test
    void conditionsFollowTheFieldOrderSoTheSqlIsStable() {
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(params(
                "vendorId__isnull", "false",
                "status__ne", "CLOSED",
                "priority__in", "P0,P1",
                "type", "BUS,PDR"));

        // 顺序 = 维度表顺序（type → priority → status → ownerId → domainId → vendorId），
        // 不是参数出现的顺序：同一个请求每次拼出的 WHERE 必须逐字一致。
        assertThat(parsed.conditions()).extracting(PoolQueryParser.Condition::field)
                .containsExactly("type", "priority", "status", "vendorId");
    }

    @Test
    void emptyParameterMapYieldsNoCondition() {
        assertThat(PoolQueryParser.parse(Map.of())).isEqualTo(PoolQueryParser.Parsed.EMPTY);
        assertThat(PoolQueryParser.parse(null)).isEqualTo(PoolQueryParser.Parsed.EMPTY);
    }

    @Test
    void statusAndStatusNeBothApply() {
        // §5 R5：两者是 AND 关系，不是「后者覆盖前者」。
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(params(
                "status", "POOLED,SCHEDULED", "status__ne", "CLOSED"));

        assertThat(parsed.conditions()).containsExactly(
                new PoolQueryParser.Condition("status", PoolQueryParser.Op.IN,
                        List.of("POOLED", "SCHEDULED")),
                new PoolQueryParser.Condition("status", PoolQueryParser.Op.NOT_IN, List.of("CLOSED")));
    }

    @Test
    void errorMessageNamesTheParameter() {
        ApiException ex = badRequest(params("ownerId", "abc"));

        assertThat(ex.getMessage()).contains("ownerId").contains("整数");
    }

    @Test
    void unknownFieldWithSuffixIsIgnoredLikeAnyOtherUnknownParameter() {
        // 只有六个维度认后缀；别的名字（比如 prjectId__ne 这种拼写错误）不会被当成条件，
        // 也不会被当成六个维度之一去报错——与前缀 cf_ 的处理一致。
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(params("prjectId__ne", "3"));

        assertThat(parsed.conditions()).isEmpty();
        assertThat(parsed.ownerId()).isNull();
    }

    @Test
    void valueListIsDeduplicatedOnlyWhenTheDefinitionLayerAsks() {
        // 解析器保持「原样」——重复值不是错误，去重是定义层（PoolViewViews）的规范化职责。
        assertThat(PoolQueryParser.parse(params("status", "POOLED,POOLED")).conditions())
                .containsExactly(new PoolQueryParser.Condition(
                        "status", PoolQueryParser.Op.IN, List.of("POOLED", "POOLED")));
    }
}

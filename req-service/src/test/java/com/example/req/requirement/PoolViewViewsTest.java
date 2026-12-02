package com.example.req.requirement;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * r54 视图定义 JSON 的规范化（DESIGN-POOL-QUERY §4.2 / §8 S3）。
 *
 * <p>断言的重点不是「JSON 能解析」，而是三件会被门禁与前端同时依赖的事实：
 * 键序固定（同一份定义序列化结果逐字可比）、未知键 400（拼写错误不能被静默忽略）、
 * 列的未知项静默裁剪（前端版本比后端新时不该存不进去）。</p>
 */
class PoolViewViewsTest {

    @Test
    void canonicalFormFixesKeyOrderAndKeepsTheWhitelist() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("columns", List.of("title", "status"));
        raw.put("sort", Map.of("by", "priority", "desc", false));
        raw.put("filters", Map.of("status", List.of("POOLED", "SCHEDULED")));
        raw.put("version", 1);

        String json = PoolViewViews.canonicalJson(raw);

        assertThat(json).isEqualTo("{\"version\":1,\"filters\":{\"status\":[\"POOLED\",\"SCHEDULED\"]},"
                + "\"sort\":{\"by\":\"priority\",\"desc\":false},\"columns\":[\"title\",\"status\"]}");
    }

    @Test
    void missingPiecesGetDefaults() {
        Map<String, Object> normalized = PoolViewViews.normalizeDefinition(null);

        assertThat(normalized).containsEntry("version", 1);
        assertThat(normalized).containsEntry("filters", Map.of());
        assertThat(normalized).containsEntry("sort",
                Map.of("by", "updatedAt", "desc", true));
        assertThat(normalized).containsEntry("columns", List.of());
    }

    @Test
    void unknownTopLevelKeyIsRejected() {
        assertThatThrownBy(() -> PoolViewViews.normalizeDefinition(Map.of("filter", Map.of())))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.status()).isEqualTo(400);
                    assertThat(ex.code()).isEqualTo("INVALID_VIEW_DEFINITION");
                    assertThat(ex.detail()).containsEntry("field", "definition.filter");
                });
    }

    @Test
    void unknownFilterDimensionIsRejected() {
        assertThatThrownBy(() -> PoolViewViews.normalizeDefinition(
                Map.of("filters", Map.of("keyword", "盘点"))))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.code()).isEqualTo("INVALID_VIEW_DEFINITION");
                    assertThat(ex.detail()).containsEntry("field", "definition.filters.keyword");
                });
    }

    @Test
    void unsortableFieldIsRejected() {
        assertThatThrownBy(() -> PoolViewViews.normalizeDefinition(
                Map.of("sort", Map.of("by", "title"))))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.code()).isEqualTo("INVALID_VIEW_DEFINITION");
                    assertThat(ex.detail()).containsEntry("field", "definition.sort.by");
                });
    }

    @Test
    void unknownColumnsAreTrimmedNotRejected() {
        Map<String, Object> normalized = PoolViewViews.normalizeDefinition(
                Map.of("columns", List.of("code", "title", "quantumColumn")));

        assertThat(normalized.get("columns")).isEqualTo(List.of("code", "title"));
    }

    @Test
    void numericDimensionsAreStoredAsNumbers() {
        Map<String, Object> normalized = PoolViewViews.normalizeDefinition(
                Map.of("filters", Map.of("ownerId", List.of("5", "6"))));

        @SuppressWarnings("unchecked")
        Map<String, Object> filters = (Map<String, Object>) normalized.get("filters");
        assertThat(filters.get("ownerId")).isEqualTo(List.of(5L, 6L));
    }

    @Test
    void commaStringIsSplitLikeTheQueryString() {
        Map<String, Object> normalized = PoolViewViews.normalizeDefinition(
                Map.of("filters", Map.of("status", "POOLED,SCHEDULED")));

        @SuppressWarnings("unchecked")
        Map<String, Object> filters = (Map<String, Object>) normalized.get("filters");
        assertThat(filters.get("status")).isEqualTo(List.of("POOLED", "SCHEDULED"));
    }

    @Test
    void nonNumericValueOnANumericDimensionIsRejected() {
        assertThatThrownBy(() -> PoolViewViews.normalizeDefinition(
                Map.of("filters", Map.of("ownerId", List.of("abc")))))
                .isInstanceOfSatisfying(ApiException.class, ex -> {
                    assertThat(ex.code()).isEqualTo("INVALID_VIEW_DEFINITION");
                    assertThat(ex.detail()).containsEntry("field", "definition.filters.ownerId");
                });
    }

    @Test
    void filtersAreOrderedByDimensionNotBySubmission() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("priority", List.of("P0"));
        raw.put("status", List.of("POOLED"));
        raw.put("type", List.of("BUS"));

        @SuppressWarnings("unchecked")
        Map<String, Object> filters =
                (Map<String, Object>) PoolViewViews.normalizeDefinition(Map.of("filters", raw))
                        .get("filters");

        assertThat(filters.keySet()).containsExactly("type", "priority", "status");
    }

    @Test
    void toParamsFlattensTheDefinitionIntoQueryParameters() {
        Map<String, Object> definition = PoolViewViews.normalizeDefinition(Map.of(
                "filters", Map.of("priority", List.of("P0", "P1"),
                        "status__ne", List.of("CLOSED")),
                "sort", Map.of("by", "priority", "desc", false)));

        assertThat(PoolViewViews.toParams(definition))
                .containsEntry("priority", "P0,P1")
                .containsEntry("status__ne", "CLOSED");

        // 摊平后的参数再解析回来，必须与原定义表达同一组条件（§5 R1 / §8 S4 的机制）。
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(PoolViewViews.toParams(definition));
        assertThat(parsed.conditions()).containsExactly(
                new PoolQueryParser.Condition("priority", PoolQueryParser.Op.IN, List.of("P0", "P1")),
                new PoolQueryParser.Condition("status", PoolQueryParser.Op.NOT_IN, List.of("CLOSED")));
    }

    @Test
    void parseRoundTripsTheStoredJson() {
        String json = PoolViewViews.canonicalJson(Map.of(
                "filters", Map.of("status", List.of("POOLED")),
                "sort", Map.of("by", "updatedAt", "desc", true)));

        assertThat(PoolViewViews.canonicalJson(PoolViewViews.parse(json))).isEqualTo(json);
    }

    @Test
    void brokenJsonInTheDatabaseIsAServerErrorNotAClientError() {
        assertThatThrownBy(() -> PoolViewViews.parse("{not json"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sortOfFallsBackToTheDefaultOrdering() {
        PoolViewViews.Sort sort = PoolViewViews.sortOf(PoolViewViews.normalizeDefinition(null));

        assertThat(sort.by()).isEqualTo("updatedAt");
        assertThat(sort.desc()).isTrue();
    }
}

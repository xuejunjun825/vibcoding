package com.example.req.requirement;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * r54 {@link PoolFilter} 的向后兼容与「同一份条件」保证（DESIGN-POOL-QUERY §5 R1 / §8 S4）。
 *
 * <p>两个风险点各测一条：<b>兼容构造器</b>必须继续可用（几十处既有调用点不该为一个筛选维度改写），
 * 且默认值要等价于 r54 之前的行为（无后缀条件、最近更新在前）；<b>导出切片</b>
 * （{@code forExport()}）必须原样带上条件与排序——否则「导出比屏幕少几行」会变成静默的数据问题。</p>
 */
class PoolFilterConditionsTest {

    private static PoolFilter legacy() {
        return new PoolFilter("BUS", null, null, null, null, null, "POOLED", null, null, null,
                null, null, "flat", null, 2, 20);
    }

    @Test
    void legacyConstructorKeepsThePreR54Behaviour() {
        PoolFilter filter = legacy();

        assertThat(filter.conditions()).isEmpty();
        assertThat(filter.sortBy()).isEqualTo(PoolQueryParser.DEFAULT_SORT_BY);
        assertThat(filter.sortDesc()).isTrue();
    }

    @Test
    void twentyOneArgConstructorAlsoDefaultsTheNewComponents() {
        PoolFilter filter = new PoolFilter(null, null, null, null, null, null, null, null, null,
                null, null, null, "flat", null, 1, 20, null, null, null, List.of(), null);

        assertThat(filter.conditions()).isEmpty();
        assertThat(filter.sortBy()).isEqualTo("updatedAt");
    }

    @Test
    void forExportKeepsConditionsAndOrdering() {
        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(Map.of(
                "status", "POOLED,SCHEDULED", "priority__ne", "P0"));

        PoolFilter filter = new PoolFilter(null, null, null, null, null, parsed.priority(),
                parsed.status(), null, null, null, null, null, "flat", null, 3, 20, null, null,
                null, List.of(), null, parsed.conditions(), "priority", false);

        PoolFilter exported = filter.forExport();

        assertThat(exported.conditions()).isEqualTo(parsed.conditions());
        assertThat(exported.sortBy()).isEqualTo("priority");
        assertThat(exported.sortDesc()).isFalse();
        // 导出固定从第 1 页、最大页长开始：行数只由 WHERE 决定，与屏幕分页无关。
        assertThat(exported.page()).isEqualTo(1);
        assertThat(exported.size()).isEqualTo(PoolFilter.MAX_SIZE);
    }

    @Test
    void aViewResolvesToTheSameConditionsAsTheEquivalentQueryString() {
        Map<String, Object> definition = PoolViewViews.normalizeDefinition(Map.of(
                "filters", Map.of(
                        "priority", List.of("P0", "P1"),
                        "status", List.of("POOLED", "SCHEDULED", "IN_DEV")),
                "sort", Map.of("by", "priority", "desc", false)));

        // 视图路径：定义 → 摊平参数 → 解析。
        PoolQueryParser.Parsed fromView =
                PoolQueryParser.parse(PoolViewViews.toParams(definition));
        // 手写路径：用户把同一组条件敲进 URL。
        Map<String, String> explicit = new LinkedHashMap<>();
        explicit.put("priority", "P0,P1");
        explicit.put("status", "POOLED,SCHEDULED,IN_DEV");
        PoolQueryParser.Parsed fromQuery = PoolQueryParser.parse(explicit);

        // 两条路必须落到同一组条件（同一段 WHERE 由 RequirementPoolQuery 生成），
        // 这才是 §8 S4「viewId 查出来的 ids 与顺序与摊平参数一致」的根。
        assertThat(fromView.conditions()).isEqualTo(fromQuery.conditions());
        assertThat(fromView.conditions()).extracting(PoolQueryParser.Condition::field)
                .containsExactly("priority", "status");
    }

    @Test
    void explicitParameterOverridesTheViewsValue() {
        Map<String, Object> definition = PoolViewViews.normalizeDefinition(
                Map.of("filters", Map.of("status", List.of("PENDING_REVIEW"))));

        // RequirementController 的覆盖语义：视图参数打底，显式查询参数后写。
        Map<String, String> merged = new LinkedHashMap<>(PoolViewViews.toParams(definition));
        merged.put("status", "POOLED,SCHEDULED");

        PoolQueryParser.Parsed parsed = PoolQueryParser.parse(merged);

        assertThat(parsed.status()).isNull();
        assertThat(parsed.conditions()).containsExactly(new PoolQueryParser.Condition(
                "status", PoolQueryParser.Op.IN, List.of("POOLED", "SCHEDULED")));
    }

    @Test
    void sizeIsStillCappedAtTwoHundred() {
        PoolFilter filter = new PoolFilter(null, null, null, null, null, null, null, null, null,
                null, null, null, "flat", null, 1, 5000);

        assertThat(filter.size()).isEqualTo(PoolFilter.MAX_SIZE);
    }
}

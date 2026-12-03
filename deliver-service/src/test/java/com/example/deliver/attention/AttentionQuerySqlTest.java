package com.example.deliver.attention;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.example.platform.common.scope.ScopedJdbc;
import com.example.platform.common.scope.PageResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 查询层的 SQL 拼装单测：筛选项拼在哪、参数里有没有 {@code null}、排序/分组子句的先后。
 *
 * <p>这些断言看起来琐碎，但踩过一次就值得钉住：{@code GROUP BY} 之后拼 {@code AND ...} 在
 * MySQL 的 {@code only_full_group_by} 下是语法错误（500），而不是「筛不过滤」这么温和的后果。
 * 真库上的语义由门禁脚本验，这里验的是「字符串形状」这条只有单测能廉价的边界。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AttentionQuerySqlTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);

    @Mock
    private ScopedJdbc jdbc;

    private AttentionQuery query() {
        when(jdbc.list(anyString(), anyMap())).thenReturn(List.of());
        when(jdbc.count(anyString(), anyMap())).thenReturn(0L);
        when(jdbc.page(anyString(), anyMap(), anyInt(), anyInt()))
                .thenReturn(PageResponse.empty(1, 20));
        return new AttentionQuery(jdbc);
    }

    /** 最后一次 {@code list} 的 SQL：workload 会先取分组底料再取主查询，最后一条才是主查询。 */
    private String capturedSql() {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, atLeastOnce()).list(sql.capture(), anyMap());
        List<String> all = sql.getAllValues();
        return all.get(all.size() - 1);
    }

    @Test
    @DisplayName("summary 的筛选项拼在 GROUP BY 之前（拼在后面会 500）")
    void summaryFiltersGoBeforeGroupBy() {
        AttentionQuery query = query();
        query.summary(AttentionQuery.Filter.of("DEFECT", 42L, 3L, "P2", null), TODAY);

        String sql = capturedSql();
        int severity = sql.indexOf("AND t.severity = :severity");
        int groupBy = sql.indexOf("GROUP BY t.type, t.severity");
        assertThat(severity).isGreaterThan(0);
        assertThat(groupBy).isGreaterThan(severity);
        assertThat(sql).contains("AND t.type = :type", "AND t.owner_id = :ownerId",
                "AND t.domain_id = :domainId");
        assertThat(sql).endsWith("GROUP BY t.type, t.severity");
    }

    @Test
    @DisplayName("不筛就不拼条件，参数里也不留 null（MySQL 绑不了 NULL）")
    void absentFiltersLeaveNoClauseAndNoNullParam() {
        AttentionQuery query = query();
        query.summary(AttentionQuery.Filter.of(null, null, null, null, null), TODAY);

        String sql = capturedSql();
        assertThat(sql).doesNotContain("AND t.type =", "AND t.owner_id =", "AND t.severity =");
        assertThat(sql).endsWith("GROUP BY t.type, t.severity");

        ArgumentCaptor<Map<String, Object>> params = ArgumentCaptor.forClass(Map.class);
        verify(jdbc).list(anyString(), params.capture());
        assertThat(params.getValue()).doesNotContainKeys("type", "ownerId", "domainId",
                "severity", "projectId");
        assertThat(params.getValue().values()).doesNotContainNull();
    }

    @Test
    @DisplayName("items 的筛选项拼在 ORDER BY 之前，排序由 SQL 决定")
    void itemsFiltersGoBeforeOrderBy() {
        AttentionQuery query = query();
        beforeEachPage();
        query.items(AttentionQuery.Filter.of(null, 42L, null, null, null), TODAY, 1, 20);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).page(sql.capture(), anyMap(), anyInt(), anyInt());
        String text = sql.getValue();
        assertThat(text.indexOf("AND t.owner_id = :ownerId"))
                .isLessThan(text.indexOf("ORDER BY t.overdue_days DESC"));
        assertThat(text).endsWith("ORDER BY t.overdue_days DESC, t.severity_rank ASC, t.id ASC");
    }

    private void beforeEachPage() {
        when(jdbc.page(anyString(), anyMap(), anyInt(), anyInt()))
                .thenReturn(PageResponse.empty(1, 20));
    }

    @Test
    @DisplayName("workload 按 USER 分组走 assignee_id，按 DOMAIN 分组走 domain_id")
    void workloadGroupsByTheRequestedDimension() {
        AttentionQuery query = query();
        query.workload(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 6), "USER", null, TODAY);
        assertThat(capturedSql()).contains("t.assignee_id", "LEFT JOIN sys_user");

        AttentionQuery second = query();
        second.workload(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 6), "DOMAIN", null, TODAY);
        assertThat(capturedSql()).contains("t.domain_id", "LEFT JOIN biz_domain");
    }

    @Test
    @DisplayName("workload 的区间相交条件是 start_date <= to AND due_date >= from")
    void workloadUsesOverlapNotContainment() {
        AttentionQuery query = query();
        query.workload(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 6), "USER", null, TODAY);
        assertThat(capturedSql()).contains("t.start_date <= :to", "t.due_date >= :from");
    }

    @Test
    @DisplayName("扫描取全量时带上 LIMIT 字面量，档位换算不进来")
    void scanListingCarriesALiteralLimit() {
        AttentionQuery query = query();
        query.all(AttentionQuery.Filter.of(null, null, null, null, null), TODAY, 5000);
        String sql = capturedSql();
        assertThat(sql).contains("LIMIT 5000");
        assertThat(sql).doesNotContain("LIMIT :");
    }

    @Test
    @DisplayName("X-Project-Id 进来时 summary/items/workload 都收窄")
    void projectHeaderNarrowsEveryRead() {
        AttentionQuery summary = query();
        summary.summary(AttentionQuery.Filter.of(null, null, null, null, 7L), TODAY);
        assertThat(capturedSql()).contains("AND t.project_id = :projectId");

        AttentionQuery items = query();
        items.items(AttentionQuery.Filter.of(null, null, null, null, 7L), TODAY, 1, 20);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).page(sql.capture(), anyMap(), anyInt(), anyInt());
        assertThat(sql.getValue()).contains("AND t.project_id = :projectId");

        // task 没有 project_id 列：工时按项目收窄走需求的 EXISTS，而不是给 task 复制一份项目字段
        AttentionQuery workload = query();
        workload.workload(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 6), "USER", 7L, TODAY);
        assertThat(capturedSql()).contains("rq.project_id = :projectId",
                "rq.id = t.requirement_id");
    }
}

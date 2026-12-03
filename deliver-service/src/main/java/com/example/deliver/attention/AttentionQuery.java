package com.example.deliver.attention;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.deliver.support.Rows;
import com.example.platform.common.scope.PageResponse;
import com.example.platform.common.scope.ScopedJdbc;
import org.springframework.stereotype.Component;

/**
 * 逾期中心与工作量视图的读模型（DESIGN-ATTENTION-CENTER §4）。
 *
 * <p>所有 SQL 都由 {@link AttentionOverdueCatalog} 生成——<b>本类不写「哪一列算截止日」</b>，
 * 只负责把筛选条件、分页与行映射接上去。这样「判定口径」有且只有一个出处，读模型改不动它。</p>
 *
 * <p>为什么筛选条件拼在 SQL 而不是 Java 侧过滤：{@code summary} 与 {@code items} 必须同源
 * （契约 R1），而「同源」唯一的可靠含义是<b>同一条 SQL</b>。Java 侧过滤会让 {@code total}
 * 变成过滤后的计数、{@code items} 变成过滤一分页的结果，两个数从第一行筛选起就开始漂移。</p>
 */
@Component
public class AttentionQuery {

    /** 清单可用的筛选项（全部可空；空 = 不筛）。{@code projectId} 来自 {@code X-Project-Id}。 */
    public record Filter(String type, Long ownerId, Long domainId, String severity,
                         Long projectId) {

        public static Filter of(String type, Long ownerId, Long domainId, String severity,
                                Long projectId) {
            return new Filter(type, ownerId, domainId, severity, projectId);
        }
    }

    private final ScopedJdbc jdbc;

    public AttentionQuery(ScopedJdbc jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ summary

    /**
     * 汇总：在并集上 {@code GROUP BY (type, severity)} 一次取全，Java 侧铺成两个定长 map。
     *
     * <p>{@code byType} / {@code bySeverity} 都对 <b>全部</b> 类型/档位补 0，而不是只报出现过的：
     * 前端按固定键渲染五列，缺失会让「0 条」和「这个类型不存在」看起来一样。</p>
     */
    public AttentionViews.Summary summary(Filter filter, LocalDate today) {
        StringBuilder sql = new StringBuilder(AttentionOverdueCatalog.tallySql(filter.projectId()));
        Map<String, Object> params = params(filter, today);
        appendFilters(sql, params, filter);
        sql.append(AttentionOverdueCatalog.TALLY_GROUP_BY);
        List<Map<String, Object>> rows = jdbc.list(sql.toString(), params);

        Map<String, Long> byType = new LinkedHashMap<>();
        for (String type : AttentionOverdueCatalog.typeCodes()) {
            byType.put(type, 0L);
        }
        Map<String, Long> bySeverity = new LinkedHashMap<>();
        for (String severity : AttentionOverdueCatalog.SEVERITIES) {
            bySeverity.put(severity, 0L);
        }
        long total = 0L;
        for (Map<String, Object> row : rows) {
            long count = Rows.toLong(Rows.object(row, "n"), 0L);
            total += count;
            String type = Rows.str(row, "type");
            if (type != null) {
                byType.merge(type, count, Long::sum);
            }
            String severity = Rows.str(row, "severity");
            if (severity != null) {
                bySeverity.merge(severity, count, Long::sum);
            }
        }
        return new AttentionViews.Summary(total, byType, bySeverity, LocalDateTime.now());
    }

    // ------------------------------------------------------------------ items

    /**
     * 一页清单：排序与分页都由 SQL 完成（{@code ORDER BY overdue_days DESC, severity_rank, id}），
     * 因此第 2 页的第一行一定是全序里第 {@code size+1} 小的行，不会因为「先取五类再归并」而错位。
     */
    public AttentionViews.ItemsPage items(Filter filter, LocalDate today, int page, int size) {
        StringBuilder sql = new StringBuilder(AttentionOverdueCatalog.itemsSql(filter.projectId()));
        Map<String, Object> params = params(filter, today);
        appendFilters(sql, params, filter);
        sql.append(" ORDER BY t.overdue_days DESC, t.severity_rank ASC, t.id ASC");
        PageResponse<Map<String, Object>> paged = jdbc.page(sql.toString(), params, page, size);
        return new AttentionViews.ItemsPage(paged.items().stream().map(this::toItem).toList(),
                paged.total(), paged.page(), paged.size());
    }

    /**
     * 清单全量（提醒扫描用）：上限显式给，不接受外部 size。
     *
     * <p>扫描要按人分组算「前三项」，分页取一页会漏人；上限存在的意义只是别让一次误配置
     * 把十几万行的租户拉进内存——真到这个量级该做的是分批，而不是把 {@code LIMIT} 去掉。</p>
     */
    public List<AttentionViews.Item> all(Filter filter, LocalDate today, int limit) {
        StringBuilder sql = new StringBuilder(AttentionOverdueCatalog.itemsSql(filter.projectId()));
        Map<String, Object> params = params(filter, today);
        appendFilters(sql, params, filter);
        sql.append(" ORDER BY t.overdue_days DESC, t.severity_rank ASC, t.id ASC LIMIT ")
                .append(Math.max(1, limit));
        return jdbc.list(sql.toString(), params).stream().map(this::toItem).toList();
    }

    /** 一份清单的逾期对象总数：与 {@link #items} 同一条 SQL，只是不取行（提醒扫描用）。 */
    public long count(Filter filter, LocalDate today) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM (")
                .append(AttentionOverdueCatalog.itemsSql(filter.projectId()))
                .append(") t WHERE 1 = 1");
        Map<String, Object> params = params(filter, today);
        appendFilters(sql, params, filter);
        return jdbc.count(sql.toString(), params);
    }

    /** 按 owner / domain 分组的逾期条数（工作量视图的 {@code overdueCount}）。 */
    public Map<Long, Long> overdueCounts(Filter filter, String groupBy, LocalDate today) {
        StringBuilder sql = new StringBuilder(
                AttentionOverdueCatalog.overdueCountSql(groupBy, filter.projectId()));
        Map<String, Object> params = params(filter, today);
        appendFilters(sql, params, filter);
        Map<Long, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.list(sql.toString(), params)) {
            Long key = Rows.lng(row, "key_id");
            if (key != null) {
                counts.put(key, Rows.toLong(Rows.object(row, "n"), 0L));
            }
        }
        return counts;
    }

    // ------------------------------------------------------------------ workload

    /**
     * 工作量视图：区间内任务工时 + 逾期条数，按人（{@code USER}）或按域（{@code DOMAIN}）分组。
     *
     * <p>工时口径照契约 §4 R3：{@code totalHours} = 区间内<b>相交</b>任务的 {@code estimate_hours}
     * 之和（不按天摊薄），{@code doneHours} = 其中 {@code status='DONE'} 的那部分。
     * {@code itemCount} 是区间内任务条数，{@code overdueCount} 来自与清单同一条 union 的分组计数
     * ——两列各说一件事：把「欠着」和「活多」混成一个指标会让人看不出該先找谁。</p>
     */
    public AttentionViews.Workload workload(LocalDate from, LocalDate to, String groupBy,
                                            Long projectId, LocalDate today) {
        boolean byDomain = "DOMAIN".equals(groupBy);
        String keyColumn = byDomain ? "t.domain_id" : "t.assignee_id";
        String nameJoin = byDomain
                ? "LEFT JOIN biz_domain n ON n.id = t.domain_id AND n.tenant_id = t.tenant_id"
                : "LEFT JOIN sys_user n ON n.id = t.assignee_id";
        // task 没有 project_id 列：项目的归属在需求上，所以按项目收窄时走 requirement 的 EXISTS，
        // 而不是给 task 加一个会与需求不一致的第二份项目字段。
        String projectClause = projectId == null ? "" : """

                  AND EXISTS (SELECT 1 FROM requirement rq
                              WHERE rq.id = t.requirement_id
                                AND rq.tenant_id = t.tenant_id
                                AND rq.project_id = :projectId)""";
        String sql = """
                SELECT %s AS key_id, MAX(n.name) AS name,
                       COALESCE(SUM(t.estimate_hours), 0) AS total_hours,
                       COALESCE(SUM(CASE WHEN t.status = 'DONE' THEN t.estimate_hours ELSE 0 END), 0)
                           AS done_hours,
                       COUNT(*) AS item_count
                FROM task t
                %s
                WHERE /*scope:t*/
                  AND %s IS NOT NULL
                  AND t.start_date IS NOT NULL
                  AND t.due_date IS NOT NULL
                  AND t.start_date <= :to
                  AND t.due_date >= :from%s
                GROUP BY %s
                ORDER BY total_hours DESC, key_id ASC
                """.formatted(keyColumn, nameJoin, keyColumn, projectClause, keyColumn);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("from", from);
        params.put("to", to);
        if (projectId != null) {
            params.put("projectId", projectId);
        }
        Map<Long, Long> overdue = overdueCounts(Filter.of(null, null, null, null, projectId),
                groupBy, today);
        List<AttentionViews.WorkloadRow> rows = new ArrayList<>();
        for (Map<String, Object> row : jdbc.list(sql, params)) {
            Long key = Rows.lng(row, "key_id");
            if (key == null) {
                continue;
            }
            rows.add(new AttentionViews.WorkloadRow(String.valueOf(key),
                    Rows.str(row, "name", ""), decimal(row, "total_hours"),
                    decimal(row, "done_hours"), overdue.getOrDefault(key, 0L),
                    Rows.toLong(Rows.object(row, "item_count"), 0L)));
        }
        return new AttentionViews.Workload(from, to, groupBy, rows);
    }

    // ------------------------------------------------------------------ 行映射

    private AttentionViews.Item toItem(Map<String, Object> row) {
        String type = Rows.str(row, "type");
        long linkId = Rows.toLong(Rows.object(row, "link_id"), 0L);
        AttentionOverdueCatalog.Type kind = AttentionOverdueCatalog.Type.parse(type);
        String link = kind == null ? null : kind.link(linkId);
        return new AttentionViews.Item(
                Rows.toLong(Rows.object(row, "id"), 0L),
                type,
                Rows.str(row, "code"),
                Rows.str(row, "title"),
                Rows.str(row, "status"),
                Rows.str(row, "severity", "NONE"),
                Rows.lng(row, "owner_id"),
                Rows.str(row, "owner_name"),
                Rows.lng(row, "domain_id"),
                Rows.str(row, "domain_name"),
                Rows.toDate(Rows.object(row, "due_date")),
                Rows.toLong(Rows.object(row, "overdue_days"), 0L),
                link);
    }

    // ------------------------------------------------------------------ 参数

    private Map<String, Object> params(Filter filter, LocalDate today) {
        return AttentionOverdueCatalog.unionParams(today, filter.projectId());
    }

    /**
     * 把筛选项拼进 WHERE。
     *
     * <p>只拼非空条件、只放非空参数：MySQL 的命名参数在没有类型信息时无法绑定 {@code NULL}
     * （{@code Parameter ... not set}），所以「不筛」必须是「没有这一段 SQL」，而不是「参数为 null」。</p>
     */
    private void appendFilters(StringBuilder sql, Map<String, Object> params, Filter filter) {
        if (filter.type() != null) {
            sql.append(" AND t.type = :type");
            params.put("type", filter.type());
        }
        if (filter.ownerId() != null) {
            sql.append(" AND t.owner_id = :ownerId");
            params.put("ownerId", filter.ownerId());
        }
        if (filter.domainId() != null) {
            sql.append(" AND t.domain_id = :domainId");
            params.put("domainId", filter.domainId());
        }
        if (filter.severity() != null) {
            sql.append(" AND t.severity = :severity");
            params.put("severity", filter.severity());
        }
    }

    private static double decimal(Map<String, Object> row, String name) {
        BigDecimal value = Rows.toDecimal(Rows.object(row, name));
        return value == null ? 0d : value.doubleValue();
    }
}

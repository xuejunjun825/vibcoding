package com.example.deliver.sprint;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.deliver.support.Rows;
import com.example.platform.common.scope.ScopedJdbc;
import org.springframework.stereotype.Component;

/**
 * r53 迭代增强的只读查询口：迭代可见集、迭代需求、未完成任务（资源日历）。
 *
 * <p>全部走 {@link ScopedJdbc}：每条 SQL 都带 {@code /*scope:..*}{@code /} 标记，租户 / 域 / 厂商
 * / 项目四维隔离由 {@code ScopeSql} 拼接。这是契约 §6「厂商只看含自己需求的迭代」的落点——
 * sprint 表没有 vendor 列，ScopeSql 用 requirement.sprint_id 反查（见 {@code DERIVED_VENDOR}），
 * 所以厂商账号拿到的 id 集天然更小，不需要在 Java 里再过滤一遍。</p>
 */
@Component
public class SprintScopeQuery {

    private final ScopedJdbc jdbc;

    public SprintScopeQuery(ScopedJdbc jdbc) {
        this.jdbc = jdbc;
    }

    /** 迭代列表：先取当前数据范围内的 id（已按 start_date DESC, id DESC 排序）。 */
    public List<Long> ids(Long releaseId, String status) {
        List<Map<String, Object>> rows = jdbc.list("""
                SELECT s.id AS id
                FROM sprint s
                WHERE /*scope:s*/
                  AND (:releaseId IS NULL OR s.release_id = :releaseId)
                  AND (:status IS NULL OR s.status = :status)
                ORDER BY s.start_date DESC, s.id DESC
                """, nullableParams("releaseId", releaseId, "status", status));
        return rows.stream().map(row -> Rows.toLong(Rows.object(row, "id"))).toList();
    }

    /** 该迭代是否在当前数据范围内：false 时上层统一 404，不泄漏存在性。 */
    public boolean visible(long sprintId) {
        return jdbc.count("""
                SELECT COUNT(*) FROM sprint s
                WHERE s.id = :sprintId AND /*scope:s*/
                """, Map.of("sprintId", sprintId)) > 0;
    }

    /** 同版本里另一个 ACTIVE 迭代的 id；没有则 null。 */
    public Long activeSprintInRelease(long releaseId, long excludeSprintId) {
        List<Map<String, Object>> rows = jdbc.list("""
                SELECT s.id AS id FROM sprint s
                WHERE /*scope:s*/
                  AND s.release_id = :releaseId
                  AND s.status = 'ACTIVE'
                  AND s.id <> :excludeSprintId
                ORDER BY s.id
                LIMIT 1
                """, Map.of("releaseId", releaseId, "excludeSprintId", excludeSprintId));
        return rows.isEmpty() ? null : Rows.toLong(Rows.object(rows.get(0), "id"));
    }

    /**
     * 迭代需求清单（契约 §4.1）：字段与排序都是契约钉死的 {@code ORDER BY priority, code}。
     * 排序走数据库而不是内存，避免分页/大数据集下顺序漂移。
     */
    public List<SprintViews.SprintRequirement> requirements(long sprintId) {
        List<Map<String, Object>> rows = jdbc.list("""
                SELECT r.id AS id, r.code AS code, r.title AS title, r.type AS type,
                       r.status AS status, r.priority AS priority,
                       r.estimate_days AS estimate_days, r.sprint_id AS sprint_id
                FROM requirement r
                WHERE r.sprint_id = :sprintId AND /*scope:r*/
                ORDER BY r.priority, r.code
                """, Map.of("sprintId", sprintId));
        return rows.stream().map(SprintScopeQuery::toRequirement).toList();
    }

    /**
     * 资源日历的原料：窗口内所有未完成任务（status &lt;&gt; 'DONE'）及其负责人。
     *
     * <p>日期条件刻意宽松：区间相交即取回，单日/缺日期的任务由 Java 侧 {@code allocate} 处理；
     * 两个日期都缺的任务也取回来（不落在任何一天），以便进 {@code skippedTaskIds}——
     * 契约要求「跳过并列出」，静默丢弃会让日历总量对不上。</p>
     */
    public List<Map<String, Object>> unfinishedTasks(LocalDate from, LocalDate to, Long userId) {
        return jdbc.list("""
                SELECT t.id AS id, t.assignee_id AS assignee_id, t.estimate_hours AS estimate_hours,
                       t.start_date AS start_date, t.due_date AS due_date, u.name AS user_name
                FROM task t
                LEFT JOIN sys_user u ON u.id = t.assignee_id
                WHERE /*scope:t*/
                  AND t.status <> 'DONE'
                  AND t.assignee_id IS NOT NULL
                  AND (:userId IS NULL OR t.assignee_id = :userId)
                  AND (
                        (t.start_date IS NOT NULL AND t.due_date IS NOT NULL
                         AND t.start_date <= :to AND t.due_date >= :from)
                     OR (t.start_date IS NULL AND t.due_date BETWEEN :from AND :to)
                     OR (t.due_date IS NULL AND t.start_date BETWEEN :from AND :to)
                     OR (t.start_date IS NULL AND t.due_date IS NULL)
                  )
                ORDER BY t.assignee_id, t.start_date, t.due_date, t.id
                """, nullableParams("from", from, "to", to, "userId", userId));
    }

    /** {@code Map.of} 拒绝 null 值，而过滤参数为空正是常态（不带 releaseId/status/userId 的请求）。 */
    private static Map<String, Object> nullableParams(Object... pairs) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            params.put((String) pairs[i], pairs[i + 1]);
        }
        return params;
    }

    private static SprintViews.SprintRequirement toRequirement(Map<String, Object> row) {
        return new SprintViews.SprintRequirement(
                Rows.toLong(Rows.object(row, "id")),
                Rows.str(row, "code"),
                Rows.str(row, "title"),
                Rows.str(row, "type"),
                Rows.str(row, "status"),
                Rows.str(row, "priority"),
                Rows.toDecimal(Rows.object(row, "estimate_days")),
                Rows.toLong(Rows.object(row, "sprint_id")));
    }
}

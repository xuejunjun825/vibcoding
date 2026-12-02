package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.deliver.support.Rows;
import com.example.platform.common.scope.ScopedJdbc;
import org.springframework.stereotype.Component;

/**
 * 遗留缺陷的跨表只读模型：缺陷（{@code defect}）+ 版本（{@code release}）+ 在案处置。
 *
 * <p>为什么用 {@code ScopedJdbc} 而不是 JPA：这里的可见性不是「这条缺陷能不能看」，而是
 * 「这一版遗留缺陷里，哪些行属于我的数据范围」——域 / 厂商两维收窄只有 SQL 里那一个
 * {@code /*scope:d*}{@code /} 标记能保证（{@code ScopeSql.TABLES} 已登记 {@code defect}：
 * domain_id / vendor_id）。服务层不再自己拼过滤条件，否则「厂商只看自己」就会有第二份实现。</p>
 *
 * <p>「当前处置」用 LEFT JOIN 标量子查询取每个缺陷的<b>一条</b>行：默认取 ACTIVE（未登记即 null），
 * 带 {@code status} 过滤时取该状态的最近一行。用子查询而不是在 WHERE 里再过滤，是为了让
 * 「缺陷仍在但处置已关闭」这种行照样出现在列表里（它仍是遗留缺陷，只是没有在案处置）。</p>
 */
@Component
public class LegacyDefectReadModel {

    /**
     * 列表/汇总共用的基线集：本租户内、挂在<b>已发布</b>版本上、且未关闭的缺陷。
     *
     * <p>三个可选参数用「哨兵值」而不是 SQL {@code IS NULL}：MySQL 的
     * {@code ? IS NULL} 在参数为 NULL 时拿不到类型信息（驱动报 {@code Parameter ... not set}），
     * 而空串 / 0 在语义上是同一件事——没有这个过滤。</p>
     */
    private static final String LEGACY_SQL = """
            SELECT d.id AS defect_id, d.code AS defect_code, d.title AS defect_title,
                   d.severity, d.priority,
                   d.status AS defect_status, d.handler_id, d.found_at, d.release_id,
                   p.id AS disp_id, p.measure, p.reason, p.closing_condition, p.due_date,
                   p.target_release_id, p.status AS disp_status, p.created_at AS disp_created_at,
                   p.closed_by AS disp_closed_by, p.closed_at AS disp_closed_at,
                   tr.code AS target_release_code
            FROM defect d
            JOIN `release` rel
              ON rel.id = d.release_id
             AND rel.tenant_id = d.tenant_id
             AND rel.status = 'PUBLISHED'
            LEFT JOIN defect_disposition p
              ON p.id = (
                    SELECT p2.id
                    FROM defect_disposition p2
                    WHERE p2.tenant_id = d.tenant_id
                      AND p2.defect_id = d.id
                      AND ((:dispStatus = '' AND p2.status = 'ACTIVE')
                           OR (:dispStatus <> '' AND p2.status = :dispStatus))
                    ORDER BY p2.id DESC
                    LIMIT 1)
            LEFT JOIN `release` tr
              ON tr.id = p.target_release_id
             AND tr.tenant_id = p.tenant_id
            WHERE /*scope:d*/
              AND (:includeClosed = 1 OR d.status <> 'CLOSED')
              AND (:releaseId = 0 OR d.release_id = :releaseId)
              AND (:measure = '' OR p.measure = :measure)
              AND (:dispStatus = '' OR p.id IS NOT NULL)
              AND (:overdue = 0 OR (p.status = 'ACTIVE' AND p.due_date < :today))
            ORDER BY d.id
            """;

    private final ScopedJdbc jdbc;

    public LegacyDefectReadModel(ScopedJdbc jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 遗留缺陷列表。
     *
     * @param releaseId 版本过滤（{@code null} = 全部已发布版本）
     * @param measure   处置措施过滤（{@code null} = 不滤；给了这个值，未登记的行自然被排除）
     * @param status    处置状态过滤（{@code null} = 只看 ACTIVE，即「当前处置」）
     * @param overdue       true = 只列在案且逾期的行
     * @param includeClosed true = 连已关闭缺陷一起返回（Lead 裁决 §11 第 2 条：默认不含）
     */
    public List<DispositionViews.LegacyRow> legacy(Long releaseId, String measure, String status,
                                                  boolean overdue, boolean includeClosed,
                                                  LocalDate today) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("includeClosed", includeClosed ? 1 : 0);
        params.put("releaseId", releaseId == null ? 0L : releaseId);
        params.put("measure", measure == null ? "" : measure);
        params.put("dispStatus", status == null ? "" : status);
        params.put("overdue", overdue ? 1 : 0);
        params.put("today", today);
        List<DispositionViews.LegacyRow> rows = new ArrayList<>();
        for (Map<String, Object> row : jdbc.list(LEGACY_SQL, params)) {
            rows.add(toRow(row, today));
        }
        return rows;
    }

    /**
     * 汇总：与列表<b>同一个</b>基线集（同样不带 measure/status/overdue 过滤），在 Java 侧聚合。
     *
     * <p>为什么不写一条 {@code SUM(CASE WHEN ...)}：那样「总数」与「列表行数」就变成两次 SQL 的
     * 口径对齐问题（少一个 JOIN 条件就差几行）。一次查询两处复用，计数与列表永远自洽。</p>
     */
    public DispositionViews.Summary summary(Long releaseId, LocalDate today) {
        return tally(releaseId, legacy(releaseId, null, null, false, false, today));
    }

    /** 纯函数式聚合，便于单测（不碰数据库）。 */
    public static DispositionViews.Summary tally(Long releaseId,
                                                 List<DispositionViews.LegacyRow> rows) {
        long pending = 0;
        long fixNow = 0;
        long defer = 0;
        long waive = 0;
        long overdue = 0;
        for (DispositionViews.LegacyRow row : rows) {
            DispositionViews.DispositionView disposition = row.disposition();
            if (disposition == null) {
                pending++;
                continue;
            }
            switch (disposition.measure()) {
                case DispositionRules.FIX_NOW -> fixNow++;
                case DispositionRules.DEFER_TO_RELEASE -> defer++;
                case DispositionRules.WAIVE -> waive++;
                default -> {
                    // 未知 measure 不计数：DB 里出现它只可能是手工 SQL，计数处不该猜它的归属。
                }
            }
            if (disposition.overdue()) {
                overdue++;
            }
        }
        return new DispositionViews.Summary(releaseId, rows.size(), pending, fixNow, defer, waive,
                overdue);
    }

    /** 一个版本的基本面：只有登记时需要（R1 判 PUBLISHED、R3 判目标是否已发布 / 是否同一个）。 */
    public ReleaseRow release(long releaseId) {
        Map<String, Object> row = jdbc.one("""
                SELECT rel.id, rel.code, rel.status, rel.released_at
                FROM `release` rel
                WHERE /*scope:rel*/ AND rel.id = :releaseId
                """, Map.of("releaseId", releaseId));
        if (row == null) {
            return null;
        }
        return new ReleaseRow(Rows.toLong(Rows.object(row, "id"), releaseId),
                Rows.str(row, "code"), Rows.str(row, "status"),
                Rows.toDateTime(Rows.object(row, "released_at")));
    }

    public record ReleaseRow(long id, String code, String status,
                             java.time.LocalDateTime releasedAt) {

        /** R3 用的最小快照（规则只看 id / code / status）。 */
        public DispositionRules.ReleaseSnapshot snapshot() {
            return new DispositionRules.ReleaseSnapshot(id, code, status);
        }
    }

    /**
     * 逾期候选（在案 + 截止日早于今天）：缺陷侧只取通知要用的字段与责任人。
     *
     * <p>{@code handler_id} 为空时回落到 {@code reporter_id}（契约 §5 R6）——回落在这里做而不是
     * 在服务里，是因为「谁该被通知」也是数据事实，不该在调用点各写一遍 {@code if} </p>
     */
    public List<OverdueCase> overdueCases(LocalDate today) {
        List<OverdueCase> cases = new ArrayList<>();
        for (Map<String, Object> row : jdbc.list("""
                SELECT p.id AS disp_id, p.measure, p.due_date, p.reason,
                       d.id AS defect_id, d.code AS defect_code, d.title AS defect_title,
                       d.severity, d.handler_id, d.reporter_id
                FROM defect_disposition p
                JOIN defect d
                  ON d.id = p.defect_id
                 AND d.tenant_id = p.tenant_id
                WHERE /*scope:d*/
                  AND p.status = 'ACTIVE'
                  AND p.due_date < :today
                ORDER BY p.due_date, p.id
                """, Map.of("today", today))) {
            Long handlerId = Rows.lng(row, "handler_id");
            long reporterId = Rows.toLong(Rows.object(row, "reporter_id"), 0L);
            long notifyUser = handlerId == null || handlerId <= 0 ? reporterId : handlerId;
            cases.add(new OverdueCase(
                    Rows.toLong(Rows.object(row, "disp_id"), 0L),
                    Rows.toLong(Rows.object(row, "defect_id"), 0L),
                    Rows.str(row, "defect_code"),
                    Rows.str(row, "defect_title"),
                    Rows.str(row, "severity"),
                    Rows.str(row, "measure"),
                    Rows.toDate(Rows.object(row, "due_date")),
                    notifyUser));
        }
        return cases;
    }

    /** 一条逾期事实：通知内容与去重键都只依赖这些字段。 */
    public record OverdueCase(long dispositionId, long defectId, String defectCode,
                              String defectTitle, String severity, String measure,
                              LocalDate dueDate, long notifyUserId) {
    }

    /**
     * 目标版本 code 的批量解析（历史列表用）。
     *
     * <p>走 {@code ScopedJdbc} 而不是 JPA：{@code release} 表本身受数据范围管辖
     * （{@code /*scope:rel*}{@code /}），目标版本落在范围外时返回的是「没有 code」而不是越权读到它。
     * 列表里这时显示的就是 {@code targetReleaseId} + {@code null} code，前端按 id 兜底。</p>
     */
    public Map<Long, String> releaseCodes(List<Long> releaseIds) {
        Map<Long, String> codes = new LinkedHashMap<>();
        if (releaseIds == null || releaseIds.isEmpty()) {
            return codes;
        }
        for (Map<String, Object> row : jdbc.list("""
                SELECT rel.id, rel.code
                FROM `release` rel
                WHERE /*scope:rel*/ AND rel.id IN (:ids)
                """, Map.of("ids", releaseIds))) {
            codes.put(Rows.toLong(Rows.object(row, "id"), 0L), Rows.str(row, "code"));
        }
        return codes;
    }

    // ------------------------------------------------------------------ 行映射

    /** 实体 → 视图（登记 / 修改 / 关闭 / 历史共用，overdue 在这里按当天算，不落库）。 */
    public static DispositionViews.DispositionView toView(DefectDispositionEntity entity,
                                                          String targetReleaseCode,
                                                          LocalDate today) {
        return new DispositionViews.DispositionView(
                entity.getId() == null ? 0L : entity.getId(),
                entity.getDefectId(),
                entity.getMeasure(),
                entity.getReason(),
                entity.getClosingCondition(),
                entity.getDueDate(),
                entity.getTargetReleaseId(),
                targetReleaseCode,
                entity.getStatus(),
                DispositionRules.overdue(entity.getStatus(), entity.getDueDate(), today),
                entity.getCreatedAt(),
                entity.getClosedBy(),
                entity.getClosedAt());
    }

    private DispositionViews.LegacyRow toRow(Map<String, Object> row, LocalDate today) {
        Long dispositionId = Rows.lng(row, "disp_id");
        DispositionViews.DispositionView disposition = null;
        if (dispositionId != null) {
            String status = Rows.str(row, "disp_status");
            LocalDate dueDate = Rows.toDate(Rows.object(row, "due_date"));
            disposition = new DispositionViews.DispositionView(
                    dispositionId,
                    Rows.lng(row, "id") == null ? 0L : Rows.lng(row, "id"),
                    Rows.str(row, "measure"),
                    Rows.str(row, "reason"),
                    Rows.str(row, "closing_condition"),
                    dueDate,
                    Rows.lng(row, "target_release_id"),
                    Rows.str(row, "target_release_code"),
                    status,
                    DispositionRules.overdue(status, dueDate, today),
                    Rows.toDateTime(Rows.object(row, "disp_created_at")),
                    Rows.lng(row, "disp_closed_by"),
                    Rows.toDateTime(Rows.object(row, "disp_closed_at")));
        }
        return new DispositionViews.LegacyRow(
                Rows.toLong(Rows.object(row, "defect_id"), 0L),
                Rows.str(row, "defect_code"),
                Rows.str(row, "defect_title"),
                Rows.str(row, "severity"),
                Rows.str(row, "priority"),
                Rows.str(row, "defect_status"),
                Rows.lng(row, "handler_id"),
                Rows.toDateTime(Rows.object(row, "found_at")),
                Rows.lng(row, "release_id"),
                disposition);
    }
}

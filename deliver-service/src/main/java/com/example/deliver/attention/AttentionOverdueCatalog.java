package com.example.deliver.attention;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 逾期判定的<b>唯一一处</b>定义：五类对象的截止列、终态集合、severity 取法、link 前缀，以及
 * 由这些条件生成的清单 SQL（DESIGN-ATTENTION-CENTER §4）。
 *
 * <p>为什么非得集中：逾期判定在这之前散落在四处（甘特图红标、缺陷的 {@code expected_fix_date}、
 * 复盘措施的 {@code due_date}、版本的 {@code planned_release_date}），每处各写一遍
 * {@code < 今天}，于是「今天到期」在不同页面上分别算逾期和不算逾期。本类把「哪一列算截止日」
 * 和「哪些状态算终态」变成 {@link Type} 的字段，SQL 由字段生成，Java 侧判定
 * （{@link Type#isOverdue}）读同一份字段——所以「SQL 说逾期」和「单测说逾期」不可能各说一套。</p>
 *
 * <p>为什么终态用<b>绑定参数</b>而不是内联字面量：{@code NOT IN (:terminalRequirement)} 里的集合
 * 就是 {@link Type#terminalStatuses()} 本身，改一处置态只需要改这个枚举；内联字符串则会让
 * 「单测读的集合」和「SQL 里写的集合」成为两份可以互相漂移的事实。终态口径严格照契约 §4：
 * 需求 {@code CLOSED/ACCEPTED_CLOSED/DONE}、迭代 {@code CLOSED}、缺陷 {@code CLOSED}、
 * 发布单 {@code EXECUTED/FAILED}、复盘措施 {@code DONE/VERIFIED/CANCELLED}。</p>
 *
 * <p>为什么清单是一条 {@code UNION ALL} 而不是五条查询：契约 R7 要求「单次清单查询 ≤ 3 条
 * SQL（按类型批量）」，排序（{@code overdueDays DESC, severity ASC, id ASC}）与分页必须作用在
 * <b>合并后</b>的集合上——五条查询各自排序再在 Java 里归并，分页就会和 total 打架。一条 union
 * 让「按类型筛」「分页」「排序」都退化成同一张表上的 WHERE/ORDER/LIMIT。</p>
 */
public final class AttentionOverdueCatalog {

    /** 清单里出现的五种对象类型（顺序即 {@code byType} 的输出顺序）。 */
    public enum Type {

        /** 需求：截止日取期望交付日，终态 CLOSED / ACCEPTED_CLOSED / DONE。 */
        REQUIREMENT("REQUIREMENT", "/requirements/", "PRIORITY",
                List.of("CLOSED", "ACCEPTED_CLOSED", "DONE")),
        /** 迭代：截止日取 end_date，终态 CLOSED（「已关迭代不算」）。 */
        SPRINT("SPRINT", "/iterations/", "NONE", List.of("CLOSED")),
        /** 缺陷：截止日取 expected_fix_date，终态 CLOSED。 */
        DEFECT("DEFECT", "/defects/", "SEVERITY", List.of("CLOSED")),
        /** 发布单：截止日取<b>关联版本</b>的 planned_release_date，终态 EXECUTED / FAILED。 */
        DEPLOY_ORDER("DEPLOY_ORDER", "/deploy-orders/", "NONE",
                List.of("EXECUTED", "FAILED")),
        /** 复盘措施：截止日取 due_date，终态 DONE / VERIFIED / CANCELLED。 */
        RETRO_ACTION("RETRO_ACTION", "/retrospectives/", "NONE",
                List.of("DONE", "VERIFIED", "CANCELLED"));

        /**
         * severity 的来源。{@code PRIORITY} / {@code SEVERITY} 表示「取对象自身那一列」，
         * {@code NONE} 表示该类型没有严重级（契约 §4：其他一律 NONE）。
         */
        public enum SeveritySource { PRIORITY, SEVERITY, NONE }

        private final String code;
        private final String linkPrefix;
        private final SeveritySource severitySource;
        private final List<String> terminalStatuses;

        Type(String code, String linkPrefix, String severitySource, List<String> terminalStatuses) {
            this.code = code;
            this.linkPrefix = linkPrefix;
            this.severitySource = SeveritySource.valueOf(severitySource);
            this.terminalStatuses = List.copyOf(terminalStatuses);
        }

        public String code() {
            return code;
        }

        public SeveritySource severitySource() {
            return severitySource;
        }

        /** 不算逾期的状态集合（SQL 与 Java 判定共用这一份）。 */
        public List<String> terminalStatuses() {
            return terminalStatuses;
        }

        /** 前端详情页地址（契约 §4 的 link 列）：{@code prefix + 业务主键}。 */
        public String link(long linkId) {
            return linkPrefix + linkId;
        }

        /**
         * 纯判定：{@code dueDate < today} 且状态不是终态。
         *
         * <p>边界刻意用 {@link LocalDate#isBefore}（严格小于）：<b>今天到期不算逾期</b>，
         * 昨天到期算逾期 1 天。这条边界是 §8 S2 的第一条，也是本类唯一一处比较。</p>
         */
        public boolean isOverdue(LocalDate dueDate, String status, LocalDate today) {
            if (dueDate == null || status == null || today == null) {
                return false;
            }
            return dueDate.isBefore(today) && !terminalStatuses.contains(status);
        }

        /** 逾期天数（今天 - 截止日），正整数；未到期返回 0。与 {@link #isOverdue} 同一比较。 */
        public long overdueDays(LocalDate dueDate, LocalDate today) {
            return AttentionOverdueCatalog.overdueDays(dueDate, today);
        }

        /** 宽松解析：大小写不敏感，未知值返回 {@code null}（调用方据此 400）。 */
        public static Type parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (Type type : values()) {
                if (type.code.equals(normalized)) {
                    return type;
                }
            }
            return null;
        }
    }

    /** severity 的允许取值，顺序即排序权重（P0 最严重，NONE 最轻）。 */
    public static final List<String> SEVERITIES = List.of("P0", "P1", "P2", "P3", "NONE");

    /** 契约 §4 的默认排序：逾期天数降序 → severity 升序 → id 升序（分页稳定）。 */
    public static final Comparator<AttentionViews.Item> ORDER =
            Comparator.comparingLong(AttentionViews.Item::overdueDays).reversed()
                    .thenComparingInt(item -> severityRank(item.severity()))
                    .thenComparingLong(AttentionViews.Item::id);

    private AttentionOverdueCatalog() {
    }

    /** 五类对象的类型码，顺序稳定（summary 的 byType 按这个顺序铺满）。 */
    public static List<String> typeCodes() {
        List<String> codes = new ArrayList<>();
        for (Type type : Type.values()) {
            codes.add(type.code());
        }
        return List.copyOf(codes);
    }

    /** severity 的排序权重：P0=0 … NONE=4；未知值按 NONE 处理（防御而不是抛错）。 */
    public static int severityRank(String severity) {
        int index = severity == null ? -1 : SEVERITIES.indexOf(severity.toUpperCase(Locale.ROOT));
        return index < 0 ? SEVERITIES.indexOf("NONE") : index;
    }

    /** 逾期天数；截止日为 {@code null} 时返回 0（没有截止日就谈不上逾期）。 */
    public static long overdueDays(LocalDate dueDate, LocalDate today) {
        if (dueDate == null || today == null || !dueDate.isBefore(today)) {
            return 0L;
        }
        return ChronoUnit.DAYS.between(dueDate, today);
    }

    // ------------------------------------------------------------------ SQL

    /**
     * 生成清单 SQL：五类对象的 {@code UNION ALL}，外面套一层 {@code t} 以便统一筛/排/分页。
     *
     * @param projectId 非空时把这批行收窄到该项目的对象（见 {@code AttentionService#projectId}）
     */
    public static String itemsSql(Long projectId) {
        StringBuilder sql = new StringBuilder(2048);
        sql.append("SELECT t.* FROM (").append(union());
        sql.append(") t WHERE 1 = 1");
        if (projectId != null) {
            // 「只收窄」：project_id 为 NULL 的两类（迭代 / 发布单没有项目列）在这一条下自然退出，
            // 有项目列的三类按项目筛。它永远只会让集合变小，所以不需要第二套成员校验。
            sql.append(" AND t.project_id = :projectId");
        }
        return sql.toString();
    }

    /** 汇总的分组子句；单独给出是因为筛选项必须拼在它<b>之前</b>（拼在后面会被当成 GROUP BY 的一部分）。 */
    public static final String TALLY_GROUP_BY = " GROUP BY t.type, t.severity";

    /**
     * 汇总 SQL：同一份 union 上按 (type, severity) 分组计数——summary 与 items 同源。
     *
     * <p>返回的 SQL 停在 {@code WHERE} 之后、{@link #TALLY_GROUP_BY} 之前，给调用方留出拼筛选项的位置：
     * 「拼在 GROUP BY 之后」不是排序问题，而是一条 {@code only_full_group_by} 会直接报错的语法错误。</p>
     */
    public static String tallySql(Long projectId) {
        StringBuilder sql = new StringBuilder(2048);
        sql.append("SELECT t.type AS type, t.severity AS severity, COUNT(*) AS n FROM (")
                .append(union())
                .append(") t WHERE 1 = 1");
        if (projectId != null) {
            sql.append(" AND t.project_id = :projectId");
        }
        return sql.toString();
    }

    /** 未分组的工作量底料（按人 / 按域各一次）：key_id + 逾期对象数。 */
    public static String overdueCountSql(String groupBy, Long projectId) {
        String keyColumn = "DOMAIN".equals(groupBy) ? "t.domain_id" : "t.owner_id";
        StringBuilder sql = new StringBuilder(2048);
        sql.append("SELECT ").append(keyColumn).append(" AS key_id, COUNT(*) AS n FROM (")
                .append(union())
                .append(") t WHERE ").append(keyColumn).append(" IS NOT NULL");
        if (projectId != null) {
            sql.append(" AND t.project_id = :projectId");
        }
        sql.append(" GROUP BY ").append(keyColumn);
        return sql.toString();
    }

    /** union 的参数：今天（{@code DATEDIFF} 与 {@code < 今天} 共用）+ 五份终态集合。 */
    public static Map<String, Object> unionParams(LocalDate today, Long projectId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("today", today);
        params.put("terminalRequirement", Type.REQUIREMENT.terminalStatuses());
        params.put("terminalSprint", Type.SPRINT.terminalStatuses());
        params.put("terminalDefect", Type.DEFECT.terminalStatuses());
        params.put("terminalDeployOrder", Type.DEPLOY_ORDER.terminalStatuses());
        params.put("terminalRetroAction", Type.RETRO_ACTION.terminalStatuses());
        if (projectId != null) {
            params.put("projectId", projectId);
        }
        return params;
    }

    /**
     * 五个分支的 {@code UNION ALL}。每支都输出同一组列：
     * {@code type,id,code,title,status,severity,severity_rank,owner_id,owner_name,domain_id,
     * domain_name,due_date,link_id,project_id,overdue_days}。
     */
    private static String union() {
        return String.join(" UNION ALL ",
                requirementBranch(), sprintBranch(), defectBranch(),
                deployOrderBranch(), retroActionBranch());
    }

    private static String requirementBranch() {
        return """
                SELECT 'REQUIREMENT' AS type, r.id AS id, r.code AS code, r.title AS title,
                       r.status AS status,
                """ + severityP0("r.priority")
                + """
                       r.owner_user_id AS owner_id, u.name AS owner_name,
                       r.domain_id AS domain_id, d.name AS domain_name,
                       r.expected_delivery_date AS due_date, r.id AS link_id,
                       r.project_id AS project_id,
                       DATEDIFF(:today, r.expected_delivery_date) AS overdue_days
                FROM requirement r
                LEFT JOIN sys_user u ON u.id = r.owner_user_id
                LEFT JOIN biz_domain d ON d.id = r.domain_id AND d.tenant_id = r.tenant_id
                WHERE /*scope:r*/
                  AND r.expected_delivery_date IS NOT NULL
                  AND r.expected_delivery_date < :today
                  AND r.status NOT IN (:terminalRequirement)
                """;
    }

    private static String sprintBranch() {
        return """
                SELECT 'SPRINT' AS type, s.id AS id, CONCAT('SPRINT-', s.id) AS code,
                       s.name AS title, s.status AS status,
                       'NONE' AS severity, 4 AS severity_rank,
                       NULL AS owner_id, NULL AS owner_name,
                       rel.domain_id AS domain_id, d.name AS domain_name,
                       s.end_date AS due_date, s.id AS link_id, NULL AS project_id,
                       DATEDIFF(:today, s.end_date) AS overdue_days
                FROM sprint s
                LEFT JOIN `release` rel ON rel.id = s.release_id AND rel.tenant_id = s.tenant_id
                LEFT JOIN biz_domain d ON d.id = rel.domain_id AND d.tenant_id = s.tenant_id
                WHERE /*scope:s*/
                  AND s.end_date IS NOT NULL
                  AND s.end_date < :today
                  AND s.status NOT IN (:terminalSprint)
                """;
    }

    private static String defectBranch() {
        return """
                SELECT 'DEFECT' AS type, df.id AS id, df.code AS code, df.title AS title,
                       df.status AS status,
                """ + severityP0("df.severity")
                + """
                       df.handler_id AS owner_id, u.name AS owner_name,
                       df.domain_id AS domain_id, d.name AS domain_name,
                       df.expected_fix_date AS due_date, df.id AS link_id,
                       (SELECT rq.project_id FROM requirement rq
                         WHERE rq.id = df.requirement_id AND rq.tenant_id = df.tenant_id) AS project_id,
                       DATEDIFF(:today, df.expected_fix_date) AS overdue_days
                FROM defect df
                LEFT JOIN sys_user u ON u.id = df.handler_id
                LEFT JOIN biz_domain d ON d.id = df.domain_id AND d.tenant_id = df.tenant_id
                WHERE /*scope:df*/
                  AND df.expected_fix_date IS NOT NULL
                  AND df.expected_fix_date < :today
                  AND df.status NOT IN (:terminalDefect)
                """;
    }

    private static String deployOrderBranch() {
        return """
                SELECT 'DEPLOY_ORDER' AS type, o.id AS id, o.code AS code, o.code AS title,
                       o.status AS status,
                       'NONE' AS severity, 4 AS severity_rank,
                       o.owner_id AS owner_id, u.name AS owner_name,
                       rel.domain_id AS domain_id, d.name AS domain_name,
                       rel.planned_release_date AS due_date, o.id AS link_id, NULL AS project_id,
                       DATEDIFF(:today, rel.planned_release_date) AS overdue_days
                FROM deploy_order o
                JOIN `release` rel ON rel.id = o.release_id AND rel.tenant_id = o.tenant_id
                LEFT JOIN sys_user u ON u.id = o.owner_id
                LEFT JOIN biz_domain d ON d.id = rel.domain_id AND d.tenant_id = o.tenant_id
                WHERE /*scope:o*/
                  AND rel.planned_release_date < :today
                  AND o.status NOT IN (:terminalDeployOrder)
                """;
    }

    private static String retroActionBranch() {
        return """
                SELECT 'RETRO_ACTION' AS type, a.id AS id, CONCAT(rt.code, '-', a.seq) AS code,
                       a.content AS title, a.status AS status,
                       'NONE' AS severity, 4 AS severity_rank,
                       a.owner_user_id AS owner_id, u.name AS owner_name,
                       rt.domain_id AS domain_id, d.name AS domain_name,
                       a.due_date AS due_date, rt.id AS link_id, rt.project_id AS project_id,
                       DATEDIFF(:today, a.due_date) AS overdue_days
                FROM retro_action a
                JOIN retrospective rt ON rt.id = a.retro_id AND rt.tenant_id = a.tenant_id
                LEFT JOIN sys_user u ON u.id = a.owner_user_id
                LEFT JOIN biz_domain d ON d.id = rt.domain_id AND d.tenant_id = rt.tenant_id
                WHERE /*scope:rt*/
                  AND a.due_date < :today
                  AND a.status NOT IN (:terminalRetroAction)
                """;
    }

    /**
     * severity 两列：原值（P0–P3，其它含 NULL 一律 NONE）+ 排序权重（0–4）。
     *
     * <p>列名在 CASE 里出现两次（取值 + 权重），所以传列名而不是值——两次求值必须是同一个表达式。</p>
     */
    private static String severityP0(String column) {
        return "       CASE WHEN " + column + " IN ('P0','P1','P2','P3') THEN " + column
                + " ELSE 'NONE' END AS severity,\n"
                + "       CASE " + column + " WHEN 'P0' THEN 0 WHEN 'P1' THEN 1"
                + " WHEN 'P2' THEN 2 WHEN 'P3' THEN 3 ELSE 4 END AS severity_rank,\n";
    }

}

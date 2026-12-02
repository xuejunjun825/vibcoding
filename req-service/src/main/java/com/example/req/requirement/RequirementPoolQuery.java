package com.example.req.requirement;

import com.example.platform.common.scope.ScopedJdbc;
import com.example.req.customfield.CustomFieldFilters;
import com.example.req.customfield.CustomFieldQuery;
import com.example.req.requirement.RequirementViews.Page;
import com.example.req.requirement.RequirementViews.Rollup;
import com.example.req.requirement.RequirementViews.View;
import com.example.req.requirement.RequirementRollup.ChildAggregate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 需求池查询：8 类筛选 + 聚合/平铺两种视图。
 *
 * <p>聚合与平铺共用同一个 WHERE 与同一个 ORDER BY，因此同一筛选条件下两者行数必然一致；
 * 聚合视图只是额外挂上子需求人天/完成度汇总（与详情页同一 {@link RequirementRollup} 算法）。</p>
 *
 * <p>所有 SQL 都带 {@code /*scope:r*}{@code /} 标记，缺失会被 ScopedJdbc fail-closed 拒绝。</p>
 */
@Component
public class RequirementPoolQuery {

    private static final String COLUMNS = """
            r.id AS id, r.code AS code, r.type AS type, r.status AS status, r.priority AS priority,
            r.title AS title, r.description AS description, r.parent_id AS parent_id,
            r.domain_id AS domain_id, r.origin_org_id AS origin_org_id,
            r.owner_user_id AS owner_user_id, r.reporter_id AS reporter_id,
            r.owner_vendor_id AS owner_vendor_id,
            r.assignee_vendor_id AS assignee_vendor_id, r.release_id AS release_id,
            r.estimate_days AS estimate_days, r.actual_days AS actual_days, r.mr_url AS mr_url,
            r.expected_delivery_date AS expected_delivery_date, r.plan_start_date AS plan_start_date,
            r.plan_end_date AS plan_end_date, r.closed_at AS closed_at, r.updated_at AS updated_at,
            r.project_id AS project_id, r.product_id AS product_id, r.module_id AS module_id,
            r.sprint_id AS sprint_id, sp.name AS sprint_name
            """;

    /**
     * r53：迭代名走 LEFT JOIN 一次取回（整页一条 SQL），不按行回查 sprint。
     *
     * <p>JOIN 条件带 {@code sp.tenant_id = r.tenant_id}：跨租户同 id 的历史脏数据不会串名字。
     * 未入迭代的需求 {@code r.sprint_id IS NULL}，LEFT JOIN 得到 {@code sprint_name = null}。</p>
     */
    private static final String FROM_REQUIREMENT = "FROM requirement r"
            + " LEFT JOIN sprint sp ON sp.id = r.sprint_id AND sp.tenant_id = r.tenant_id WHERE ";

    private final ScopedJdbc jdbc;
    private final RequirementStateMachine stateMachine;
    /**
     * 动作判定的唯一入口（r27）：池/搜索/导出每页调一次 {@code allowedActionsByRow}，
     * 与详情共用同一条链（状态机 ∩ 权限矩阵 → r26 评估门）。本类只负责取行列与拼视图。
     */
    private final RequirementService requirementService;
    /** 标签批量读路径（r39）：整页一次 join，避免列表 N+1。 */
    private final RequirementTagQuery tagQuery;
    /**
     * 跟单热度（r47）：整页一次分组查询。setter 注入而不是构造器参数——本类的四参构造被既有单测
     * 直接 new，抬参数会一次改掉一批测试；未注入时列表热度退化为 0/false。
     */
    private RequirementFollowQuery followQuery;

    /**
     * 项目级隔离（r49）：把「当前项目头 / 我参与的活跃项目集合」翻译成一句 AND 谓词。
     *
     * <p>setter 注入：四参构造被既有单测直接 new；未注入时（纯 SQL 单测）不加项目条件，
     * 与 r48 行为一致。生产容器里恒在。</p>
     */
    private com.example.req.project.ProjectScope projectScope;

    /** 三对展示名的批量端口（r49）：整页一次 join，禁止按行补查。 */
    private com.example.req.project.RequirementProjectRefQuery projectRefs;

    /**
     * 自定义字段的批量读路径（r50）：整页一条 {@code IN}，与详情/导出同一个
     * {@link CustomFieldQuery#valuesByBizIds}。setter 注入的理由同 r47/r49：四参构造被既有单测
     * 直接 new，未注入时视图里的 {@code customFields} 退化成空 Map。
     */
    private CustomFieldQuery customFields;

    public RequirementPoolQuery(ScopedJdbc jdbc, RequirementStateMachine stateMachine,
                                RequirementService requirementService,
                                RequirementTagQuery tagQuery) {
        this.jdbc = jdbc;
        this.stateMachine = stateMachine;
        this.requirementService = requirementService;
        this.tagQuery = tagQuery;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFollowQuery(RequirementFollowQuery followQuery) {
        this.followQuery = followQuery;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProjectScope(com.example.req.project.ProjectScope projectScope) {
        this.projectScope = projectScope;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProjectRefs(com.example.req.project.RequirementProjectRefQuery projectRefs) {
        this.projectRefs = projectRefs;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCustomFields(CustomFieldQuery customFields) {
        this.customFields = customFields;
    }

    public Page<View> page(PoolFilter filter) {
        Map<String, Object> params = params(filter);
        String where = where(filter);
        long total = jdbc.count("SELECT COUNT(*) " + FROM_REQUIREMENT + where, params);

        if (total == 0 || filter.offset() >= total) {
            return new Page<>(List.of(), total, filter.page(), filter.size());
        }

        Map<String, Object> pageParams = new HashMap<>(params);
        pageParams.put("limit", filter.size());
        pageParams.put("offset", filter.offset());
        List<Map<String, Object>> rows = jdbc.list(
                "SELECT " + COLUMNS + " " + FROM_REQUIREMENT + where
                        + orderBy(filter) + " LIMIT :limit OFFSET :offset",
                pageParams);

        Map<Long, Rollup> rollups = filter.aggregate() ? rollups(rows) : Map.of();
        Map<Long, List<String>> actions = actionsByRow(rows);
        Map<Long, List<RequirementViews.TagView>> tags = tagsByRow(rows);
        Map<Long, RequirementFollowQuery.Stats> follows = followsByRow(rows);
        Map<Long, com.example.req.project.RequirementProjectRefQuery.Ref> refs = refsByRow(rows);
        Map<Long, Map<String, Object>> customFieldsByRow = customFieldsByRow(rows);
        List<View> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long id = Rows.toLong(Rows.object(row, "id"));
            items.add(toView(row, rollups.get(id), actions.getOrDefault(id, List.of()),
                    tags.getOrDefault(id, List.of()),
                    follows.getOrDefault(id, RequirementFollowQuery.Stats.EMPTY),
                    refs.getOrDefault(id, com.example.req.project.RequirementProjectRefQuery.Ref.EMPTY),
                    customFieldsByRow.getOrDefault(id, Map.of())));
        }
        return new Page<>(items, total, filter.page(), filter.size());
    }

    /** 导出用：沿用同一 page() 逐页取，顺序稳定，行数严格等于 count。 */
    public List<View> all(PoolFilter filter, int maxRows) {
        List<View> out = new ArrayList<>();
        int pageNo = 1;
        int size = PoolFilter.MAX_SIZE;
        while (out.size() < maxRows) {
            PoolFilter slice = new PoolFilter(filter.type(), filter.keyword(), filter.parentId(),
                    filter.releaseId(), filter.ownerId(), filter.priority(), filter.status(),
                    filter.domainId(), filter.vendorId(), filter.orgId(), filter.dateFrom(),
                    filter.dateTo(), filter.view(), filter.overdue(), pageNo, size,
                    filter.projectId(), filter.productId(), filter.moduleId(),
                    filter.customFilters(), filter.sprintId(), filter.conditions(),
                    filter.sortBy(), filter.sortDesc());
            Page<View> page = page(slice);
            out.addAll(page.items());
            if (page.items().size() < size || out.size() >= page.total()) {
                break;
            }
            pageNo++;
        }
        return out.size() > maxRows ? out.subList(0, maxRows) : out;
    }

    /** 导出行数校验用：与 page() 完全同一 WHERE，避免两次口径漂移。 */
    public long count(PoolFilter filter) {
        return jdbc.count("SELECT COUNT(*) " + FROM_REQUIREMENT + where(filter), params(filter));
    }

    /**
     * 导出用：按主键 keyset 分批，而不是 deep OFFSET。
     *
     * <p>10 万行时 {@code LIMIT 200 OFFSET 99800} 每批都要扫过前面所有行（O(n²)，实测 25s 超时）；
     * keyset 每批从 {@code afterId} 之后继续，整表只扫一遍。顺序按 id 升序，与列表的
     * {@code updated_at DESC} 不同——导出不承诺与屏幕同序，只承诺行数等于 total。</p>
     */
    public List<View> exportBatch(PoolFilter filter, long afterId, int limit) {
        Map<String, Object> params = params(filter);
        params.put("afterId", afterId);
        params.put("limit", Math.min(Math.max(limit, 1), 5000));
        List<Map<String, Object>> rows = jdbc.list(
                "SELECT " + COLUMNS + " " + FROM_REQUIREMENT + where(filter)
                        + " AND r.id > :afterId ORDER BY r.id LIMIT :limit",
                params);
        Map<Long, List<String>> actions = actionsByRow(rows);
        Map<Long, List<RequirementViews.TagView>> tags = tagsByRow(rows);
        Map<Long, RequirementFollowQuery.Stats> follows = followsByRow(rows);
        Map<Long, com.example.req.project.RequirementProjectRefQuery.Ref> refs = refsByRow(rows);
        Map<Long, Map<String, Object>> customFieldsByRow = customFieldsByRow(rows);
        List<View> items = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long id = Rows.toLong(Rows.object(row, "id"));
            items.add(toView(row, null, actions.getOrDefault(id, List.of()),
                    tags.getOrDefault(id, List.of()),
                    follows.getOrDefault(id, RequirementFollowQuery.Stats.EMPTY),
                    refs.getOrDefault(id, com.example.req.project.RequirementProjectRefQuery.Ref.EMPTY),
                    customFieldsByRow.getOrDefault(id, Map.of())));
        }
        return items;
    }

    /**
     * 整页一次判定（r27）：把行里的「类型/状态/报告人/人天」交给
     * {@link RequirementService#allowedActionsByRow}，本类不自行判定任何一个动作。
     */
    private Map<Long, List<String>> actionsByRow(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        List<RequirementService.ActionRow> batch = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long id = Rows.toLong(Rows.object(row, "id"));
            if (id == null) {
                continue;
            }
            batch.add(new RequirementService.ActionRow(id, Rows.str(row, "type"),
                    Rows.str(row, "status"), Rows.toLong(Rows.object(row, "reporter_id")),
                    Rows.toDecimal(Rows.object(row, "estimate_days")),
                    Rows.toLong(Rows.object(row, "assignee_vendor_id"))));
        }
        return batch.isEmpty() ? Map.of() : requirementService.allowedActionsByRow(batch);
    }

    private Map<Long, Rollup> rollups(List<Map<String, Object>> rows) {
        List<Long> ids = rows.stream().map(row -> Rows.toLong(Rows.object(row, "id")))
                .filter(java.util.Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<Map<String, Object>> grouped = jdbc.list("""
                SELECT g.parent_id AS parent_id, g.status AS status, COUNT(*) AS cnt,
                       SUM(COALESCE(g.estimate_days, 0)) AS est, SUM(COALESCE(g.actual_days, 0)) AS act
                FROM requirement g
                WHERE g.parent_id IN (:ids) AND /*scope:g*/
                GROUP BY g.parent_id, g.status
                """, Map.of("ids", ids));

        Map<Long, List<ChildAggregate>> byParent = new LinkedHashMap<>();
        for (Map<String, Object> row : grouped) {
            Long parentId = Rows.toLong(Rows.object(row, "parent_id"));
            if (parentId == null) {
                continue;
            }
            byParent.computeIfAbsent(parentId, key -> new ArrayList<>()).add(new ChildAggregate(
                    Rows.str(row, "status", "STATUS"),
                    Rows.toLong(Rows.object(row, "cnt", "CNT"), 0),
                    Rows.toDecimal(Rows.object(row, "est", "EST")),
                    Rows.toDecimal(Rows.object(row, "act", "ACT"))));
        }

        Map<Long, Rollup> result = new HashMap<>();
        byParent.forEach((parentId, groups) ->
                result.put(parentId, RequirementRollup.fromGroups(groups,
                        stateMachine::isTerminalAcrossTypes)));
        return result;
    }

    private String where(PoolFilter filter) {
        String sql = """
                1 = 1
                AND /*scope:r*/
                AND (:type IS NULL OR r.type = :type)
                AND (:status IS NULL OR r.status = :status)
                AND (:priority IS NULL OR r.priority = :priority)
                AND (:parentId IS NULL OR r.parent_id = :parentId)
                AND (:releaseId IS NULL OR r.release_id = :releaseId)
                AND (:ownerId IS NULL OR r.owner_user_id = :ownerId)
                AND (:vendorId IS NULL OR r.assignee_vendor_id = :vendorId)
                AND (:orgId IS NULL OR r.origin_org_id = :orgId)
                AND (:domainId IS NULL OR r.domain_id = :domainId
                     OR EXISTS (SELECT 1 FROM requirement_domain_rel d
                                WHERE d.requirement_id = r.id AND d.domain_id = :domainId))
                AND (:keyword IS NULL OR r.title LIKE :keyword OR r.code LIKE :keyword)
                AND (:dateFrom IS NULL OR r.updated_at >= :dateFrom)
                AND (:dateTo IS NULL OR r.updated_at < :dateTo)
                AND (:overdue = FALSE OR (r.closed_at IS NULL AND r.plan_end_date IS NOT NULL
                     AND r.plan_end_date < CURDATE()))
                AND (:projectId IS NULL OR r.project_id = :projectId)
                AND (:productId IS NULL OR r.product_id = :productId)
                AND (:moduleId IS NULL OR r.module_id = :moduleId)
                AND (:sprintId IS NULL OR r.sprint_id = :sprintId)
                """;
        // 项目级隔离（r49）接在最后：与上面所有条件 AND，替换不了任何一个。
        // 管理者得到「:__projRestricted = FALSE」恒真；非管理者得到
        // 「未挂项目 OR 我参与的活跃项目」——空集合时只剩未挂项目的行。
        //
        // r50 自定义字段筛选接在最后：每个 {@code cf_<code>} 一段 AND EXISTS 半连接，
        // 与上面所有条件 AND 叠加，替换不了任何一个；没有 cf_ 参数时拼出空串。
        return sql + conditions(filter.conditions()) + projectPredicate()
                + CustomFieldFilters.sql(filter.customFilters(), "r");
    }

    /**
     * 多值/运算符条件（r54 §4.1）：每条一段 {@code AND col [NOT] IN (:mqN)} 或 {@code IS [NOT] NULL}，
     * 与上面的单值谓词 AND 叠加——所以 {@code status} 与 {@code status__ne} 同时出现时是「都在」，
     * 不是谁覆盖谁（§5 R5）。
     *
     * <p>参数名用 {@code mq0..} 前缀，与既有 {@code :status}/{@code :ownerId} 分开：多值条件与单值
     * 谓词可以同时存在（{@code status=POOLED&status__in=SCHEDULED,CLOSED}），同名会互相覆盖。</p>
     *
     * <p>列名来自 {@link #columnOf} 的 switch，用户输入只决定「取值」，永远进不了 SQL 文本。</p>
     */
    private String conditions(List<PoolQueryParser.Condition> conditions) {
        if (conditions == null || conditions.isEmpty()) {
            return "";
        }
        StringBuilder sql = new StringBuilder();
        int index = 0;
        for (PoolQueryParser.Condition condition : conditions) {
            String param = "mq" + index++;
            String column = columnOf(condition.field());
            sql.append(" AND ");
            switch (condition.op()) {
                case IN -> {
                    if ("domainId".equals(condition.field())) {
                        sql.append("(r.domain_id IN (:").append(param).append(')')
                                .append(" OR EXISTS (SELECT 1 FROM requirement_domain_rel d")
                                .append(" WHERE d.requirement_id = r.id AND d.domain_id IN (:")
                                .append(param).append(")))");
                    } else {
                        sql.append(column).append(" IN (:").append(param).append(')');
                    }
                }
                case NOT_IN -> {
                    if ("domainId".equals(condition.field())) {
                        // NULL 语义：domain_id 为空的行既不属于任何域，也不该被「排除某些域」误删，
                        // 判决权交给半连接（它命中才算「属于被排除的域」）。
                        sql.append("(r.domain_id IS NULL OR r.domain_id NOT IN (:").append(param).append("))")
                                .append(" AND NOT EXISTS (SELECT 1 FROM requirement_domain_rel d")
                                .append(" WHERE d.requirement_id = r.id AND d.domain_id IN (:")
                                .append(param).append("))");
                    } else {
                        sql.append(column).append(" NOT IN (:").append(param).append(')');
                    }
                }
                case IS_NULL -> sql.append(column).append(" IS NULL");
                case IS_NOT_NULL -> sql.append(column).append(" IS NOT NULL");
            }
        }
        return sql.toString();
    }

    /** 维度 → 列：白名单在此一处收口。 */
    private static String columnOf(String field) {
        return switch (field) {
            case "type" -> "r.type";
            case "status" -> "r.status";
            case "priority" -> "r.priority";
            case "ownerId" -> "r.owner_user_id";
            case "domainId" -> "r.domain_id";
            case "vendorId" -> "r.assignee_vendor_id";
            default -> throw new IllegalStateException("未知筛选维度：" + field);
        };
    }

    /** 排序：字段经白名单映射到列，方向由布尔决定；次序键固定 {@code r.id DESC} 保证翻页稳定。 */
    private static String orderBy(PoolFilter filter) {
        String column = switch (filter.sortBy() == null ? "" : filter.sortBy()) {
            case "createdAt" -> "r.created_at";
            case "code" -> "r.code";
            case "priority" -> "r.priority";
            case "status" -> "r.status";
            case "planEndDate" -> "r.plan_end_date";
            case "estimateDays" -> "r.estimate_days";
            default -> "r.updated_at";
        };
        return " ORDER BY " + column + (filter.sortDesc() ? " DESC" : " ASC") + ", r.id DESC";
    }

    private String projectPredicate() {
        return projectScope == null ? "" : " AND " + projectScope.predicate("r");
    }

    private Map<String, Object> params(PoolFilter filter) {
        Map<String, Object> params = new HashMap<>();
        params.put("type", filter.type());
        params.put("status", filter.status());
        params.put("priority", filter.priority());
        params.put("parentId", filter.parentId());
        params.put("releaseId", filter.releaseId());
        params.put("ownerId", filter.ownerId());
        params.put("vendorId", filter.vendorId());
        params.put("orgId", filter.orgId());
        params.put("domainId", filter.domainId());
        params.put("keyword", filter.keyword() == null ? null : "%" + filter.keyword() + "%");
        params.put("dateFrom", filter.dateFrom());
        params.put("dateTo", filter.dateTo() == null ? null : filter.dateTo().plusDays(1));
        params.put("overdue", Boolean.TRUE.equals(filter.overdue()));
        params.put("projectId", filter.projectId());
        params.put("productId", filter.productId());
        params.put("moduleId", filter.moduleId());
        params.put("sprintId", filter.sprintId());
        if (projectScope != null) {
            projectScope.bind(projectScope.filter(), params);
        }
        CustomFieldFilters.bind(filter.customFilters(), "REQUIREMENT", params);
        if (filter.conditions() != null && !filter.conditions().isEmpty()) {
            int index = 0;
            for (PoolQueryParser.Condition condition : filter.conditions()) {
                if (condition.op() == PoolQueryParser.Op.IS_NULL
                        || condition.op() == PoolQueryParser.Op.IS_NOT_NULL) {
                    index++;
                    continue;
                }
                // 列表值交给命名参数 JDBC 模板展开成 IN (?,?,...)（L9 只允许读路径单点，注释里也不写类名）；
                // 空列表已被解析器拦掉，这里不会拼出 IN () 这种语法错误。
                params.put("mq" + index++, condition.values());
            }
        }
        return params;
    }

    /**
     * 整页自定义字段值一次取回（r50）：一条 {@code IN}，禁止按行回查。
     *
     * <p>与详情/导出同源（{@link CustomFieldQuery#valuesByBizIds}）：契约 §5 R8 要求四个出口
     * 逐字一致，各写一套拼装必然分叉。</p>
     */
    private Map<Long, Map<String, Object>> customFieldsByRow(List<Map<String, Object>> rows) {
        if (customFields == null || rows == null || rows.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long id = Rows.toLong(Rows.object(row, "id"));
            if (id != null) {
                ids.add(id);
            }
        }
        return customFields.valuesByBizIds(
                com.example.platform.common.tenant.TenantContext.require().tenantId(),
                RequirementService.BIZ_TYPE, ids);
    }

    /**
     * 整页项目/产品/模块展示名一次取回（r49）：一条 SQL + 一次 IN，避免每行三次回查。
     *
     * <p>与详情共用 {@link com.example.req.project.RequirementProjectRefQuery}，四个出口
     * （列表/详情/导出/版本详情）名字口径不可能分叉。</p>
     */
    private Map<Long, com.example.req.project.RequirementProjectRefQuery.Ref> refsByRow(List<Map<String, Object>> rows) {
        if (projectRefs == null || rows == null || rows.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long id = Rows.toLong(Rows.object(row, "id"));
            if (id != null) {
                ids.add(id);
            }
        }
        return projectRefs.forRequirements(ids);
    }

    /** 整页标签一次取回（r39）：键为需求 id，值为空时前端不渲染标签行。 */
    private Map<Long, List<RequirementViews.TagView>> tagsByRow(List<Map<String, Object>> rows) {
        List<Long> ids = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long id = Rows.toLong(Rows.object(row, "id"));
            if (id != null) {
                ids.add(id);
            }
        }
        return tagQuery.byRequirementIds(ids);
    }

    /** 整页跟单热度一次分组查询（r47）：与详情共用 {@link RequirementFollowQuery#stats(List)}。 */
    private Map<Long, RequirementFollowQuery.Stats> followsByRow(List<Map<String, Object>> rows) {
        if (followQuery == null || rows == null || rows.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Long id = Rows.toLong(Rows.object(row, "id"));
            if (id != null) {
                ids.add(id);
            }
        }
        return followQuery.stats(ids);
    }

    View toView(Map<String, Object> row, Rollup rollup, List<String> allowedActions,
                List<RequirementViews.TagView> tags, RequirementFollowQuery.Stats follow,
                com.example.req.project.RequirementProjectRefQuery.Ref ref,
                Map<String, Object> customFields) {
        Long id = Rows.toLong(Rows.object(row, "id"));
        String type = Rows.str(row, "type");
        String status = Rows.str(row, "status");
        return new View(id, Rows.str(row, "code"), type, status, Rows.str(row, "priority"),
                Rows.str(row, "title"), Rows.str(row, "description"),
                Rows.toLong(Rows.object(row, "parent_id")), null,
                Rows.toLong(Rows.object(row, "domain_id")),
                Rows.toLong(Rows.object(row, "origin_org_id")),
                Rows.toLong(Rows.object(row, "owner_user_id")),
                Rows.toLong(Rows.object(row, "owner_vendor_id")),
                Rows.toLong(Rows.object(row, "assignee_vendor_id")),
                Rows.toLong(Rows.object(row, "release_id")),
                Rows.toDecimal(Rows.object(row, "estimate_days")),
                Rows.toDecimal(Rows.object(row, "actual_days")),
                Rows.str(row, "mr_url"),
                Rows.toDate(Rows.object(row, "expected_delivery_date")),
                Rows.toDate(Rows.object(row, "plan_start_date")),
                Rows.toDate(Rows.object(row, "plan_end_date")),
                Rows.toDateTime(Rows.object(row, "closed_at")),
                Rows.toDateTime(Rows.object(row, "updated_at")),
                rollup, allowedActions, Map.of(),
                Rows.toLong(Rows.object(row, "project_id")), null,
                follow.followCount(), follow.followedByMe(),
                Rows.str(row, "close_reason"), Rows.toLong(Rows.object(row, "merged_into_id")),
                ref.projectCode(), ref.projectName(),
                Rows.toLong(Rows.object(row, "product_id")), ref.productName(),
                Rows.toLong(Rows.object(row, "module_id")), ref.moduleName(),
                Rows.toLong(Rows.object(row, "sprint_id")), Rows.str(row, "sprint_name"),
                customFields, tags);
    }
}

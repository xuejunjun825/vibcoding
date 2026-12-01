package com.example.req.project;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.tenant.TenantContext;
import com.example.req.sys.SysDb;
import org.springframework.stereotype.Component;

/**
 * 需求上的「项目 / 产品 / 模块」七字段，四个出口<b>同源</b>（契约 §4 / S3-1）。
 *
 * <p>列表、详情、导出、版本详情都要回 {@code projectId/projectCode/projectName} +
 * {@code productId/productName} + {@code moduleId/moduleName}。如果每处各拼一段 JOIN，某天
 * 改了「项目的展示名」就会只在四个出口中的三个生效——这正是契约要求「同源」的原因，所以只有
 * 本类认识这四张表的关系，{@code View} 只接收结果。</p>
 *
 * <p><b>为什么列表用一次批量查询</b>：需求池一页 20~100 行，逐行回查项目名就是 N+1（100 行 =
 * 100 次往返，且每次都过一遍租户条件）。这里按当页 id 集合一次查完，{@link #forRequirements}
 * 的结果直接喂给 {@code toView}。详情只有一行，走同一条 SQL（{@code IN} 一个 id），没有第二套
 * 拼法——同源不是「同一个服务」，是「同一句 SQL」。</p>
 *
 * <p>历史需求（{@code project_id/product_id/module_id} 全为 NULL）在结果里得到全 null 的
 * {@link Ref}：LEFT JOIN 保证行数等于需求数，不会因为缺主数据就把需求从列表里吞掉。</p>
 */
@Component
public class RequirementProjectRefQuery {

    private final SysDb db;

    public RequirementProjectRefQuery(SysDb db) {
        this.db = db;
    }

    /**
     * 需求的四个展示字段（项目名/产品名/模块名）——空值表示未挂载。
     *
     * <p>record 而不是三个独立回查：调用方（{@code View} 构造处）只有一次机会把七字段填齐，
     * 少填一个就会在四个出口之一静默变成 null。</p>
     */
    public record Ref(Long projectId, String projectCode, String projectName,
                      Long productId, String productName,
                      Long moduleId, String moduleName) {

        /** 未挂载任何项目/产品/模块。 */
        public static final Ref EMPTY = new Ref(null, null, null, null, null, null, null);

        public boolean empty() {
            return projectId == null && productId == null && moduleId == null;
        }
    }

    /**
     * 单条需求的展示字段：按调用方手里的三个 id 直接查名字（详情/创建/更新/状态流转）。
     *
     * <p>为什么不按 requirement.id 回查：写路径刚 {@code repository.save} 过，JPA 的 native query
     * 不保证先 flush，回查可能读到旧行（更新响应里项目/产品名不跟着变）。按 id 查名字与需求行无关，
     * 也就没有这个时序问题；LEFT JOIN 的语义与批量版完全一致（同一组表、同一组关联条件）。</p>
     */
    public Ref of(Long projectId, Long productId, Long moduleId) {
        if (projectId == null && productId == null && moduleId == null) {
            return Ref.EMPTY;
        }
        Object[] row = db.row("SELECT p.id, p.code, p.name, pr.id, pr.name, m.id, m.name"
                        + " FROM (SELECT ? AS pid, ? AS prdid, ? AS mid, ? AS tid) seed"
                        + " LEFT JOIN project p ON p.id = seed.pid AND p.tenant_id = seed.tid"
                        + " LEFT JOIN product pr ON pr.id = seed.prdid AND pr.tenant_id = seed.tid"
                        + " LEFT JOIN module m ON m.id = seed.mid AND m.tenant_id = seed.tid",
                        projectId, productId, moduleId, TenantContext.require().tenantId())
                .orElse(null);
        if (row == null) {
            return Ref.EMPTY;
        }
        return new Ref(
                SysDb.asNullableLong(row[0]),
                SysDb.asString(row[1]),
                SysDb.asString(row[2]),
                SysDb.asNullableLong(row[3]),
                SysDb.asString(row[4]),
                SysDb.asNullableLong(row[5]),
                SysDb.asString(row[6]));
    }

    /**
     * 批量：{@code requirement.id → Ref}。缺主数据的格子回 null 字段，不丢行。
     *
     * <p>占位符按 id 个数拼（SysDb 是位置参数，没有命名参数展开）；调用方传的是当页 id，
     * 数量受分页大小约束，不存在 SQL 过长的风险。</p>
     */
    public Map<Long, Ref> forRequirements(Collection<Long> requirementIds) {
        if (requirementIds == null || requirementIds.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = requirementIds.stream().filter(id -> id != null && id > 0).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        StringBuilder sql = new StringBuilder("SELECT r.id, p.id, p.code, p.name,"
                + " pr.id, pr.name, m.id, m.name FROM requirement r"
                + " LEFT JOIN project p ON p.id = r.project_id AND p.tenant_id = r.tenant_id"
                + " LEFT JOIN product pr ON pr.id = r.product_id AND pr.tenant_id = r.tenant_id"
                + " LEFT JOIN module m ON m.id = r.module_id AND m.tenant_id = r.tenant_id"
                + " WHERE r.tenant_id = ? AND r.id IN (");
        for (int i = 0; i < ids.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(')');
        Object[] params = new Object[ids.size() + 1];
        params[0] = TenantContext.require().tenantId();
        for (int i = 0; i < ids.size(); i++) {
            params[i + 1] = ids.get(i);
        }
        Map<Long, Ref> result = new LinkedHashMap<>();
        for (Object[] row : db.rows(sql.toString(), params)) {
            result.put(SysDb.asLong(row[0]), new Ref(
                    SysDb.asNullableLong(row[1]),
                    SysDb.asString(row[2]),
                    SysDb.asString(row[3]),
                    SysDb.asNullableLong(row[4]),
                    SysDb.asString(row[5]),
                    SysDb.asNullableLong(row[6]),
                    SysDb.asString(row[7])));
        }
        return result;
    }
}

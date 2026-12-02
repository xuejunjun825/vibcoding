package com.example.req.customfield;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.example.platform.common.tenant.TenantContext;
import com.example.req.project.ProjectScope;
import com.example.req.sys.SysDb;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 用一条存在性查询实现 {@link CustomFieldBizGuard}（契约 §5 R7 的隔离）。
 *
 * <p>六种业务对象各有各的表，但「存在性」这一件事只需要 {@code id + tenant_id}：跨租户就是不存在。
 * 项目可见性只对需求生效（r49 只给 {@code requirement} 加了 {@code project_id}），所以
 * {@link #projectOf} 也只回需求的 {@code project_id}，其余对象返回 {@code null}——
 * 生效集退化成「租户级字段」，这正是它们当前的语义。</p>
 *
 * <p>为什么用 {@link SysDb} 而不是 {@code ScopedJdbc}：这两张自定义字段表没有域/厂商/组织列，
 * 注册进 {@code ScopeSql} 只能落 {@code TableSpec.NONE}，而 SELF 档对 NONE 是 fail-closed
 * （{@code 1 = 0}），会把字段表单对 {@code SUB_BUSINESS} 一并挡掉。隔离由这里显式的
 * {@code tenant_id = ?} + {@link ProjectScope#requireRowVisible} 保证，与 r49 的
 * {@code RequirementProjectRefQuery} 同一手法（lint L9 只禁 {@code JdbcTemplate}，
 * {@code SysDb} 是 {@code EntityManager} 包装，不在禁令内）。</p>
 */
@Component
public class CustomFieldBizGuardImpl implements CustomFieldBizGuard {

    /** bizType → 业务表。取值来自契约 §3.1 的白名单，新增类型必须同时补这一行。 */
    private static final Map<String, String> TABLES = Map.of(
            "REQUIREMENT", "requirement",
            "DEFECT", "defect",
            "TASK", "task",
            "TEST_CASE", "test_case",
            "RELEASE", "`release`",
            "DEPLOY_ORDER", "deploy_order",
            // r51：复盘单。迁移给了 project_id，所以它同时进 PROJECT_AWARE。
            "RETROSPECTIVE", "retrospective",
            // r52：两类发布单与 DEPLOY_ORDER 同一张表（biz_id = deploy_order.id），
            // 只是字段集按 order_type 区分。挂 deploy_order 才能复用「单据存在且本租户可见」这条守卫。
            "DEPLOY_USER_TEST", "deploy_order",
            "DEPLOY_PROD_RELEASE", "deploy_order");

    /**
     * 带 {@code project_id} 列的业务表。r49 只给 {@code requirement} 加了项目维度，
     * {@code defect/task/test_case/release/deploy_order} 都没有这一列——所以项目列必须
     * <b>按表选择</b>，不能拼成一条通用 SQL：`SELECT id, project_id FROM \`release\`` 会直接
     * {@code Unknown column 'project_id'} 抛 500（实测）。新增带项目维度的对象时改这一处即可。
     */
    private static final Set<String> PROJECT_AWARE = Set.of("REQUIREMENT", "RETROSPECTIVE");

    private final SysDb db;

    /** 项目可见性只对需求有意义；该端口按 {@code @Autowired(required=false)} 注入（单测直接 new）。 */
    @Autowired(required = false)
    private ProjectScope projectScope;

    public CustomFieldBizGuardImpl(SysDb db) {
        this.db = db;
    }

    @Override
    public void requireVisible(String bizType, Long bizId) {
        if (bizId == null || bizId <= 0) {
            throw CustomFieldErrors.bizObjectNotFound(bizType, bizId);
        }
        String table = TABLES.get(bizType);
        if (table == null) {
            // 白名单外的类型到不了这里（调用方已过 requireBizType），防御性 404 而不是静默放行。
            throw CustomFieldErrors.invalidBizType(bizType);
        }
        long tenantId = TenantContext.require().tenantId();
        boolean projectAware = PROJECT_AWARE.contains(bizType);
        Optional<Object[]> row = db.row("SELECT id"
                        + (projectAware ? ", project_id" : "")
                        + " FROM " + table + " WHERE tenant_id = ? AND id = ?",
                tenantId, bizId);
        if (row.isEmpty()) {
            throw CustomFieldErrors.bizObjectNotFound(bizType, bizId);
        }
        if (projectAware && projectScope != null) {
            // 与需求详情同口径：不在项目范围内 → 404（与「不存在」不可区分）。
            projectScope.requireRowVisible(SysDb.asNullableLong(row.get()[1]));
        }
    }

    @Override
    public Long projectOf(String bizType, Long bizId) {
        String table = TABLES.get(bizType);
        if (table == null || bizId == null || bizId <= 0) {
            return null;
        }
        if (!PROJECT_AWARE.contains(bizType)) {
            // 没有项目维度的对象：生效集固定只有租户级字段（契约 §5 R6 的退化情形）。
            return null;
        }
        long tenantId = TenantContext.require().tenantId();
        return db.row("SELECT project_id FROM " + table + " WHERE tenant_id = ? AND id = ?",
                        tenantId, bizId)
                .map(row -> SysDb.asNullableLong(row[0]))
                .orElse(null);
    }
}

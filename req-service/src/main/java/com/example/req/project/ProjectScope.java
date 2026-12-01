package com.example.req.project;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.platform.common.error.ApiException;
import com.example.platform.common.security.PermissionService;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.ScopeTier;
import com.example.req.sys.SysDb;
import org.springframework.stereotype.Component;

/**
 * 「当前请求站在哪个项目里看数据」——项目级隔离的唯一判定点（r49 契约 §5）。
 *
 * <p>三层语义，按顺序：</p>
 * <ol>
 *   <li><b>管理者不受项目限制</b>：TENANT 数据档，或持有功能码 {@code project:manage}
 *       （{@code PLATFORM_ADMIN} / {@code PMO}）。这是契约 R3「admin/PMO 不受限」的实现。</li>
 *   <li><b>{@code X-Project-Id} 请求头</b>：调用者必须是在册成员（否则 403
 *       {@code PROJECT_FORBIDDEN}），且该头把本请求的可见集收窄到<b>这一个</b>项目——
 *       显式选择优先于「我参与的集合」，管理者带该头时同样收窄（他选了项目，就该看到项目）。</li>
 *   <li><b>不带该头</b>：非管理者只看得见「我参与的、状态 ACTIVE 的项目」；集合为空 ⇒ 只看得见
 *       没有项目归属的历史需求（{@code project_id IS NULL}），而不是全量。</li>
 * </ol>
 *
 * <p><b>为什么这条过滤必须是 SQL 而不是内存筛</b>：需求列表已经是「先 count 再分页」的两条 SQL，
 * 内存过滤会让同一个 total 与 page 互相矛盾（total 是全量、items 是子集）。本类只产出
 * {@link Filter}（「是否受限 + 允许的 project_id 集合」），真正的 {@code AND r.project_id IN (...)}
 * 由 {@code RequirementPoolQuery.where()} 拼进 SQL，<b>叠加</b>在 scope 标记（数据档） 的
 * domain/vendor/org 条件之上（契约 R7：两条过滤是 AND，谁也不替换谁）。</p>
 *
 * <p><b>为什么历史行（{@code project_id IS NULL}）对非管理者仍可见</b>：V25 之前的需求没有项目
 * 归属，升级后把存量需求一夜之间对所有非管理者隐藏，等于用一次迁移制造一次数据丢失事故。契约
 * 只要求「非成员看不见<b>别人项目</b>的需求」——没有项目归属就不属于任何人的项目。</p>
 *
 * <p><b>为什么成员判定用 {@code user_id} 而不是角色</b>：项目名册（{@code project_member}）是
 * 「谁在这个项目里」的唯一事实，平台角色只决定「能做什么」。名字册同时被 PDR 评审人来源使用，
 * 两处共用一张表才不会出现「评审人列表里有他、项目列表里没他」。</p>
 */
@Component
public class ProjectScope {

    /** 当前项目请求头（契约 §4）。小写比较由 Servlet 容器负责，这里只按名字取。 */
    public static final String HEADER = "X-Project-Id";

    /** 不受项目限制的功能码（契约 §6）。 */
    public static final String MANAGE_FUNCTION = "project:manage";

    private static final ThreadLocal<State> STATE = new ThreadLocal<>();

    private final SysDb db;
    private final PermissionService permissions;

    public ProjectScope(SysDb db, PermissionService permissions) {
        this.db = db;
        this.permissions = permissions;
    }

    // ------------------------------------------------------------------ 请求生命周期

    /**
     * 请求进入时解析 {@code X-Project-Id}：格式非法 400，不是成员 403。
     *
     * <p>由 {@link ProjectHeaderInterceptor} 调用；{@link #end()} 必须在 finally 里配对调用，
     * 否则线程被复用时会带着上一个请求的项目跑（Tomcat 的线程池是长期存活的）。</p>
     */
    public void begin(String rawHeader) {
        State state = new State();
        if (rawHeader != null && !rawHeader.isBlank()) {
            long projectId;
            try {
                projectId = Long.parseLong(rawHeader.trim());
            } catch (NumberFormatException ex) {
                throw new ApiException(400, "INVALID_PROJECT_HEADER",
                        "X-Project-Id 必须是正整数", Map.of("header", HEADER));
            }
            if (projectId <= 0) {
                throw new ApiException(400, "INVALID_PROJECT_HEADER",
                        "X-Project-Id 必须是正整数", Map.of("header", HEADER));
            }
            if (!canSee(projectId)) {
                throw forbidden(projectId);
            }
            state.headerProjectId = projectId;
        }
        STATE.set(state);
    }

    /** 请求结束（含异常路径）。 */
    public void end() {
        STATE.remove();
    }

    // ------------------------------------------------------------------ 判定

    /** 管理者：TENANT 档或持有 {@code project:manage}（契约 R3）。 */
    public boolean manager() {
        State state = STATE.get();
        if (state != null && state.manager != null) {
            return state.manager;
        }
        boolean manager = computeManager();
        if (state != null) {
            state.manager = manager;
        }
        return manager;
    }

    private boolean computeManager() {
        DataScope scope = TenantContext.require();
        if (scope.tier() == ScopeTier.TENANT) {
            return true;
        }
        try {
            return permissions.canFunction(MANAGE_FUNCTION);
        } catch (RuntimeException ex) {
            // 授权查询不可用时按「不是管理者」处理：项目过滤因此收紧而不是放开（fail-closed）。
            return false;
        }
    }

    /** 请求头选中的项目（没有则 null）。 */
    public Long headerProjectId() {
        State state = STATE.get();
        return state == null ? null : state.headerProjectId;
    }

    /** 我是该项目在册成员吗（含管理者：管理者不需要名册也能看）。 */
    public boolean canSee(Long projectId) {
        if (projectId == null) {
            return true;
        }
        if (manager()) {
            return true;
        }
        return member(projectId);
    }

    /** 在册成员（{@code active = 1}），不看角色。 */
    public boolean member(long projectId) {
        long tenantId = TenantContext.require().tenantId();
        return db.count("SELECT COUNT(*) FROM project_member"
                + " WHERE tenant_id = ? AND project_id = ? AND user_id = ? AND active = 1",
                tenantId, projectId, currentUserId()) > 0;
    }

    /**
     * 我参与的活跃项目集合；管理者返回空（调用方据 {@link Filter#restricted()} 判断，不要用它
     * 当「什么都看不见」）。
     */
    public List<Long> visibleProjectIds() {
        long tenantId = TenantContext.require().tenantId();
        List<Long> ids = new ArrayList<>();
        for (Object value : db.scalars("SELECT p.id FROM project p"
                + " JOIN project_member m ON m.project_id = p.id AND m.tenant_id = p.tenant_id"
                + " WHERE p.tenant_id = ? AND p.status = 'ACTIVE' AND m.user_id = ?"
                + " AND m.active = 1 ORDER BY p.id", tenantId, currentUserId())) {
            ids.add(SysDb.asLong(value));
        }
        return ids;
    }

    /** 本请求的需求可见集：{@code restricted=false} 表示不加项目条件。 */
    public Filter filter() {
        Long header = headerProjectId();
        if (header != null) {
            return new Filter(true, List.of(header));
        }
        if (manager()) {
            return new Filter(false, List.of());
        }
        return new Filter(true, visibleProjectIds());
    }

    /**
     * 把 {@link Filter} 翻译成 SQL 条件与参数（别名固定 {@code r}，与需求池的 FROM 一致）。
     *
     * <p>条件写成 {@code (:__projRestricted = FALSE OR r.project_id IN (:__projIds))}：管理者
     * 走前半句（条件恒真），非管理者走后半句。空集合<b>不能</b>直接展开——参数替换是文本级的，
     * 空列表会渲染成 {@code IN ()}，MySQL 报语法错（实测 500）。{@link #bind} 因此用 0 占位
     * （自增主键从 1 开始，0 永不命中），语义仍是「一条都不可见」。</p>
     *
     * <p>历史行（{@code project_id IS NULL}）单独放行：见类注释「为什么历史行仍可见」。</p>
     */
    public String predicate(String alias) {
        return "(:" + ProjectQueryParams.RESTRICTED + " = FALSE"
                + " OR " + alias + ".project_id IS NULL"
                + " OR " + alias + ".project_id IN (:" + ProjectQueryParams.IDS + "))";
    }

    /** 往查询参数里装项目过滤（与 {@link #predicate(String)} 成对使用）。 */
    public void bind(Filter filter, Map<String, Object> params) {
        params.put(ProjectQueryParams.RESTRICTED, filter.restricted());
        // 空集合用 0 占位：`IN ()` 是语法错误（不是「无行」）。见 predicate() 的注释。
        params.put(ProjectQueryParams.IDS,
                filter.projectIds().isEmpty() ? List.of(0L) : filter.projectIds());
    }

    /** 单行判定，与 SQL 同口径（详情/更新走这里，列表走 {@link #predicate(String)}）。 */
    public static boolean rowVisible(boolean manager, Collection<Long> mine, Long rowProjectId) {
        if (manager || rowProjectId == null) {
            return true;
        }
        return mine != null && mine.contains(rowProjectId);
    }

    /** 详情 404：非成员读别人项目的需求必须与「不存在」不可区分（契约 R2）。 */
    public void requireRowVisible(Long rowProjectId) {
        if (rowProjectId == null || manager()) {
            return;
        }
        if (!visibleProjectIds().contains(rowProjectId)) {
            throw new ApiException(404, "NOT_FOUND", "需求不存在或不在你的数据范围内",
                    Map.of("projectId", rowProjectId));
        }
    }

    /** 在册成员校验（新增/更新需求时把需求挂到某个项目）。 */
    public void requireMember(long projectId) {
        if (!canSee(projectId)) {
            throw forbidden(projectId);
        }
    }

    private static ApiException forbidden(long projectId) {
        return new ApiException(403, "PROJECT_FORBIDDEN", "你不是该项目的成员，无权访问项目数据",
                Map.of("projectId", projectId));
    }

    private static long currentUserId() {
        TenantContext.Principal principal = TenantContext.principal();
        if (principal != null && principal.userId() > 0) {
            return principal.userId();
        }
        return TenantContext.require().userId();
    }

    /** 本请求的项目可见集。{@code restricted=false} 时 {@code projectIds} 为空且无意义。 */
    public record Filter(boolean restricted, List<Long> projectIds) {

        public Filter {
            projectIds = projectIds == null ? List.of() : List.copyOf(projectIds);
        }

        public static Filter unrestricted() {
            return new Filter(false, List.of());
        }

        /** 单测与日志用的稳定描述。 */
        public Map<String, Object> describe() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("restricted", restricted);
            map.put("projectIds", projectIds);
            return map;
        }
    }

    /** 项目过滤在 SQL 命名参数里的两个名字；需求池与需求导出共用，避免各写一份字符串。 */
    public static final class ProjectQueryParams {

        public static final String RESTRICTED = "__projRestricted";
        public static final String IDS = "__projIds";

        private ProjectQueryParams() {
        }
    }

    /** 请求级缓存（线程局部）。 */
    private static final class State {

        private Long headerProjectId;
        private Boolean manager;
    }
}

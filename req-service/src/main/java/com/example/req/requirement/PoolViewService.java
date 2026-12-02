package com.example.req.requirement;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.req.sys.SysDb;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 保存视图的读写与隔离规则（DESIGN-POOL-QUERY §3.2 / §4 / §5 R2–R4）。
 *
 * <p><b>三层规则，刻意不混在一起：</b></p>
 * <ol>
 *   <li><b>动作级权限</b>（谁能调这些接口）由路由表
 *       {@code PermissionRouteTable} 的 {@code req.action.pool_view_manage} 判定——本类不重复实现，
 *       否则同一件事在两个地方各有一套判定，改一处漏一处。</li>
 *   <li><b>可见性隔离</b>（能看见哪一行）在这里：他人 PRIVATE 一律 <b>404</b>，与「不存在」同形。
 *       用 403 会把「存在一个叫某名字的视图」这件事泄漏给非属主，而视图名字本身就可能带业务信息
 *       （「Q4 高风险需求」）。跨租户同理 404，且租户条件直接写在查询里而不是事后过滤。</li>
 *   <li><b>业务不变量</b>（默认唯一、SHARED 只能管理员建）也在这里，因为它们是「同一事务内的写规则」，
 *       路由表看不见行状态。</li>
 * </ol>
 *
 * <p><b>默认唯一为什么在服务层</b>：契约 §3.2 把它定义成事务不变量（R4）。迁移里加部分唯一索引
 * 需要生成列，而演示重置是「先删后插」，多一列就多一处形态要同步；服务层用「锁住属主的旧默认行 →
 * 清掉 → 写新的」实现同一保证，且在「清除默认」这种正常操作下不会报错。</p>
 */
@Service
public class PoolViewService {

    public static final String SCOPE_PRIVATE = "PRIVATE";
    public static final String SCOPE_SHARED = "SHARED";
    /** 列表筛选值：{@code scope=ALL} 或省略。 */
    public static final String SCOPE_ALL = "ALL";

    /** 与 {@code ActionRegistry} 里的动作码一致（路由表 / 审计 detail 共用一处常量）。 */
    public static final String ACTION_MANAGE = "req.action.pool_view_manage";

    /** 审计动作名（§5 R6）。 */
    static final String AUDIT_CREATE = "POOL_VIEW_CREATE";
    static final String AUDIT_UPDATE = "POOL_VIEW_UPDATE";
    static final String AUDIT_DELETE = "POOL_VIEW_DELETE";
    static final String AUDIT_DEFAULT = "POOL_VIEW_DEFAULT";

    /** 审计 biz_type：与需求本身区分开，便于按业务对象筛审计流水。 */
    static final String BIZ_TYPE = "pool_view";

    /** 可建/改/删共享视图的角色（§3.2）。公司管理员天然包含在内。 */
    static final Set<String> SHARED_ROLES = Set.of("PLATFORM_ADMIN", "PMO");
    static final String ADMIN_ROLE = "PLATFORM_ADMIN";

    private final PoolViewRepository repository;
    private final AuditService auditService;
    /** 属主显示名（列表里要显示「产品经理-张」而不是 id）；测试里可为 null。 */
    private final SysDb db;

    public PoolViewService(PoolViewRepository repository, AuditService auditService, SysDb db) {
        this.repository = repository;
        this.auditService = auditService;
        this.db = db;
    }

    // ------------------------------------------------------------------ 读

    /**
     * 视图列表。
     *
     * @param scopeParam {@code PRIVATE} 只看自己的、{@code SHARED} 看本租户共享、{@code ALL}/空 看两者
     */
    public PoolViewViews.ListResponse list(String scopeParam) {
        Ctx ctx = ctx();
        String scope = normalizeScopeFilter(scopeParam);
        List<PoolViewEntity> rows;
        if (SCOPE_PRIVATE.equals(scope)) {
            rows = repository.findByTenantIdAndOwnerIdOrderByIdAsc(ctx.tenantId(), ctx.userId());
        } else if (SCOPE_SHARED.equals(scope)) {
            rows = repository.findByTenantIdAndScopeOrderByIdAsc(ctx.tenantId(), SCOPE_SHARED);
        } else {
            // 一次查询取本租户全部，再按「我的 或 SHARED」过滤：比两条查询再合并少一次往返，
            // 也不会因为两次查询之间有人新建视图而出现重复/漏项。
            rows = repository.findByTenantIdOrderByIdAsc(ctx.tenantId());
        }
        Map<Long, String> ownerNames = ownerNames(rows.stream().map(PoolViewEntity::getOwnerId).toList(),
                ctx);
        List<PoolViewViews.View> items = new ArrayList<>(rows.size());
        for (PoolViewEntity row : rows) {
            if (SCOPE_ALL.equals(scope) || scope == null) {
                if (!row.isPrivate() || ctx.userId() == row.getOwnerId()) {
                    items.add(view(row, ctx, ownerNames));
                }
            } else {
                items.add(view(row, ctx, ownerNames));
            }
        }
        return new PoolViewViews.ListResponse(items, items.size());
    }

    /** 详情：他人 PRIVATE / 跨租户一律 404（R2）。 */
    public PoolViewViews.View detail(long id) {
        Ctx ctx = ctx();
        PoolViewEntity row = requireVisible(id, ctx);
        return view(row, ctx, ownerNames(List.of(row.getOwnerId()), ctx));
    }

    /**
     * 把视图解析成「列表页可用的筛选参数 + 排序」。
     *
     * <p><b>只读</b>（§3.2）：不写库、不写审计、不改 updated_at。视图是用户自己保存的查询条件，
     * 每次打开列表都刷新一次 updated_at 会让「按最近更新排序」变得毫无意义。</p>
     */
    public Resolution resolve(long viewId) {
        Ctx ctx = ctx();
        PoolViewEntity row = requireVisible(viewId, ctx);
        Map<String, Object> definition = PoolViewViews.parse(row.getDefinition());
        PoolViewViews.Sort sort = PoolViewViews.sortOf(definition);
        return new Resolution(row.getId(), row.getName(), PoolViewViews.toParams(definition),
                sort.by(), sort.desc(), PoolViewViews.columnsOf(definition));
    }

    /**
     * 视图解析结果。
     *
     * @param params  摊平后的筛选参数（与手写查询串同一套名字，§4.1）
     * @param sortBy  排序字段（白名单内）
     * @param sortDesc 是否倒序
     * @param columns 列白名单（空 = 全部默认列）
     */
    public record Resolution(long id, String name, Map<String, String> params, String sortBy,
                             boolean sortDesc, List<String> columns) {
    }

    // ------------------------------------------------------------------ 写

    /** 新建：重名 409、SHARED 需管理员、默认唯一（R3/R4）。 */
    @Transactional
    public PoolViewViews.View create(PoolViewViews.CreateRequest request) {
        Ctx ctx = ctx();
        String name = requireName(request == null ? null : request.name());
        String scope = normalizeScope(request == null ? null : request.scope());
        boolean isDefault = request != null && Boolean.TRUE.equals(request.isDefault());
        if (SCOPE_SHARED.equals(scope)) {
            requireSharedRole(ctx);
            if (isDefault) {
                throw invalid("isDefault", "共享视图不能设为默认（默认视图是个人偏好）");
            }
        }
        requireNameFree(ctx, name, null);
        String definition = PoolViewViews.canonicalJson(request == null ? null : request.definition());

        if (isDefault) {
            clearDefaults(ctx, null);
        }
        PoolViewEntity entity = new PoolViewEntity(ctx.tenantId(), ctx.userId(), name, scope,
                definition, isDefault);
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        try {
            repository.saveAndFlush(entity);
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            // 并发下唯一键兜底：两个请求同时通过 requireNameFree 时，数据库是最后一道闸。
            throw duplicateName(name);
        }
        audit(ctx, AUDIT_CREATE, entity, Map.of("isDefault", isDefault, "definition", definition));
        return view(entity, ctx, ownerNames(List.of(entity.getOwnerId()), ctx));
    }

    /**
     * 更新：改名/改定义/切作用域/设或取消默认。未提供的字段保持不变。
     *
     * <p>审计：请求里带 {@code isDefault} 记一条 {@code POOL_VIEW_DEFAULT}；其余任何改动记一条
     * {@code POOL_VIEW_UPDATE}。两类分开是为了让「谁把哪个视图设成了默认」能被单独查出来，
     * 同时保证一次「只设默认」的调用只产生一行审计（§8 S7 按类计数）。</p>
     */
    @Transactional
    public PoolViewViews.View update(long id, PoolViewViews.UpdateRequest request) {
        Ctx ctx = ctx();
        PoolViewEntity row = requireVisible(id, ctx);
        boolean owner = ctx.userId() == row.getOwnerId();
        if (SCOPE_SHARED.equals(row.getScope())) {
            if (!owner) {
                requireSharedRole(ctx, NOT_VIEW_OWNER);
            }
        } else if (!owner) {
            // 到达这里说明 requireVisible 放过了他人 PRIVATE（不应发生）；保守拒绝。
            throw notOwner();
        }

        boolean changed = false;
        if (request != null && request.name() != null) {
            String name = requireName(request.name());
            if (!name.equals(row.getName())) {
                requireNameFree(ctx, name, row.getId());
                row.setName(name);
                changed = true;
            }
        }
        String targetScope = row.getScope();
        if (request != null && request.scope() != null) {
            targetScope = normalizeScope(request.scope());
            if (!targetScope.equals(row.getScope())) {
                if (SCOPE_SHARED.equals(targetScope)) {
                    requireSharedRole(ctx);
                }
                row.setScope(targetScope);
                changed = true;
            }
        }
        if (request != null && request.definition() != null) {
            String definition = PoolViewViews.canonicalJson(request.definition());
            if (!definition.equals(row.getDefinition())) {
                row.setDefinition(definition);
                changed = true;
            }
        }
        boolean defaultTouched = request != null && request.isDefault() != null;
        if (defaultTouched) {
            boolean target = Boolean.TRUE.equals(request.isDefault());
            if (target && SCOPE_SHARED.equals(targetScope)) {
                throw invalid("isDefault", "共享视图不能设为默认（默认视图是个人偏好）");
            }
            if (target != Boolean.TRUE.equals(row.getIsDefault())) {
                if (target) {
                    clearDefaults(ctx, row.getId());
                }
                row.setIsDefault(target);
                changed = true;
            }
        }
        if (!changed) {
            return view(row, ctx, ownerNames(List.of(row.getOwnerId()), ctx));
        }
        row.setUpdatedAt(LocalDateTime.now());
        repository.saveAndFlush(row);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", row.getName());
        detail.put("scope", row.getScope());
        detail.put("isDefault", Boolean.TRUE.equals(row.getIsDefault()));
        if (defaultTouched) {
            audit(ctx, AUDIT_DEFAULT, row, detail);
        }
        if (changed && !defaultTouched) {
            audit(ctx, AUDIT_UPDATE, row, detail);
        }
        return view(row, ctx, ownerNames(List.of(row.getOwnerId()), ctx));
    }

    /**
     * 删除：属主可删自己的；SHARED 还允许管理员/PMO 删他人的。其他情况 403 {@code NOT_VIEW_OWNER}。
     */
    @Transactional
    public void delete(long id) {
        Ctx ctx = ctx();
        PoolViewEntity row = requireVisible(id, ctx);
        boolean owner = ctx.userId() == row.getOwnerId();
        if (!owner) {
            if (!SCOPE_SHARED.equals(row.getScope())) {
                throw notFound(id);
            }
            requireSharedRole(ctx, NOT_VIEW_OWNER);
        }
        Map<String, Object> detail = Map.of("name", row.getName(), "scope", row.getScope());
        repository.delete(row);
        audit(ctx, AUDIT_DELETE, row, detail);
    }

    // ------------------------------------------------------------------ 内部

    /** 请求身份：租户 + 用户 + 角色。没有登录用户时拒绝（视图是个人数据）。 */
    private record Ctx(long tenantId, long userId, Set<String> roles, String name) {
    }

    private Ctx ctx() {
        DataScope scope = TenantContext.require();
        TenantContext.Principal principal = TenantContext.principal();
        long userId = principal != null && principal.userId() > 0 ? principal.userId() : scope.userId();
        if (userId <= 0) {
            throw new ApiException(403, "FORBIDDEN", "保存视图需要登录用户上下文", Map.of());
        }
        Set<String> roles = principal == null ? Set.of() : principal.roleSet();
        String name = principal == null ? null : principal.name();
        return new Ctx(scope.tenantId(), userId, roles, name);
    }

    /** 租户内按 id 取；他人 PRIVATE 视作不存在（R2）。 */
    private PoolViewEntity requireVisible(long id, Ctx ctx) {
        PoolViewEntity row = repository.findByTenantIdAndId(ctx.tenantId(), id)
                .orElseThrow(() -> notFound(id));
        if (row.isPrivate() && ctx.userId() != row.getOwnerId()) {
            throw notFound(id);
        }
        return row;
    }

    private void clearDefaults(Ctx ctx, Long exceptId) {
        for (PoolViewEntity current : repository.lockDefaults(ctx.tenantId(), ctx.userId())) {
            if (exceptId != null && exceptId.equals(current.getId())) {
                continue;
            }
            // 用保存而不是派生 update 语句：实体上有 @Version，走 ORM 才能让并发修改在此处暴露。
            current.setIsDefault(false);
            current.setUpdatedAt(LocalDateTime.now());
            repository.save(current);
        }
    }

    private void requireNameFree(Ctx ctx, String name, Long selfId) {
        repository.findByTenantIdAndOwnerIdAndName(ctx.tenantId(), ctx.userId(), name)
                .filter(existing -> !existing.getId().equals(selfId))
                .ifPresent(existing -> {
                    throw duplicateName(name);
                });
    }

    private void requireSharedRole(Ctx ctx) {
        requireSharedRole(ctx, "SHARED_VIEW_REQUIRES_ADMIN");
    }

    /**
     * SHARED 视图的写权限。
     *
     * @param code 403 的码：建/改/切作用域用 {@code SHARED_VIEW_REQUIRES_ADMIN}（R3 的第二种），
     *             改/删他人共享视图用 {@code NOT_VIEW_OWNER}（R3 的第一种）
     */
    private void requireSharedRole(Ctx ctx, String code) {
        for (String role : SHARED_ROLES) {
            if (ctx.roles().contains(role)) {
                return;
            }
        }
        if (NOT_VIEW_OWNER.equals(code)) {
            throw new ApiException(403, NOT_VIEW_OWNER,
                    "只有视图属主或平台管理员/PMO 可以修改共享视图",
                    Map.of("required", List.copyOf(SHARED_ROLES)));
        }
        throw new ApiException(403, "SHARED_VIEW_REQUIRES_ADMIN",
                "共享视图只能由平台管理员或 PMO 创建", Map.of("required", List.copyOf(SHARED_ROLES)));
    }

    private static final String NOT_VIEW_OWNER = "NOT_VIEW_OWNER";

    private PoolViewViews.View view(PoolViewEntity row, Ctx ctx, Map<Long, String> ownerNames) {
        Map<String, Object> definition = PoolViewViews.parse(row.getDefinition());
        return new PoolViewViews.View(
                row.getId(),
                row.getName(),
                row.getScope(),
                Boolean.TRUE.equals(row.getIsDefault()),
                definition,
                PoolViewViews.columnsOf(definition),
                row.getOwnerId(),
                ownerName(row.getOwnerId(), ctx, ownerNames),
                ctx.userId() == row.getOwnerId(),
                row.getCreatedAt() == null ? null : row.getCreatedAt().toString(),
                row.getUpdatedAt() == null ? null : row.getUpdatedAt().toString());
    }

    private String ownerName(long ownerId, Ctx ctx, Map<Long, String> ownerNames) {
        String resolved = ownerNames.get(ownerId);
        if (resolved != null && !resolved.isBlank()) {
            return resolved;
        }
        if (ownerId == ctx.userId() && ctx.name() != null && !ctx.name().isBlank()) {
            return ctx.name();
        }
        return "用户#" + ownerId;
    }

    /**
     * 属主显示名：一次 {@code IN} 查询取全部（R7 不允许 N+1）。
     * 取不到（账号被删/跨租户/测试里没有 db）时退回 {@code 用户#id}，而不是让列表 500。
     */
    private Map<Long, String> ownerNames(Collection<Long> ownerIds, Ctx ctx) {
        Set<Long> ids = new LinkedHashSet<>(ownerIds);
        ids.removeIf(java.util.Objects::isNull);
        if (ids.isEmpty() || db == null) {
            return Map.of();
        }
        StringBuilder sql = new StringBuilder("SELECT id, name FROM sys_user WHERE tenant_id = ? AND id IN (");
        for (int i = 0; i < ids.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(')');
        Object[] params = new Object[ids.size() + 1];
        params[0] = ctx.tenantId();
        int index = 1;
        for (Long id : ids) {
            params[index++] = id;
        }
        Map<Long, String> names = new LinkedHashMap<>();
        for (Object[] row : db.rows(sql.toString(), params)) {
            names.put(SysDb.asLong(row[0]), row[1] == null ? null : String.valueOf(row[1]));
        }
        return names;
    }

    private void audit(Ctx ctx, String action, PoolViewEntity row, Map<String, Object> extra) {
        Map<String, Object> detail = new LinkedHashMap<>(extra);
        detail.put("viewId", row.getId());
        detail.put("name", row.getName());
        detail.put("scope", row.getScope());
        auditService.record(action, BIZ_TYPE, row.getId(), detail);
    }

    private static String requireName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty()) {
            throw invalid("name", "视图名不能为空");
        }
        if (name.length() > 64) {
            throw invalid("name", "视图名最长 64 个字符");
        }
        return name;
    }

    /** {@code scope} 缺省 PRIVATE。 */
    private static String normalizeScope(String raw) {
        if (raw == null || raw.isBlank()) {
            return SCOPE_PRIVATE;
        }
        String scope = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!SCOPE_PRIVATE.equals(scope) && !SCOPE_SHARED.equals(scope)) {
            throw invalid("scope", "scope 只能是 PRIVATE 或 SHARED");
        }
        return scope;
    }

    private static String normalizeScopeFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return SCOPE_ALL;
        }
        String scope = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!SCOPE_PRIVATE.equals(scope) && !SCOPE_SHARED.equals(scope) && !SCOPE_ALL.equals(scope)) {
            throw invalid("scope", "scope 只能是 PRIVATE、SHARED 或 ALL");
        }
        return scope;
    }

    private static ApiException notFound(long id) {
        return new ApiException(404, "NOT_FOUND", "视图不存在：" + id, Map.of("id", id));
    }

    private static ApiException notOwner() {
        return new ApiException(403, NOT_VIEW_OWNER, "只有视图属主可以修改该视图", Map.of());
    }

    private static ApiException duplicateName(String name) {
        return new ApiException(409, "POOL_VIEW_NAME_TAKEN", "已存在同名视图：" + name,
                Map.of("field", "name", "name", name));
    }

    private static ApiException invalid(String field, String message) {
        return new ApiException(400, "VALIDATION_FAILED", message, Map.of("field", field));
    }
}

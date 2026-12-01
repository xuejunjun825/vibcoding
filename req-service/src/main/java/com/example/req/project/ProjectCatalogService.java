package com.example.req.project;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.req.sys.SysDb;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目主数据：项目组 / 产品 / 模块 / 项目×产品（r49 契约 §4）。
 *
 * <p>四张表都是「字典 + 关系」，没有状态机、没有乐观锁，所以和 {@link ProjectService} 一样走
 * {@link SysDb} 手写 SQL，不引入 JPA 实体（理由见 {@code ProjectService} 类注释：
 * {@code ddl-auto=validate} 会逐列比对类型码，实体只做 CRUD 的代价大于收益）。</p>
 *
 * <p><b>三条不变式</b>（契约 §3/§5，服务层每条写入路径都校验）：</p>
 * <ol>
 *   <li>模块必须挂产品：{@code createModule} 的 {@code productId} 为空是 400
 *       {@code PRODUCT_REQUIRED}，产品不存在是 404 {@code PRODUCT_NOT_FOUND}。</li>
 *   <li>产品跨项目共享，但「需求挂产品」必须先由项目启用：{@link #requireProductInProject}
 *       是 R4（400 {@code PRODUCT_NOT_IN_PROJECT}，detail 带 projectId + productId）。</li>
 *   <li>模块的父产品必须等于需求的 productId：{@link #requireModuleMatchesProduct} 是 R5
 *       （400 {@code MODULE_MISMATCH}）。</li>
 * </ol>
 *
 * <p><b>为什么「项目启用产品」是全量替换而不是逐条增删</b>：页面上是一次多选提交，逐条 API 会让
 * 「取消勾选」变成前端要算出差集再逐条 DELETE；全量替换把幂等性交给主键 upsert——同一份请求
 * 发两次，行数与 active 都相同（契约 §4「idempotent full replace」）。停用用 {@code active = 0}
 * 而不是删行，是因为需求上的 {@code product_id} 还指着它（删行会让历史需求的产品解释不了）。</p>
 */
@Service
public class ProjectCatalogService {

    /** 项目组/产品/模块的状态取值（与 project 同口径）。 */
    public static final List<String> STATUSES = List.of("ACTIVE", "ARCHIVED");

    /** 短码规则与项目一致（V17 的 {@code uk_project_code} 同款）：大写字母/数字/短横线 2-32 位。 */
    private static final String CODE_PATTERN = "[A-Z0-9][A-Z0-9-]{1,31}";

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 200;

    private final SysDb db;
    private final AuditService audit;
    private final ProjectService projects;

    public ProjectCatalogService(SysDb db, AuditService audit, ProjectService projects) {
        this.db = db;
        this.audit = audit;
        this.projects = projects;
    }

    // ------------------------------------------------------------------ 项目组

    @Transactional(readOnly = true)
    public ProjectViews.Page<ProjectViews.GroupView> listGroups(String status, int page, int size) {
        long tenantId = TenantContext.require().tenantId();
        int pageNo = normalizePage(page);
        int pageSize = normalizeSize(size);
        String normalized = normalizeStatus(status);
        StringBuilder where = new StringBuilder(" WHERE g.tenant_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        if (normalized != null) {
            where.append(" AND g.status = ?");
            params.add(normalized);
        }
        long total = db.count("SELECT COUNT(*) FROM project_group g" + where, params.toArray());
        if (total == 0) {
            return new ProjectViews.Page<>(List.of(), 0, pageNo, pageSize);
        }
        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(pageSize);
        pageParams.add((long) (pageNo - 1) * pageSize);
        List<ProjectViews.GroupView> items = new ArrayList<>();
        for (Object[] row : db.rows("SELECT g.id, g.code, g.name, g.owner_user_id, g.status, g.note,"
                + " (SELECT COUNT(*) FROM project p WHERE p.tenant_id = g.tenant_id"
                + "   AND p.group_id = g.id AND p.status = 'ACTIVE') AS project_count,"
                + " g.created_at FROM project_group g" + where + " ORDER BY g.id LIMIT ? OFFSET ?",
                pageParams.toArray())) {
            items.add(toGroup(row));
        }
        return new ProjectViews.Page<>(items, total, pageNo, pageSize);
    }

    @Transactional
    public ProjectViews.GroupView createGroup(ProjectViews.CreateGroup request) {
        TenantContext.require();
        String code = requireCode(request == null ? null : request.code(), "PG");
        String name = requireName(request.name(), "name");
        String status = normalizeStatusOrDefault(request.status());
        String note = normalizeNote(request.note());
        long id;
        try {
            id = db.insert("INSERT INTO project_group (tenant_id, code, name, owner_user_id, status,"
                            + " note, created_by, updated_by) VALUES (?,?,?,?,?,?,?,?)",
                    TenantContext.require().tenantId(), code, name, request.ownerUserId(), status,
                    note, currentUserId(), currentUserId());
        } catch (DataIntegrityViolationException | ConstraintViolationException ex) {
            throw new ApiException(409, "DUPLICATE_CODE", "项目组短码已被占用", Map.of("code", code));
        }
        audit.record("PROJECT_GROUP_CREATE", "project_group", id,
                Map.of("code", code, "name", name));
        return group(id);
    }

    @Transactional
    public ProjectViews.GroupView updateGroup(long id, ProjectViews.UpdateGroup request) {
        ProjectViews.GroupView current = group(id);
        String name = isBlank(request == null ? null : request.name())
                ? current.name() : request.name().trim();
        Long owner = request == null || request.ownerUserId() == null
                ? current.ownerUserId() : request.ownerUserId();
        String status = request == null || isBlank(request.status())
                ? current.status() : normalizeStatusOrDefault(request.status());
        String note = request == null || request.note() == null ? current.note()
                : normalizeNote(request.note());
        db.update("UPDATE project_group SET name = ?, owner_user_id = ?, status = ?, note = ?,"
                + " updated_by = ? WHERE id = ? AND tenant_id = ?",
                name, owner, status, note, currentUserId(), id, TenantContext.require().tenantId());
        audit.record("PROJECT_GROUP_UPDATE", "project_group", id, Map.of("name", name));
        return group(id);
    }

    /** 单个项目组（不存在 404 GROUP_NOT_FOUND）。 */
    @Transactional(readOnly = true)
    public ProjectViews.GroupView group(long id) {
        Optional<Object[]> row = db.row("SELECT g.id, g.code, g.name, g.owner_user_id, g.status,"
                + " g.note, (SELECT COUNT(*) FROM project p WHERE p.tenant_id = g.tenant_id"
                + "   AND p.group_id = g.id AND p.status = 'ACTIVE') AS project_count, g.created_at"
                + " FROM project_group g WHERE g.id = ? AND g.tenant_id = ?",
                id, TenantContext.require().tenantId());
        if (row.isEmpty()) {
            throw new ApiException(404, "GROUP_NOT_FOUND", "项目组不存在", Map.of("groupId", id));
        }
        return toGroup(row.get());
    }

    // ------------------------------------------------------------------ 产品

    /**
     * 产品列表（跨项目共享）。{@code projectId} 非空时只回该项目<b>已启用</b>的产品
     * （契约 §4「?projectId= 只返回该项目已启用产品」）。
     */
    @Transactional(readOnly = true)
    public List<ProjectViews.ProductView> listProducts(Long projectId, String status) {
        long tenantId = TenantContext.require().tenantId();
        String normalized = normalizeStatus(status);
        StringBuilder sql = new StringBuilder("SELECT pr.id, pr.code, pr.name, pr.owner_user_id,"
                + " pr.status, pr.note, (SELECT COUNT(*) FROM module m WHERE m.tenant_id = pr.tenant_id"
                + "   AND m.product_id = pr.id AND m.status = 'ACTIVE') AS module_count, pr.created_at"
                + " FROM product pr WHERE pr.tenant_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        if (normalized != null) {
            sql.append(" AND pr.status = ?");
            params.add(normalized);
        }
        if (projectId != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM project_product pp WHERE pp.tenant_id = pr.tenant_id"
                    + " AND pp.project_id = ? AND pp.product_id = pr.id AND pp.active = 1)");
            params.add(projectId);
        }
        sql.append(" ORDER BY pr.id");
        List<ProjectViews.ProductView> result = new ArrayList<>();
        for (Object[] row : db.rows(sql.toString(), params.toArray())) {
            result.add(toProduct(row));
        }
        return result;
    }

    @Transactional
    public ProjectViews.ProductView createProduct(ProjectViews.CreateProduct request) {
        TenantContext.require();
        String code = requireCode(request == null ? null : request.code(), "PRD");
        String name = requireName(request.name(), "name");
        String status = normalizeStatusOrDefault(request.status());
        String note = normalizeNote(request.note());
        long id;
        try {
            id = db.insert("INSERT INTO product (tenant_id, code, name, owner_user_id, status, note,"
                            + " created_by, updated_by) VALUES (?,?,?,?,?,?,?,?)",
                    TenantContext.require().tenantId(), code, name, request.ownerUserId(), status,
                    note, currentUserId(), currentUserId());
        } catch (DataIntegrityViolationException | ConstraintViolationException ex) {
            throw new ApiException(409, "DUPLICATE_CODE", "产品短码已被占用", Map.of("code", code));
        }
        audit.record("PRODUCT_CREATE", "product", id, Map.of("code", code, "name", name));
        return product(id);
    }

    @Transactional
    public ProjectViews.ProductView updateProduct(long id, ProjectViews.UpdateProduct request) {
        ProjectViews.ProductView current = product(id);
        String name = isBlank(request == null ? null : request.name())
                ? current.name() : request.name().trim();
        Long owner = request == null || request.ownerUserId() == null
                ? current.ownerUserId() : request.ownerUserId();
        String status = request == null || isBlank(request.status())
                ? current.status() : normalizeStatusOrDefault(request.status());
        String note = request == null || request.note() == null ? current.note()
                : normalizeNote(request.note());
        db.update("UPDATE product SET name = ?, owner_user_id = ?, status = ?, note = ?,"
                + " updated_by = ? WHERE id = ? AND tenant_id = ?",
                name, owner, status, note, currentUserId(), id, TenantContext.require().tenantId());
        audit.record("PRODUCT_UPDATE", "product", id, Map.of("name", name));
        return product(id);
    }

    /** 单个产品（不存在 404 PRODUCT_NOT_FOUND）。 */
    @Transactional(readOnly = true)
    public ProjectViews.ProductView product(long id) {
        Optional<Object[]> row = db.row("SELECT pr.id, pr.code, pr.name, pr.owner_user_id, pr.status,"
                + " pr.note, (SELECT COUNT(*) FROM module m WHERE m.tenant_id = pr.tenant_id"
                + "   AND m.product_id = pr.id AND m.status = 'ACTIVE') AS module_count, pr.created_at"
                + " FROM product pr WHERE pr.id = ? AND pr.tenant_id = ?",
                id, TenantContext.require().tenantId());
        if (row.isEmpty()) {
            throw new ApiException(404, "PRODUCT_NOT_FOUND", "产品不存在", Map.of("productId", id));
        }
        return toProduct(row.get());
    }

    // ------------------------------------------------------------------ 模块

    /** 产品下的模块（按 sort_no，再按 id：同序号时保持创建顺序）。 */
    @Transactional(readOnly = true)
    public List<ProjectViews.ModuleView> listModules(long productId) {
        product(productId);
        List<ProjectViews.ModuleView> result = new ArrayList<>();
        for (Object[] row : db.rows("SELECT id, product_id, code, name, sort_no, status FROM module"
                + " WHERE tenant_id = ? AND product_id = ? ORDER BY sort_no, id",
                TenantContext.require().tenantId(), productId)) {
            result.add(toModule(row));
        }
        return result;
    }

    @Transactional
    public ProjectViews.ModuleView createModule(ProjectViews.CreateModule request) {
        TenantContext.require();
        if (request == null || request.productId() == null || request.productId() <= 0) {
            throw new ApiException(400, "PRODUCT_REQUIRED", "模块必须挂在一个产品下",
                    Map.of("field", "productId"));
        }
        product(request.productId());
        String code = requireCode(request.code(), "MOD");
        String name = requireName(request.name(), "name");
        int sortNo = request.sortNo() == null ? 0 : request.sortNo();
        String status = normalizeStatusOrDefault(request.status());
        long id;
        try {
            id = db.insert("INSERT INTO module (tenant_id, product_id, code, name, sort_no, status,"
                            + " created_by, updated_by) VALUES (?,?,?,?,?,?,?,?)",
                    TenantContext.require().tenantId(), request.productId(), code, name, sortNo,
                    status, currentUserId(), currentUserId());
        } catch (DataIntegrityViolationException | ConstraintViolationException ex) {
            throw new ApiException(409, "DUPLICATE_CODE",
                    "模块短码或同一产品下的模块名已被占用",
                    Map.of("code", code, "name", name, "productId", request.productId()));
        }
        audit.record("MODULE_CREATE", "module", id, Map.of("code", code, "name", name));
        return module(id);
    }

    @Transactional
    public ProjectViews.ModuleView updateModule(long id, ProjectViews.UpdateModule request) {
        ProjectViews.ModuleView current = module(id);
        String name = isBlank(request == null ? null : request.name())
                ? current.name() : request.name().trim();
        int sortNo = request == null || request.sortNo() == null
                ? current.sortNo() : request.sortNo();
        String status = request == null || isBlank(request.status())
                ? current.status() : normalizeStatusOrDefault(request.status());
        try {
            db.update("UPDATE module SET name = ?, sort_no = ?, status = ?, updated_by = ?"
                            + " WHERE id = ? AND tenant_id = ?",
                    name, sortNo, status, currentUserId(), id, TenantContext.require().tenantId());
        } catch (DataIntegrityViolationException | ConstraintViolationException ex) {
            throw new ApiException(409, "DUPLICATE_CODE", "同一产品下的模块名已被占用",
                    Map.of("name", name, "productId", current.productId()));
        }
        audit.record("MODULE_UPDATE", "module", id, Map.of("name", name));
        return module(id);
    }

    /** 单个模块（不存在 404 MODULE_NOT_FOUND）。 */
    @Transactional(readOnly = true)
    public ProjectViews.ModuleView module(long id) {
        Optional<Object[]> row = db.row("SELECT id, product_id, code, name, sort_no, status"
                + " FROM module WHERE id = ? AND tenant_id = ?", id, TenantContext.require().tenantId());
        if (row.isEmpty()) {
            throw new ApiException(404, "MODULE_NOT_FOUND", "模块不存在", Map.of("moduleId", id));
        }
        return toModule(row.get());
    }

    /** 模块的父产品 id（不存在 404 MODULE_NOT_FOUND）——R5 的判据。 */
    @Transactional(readOnly = true)
    public long productIdOfModule(long moduleId) {
        return module(moduleId).productId();
    }

    // ------------------------------------------------------------------ 项目 × 产品

    /** 项目已启用的产品 id（按产品 id 排序，前端直接当多选初始值）。 */
    @Transactional(readOnly = true)
    public List<Long> projectProducts(long projectId) {
        projects.get(projectId);
        List<Long> ids = new ArrayList<>();
        for (Object value : db.scalars("SELECT product_id FROM project_product"
                + " WHERE tenant_id = ? AND project_id = ? AND active = 1 ORDER BY product_id",
                TenantContext.require().tenantId(), projectId)) {
            ids.add(SysDb.asLong(value));
        }
        return ids;
    }

    /**
     * 全量替换项目启用的产品集（幂等：同一请求发两次，结果一致）。
     *
     * <p>先整表置 {@code active = 0} 再逐条 upsert：这样「取消勾选」不需要前端算差集，
     * 也不会因为两次并发提交把某一对关系删成两行（主键是 (project_id, product_id)）。</p>
     */
    @Transactional
    public List<Long> replaceProjectProducts(long projectId, ProjectViews.ProjectProductsRequest request) {
        projects.get(projectId);
        long tenantId = TenantContext.require().tenantId();
        Set<Long> productIds = new LinkedHashSet<>();
        if (request != null && request.productIds() != null) {
            for (Long productId : request.productIds()) {
                if (productId == null || productId <= 0) {
                    throw new ApiException(400, "VALIDATION_FAILED", "productIds 必须是正整数数组",
                            Map.of("field", "productIds"));
                }
                productIds.add(productId);
            }
        }
        for (Long productId : productIds) {
            product(productId);
        }
        db.update("UPDATE project_product SET active = 0 WHERE tenant_id = ? AND project_id = ?",
                tenantId, projectId);
        for (Long productId : productIds) {
            db.update("INSERT INTO project_product (tenant_id, project_id, product_id, active,"
                            + " created_by) VALUES (?,?,?,1,?)"
                            + " ON DUPLICATE KEY UPDATE active = 1, created_by = VALUES(created_by)",
                    tenantId, projectId, productId, currentUserId());
        }
        audit.record("PROJECT_PRODUCT_REPLACE", "project", projectId,
                Map.of("productIds", List.copyOf(productIds)));
        return projectProducts(projectId);
    }

    /** R4：产品必须已经由该项目启用（{@code project_product.active = 1}）。 */
    @Transactional(readOnly = true)
    public void requireProductInProject(Long projectId, Long productId) {
        if (projectId == null || productId == null) {
            return;
        }
        boolean enabled = db.count("SELECT COUNT(*) FROM project_product"
                + " WHERE tenant_id = ? AND project_id = ? AND product_id = ? AND active = 1",
                TenantContext.require().tenantId(), projectId, productId) > 0;
        if (!enabled) {
            throw new ApiException(400, "PRODUCT_NOT_IN_PROJECT", "该项目未启用这个产品",
                    Map.of("projectId", projectId, "productId", productId));
        }
    }

    /** R5：模块的父产品必须等于需求的 productId。 */
    @Transactional(readOnly = true)
    public void requireModuleMatchesProduct(Long moduleId, Long productId) {
        if (moduleId == null) {
            return;
        }
        long moduleProduct = productIdOfModule(moduleId);
        if (productId == null) {
            throw new ApiException(400, "MODULE_MISMATCH", "挂模块时必须同时指定产品",
                    Map.of("moduleId", moduleId, "moduleProductId", moduleProduct));
        }
        if (moduleProduct != productId) {
            throw new ApiException(400, "MODULE_MISMATCH", "模块不属于所选产品",
                    Map.of("moduleId", moduleId, "moduleProductId", moduleProduct,
                            "productId", productId));
        }
    }

    // ------------------------------------------------------------------ 我参与的项目

    /**
     * 项目切换器的数据源（契约 §4）：只回「我参与的活跃项目」，管理者回全部活跃项目。
     *
     * <p>管理者若不在名册里，{@code memberRole} 为 null——他是靠 {@code project:manage} 全见，
     * 不是靠名册。这条 SQL 是 {@code /projects/mine} 与需求池项目过滤的共同事实，
     * 两处口径必须一致，所以投影列只在这里写一次。</p>
     */
    @Transactional(readOnly = true)
    public List<ProjectViews.MyProjectView> mine(ProjectScope scope) {
        long tenantId = TenantContext.require().tenantId();
        boolean manager = scope.manager();
        StringBuilder sql = new StringBuilder("SELECT p.id, p.code, p.name, g.name, p.`line`, v.name,"
                + " m.role_in_project FROM project p"
                + " LEFT JOIN project_group g ON g.id = p.group_id AND g.tenant_id = p.tenant_id"
                + " LEFT JOIN sys_vendor v ON v.id = p.vendor_id AND v.tenant_id = p.tenant_id"
                + " LEFT JOIN project_member m ON m.project_id = p.id AND m.tenant_id = p.tenant_id"
                + "   AND m.user_id = ? AND m.active = 1"
                + " WHERE p.tenant_id = ? AND p.status = 'ACTIVE'");
        if (!manager) {
            sql.append(" AND m.user_id IS NOT NULL");
        }
        sql.append(" ORDER BY p.id");
        List<Object> params = new ArrayList<>();
        params.add(currentUserId());
        params.add(tenantId);
        List<ProjectViews.MyProjectView> result = new ArrayList<>();
        for (Object[] row : db.rows(sql.toString(), params.toArray())) {
            result.add(new ProjectViews.MyProjectView(
                    SysDb.asLong(row[0]),
                    SysDb.asString(row[1]),
                    SysDb.asString(row[2]),
                    SysDb.asString(row[3]),
                    SysDb.asString(row[4]),
                    SysDb.asString(row[5]),
                    SysDb.asString(row[6])));
        }
        return result;
    }

    // ------------------------------------------------------------------ 校验/工具

    /** 短码：必填、大写归一、格式校验；前缀只是提示（不强制，避免把 PRD- 产品挡在外面）。 */
    static String requireCode(String raw, String prefixHint) {
        if (isBlank(raw)) {
            throw new ApiException(400, "VALIDATION_FAILED", prefixHint + " 短码必填",
                    Map.of("field", "code"));
        }
        String code = raw.trim().toUpperCase(Locale.ROOT);
        if (!code.matches(CODE_PATTERN)) {
            throw new ApiException(400, "VALIDATION_FAILED",
                    "code 只能是大写字母/数字/短横线（2-32 位）",
                    Map.of("field", "code", "pattern", CODE_PATTERN));
        }
        return code;
    }

    static String requireName(String raw, String field) {
        if (isBlank(raw)) {
            throw new ApiException(400, "VALIDATION_FAILED", "name 必填", Map.of("field", field));
        }
        String name = raw.trim();
        if (name.length() > 120) {
            throw new ApiException(400, "VALIDATION_FAILED", "name 最长 120 字符",
                    Map.of("field", field, "max", 120));
        }
        return name;
    }

    static String normalizeStatus(String status) {
        if (isBlank(status)) {
            return null;
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(normalized)) {
            throw new ApiException(400, "INVALID_STATUS", "status 只能是 ACTIVE / ARCHIVED",
                    Map.of("allowed", STATUSES));
        }
        return normalized;
    }

    static String normalizeStatusOrDefault(String status) {
        String normalized = normalizeStatus(status);
        return normalized == null ? "ACTIVE" : normalized;
    }

    static String normalizeNote(String note) {
        if (note == null) {
            return null;
        }
        String trimmed = note.trim();
        if (trimmed.length() > 255) {
            throw new ApiException(400, "VALIDATION_FAILED", "note 最长 255 字符",
                    Map.of("field", "note", "max", 255));
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static int normalizePage(int page) {
        return Math.max(page, 1);
    }

    private static int normalizeSize(int size) {
        if (size <= 0) {
            return DEFAULT_PAGE_SIZE;
        }
        return Math.min(size, MAX_PAGE_SIZE);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static long currentUserId() {
        TenantContext.Principal principal = TenantContext.principal();
        if (principal != null && principal.userId() > 0) {
            return principal.userId();
        }
        return TenantContext.require().userId();
    }

    private static ProjectViews.GroupView toGroup(Object[] row) {
        return new ProjectViews.GroupView(
                SysDb.asLong(row[0]),
                SysDb.asString(row[1]),
                SysDb.asString(row[2]),
                SysDb.asNullableLong(row[3]),
                SysDb.asString(row[4]),
                SysDb.asString(row[5]),
                SysDb.asLong(row[6]),
                toTime(row[7]));
    }

    private static ProjectViews.ProductView toProduct(Object[] row) {
        return new ProjectViews.ProductView(
                SysDb.asLong(row[0]),
                SysDb.asString(row[1]),
                SysDb.asString(row[2]),
                SysDb.asNullableLong(row[3]),
                SysDb.asString(row[4]),
                SysDb.asString(row[5]),
                SysDb.asLong(row[6]),
                toTime(row[7]));
    }

    private static ProjectViews.ModuleView toModule(Object[] row) {
        return new ProjectViews.ModuleView(
                SysDb.asLong(row[0]),
                SysDb.asLong(row[1]),
                SysDb.asString(row[2]),
                SysDb.asString(row[3]),
                SysDb.asInt(row[4]),
                SysDb.asString(row[5]));
    }

    private static LocalDateTime toTime(Object value) {
        return value instanceof LocalDateTime time ? time
                : value instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime() : null;
    }
}

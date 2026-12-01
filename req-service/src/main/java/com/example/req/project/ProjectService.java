package com.example.req.project;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.req.sys.SysDb;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目组的最小读写（r41）。
 *
 * <p>刻意<b>不是</b>一套项目组管理后台：没有迭代、没有里程碑、没有成员容量。设计只要求它回答
 * 一个问题——「这个需求的评审人应该从哪些人里选」，所以接口只有「列项目 / 建项目 / 改名册 /
 * 加成员 / 移成员」五件事。</p>
 *
 * <p>为什么用 {@link SysDb} 手写 SQL 而不是 JPA 仓储：本包的两张表没有实体映射（不需要乐观锁、
 * 没有状态机、没有级联），而 Hibernate 的 {@code ddl-auto=validate} 会按列类型码逐列比对
 * TINYINT/INT（见 V10 迁移头注释的踩坑记录）。手写 SQL 让「加一列」只需改迁移与这条 SQL，
 * 不必同步维护一个只做 CRUD 的实体。</p>
 *
 * <p>可见性：项目按 {@code tenant_id} + {@code domain_id} 收口——厂商与受限域账号只看得见自己
 * 域下的项目（{@link DataScope#canSeeDomain}）。{@code domain_id} 为空的项目是「跨域项目」，
 * 对同租户所有内部账号可见；成员名册本身不改变可见性，它只决定「谁能被选为评审人」。</p>
 */
@Service
public class ProjectService {

    /** 成员角色（设计 §4.1）。非法值 400 {@code INVALID_ROLE_IN_PROJECT} + detail.allowed[]。 */
    public static final List<String> ROLES = List.of("PO", "PM", "DEV", "QA", "SME");

    private static final Set<String> STATUSES = Set.of("ACTIVE", "ARCHIVED");

    private final SysDb db;
    private final AuditService audit;

    public ProjectService(SysDb db, AuditService audit) {
        this.db = db;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ 项目

    @Transactional(readOnly = true)
    public List<ProjectViews.ProjectView> list(String status) {
        DataScope scope = TenantContext.require();
        StringBuilder sql = new StringBuilder(VIEW_COLUMNS + " FROM project p"
                + " LEFT JOIN project_group g ON g.id = p.group_id AND g.tenant_id = p.tenant_id"
                + " LEFT JOIN sys_vendor v ON v.id = p.vendor_id AND v.tenant_id = p.tenant_id"
                + " WHERE p.tenant_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(scope.tenantId());
        if (status != null && !status.isBlank()) {
            String normalized = status.trim().toUpperCase(Locale.ROOT);
            if (!STATUSES.contains(normalized)) {
                throw new ApiException(400, "INVALID_STATUS", "status 只能是 ACTIVE / ARCHIVED",
                        Map.of("allowed", List.copyOf(STATUSES)));
            }
            sql.append(" AND p.status = ?");
            params.add(normalized);
        }
        sql.append(" ORDER BY p.id");
        List<ProjectViews.ProjectView> result = new ArrayList<>();
        for (Object[] row : db.rows(sql.toString(), params.toArray())) {
            ProjectViews.ProjectView view = toView(row);
            if (scope.seesAllVendors() || view.domainId() == null
                    || scope.canSeeDomain(view.domainId())) {
                result.add(view);
            }
        }
        return result;
    }

    /**
     * 项目详情：成员名册 + r49 的四组派生量（组名 / 项目线 / 厂商名 / 已启用产品 / 在册人数）。
     *
     * <p>四组派生量一次查完（两个标量子查询 + 一个产品 id 查询），不按成员逐行回查——详情页
     * 每次刷新都会走这里，N+1 会被成员名的 JOIN 掩盖成「偶尔慢」。</p>
     */
    @Transactional(readOnly = true)
    public ProjectViews.ProjectDetail detail(long id) {
        ProjectViews.ProjectView project = get(id);
        List<ProjectViews.MemberView> members = members(id);
        Object[] extra = db.row("SELECT g.name, p.`line`, v.name,"
                        + " (SELECT COUNT(*) FROM project_product pp WHERE pp.tenant_id = p.tenant_id"
                        + "   AND pp.project_id = p.id AND pp.active = 1) AS product_count,"
                        + " (SELECT COUNT(*) FROM project_member m WHERE m.tenant_id = p.tenant_id"
                        + "   AND m.project_id = p.id AND m.active = 1) AS member_count"
                        + " FROM project p"
                        + " LEFT JOIN project_group g ON g.id = p.group_id AND g.tenant_id = p.tenant_id"
                        + " LEFT JOIN sys_vendor v ON v.id = p.vendor_id AND v.tenant_id = p.tenant_id"
                        + " WHERE p.id = ? AND p.tenant_id = ?",
                        id, TenantContext.require().tenantId())
                .orElseThrow(() -> new ApiException(404, "PROJECT_NOT_FOUND", "项目不存在",
                        Map.of("projectId", id)));
        List<Long> productIds = new ArrayList<>();
        for (Object value : db.scalars("SELECT product_id FROM project_product"
                + " WHERE tenant_id = ? AND project_id = ? AND active = 1 ORDER BY product_id",
                TenantContext.require().tenantId(), id)) {
            productIds.add(SysDb.asLong(value));
        }
        return new ProjectViews.ProjectDetail(project, members,
                SysDb.asString(extra[0]),
                extra[1] == null ? "SELF" : SysDb.asString(extra[1]),
                SysDb.asString(extra[2]),
                List.copyOf(productIds),
                SysDb.asLong(extra[4]));
    }

    @Transactional(readOnly = true)
    public ProjectViews.ProjectView get(long id) {
        DataScope scope = TenantContext.require();
        Optional<Object[]> row = db.row(VIEW_COLUMNS + " FROM project p"
                        + " LEFT JOIN project_group g ON g.id = p.group_id AND g.tenant_id = p.tenant_id"
                        + " LEFT JOIN sys_vendor v ON v.id = p.vendor_id AND v.tenant_id = p.tenant_id"
                        + " WHERE p.id = ? AND p.tenant_id = ?",
                id, scope.tenantId());
        if (row.isEmpty()) {
            throw new ApiException(404, "PROJECT_NOT_FOUND", "项目不存在或不在你的数据范围内",
                    Map.of("projectId", id));
        }
        ProjectViews.ProjectView view = toView(row.get());
        if (!scope.seesAllVendors() && view.domainId() != null
                && !scope.canSeeDomain(view.domainId())) {
            throw new ApiException(404, "PROJECT_NOT_FOUND", "项目不存在或不在你的数据范围内",
                    Map.of("projectId", id));
        }
        return view;
    }

    @Transactional
    public ProjectViews.ProjectView create(ProjectViews.CreateProject request) {
        DataScope scope = TenantContext.require();
        if (request == null || request.code() == null || request.code().isBlank()) {
            throw new ApiException(400, "VALIDATION_FAILED", "code 必填", null);
        }
        if (request.name() == null || request.name().isBlank()) {
            throw new ApiException(400, "VALIDATION_FAILED", "name 必填", null);
        }
        String code = request.code().trim().toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z0-9][A-Z0-9-]{1,31}")) {
            throw new ApiException(400, "VALIDATION_FAILED", "code 只能是大写字母/数字/短横线（2-32 位）",
                    Map.of("field", "code"));
        }
        Placement placement = placement(scope.tenantId(), request.groupId(), request.line(),
                request.vendorId());
        requireDateRange(request.startDate(), request.endDate());
        long id;
        try {
            id = db.insert("INSERT INTO project (tenant_id, code, name, domain_id, owner_user_id,"
                            + " status, group_id, `line`, vendor_id, start_date, end_date,"
                            + " created_by, updated_by)"
                            + " VALUES (?,?,?,?,?,'ACTIVE',?,?,?,?,?,?,?)",
                    scope.tenantId(), code, request.name().trim(), request.domainId(),
                    request.ownerUserId(), placement.groupId(), placement.line(),
                    placement.vendorId(), request.startDate(), request.endDate(),
                    scope.userId(), scope.userId());
        } catch (DuplicateKeyException ex) {
            throw new ApiException(409, "PROJECT_CODE_TAKEN", "项目短码已被占用",
                    Map.of("code", code));
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", code);
        detail.put("name", request.name().trim());
        detail.put("groupId", placement.groupId());
        detail.put("line", placement.line());
        detail.put("vendorId", placement.vendorId());
        audit.record("PROJECT_CREATE", "project", id, detail);
        return get(id);
    }

    @Transactional
    public ProjectViews.ProjectView update(long id, ProjectViews.UpdateProject request) {
        DataScope scope = TenantContext.require();
        ProjectViews.ProjectView current = get(id);
        String name = request == null || request.name() == null || request.name().isBlank()
                ? current.name() : request.name().trim();
        Long owner = request == null || request.ownerUserId() == null
                ? current.ownerUserId() : request.ownerUserId();
        String status = request == null || request.status() == null || request.status().isBlank()
                ? current.status() : request.status().trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(status)) {
            throw new ApiException(400, "INVALID_STATUS", "status 只能是 ACTIVE / ARCHIVED",
                    Map.of("allowed", List.copyOf(STATUSES)));
        }
        // 未传的字段沿用现值：校验必须看「改完之后的项目」而不是请求里那几个字段，
        // 否则「只改名字」的更新会把已有的 VENDOR 项目判成缺厂商。
        Long groupId = request == null || request.groupId() == null
                ? current.groupId() : request.groupId();
        String line = request == null || request.line() == null || request.line().isBlank()
                ? current.line() : request.line();
        Long vendorId = request == null || request.vendorId() == null
                ? current.vendorId() : request.vendorId();
        Placement placement = placement(scope.tenantId(), groupId, line, vendorId);
        LocalDate startDate = request == null || request.startDate() == null
                ? current.startDate() : request.startDate();
        LocalDate endDate = request == null || request.endDate() == null
                ? current.endDate() : request.endDate();
        requireDateRange(startDate, endDate);
        db.update("UPDATE project SET name = ?, owner_user_id = ?, status = ?, group_id = ?,"
                + " `line` = ?, vendor_id = ?, start_date = ?, end_date = ?, updated_by = ?"
                + " WHERE id = ? AND tenant_id = ?", name, owner, status, placement.groupId(),
                placement.line(), placement.vendorId(), startDate, endDate, scope.userId(), id,
                scope.tenantId());
        audit.record("PROJECT_UPDATE", "project", id,
                Map.of("name", name, "status", status, "line", placement.line()));
        return get(id);
    }

    // ------------------------------------------------------------------ 成员

    @Transactional(readOnly = true)
    public List<ProjectViews.MemberView> members(long projectId) {
        get(projectId);
        List<ProjectViews.MemberView> result = new ArrayList<>();
        for (Object[] row : db.rows("SELECT m.id, m.project_id, m.user_id, u.username,"
                + " m.role_in_project, m.active, m.joined_at FROM project_member m"
                + " JOIN sys_user u ON u.id = m.user_id AND u.tenant_id = m.tenant_id"
                + " WHERE m.tenant_id = ? AND m.project_id = ? ORDER BY m.active DESC, m.id",
                TenantContext.require().tenantId(), projectId)) {
            result.add(toMember(row));
        }
        return result;
    }

    /** 在册成员的用户 id（评审人来源；不含已退出的人）。 */
    @Transactional(readOnly = true)
    public List<Long> memberUserIds(long projectId) {
        List<Long> ids = new ArrayList<>();
        for (Object value : db.scalars("SELECT user_id FROM project_member"
                + " WHERE tenant_id = ? AND project_id = ? AND active = 1 ORDER BY id",
                TenantContext.require().tenantId(), projectId)) {
            ids.add(SysDb.asLong(value));
        }
        return ids;
    }

    /**
     * 加成员：同名册里的人「重新加入」必须复用同一行（uk_project_member），因此是 upsert 而不是
     * INSERT——重复成员是 200/已存在，不是 409 新行。设计 §4.1 的 unique key 决定了这条实现。
     */
    @Transactional
    public ProjectViews.MemberView addMember(long projectId, ProjectViews.AddMember request) {
        DataScope scope = TenantContext.require();
        get(projectId);
        if (request == null || request.userId() == null || request.userId() <= 0) {
            throw new ApiException(400, "VALIDATION_FAILED", "userId 必填", null);
        }
        String role = request.roleInProject() == null || request.roleInProject().isBlank()
                ? "DEV" : request.roleInProject().trim().toUpperCase(Locale.ROOT);
        if (!ROLES.contains(role)) {
            throw new ApiException(400, "INVALID_ROLE_IN_PROJECT",
                    "roleInProject 只能是 " + String.join(" / ", ROLES),
                    Map.of("allowed", ROLES));
        }
        Optional<Object[]> user = db.row("SELECT id FROM sys_user WHERE id = ? AND tenant_id = ?",
                request.userId(), scope.tenantId());
        if (user.isEmpty()) {
            throw new ApiException(404, "USER_NOT_FOUND", "用户不存在或不在本租户",
                    Map.of("userId", request.userId()));
        }
        Optional<Object[]> existing = db.row("SELECT id FROM project_member"
                + " WHERE project_id = ? AND user_id = ?", projectId, request.userId());
        if (existing.isPresent()) {
            db.update("UPDATE project_member SET role_in_project = ?, active = 1, updated_by = ?"
                    + " WHERE id = ?", role, scope.userId(), SysDb.asLong(existing.get()[0]));
        } else {
            db.insert("INSERT INTO project_member (tenant_id, project_id, user_id, role_in_project,"
                            + " active, created_by, updated_by) VALUES (?,?,?,?,1,?,?)",
                    scope.tenantId(), projectId, request.userId(), role, scope.userId(),
                    scope.userId());
        }
        audit.record("PROJECT_MEMBER_ADD", "project", projectId,
                Map.of("userId", request.userId(), "roleInProject", role));
        return member(projectId, request.userId());
    }

    /**
     * 移成员：置 {@code active = 0} 而不是删行。
     *
     * <p>理由与 uk_project_member 同源——删行后重新加入会拿到新 id，历史审计（
     * {@code PROJECT_MEMBER_ADD}）就指不回同一行了；而「已退出的成员还算不算评审人」必须能按
     * {@code active} 回答（评审人快照已经存进 pdr_review.reviewer_ids，名册变动不影响在评的单）。
     */
    @Transactional
    public void removeMember(long projectId, long userId) {
        DataScope scope = TenantContext.require();
        get(projectId);
        int updated = db.update("UPDATE project_member SET active = 0, updated_by = ?"
                + " WHERE tenant_id = ? AND project_id = ? AND user_id = ? AND active = 1",
                scope.userId(), scope.tenantId(), projectId, userId);
        if (updated == 0) {
            throw new ApiException(404, "MEMBER_NOT_FOUND", "该用户不在项目组在册成员中",
                    Map.of("projectId", projectId, "userId", userId));
        }
        audit.record("PROJECT_MEMBER_REMOVE", "project", projectId, Map.of("userId", userId));
    }

    /** 单个在册成员（含已退出，供 addMember 回读）。 */
    @Transactional(readOnly = true)
    public ProjectViews.MemberView member(long projectId, long userId) {
        Optional<Object[]> row = db.row("SELECT m.id, m.project_id, m.user_id, u.username,"
                + " m.role_in_project, m.active, m.joined_at FROM project_member m"
                + " JOIN sys_user u ON u.id = m.user_id AND u.tenant_id = m.tenant_id"
                + " WHERE m.tenant_id = ? AND m.project_id = ? AND m.user_id = ?",
                TenantContext.require().tenantId(), projectId, userId);
        if (row.isEmpty()) {
            throw new ApiException(404, "MEMBER_NOT_FOUND", "该用户不在项目组中",
                    Map.of("projectId", projectId, "userId", userId));
        }
        return toMember(row.get());
    }

    /** 需求挂的项目（没有则空）：PDR 发起时决定评审人来源是 PROJECT 还是 FALLBACK。 */
    @Transactional(readOnly = true)
    public Optional<Long> projectIdOfRequirement(long requirementId) {
        return db.row("SELECT project_id FROM requirement WHERE id = ? AND tenant_id = ?",
                requirementId, TenantContext.require().tenantId())
                .map(row -> SysDb.asNullableLong(row[0]));
    }

    /**
     * 所有「读项目」的 SQL 共用这一段列清单：字段顺序一变就是 {@link #toView} 的下标错位，
     * 而错位在类型兼容时不会报错（Long 与 Long 互换），只在页面上显示成别人的名字。
     */
    private static final String VIEW_COLUMNS = "SELECT p.id, p.code, p.name, p.domain_id,"
            + " p.owner_user_id, p.status, p.created_at, p.group_id, g.code, g.name, p.`line`,"
            + " p.vendor_id, v.name, p.start_date, p.end_date";

    private static ProjectViews.ProjectView toView(Object[] row) {
        String line = SysDb.asString(row[10]);
        return new ProjectViews.ProjectView(
                SysDb.asLong(row[0]),
                SysDb.asString(row[1]),
                SysDb.asString(row[2]),
                SysDb.asNullableLong(row[3]),
                SysDb.asNullableLong(row[4]),
                SysDb.asString(row[5]),
                toTime(row[6]),
                SysDb.asNullableLong(row[7]),
                SysDb.asString(row[8]),
                SysDb.asString(row[9]),
                line == null || line.isBlank() ? "SELF" : line,
                SysDb.asNullableLong(row[11]),
                SysDb.asString(row[12]),
                toDate(row[13]),
                toDate(row[14]));
    }

    /** 项目组 / 项目线 / 外协厂商的「生效值」：create 与 update 共用同一套规则。 */
    private record Placement(Long groupId, String line, Long vendorId) {
    }

    /**
     * 解析并校验三件套：组存在、线合法、VENDOR 必带启用厂商。
     *
     * <p>SELF 时 vendorId 一律置 NULL 而不是报错——「自研项目顺手填了厂商」是前端表单的常态，
     * 拒掉它会让用户被迫理解一个与他无关的字段。</p>
     */
    private Placement placement(long tenantId, Long groupId, String line, Long vendorId) {
        Long group = groupId == null ? null : requireGroup(tenantId, groupId);
        String normalized = line == null || line.isBlank()
                ? "SELF" : line.trim().toUpperCase(Locale.ROOT);
        if (!"SELF".equals(normalized) && !"VENDOR".equals(normalized)) {
            throw new ApiException(400, "INVALID_LINE", "line 只能是 SELF / VENDOR",
                    Map.of("allowed", List.of("SELF", "VENDOR")));
        }
        if (!"VENDOR".equals(normalized)) {
            return new Placement(group, "SELF", null);
        }
        if (vendorId == null) {
            throw new ApiException(400, "VENDOR_REQUIRED", "line=VENDOR 时必须指定厂商",
                    Map.of("line", "VENDOR"));
        }
        return new Placement(group, "VENDOR", requireVendor(tenantId, vendorId));
    }

    private long requireGroup(long tenantId, long groupId) {
        Optional<Object[]> row = db.row("SELECT id FROM project_group WHERE id = ? AND tenant_id = ?",
                groupId, tenantId);
        if (row.isEmpty()) {
            throw new ApiException(400, "GROUP_NOT_FOUND", "项目组不存在",
                    Map.of("groupId", groupId));
        }
        return SysDb.asLong(row.get()[0]);
    }

    private long requireVendor(long tenantId, long vendorId) {
        Optional<Object[]> row = db.row("SELECT id FROM sys_vendor WHERE id = ? AND tenant_id = ?"
                + " AND status = 'ACTIVE'", vendorId, tenantId);
        if (row.isEmpty()) {
            throw new ApiException(400, "VENDOR_NOT_FOUND", "厂商不存在或已停用",
                    Map.of("vendorId", vendorId));
        }
        return SysDb.asLong(row.get()[0]);
    }

    private static void requireDateRange(LocalDate startDate, LocalDate endDate) {
        if (startDate != null && endDate != null && startDate.isAfter(endDate)) {
            throw new ApiException(400, "INVALID_DATE_RANGE", "startDate 不能晚于 endDate",
                    Map.of("startDate", startDate.toString(), "endDate", endDate.toString()));
        }
    }

    private static LocalDate toDate(Object value) {
        return value instanceof LocalDate date ? date
                : value instanceof java.sql.Date sqlDate ? sqlDate.toLocalDate()
                : value instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime().toLocalDate()
                : null;
    }

    private static ProjectViews.MemberView toMember(Object[] row) {
        return new ProjectViews.MemberView(
                SysDb.asLong(row[0]),
                SysDb.asLong(row[1]),
                SysDb.asLong(row[2]),
                SysDb.asString(row[3]),
                SysDb.asString(row[4]),
                SysDb.asBoolean(row[5]),
                toTime(row[6]));
    }

    private static LocalDateTime toTime(Object value) {
        return value instanceof LocalDateTime time ? time
                : value instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime() : null;
    }
}

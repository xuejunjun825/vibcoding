package com.example.req.retrospective;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.notify.NotificationWriter;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.ActionPermissionResolver;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.PermissionMatrix;
import com.example.platform.contract.ScopeTier;
import com.example.req.customfield.CustomFieldService;
import com.example.req.project.ProjectScope;
import com.example.req.sys.SysDb;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目复盘（DESIGN-RETROSPECTIVE §4 / §5）。
 *
 * <p>三条贯穿全类的约束：</p>
 * <ul>
 *   <li><b>可见性先行。</b>每一条读写都先 {@link #requireVisible}：租户 + 域 + 厂商 + 项目。
 *       跨租户/越权一律 404，且与「不存在」同码同文案——调用方不能靠错误码探测资源是否存在。</li>
 *   <li><b>状态机只在服务层。</b>Controller 不判断状态；{@link RetroRules} 只给纯函数判据；
 *       写库用 {@code WHERE status = ?} + {@code version = version + 1} 让并发收尾变成 0 行，
 *       而不是「先读后写」的竞态。</li>
 *   <li><b>措施计数不落库。</b>{@code actionStats} 每次由措施行现算（或列表里一次子查询），
 *       避免「措施改了、统计没改」的第二份真相。</li>
 * </ul>
 */
@Service
public class RetrospectiveService {

    public static final String BIZ_TYPE = "RETROSPECTIVE";
    public static final String MENU = "retrospectives";
    public static final String ACTION_CREATE = "retro.action.create";
    public static final String ACTION_MANAGE = "retro.action.manage";
    public static final String ACTION_VERIFY = "retro.action.verify";
    /** 第 4 个动作（Lead m00451 §5）：只能改/提交本人负责的措施，不能改正文、不能流转。 */
    public static final String ACTION_SUBMIT = "retro.action.submit";

    public static final String AUDIT_CREATE = "RETRO_CREATE";
    public static final String AUDIT_UPDATE = "RETRO_UPDATE";
    public static final String AUDIT_STATUS = "RETRO_STATUS";
    public static final String AUDIT_ACTION_CREATE = "RETRO_ACTION_CREATE";
    public static final String AUDIT_ACTION_UPDATE = "RETRO_ACTION_UPDATE";
    public static final String AUDIT_ACTION_DELETE = "RETRO_ACTION_DELETE";

    public static final String NOTIFY_DUE_SOON = "RETRO_ACTION_DUE_SOON";
    public static final String NOTIFY_OVERDUE = "RETRO_ACTION_OVERDUE";

    /** R5 的「当天」按契约固定为 Asia/Shanghai，与定时任务时区一致。 */
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final String SELECT_COLUMNS = """
            SELECT r.id, r.code, r.type, r.title, r.status, r.trigger_reason,
                   r.project_id, r.release_id, r.owner_user_id,
                   r.objective, r.actual, r.highlights, r.problems, r.risks, r.incident_scope,
                   r.domain_id, r.vendor_id, r.created_at, r.updated_at, r.version,
                   p.name AS project_name, rel.code AS release_code, owner.name AS owner_name
              FROM retrospective r
              LEFT JOIN project p ON p.id = r.project_id AND p.tenant_id = r.tenant_id
              LEFT JOIN `release` rel ON rel.id = r.release_id AND rel.tenant_id = r.tenant_id
              LEFT JOIN sys_user owner ON owner.id = r.owner_user_id AND owner.tenant_id = r.tenant_id
            """;

    private static final String ACTION_COLUMNS = """
            SELECT a.id, a.seq, a.content, a.owner_user_id, a.due_date, a.verify_method,
                   a.status, a.reminder_sent_at, a.escalated_at, a.completed_at,
                   a.verified_by, a.verified_at, a.created_at, a.version,
                   owner_user.name AS owner_name,
                   verifier.name AS verified_by_name
              FROM retro_action a
              LEFT JOIN sys_user owner_user
                     ON owner_user.id = a.owner_user_id AND owner_user.tenant_id = a.tenant_id
              LEFT JOIN sys_user verifier
                     ON verifier.id = a.verified_by AND verifier.tenant_id = a.tenant_id
            """;

    private final SysDb db;
    private final ProjectScope projects;
    private final CustomFieldService customFields;
    private final AuditService audit;
    private final NotificationWriter notifications;
    private final ActionPermissionResolver permissions;

    public RetrospectiveService(SysDb db,
                                ProjectScope projects,
                                CustomFieldService customFields,
                                AuditService audit,
                                NotificationWriter notifications,
                                ActionPermissionResolver permissions) {
        this.db = db;
        this.projects = projects;
        this.customFields = customFields;
        this.audit = audit;
        this.notifications = notifications;
        this.permissions = permissions;
    }

    // ------------------------------------------------------------------ 列表

    @Transactional(readOnly = true)
    public RetroViews.RetroPage page(String type, String status, Long projectId, Long releaseId,
                                     Long ownerUserId, Boolean overdue, Integer page, Integer size) {
        DataScope scope = TenantContext.require();
        int p = SysDb.pageNo(page);
        int s = SysDb.pageSize(size);

        StringBuilder where = new StringBuilder(" WHERE r.tenant_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(scope.tenantId());
        appendScope(scope, where, args);
        if (type != null && !type.isBlank()) {
            where.append(" AND r.type = ?");
            args.add(type.trim().toUpperCase());
        }
        if (status != null && !status.isBlank()) {
            where.append(" AND r.status = ?");
            args.add(status.trim().toUpperCase());
        }
        if (projectId != null) {
            where.append(" AND r.project_id = ?");
            args.add(projectId);
        }
        if (releaseId != null) {
            where.append(" AND r.release_id = ?");
            args.add(releaseId);
        }
        if (ownerUserId != null) {
            where.append(" AND r.owner_user_id = ?");
            args.add(ownerUserId);
        }
        if (Boolean.TRUE.equals(overdue)) {
            where.append(" AND EXISTS (SELECT 1 FROM retro_action oa"
                    + " WHERE oa.tenant_id = r.tenant_id AND oa.retro_id = r.id"
                    + " AND oa.status NOT IN " + RetroRules.SQL_NOT_OVERDUE_STATUSES
                    + " AND oa.due_date < CURDATE())");
        }

        long total = db.count("SELECT COUNT(*) FROM retrospective r" + where, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((long) (p - 1) * s);
        List<RetroViews.RetroView> items = db.rows(SELECT_COLUMNS + where
                        + " ORDER BY r.updated_at DESC, r.id DESC LIMIT ? OFFSET ?",
                pageArgs.toArray()).stream()
                .map(this::toView)
                .toList();
        return new RetroViews.RetroPage(items, total, p, s);
    }

    // ------------------------------------------------------------------ 详情

    @Transactional(readOnly = true)
    public RetroViews.RetroDetail detail(long id) {
        DataScope scope = TenantContext.require();
        RetroRow row = requireVisible(scope, id);
        return toDetail(scope, row);
    }

    @Transactional(readOnly = true)
    public List<RetroViews.RetroView> ofRelease(long releaseId) {
        DataScope scope = TenantContext.require();
        requireVisibleRelease(scope, releaseId);
        List<Object> args = new ArrayList<>();
        args.add(scope.tenantId());
        args.add(releaseId);
        String sql = SELECT_COLUMNS + " WHERE r.tenant_id = ? AND r.release_id = ?"
                + vendorPredicate(scope, args)
                + " ORDER BY r.updated_at DESC, r.id DESC";
        return db.rows(sql, args.toArray()).stream().map(this::toView).toList();
    }

    @Transactional(readOnly = true)
    public List<RetroViews.RetroView> ofRequirement(long requirementId) {
        DataScope scope = TenantContext.require();
        requireVisibleRequirement(scope, requirementId);
        List<Object> args = new ArrayList<>();
        args.add(scope.tenantId());
        args.add(requirementId);
        String sql = SELECT_COLUMNS
                + " WHERE r.tenant_id = ? AND EXISTS (SELECT 1 FROM retro_requirement rr"
                + " WHERE rr.tenant_id = r.tenant_id AND rr.retro_id = r.id AND rr.requirement_id = ?)"
                + vendorPredicate(scope, args)
                + " ORDER BY r.updated_at DESC, r.id DESC";
        return db.rows(sql, args.toArray()).stream().map(this::toView).toList();
    }

    /** 反查列表也要叠加厂商可见性（Lead m00754 S7-3：列表不允许绕过行级规则）。 */
    private static String vendorPredicate(DataScope scope, List<Object> args) {
        if (scope.tier() != ScopeTier.VENDOR || scope.vendorId() == null) {
            return "";
        }
        args.add(scope.userId());
        args.add(scope.vendorId());
        return VENDOR_VISIBILITY;
    }

    // ------------------------------------------------------------------ 建单

    @Transactional
    public RetroViews.RetroDetail create(RetroViews.CreateRequest req) {
        DataScope scope = TenantContext.require();
        // 建单是独立动作码：矩阵里 DEV/QA 对 retro:manage 是 RESTRICTED（能进页面、能改自己的
        // 措施），但「建复盘单」是产品/域负责人/PMO 的组织权，所以这里要求 ALLOW。
        if (permissions.decide(MENU, ACTION_CREATE) != PermissionMatrix.Access.ALLOW) {
            throw RetroErrors.notAllowed(0, scope.userId());
        }
        if (req == null) {
            throw RetroErrors.invalidType(null);
        }
        String type = normalizeType(req.type());
        if (req.title() == null || req.title().isBlank()) {
            throw RetroErrors.titleRequired();
        }
        String title = req.title().trim();
        if (title.length() > 200) {
            title = title.substring(0, 200);
        }

        String trigger = req.triggerReason() == null ? null : req.triggerReason().trim().toUpperCase();
        if (!RetroRules.triggerAllowed(type, trigger)) {
            throw RetroErrors.invalidTrigger(type, trigger);
        }
        if (RetroRules.requiresIncidentScope(type)
                && (req.incidentScope() == null || req.incidentScope().isBlank())) {
            throw RetroErrors.incidentScopeRequired();
        }

        Long releaseId = req.releaseId();
        Long projectId = req.projectId();
        if (RetroRules.requiresRelease(type) && releaseId == null) {
            throw RetroErrors.releaseRequired();
        }
        ReleaseRow release = releaseId == null ? null : requireVisibleRelease(scope, releaseId);
        ProjectRow project = projectId == null ? null : requireVisibleProject(scope, projectId);
        if (releaseId == null && projectId == null && RetroRules.TYPE_PHASE.equals(type)) {
            // 契约 §3 只要求 PHASE 必须挂版本；这条分支不可达（上面已拦），留作断言。
            throw RetroErrors.releaseRequired();
        }

        List<RequirementRow> requirements = loadRequirements(scope, req.requirementIds());

        // R1：事故复盘的证据（P0/P1 缺陷，或近 30 天被回滚过的需求）。
        if (RetroRules.needsIncidentEvidence(type, trigger) && !hasIncidentEvidence(requirements)) {
            throw RetroErrors.triggerNotMet(type, trigger);
        }

        // ownerUserId 可省略，默认落在建单人（契约 §7 的演示夹具显式指定负责人）。
        long ownerId = req.ownerUserId() == null ? scope.userId() : req.ownerUserId();
        requireActiveUser(scope.tenantId(), ownerId);

        Long domainId = release != null ? release.domainId()
                : project != null ? project.domainId() : null;
        Long vendorId = null;
        for (RequirementRow requirement : requirements) {
            if (domainId == null) {
                domainId = requirement.domainId();
            }
            if (vendorId == null) {
                vendorId = requirement.assigneeVendorId() != null
                        ? requirement.assigneeVendorId() : requirement.ownerVendorId();
            }
        }

        String code = nextCode(scope.tenantId());
        long id = db.insert("""
                        INSERT INTO retrospective (tenant_id, code, type, title, project_id, release_id,
                                                   trigger_reason, status, owner_user_id, objective, actual,
                                                   highlights, problems, risks, incident_scope,
                                                   domain_id, vendor_id, created_by, updated_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                scope.tenantId(), code, type, title, projectId, releaseId, trigger,
                RetroRules.STATUS_DRAFT, ownerId, trimToNull(req.objective()), trimToNull(req.actual()),
                trimToNull(req.highlights()), trimToNull(req.problems()), trimToNull(req.risks()),
                trimToNull(req.incidentScope()), domainId, vendorId, scope.userId(), scope.userId());

        for (RequirementRow requirement : requirements) {
            db.update("INSERT INTO retro_requirement (tenant_id, retro_id, requirement_id) VALUES (?, ?, ?)",
                    scope.tenantId(), id, requirement.id());
        }

        // R7：建单即校验生效字段集的必填项。字段值本身走既有
        // PUT /custom-fields/values?bizType=RETROSPECTIVE&bizId={id}（Lead m00302 裁决），
        // 避免复盘单再复制一套自定义字段写入口。
        customFields.requireRequiredFields(BIZ_TYPE, id);

        // Map.of 不接受 null：PHASE 有 releaseId 时 projectId 就是 null（curl 曾因此 500）。
        Map<String, Object> created = new LinkedHashMap<>();
        created.put("code", code);
        created.put("type", type);
        created.put("triggerReason", trigger);
        created.put("releaseId", releaseId);
        created.put("projectId", projectId);
        created.put("requirementCount", requirements.size());
        audit.record(AUDIT_CREATE, BIZ_TYPE, id, auditDetail(created));

        return toDetail(scope, load(scope.tenantId(), id).orElseThrow(() -> RetroErrors.notFound(id)));
    }

    // ------------------------------------------------------------------ 编辑

    @Transactional
    public RetroViews.RetroDetail update(long id, RetroViews.UpdateRequest req) {
        DataScope scope = TenantContext.require();
        RetroRow row = requireVisible(scope, id);
        requireWritable(scope, row);
        if (RetroRules.STATUS_CLOSED.equals(row.status())) {
            throw RetroErrors.closed(id);
        }
        if (RetroRules.STATUS_CANCELLED.equals(row.status())) {
            throw RetroErrors.cancelled(id);
        }
        if (req == null) {
            throw RetroErrors.titleRequired();
        }
        if (req.title() == null || req.title().isBlank()) {
            throw RetroErrors.titleRequired();
        }
        String title = req.title().trim();
        if (title.length() > 200) {
            title = title.substring(0, 200);
        }
        long ownerId = req.ownerUserId() == null ? row.ownerUserId() : req.ownerUserId();
        requireActiveUser(scope.tenantId(), ownerId);

        int updated = db.update("""
                        UPDATE retrospective
                           SET title = ?, owner_user_id = ?, objective = ?, actual = ?, highlights = ?,
                               problems = ?, risks = ?, incident_scope = ?, updated_by = ?,
                               version = version + 1
                         WHERE tenant_id = ? AND id = ? AND version = ?
                        """,
                title, ownerId, trimToNull(req.objective()), trimToNull(req.actual()),
                trimToNull(req.highlights()), trimToNull(req.problems()), trimToNull(req.risks()),
                trimToNull(req.incidentScope()), scope.userId(), scope.tenantId(), id, row.version());
        if (updated == 0) {
            throw RetroErrors.conflict(id);
        }
        customFields.requireRequiredFields(BIZ_TYPE, id);

        audit.record(AUDIT_UPDATE, BIZ_TYPE, id, auditDetail(Map.of("title", title,
                "ownerUserId", ownerId)));
        return toDetail(scope, load(scope.tenantId(), id).orElseThrow(() -> RetroErrors.notFound(id)));
    }

    // ------------------------------------------------------------------ 状态机

    @Transactional
    public RetroViews.TransitionResult transition(long id, RetroViews.TransitionRequest req) {
        DataScope scope = TenantContext.require();
        RetroRow row = requireVisible(scope, id);
        requireWritable(scope, row);
        String action = req == null || req.action() == null ? "" : req.action().trim().toLowerCase();
        if (!RetroRules.transitionAllowed(row.status(), action)) {
            throw RetroErrors.invalidTransition(id, row.status(), action);
        }
        String next = RetroRules.nextStatus(row.status(), action);
        if (RetroRules.STATUS_CLOSED.equals(next)) {
            List<Integer> unfinished = unfinishedActionSeqs(scope.tenantId(), id);
            if (!unfinished.isEmpty()) {
                throw RetroErrors.actionsOpen(id, unfinished);
            }
        }
        if (RetroRules.STATUS_REVIEWING.equals(next)) {
            int attachments = attachmentCount(scope.tenantId(), id);
            if (RetroRules.needsIncidentReport(row.type(), row.triggerReason()) && attachments == 0) {
                throw RetroErrors.incidentReportRequired(id, attachments);
            }
        }
        int updated = db.update("""
                        UPDATE retrospective
                           SET status = ?, updated_by = ?, version = version + 1
                         WHERE tenant_id = ? AND id = ? AND status = ? AND version = ?
                        """,
                next, scope.userId(), scope.tenantId(), id, row.status(), row.version());
        if (updated == 0) {
            throw RetroErrors.conflict(id);
        }

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("from", row.status());
        detail.put("to", next);
        detail.put("action", action);
        if (req.reason() != null && !req.reason().isBlank()) {
            detail.put("reason", req.reason().trim());
        }
        audit.record(AUDIT_STATUS, BIZ_TYPE, id, auditDetail(detail));

        if (scope.userId() != row.ownerUserId()) {
            notifications.send(row.ownerUserId(), "RETRO_STATUS", "复盘单状态变更",
                    "复盘 " + row.code() + " 已从 " + row.status() + " 变为 " + next,
                    BIZ_TYPE, id);
        }
        return new RetroViews.TransitionResult(id, next);
    }

    // ------------------------------------------------------------------ 措施

    @Transactional
    public RetroViews.ActionView addAction(long retroId, RetroViews.ActionCreateRequest req) {
        DataScope scope = TenantContext.require();
        RetroRow row = requireVisible(scope, retroId);
        requireWritable(scope, row);
        if (RetroRules.isClosed(row.status())) {
            throw RetroErrors.closedForActions(retroId, row.status());
        }
        // Lead m00754 S4-3：content / ownerUserId / dueDate / verifyMethod 均为契约必填，
        // 缺任一字段返回 400 VALIDATION_FAILED，detail.field 指到具体控件。
        if (req == null) {
            throw RetroErrors.validation("content");
        }
        if (req.content() == null || req.content().isBlank()) {
            throw RetroErrors.validation("content");
        }
        if (req.ownerUserId() == null) {
            throw RetroErrors.validation("ownerUserId");
        }
        if (req.dueDate() == null || req.dueDate().isBlank()) {
            throw RetroErrors.validation("dueDate");
        }
        if (req.verifyMethod() == null || req.verifyMethod().isBlank()) {
            throw RetroErrors.validation("verifyMethod");
        }
        String content = req.content().trim();
        if (content.length() > 500) {
            content = content.substring(0, 500);
        }
        LocalDate due = parseDueDate(req.dueDate());
        if (!RetroRules.dueDateAllowed(due, LocalDate.now())) {
            throw RetroErrors.dueDateInvalid(req.dueDate(), LocalDate.now().toString());
        }
        long ownerId = req.ownerUserId() == null ? scope.userId() : req.ownerUserId();
        requireActiveUser(scope.tenantId(), ownerId);
        int seq = nextActionSeq(scope.tenantId(), retroId);

        long actionId = db.insert("""
                        INSERT INTO retro_action (tenant_id, retro_id, seq, content, owner_user_id,
                                                  due_date, verify_method, status, created_by, updated_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                scope.tenantId(), retroId, seq, content, ownerId, due,
                trimToNull(req.verifyMethod()), RetroRules.ACTION_OPEN, scope.userId(), scope.userId());
        audit.record(AUDIT_ACTION_CREATE, BIZ_TYPE, retroId, auditDetail(Map.of(
                "actionId", actionId, "seq", seq, "ownerUserId", ownerId,
                "dueDate", due.toString())));
        return requireActionView(scope, retroId, actionId);
    }

    @Transactional
    public RetroViews.ActionView updateAction(long retroId, long actionId,
                                              RetroViews.ActionUpdateRequest req) {
        DataScope scope = TenantContext.require();
        RetroRow row = requireVisible(scope, retroId);
        ActionRow action = loadAction(scope.tenantId(), retroId, actionId)
                .orElseThrow(() -> RetroErrors.actionNotFound(retroId, actionId));
        // Lead m00451 §5：manage=ALLOW 可改任意措施；只有 submit 的人只能改自己名下的那条。
        if (action.ownerUserId() != scope.userId()) {
            requireWritable(scope, row);
        } else if (permissions.decide(MENU, ACTION_SUBMIT) != PermissionMatrix.Access.ALLOW) {
            throw RetroErrors.notAllowed(retroId, scope.userId());
        }
        if (RetroRules.isClosed(row.status())) {
            throw RetroErrors.closedForActions(retroId, row.status());
        }
        if (RetroRules.ACTION_VERIFIED.equals(action.status())) {
            throw RetroErrors.verifiedImmutable(actionId);
        }
        if (req == null) {
            return toActionView(action, LocalDate.now());
        }

        String status = action.status();
        String requested = req.status() == null ? null : req.status().trim().toUpperCase();
        if (requested != null && !requested.isBlank() && !requested.equals(status)) {
            if (!RetroRules.isActionStatus(requested)) {
                throw RetroErrors.actionStatusInvalid(requested);
            }
            if (RetroRules.ACTION_VERIFIED.equals(requested)) {
                if (permissions.decide(MENU, ACTION_VERIFY) != PermissionMatrix.Access.ALLOW) {
                    throw RetroErrors.notAllowed(retroId, scope.userId());
                }
                if (!RetroRules.ACTION_DONE.equals(status)) {
                    throw RetroErrors.actionStatusInvalid(requested);
                }
            }
            status = requested;
        }

        String content = action.content();
        if (req.content() != null) {
            if (req.content().isBlank()) {
                throw RetroErrors.actionContentRequired();
            }
            content = req.content().trim();
            if (content.length() > 500) {
                content = content.substring(0, 500);
            }
        }
        long ownerId = req.ownerUserId() == null ? action.ownerUserId() : req.ownerUserId();
        requireActiveUser(scope.tenantId(), ownerId);
        LocalDate due = req.dueDate() == null ? parseDueDate(action.dueDate())
                : parseDueDate(req.dueDate());
        if (req.dueDate() != null && !RetroRules.dueDateAllowed(due, action.createdDate())) {
            throw RetroErrors.dueDateInvalid(req.dueDate(), action.createdDate().toString());
        }

        int updated = db.update("""
                        UPDATE retro_action
                           SET content = ?, owner_user_id = ?, due_date = ?, verify_method = ?,
                               status = ?,
                               completed_at = CASE WHEN ? = 'DONE' AND completed_at IS NULL
                                                   THEN CURRENT_TIMESTAMP(3) ELSE completed_at END,
                               verified_by = CASE WHEN ? = 'VERIFIED' THEN ? ELSE verified_by END,
                               verified_at = CASE WHEN ? = 'VERIFIED' AND verified_at IS NULL
                                                  THEN CURRENT_TIMESTAMP(3) ELSE verified_at END,
                               updated_by = ?, version = version + 1
                         WHERE tenant_id = ? AND retro_id = ? AND id = ? AND version = ?
                        """,
                content, ownerId, due,
                req.verifyMethod() == null ? action.verifyMethod() : trimToNull(req.verifyMethod()),
                status, status, status, scope.userId(), status,
                scope.userId(), scope.tenantId(), retroId, actionId, action.version());
        if (updated == 0) {
            throw RetroErrors.actionNotFound(retroId, actionId);
        }
        audit.record(AUDIT_ACTION_UPDATE, BIZ_TYPE, retroId, auditDetail(Map.of(
                "actionId", actionId, "from", action.status(), "to", status)));
        return requireActionView(scope, retroId, actionId);
    }

    @Transactional
    public RetroViews.DeleteResult deleteAction(long retroId, long actionId) {
        DataScope scope = TenantContext.require();
        RetroRow row = requireVisible(scope, retroId);
        requireWritable(scope, row);
        // Lead m00754 S3-7：CLOSED/CANCELLED 判定优先于「可删性」——已结束的复盘单上
        // 任何 DELETE 措施都只返回 RETRO_CLOSED，不再落到 RETRO_ACTION_NOT_DELETABLE。
        if (RetroRules.isClosed(row.status())) {
            throw RetroErrors.closedForActions(retroId, row.status());
        }
        ActionRow action = loadAction(scope.tenantId(), retroId, actionId)
                .orElseThrow(() -> RetroErrors.actionNotFound(retroId, actionId));
        if (!RetroRules.ACTION_OPEN.equals(action.status())) {
            throw RetroErrors.actionNotDeletable(actionId, action.status());
        }
        if (action.reminderSentAt() != null) {
            throw RetroErrors.actionReminded(actionId, action.reminderSentAt());
        }
        db.update("DELETE FROM retro_action WHERE tenant_id = ? AND retro_id = ? AND id = ?",
                scope.tenantId(), retroId, actionId);
        audit.record(AUDIT_ACTION_DELETE, BIZ_TYPE, retroId, auditDetail(Map.of(
                "actionId", actionId, "seq", action.seq())));
        return new RetroViews.DeleteResult(true);
    }

    // ------------------------------------------------------------------ 读模型

    private RetroViews.RetroDetail toDetail(DataScope scope, RetroRow row) {
        List<RetroViews.RequirementRef> requirements = db.rows("""
                        SELECT q.id, q.code, q.title, q.status
                          FROM retro_requirement rr
                          JOIN requirement q ON q.id = rr.requirement_id AND q.tenant_id = rr.tenant_id
                         WHERE rr.tenant_id = ? AND rr.retro_id = ?
                         ORDER BY q.code
                        """, scope.tenantId(), row.id()).stream()
                .map(cells -> new RetroViews.RequirementRef(SysDb.asLong(cells[0]),
                        SysDb.asString(cells[1]), SysDb.asString(cells[2]), SysDb.asString(cells[3])))
                .toList();

        LocalDate today = LocalDate.now();
        List<RetroViews.ActionView> actions = db.rows(ACTION_COLUMNS
                        + " WHERE a.tenant_id = ? AND a.retro_id = ? ORDER BY a.seq",
                scope.tenantId(), row.id()).stream()
                .map(cells -> toActionView(toActionRow(cells), today))
                .toList();

        int open = 0;
        int done = 0;
        int verified = 0;
        int cancelled = 0;
        int overdue = 0;
        for (RetroViews.ActionView action : actions) {
            if (RetroRules.isOpen(action.status())) {
                open++;
            }
            if (RetroRules.ACTION_DONE.equals(action.status())) {
                done++;
            }
            if (RetroRules.ACTION_VERIFIED.equals(action.status())) {
                verified++;
            }
            if (RetroRules.ACTION_CANCELLED.equals(action.status())) {
                cancelled++;
            }
            if (action.overdue()) {
                overdue++;
            }
        }
        RetroViews.ActionStats stats = new RetroViews.ActionStats(actions.size(), open, done,
                verified, cancelled, overdue);

        Map<String, Object> customValues = customFields.values(BIZ_TYPE, row.id());
        List<RetroViews.AttachmentRef> attachments = db.rows("""
                        SELECT id, file_name, size, uploader_id, created_at
                          FROM attachment
                         WHERE tenant_id = ? AND biz_type = ? AND biz_id = ?
                         ORDER BY id
                        """, scope.tenantId(), BIZ_TYPE, row.id()).stream()
                .map(cells -> new RetroViews.AttachmentRef(SysDb.asLong(cells[0]),
                        SysDb.asString(cells[1]), SysDb.asLong(cells[2]),
                        SysDb.asNullableLong(cells[3]), SysDb.asIso(cells[4])))
                .toList();

        return new RetroViews.RetroDetail(row.id(), row.code(), row.type(), row.title(),
                row.status(), row.triggerReason(), row.projectId(), row.releaseId(),
                row.ownerUserId(), row.objective(), row.actual(), row.highlights(),
                row.problems(), row.risks(), row.incidentScope(), requirements, actions, stats,
                customValues, attachments, RetroRules.transitionsFrom(row.status()),
                row.projectName(), row.releaseCode(), row.ownerName(),
                row.createdAt(), row.updatedAt(), row.version());
    }

    private RetroViews.RetroView toView(Object[] cells) {
        long retroId = SysDb.asLong(cells[0]);
        long tenantId = TenantContext.require().tenantId();
        RetroViews.ActionStats stats = actionStats(tenantId, retroId);
        return new RetroViews.RetroView(retroId, SysDb.asString(cells[1]), SysDb.asString(cells[2]),
                SysDb.asString(cells[3]), SysDb.asString(cells[4]), SysDb.asString(cells[5]),
                SysDb.asNullableLong(cells[6]), SysDb.asNullableLong(cells[7]),
                SysDb.asLong(cells[8]), stats,
                SysDb.asIso(cells[17]), SysDb.asIso(cells[18]));
    }

    /** total / open / done / verified / cancelled / overdue（逾期口径见 {@link RetroRules}）。 */
    private RetroViews.ActionStats actionStats(long tenantId, long retroId) {
        String sql = "SELECT COUNT(*),"
                + " COALESCE(SUM(status IN ('OPEN', 'DOING')), 0),"
                + " COALESCE(SUM(status = 'DONE'), 0),"
                + " COALESCE(SUM(status = 'VERIFIED'), 0),"
                + " COALESCE(SUM(status = 'CANCELLED'), 0),"
                + " COALESCE(SUM(status NOT IN " + RetroRules.SQL_NOT_OVERDUE_STATUSES
                + " AND due_date < CURDATE()), 0)"
                + " FROM retro_action WHERE tenant_id = ? AND retro_id = ?";
        Object[] row = db.row(sql, tenantId, retroId)
                .orElse(new Object[] {0L, 0L, 0L, 0L, 0L, 0L});
        return new RetroViews.ActionStats(SysDb.asInt(row[0]), SysDb.asInt(row[1]),
                SysDb.asInt(row[2]), SysDb.asInt(row[3]), SysDb.asInt(row[4]), SysDb.asInt(row[5]));
    }

    // ------------------------------------------------------------------ 可见性

    private RetroRow requireVisible(DataScope scope, long id) {
        RetroRow row = load(scope.tenantId(), id).orElseThrow(() -> RetroErrors.notFound(id));
        if (row.domainId() != null && !scope.canSeeDomainOrUnrestricted(row.domainId())) {
            throw RetroErrors.notFound(id);
        }
        // Lead m00754 S7-2：厂商只认「我是负责人」或「关联需求指派给我方」；本行 vendor_id
        // 是从版本/项目/首个需求派生的提示值，不能当作厂商隔离列（否则多需求复盘会误 404）。
        if (scope.tier() == ScopeTier.VENDOR && scope.vendorId() != null) {
            if (row.ownerUserId() != scope.userId() && !vendorLinked(scope, row.id())) {
                throw RetroErrors.notFound(id);
            }
        } else if (!scope.canSeeVendor(row.vendorId())) {
            throw RetroErrors.notFound(id);
        }
        if (row.projectId() != null && !projects.canSee(row.projectId())) {
            throw RetroErrors.notFound(id);
        }
        return row;
    }

    private Optional<RetroRow> load(long tenantId, long id) {
        return db.row(SELECT_COLUMNS + " WHERE r.tenant_id = ? AND r.id = ?", tenantId, id)
                .map(RetrospectiveService::toRetroRow);
    }

    private static RetroRow toRetroRow(Object[] cells) {
        return new RetroRow(SysDb.asLong(cells[0]), SysDb.asString(cells[1]), SysDb.asString(cells[2]),
                SysDb.asString(cells[3]), SysDb.asString(cells[4]), SysDb.asString(cells[5]),
                SysDb.asNullableLong(cells[6]), SysDb.asNullableLong(cells[7]),
                SysDb.asLong(cells[8]), SysDb.asString(cells[9]), SysDb.asString(cells[10]),
                SysDb.asString(cells[11]), SysDb.asString(cells[12]), SysDb.asString(cells[13]),
                SysDb.asString(cells[14]), SysDb.asNullableLong(cells[15]),
                SysDb.asNullableLong(cells[16]), SysDb.asIso(cells[17]), SysDb.asIso(cells[18]),
                SysDb.asInt(cells[19]), SysDb.asString(cells[20]), SysDb.asString(cells[21]),
                SysDb.asString(cells[22]));
    }

    /** 列表 SQL 的可见性谓词（域 + 厂商 + 项目）；与 {@link #requireVisible} 同一口径。 */
    private void appendScope(DataScope scope, StringBuilder where, List<Object> args) {
        if (scope.tier() != ScopeTier.TENANT && !scope.domainIds().isEmpty()) {
            where.append(" AND (r.domain_id IS NULL OR r.domain_id IN (")
                    .append(placeholders(scope.domainIds().size())).append("))");
            args.addAll(scope.domainIds());
        }
        if (scope.tier() == ScopeTier.VENDOR && scope.vendorId() != null) {
            where.append(VENDOR_VISIBILITY);
            args.add(scope.userId());
            args.add(scope.vendorId());
        }
        ProjectScope.Filter filter = projects.filter();
        if (filter.restricted()) {
            if (filter.projectIds().isEmpty()) {
                where.append(" AND r.project_id IS NULL");
            } else {
                where.append(" AND (r.project_id IS NULL OR r.project_id IN (")
                        .append(placeholders(filter.projectIds().size())).append("))");
                args.addAll(filter.projectIds());
            }
        }
    }

    /**
     * Lead m00754 S7-2/S7-3：厂商可见性（owner 或关联需求 assignee_vendor_id = 本人 vendor）。
     * 与 {@code ScopeSql} 的 retrospective DERIVED_VENDOR 是同一口径，改一处必须同步另一处。
     */
    private static final String VENDOR_VISIBILITY =
            " AND ((r.owner_user_id = ?) OR EXISTS ("
                    + "SELECT 1 FROM retro_requirement vrr "
                    + "JOIN `requirement` vrq ON vrq.id = vrr.requirement_id "
                    + "                       AND vrq.tenant_id = vrr.tenant_id "
                    + "WHERE vrr.tenant_id = r.tenant_id AND vrr.retro_id = r.id "
                    + "  AND vrq.assignee_vendor_id = ?))";

    private boolean vendorLinked(DataScope scope, long retroId) {
        return db.count("""
                        SELECT COUNT(*)
                          FROM retro_requirement rr
                          JOIN `requirement` q ON q.id = rr.requirement_id
                                              AND q.tenant_id = rr.tenant_id
                         WHERE rr.tenant_id = ? AND rr.retro_id = ? AND q.assignee_vendor_id = ?
                        """, scope.tenantId(), retroId, scope.vendorId()) > 0;
    }

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    private ReleaseRow requireVisibleRelease(DataScope scope, long releaseId) {
        ReleaseRow release = db.row("SELECT id, code, domain_id FROM `release` WHERE tenant_id = ? AND id = ?",
                        scope.tenantId(), releaseId)
                .map(cells -> new ReleaseRow(SysDb.asLong(cells[0]), SysDb.asString(cells[1]),
                        SysDb.asNullableLong(cells[2])))
                .orElseThrow(() -> notFoundRelease(releaseId));
        if (release.domainId() != null && !scope.canSeeDomainOrUnrestricted(release.domainId())) {
            throw notFoundRelease(releaseId);
        }
        return release;
    }

    private ProjectRow requireVisibleProject(DataScope scope, long projectId) {
        ProjectRow project = db.row("SELECT id, code, domain_id FROM project WHERE tenant_id = ? AND id = ?",
                        scope.tenantId(), projectId)
                .map(cells -> new ProjectRow(SysDb.asLong(cells[0]), SysDb.asString(cells[1]),
                        SysDb.asNullableLong(cells[2])))
                .orElseThrow(() -> notFoundProject(projectId));
        if (project.domainId() != null && !scope.canSeeDomainOrUnrestricted(project.domainId())) {
            throw notFoundProject(projectId);
        }
        if (!projects.canSee(projectId)) {
            throw notFoundProject(projectId);
        }
        return project;
    }

    private static ApiException notFoundRelease(long id) {
        return new ApiException(404, "RETRO_RELEASE_NOT_FOUND", "版本不存在或不在你的数据范围内",
                Map.of("releaseId", id));
    }

    private static ApiException notFoundProject(long id) {
        return new ApiException(404, "RETRO_PROJECT_NOT_FOUND", "项目不存在或不在你的数据范围内",
                Map.of("projectId", id));
    }

    private RequirementRow requireVisibleRequirement(DataScope scope, long requirementId) {
        RequirementRow row = loadRequirement(scope.tenantId(), requirementId)
                .orElseThrow(() -> RetroErrors.requirementOutOfScope(requirementId));
        if (!scope.canSeeDomainOrUnrestricted(row.domainId())) {
            throw RetroErrors.requirementOutOfScope(requirementId);
        }
        if (!scope.canSeeVendor(row.assigneeVendorId()) || !scope.canSeeVendor(row.ownerVendorId())) {
            throw RetroErrors.requirementOutOfScope(requirementId);
        }
        if (row.projectId() != null && !projects.canSee(row.projectId())) {
            throw RetroErrors.requirementOutOfScope(requirementId);
        }
        return row;
    }

    private Optional<RequirementRow> loadRequirement(long tenantId, long requirementId) {
        return db.row("""
                        SELECT id, code, title, status, domain_id, owner_vendor_id,
                               assignee_vendor_id, project_id
                          FROM requirement
                         WHERE tenant_id = ? AND id = ?
                        """, tenantId, requirementId)
                .map(cells -> new RequirementRow(SysDb.asLong(cells[0]), SysDb.asString(cells[1]),
                        SysDb.asString(cells[2]), SysDb.asString(cells[3]),
                        SysDb.asNullableLong(cells[4]), SysDb.asNullableLong(cells[5]),
                        SysDb.asNullableLong(cells[6]), SysDb.asNullableLong(cells[7])));
    }

    private List<RequirementRow> loadRequirements(DataScope scope, List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null) {
                unique.add(id);
            }
        }
        if (unique.size() > RetroRules.MAX_REQUIREMENTS) {
            throw RetroErrors.requirementLimit(RetroRules.MAX_REQUIREMENTS);
        }
        List<RequirementRow> rows = new ArrayList<>(unique.size());
        for (Long id : unique) {
            rows.add(requireVisibleRequirement(scope, id));
        }
        return rows;
    }

    /** R1 证据：关联需求里存在 P0/P1 缺陷，或近 30 天被回滚过。 */
    private boolean hasIncidentEvidence(List<RequirementRow> requirements) {
        if (requirements.isEmpty()) {
            return false;
        }
        for (RequirementRow requirement : requirements) {
            long defects = db.count("""
                    SELECT COUNT(*) FROM defect
                     WHERE tenant_id = ? AND requirement_id = ? AND severity IN ('P0', 'P1')
                    """, TenantContext.require().tenantId(), requirement.id());
            if (defects > 0) {
                return true;
            }
            long rollbacks = db.count("""
                    SELECT COUNT(*)
                      FROM deploy_order d
                      JOIN deploy_order_requirement dr
                        ON dr.deploy_order_id = d.id AND dr.tenant_id = d.tenant_id
                     WHERE d.tenant_id = ? AND dr.requirement_id = ? AND d.status = 'ROLLED_BACK'
                       AND d.updated_at >= DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 30 DAY)
                    """, TenantContext.require().tenantId(), requirement.id());
            if (rollbacks > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 改单/改状态的准入：本人发起，或 {@code retro.action.manage} 为 <b>ALLOW</b>。
     *
     * <p>这里刻意用 ALLOW 而不是「非 DENY」：矩阵把 DEV/QA 放在 RESTRICTED（= 该页可进、范围收窄），
     * 若按非 DENY 判定，研发/测试就能改别人建的复盘单——RESTRICTED 是「收窄可见范围」，不是
     * 「获得写权限」。DEV/QA 写自己的措施由 {@link #updateAction} 的单条归属判定放行。</p>
     */
    private void requireWritable(DataScope scope, RetroRow row) {
        if (isOwner(scope, row)) {
            return;
        }
        if (permissions.decide(MENU, ACTION_MANAGE) != PermissionMatrix.Access.ALLOW) {
            throw RetroErrors.notAllowed(row.id(), scope.userId());
        }
    }

    private static boolean isOwner(DataScope scope, RetroRow row) {
        return row.ownerUserId() == scope.userId();
    }

    private void requireActiveUser(long tenantId, long userId) {
        long count = db.count("SELECT COUNT(*) FROM sys_user WHERE tenant_id = ? AND id = ? AND status = 'ACTIVE'",
                tenantId, userId);
        if (count == 0) {
            throw RetroErrors.ownerNotFound(userId);
        }
    }

    // ------------------------------------------------------------------ 措施读

    private RetroViews.ActionView requireActionView(DataScope scope, long retroId, long actionId) {
        ActionRow row = loadAction(scope.tenantId(), retroId, actionId)
                .orElseThrow(() -> RetroErrors.actionNotFound(retroId, actionId));
        return toActionView(row, LocalDate.now());
    }

    private Optional<ActionRow> loadAction(long tenantId, long retroId, long actionId) {
        return db.row(ACTION_COLUMNS + " WHERE a.tenant_id = ? AND a.retro_id = ? AND a.id = ?",
                        tenantId, retroId, actionId)
                .map(RetrospectiveService::toActionRow);
    }

    private static ActionRow toActionRow(Object[] cells) {
        String createdIso = SysDb.asIso(cells[12]);
        LocalDate createdDate = toLocalDate(createdIso);
        return new ActionRow(SysDb.asLong(cells[0]), SysDb.asInt(cells[1]), SysDb.asString(cells[2]),
                SysDb.asLong(cells[3]), SysDb.asString(cells[14]), SysDb.asIso(cells[4]),
                SysDb.asString(cells[5]), SysDb.asString(cells[6]), SysDb.asIso(cells[7]),
                SysDb.asIso(cells[8]), SysDb.asIso(cells[9]), SysDb.asNullableLong(cells[10]),
                SysDb.asString(cells[15]), SysDb.asIso(cells[11]),
                createdDate, createdIso, SysDb.asInt(cells[13]));
    }

    private RetroViews.ActionView toActionView(ActionRow row, LocalDate today) {
        LocalDate due = row.dueDate() == null ? null : LocalDate.parse(row.dueDate());
        boolean overdue = RetroRules.isOverdue(row.status(), due, today);
        return new RetroViews.ActionView(row.id(), row.seq(), row.content(), row.ownerUserId(),
                row.ownerName(), row.verifiedBy(), row.verifiedByName(),
                row.dueDate(), row.verifyMethod(), row.status(), row.reminderSentAt(),
                row.escalatedAt(), row.completedAt(), row.verifiedAt(), overdue);
    }

    // ------------------------------------------------------------------ 小工具

    private static String normalizeType(String raw) {
        String type = raw == null ? "" : raw.trim().toUpperCase();
        if (!RetroRules.isType(type)) {
            throw RetroErrors.invalidType(raw);
        }
        return type;
    }

    /** created_at 是 DATETIME(3)，asIso 输出 Instant 串；due_date 是 DATE，输出 10 位日期。 */
    private static LocalDate toLocalDate(String iso) {
        if (iso == null || iso.isBlank()) {
            return LocalDate.now();
        }
        if (iso.length() == 10) {
            return LocalDate.parse(iso);
        }
        try {
            return java.time.Instant.parse(iso).atZone(java.time.ZoneId.of("Asia/Shanghai"))
                    .toLocalDate();
        } catch (RuntimeException ex) {
            return LocalDateTime.parse(iso).toLocalDate();
        }
    }

    // ------------------------------------------------------------------ R5 到期提醒

    /** 已结束的复盘单不再提醒（R5 只对进行中的复盘单计术）。 */
    private static final String OPEN_RETRO = " AND r.status NOT IN ('CLOSED', 'CANCELLED')";

    /**
     * 扫描全部租户的到期措施：定时任务与 {@code POST /retrospectives/reminder-scan} 共用。
     *
     * <p>放在 Service 而不是定时任务里，是为了让「定时」与「手动重跑」返回同一份计数、
     * 走同一套判定；复制一份到 Controller 迟早会让 3 天阈值和逾期口径漂移。</p>
     *
     * <p>幂等靠条件更新：{@code UPDATE ... WHERE reminder_sent_at IS NULL} 返回 1 才发通知，
     * 因此重跑、双实例并发、通知后进程崩溃都不会重复提醒。</p>
     */
    @Transactional
    public RetroViews.ReminderScanResult scanReminders() {
        List<Long> tenants = db.scalars("SELECT DISTINCT tenant_id FROM retro_action").stream()
                .map(SysDb::asLong)
                .toList();
        boolean wasSet = TenantContext.isSet();
        DataScope previous = wasSet ? TenantContext.scopeOrNull() : null;
        int scanned = 0;
        int reminded = 0;
        int escalated = 0;
        try {
            for (Long tenantId : tenants) {
                TenantContext.set(DataScope.system(tenantId));
                LocalDate today = LocalDate.now(ZONE);
                List<Object[]> dueSoon = dueSoonRows(tenantId, today);
                List<Object[]> overdue = overdueRows(tenantId, today);
                scanned += dueSoon.size() + overdue.size();
                reminded += remind(tenantId, dueSoon);
                escalated += escalate(tenantId, overdue);
            }
        } finally {
            if (wasSet && previous != null) {
                TenantContext.set(previous);
            } else {
                TenantContext.clear();
            }
        }
        return new RetroViews.ReminderScanResult(scanned, reminded, escalated);
    }

    /**
     * 手动入口（Lead m00302 裁决）：只有平台管理员 / PMO 可以按。
     *
     * <p>路由层已经用 {@code retro.action.manage} 挡了一次，但 PRODUCT 与
     * SUB_BUSINESS_LEADER 也有 manage，所以这里再按角色收一次口。</p>
     */
    @Transactional
    public RetroViews.ReminderScanResult reminderScan() {
        List<String> roles = TenantContext.roles();
        if (roles == null || (!roles.contains("PLATFORM_ADMIN") && !roles.contains("PMO"))) {
            throw RetroErrors.scanForbidden();
        }
        return scanReminders();
    }

    private List<Object[]> dueSoonRows(long tenantId, LocalDate today) {
        return db.rows("SELECT a.id, a.retro_id, a.seq, a.content, a.owner_user_id, a.due_date, r.code"
                        + " FROM retro_action a"
                        + " JOIN retrospective r ON r.id = a.retro_id AND r.tenant_id = a.tenant_id"
                        + " WHERE a.tenant_id = ? AND a.status NOT IN "
                        + RetroRules.SQL_NOT_OVERDUE_STATUSES
                        + " AND a.due_date = ? AND a.reminder_sent_at IS NULL"
                        + OPEN_RETRO,
                tenantId, RetroRules.dueSoonThreshold(today));
    }

    private List<Object[]> overdueRows(long tenantId, LocalDate today) {
        return db.rows("SELECT a.id, a.retro_id, a.seq, a.content, a.owner_user_id, a.due_date, r.code"
                        + " FROM retro_action a"
                        + " JOIN retrospective r ON r.id = a.retro_id AND r.tenant_id = a.tenant_id"
                        + " WHERE a.tenant_id = ? AND a.status NOT IN "
                        + RetroRules.SQL_NOT_OVERDUE_STATUSES
                        + " AND a.due_date < ? AND a.escalated_at IS NULL"
                        + OPEN_RETRO,
                tenantId, today);
    }

    private int remind(long tenantId, List<Object[]> rows) {
        int sent = 0;
        for (Object[] row : rows) {
            long actionId = SysDb.asLong(row[0]);
            int updated = db.update("""
                    UPDATE retro_action SET reminder_sent_at = CURRENT_TIMESTAMP(3)
                     WHERE tenant_id = ? AND id = ? AND reminder_sent_at IS NULL
                    """, tenantId, actionId);
            if (updated == 0) {
                continue;
            }
            notifications.send(SysDb.asLong(row[4]), NOTIFY_DUE_SOON,
                    "改进措施即将到期",
                    "复盘 " + SysDb.asString(row[6]) + " 的措施 #" + SysDb.asInt(row[2]) + " 将于 "
                            + SysDb.asString(row[5]) + " 到期：" + SysDb.asString(row[3]),
                    BIZ_TYPE, SysDb.asLong(row[1]));
            sent++;
        }
        return sent;
    }

    private int escalate(long tenantId, List<Object[]> rows) {
        if (rows.isEmpty()) {
            return 0;
        }
        List<Long> pmoUsers = pmoUserIds(tenantId);
        int sent = 0;
        for (Object[] row : rows) {
            long actionId = SysDb.asLong(row[0]);
            int updated = db.update("""
                    UPDATE retro_action SET escalated_at = CURRENT_TIMESTAMP(3)
                     WHERE tenant_id = ? AND id = ? AND escalated_at IS NULL
                    """, tenantId, actionId);
            if (updated == 0) {
                continue;
            }
            long retroId = SysDb.asLong(row[1]);
            String title = "改进措施已逾期";
            String content = "复盘 " + SysDb.asString(row[6]) + " 的措施 #" + SysDb.asInt(row[2])
                    + " 已于 " + SysDb.asString(row[5]) + " 逾期：" + SysDb.asString(row[3]);
            notifications.send(SysDb.asLong(row[4]), NOTIFY_OVERDUE, title, content, BIZ_TYPE, retroId);
            for (Long pmo : pmoUsers) {
                notifications.send(pmo, NOTIFY_OVERDUE, title, content, BIZ_TYPE, retroId);
            }
            sent++;
        }
        return sent;
    }

    private List<Long> pmoUserIds(long tenantId) {
        return db.rows("""
                        SELECT DISTINCT u.id
                          FROM sys_user u
                          JOIN sys_user_role ur ON ur.user_id = u.id AND ur.tenant_id = u.tenant_id
                          JOIN sys_role ro ON ro.id = ur.role_id AND ro.tenant_id = ur.tenant_id
                         WHERE u.tenant_id = ? AND ro.code = 'PMO' AND u.status = 'ACTIVE'
                        """, tenantId).stream().map(cells -> SysDb.asLong(cells[0])).toList();
    }

    private static LocalDate parseDueDate(String raw) {
        if (raw == null || raw.isBlank()) {
            throw RetroErrors.dueDateInvalid(raw, LocalDate.now().toString());
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException ex) {
            throw RetroErrors.dueDateInvalid(raw, LocalDate.now().toString());
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private int nextActionSeq(long tenantId, long retroId) {
        Object[] row = db.row("SELECT COALESCE(MAX(seq), 0) FROM retro_action WHERE tenant_id = ? AND retro_id = ?",
                tenantId, retroId).orElse(new Object[] {0});
        return SysDb.asInt(row[0]) + 1;
    }

    private List<Integer> unfinishedActionSeqs(long tenantId, long retroId) {
        return db.rows("""
                        SELECT seq FROM retro_action
                         WHERE tenant_id = ? AND retro_id = ? AND status NOT IN ('DONE', 'VERIFIED', 'CANCELLED')
                         ORDER BY seq
                        """, tenantId, retroId).stream().map(cells -> SysDb.asInt(cells[0])).toList();
    }

    private int attachmentCount(long tenantId, long retroId) {
        return SysDb.asInt(db.row("""
                        SELECT COUNT(*) FROM attachment
                         WHERE tenant_id = ? AND biz_type = ? AND biz_id = ?
                        """, tenantId, BIZ_TYPE, retroId).orElse(new Object[] {0})[0]);
    }

    /** RTO-<n>：租户内最大数字 + 1；演示数据的 RTO-DEMO-* 不参与编号。 */
    private String nextCode(long tenantId) {
        int max = 0;
        for (Object value : db.scalars(
                "SELECT code FROM retrospective WHERE tenant_id = ? AND code LIKE 'RTO-%'", tenantId)) {
            String code = SysDb.asString(value);
            if (code != null && code.matches("RTO-\\d+")) {
                try {
                    max = Math.max(max, Integer.parseInt(code.substring(4)));
                } catch (NumberFormatException ignored) {
                    // 超长数字不参与编号，交给「最大 + 1」继续递增。
                }
            }
        }
        return "RTO-" + (max + 1);
    }

    private static Map<String, Object> auditDetail(Map<String, Object> detail) {
        return detail;
    }

    // ------------------------------------------------------------------ 行类型

    private record RetroRow(long id, String code, String type, String title, String status,
                            String triggerReason, Long projectId, Long releaseId, long ownerUserId,
                            String objective, String actual, String highlights, String problems,
                            String risks, String incidentScope, Long domainId, Long vendorId,
                            String createdAt, String updatedAt, int version,
                            String projectName, String releaseCode, String ownerName) {
    }

    private record RequirementRow(long id, String code, String title, String status, Long domainId,
                                  Long ownerVendorId, Long assigneeVendorId, Long projectId) {
    }

    private record ReleaseRow(long id, String code, Long domainId) {
    }

    private record ProjectRow(long id, String code, Long domainId) {
    }

    private record ActionRow(long id, int seq, String content, long ownerUserId, String ownerName,
                             String dueDate, String verifyMethod, String status, String reminderSentAt,
                             String escalatedAt, String completedAt, Long verifiedBy, String verifiedByName,
                             String verifiedAt, LocalDate createdDate, String createdAt, int version) {
    }
}

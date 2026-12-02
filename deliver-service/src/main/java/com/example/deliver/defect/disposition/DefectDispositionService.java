package com.example.deliver.defect.disposition;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.example.deliver.defect.DefectEntity;
import com.example.deliver.defect.DefectRepository;
import com.example.deliver.support.Visibility;
import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.notify.NotificationWriter;
import com.example.platform.common.security.PermissionService;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.DataScope;
import com.example.platform.contract.PermissionMatrix;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 遗留缺陷处置（R55）的业务单点：登记 / 修改 / 关闭 / 列表 / 汇总 / 提醒。
 *
 * <p>职责边界：{@code DispositionRules} 是纯规则（可单测、不碰数据库、不抛非预期异常），
 * 本类只做「取数 → 调规则 → 落库 → 审计 → 通知」。所有错误都从 {@code DispositionErrors} 出，
 * 这样 HTTP 码与 error code 只有一处定义，门禁脚本（scripts/legacy-defect-verify.sh）断言的就是它们。</p>
 *
 * <p>写权限（契约 §5 R8）：路由层只拦 DENY，{@code RESTRICTED} 会放行到服务层（见
 * {@code PermissionInterceptor.evaluate}），所以「DEV 只能处置自己名下缺陷」必须在这里收口。</p>
 */
@Service
public class DefectDispositionService {

    /** 写操作的 action code：{@code ActionRegistry} 里的 {@code defect.action.disposition}。 */
    static final String ACTION = "defect.action.disposition";
    /** 读写共用的菜单码：新动作挂在既有缺陷列表页下，不新增页面（契约 §6 页面数不变）。 */
    static final String MENU = "defect.list";

    static final String AUDIT_CREATE = "DEFECT_DISPOSITION_CREATE";
    static final String AUDIT_UPDATE = "DEFECT_DISPOSITION_UPDATE";
    static final String AUDIT_CLOSE = "DEFECT_DISPOSITION_CLOSE";
    static final String AUDIT_AUTO_CLOSED = "DEFECT_DISPOSITION_AUTO_CLOSED";
    static final String AUDIT_BIZ_TYPE = "DEFECT_DISPOSITION";

    static final String NOTIFY_TYPE = "DEFECT_DISPOSITION_OVERDUE";

    private final DefectDispositionRepository dispositions;
    private final DefectRepository defects;
    private final LegacyDefectReadModel readModel;
    private final AuditService audit;
    private final NotificationWriter notifications;
    private final PermissionService permissions;
    private final NamedParameterJdbcTemplate jdbc;

    public DefectDispositionService(DefectDispositionRepository dispositions,
                                    DefectRepository defects,
                                    LegacyDefectReadModel readModel,
                                    AuditService audit,
                                    NotificationWriter notifications,
                                    PermissionService permissions,
                                    NamedParameterJdbcTemplate jdbc) {
        this.dispositions = dispositions;
        this.defects = defects;
        this.readModel = readModel;
        this.audit = audit;
        this.notifications = notifications;
        this.permissions = permissions;
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ 读

    /** 遗留缺陷列表：缺陷仍在（未关闭）+ 版本已发布 + 当前处置（默认 ACTIVE）。 */
    public List<DispositionViews.LegacyRow> legacy(Long releaseId, String measure, String status,
                                                   Boolean overdue, Boolean includeClosed) {
        String measureFilter = measure == null || measure.isBlank()
                ? null
                : DispositionRules.measure(measure);
        String statusFilter = status == null || status.isBlank()
                ? null
                : DispositionRules.dispositionStatus(status);
        return readModel.legacy(releaseId, measureFilter, statusFilter,
                Boolean.TRUE.equals(overdue), Boolean.TRUE.equals(includeClosed), LocalDate.now());
    }

    public DispositionViews.Summary summary(Long releaseId) {
        return readModel.summary(releaseId, LocalDate.now());
    }

    /** 某个缺陷的全部处置历史（ACTIVE / CLOSED / SUPERSEDED 都在内，新的在前）。 */
    public List<DispositionViews.DispositionView> history(long defectId) {
        DataScope scope = TenantContext.require();
        DefectEntity defect = loadVisibleDefect(defectId, scope);
        List<DefectDispositionEntity> rows =
                dispositions.findByTenantIdAndDefectIdOrderByIdDesc(scope.tenantId(), defect.getId());
        Map<Long, String> codes = releaseCodes(rows);
        List<DispositionViews.DispositionView> views = new ArrayList<>();
        for (DefectDispositionEntity row : rows) {
            views.add(LegacyDefectReadModel.toView(row,
                    row.getTargetReleaseId() == null ? null : codes.get(row.getTargetReleaseId()),
                    LocalDate.now()));
        }
        return views;
    }

    // ------------------------------------------------------------------ 登记

    /**
     * 登记处置（契约 §4 POST /defects/{id}/disposition）。
     *
     * <p>校验顺序刻意是「400 类先、409 类后」：请求体本身不合法时先报 {@code VALIDATION_FAILED} /
     * {@code TARGET_RELEASE_INVALID}，不要让用户先修好状态冲突再回来发现字段也不合法。
     * 409 内部按「缺陷已关闭 → 版本未发布 → 唯一性 → 严重级」推进：已关闭是最具体的那条拒绝
     * （Lead 裁决 §11 第 6 条，它比 {@code DISPOSITION_EXISTS} 更具体），而它又与版本是否发布无关——
     * 演示数据里 DEMO-D-03 是已关闭缺陷、挂在未发布的 DEMO-REL-1 上，若先判版本，用户看到的原因
     * 就会是「版本还没发布」而不是「这条缺陷已经关了」。</p>
     */
    @Transactional
    public DispositionViews.DispositionView create(long defectId,
                                                   DispositionViews.CreateCommand cmd) {
        DataScope scope = TenantContext.require();
        if (cmd == null) {
            throw DispositionErrors.bodyRequired();
        }
        DefectEntity defect = loadVisibleDefect(defectId, scope);
        assertCanWrite(defect, scope);

        // --- 400 族：请求体
        String measure = DispositionRules.measure(cmd.measure());
        String reason = DispositionRules.reason(cmd.reason(), measure);
        String closingCondition = DispositionRules.closingCondition(cmd.closingCondition(), measure);
        LocalDate dueDate = DispositionRules.dueDate(cmd.dueDate());
        Long releaseId = defect.getReleaseId();
        Long targetReleaseId = resolveTarget(measure, cmd.targetReleaseId(), releaseId);

        // --- 409 族：状态与唯一性（缺陷已关闭优先于版本未发布，见方法注释）
        DispositionRules.assertDefectOpen(defect.getId(), defect.getCode(), defect.getStatus());
        assertReleasePublished(releaseId);
        Optional<DefectDispositionEntity> existing = dispositions
                .findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(scope.tenantId(), defect.getId(),
                        DispositionRules.ACTIVE);
        if (existing.isPresent()) {
            throw DispositionErrors.dispositionExists(existing.get().getId());
        }
        DispositionRules.assertWaivable(measure, defect.getSeverity());

        DefectDispositionEntity entity = new DefectDispositionEntity();
        entity.setTenantId(scope.tenantId());
        entity.setDefectId(defect.getId());
        entity.setReleaseId(releaseId);
        entity.setMeasure(measure);
        entity.setReason(reason);
        entity.setClosingCondition(closingCondition);
        entity.setDueDate(dueDate);
        entity.setTargetReleaseId(targetReleaseId);
        entity.setStatus(DispositionRules.ACTIVE);
        entity.setCreatedBy(scope.userId());
        DefectDispositionEntity saved = dispositions.save(entity);

        audit.record(AUDIT_CREATE, AUDIT_BIZ_TYPE, saved.getId(), detail(
                "defectId", defect.getId(),
                "defectCode", defect.getCode(),
                "releaseId", releaseId,
                "measure", measure,
                "dueDate", dueDate.toString(),
                "targetReleaseId", targetReleaseId));
        return view(saved);
    }

    // ------------------------------------------------------------------ 修改

    /**
     * 修改在案处置（契约 §4 PUT /defects/dispositions/{id}）。
     *
     * <p>R3 要求「measure 可改但要重校验」：改了 measure 就必须让 reason / targetReleaseId 跟着
     * 重新满足规则——从 WAIVE 改成 FIX_NOW 时旧的 target 要被清掉，从 FIX_NOW 改成 DEFER 时
     * 必须给目标版本，行为等价于「对同一行重新登记一遍」，只是保留 id 与 created_at。</p>
     */
    @Transactional
    public DispositionViews.DispositionView update(long id, DispositionViews.UpdateCommand cmd) {
        DataScope scope = TenantContext.require();
        if (cmd == null) {
            throw DispositionErrors.bodyRequired();
        }
        DefectDispositionEntity entity = load(id, scope);
        DefectEntity defect = loadVisibleDefect(entity.getDefectId(), scope);
        assertCanWrite(defect, scope);
        DispositionRules.assertActive(entity.getId(), entity.getStatus());

        String measure = cmd.measure() == null
                ? entity.getMeasure()
                : DispositionRules.measure(cmd.measure());
        String reason = DispositionRules.reason(
                cmd.reason() == null ? entity.getReason() : cmd.reason(), measure);
        String closingCondition = DispositionRules.closingCondition(
                cmd.closingCondition() == null ? entity.getClosingCondition() : cmd.closingCondition(),
                measure);
        LocalDate dueDate = cmd.dueDate() == null
                ? DispositionRules.dueDate(entity.getDueDate())
                : DispositionRules.dueDate(cmd.dueDate());
        Long targetReleaseId = resolveTarget(measure,
                cmd.targetReleaseId() == null ? entity.getTargetReleaseId() : cmd.targetReleaseId(),
                entity.getReleaseId());
        DispositionRules.assertWaivable(measure, defect.getSeverity());

        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("measure", new Object[]{entity.getMeasure(), measure});
        changes.put("dueDate", new Object[]{String.valueOf(entity.getDueDate()),
                String.valueOf(dueDate)});
        changes.put("targetReleaseId", new Object[]{entity.getTargetReleaseId(), targetReleaseId});
        changes.put("reasonChanged", !entity.getReason().equals(reason));
        changes.put("closingConditionChanged", !entity.getClosingCondition().equals(closingCondition));

        entity.setMeasure(measure);
        entity.setReason(reason);
        entity.setClosingCondition(closingCondition);
        entity.setDueDate(dueDate);
        entity.setTargetReleaseId(targetReleaseId);
        DefectDispositionEntity saved = dispositions.save(entity);

        audit.record(AUDIT_UPDATE, AUDIT_BIZ_TYPE, saved.getId(), detail(
                "defectId", defect.getId(),
                "measure", measure,
                "dueDate", dueDate.toString(),
                "targetReleaseId", targetReleaseId,
                "changes", changes));
        return view(saved);
    }

    // ------------------------------------------------------------------ 关闭

    @Transactional
    public DispositionViews.DispositionView close(long id, DispositionViews.CloseCommand cmd) {
        DataScope scope = TenantContext.require();
        DefectDispositionEntity entity = load(id, scope);
        DefectEntity defect = loadVisibleDefect(entity.getDefectId(), scope);
        assertCanWrite(defect, scope);
        DispositionRules.assertActive(entity.getId(), entity.getStatus());

        String note = cmd == null ? null : DispositionRules.normaliseOrNull(cmd.note());
        entity.setStatus(DispositionRules.CLOSED);
        entity.setClosedAt(LocalDateTime.now());
        // 与 autoCloseForDefect 同一口径：userId<=0 是系统/定时上下文，没有「谁关的」可写。
        entity.setClosedBy(scope.userId() <= 0 ? null : scope.userId());
        DefectDispositionEntity saved = dispositions.save(entity);

        audit.record(AUDIT_CLOSE, AUDIT_BIZ_TYPE, saved.getId(), detail(
                "defectId", defect.getId(),
                "measure", saved.getMeasure(),
                "note", note));
        return view(saved);
    }

    /**
     * R5：缺陷被关闭时联动关闭在案处置（由 {@code DefectService.transition} 在同一个事务里调用）。
     *
     * <p>没有在案处置时静默返回 {@code false}——联动不是错误路径，缺陷本来就可以没有被登记过
     * （契约 §7 的 DEMO-D-3 就是这种「未登记」样本）。</p>
     *
     * @return 是否真的关闭了一行
     */
    @Transactional
    public boolean autoCloseForDefect(long tenantId, long defectId, long operatorId,
                                      String trigger) {
        Optional<DefectDispositionEntity> found = dispositions
                .findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(tenantId, defectId,
                        DispositionRules.ACTIVE);
        if (found.isEmpty()) {
            return false;
        }
        DefectDispositionEntity entity = found.get();
        entity.setStatus(DispositionRules.CLOSED);
        entity.setClosedAt(LocalDateTime.now());
        entity.setClosedBy(operatorId <= 0 ? null : operatorId);
        DefectDispositionEntity saved = dispositions.save(entity);
        audit.record(AUDIT_AUTO_CLOSED, AUDIT_BIZ_TYPE, saved.getId(), detail(
                "defectId", defectId,
                "measure", saved.getMeasure(),
                "trigger", trigger));
        return true;
    }

    // ------------------------------------------------------------------ 提醒（R6）

    /**
     * 逾期扫描：给「在案 + 截止日 &lt; 今天」的处置各发一条提醒，<b>同一处置同一天只发一次</b>。
     *
     * <p>去重没有额外的列可用（契约 §3 的列清单里没有 reminded_at），所以以 {@code notification}
     * 自身为幂等依据：同租户 + 同 type + 同 biz_id + 当天已建过的记录即视为已提醒。
     * 这也让「重跑 scan」天然安全（S6 的 idempotent 断言）。</p>
     */
    public DispositionViews.ReminderScanResult scanOverdue(LocalDate today) {
        DataScope scope = TenantContext.require();
        List<LegacyDefectReadModel.OverdueCase> cases = readModel.overdueCases(today);
        int reminded = 0;
        for (LegacyDefectReadModel.OverdueCase item : cases) {
            if (item.notifyUserId() <= 0) {
                continue;
            }
            if (alreadyReminded(scope.tenantId(), item.dispositionId(), today)) {
                continue;
            }
            notifications.send(item.notifyUserId(), NOTIFY_TYPE,
                    "遗留缺陷处置已逾期：" + item.defectCode(),
                    "缺陷 " + item.defectCode() + "（" + item.severity() + "）的处置「"
                            + item.measure() + "」截止日 " + item.dueDate() + " 已逾期，请尽快闭环。",
                    AUDIT_BIZ_TYPE, item.dispositionId());
            reminded++;
        }
        return new DispositionViews.ReminderScanResult(cases.size(), reminded);
    }

    /**
     * 手动触发扫描（契约 §8 S6 用这个端点，避免等 09:30 的定时任务）。
     *
     * <p>只有 PLATFORM_ADMIN / PMO 能扫全租户——它是「发通知」的批量动作，普通角色重复调用
     * 会变成对同事的骚扰通道，所以在这里再判一次角色（与复盘提醒同一手法）。</p>
     */
    public DispositionViews.ReminderScanResult reminderScan() {
        TenantContext.require();
        List<String> roles = TenantContext.roles();
        boolean allowed = roles != null
                && (roles.contains("PLATFORM_ADMIN") || roles.contains("PMO"));
        if (!allowed) {
            throw DispositionErrors.scanForbidden();
        }
        return scanOverdue(LocalDate.now());
    }

    /** 跨租户扫描（定时任务用）：逐个租户切 {@code DataScope.system} 再扫。 */
    public int scanAllTenants(LocalDate today) {
        List<Long> tenants = jdbc.queryForList(
                "SELECT DISTINCT tenant_id FROM defect_disposition ORDER BY tenant_id",
                Map.of(), Long.class);
        int reminded = 0;
        DataScope previous = TenantContext.isSet() ? TenantContext.require() : null;
        try {
            for (Long tenantId : tenants) {
                TenantContext.set(DataScope.system(tenantId));
                reminded += scanOverdue(today).reminded();
            }
        } finally {
            if (previous != null) {
                TenantContext.set(previous);
            } else {
                TenantContext.clear();
            }
        }
        return reminded;
    }

    private boolean alreadyReminded(long tenantId, long dispositionId, LocalDate today) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM notification
                WHERE tenant_id = :tenantId
                  AND type = :type
                  AND biz_id = :bizId
                  AND created_at >= :since
                """, Map.of("tenantId", tenantId, "type", NOTIFY_TYPE, "bizId", dispositionId,
                "since", today.atStartOfDay()), Integer.class);
        return count != null && count > 0;
    }

    // ------------------------------------------------------------------ 内部

    private DefectEntity loadVisibleDefect(long defectId, DataScope scope) {
        DefectEntity defect = defects.findById(defectId)
                .filter(row -> row.getTenantId() == scope.tenantId())
                .orElseThrow(() -> DispositionErrors.defectNotFound(defectId));
        if (!Visibility.canSee(scope, defect.getTenantId(), defect.getDomainId(),
                defect.getVendorId())) {
            throw DispositionErrors.defectForbidden(defectId);
        }
        return defect;
    }

    private DefectDispositionEntity load(long id, DataScope scope) {
        return dispositions.findByIdAndTenantId(id, scope.tenantId())
                .orElseThrow(() -> DispositionErrors.dispositionNotFound(id));
    }

    /**
     * 写权限收口：ALLOW 直接过；RESTRICTED 只允许「本人是缺陷处理人」；DENY 拒绝。
     *
     * <p>RESTRICTED 的语义来自 RBAC 矩阵（{@code sys_role_permission.access}），不是这里发明的：
     * 契约要求 DEV 为 RESTRICTED，即「能处置，但只能处置自己的」。</p>
     */
    private void assertCanWrite(DefectEntity defect, DataScope scope) {
        PermissionMatrix.Access access = permissions.decide(MENU, ACTION);
        if (access == PermissionMatrix.Access.ALLOW) {
            return;
        }
        if (access == PermissionMatrix.Access.RESTRICTED) {
            Long handlerId = defect.getHandlerId();
            if (handlerId != null && handlerId == scope.userId()) {
                return;
            }
        }
        throw DispositionErrors.defectForbidden(defect.getId());
    }

    private void assertReleasePublished(Long releaseId) {
        LegacyDefectReadModel.ReleaseRow release = releaseId == null ? null
                : readModel.release(releaseId);
        DispositionRules.assertReleasePublished(releaseId, release == null ? null : release.status());
    }

    /**
     * R3 的目标版本解析：非 DEFER 一律 NULL；DEFER 时必须给、必须存在、必须未发布、且不能等于
     * 缺陷当前版本（把「延到本来就要发的这一版」当成 DP 是自欺）。
     */
    private Long resolveTarget(String measure, Long requested, Long currentReleaseId) {
        if (!DispositionRules.DEFER_TO_RELEASE.equals(measure)) {
            return DispositionRules.targetReleaseId(measure, requested, currentReleaseId, null);
        }
        LegacyDefectReadModel.ReleaseRow target = requested == null ? null
                : readModel.release(requested);
        return DispositionRules.targetReleaseId(measure, requested, currentReleaseId,
                target == null ? null : target.snapshot());
    }

    private Map<Long, String> releaseCodes(List<DefectDispositionEntity> rows) {
        List<Long> ids = rows.stream()
                .map(DefectDispositionEntity::getTargetReleaseId)
                .filter(id -> id != null && id > 0)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return readModel.releaseCodes(ids);
    }

    private DispositionViews.DispositionView view(DefectDispositionEntity entity) {
        String targetCode = entity.getTargetReleaseId() == null
                ? null
                : readModel.releaseCodes(List.of(entity.getTargetReleaseId()))
                        .get(entity.getTargetReleaseId());
        return LegacyDefectReadModel.toView(entity, targetCode, LocalDate.now());
    }

    static Map<String, Object> detail(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i + 1] != null) {
                map.put(String.valueOf(kv[i]), kv[i + 1]);
            }
        }
        return map;
    }

    /** 供 {@code DefectService} 判断是否需要联动（避免它自己拼 SQL）。 */
    public boolean hasActive(long tenantId, long defectId) {
        return dispositions
                .findFirstByTenantIdAndDefectIdAndStatusOrderByIdDesc(tenantId, defectId,
                        DispositionRules.ACTIVE)
                .isPresent();
    }

    static ApiException unexpected(String what) {
        return new ApiException(500, "INTERNAL_ERROR", what, Map.of());
    }
}

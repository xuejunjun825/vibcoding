package com.example.req.requirement;

import com.example.platform.common.audit.AuditService;
import com.example.platform.common.error.ApiException;
import com.example.platform.common.tenant.TenantContext;
import com.example.platform.contract.ActionPermissionResolver;
import com.example.platform.contract.PermissionMatrix;
import com.example.platform.contract.RequirementActionMatrix;
import com.example.req.requirement.RequirementViews.SprintAssignResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 需求挂载/移出迭代（r53 / DESIGN-SPRINT-ENHANCE §4.2）。
 *
 * <p>四条校验，顺序即语义：</p>
 * <ol>
 *   <li><b>可见性</b>：{@link RequirementService#requireVisible} 先收口——跨租户与不在数据范围
 *       的需求一律 404 {@code NOT_FOUND}，与「不存在」同形，不泄漏存在性；</li>
 *   <li><b>权限</b>：动作码 {@code req.action.sprint_assign}。DENY → 403；RESTRICTED（研发）只允许
 *       挂自己的需求——{@code ownerUserId} 或 {@code reporterId} 是本人；</li>
 *   <li><b>目标迭代</b>：必须存在且可见、状态 ∈ {PLANNING, ACTIVE}，否则 409
 *       {@code SPRINT_NOT_ASSIGNABLE}（与「不存在」不同：契约把它定义成状态冲突而不是隐藏）；</li>
 *   <li><b>需求终态</b>：CLOSED / ACCEPTED_CLOSED / DONE → 409 {@code REQUIREMENT_TERMINAL}，
 *       终态需求的内容不再被改写，挂载也是内容写入。</li>
 * </ol>
 *
 * <p>移出（{@code sprintId = null}）走同一个动作码与同一套校验：它是挂载的反面，不是第二个接口。</p>
 */
@Service
public class RequirementSprintService {

    public static final String ACTION = "req.action.sprint_assign";

    /** 契约 §4.2 的终态集合；与 StateTables 的 isTerminalAcrossTypes 保持同一组值。 */
    static final Set<String> TERMINAL_STATUSES = Set.of("CLOSED", "ACCEPTED_CLOSED", "DONE");

    /** 只有「还没开始/正在进行」的迭代能接收需求；CLOSED 迭代是历史，不能再改归属。 */
    static final Set<String> ASSIGNABLE_SPRINT_STATUSES = Set.of("PLANNING", "ACTIVE");

    private final RequirementRepository repository;
    private final RequirementService requirementService;
    private final RequirementSprintQuery sprintQuery;
    private final ActionPermissionResolver actionPermissions;
    private final AuditService auditService;

    public RequirementSprintService(RequirementRepository repository,
                                    RequirementService requirementService,
                                    RequirementSprintQuery sprintQuery,
                                    ActionPermissionResolver actionPermissions,
                                    AuditService auditService) {
        this.repository = repository;
        this.requirementService = requirementService;
        this.sprintQuery = sprintQuery;
        this.actionPermissions = actionPermissions;
        this.auditService = auditService;
    }

    @Transactional
    public SprintAssignResult assign(long id, Long sprintId) {
        RequirementEntity entity = requirementService.requireVisible(id);
        requirePermission(entity);
        return apply(entity, sprintId);
    }

    /**
     * 校验 + 落库（不含可见性/权限）：拆出来是为了让单测能直接断言「状态组合 → 错误码」，
     * 不必启动容器或伪造 TenantContext。
     */
    SprintAssignResult apply(RequirementEntity entity, Long sprintId) {
        RequirementSprintQuery.SprintRef target = null;
        if (sprintId != null) {
            target = sprintQuery.find(sprintId).orElseThrow(() -> notAssignable(sprintId, null));
            validateSprintStatus(target.status(), sprintId);
        }
        validateRequirementStatus(entity.getStatus(), entity.getId());

        Long previous = entity.getSprintId();
        if (Objects.equals(previous, sprintId)) {
            // 幂等：重复挂同一个迭代不写库、不刷 updated_at，也不产生第二条审计。
            return new SprintAssignResult(entity.getId(), sprintId,
                    target == null ? null : target.name(), previous);
        }
        entity.setSprintId(sprintId);
        repository.save(entity);
        auditService.record(ACTION, RequirementService.BIZ_TYPE, entity.getId(), Map.of(
                "requirementId", entity.getId(),
                "fromSprintId", Objects.requireNonNullElse(previous, 0L),
                "toSprintId", Objects.requireNonNullElse(sprintId, 0L)));
        return new SprintAssignResult(entity.getId(), sprintId,
                target == null ? null : target.name(), previous);
    }

    /**
     * 目标迭代状态校验（纯函数）：契约 §4.2 只允许 PLANNING / ACTIVE。
     *
     * @param sprintStatus 目标迭代状态；{@code null} 表示「迭代不存在/不可见」
     */
    static void validateSprintStatus(String sprintStatus, Long sprintId) {
        if (sprintStatus == null || !ASSIGNABLE_SPRINT_STATUSES.contains(sprintStatus)) {
            throw notAssignable(sprintId, sprintStatus);
        }
    }

    static void validateRequirementStatus(String requirementStatus, long requirementId) {
        if (requirementStatus != null && TERMINAL_STATUSES.contains(requirementStatus)) {
            throw new ApiException(409, "REQUIREMENT_TERMINAL",
                    "需求处于终态（" + requirementStatus + "），不能再挂入/移出迭代",
                    Map.of("requirementId", requirementId, "status", requirementStatus));
        }
    }

    private static ApiException notAssignable(Long sprintId, String sprintStatus) {
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("sprintId", sprintId);
        if (sprintStatus != null) {
            detail.put("status", sprintStatus);
        }
        return new ApiException(409, "SPRINT_NOT_ASSIGNABLE",
                "目标迭代不存在、不可见或已关闭，只有 PLANNING/ACTIVE 迭代能接收需求", detail);
    }

    /**
     * 动作级权限：DENY → 403；RESTRICTED → 只允许本人负责或本人提交的需求。
     *
     * <p>{@code actionPermissions} 为 null 只可能出现在不装配安全组件的单测构造里；此时与
     * {@code RequirementService.hasAction} 同一退化策略：不凭空放权，但也不让单测 500——
     * 生产容器的路由表已经先做过一次 DENY 拦截，服务层这层是 RESTRICTED 的收窄。</p>
     */
    private void requirePermission(RequirementEntity entity) {
        if (actionPermissions == null) {
            return;
        }
        PermissionMatrix.Access access =
                actionPermissions.decide(RequirementActionMatrix.PAGE, ACTION);
        if (access == PermissionMatrix.Access.DENY) {
            throw forbidden("没有权限把需求挂入/移出迭代");
        }
        if (access == PermissionMatrix.Access.RESTRICTED) {
            long me = TenantContext.require().userId();
            boolean own = Objects.equals(entity.getOwnerUserId(), me)
                    || Objects.equals(entity.getReporterId(), me);
            if (!own) {
                throw forbidden("受限权限：研发只能挂载自己负责或自己提交的需求");
            }
        }
    }

    private static ApiException forbidden(String message) {
        return new ApiException(403, "FORBIDDEN", message, Map.of("action", ACTION));
    }

    /** 供详情/前端用的「可挂载状态」清单（只读常量，避免前端另抄一份）。 */
    public static List<String> assignableSprintStatuses() {
        return List.copyOf(ASSIGNABLE_SPRINT_STATUSES);
    }
}
